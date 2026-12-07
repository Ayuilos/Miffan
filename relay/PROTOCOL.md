# Miffan Relay 协议 v1

本文是中转服务器（`relay/server`）、电脑端 connector（`relay/connector`）与 App（`workspace` 模块）三方的契约。设计背景见 [RELAY_PLAN.md](../docs/remote-screen/RELAY_PLAN.md)，测量依据见 [RELAY_R0.md](../docs/remote-screen/research/RELAY_R0.md)。

关键词"必须 / 不得 / 应当"按 RFC 2119 理解。

## 1. 角色与信任

| 角色 | 说明 | 信任 |
|---|---|---|
| relay | 配对 connector 与 App 的 WebSocket，转发帧，执行策略与计量 | **不可信**：看不到明文，不能冒充电脑或手机 |
| connector | 电脑上常驻，主动连 relay；把通过验证的会话接到本机 sshd | 持有电脑身份私钥 |
| App | 手机；经 relay 建 SSH | 持有设备私钥（Android Keystore，不可导出） |

端到端安全由两层保证，都不依赖 relay：

1. **会话层**：connector 在把字节交给 sshd 之前，用设备公钥验证 App 的签名（§5）。
2. **SSH 层**：App 校验固定的 SSH 主机密钥，SSH 本身加密。

relay 只做两类判断：访问码（部署者是否允许这个 connector/App 使用本中转）和策略（限速、配额）。

## 2. 标识

| 名称 | 定义 |
|---|---|
| host key | Ed25519 密钥对，connector 首次 `init` 时生成，私钥只存在电脑上 |
| `hostPub` | host key 公钥的 32 字节原始值 |
| `hostId` | `base32(SHA-256(hostPub))` 的前 26 个字符，小写、无填充（RFC 4648 字母表）。正则 `^[a-z2-7]{26}$` |
| device key | ECDSA P-256 密钥对，App 在 Android Keystore 中生成 |
| `devicePub` | device key 公钥的 SubjectPublicKeyInfo DER |
| `deviceId` | `base32(SHA-256(devicePub))` 的前 26 个字符，小写、无填充 |
| `sid` | relay 生成的会话 ID，16 个随机字节的小写十六进制（32 字符） |
| `nonce` | 32 个随机字节 |

二进制值在 JSON 和 URL 中一律用 **base64url 无填充** 编码（下文记作 `b64u`）。

## 3. HTTP 端点

relay 的基础地址记作 `BASE`（例如 `https://relay.miffan.ayuilos.me`），WebSocket 用对应的 `wss://`。

| 方法与路径 | 鉴权 | 用途 |
|---|---|---|
| `GET /v1/info` | 无 | 中转的能力、公开策略、入口候选 |
| `GET` (WS) 或 `POST` (Stream) `/v1/host` | 访问码（若需要）+ 主机签名 | connector 控制连接 |
| `GET` (WS) 或 `POST` (Stream) `/v1/host/{hostId}/session/{sid}` | `sid`（只有 connector 通过控制连接知道） | connector 的会话数据连接 |
| `GET` (WS) 或 `POST` (Stream) `/v1/connect/{hostId}?ch={control\|media\|media-dgram\|p2p}` | 访问码（若需要） | App 的会话连接 |
| `GET /v1/admin/stats` | `Authorization: Bearer <ADMIN_TOKEN>` | 部署者查看全局用量 |

访问码：`/v1/info` 的 `access` 为 `"token"` 时，connector 和 App 的 WebSocket 请求都必须带 `Authorization: Bearer <访问码>`，否则返回 401 `unauthorized`。`access` 为 `"open"` 时忽略该头。

### 3.1 `GET /v1/info`

```json
{
  "v": 1,
  "impl": "worker",
  "version": "1.0.0",
  "access": "open",
  "capabilities": { "dgram": "none", "stream": true },
  "policy": { …§6.1 的策略对象… },
  "edges": ["104.17.5.5", "104.19.8.8"]
}
```

- `impl`：`"worker"`（Cloudflare）或 `"bun"`（VPS）。
- `capabilities.dgram`：`"none"`（未开启数据报转发）或 `"udp"`（提供 §5.5 原生 UDP 数据报转发）。当为 `"udp"` 时，还包含 `"udpPort"`（`uint16`，服务端监听的 UDP 端口）以及可选 `"udpHost"`（字符串，未提供时取中转 URL 主机名）。
- `capabilities.p2p`：可选字符串；当服务端提供原生 UDP 数据报转发（`dgram == "udp"`）且支持 §5.6 / §5.7 P2P 信令与一方 UDP 反射地址探测时，为 `"udp"`；当服务端无 UDP 转发（例如 Cloudflare Workers 或未开启 UDP 的 Bun）但支持 `ch=p2p` 候选与动态直连信令时，为 `"signal"`。旧版中转不含此字段；未宣告 `capabilities.p2p` 时，两端不得发送 `ok` 之后的文本帧。
- `capabilities.p2pDgram`：可选布尔值；当服务端无 UDP 转发（`dgram == "none"`）但允许支持 `"p2pDgram": true` 的 connector 在 `ch=media-dgram` 上执行纯 P2P 直连信令（不分配中转 `udp` 令牌、禁止二进制帧、30 秒硬生命周期，见 §5.6）时，为 `true`。
- `capabilities.stream`：可选布尔值；为 `true` 时表示服务端支持 §3.3 的 HTTP 双向流传输（主要用于 HTTP/3 over QUIC / UDP，无需 WebSocket `Upgrade`）。
- `edges`：入口 IP 候选（IPv4 或 IPv6 文本），可为空。客户端按 §8 使用。

### 3.2 错误响应

WebSocket 升级或 HTTP 流建立前的拒绝一律是 HTTP 错误，正文为 JSON：

```json
{ "reason": "host_offline", "retryAfter": 30 }
```

`retryAfter`（秒）可选。原因码见 §9。连接建立之后的拒绝用关闭码（§9）。

客户端必须把**不是 JSON 或没有 `reason` 的错误响应**视为平台层拒绝（例如 Cloudflare 免费额度用完时的 1027 错误页），不得当作"电脑离线"。

### 3.3 双向 HTTP 流传输（HTTP/3 / QUIC 兼容）

为支持在 HTTP/3（QUIC over UDP）上直接建立全双工信道（无需 Extended CONNECT RFC 9220 或 WebSocket 升级头），当 `capabilities.stream` 为 `true` 时，三个连接端点同时支持 `POST` 双向字节流：

- **请求**：方法为 `POST`，请求头 `Content-Type: application/x-miffan-relay-v1`。
- **响应**：接受连接时返回 `200 OK`，`Content-Type: application/x-miffan-relay-v1`（及 `Cache-Control: no-store, no-transform`）；被拒绝时按 §3.2 返回非 200 HTTP 状态码与 JSON 错误体，不进入帧流。
- **连接前奏与反向代理冲洗**：客户端与服务端应当在建流后立即发送 5 字节前奏帧（type `0x00`，length `0`），使反向代理和 TLS/HTTP/3 栈立刻冲洗响应头，而不等待第一条应用帧。
- **帧格式**：请求体与响应体均由连续的帧组成，每帧为 5 字节头 + 载荷：
  - `byte 0`：帧类型
    - `0x00`：前奏 / 空操作帧（长度必须为 `0`；非 `0` 视为协议错误 `1008` 关闭）
    - `0x01`：UTF-8 文本帧（长度 `<= 4,096`；超长以 `4413` 关闭，非法 UTF-8 以 `1008` 关闭）
    - `0x02`：二进制帧（长度 `<= 65,536`；超长以 `4413` 关闭）
    - `0x08`：关闭帧（载荷为 `0` 字节，或 `2..125` 字节：`uint16 BE` 关闭码 + UTF-8 `reason`）
  - `bytes 1..4`：`uint32 BE` 载荷长度
- 同一会话的 connector 侧与 App 侧可以分别使用 WebSocket 或 HTTP 流（由 relay 透明桥接），上层握手、限速、保活与关闭码语义完全一致。

## 4. connector 控制连接

```
connector                          relay
   │ WS GET /v1/host?pub=<b64u hostPub>[&hint=<locationHint>]
   │ ───────────────────────────────▶
   │ ◀── {"t":"challenge","nonce":"<b64u>"}
   │ ── {"t":"auth","sig":"<b64u>"[,"dgram":true][,"p2p":true][,"p2pDgram":true]} ──▶
   │ ◀── {"t":"hello", …}            （或关闭 4401）
   │ ◀── {"t":"open", …}             （每个新会话一条）
   │ ── "ping"（每 30 秒）──▶  ◀── "pong"
```

- `pub`：`b64u(hostPub)`。relay 由它计算 `hostId`。
- `hint`：可选，只在该 `hostId` 的状态第一次创建时有意义（Cloudflare Durable Object 的 `locationHint`；Bun 实现忽略）。
- `签名`：`sig = Ed25519(hostKey, UTF8("miffan-relay/v1 host\n" + host + "\n" + nonce))`，其中 `host` 是请求的 `Host` 头的值（小写），`nonce` 是 challenge 中的 b64u 文本原样。支持 `ch=media-dgram` 的 connector 在 `auth` 中附带 `"dgram": true`，支持 §5.6 P2P 的 connector 可附带 `"p2p": true`，支持无 UDP 中转纯 P2P `ch=media-dgram` 信令的 connector 可附带 `"p2pDgram": true`。
- relay 必须在 10 秒内收到正确签名，否则关闭 4401。
- 同一 `hostId` 只保留一条控制连接：新连接**验签通过后**，旧连接以 4000 `replaced` 关闭。
- 首次出现的 `hostId` 受按来源 IP 的注册频率限制（策略 `access.registrationsPerIpPerDay`）：升级前检查，超出返回 429 `too_many_registrations`；只有**验签通过**后才计数并为它建立状态，未通过验签的连接不留下任何记录。IPv6 地址按 /64 前缀计数，IPv4 映射地址按其 IPv4 地址计数。

`hello`：

```json
{
  "t": "hello",
  "hostId": "…",
  "policy": { …§6.1… },
  "usage": { …§6.3… },
  "capabilities": { "dgram": "none", "stream": true }
}
```

`open`：

```json
{
  "t": "open",
  "sid": "…",
  "ch": "control",
  "pace": { "kbps": 1000, "burstKb": 2048 },
  "udp": { "port": 8444, "host": "relay.example.com", "token": "<b64u 16B hostToken>" }
}
```

仅当 `ch` 为 `"media-dgram"`（且中转开启 `dgram == "udp"`）或 `ch` 为 `"p2p"`（且中转开启 `dgram == "udp"`）时携带 `udp` 对象（`host` 可选）；非 UDP 中转的纯 P2P `ch=media-dgram` / `ch=p2p` 不含 `udp`。收到 `open` 后，connector 必须在 10 秒内打开会话数据连接（§5.1），否则 relay 以 4408 `host_timeout` 关闭 App 一侧。

relay 还可能发送：

```json
{ "t": "usage", "usage": { …§6.3… } }
```

在用量变化跨过阈值或预算状态改变时推送，connector 只用于状态显示。

未知的 `t` 必须忽略。文本 `ping` 由 relay 回复 `pong`，不得要求 connector 处理。

认证之后，connector 在控制连接上除文本 `ping` 外不得发送任何消息；relay 收到其他消息时以 1008 `bad_request` 关闭控制连接。

## 5. 会话

### 5.1 建立

```
App                         relay                         connector
 │ WS /v1/connect/{hostId}?ch=control
 │ ─────────────────────────▶ │  {"t":"open",sid,ch,pace} ─▶ │
 │                            │ ◀─ WS /v1/host/{hostId}/session/{sid}
 │ ◀─ {"t":"ready", …}        │                               │
 │ ◀──────────── 端到端握手（文本帧，relay 原样转发） ───────▶ │
 │ ◀══════════════ 二进制帧：SSH 字节 ═════════════════════▶ │ ⇄ 127.0.0.1:22
```

`ready`（relay 发给 App，之后 relay 不再主动向该会话发送文本）：

```json
{
  "t": "ready",
  "sid": "…",
  "ch": "control",
  "pace": { "kbps": 1000, "burstKb": 2048 },
  "capabilities": { "dgram": "none", "stream": true },
  "policy": { …§6.1… },
  "usage": { …§6.3… },
  "udp": { "port": 8444, "host": "relay.example.com", "token": "<b64u 16B clientToken>" }
}
```

- `capabilities`：与 `hello` 相同的能力对象（可选；旧版中转可省略，新客户端可据此立即感知新开启的 UDP 能力）。
- `udp`：仅当服务端开启原生 UDP 转发（`dgram == "udp"`）且 `ch` 为 `"media-dgram"` 或 `"p2p"` 时提供（`host` 可选；未提供时使用中转 URL 的主机名）；纯 P2P 模式（`dgram == "none"` 且 `p2pDgram == true`）省略该字段。
- `ch` 为 `"media-dgram"` 时，§5.2 的端到端握手仍在控制连接（WS / HTTP 流）上完成，`auth` 签名中的 `ch` 字段即为 `"media-dgram"`；但之后的音视频与输入控制数据不再走 WS 二进制帧，而是通过 §5.5 的原生 UDP 数据报通道或 §5.6 的纯 P2P 直连 UDP 通道传输。在带中转 UDP 模式下控制连接保持用于保活与关闭通知；在纯 P2P 模式下，双方打通直连后即关闭中转信令连接，释放 `sessionsPerHost` 名额。

`ready` 之后，relay **原样转发**两侧的文本帧和二进制帧，唯一例外是文本 `ping`：由 relay 直接回复 `pong`，不转发。

文本帧在 `ch=control` / `ch=media` 上只用于端到端握手（§5.2）：除 `ping` 外，每一侧在整个会话中最多发送 2 条文本帧（App 只需要 `auth`；connector 需要 `challenge` 和 `ok`/`denied`）。在 `ch=media-dgram` 与 `ch=p2p` 上，当服务端宣告 `capabilities.p2p` 时，允许每侧最多发送 16 条文本帧以携带 §5.6 / §5.7 的端到端签名 P2P 候选信令（未宣告 `capabilities.p2p` 的旧版中转仍保持 2 条上限，客户端不得越界）。`ch=p2p` 仅用于信令交换，不得发送二进制帧（否则以 `1008 bad_request` 关闭）。超出时 relay 以 1008 `bad_request` 关闭这一侧，并以 1000 `peer_closed` 关闭另一侧。转发的文本帧计入字节数，但不算活动（§5.3 空闲、§6.3 活跃分钟）。

### 5.2 端到端握手

在任何二进制帧之前：

1. connector → App：`{"t":"challenge","v":1,"nonce":"<b64u>"}`
2. App → connector：

   ```json
   { "t": "auth", "device": "<b64u devicePub>", "sig": "<b64u>" }
   ```

   `sig` 为 ECDSA P-256 / SHA-256 的 DER 签名，签名内容：

   ```
   UTF8("miffan-relay/v1 session\n" + hostId + "\n" + sid + "\n" + ch + "\n" + nonce)
   ```

3. connector 验证：`deviceId(device)` 在本机允许列表中，且签名正确。
   - 通过：`{"t":"ok"}`，然后连接本机目标（§7）并开始双向转发二进制帧。
   - 不通过：`{"t":"denied","reason":"unknown_device"}` 或 `"bad_signature"`，然后以 4403 关闭。
4. App 在收到 `ok` 之前不得发送二进制帧；connector 在发出 `ok` 之前收到二进制帧，必须以 4403 关闭。
5. connector 必须对失败做退避，但退避**只能拒绝本来就会失败的请求**：允许列表中的设备只要签名正确，就必须放行，不受任何失败计数影响（设备公钥和 `hostId` 都不是秘密，否则任何人都能靠故意失败把主人锁在门外）。
   - 全部请求一分钟内失败 20 次后，未知设备和无法解析的 `auth` 一律拒绝 1 分钟。
   - 同一已配对 `deviceId` 一分钟内签名错误 5 次后，该设备名下的错误签名拒绝 5 分钟。
   - 退避期间的拒绝以 `{"t":"denied","reason":"busy"}` 回复。
6. connector 发出 `challenge` 后最多等 5 秒；收不到 `auth` 就关闭会话（它在 relay 上占着该电脑的一个会话名额）。

`sid` 由 relay 随机生成并进入签名，因此签名不能在其他会话中重放；`nonce` 由 connector 生成，relay 无法预先构造。

### 5.3 转发与帧

- 二进制帧不超过 65,536 字节，文本帧不超过 4,096 字节；超出时 relay 以 4413 关闭。
- 每个方向在任意 10 秒内最多 6,000 帧（文本和二进制合计，`ping` 不算）；超出时 relay 以 4429 `rate_limited` 关闭整条会话（§6.2）。
- 发送方应当把小块数据攒成较大的帧（平台按帧计费，见 §6.2），同时不拖慢交互：
  - 满 16 KiB 立即发出；
  - 链路空闲后的第一批数据（例如按键回显）：连续 2 ms 没有新数据就立即发出，最晚在第一个字节到达后 10 ms 发出；
  - 数据连续流动时（距上一帧不到 25 ms），每帧最多再攒 40 ms。
  - 旧版发送方"少于 16 KiB 时最多再等 10 ms"的做法仍然合规，只是帧数更多。
- 一侧关闭（任意关闭码），relay 必须以 1000 `peer_closed` 关闭另一侧。
- 会话连续 `policy.limits.idleTimeoutS` 秒没有二进制帧时，relay 以 1000 `idle` 关闭（文本 `ping` 不算活动）。

### 5.4 保活

- 两侧都应当每 30 秒发送一次文本 `ping`。relay 必须在不唤醒会话状态的前提下回复 `pong`（Cloudflare 实现使用 WebSocket auto-response）。
- **存活判定**：一条连接超过一定时间既没有 `ping` 也没有二进制帧，relay 就把它视为已消失（电脑睡眠、手机切换网络时，TCP 连接往往不会正常关闭）。电脑一侧（控制连接，以及会话中 connector 的数据连接）为 **75 秒**；会话中 App 一侧为 **150 秒**，因为手机锁屏休眠时不发 `ping`，锁屏两分钟左右回来时会话应当还在。relay 只在本来就醒着的时候检查（新会话请求、已到期的 alarm），不为此额外唤醒：
  - 控制连接：视为电脑离线，以 4404 `host_offline` 关闭；新会话请求直接得到 404 `host_offline`，而不是等 10 秒后的 `host_timeout`。
  - 会话：任一侧消失，就以 1000 `peer_closed` 关闭整条会话，并且不再占用 `sessionsPerHost` 的名额。
  - 因此连接两侧的 `ping` 间隔不得超过 30 秒（电脑一侧的 75 秒允许丢一次）。
- App 在经 relay 的 SSH 会话上不应当启用 SSH 层保活（JSch `ServerAliveInterval`）。

### 5.5 原生 UDP 数据报转发（`ch=media-dgram`）

当服务端宣告 `capabilities.dgram == "udp"` 且在线 connector 在 `auth` 中宣告 `"dgram": true` 时，App 可请求 `ch=media-dgram` 会话用于 Sunshine 高性能串流。

#### 报文格式

每个发往或来自中转 UDP 端口（`capabilities.udpPort`）的数据报格式为：

```text
[0..15]  16 字节会话令牌（App 持 clientToken，connector 持 hostToken）
[16]     1 字节流标识 flow
[17..N]  载荷字节（总包长 17..2048 字节）
```

`flow` 取值：

| `flow` | 方向 / 用途 | 电脑端本机目标（仅 `127.0.0.1`） |
|---|---|---|
| `0x01` | Sunshine 视频 RTP / FEC 数据与回包 | `127.0.0.1:47998` |
| `0x02` | Sunshine ENet 控制 / 键鼠输入 | `127.0.0.1:47999` |
| `0x03` | Sunshine 音频 RTP / ping | `127.0.0.1:48000` |
| `0xFA` | 纯 P2P 数据报主动关闭通知（总长固定 17 字节：仅 16B `c2hToken` + `0xFA`，由 App 在直连关闭时发给主机，连续发送最多 3 次）；主机收到后立即释放本机 Sunshine UDP 流 | 仅直连 |
| `0xFB` | P2P 备用中转保活（总长固定 17 字节：仅 16B 令牌 + `0xFB`，由客户端/主机发给 relay）；刷新发送方 NAT 映射并重置会话 `idleTimeoutS`（不计媒体字节、活跃分钟或消息数，且不产生任何回复字节） | 不转发 |
| `0xFC` | 反射地址回显（由 relay 发回发送端，严格零放大 `respLen < reqLen`：`[0..15]` 令牌、`[16]` `0xFC`、`[17..24]` 回显 8B nonce、`[25]` 地址族 `4`/`6`、`[26..27]` 观测端口 `uint16 BE`、`[28..31]` 4B IPv4 总长 32B 或 `[28..43]` 16B IPv6 总长 44B；IPv4 映射 IPv6 `::ffff:a.b.c.d` 必须解包为 `family=4`） | 不转发 |
| `0xFD` | 反射地址探测（总长 `48..64` 字节：`[0..15]` 令牌、`[16]` `0xFD`、`[17..24]` 8B 随机 nonce、`[25..len-1]` 零填充）；绑定发送方地址并触发 `0xFC` 回显 | 不转发 |
| `0xFF` | 绑定 / 探测 / NAT 保活（载荷 `0..16` 字节，由客户端发给 relay） | 不转发 |
| `0xFE` | 探测回显（由 relay 发回发送端，原样带回 `0xFF` 的令牌与 `0..16` 字节载荷） | 不转发 |

#### 绑定、防放大与转发规则

- **地址绑定与防放大**：relay 不根据控制连接的来源 IP 预设数据报目标地址。当且仅当携带合法 `clientToken` 或 `hostToken` 的数据报（`0xFF` 或 `0x01..0x03`）到达时，relay 记录该侧最新的 `(address, port)`（允许手机切网或 NAT 重绑定后无缝切换）。对端尚未绑定地址前，发往该对端的数据报静默丢弃；未知令牌静默丢弃，不产生任何响应字节。
- **零放大探测**：`0xFF` 载荷上限 16 字节，relay 原地将 `flow` 改写为 `0xFE` 后直接发回原 `(address, port)`，响应字节数与请求完全相等（最多 33 字节）。App 与 connector 均应当通过 `0xFF`/`0xFE` 验证 UDP 端口可达性后再开始媒体流传输，并每 15 秒发送一次空的 `0xFF` 维持 NAT 映射。
- **原地令牌替换与非阻塞转发**：转发 `0x01`/`0x02`/`0x03` 时，relay 将报文头部的发送方 16 字节令牌原地替换为对端令牌，经 `media` 通道令牌桶监督后转发给对端已绑定的 `(address, port)`。
- **限速、计量与生命周期**：
  - 字节率限制与 `ch=media` 共用 `policy.media` 的 `kbps` / `burstKb` 与 1.5 倍突发窗口，但帧率上限为 `0`（不限 UDP 包数）。**超速的数据报直接静默丢弃**，不关闭会话控制连接。
  - 仅 `0x01`/`0x02`/`0x03` 成功转发的数据报计入该电脑 `media` 流量与活跃分钟并重置 `idleTimeoutS`（不计入 `hostDailyMessages` / `globalDailyRequests`）；`0xFF`/`0xFE` 与 `0xFD`/`0xFC` 探测不计流量也不重置 `idleTimeoutS`；`0xFB` 仅在 P2P 直连活跃期间刷新 `idleTimeoutS` 与 NAT 映射，不计流量、活跃分钟或消息数。
  - 会话控制连接关闭、空闲超时、或 `media` 配额 / 全局预算耗尽时，relay 关闭控制连接并立即注销 `clientToken` 与 `hostToken`。

### 5.6 端到端认证的 P2P 直连升级（`ch=media-dgram`）

在不可信中转模型（§1）下，`ch=media-dgram` 会话支持两种 P2P 模式：
- **带中转回退模式**（`capabilities.p2p == "udp"` 且 `capabilities.dgram == "udp"`）：可在不依赖任何第三方 STUN 服务器的前提下升级为端到端认证的 UDP P2P 直连，绕过中转媒体带宽上限与配额；打洞失败或直连中断时无缝回退至 §5.5 的中转路径。
- **纯 P2P 信令模式**（`capabilities.dgram == "none"` 且 `capabilities.p2pDgram == true`，且 connector 在主机 `auth` 中宣告 `"p2pDgram": true`）：服务端将 `ch=media-dgram` 按 `control` 通道准入与计量（不受 `policy.media.allowed == false` 或 `budget == "media_paused"` 影响），`open`/`ready` 不含 `udp` 字段，禁止二进制帧（收到以 `1008 bad_request` 关闭），并强制 30 秒最大信令生命周期。两端完成端到端握手与候选交换并打通 UDP P2P 直连后立即关闭中转信令连接，释放 `sessionsPerHost` 名额且零媒体流量经过中转；直连生命周期由端到端 3 秒 `PUNCH_PING` 保活、12 秒静默超时以及 App 关闭时发送的 `[c2hToken | 0xFA]` 报文共同维护。

旧版中转、connector 或 App 忽略未知字段，保持 100% 向后兼容；若非 UDP 中转上在线 connector 未宣告 `"p2pDgram": true`，服务端仍返回 `403 dgram_disabled`。

#### 1. 端到端密钥协商（绑定主机与设备身份）

- **connector → App（`challenge` 扩展字段）**：当 `ch == "media-dgram"` 且中转宣告 `capabilities.p2p`（`"udp"` 或纯 P2P 模式下的 `"signal"` + `p2pDgram == true`）时，connector 生成临时 X25519 密钥对 `(hostEphPriv, hostEphPub)`，并用永久 Ed25519 `hostKey` 签发：
  - `hostTranscript = UTF8("miffan-relay/v1 p2p-host\n" + hostId + "\n" + sid + "\n" + ch + "\n" + nonce + "\n" + b64u(hostEphPub))`
  - `hostSig = Ed25519(hostPriv, hostTranscript)`
  - 在 `challenge` 中附带可选字段 `"hostPub": "<b64u 32B>"`、`"ephPub": "<b64u 32B>"`、`"hostSig": "<b64u 64B>"`。
  - App 必须校验 `hostId(hostPub) == expectedHostId` 且 `Ed25519.Verify(hostPub, hostTranscript, hostSig)` 通过；若字段存在但校验失败，必须视为篡改并以 `bad_signature` 拒绝会话。
- **App → connector（`auth` 扩展字段）**：校验 `challenge` 通过后，App 生成临时 X25519 密钥对 `(clientEphPriv, clientEphPub)`，保留 v1 `sig` 不变，并用 Android Keystore ECDSA P-256 `deviceKey` 签发：
  - `clientTranscript = UTF8("miffan-relay/v1 p2p-client\n" + hostId + "\n" + sid + "\n" + ch + "\n" + nonce + "\n" + b64u(hostEphPub) + "\n" + b64u(clientEphPub))`
  - `p2pSig = ECDSA-P256-SHA256(devicePriv, clientTranscript)`（DER）
  - 在 `auth` 中附带 `"ephPub": "<b64u 32B>"`、`"p2pSig": "<b64u DER>"`。
  - connector 用允许列表中的设备公钥验证 `p2pSig`；若存在字段但验签失败，以 `denied (bad_signature)` + `4403` 关闭。
- **密钥派生（HKDF-SHA256，RFC 5869）**：
  - `IKM = X25519(ephPriv, peerEphPub)`（32 字节；必须拒绝全零共享密钥）。
  - `salt = SHA-256(UTF8(hostId + "\n" + sid + "\n" + ch + "\n" + nonce))`。
  - `info = UTF8("miffan-p2p/v1")`。
  - 输出 64 字节 `OKM`：`c2hToken = OKM[0..15]`（App → 主机直连令牌）、`h2cToken = OKM[16..31]`（主机 → App 直连令牌）、`punchMacKey = OKM[32..63]`（信令与打洞 MAC 密钥）。中转无法得知以上任意密钥或直连令牌。

#### 2. 候选地址信令（`{"t":"p2p",...}`）

`ok` 之后，两端使用**未连接（unconnected）双栈 UDP 套接字**，在带中转 UDP 模式下通过中转的 `0xFD`/`0xFC` 观测自身外网反射地址（`kind = "srflx"`），并枚举本机可用 LAN/Tailscale/IPv6 地址（`kind = "host"`）；纯 P2P 模式跳过 `0xFD`/`0xFC` 探测，直接交换 `host` 候选并依赖对端打洞包中的 `prflx`。候选经会话控制连接发送：

```json
{
  "t": "p2p",
  "cands": [
    { "ip": "192.168.1.42", "port": 54321, "kind": "host" },
    { "ip": "203.0.113.5", "port": 41002, "kind": "srflx" }
  ],
  "mac": "<b64u 32B HMAC-SHA256>"
}
```

- `mac = HMAC-SHA256(punchMacKey, UTF8("miffan-p2p/v1 cands\n" + role + "\n" + canonicalCands))`，其中发送方为 connector 时 `role = "h"`、为 App 时 `role = "c"`，`canonicalCands` 将 `cands` 按顺序格式化为 `"${kind}|${ip}|${port}"` 并以 `"\n"` 连接（空数组为空串）。
- 接收方必须恒定时间验证 `mac`，最多接受 12 条合法候选，过滤未指定、多播、链路本地及（非回环中转测试场景下的）回环地址，防止不可信中转注入任意受害者地址触发反射攻击。

#### 3. UDP 打洞报文与路径切换（RFC 9443 兼容）

打洞报文固定 **53 字节**（首字节 `0x10`，满足 `(byte[0] & 0x40) == 0`，与后续 QUIC 数据报无冲突，且严格零放大）：

```text
[0..3]   4B 魔数：0x10, 'M'(0x4D), 'F'(0x46), 'P'(0x50)
[4]      1B 类型：0x01 = PUNCH_PING，0x02 = PUNCH_PONG
[5..12]  8B sessionTag = SHA-256(punchMacKey || UTF8("tag"))[0..7]
[13..20] 8B 随机 nonce（PUNCH_PONG 原样回显）
[21..52] 32B HMAC-SHA256(punchMacKey, pkt[0..20] || dirByte)
         （App 发送时 dirByte = 'C' 0x43；connector 发送时 dirByte = 'H' 0x48）
```

- 收到合法 `PUNCH_PING` 时，受限速（最多 20 次/秒）立即向来源地址回发 `PUNCH_PONG` 并将其记为对端反射候选（`prflx`）；收到匹配己方待确认 `nonce` 的合法 `PUNCH_PONG` 后，确认双向可达并计算 RTT，将发送路径切换为 P2P 直连。
- **直连媒体传输与无缝回退**：
  - 直连媒体报文复用 17 字节头（App → 主机用 `c2hToken`，主机 → App 用 `h2cToken`，`[16]` 为 `0x01`/`0x02`/`0x03`），connector 在直连路径上**跳过中转媒体限速桶**。
  - 两端接收端同时接受直连令牌与中转令牌，切换无丢帧。
  - 带中转回退模式下：直连期间每秒向对端发送 1 次 `PUNCH_PING` 维持 NAT 映射；连续 2.5 秒未收到任何直连媒体或有效打洞响应时立即切回备用中转路径，并自动尝试重新打洞；直连活跃期间每 15 秒向中转发送 17 字节 `0xFB`（连同 `0xFF` NAT 保活），确保中转空闲超时不会误关会话，同时不消耗中转流量与活跃分钟配额。
  - 纯 P2P 模式下：不发送 `0xFF`/`0xFB`；直连期间每 3 秒发送 1 次 `PUNCH_PING`，连续 12 秒未收到任何直连包即直接终止会话；App 正常关闭时向对端发送 3 次 17 字节 `[c2hToken | 0xFA]` 通知立即释放主机本机端口与槽位。

### 5.7 主机级 P2P QUIC 隧道与动态直连发现（`ch=p2p`）

`ch=p2p` 是面向主机级多路复用 P2P QUIC 隧道与动态直连发现的短生命周期信令通道，可在 Bun（`capabilities.p2p == "udp"`）与 Cloudflare Workers（`capabilities.p2p == "signal"`）上同时工作：

- **准入与计量**：`ch=p2p` 按 `control` 通道计量，不受 `policy.media.allowed == false` 或 `budget == "media_paused"` 影响；若在线 connector 未在主机 `auth` 中宣告 `"p2p": true`，relay 以 `403 p2p_unsupported` 拒绝。当 `capabilities.p2p == "udp"` 时，`open` 与 `ready` 同样附带临时 `udp` 令牌以便执行 `0xFD`/`0xFC` 反射地址探测；在 `"signal"` 中转上省略 `udp`，两端直接交换局域网 / Tailscale / IPv6 `host` 候选与签名 `sshPort`。
- **端到端 mTLS 证书钉扎**：
  - connector 生成临时自签 ECDSA P-256 QUIC 服务端证书（SHA-256 指纹 `hostCert`），在 `challenge` 中附带 `"hostPub"`、`"ephPub"`、`"hostCert"`（b64u 32B）与 `"hostSig"`，签名内容为 `UTF8("miffan-relay/v1 p2p-host\n" + hostId + "\n" + sid + "\n" + ch + "\n" + nonce + "\n" + b64u(hostEphPub) + "\n" + b64u(hostCert))`。
  - App 生成临时自签 ECDSA P-256 QUIC 客户端证书（SHA-256 指纹 `clientCert`），在 `auth` 中附带 `"ephPub"`、`"clientCert"`（b64u 32B）与 `"p2pSig"`，签名内容为 `UTF8("miffan-relay/v1 p2p-client\n" + hostId + "\n" + sid + "\n" + ch + "\n" + nonce + "\n" + b64u(hostEphPub) + "\n" + b64u(clientEphPub) + "\n" + b64u(hostCert) + "\n" + b64u(clientCert))`。
  - 双方按 §5.6 相同 HKDF-SHA256 派生 `punchMacKey` 与 `sessionTag`。
- **签名候选与动态 SSH 端口宣告**：connector 在 `{"t":"p2p","cands":[...],"sshPort":22,"mac":"..."}` 中附带本机 SSH 端口（若 `sshPort > 0`，MAC 原文在 `canonicalCands` 后追加 `"\nssh:" + sshPort`）。App 验签后可将合法 `"host"` 候选的 `(ip, sshPort)` 缓存为该网络下的动态直连 SSH 地址（即使 Workers 无 UDP 也可实现局域网/Tailscale/IPv6 自动直连）。
- **RFC 9443 复用与零中转占用**：双方在同一未连接双栈 UDP 套接字上使用 §5.6 的 53 字节 `0x10 'M' 'F' 'P'` 打洞报文（首字节 `0x10`，满足 `(byte[0] & 0x40) == 0`）与 QUIC（ALPN `"miffan-p2p-v1"`，TLS 1.3 mTLS 双向校验 `hostCert` / `clientCert` 指纹）共存。QUIC 连接建立后（或 15 秒超时），双方立即关闭 `ch=p2p` 中转会话，释放 `sessionsPerHost` 名额；每条 QUIC 双向流直接桥接至 connector 配置的本机 `target`（`127.0.0.1:22`），供 SSH / SFTP / 大文件导出 / VNC / RDP 多路复用。

## 6. 策略、限速与计量

### 6.1 策略对象

`/v1/info`、`hello`、`ready` 中的 `policy` 结构相同：

```json
{
  "access": { "mode": "open", "registrationsPerIpPerDay": 5 },
  "control": { "kbps": 1000, "burstKb": 2048 },
  "media": { "allowed": true, "kbps": 4000, "burstKb": 4096 },
  "limits": { "sessionsPerHost": 4, "idleTimeoutS": 900 },
  "quotas": {
    "hostDailyMb": 500,
    "hostDailyActiveMin": 0,
    "hostMonthlyControlMb": 2048,
    "hostMonthlyMediaMb": 10240,
    "hostDailyMessages": 0
  },
  "budget": { "globalDailyMb": 0, "globalDailyActiveHours": 0, "globalDailyRequests": 0, "mediaReserve": 0.3 }
}
```

数值 `0` 表示不限。字段缺失按不限处理；客户端必须忽略未知字段。

`quotas.hostDailyMessages` 是每台电脑每个 UTC 日的消息配额：该电脑所有会话中 relay 收到的帧（文本和二进制，`ping` 除外）合计。

`budget.globalDailyRequests` 是全局每日"平台请求数"预算，按 Cloudflare 的计费口径由 relay 自行估算：收到的 WebSocket 消息（`ping` 除外）每 20 条计 1 次，每次接受的 WebSocket 升级、每次 alarm、每次对全局预算服务的调用各计 1 次。与其他全局预算一样，剩余低于 `mediaReserve` 时进入 `media_paused`，用完时为 `closed`（§6.4）。

### 6.2 限速

- **发送方自行限速**：App 对上行、connector 对下行，按 `pace`（控制通道取 `control`，画面通道取 `media`）用令牌桶限速。
- **relay 监督**：对每个会话的每个方向统计最近 10 秒转发的二进制字节数；超过 `(kbps × 10 / 8 × 1000) + burstKb × 1024` 的 1.5 倍时，以 4429 `rate_limited` 关闭该会话。同一窗口内的帧数（文本和二进制合计）超过 6,000 时同样关闭：平台对每条收到的消息计费，帧数和字节数一样需要上限。
- 因此把画面流量标成 `control` 的会话，要么被发送方限速到不可用，要么被 relay 关闭。

### 6.3 计量与用量对象

relay 按 `hostId` 记录：

- 每个 UTC 日、每个通道的转发字节数（两个方向合计）；
- 每个 UTC 日的**活跃分钟数**：该电脑任一会话转发过二进制帧的不同 UTC 分钟数；
- 每个 UTC 日的**消息数**：该电脑所有会话中 relay 收到的帧数（`ping` 除外）；
- 每个 UTC 月、每个通道的字节数。

日与月都按 UTC 划分（与 Cloudflare 免费额度的重置时间一致，北京时间 8 点）。

```json
{
  "day": "2026-11-01",
  "month": "2026-11",
  "dayMb": 120.5,
  "dayActiveMin": 14,
  "monthControlMb": 300.2,
  "monthMediaMb": 3100.0,
  "dayMessages": 182000,
  "budget": "ok",
  "resetsAt": "2026-11-02T00:00:00Z"
}
```

`dayMessages` 是当天的消息数（较旧的 relay 不提供此字段）。`budget`：`"ok"`、`"media_paused"`（任一全局预算——流量、活跃时长、请求数——剩余低于 `mediaReserve`）、`"closed"`（任一全局预算用完）。

relay 只记录 `hostId`、字节数、分钟数与时间。不得记录帧内容；来源 IP 只用于注册频率限制，不得落盘超过一天。

### 6.4 执行

新会话请求按以下顺序检查，命中即拒绝：

| 条件 | 拒绝 |
|---|---|
| 访问码不符 | 401 `unauthorized` |
| `ch` 非法 | 400 `bad_request` |
| 电脑不在线 | 404 `host_offline` |
| `ch=media-dgram` 且中转已启用 `dgram="udp"` 但在线 connector 未声明 `dgram: true` | 403 `dgram_unsupported` |
| `ch=media-dgram` 且中转未启用 `dgram="udp"` 且在线 connector 未声明 `p2pDgram: true` | 403 `dgram_disabled` |
| `ch=p2p` 且在线 connector 未声明 `p2p: true` | 403 `p2p_unsupported` |
| 按 `media` 计量的会话（`ch=media`，以及 `dgram="udp"` 的 `ch=media-dgram`）且 `media.allowed=false` | 403 `media_disabled` |
| 全局预算 `closed` | 503 `relay_busy` |
| 按 `media` 计量的会话且全局预算 `media_paused` | 503 `relay_busy` |
| 该电脑任一日/月配额用完 | 429 `quota_exhausted`（`retryAfter` 到重置时间） |
| 该电脑会话数已达上限 | 429 `too_many_sessions` |

会话进行中配额或预算耗尽：画面会话（`media` 与 `media-dgram`）以 4429 `quota_exhausted` / 4503 `relay_busy` 关闭并立即注销对应 UDP 令牌；控制会话允许继续到自然结束，但不得开新会话。例外是 `hostDailyMessages`：它用完时，该电脑**所有**正在进行的会话（控制和画面）都以 4429 `quota_exhausted` 关闭，超出配额的那一帧不转发；只影响这台电脑，控制连接保持在线并收到 `usage` 推送。

## 7. connector 的转发目标

- TCP 流会话（`control`、`media`）只能转发到 connector 配置的目标，默认 `127.0.0.1:22`。
- UDP 数据报会话（`media-dgram`）仅转发到本机 `127.0.0.1` 的 Sunshine UDP 端口：`47998`（视频 `flow=0x01`）、`47999`（控制 `flow=0x02`）与 `48000`（音频 `flow=0x03`）。
- connector 不得根据 relay 或 App 发来的任何内容改变目标；v1 没有"指定目标"的消息。
- 经 `control` / `media` 转发的 VNC、RDP 及 Sunshine 控制信令/RTSP（TCP 47984/47989/48010）仍通过 SSH direct-tcpip 通道到达本机服务。

## 8. 入口优选

`/v1/info.edges` 非空时：

1. 客户端把每个候选 IP 与默认 DNS 结果放在一起，并行测量到 `BASE` 主机名的 TCP + TLS 握手时间（SNI 与证书校验都使用 `BASE` 的主机名）。
2. 选最快者建立连接，失败时按测速顺序回退，最后回退到默认 DNS。
3. 结果缓存不超过 1 小时，网络变化（Wi-Fi ↔ 移动数据）时立即作废。
4. connector 第一次注册（`hostId` 尚无状态）前必须先做入口优选，并按选中入口所在区域带上 `hint`；区域由一次 `GET /cdn-cgi/trace` 的 `colo` 映射得到（实现自带映射表，未知时不带 `hint`）。

## 9. 原因码与关闭码

| reason | HTTP | WS 关闭码 | 含义 |
|---|---|---|---|
| `bad_request` | 400 | 1008 | 路径、参数或消息格式错误；WebSocket 上：`ready` 之前发帧、握手之外的文本帧、已认证控制连接上的非 `ping` 消息 |
| `unauthorized` | 401 | 4401 | 访问码错误，或主机签名错误/超时 |
| `media_disabled` | 403 | — | 本中转不提供画面通道 |
| `dgram_disabled` | 403 | — | 本中转未开启 UDP 数据报转发 |
| `dgram_unsupported` | 403 | — | 在线电脑的 connector 版本过旧，不支持 `media-dgram` |
| `p2p_unsupported` | 403 | — | 在线电脑的 connector 版本过旧，不支持 `ch=p2p` 直连协商 |
| `denied` | — | 4403 | connector 拒绝了设备（端到端握手失败） |
| `host_offline` | 404 | 4404 | 电脑的 connector 不在线；WebSocket 上：控制连接超过 75 秒没有 `ping`（§5.4） |
| `host_timeout` | — | 4408 | connector 没有及时接起会话 |
| `frame_too_large` | — | 4413 | 帧超出大小限制 |
| `quota_exhausted` | 429 | 4429 | 该电脑的配额用完 |
| `too_many_sessions` | 429 | — | 该电脑会话数已达上限 |
| `too_many_registrations` | 429 | — | 来源 IP 注册新电脑过于频繁 |
| `rate_limited` | — | 4429 | 会话超出限速 |
| `relay_busy` | 503 | 4503 | 全局预算收紧或用完 |
| `replaced` | — | 4000 | 同一电脑的新控制连接取代了旧连接 |
| `backpressure` | — | 1013 | 接收方读得太慢，relay 为它缓冲的数据超过上限（Bun 实现为每条连接 4 MiB）；另一侧随后以 1000 `peer_closed` 关闭 |
| `peer_closed` / `idle` | — | 1000 | 对端关闭 / 会话空闲超时 |

WebSocket 关闭时，`reason` 字段携带上表中的原因码文本。

## 10. 版本

- 路径前缀 `/v1` 标识协议主版本；不兼容的修改使用 `/v2`，relay 应当同时支持旧版本一段时间。
- 同一主版本内只做向后兼容的增加：新增字段、新增消息类型、新增原因码。接收方必须忽略未知字段和未知消息类型，未知原因码按"连接失败"处理并原样显示。
