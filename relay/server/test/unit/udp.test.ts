import { Database } from "bun:sqlite";
import { describe, expect, test } from "bun:test";
import { parseConfig } from "../../core/config.ts";
import { b64uDecode } from "../../core/crypto.ts";
import { Engine } from "../../core/engine.ts";
import { HostLedger } from "../../core/ledger.ts";
import { createBunRelay, sqlite } from "../../bun/relay.ts";
import { BunUdpRelay, parseUdpAddress } from "../../bun/udp.ts";
import { HostControl, openSession } from "../client/client.ts";
import { newHostKey, type HostKey } from "../client/keys.ts";
import { FakeSock, World } from "./fake.ts";

function withDgram(w: World, port = 8444) {
  const registered = new Map<
    string,
    {
      ct: Uint8Array;
      ht: Uint8Array;
      onForward: (role: "c" | "h", bytes: number) => boolean;
      onKeepalive?: (role: "c" | "h") => void;
    }
  >();
  const platform = {
    ...w.platform(),
    stream: true,
    dgram: {
      mode: "udp" as const,
      port,
      register(
        sid: string,
        clientToken: Uint8Array,
        hostToken: Uint8Array,
        onForward: (role: "c" | "h", bytes: number) => boolean,
        onKeepalive?: (role: "c" | "h") => void,
      ) {
        registered.set(sid, { ct: clientToken, ht: hostToken, onForward, onKeepalive });
      },
      unregister(sid: string) {
        registered.delete(sid);
      },
    },
  };
  return { platform, registered };
}

async function connectHost(
  w: World,
  engine: Engine,
  key: HostKey,
  dgram = true,
  host = "relay.test",
  p2p = false,
  p2pDgram = false,
): Promise<FakeSock> {
  const res = await engine.start({ kind: "host", hostId: key.hostId, pub: key.pub }, w.requestCtx(host));
  expect(res.status).toBe(200);
  const s = w.socks.at(-1)!;
  const nonce = s.json(0).nonce;
  await engine.onMessage(
    s,
    JSON.stringify({
      t: "auth",
      sig: await key.signChallenge(host, nonce),
      ...(dgram ? { dgram: true } : {}),
      ...(p2p ? { p2p: true } : {}),
      ...(p2pDgram ? { p2pDgram: true } : {}),
    }),
  );
  return s;
}

describe("engine media-dgram", () => {
  test("checks dgram_disabled and dgram_unsupported before budget/quota", async () => {
    const key = await newHostKey();
    // 1. Relay has no dgram platform -> dgram_disabled even if connector sent dgram:true
    {
      const w = new World();
      const engine = new Engine(w.platform(), parseConfig({}));
      await connectHost(w, engine, key, true);
      const r = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
      expect(r.status).toBe(403);
      expect((await r.json()).reason).toBe("dgram_disabled");
    }

    // 2. Relay has dgram platform, but connector didn't advertise dgram:true -> dgram_unsupported
    {
      const w = new World();
      const { platform } = withDgram(w);
      const engine = new Engine(platform, parseConfig({}));
      await connectHost(w, engine, key, false);
      const r = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
      expect(r.status).toBe(403);
      expect((await r.json()).reason).toBe("dgram_unsupported");
    }

    // 3. media.allowed = false takes precedence -> media_disabled
    {
      const w = new World();
      const { platform } = withDgram(w);
      const engine = new Engine(platform, parseConfig({ policy: { media: { allowed: false } } }));
      await connectHost(w, engine, key, true);
      const r = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
      expect(r.status).toBe(403);
      expect((await r.json()).reason).toBe("media_disabled");
    }
  });

  test("byte policing drops excess packets without closing, meters to media, extends idle, and unregisters on close", async () => {
    const w = new World();
    const { platform, registered } = withDgram(w, 8444);
    const cfg = parseConfig({
      policy: {
        media: { allowed: true, kbps: 80, burstKb: 1 }, // 1.5 * (100_000 + 1024) = 151_536 B / 10s
        limits: { sessionsPerHost: 4, idleTimeoutS: 5 },
        quotas: { hostDailyMb: 1, hostDailyMessages: 10 },
      },
    });
    const engine = new Engine(platform, cfg);
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true);

    const cres = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    expect(cres.status).toBe(200);
    const app = w.socks.at(-1)!;
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    expect(open).toMatchObject({ ch: "media-dgram", udp: { port: 8444 } });
    expect(b64uDecode(open.udp.token)?.byteLength).toBe(16);

    const dres = await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    expect(dres.status).toBe(200);
    const ready = app.texts.find((t) => t.t === "ready");
    expect(ready).toMatchObject({
      t: "ready",
      ch: "media-dgram",
      capabilities: { dgram: "udp", udpPort: 8444, p2p: "udp", stream: true },
      udp: { port: 8444 },
    });
    expect(b64uDecode(ready.udp.token)?.byteLength).toBe(16);
    expect(ready.udp.token).not.toBe(open.udp.token);

    const reg = registered.get(open.sid)!;
    expect(reg).toBeDefined();

    // Send 150,000 B within allowance -> all accepted, none count as messages
    for (let i = 0; i < 150; i++) {
      expect(reg.onForward("h", 1000)).toBe(true);
    }
    // Excess datagrams are dropped (false), NOT closing the control session
    expect(reg.onForward("h", 2000)).toBe(false);
    expect(app.closedWith).toBeUndefined();

    // Advance 3s, send 1 packet (resets idle deadline to t+8s) -> at old t+5s session stays open
    w.t += 3_000;
    host.autoPing = w.t;
    app.autoPing = w.t;
    expect(reg.onForward("c", 500)).toBe(true);
    w.t += 3_000; // t0 + 6_000
    await engine.onAlarm();
    expect(app.closedWith).toBeUndefined();

    // Advance past flush deadline to flush metering into SQLite
    w.t += 30_000;
    host.autoPing = w.t;
    app.autoPing = w.t;
    // Wait: app/host didn't exceed 150s/75s, but idleTimeoutS=5 expired since t0+3s! So alarm closes idle and flushes.
    await engine.onAlarm();
    await w.settle();
    expect(app.closedWith).toEqual([1000, "idle"]);
    expect(registered.has(open.sid)).toBe(false);
    const totals = new HostLedger(sqlite(w.db), key.hostId).totals(w.t);
    expect(totals.dayMedia).toBe(150_500);
    expect(totals.dayControl).toBe(0);
    expect(totals.dayMsgs).toBe(0);
  });

  test("media quota exhaustion closes active media-dgram session and unregisters UDP tokens", async () => {
    const w = new World();
    const { platform, registered } = withDgram(w, 8444);
    const cfg = parseConfig({
      policy: {
        media: { allowed: true, kbps: 100_000, burstKb: 10_000 },
        quotas: { hostDailyMb: 0, hostMonthlyControlMb: 0, hostMonthlyMediaMb: 0.1 }, // ~104,857 B
      },
    });
    const engine = new Engine(platform, cfg);
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true);

    await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    const app = w.socks.at(-1)!;
    await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    const data = w.socks.at(-1)!;
    const reg = registered.get(open.sid)!;

    expect(reg.onForward("h", 120_000)).toBe(true);
    w.t += 31_000;
    host.autoPing = w.t;
    app.autoPing = w.t;
    data.autoPing = w.t;
    await engine.onAlarm();
    await w.settle();
    expect(app.closedWith).toEqual([4429, "quota_exhausted"]);
    expect(data.closedWith).toEqual([4429, "quota_exhausted"]);
    expect(registered.has(open.sid)).toBe(false);
  });

  test("0xFB standby keepalive extends idle deadline without charging quota or messages", async () => {
    const w = new World();
    const { platform, registered } = withDgram(w, 8444);
    const cfg = parseConfig({
      policy: {
        media: { allowed: true, kbps: 4000, burstKb: 1024 },
        limits: { sessionsPerHost: 4, idleTimeoutS: 5 },
      },
    });
    const engine = new Engine(platform, cfg);
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true);

    await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    const app = w.socks.at(-1)!;
    await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    const data = w.socks.at(-1)!;
    const reg = registered.get(open.sid)!;

    // Advance 4s and send 0xFB standby keepalive (resets idle deadline to t+9s)
    w.t += 4_000;
    host.autoPing = w.t;
    app.autoPing = w.t;
    data.autoPing = w.t;
    reg.onKeepalive!("c");

    // At t0+6s (past initial 5s idleTimeoutS), session must stay alive!
    w.t += 2_000;
    await engine.onAlarm();
    expect(app.closedWith).toBeUndefined();

    // Advance past t0+9s without further 0xFB -> session now closes as idle, with 0 media bytes/minutes/msgs
    w.t += 4_000;
    host.autoPing = w.t;
    app.autoPing = w.t;
    data.autoPing = w.t;
    await engine.onAlarm();
    await w.settle();
    expect(app.closedWith).toEqual([1000, "idle"]);
    const totals = new HostLedger(sqlite(w.db), key.hostId).totals(w.t);
    expect(totals.dayMedia).toBe(0);
    expect(totals.dayActiveMin).toBe(0);
    expect(totals.dayMsgs).toBe(0);
  });

  test("media-dgram allows up to 16 text frames per side for P2P signaling while control keeps limit 2", async () => {
    const w = new World();
    const { platform } = withDgram(w, 8444);
    const engine = new Engine(platform, parseConfig({}));
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true);

    // 1. media-dgram allows 16 text frames from app, rejects 17th with 1008
    await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    const app = w.socks.at(-1)!;
    await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    const data = w.socks.at(-1)!;

    for (let i = 0; i < 16; i++) {
      await engine.onMessage(app, JSON.stringify({ t: "p2p", i }));
      expect(app.closedWith).toBeUndefined();
    }
    expect(data.sent.length).toBe(16);
    await engine.onMessage(app, JSON.stringify({ t: "p2p", i: 16 }));
    expect(app.closedWith).toEqual([1008, "bad_request"]);
    expect(data.closedWith).toEqual([1000, "peer_closed"]);

    // 2. control channel still enforces limit 2
    await engine.start({ kind: "connect", hostId: key.hostId, ch: "control" }, w.requestCtx());
    const openCtrl = host.texts.filter((t) => t.t === "open").at(-1);
    const appCtrl = w.socks.at(-1)!;
    await engine.start({ kind: "data", hostId: key.hostId, sid: openCtrl.sid }, w.requestCtx());
    await engine.onMessage(appCtrl, '{"t":"auth"}');
    await engine.onMessage(appCtrl, '{"t":"second"}');
    expect(appCtrl.closedWith).toBeUndefined();
    await engine.onMessage(appCtrl, '{"t":"third"}');
    expect(appCtrl.closedWith).toEqual([1008, "bad_request"]);
  });
});

describe("engine ch=p2p", () => {
  test("rejects p2p_unsupported when host did not advertise p2p:true", async () => {
    const w = new World();
    const engine = new Engine(w.platform(), parseConfig({}));
    const key = await newHostKey();
    await connectHost(w, engine, key, false, "relay.test", false);
    const r = await engine.start({ kind: "connect", hostId: key.hostId, ch: "p2p" }, w.requestCtx());
    expect(r.status).toBe(403);
    expect((await r.json()).reason).toBe("p2p_unsupported");
  });

  test("allowed when media is disabled and budget is media_paused; metered as control", async () => {
    const w = new World();
    const { platform, registered } = withDgram(w, 8444);
    const cfg = parseConfig({
      policy: {
        media: { allowed: false },
        limits: { sessionsPerHost: 4, idleTimeoutS: 10 },
      },
    });
    const engine = new Engine(platform, cfg);
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, false, "relay.test", true);

    const cres = await engine.start({ kind: "connect", hostId: key.hostId, ch: "p2p" }, w.requestCtx());
    expect(cres.status).toBe(200);
    const app = w.socks.at(-1)!;
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    expect(open).toMatchObject({ ch: "p2p", udp: { port: 8444 } });
    expect(b64uDecode(open.udp.token)?.byteLength).toBe(16);

    const dres = await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    expect(dres.status).toBe(200);
    const data = w.socks.at(-1)!;
    const ready = app.texts.find((t) => t.t === "ready");
    expect(ready).toMatchObject({
      t: "ready",
      ch: "p2p",
      capabilities: { dgram: "udp", udpPort: 8444, p2p: "udp", stream: true },
      udp: { port: 8444 },
    });

    // Registered UDP tokens refuse media forwarding (0xFD/0xFC reflexive probe only).
    const reg = registered.get(open.sid)!;
    expect(reg).toBeDefined();
    expect(reg.onForward("c", 1200)).toBe(false);
    expect(reg.onForward("h", 1200)).toBe(false);

    // Allows up to 16 text frames, rejects binary frames immediately with 1008 bad_request.
    for (let i = 0; i < 4; i++) {
      await engine.onMessage(app, JSON.stringify({ t: "p2p", i }));
      expect(app.closedWith).toBeUndefined();
    }
    expect(data.sent.length).toBe(4);
    await engine.onMessage(app, new Uint8Array([1, 2, 3]));
    expect(app.closedWith).toEqual([1008, "bad_request"]);
    expect(data.closedWith).toEqual([1000, "peer_closed"]);
    expect(registered.has(open.sid)).toBe(false);
  });

  test("works on non-UDP (Workers-style) relay with capabilities.p2p='signal' and no udp spec", async () => {
    const w = new World();
    const engine = new Engine(w.platform(), parseConfig({ policy: { media: { allowed: false } } }));
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, false, "relay.test", true);

    const hello = host.texts.find((t) => t.t === "hello");
    expect(hello.capabilities).toEqual({ dgram: "none", p2p: "signal", p2pDgram: true });

    const cres = await engine.start({ kind: "connect", hostId: key.hostId, ch: "p2p" }, w.requestCtx());
    expect(cres.status).toBe(200);
    const app = w.socks.at(-1)!;
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    expect(open.ch).toBe("p2p");
    expect(open.udp).toBeUndefined();

    const dres = await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    expect(dres.status).toBe(200);
    const data = w.socks.at(-1)!;
    const ready = app.texts.find((t) => t.t === "ready");
    expect(ready.ch).toBe("p2p");
    expect(ready.udp).toBeUndefined();
    expect(ready.capabilities).toEqual({ dgram: "none", p2p: "signal", p2pDgram: true });

    await engine.onMessage(app, JSON.stringify({ t: "p2p", cands: [] }));
    expect(data.sent.length).toBe(1);
    await engine.onMessage(data, new Uint8Array([9, 8, 7]));
    expect(data.closedWith).toEqual([1008, "bad_request"]);
    expect(app.closedWith).toEqual([1000, "peer_closed"]);
  });
});

describe("engine P2P-only media-dgram on non-UDP relay", () => {
  test("admits ch=media-dgram when host advertises p2pDgram:true even if media is disabled or paused, rejects binary, enforces 30s lifetime", async () => {
    const w = new World();
    const engine = new Engine(
      w.platform(),
      parseConfig({
        policy: {
          media: { allowed: false },
          limits: { sessionsPerHost: 4, idleTimeoutS: 300 },
        },
      }),
    );
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true, "relay.test", true, true);

    const cres = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    expect(cres.status).toBe(200);
    const app = w.socks.at(-1)!;
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    expect(open.ch).toBe("media-dgram");
    expect(open.udp).toBeUndefined();
    expect(open.pace).toEqual({ kbps: 1000, burstKb: 2048 });

    const dres = await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    expect(dres.status).toBe(200);
    const data = w.socks.at(-1)!;
    const ready = app.texts.find((t) => t.t === "ready");
    expect(ready.ch).toBe("media-dgram");
    expect(ready.udp).toBeUndefined();
    expect(ready.pace).toEqual({ kbps: 1000, burstKb: 2048 });
    expect(ready.capabilities).toEqual({ dgram: "none", p2p: "signal", p2pDgram: true });

    // Up to 16 text frames allowed for handshake + P2P candidate exchange
    await engine.onMessage(app, JSON.stringify({ t: "auth" }));
    await engine.onMessage(app, JSON.stringify({ t: "p2p", cands: [] }));
    expect(data.sent.length).toBe(2);

    // Binary frames rejected immediately with 1008 bad_request
    await engine.onMessage(app, new Uint8Array([1, 2, 3]));
    expect(app.closedWith).toEqual([1008, "bad_request"]);
    expect(data.closedWith).toEqual([1000, "peer_closed"]);

    // Hard 30s lifetime closes unclosed signaling session even when idleTimeoutS=300
    const cres2 = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    expect(cres2.status).toBe(200);
    const app2 = w.socks.at(-1)!;
    const open2 = host.texts.filter((t) => t.t === "open").at(-1);
    await engine.start({ kind: "data", hostId: key.hostId, sid: open2.sid }, w.requestCtx());
    const data2 = w.socks.at(-1)!;

    w.t += 31_000;
    host.autoPing = w.t;
    app2.autoPing = w.t;
    data2.autoPing = w.t;
    await engine.onAlarm();
    await w.settle();
    expect(app2.closedWith).toEqual([1000, "idle"]);
    expect(data2.closedWith).toEqual([1000, "idle"]);
  });

  test("still returns 403 dgram_disabled on non-UDP relay if host only sent dgram:true and p2p:true without p2pDgram:true (even when media.allowed=false)", async () => {
    const key = await newHostKey();
    for (const mediaAllowed of [true, false]) {
      const w = new World();
      const engine = new Engine(w.platform(), parseConfig({ policy: { media: { allowed: mediaAllowed } } }));
      await connectHost(w, engine, key, true, "relay.test", true, false);
      const r = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
      expect(r.status).toBe(403);
      expect((await r.json()).reason).toBe("dgram_disabled");
    }
  });
});

async function udpPeer() {
  const inbox: { data: Buffer; port: number; address: string }[] = [];
  const waiters: Array<() => void> = [];
  const sock = await Bun.udpSocket({
    hostname: "127.0.0.1",
    port: 0,
    binaryType: "buffer",
    socket: {
      data(_sock, buf, port, address) {
        inbox.push({ data: Buffer.from(buf), port, address });
        waiters.shift()?.();
      },
    },
  });
  async function nextPacket(timeoutMs = 2000) {
    if (inbox.length > 0) return inbox.shift()!;
    await new Promise<void>((resolve, reject) => {
      const t = setTimeout(() => {
        const idx = waiters.indexOf(onReady);
        if (idx >= 0) waiters.splice(idx, 1);
        reject(new Error("timed out waiting for UDP packet"));
      }, timeoutMs);
      const onReady = () => {
        clearTimeout(t);
        resolve();
      };
      waiters.push(onReady);
    });
    return inbox.shift()!;
  }
  async function expectNothing(waitMs = 80) {
    await Bun.sleep(waitMs);
    expect(inbox.length).toBe(0);
  }
  return { sock, nextPacket, expectNothing };
}

describe("BunUdpRelay end-to-end", () => {
  test("probes, anti-amplification, bidirectional flows, NAT rebinding, and revocation on close", async () => {
    const udp = await BunUdpRelay.create({ port: 0, hostname: "127.0.0.1" });
    const relay = createBunRelay({
      config: parseConfig({
        policy: {
          media: { allowed: true, kbps: 10_000, burstKb: 1024 },
          limits: { sessionsPerHost: 4, idleTimeoutS: 60 },
        },
      }),
      secrets: {},
      db: new Database(":memory:"),
      udp,
    });
    const server = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: relay.fetch, websocket: relay.websocket });
    const client = await udpPeer();
    const client2 = await udpPeer();
    const hostUdp = await udpPeer();

    try {
      const base = `http://127.0.0.1:${server.port}`;
      const infoRes = await fetch(base + "/v1/info");
      expect(await infoRes.json()).toMatchObject({
        v: 1,
        impl: "bun",
        capabilities: { dgram: "udp", udpPort: udp.port, p2p: "udp", stream: true },
      });

      const host = await HostControl.connect(base, undefined, { dgram: true, p2p: true });
      expect(host.hello.capabilities).toEqual({ dgram: "udp", udpPort: udp.port, p2p: "udp", stream: true });

      const sess = await openSession(host, "media-dgram");
      expect(sess.open.udp?.port).toBe(udp.port);
      expect(sess.ready.udp?.port).toBe(udp.port);
      expect(sess.ready.capabilities).toEqual({ dgram: "udp", udpPort: udp.port, p2p: "udp", stream: true });

      const cTok = b64uDecode(sess.ready.udp!.token)!;
      const hTok = b64uDecode(sess.open.udp!.token)!;
      const relayPort = udp.port;

      // 1. Unknown token is silently dropped
      const badTok = new Uint8Array(17).fill(0x99);
      badTok[16] = 0xff;
      client.sock.send(badTok, relayPort, "127.0.0.1");
      await client.expectNothing();

      // 2. Oversized probe (>33 bytes total) is dropped; valid 0xFF returns 0xFE with same nonce
      const bigProbe = new Uint8Array(34);
      bigProbe.set(cTok, 0);
      bigProbe[16] = 0xff;
      client.sock.send(bigProbe, relayPort, "127.0.0.1");
      await client.expectNothing();

      const probe = new Uint8Array(25);
      probe.set(cTok, 0);
      probe[16] = 0xff;
      probe.set([1, 2, 3, 4, 5, 6, 7, 8], 17);
      client.sock.send(probe, relayPort, "127.0.0.1");
      const echo = await client.nextPacket();
      expect(echo.data.subarray(0, 16)).toEqual(Buffer.from(cTok));
      expect(echo.data[16]).toBe(0xfe);
      expect(echo.data.subarray(17)).toEqual(Buffer.from([1, 2, 3, 4, 5, 6, 7, 8]));

      // 3. Anti-amplification: client -> host before host binds is silently dropped
      const preBind = Buffer.concat([Buffer.from(cTok), Buffer.from([0x02, 0xaa, 0xbb])]);
      client.sock.send(preBind, relayPort, "127.0.0.1");
      await hostUdp.expectNothing();

      // 4. Host probes 0xFF -> binds hostUdp addr -> bidirectional flows 0x01, 0x02, 0x03 work
      const hProbe = Buffer.concat([Buffer.from(hTok), Buffer.from([0xff])]);
      hostUdp.sock.send(hProbe, relayPort, "127.0.0.1");
      const hEcho = await hostUdp.nextPacket();
      expect(hEcho.data[16]).toBe(0xfe);

      for (const flow of [0x01, 0x02, 0x03]) {
        const msg = Buffer.concat([Buffer.from(cTok), Buffer.from([flow]), Buffer.from(`c2h-${flow}`)]);
        client.sock.send(msg, relayPort, "127.0.0.1");
        const recvH = await hostUdp.nextPacket();
        expect(recvH.data.subarray(0, 16)).toEqual(Buffer.from(hTok));
        expect(recvH.data[16]).toBe(flow);
        expect(recvH.data.subarray(17).toString()).toBe(`c2h-${flow}`);

        const reply = Buffer.concat([Buffer.from(hTok), Buffer.from([flow]), Buffer.from(`h2c-${flow}`)]);
        hostUdp.sock.send(reply, relayPort, "127.0.0.1");
        const recvC = await client.nextPacket();
        expect(recvC.data.subarray(0, 16)).toEqual(Buffer.from(cTok));
        expect(recvC.data[16]).toBe(flow);
        expect(recvC.data.subarray(17).toString()).toBe(`h2c-${flow}`);
      }

      // 5. NAT rebinding: client2 sends with cTok -> host packets arrive at client2
      const probe2 = Buffer.concat([Buffer.from(cTok), Buffer.from([0xff])]);
      client2.sock.send(probe2, relayPort, "127.0.0.1");
      await client2.nextPacket();
      const fromHostAfterRebind = Buffer.concat([Buffer.from(hTok), Buffer.from([0x01]), Buffer.from("new-path")]);
      hostUdp.sock.send(fromHostAfterRebind, relayPort, "127.0.0.1");
      const onNewClient = await client2.nextPacket();
      expect(onNewClient.data.subarray(17).toString()).toBe("new-path");
      await client.expectNothing();

      // 6. Control WS closes -> tokens revoked immediately
      sess.app.close();
      await sess.data.waitClosed();
      const afterClose = Buffer.concat([Buffer.from(cTok), Buffer.from([0x01]), Buffer.from("dead")]);
      client2.sock.send(afterClose, relayPort, "127.0.0.1");
      await hostUdp.expectNothing();
      host.close();
    } finally {
      client.sock.close();
      client2.sock.close();
      hostUdp.sock.close();
      server.stop(true);
      udp.close();
    }
  });

  test("0xFD reflexive observation (zero-amplification) and 0xFB standby keepalive", async () => {
    const udp = await BunUdpRelay.create({ port: 0, hostname: "127.0.0.1" });
    const cTok = new Uint8Array(16).fill(0x22);
    const hTok = new Uint8Array(16).fill(0x33);
    const keepalives: Array<"c" | "h"> = [];
    udp.register("sid-p2p", cTok, hTok, () => true, (role) => keepalives.push(role));
    const peer = await udpPeer();
    try {
      // Too short (<48B) -> silently dropped
      const shortReq = new Uint8Array(47);
      shortReq.set(cTok, 0);
      shortReq[16] = 0xfd;
      peer.sock.send(shortReq, udp.port, "127.0.0.1");
      await peer.expectNothing();

      // Too long (>64B) -> silently dropped
      const longReq = new Uint8Array(65);
      longReq.set(cTok, 0);
      longReq[16] = 0xfd;
      peer.sock.send(longReq, udp.port, "127.0.0.1");
      await peer.expectNothing();

      // Unknown token -> silently dropped
      const badTok = new Uint8Array(48).fill(0x99);
      badTok[16] = 0xfd;
      peer.sock.send(badTok, udp.port, "127.0.0.1");
      await peer.expectNothing();

      // Valid 48B 0xFD -> 32B 0xFC with observed IPv4 + port
      const req = new Uint8Array(48);
      req.set(cTok, 0);
      req[16] = 0xfd;
      const nonce = Uint8Array.from([10, 20, 30, 40, 50, 60, 70, 80]);
      req.set(nonce, 17);
      peer.sock.send(req, udp.port, "127.0.0.1");
      const ack = await peer.nextPacket();
      expect(ack.data.byteLength).toBe(32); // strictly < 48B
      expect(ack.data.subarray(0, 16)).toEqual(Buffer.from(cTok));
      expect(ack.data[16]).toBe(0xfc);
      expect(ack.data.subarray(17, 25)).toEqual(Buffer.from(nonce));
      expect(ack.data[25]).toBe(4);
      expect(ack.data.readUInt16BE(26)).toBe(peer.sock.port);
      expect(Array.from(ack.data.subarray(28, 32))).toEqual([127, 0, 0, 1]);

      // Oversized 0xFB (>17B) ignored; exact 17B invokes onKeepalive with 0 reply bytes
      const badKa = new Uint8Array(18);
      badKa.set(cTok, 0);
      badKa[16] = 0xfb;
      peer.sock.send(badKa, udp.port, "127.0.0.1");
      await peer.expectNothing();
      expect(keepalives).toEqual([]);

      const ka = new Uint8Array(17);
      ka.set(cTok, 0);
      ka[16] = 0xfb;
      peer.sock.send(ka, udp.port, "127.0.0.1");
      await peer.expectNothing();
      expect(keepalives).toEqual(["c"]);
    } finally {
      peer.sock.close();
      udp.close();
    }
  });
});

describe("parseUdpAddress", () => {
  test("parses IPv4, unwraps IPv4-mapped IPv6, parses IPv6 with zones, rejects malformed", () => {
    expect(parseUdpAddress("203.0.113.5")).toEqual({ family: 4, bytes: Uint8Array.from([203, 0, 113, 5]) });
    expect(parseUdpAddress("::ffff:203.0.113.5")).toEqual({ family: 4, bytes: Uint8Array.from([203, 0, 113, 5]) });
    expect(parseUdpAddress("::FFFF:7f00:1")).toEqual({ family: 4, bytes: Uint8Array.from([127, 0, 0, 1]) });
    expect(parseUdpAddress("::1")).toEqual({
      family: 6,
      bytes: Uint8Array.from([0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1]),
    });
    expect(parseUdpAddress("2001:db8::1%en0")).toEqual({
      family: 6,
      bytes: Uint8Array.from([0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1]),
    });
    expect(parseUdpAddress("")).toBeNull();
    expect(parseUdpAddress("999.0.0.1")).toBeNull();
    expect(parseUdpAddress("2001::db8::1")).toBeNull();
    expect(parseUdpAddress("not-an-ip")).toBeNull();
  });
});

describe("BunUdpRelay token lookup", () => {
  test("tokens sharing their first word are told apart; an unregistered one with the same prefix is dropped", async () => {
    const udp = await BunUdpRelay.create({ port: 0, hostname: "127.0.0.1" });
    const mk = (tail: number) => {
      const t = new Uint8Array(16);
      t.set([0xde, 0xad, 0xbe, 0xef], 0); // the same first word for all of them
      t.fill(tail, 4);
      return t;
    };
    const [c1, h1, c2, h2, stray] = [mk(1), mk(2), mk(3), mk(4), mk(5)];
    udp.register("sid1", c1, h1, () => true);
    udp.register("sid2", c2, h2, () => true);
    const p1c = await udpPeer();
    const p1h = await udpPeer();
    const p2c = await udpPeer();
    const p2h = await udpPeer();
    try {
      const bind = (peer: Awaited<ReturnType<typeof udpPeer>>, tok: Uint8Array) =>
        peer.sock.send(Buffer.concat([Buffer.from(tok), Buffer.from([0xff])]), udp.port, "127.0.0.1");
      for (const [peer, tok] of [[p1c, c1], [p1h, h1], [p2c, c2], [p2h, h2]] as const) {
        bind(peer, tok);
        expect((await peer.nextPacket()).data[16]).toBe(0xfe);
      }
      const data = (tok: Uint8Array, text: string) => Buffer.concat([Buffer.from(tok), Buffer.from([0x01]), Buffer.from(text)]);
      p1c.sock.send(data(c1, "one"), udp.port, "127.0.0.1");
      p2c.sock.send(data(c2, "two"), udp.port, "127.0.0.1");
      const got1 = await p1h.nextPacket();
      const got2 = await p2h.nextPacket();
      expect(got1.data.subarray(0, 16)).toEqual(Buffer.from(h1));
      expect(got1.data.subarray(17).toString()).toBe("one");
      expect(got2.data.subarray(0, 16)).toEqual(Buffer.from(h2));
      expect(got2.data.subarray(17).toString()).toBe("two");
      // Same prefix, unknown token: silently dropped.
      p1c.sock.send(data(stray, "nope"), udp.port, "127.0.0.1");
      await p1h.expectNothing();
      await p2h.expectNothing();
      // Revoking one session leaves the other working.
      udp.unregister("sid1");
      p1c.sock.send(data(c1, "dead"), udp.port, "127.0.0.1");
      await p1h.expectNothing();
      p2c.sock.send(data(c2, "still"), udp.port, "127.0.0.1");
      expect((await p2h.nextPacket()).data.subarray(17).toString()).toBe("still");
    } finally {
      for (const p of [p1c, p1h, p2c, p2h]) p.sock.close();
      udp.close();
    }
  });
});

describe("P0/P1 audit regressions", () => {
  test("failed rc.accept (400) does not send orphan open/ready or register UDP tokens", async () => {
    const w = new World();
    const { platform, registered } = withDgram(w, 8444);
    const engine = new Engine(platform, parseConfig({}));
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true, "relay.test", true);

    const failingRc = {
      host: "relay.test",
      ip: "127.0.0.1",
      accept: () => new Response(JSON.stringify({ reason: "bad_request" }), { status: 400 }),
    };
    const r1 = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, failingRc);
    expect(r1.status).toBe(400);
    expect(host.texts.filter((t) => t.t === "open")).toHaveLength(0);

    // Valid connect followed by failed data upgrade must leave client unpaired and UDP unregistered.
    const r2 = await engine.start({ kind: "connect", hostId: key.hostId, ch: "media-dgram" }, w.requestCtx());
    expect(r2.status).toBe(200);
    const app = w.socks.at(-1)!;
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    const r3 = await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, failingRc);
    expect(r3.status).toBe(400);
    expect(registered.has(open.sid)).toBe(false);
    expect(app.texts.find((t) => t.t === "ready")).toBeUndefined();
    // Retry data upgrade with healthy rc must still succeed.
    const r4 = await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    expect(r4.status).toBe(200);
    expect(registered.has(open.sid)).toBe(true);
    expect(app.texts.find((t) => t.t === "ready")).toBeDefined();
  });

  test("ch=p2p enforces 30s hard max lifetime even with long idleTimeoutS", async () => {
    const w = new World();
    const { platform, registered } = withDgram(w, 8444);
    const engine = new Engine(platform, parseConfig({ policy: { limits: { sessionsPerHost: 4, idleTimeoutS: 600 } } }));
    const key = await newHostKey();
    const host = await connectHost(w, engine, key, true, "relay.test", true);

    await engine.start({ kind: "connect", hostId: key.hostId, ch: "p2p" }, w.requestCtx());
    const open = host.texts.filter((t) => t.t === "open").at(-1);
    const app = w.socks.at(-1)!;
    await engine.start({ kind: "data", hostId: key.hostId, sid: open.sid }, w.requestCtx());
    const data = w.socks.at(-1)!;
    expect(registered.has(open.sid)).toBe(true);

    w.t += 31_000;
    host.autoPing = w.t;
    app.autoPing = w.t;
    data.autoPing = w.t;
    await engine.onAlarm();
    await w.settle();
    expect(app.closedWith).toEqual([1000, "idle"]);
    expect(registered.has(open.sid)).toBe(false);
  });

  test("BunUdpRelay reflexOnly blocks 0xFF and invalid flow does not hijack bound peer address", async () => {
    const udp = await BunUdpRelay.create({ port: 0, hostname: "127.0.0.1" });
    const cTok = crypto.getRandomValues(new Uint8Array(16));
    const hTok = crypto.getRandomValues(new Uint8Array(16));
    udp.register("p2p-sid", cTok, hTok, () => false, undefined, { reflexOnly: true });

    const c2Tok = crypto.getRandomValues(new Uint8Array(16));
    const h2Tok = crypto.getRandomValues(new Uint8Array(16));
    udp.register("media-sid", c2Tok, h2Tok, () => true);

    const p1 = await udpPeer();
    const p2 = await udpPeer();
    const attacker = await udpPeer();
    try {
      // reflexOnly rejects 0xFF bind/echo
      p1.sock.send(Buffer.concat([Buffer.from(cTok), Buffer.from([0xff])]), udp.port, "127.0.0.1");
      await p1.expectNothing();

      // reflexOnly still answers valid 48B 0xFD
      const reflexReq = new Uint8Array(48);
      reflexReq.set(cTok, 0);
      reflexReq[16] = 0xfd;
      p1.sock.send(reflexReq, udp.port, "127.0.0.1");
      expect((await p1.nextPacket()).data[16]).toBe(0xfc);

      // Invalid flow (0x99) from attacker must NOT overwrite bound media peer address
      p1.sock.send(Buffer.concat([Buffer.from(c2Tok), Buffer.from([0xff])]), udp.port, "127.0.0.1");
      expect((await p1.nextPacket()).data[16]).toBe(0xfe);
      p2.sock.send(Buffer.concat([Buffer.from(h2Tok), Buffer.from([0xff])]), udp.port, "127.0.0.1");
      expect((await p2.nextPacket()).data[16]).toBe(0xfe);

      attacker.sock.send(Buffer.concat([Buffer.from(c2Tok), Buffer.from([0x99])]), udp.port, "127.0.0.1");
      await attacker.expectNothing();

      p2.sock.send(Buffer.concat([Buffer.from(h2Tok), Buffer.from([0x01]), Buffer.from("legit")]), udp.port, "127.0.0.1");
      const received = await p1.nextPacket();
      expect(received.data.subarray(17).toString()).toBe("legit");
      await attacker.expectNothing();
    } finally {
      p1.sock.close();
      p2.sock.close();
      attacker.sock.close();
      udp.close();
    }
  });
});
