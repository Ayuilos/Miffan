// Native UDP datagram relay for Bun VPS deployments (PROTOCOL §5.5).
// Single UDP socket multiplexing all `media-dgram` sessions via 16-byte random tokens.

import type { DgramCapability } from "../core/config.ts";
import type { DgramPlatform } from "../core/engine.ts";

const DGRAM_HEADER_BYTES = 17;
const DGRAM_TOKEN_BYTES = 16;
const DGRAM_MAX_PACKET = 2048;
const DGRAM_MAX_PROBE_PACKET = 33; // 16B token + 1B flow + up to 16B probe nonce

const FLOW_VIDEO = 0x01;
const FLOW_CONTROL = 0x02;
const FLOW_AUDIO = 0x03;
const FLOW_ECHO = 0xfe;
const FLOW_BIND = 0xff;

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
  /** Last source address seen with this slot's token; `addrHost` is unset until the first packet. */
  addrHost?: string;
  addrPort: number;
  onForward: (role: "c" | "h", bytes: number) => boolean;
}

function makeSlot(
  sid: string,
  role: "c" | "h",
  token: Uint8Array,
  onForward: (role: "c" | "h", bytes: number) => boolean,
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
    onForward,
  };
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
      register: (sid, clientToken, hostToken, onForward) =>
        this.register(sid, clientToken, hostToken, onForward),
      unregister: (sid) => this.unregister(sid),
    };
  }

  register(
    sid: string,
    clientToken: Uint8Array,
    hostToken: Uint8Array,
    onForward: (role: "c" | "h", bytes: number) => boolean,
  ): void {
    if (clientToken.byteLength !== DGRAM_TOKEN_BYTES || hostToken.byteLength !== DGRAM_TOKEN_BYTES) {
      throw new Error("UDP session tokens must be 16 bytes");
    }
    this.unregister(sid);
    const clientSlot = makeSlot(sid, "c", clientToken, onForward);
    const hostSlot = makeSlot(sid, "h", hostToken, onForward);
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

    if (slot.addrHost !== address || slot.addrPort !== port) {
      slot.addrHost = address;
      slot.addrPort = port;
    }

    const flow = buf[DGRAM_TOKEN_BYTES];
    if (flow === FLOW_BIND) {
      if (len > DGRAM_MAX_PROBE_PACKET) return;
      buf[DGRAM_TOKEN_BYTES] = FLOW_ECHO;
      try {
        sock.send(buf, port, address);
      } catch {
        // ignore transient send failures
      }
      return;
    }

    if (flow !== FLOW_VIDEO && flow !== FLOW_CONTROL && flow !== FLOW_AUDIO) return;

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
