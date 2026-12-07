// Native UDP datagram relay for Bun VPS deployments (PROTOCOL §5.5).
// Single UDP socket multiplexing all `media-dgram` sessions via 16-byte random tokens.

import type { DgramCapability } from "../core/config.ts";
import type { DgramPlatform, DgramRegisterOptions } from "../core/engine.ts";

const DGRAM_HEADER_BYTES = 17;
const DGRAM_TOKEN_BYTES = 16;
const DGRAM_MAX_PACKET = 2048;
const DGRAM_MAX_PROBE_PACKET = 33; // 16B token + 1B flow + up to 16B probe nonce
const DGRAM_MIN_REFLEX_PACKET = 48; // strictly larger than max 0xFC reply (44B for IPv6) -> zero amplification
const DGRAM_MAX_REFLEX_PACKET = 64;
const DGRAM_MAX_CTRL_PER_SEC = 20;
const DGRAM_MAX_P2P_REFLEX_TOTAL = 64;

const FLOW_VIDEO = 0x01;
const FLOW_CONTROL = 0x02;
const FLOW_AUDIO = 0x03;
const FLOW_P2P_KEEPALIVE = 0xfb;
const FLOW_REFLEX_ACK = 0xfc;
const FLOW_REFLEX_REQ = 0xfd;
const FLOW_ECHO = 0xfe;
const FLOW_BIND = 0xff;

function parseIPv4(raw: string): Uint8Array | null {
  const parts = raw.split(".");
  if (parts.length !== 4) return null;
  const out = new Uint8Array(4);
  for (let i = 0; i < 4; i++) {
    const p = parts[i]!;
    if (!/^\d{1,3}$/.test(p)) return null;
    const n = Number(p);
    if (n < 0 || n > 255) return null;
    out[i] = n;
  }
  return out;
}

/**
 * Parse a UDP peer IP string into raw bytes, unwrapping IPv4-mapped IPv6 (`::ffff:a.b.c.d` or
 * `::ffff:xxxx:yyyy`) to `family: 4` so dual-stack sockets always report canonical IPv4 addresses.
 */
export function parseUdpAddress(address: string): { family: 4 | 6; bytes: Uint8Array } | null {
  const raw = (address.split("%")[0] ?? "").trim();
  if (!raw) return null;
  if (!raw.includes(":")) {
    const v4 = parseIPv4(raw);
    return v4 ? { family: 4, bytes: v4 } : null;
  }
  const halves = raw.split("::");
  if (halves.length > 2) return null;

  const parsePart = (part: string, allowTrailingV4: boolean): number[] | null => {
    if (!part) return [];
    const segs = part.split(":");
    const hextets: number[] = [];
    for (let i = 0; i < segs.length; i++) {
      const s = segs[i]!;
      if (allowTrailingV4 && i === segs.length - 1 && s.includes(".")) {
        const v4 = parseIPv4(s);
        if (!v4) return null;
        hextets.push((v4[0]! << 8) | v4[1]!, (v4[2]! << 8) | v4[3]!);
      } else {
        if (!/^[0-9a-fA-F]{1,4}$/.test(s)) return null;
        hextets.push(parseInt(s, 16));
      }
    }
    return hextets;
  };

  let hextets: number[];
  if (halves.length === 1) {
    const all = parsePart(halves[0]!, true);
    if (!all || all.length !== 8) return null;
    hextets = all;
  } else {
    const left = parsePart(halves[0]!, false);
    const right = parsePart(halves[1]!, true);
    if (!left || !right) return null;
    const fill = 8 - left.length - right.length;
    if (fill < 1) return null;
    hextets = [...left, ...new Array<number>(fill).fill(0), ...right];
  }

  const out = new Uint8Array(16);
  for (let i = 0; i < 8; i++) {
    out[i * 2] = (hextets[i]! >> 8) & 0xff;
    out[i * 2 + 1] = hextets[i]! & 0xff;
  }
  let v4Mapped = out[10] === 0xff && out[11] === 0xff;
  for (let i = 0; i < 10 && v4Mapped; i++) {
    if (out[i] !== 0) v4Mapped = false;
  }
  if (v4Mapped) {
    return { family: 4, bytes: out.slice(12, 16) };
  }
  return { family: 6, bytes: out };
}

export interface BunUdpRelayOptions {
  /** UDP port to bind (0 allocates an ephemeral port, useful for tests). */
  port: number;
  /** Optional bind hostname (defaults to dual-stack "::" with fallback to "0.0.0.0"). */
  hostname?: string;
  /** Optional public hostname advertised in capabilities.udpHost. */
  publicHost?: string;
  /** Optional public port advertised in capabilities.udpPort (defaults to bound socket port). */
  publicPort?: number;
}

interface PeerSlot {
  sid: string;
  role: "c" | "h";
  tokenBytes: Uint8Array;
  /** The 16-byte token as four big-endian words: matching it allocates nothing (no hex string per packet). */
  t0: number;
  t1: number;
  t2: number;
  t3: number;
  peer?: PeerSlot;
  /** Last source address seen with this slot's token; `addrHost` is unset until the first valid packet. */
  addrHost?: string;
  addrPort: number;
  reflexOnly: boolean;
  ctrlWindowMs: number;
  ctrlCount: number;
  reflexTotal: number;
  onForward: (role: "c" | "h", bytes: number) => boolean;
  onKeepalive?: (role: "c" | "h") => void;
}

function makeSlot(
  sid: string,
  role: "c" | "h",
  token: Uint8Array,
  onForward: (role: "c" | "h", bytes: number) => boolean,
  onKeepalive?: (role: "c" | "h") => void,
  reflexOnly = false,
): PeerSlot {
  const tokenBytes = new Uint8Array(token);
  const b = Buffer.from(tokenBytes.buffer, tokenBytes.byteOffset, tokenBytes.byteLength);
  return {
    sid,
    role,
    tokenBytes,
    t0: b.readInt32BE(0),
    t1: b.readInt32BE(4),
    t2: b.readInt32BE(8),
    t3: b.readInt32BE(12),
    addrPort: 0,
    reflexOnly,
    ctrlWindowMs: 0,
    ctrlCount: 0,
    reflexTotal: 0,
    onForward,
    onKeepalive,
  };
}

function allowCtrlPacket(slot: PeerSlot, now = Date.now()): boolean {
  if (now - slot.ctrlWindowMs >= 1000) {
    slot.ctrlWindowMs = now;
    slot.ctrlCount = 0;
  }
  if (slot.ctrlCount >= DGRAM_MAX_CTRL_PER_SEC) return false;
  slot.ctrlCount += 1;
  return true;
}

function updateSlotAddress(slot: PeerSlot, address: string, port: number): void {
  if (slot.addrHost !== address || slot.addrPort !== port) {
    slot.addrHost = address;
    slot.addrPort = port;
  }
}

function isErrno(e: unknown, ...codes: string[]): boolean {
  const code = (e as { code?: string } | null)?.code;
  return typeof code === "string" && codes.includes(code);
}

export class BunUdpRelay {
  readonly port: number;
  readonly publicPort: number;
  readonly publicHost?: string;

  /** Slots by the first token word; an array only when two tokens share it (astronomically rare). */
  private readonly byPrefix = new Map<number, PeerSlot | PeerSlot[]>();
  private readonly bySid = new Map<string, [PeerSlot, PeerSlot]>();

  private constructor(
    private readonly sock: Bun.udp.Socket<"buffer">,
    publicPort?: number,
    publicHost?: string,
  ) {
    this.port = sock.port;
    this.publicPort = publicPort && publicPort > 0 ? publicPort : sock.port;
    this.publicHost = publicHost || undefined;
  }

  static async create(opts: BunUdpRelayOptions): Promise<BunUdpRelay> {
    let instance!: BunUdpRelay;
    const handler: Bun.udp.SocketHandler<"buffer"> = {
      data(sock, buf, port, address) {
        instance.handlePacket(sock, buf, port, address);
      },
      error(_sock, err) {
        console.error(JSON.stringify({ ev: "udp_socket_error", msg: String(err) }));
      },
    };

    const bind = async (hostname: string) =>
      Bun.udpSocket({
        hostname,
        port: opts.port,
        binaryType: "buffer",
        socket: handler,
      });

    let sock: Bun.udp.Socket<"buffer">;
    if (opts.hostname) {
      sock = await bind(opts.hostname);
    } else {
      try {
        sock = await bind("::");
      } catch (e) {
        if (!isErrno(e, "EAFNOSUPPORT", "EADDRNOTAVAIL", "EINVAL")) throw e;
        sock = await bind("0.0.0.0");
      }
    }

    instance = new BunUdpRelay(sock, opts.publicPort, opts.publicHost);
    return instance;
  }

  capability(): DgramCapability {
    return {
      mode: "udp",
      port: this.publicPort,
      ...(this.publicHost ? { host: this.publicHost } : {}),
    };
  }

  platformPort(): DgramPlatform {
    return {
      ...this.capability(),
      register: (sid, clientToken, hostToken, onForward, onKeepalive, opts) =>
        this.register(sid, clientToken, hostToken, onForward, onKeepalive, opts),
      unregister: (sid) => this.unregister(sid),
    };
  }

  register(
    sid: string,
    clientToken: Uint8Array,
    hostToken: Uint8Array,
    onForward: (role: "c" | "h", bytes: number) => boolean,
    onKeepalive?: (role: "c" | "h") => void,
    opts?: DgramRegisterOptions,
  ): void {
    if (clientToken.byteLength !== DGRAM_TOKEN_BYTES || hostToken.byteLength !== DGRAM_TOKEN_BYTES) {
      throw new Error("UDP session tokens must be 16 bytes");
    }
    this.unregister(sid);
    const reflexOnly = opts?.reflexOnly === true;
    const clientSlot = makeSlot(sid, "c", clientToken, onForward, onKeepalive, reflexOnly);
    const hostSlot = makeSlot(sid, "h", hostToken, onForward, onKeepalive, reflexOnly);
    clientSlot.peer = hostSlot;
    hostSlot.peer = clientSlot;
    this.insertSlot(clientSlot);
    this.insertSlot(hostSlot);
    this.bySid.set(sid, [clientSlot, hostSlot]);
  }

  unregister(sid: string): void {
    const slots = this.bySid.get(sid);
    if (!slots) return;
    this.bySid.delete(sid);
    this.removeSlot(slots[0]);
    this.removeSlot(slots[1]);
  }

  private insertSlot(slot: PeerSlot): void {
    const hit = this.byPrefix.get(slot.t0);
    if (hit === undefined) this.byPrefix.set(slot.t0, slot);
    else if (Array.isArray(hit)) hit.push(slot);
    else this.byPrefix.set(slot.t0, [hit, slot]);
  }

  private removeSlot(slot: PeerSlot): void {
    const hit = this.byPrefix.get(slot.t0);
    if (hit === undefined) return;
    if (!Array.isArray(hit)) {
      if (hit === slot) this.byPrefix.delete(slot.t0);
      return;
    }
    const i = hit.indexOf(slot);
    if (i >= 0) hit.splice(i, 1);
    if (hit.length === 1) this.byPrefix.set(slot.t0, hit[0]!);
    else if (hit.length === 0) this.byPrefix.delete(slot.t0);
  }

  private handlePacket(sock: Bun.udp.Socket<"buffer">, buf: Buffer, port: number, address: string): void {
    const len = buf.byteLength;
    if (len < DGRAM_HEADER_BYTES || len > DGRAM_MAX_PACKET) return;

    const hit = this.byPrefix.get(buf.readInt32BE(0));
    if (hit === undefined) return;
    const w1 = buf.readInt32BE(4);
    const w2 = buf.readInt32BE(8);
    const w3 = buf.readInt32BE(12);
    let slot: PeerSlot | undefined;
    if (Array.isArray(hit)) {
      for (const candidate of hit) {
        if (candidate.t1 === w1 && candidate.t2 === w2 && candidate.t3 === w3) {
          slot = candidate;
          break;
        }
      }
    } else if (hit.t1 === w1 && hit.t2 === w2 && hit.t3 === w3) {
      slot = hit;
    }
    if (!slot) return;

    const flow = buf[DGRAM_TOKEN_BYTES];
    if (flow === FLOW_REFLEX_REQ) {
      if (len < DGRAM_MIN_REFLEX_PACKET || len > DGRAM_MAX_REFLEX_PACKET) return;
      if (port < 1 || port > 65535) return;
      if (!allowCtrlPacket(slot)) return;
      if (slot.reflexOnly && slot.reflexTotal >= DGRAM_MAX_P2P_REFLEX_TOTAL) return;
      const parsed = parseUdpAddress(address);
      if (!parsed) return;
      if (slot.reflexOnly) {
        slot.reflexTotal += 1;
      } else {
        updateSlotAddress(slot, address, port);
      }
      // Zero-amplification in-place reply: 32B (IPv4) or 44B (IPv6), strictly < 48B min request.
      buf[DGRAM_TOKEN_BYTES] = FLOW_REFLEX_ACK;
      buf[25] = parsed.family;
      buf.writeUInt16BE(port, 26);
      buf.set(parsed.bytes, 28);
      const respLen = 28 + parsed.bytes.byteLength;
      try {
        sock.send(buf.subarray(0, respLen), port, address);
      } catch {
        // ignore transient send failures
      }
      return;
    }

    if (slot.reflexOnly) return;

    if (flow === FLOW_BIND) {
      if (len > DGRAM_MAX_PROBE_PACKET) return;
      if (!allowCtrlPacket(slot)) return;
      updateSlotAddress(slot, address, port);
      buf[DGRAM_TOKEN_BYTES] = FLOW_ECHO;
      try {
        sock.send(buf, port, address);
      } catch {
        // ignore transient send failures
      }
      return;
    }

    if (flow === FLOW_P2P_KEEPALIVE) {
      if (len !== DGRAM_HEADER_BYTES) return;
      if (!allowCtrlPacket(slot)) return;
      updateSlotAddress(slot, address, port);
      slot.onKeepalive?.(slot.role);
      return;
    }

    if (flow !== FLOW_VIDEO && flow !== FLOW_CONTROL && flow !== FLOW_AUDIO) return;
    updateSlotAddress(slot, address, port);

    const peer = slot.peer;
    if (!peer || peer.addrHost === undefined) return;

    if (!slot.onForward(slot.role, len)) return;

    buf.set(peer.tokenBytes, 0);
    try {
      sock.send(buf, peer.addrPort, peer.addrHost);
    } catch {
      // ignore transient send failures
    }
  }

  close(): void {
    this.byPrefix.clear();
    this.bySid.clear();
    try {
      this.sock.close();
    } catch {
      // already closed
    }
  }
}
