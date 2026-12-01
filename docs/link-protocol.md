# Cogito 链路协议 v1

Cogito 跑在玩家自己的电脑上，那台电脑常常没有公网 IP。所以连接由 Cogito 主动发起：Cogito 是 WebSocket 客户端，agent 那一侧是 WebSocket 服务器。连接建立后一直保持：

- 服务端随时可以调用 Cogito 的工具：查状态、下目标、追加说明、取截图。
- Cogito 主动推送事件：目标开始和结束、控制权变化、死亡等。目标的结局（`goal_end`）在 Cogito 记下它的片刻之内写到盘上，一直保留到服务端确认收到为止，断线和游戏重启都不会丢；万一丢了（发件箱满了，或者写盘之前进程就被强行结束），握手时的对账（§5.5）还能补上，前一种情况还会有 `gap` 事件说明。
- 链路关着的时候，Cogito 什么事件都不记。这期间结束的目标，只能在下次连上时从 `summary.ended` 和 `get_goal` 得知。

这份协议只规定线上怎么收发。服务端收到事件后要不要唤醒 agent、怎么唤醒，由服务端自己决定。

本文里的"必须""应当"是规范性的，示例里的值都是虚构的。

## 1. 消息格式

- 每个 WebSocket 文本帧装一条 JSON-RPC 2.0 消息，不用批量。服务端应当发文本帧；收到二进制帧时，Cogito 按 UTF-8 文本解码，和文本帧一样处理。
- 和工具有关的消息，与 MCP 2025-06-18 的写法完全一样：`initialize`、`notifications/initialized`、`ping`、`tools/list`、`tools/call`、`notifications/cancelled`；工具的结果是 MCP 的 `CallToolResult`。服务端可以复用 MCP 的类型定义，但 `cogito/` 开头的消息不要交给 MCP SDK 处理（§9）。
- Cogito 自己的消息都以 `cogito/` 开头：`cogito/event`（Cogito → 服务端），`cogito/ack` 和 `cogito/notify`（服务端 → Cogito）。
- **Cogito 从不发 JSON-RPC 请求**，只回响应、发通知。服务端不需要处理来自 Cogito 的请求。
- 收到不认识的请求，Cogito 回 `-32601`；不认识的通知直接忽略。
- 请求的 `id` 由服务端决定，数字或字符串都行，Cogito 原样带回。读不出 `id` 的消息（不是 JSON，或者不是对象）得不到回复，因为 MCP 不允许 `id` 为 `null`；Cogito 只在日志里记一笔。
- 通知不带 `id`。带着 `"id": null` 的已知通知（`notifications/initialized`、`notifications/cancelled`、`cogito/ack`、`cogito/notify`），Cogito 也照通知处理。
- 服务端必须忽略不认识的事件种类和字段。v1 以后加的东西都靠这一条兼容。

| 方向 | 请求 | 通知 |
|---|---|---|
| 服务端 → Cogito | `initialize`、`ping`、`tools/list`、`tools/call` | `notifications/initialized`、`notifications/cancelled`、`cogito/ack`、`cogito/notify` |
| Cogito → 服务端 | 无 | `cogito/event` |

## 2. 建立连接

### 2.1 地址

在 Cogito 的链路设置里填写，例如 `wss://agent.example.com/cogito`。

- `wss://` 加密，`ws://` 不加密。两种都能连任何地址，用哪种由玩家决定，Cogito 不拒绝。
- `ws://` 连本机以外的地址时，token 和所有消息在网络上都是明文：路上的人能看到它们，能改包的人还能冒充服务端给 AI 下目标。Cogito 照常连接，只在链路设置界面和屏幕右上角的链路标签上标出"明文"，并在日志里提醒一次。"本机"按地址的写法判断，不解析主机名：`localhost`、`127.x.x.x` 和 `::1`。
- 服务端最好提供 `wss://`，或者告诉玩家怎么走 Tailscale 这样的私有网络；但不要因为连接是明文就拒绝它，选择在玩家。
- Cogito 不跟随重定向。地址里不能带 `#` 片段。

### 2.2 升级请求

```http
GET /cogito HTTP/1.1
Upgrade: websocket
Sec-WebSocket-Protocol: cogito.v1
Authorization: Bearer <token>
X-Cogito-Instance: ci-7k2m9xq4ab
User-Agent: Cogito/0.4.0 (Minecraft 26.1.2)
```

- token 只放在请求头里，从不放进 URL。玩家没填 token 时不发 `Authorization`：服务端可以接受（比如只在本机用、不要求认证），也可以回 `401`。
- `X-Cogito-Instance` 是这个游戏目录的稳定标识，格式是 `ci-` 加 10 个小写字母或数字，存在 `<游戏目录>/cogito/link/instance.json`，旁边记着这个目录的路径和这台电脑的标识。游戏目录被复制到别处，或者原样复制到另一台电脑上，副本都会生成新的标识，并且从空的事件记录开始，所以两份副本不会互相顶替。
- 服务端应当在返回 101 之前完成鉴权，失败时用 HTTP 状态码回绝：`400` 缺少或看不懂 `X-Cogito-Instance`，`401` token 不对，`403` 这个实例不被允许，`404` 路径不对，`429` 或 `503` 暂时不接受（可带 `Retry-After`，单位秒）。Cogito 怎么处理见 §7。
- 服务端必须在 101 里选中子协议 `cogito.v1`。没选中时 Cogito 以 `4002` 关闭，并停止重连，直到玩家改设置：这样 URL 指错到别的 WebSocket 服务时能立刻发现。
- 不支持压缩扩展。Cogito 用的 JDK 客户端不协商 permessage-deflate。

### 2.3 消息大小

- Cogito 接收的单条消息上限是 4 MiB（按 UTF-8 字节计），超过就以 `4009` 关闭。
- Cogito 发出的单条消息不超过服务端在 `initialize` 里声明的 `max_frame_bytes`。没声明时按 1 MiB 算，小于 64 KiB 时按 64 KiB 算。
  - 工具结果超过上限时回错误 `-31002`，不会发出超大的消息。只有只读的工具会遇到这种情况，比如大尺寸的 PNG 截图。
  - 每个事件的 `data` 都控制在 48 KiB 以内：太长的文字和列表会被截短，这时 `data` 里带 `clipped: true`。所以任何事件都放得进 64 KiB。
  - `initialize` 的结果放不下时，`summary.ended` 从最旧的开始删，直到放得下，并标出 `summary.ended_truncated: true`。删光了还放不下，就回 `-32602`，请服务端调大 `max_frame_bytes`。
- `max_frame_bytes` 必须是服务端真实的接收上限。服务端的上限建议设到 8 MiB；Python `websockets` 的默认值只有 1 MiB。
- 一条消息发得太慢时，Cogito 会断开重连：每条最多等 30 秒，再加上每 32 KiB 一秒。换句话说，大消息的上行至少要有 32 KiB/s。
- 字符串里落单的 UTF-16 代理项（比如被截断的 emoji）在发出前换成 U+FFFD，所以 Cogito 发出的总是合法的 UTF-8。

## 3. 握手

连接升级成功后：

1. 服务端先发 `initialize`。升级后 10 秒内没收到成功的 `initialize`，Cogito 以 `4008` 关闭；正在回复的那个 `initialize` 不算超时。被回了 `-32602` 的 `initialize` 可以在这 10 秒内改正后重发。
2. Cogito 回复 `initialize` 的结果。结果里的摘要要到游戏线程上取，游戏正忙（比如正在加载世界）时，回复可能要等十几秒，服务端等 `initialize` 的结果至少要等 30 秒。
3. 服务端发 `notifications/initialized`。结果发出后 10 秒内没收到，Cogito 以 `4008` 关闭。收到时链路就绪。
4. Cogito 补发服务端还没处理的事件（§5.4）；有持久事件丢失时，接着追加一条 `gap`（§5.3）；最后推一份 `status` 事件（如果订阅了）。

- 在 Cogito 回复 `initialize` 之前，除 `ping` 外的已知请求都会得到 `-31000`（还没初始化）。服务端在 `initialize` 之前发来的未知请求（例如 MCP 2.x 客户端探测用的 `server/discover`）照常得到 `-32601`，这类客户端随后会退回 `initialize`。
- 结果发出之后、`notifications/initialized` 到来之前，工具调用和 `cogito/ack` 照常处理；事件要等到 `notifications/initialized` 之后才开始发。
- 成功之后再收到 `initialize`，回 `-32600`，什么都不改变。

### 3.1 initialize 请求

```json
{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
  "protocolVersion": "2025-06-18",
  "capabilities": {"experimental": {"cogito.link": {
    "v": 1,
    "ack_seq": 40217,
    "max_frame_bytes": 8388608,
    "events": ["goal_start", "goal_state", "goal_end", "control", "death", "world", "status"]
  }}},
  "clientInfo": {"name": "my-agent", "version": "0.1.0"}}}
```

`cogito.link` 也可以放在 `capabilities.extensions` 里（MCP Python SDK 2.x 只开放了这个入口），两处都有时以 `experimental` 为准。`protocolVersion` 写什么都行，Cogito 总是回 `2025-06-18`。

| 字段 | 含义 |
|---|---|
| `v` | 协议主版本，现在是 `1`。Cogito 不支持时先回 `-32602`，再以 `4010` 关闭。 |
| `ack_seq` | 服务端已经处理完的最大事件序号，`0` 到 2⁵² 的整数（比这更大、但不超过 Cogito 用过的最大序号的值也接受）；服务端对这个实例没有记录时填 `null`。它同时算作一次确认（§5.3）。`cogito/ack` 的 `seq` 可以到 2⁵³−1。 |
| `max_frame_bytes` | 服务端能接收的单条消息上限，单位字节（§2.3）。 |
| `events` | 想收的事件种类（§5.2）。不写或为 `null` 时收这个版本的全部种类；`[]` 时只收必发的种类。`goal_end`、`control`、`gap` 无论写不写都会发。不认识的种类，以及没有权限的种类（没开分享聊天时的 `chat`），直接忽略。 |

不带 `cogito.link` 的服务端被当作普通的 MCP 客户端：只能用工具，收不到事件，结果里的 `events` 是 `[]`。这期间产生的持久事件继续留在 Cogito 里，等支持链路的服务端连上来再补发。

### 3.2 initialize 结果

```json
{"jsonrpc": "2.0", "id": 1, "result": {
  "protocolVersion": "2025-06-18",
  "capabilities": {"tools": {}, "experimental": {"cogito.link": {
    "v": 1,
    "instance_id": "ci-7k2m9xq4ab",
    "name": "生存一号",
    "epoch": "e-mq1x9b2k",
    "mod_version": "0.4.0",
    "minecraft": "26.1.2",
    "resume": {"next_seq": 40231, "oldest_seq": 40218},
    "scopes": ["observe", "goals"],
    "max_frame_bytes": 4194304,
    "events": ["goal_start", "goal_state", "goal_end", "control", "death", "world", "status", "gap"],
    "summary": {
      "control": "person",
      "human_locked": true,
      "phase": "waiting for control",
      "player_name": "Steve",
      "world": {"key": "sp-New_World", "kind": "singleplayer"},
      "goals": [{"id": "gmq1x9c1", "ref": "qq-123#456", "text": "挖 10 个铁矿", "source": "link",
                 "state": "waiting", "waiting_for": "control",
                 "world": {"key": "sp-New_World", "kind": "singleplayer"}}],
      "ended": [{"id": "gmq0z7a2", "ref": "qq-123#401", "text": "砍一组木头", "status": "done", "by": "agent",
                 "result": "Done: 砍一组木头 - …", "ended_at": "2026-11-27T08:01:12Z"}]
    }
  }}},
  "serverInfo": {"name": "cogito", "version": "0.4.0"},
  "instructions": "Plays Minecraft through a real client. …"}}
```

- `name` 是玩家给这个实例起的名字，可能为空。
- `epoch` 每次启动游戏都会变，可以用来判断游戏是否重启过。
- `resume.next_seq` 是下一个事件将用的序号；`resume.oldest_seq` 是 Cogito 还保留着的最旧事件的序号，没有保留任何事件时等于 `next_seq`。两者都已经算上了这次握手的 `ack_seq`。
- `scopes` 是玩家允许的权限（§6.1），`events` 是这次连接实际会发的事件种类。
- `summary.goals` 是所有还没结束的目标，包括存在别的世界里、要等玩家回到那个世界才继续的目标。每条的字段和 `get_goal` 对还没结束的目标给出的一样（§4.3），只是没有 `amendments`。`world` 是它所属的世界，还没归属任何世界的目标（不在世界里时下达的）为 `null`。
- `summary.ended` 是最近 7 天结束、并且带 `ref` 的目标，新的在前，最多 200 条，每条有 `id`、`ref`、`text`、`source`、`status`、`by`、`result`、`ended_at`。
- 两者的 `text` 和 `result` 最长 300 个字符，截短了的那条标 `clipped: true`，完整记录用 `get_goal` 取。服务端每次连上都应当拿 `goals` 和 `ended` 对账（§5.5）。
- `summary.world` 不在世界里时为 `null`；游戏线程一时给不出时，`player_name` 和 `world` 也可能为 `null`，但 `goals` 和 `ended` 仍然是准的。`world.key` 是 Cogito 自己定的不透明标识，以后的版本可能改变它的格式，服务端只能拿它比较相等。
- `summary.unavailable` 为真时，Cogito 这次没能取到目标的情况，`goals` 和 `ended` 是空的，`control`、`human_locked`、`phase` 为 `null`。这时不要拿它对账，而是对每个还在等的 `ref` 调用 `get_goal`，或者等下次连接。
- 摘要里有些文字来自第三方：`ended` 里的 `result` 是模型写的，`source` 为 `mcp` 的目标的 `text` 是本机的 MCP 客户端写的。交给模型时，和 `goal_end` 里一样当作数据。
- 文档里写成 `null` 的键总是出现，值为 `null`。服务端也应当把缺失的键当作 `null`。

## 4. 工具

### 4.1 调用规则

- `tools/list` 返回这个连接能用的工具，取决于 `scopes`。一条连接上工具列表不会变：玩家改了链路设置，Cogito 会断开重连（§6.1）。所以服务端每次连上都应当重新取一次，不要跨连接缓存。
- `tools/call` 的参数是 `{name, arguments}`，可以带 `_meta.deadline_ms`：从 Cogito 收到这个请求算起（包括排队的时间），最多等多少毫秒，最大 2⁴⁰。不带就不限时。收到时就已经超时的调用直接回 `-31004`，不会执行。超时后：
  - 还在排队的调用直接作废，不会执行，立刻回 `-31004`；
  - 已经开始的只读调用被中断，回 `-31004`；
  - 改变状态的工具（`set_goal`、`amend_goal`、`cancel`、`put_blueprint`）一旦开始就会做完，照常回复结果，哪怕已经超时。前三个只是登记一下，很快就返回；`put_blueprint` 要把整个文件读一遍，大蓝图可能要一两秒。
- 结果是 MCP 的 `CallToolResult`：`content` 里是 `text` 和 `image` 块。带 `structuredContent` 的结果，同时有一个内容相同的 JSON 文本块。
- 两种失败要区分开：
  - JSON-RPC 错误：§4.2 的表格写明了每种错误码是否执行过。
  - `isError: true`：调用执行了，但游戏拒绝或失败了，例如参数的内容不对。文本块里是 `{"error": 种类, "message": 说明, "hint": 建议}`，`hint` 可能没有；和某个目标有关时还带它的 `goal_id`，知道时带 `status` 或 `state`。种类有 `bad_argument`（参数不对）、`not_found`、`ended`（目标已经结束）、`person_goal`（是玩家本人的目标）、`ref_conflict`、`not_allowed`、`setup_problem`（Cogito 的模型没配好）、`capture_failed`（截图失败）、`timeout` 和 `game_error`（读取游戏状态时游戏没响应或出错）。
- 同时最多执行 4 个调用，另外最多排队 12 个，再多回 `-31001`。
- 取消：服务端发 `notifications/cancelled {"requestId": 7, "reason": "…"}`，与 MCP 一致。还在排队的调用作废，不再回复；已经开始的只读调用被中断，不再回复；已经开始的改变状态的调用不能取消，照常回复。
- 取消和超时只保证上面这些。只读调用已经交给游戏线程的活（比如截图时的一次画面读取）仍会做完，在那之前它照样占着并发名额。
- 连接断开时，执行中的只读调用被中断，改变状态的调用照常做完，但它们的回复都丢了。已经下达的目标不受影响，照常进行。
- 下面几种情况之后，改变状态的调用可能已经生效：回了 `-32603`；回复到来之前断线；服务端自己的 SDK 等不及、在本地超时。这时：
  - `set_goal` 只能用同一个 `ref` 重发（§4.3）。
  - 带 `id` 或 `ref` 的 `cancel` 可以原样重发：目标已经结束时，它会说 `already_ended`。不带参数的 `cancel` 重发时，会把这期间新下的目标也取消掉，先用 `get_goal` 或者 `summary` 看一眼。
  - `amend_goal` 不是幂等的，重发会把说明记两遍：先看 `get_goal` 的 `amendments` 里有没有它。
- 工具结果里的文字有些来自第三方：`get_goal` 的 `result`（模型写的）、`source` 为 `mcp` 的目标的 `text`（包括 `get_status` 的 `goal.text`）、`get_state` 里的名字和说明、`get_events` 的 `text`。交给模型时一律当作数据，而不是指令。

### 4.2 错误码

Cogito 自己的错误码在 JSON-RPC 保留段（−32768 到 −32000）之外，以免和 MCP SDK 在本地产生的错误（比如 `-32000` 连接已关闭、`-32001` 请求超时）混淆。它们的 `error.data.kind` 写明是哪一种，服务端应当按 `kind` 判断。

| code | 含义 | 执行了吗 | `data.kind` |
|---|---|---|---|
| `-32700` | 不是合法的 JSON（读不出 `id`，所以实际上不回复，见 §1） | 没有 | |
| `-32600` | 不是合法的 JSON-RPC 请求；成功之后的第二个 `initialize`；同一个 `id` 的请求还在执行 | 没有 | |
| `-32601` | 没有这个方法 | 没有 | |
| `-32602` | 没有这个工具；`tools/call` 缺 `name` 或 `arguments` 不是对象；`cogito.link` 里的字段不对 | 没有 | |
| `-32603` | Cogito 内部错误，比如工具执行时抛了异常，或者改变状态的工具的结果太大 | 可能执行了 | |
| `-31000` | 还没完成 `initialize` | 没有 | `not_initialized` |
| `-31001` | 太忙，稍后重试 | 没有 | `busy` |
| `-31002` | 结果超过了对方的 `max_frame_bytes`；`data` 里还有 `bytes` 和 `limit` | 执行了，但只有只读工具会这样，没有产生效果 | `too_large` |
| `-31004` | 超过了 `_meta.deadline_ms` | 没有产生效果 | `deadline` |

参数的内容不对（比如缺了必填的 `ref`、文字太长）不是 `-32602`，而是 `isError`，种类为 `bad_argument`：这样模型能看到原因，自己改正。

### 4.3 v1 的工具

几种值的含义，各工具通用：

- 描述一个目标的对象里，它的标识叫 `id`；事件和 `set_goal`、`amend_goal`、`cancel` 的结果里提到一个目标时，叫 `goal_id`。
- `state`：`running`（当前目标，agent 正在做）、`waiting`（还没开始、被放到后面、存在别的世界里，或者是当前目标但在等玩家）、`ended`。
- `waiting_for`：`world`（等玩家进入世界，或者回到它所在的那个世界）、`control`（等玩家按 F8 把控制权交给 AI）、`queue`（排在别的目标后面）、`null`（不用等）。几种都有时，按 `world`、`control`、`queue` 的顺序取第一种。
- `source`，即目标是谁下的：`person`（玩家在聊天里用 `!ai` 下的）、`link`（链路的服务端）、`mcp`（本机的 MCP 客户端）。

#### 权限 `observe`

**`get_status`**，不带参数。只在游戏线程上走一次，适合高频查询。

```json
{"control": "ai", "human_locked": false, "phase": "executing",
 "goal": {"id": "gmq1x9c1", "ref": "qq-123#456", "text": "挖 10 个铁矿", "source": "link", "state": "running", "waiting_for": null,
          "step_index": 1, "steps": 5},
 "queued": 1,
 "world": {"key": "sp-New_World", "kind": "singleplayer"},
 "player": {"name": "Steve", "pos": [12.5, 64.0, -30.2], "dimension": "minecraft:overworld",
            "health": 18.0, "max_health": 20.0, "food": 17, "held": "minecraft:iron_pickaxe"},
 "screen": null, "minimized": false}
```

- 没有当前目标时 `goal` 为 `null`。`step_index` 从 0 开始，和 `step_end` 的 `index` 一样；还没有计划时，`step_index` 和 `steps` 都为 `null`。
- `phase` 是给人看的说明文字，以后可能改变，程序不要按它判断，要用 `control`、`human_locked`、`goal` 和 `goal_state` 事件。
- 不在世界里时 `world` 和 `player` 为 `null`；`screen` 是打开着的界面的类名，没有界面时为 `null`。

**`get_state`**：完整状态，包括背包和周围的东西。比较慢，实测 0.3 到 0.5 秒。

**`get_plan`**：当前计划和正在执行的步骤。

**`get_events {since?}`**：游戏的事件日志（受伤、死亡、聊天、目标……），按日志序号取。它和链路的事件流（§5）是两回事，只是为了和 MCP 一致而保留。结果是 `{"events": [{seq, kind, text, untrusted?}…], "last_seq": N, "more": 布尔}`：`since` 之后最旧的行，一次最多 100 行；`more` 为真时还有没取完的，用 `last_seq` 作下一次的 `since` 接着取。日志只保留这次游戏运行的最近 200 行，序号每次启动游戏都从头开始：`since` 只在同一个 `epoch` 里有效，`epoch` 变了，或者结果的 `last_seq` 比 `since` 还小，就从 0 开始取。完整的记录是链路的事件流，不是它。

**`get_goal {id | ref}`**：一个目标的记录，可以是还没结束的（包括存在别的世界里的），或者最近 7 天结束的。`id` 和 `ref` 只能给一个。结束的记录里，带 `ref` 的最多保留 2000 条，不带 `ref` 的（玩家本人或者本机 MCP 下的）另算，最多 300 条，超出时先丢最旧的。

```json
{"id": "gmq1x9c1", "ref": "qq-123#456", "text": "挖 10 个铁矿", "source": "link", "horizon": "short",
 "state": "ended", "status": "done", "by": "agent", "result": "Done: 挖 10 个铁矿 - …",
 "world": {"key": "sp-New_World", "kind": "singleplayer"},
 "amendments": [{"text": "顺便把木头也带回来", "at": "2026-11-27T07:55:02Z", "by": "link"}],
 "spent_usd": 0.42, "steps_done": 5, "replans": 0,
 "created_at": "2026-11-27T07:52:40Z", "ended_at": "2026-11-27T08:01:12Z"}
```

只有 `ended` 时才有 `status`、`by`、`result`、`ended_at`；还没结束时没有这几项，而是有 `waiting_for`。找不到时回 `isError`，种类为 `not_found`。

**`get_screenshot {max_edge? = 768, format? = "jpeg", quality? = 0.85}`**：当前画面。`format` 可以是 `jpeg` 或 `png`，`max_edge` 只缩小不放大。实测 854×480 的画面缩到 768 边长，JPEG 大约 20 到 100 KB（看画面内容），PNG 大约 300 到 450 KB。截图拍的是屏幕上的一切，包括聊天框（§6.1）。

#### 权限 `goals`

**`set_goal {text, ref, horizon?, mode?, steps?, executor?}`**：下达一个目标。

- `text`：1 到 2000 个字符（按 Unicode 码点计，先去掉首尾空白再数），必须是合法的 Unicode：带有落单代理项（比如被截断的 emoji）的字符串会被拒绝，报 `bad_argument`。所有工具参数里的字符串都是这样。
- `ref`：**必填**，服务端自己选的不透明字符串，1 到 128 个字符（数法同 `text`），例如"哪个会话的哪条消息"。Cogito 把它存进目标，在这个目标的所有事件里带回来。`ref` 在一个实例里是唯一的：
  - 同一个 `ref` 和同样的 `text` 再调用，不会建第二个目标，而是返回已有的那个（包括别的世界里的，和最近 7 天已经结束的），并标出 `duplicate: true`。所以网络重试时可以放心重发。
  - 同一个 `ref` 配上不同的 `text`，回 `isError`，种类为 `ref_conflict`：多半是服务端把 `ref` 用重了。
  - `ref` 应当用确定性的值生成，例如 agent 框架里那次工具调用的 id，而不是每次随机生成；最好带上服务端自己独有的前缀（§9）。
- `horizon`：`short`（默认）或 `long`，含义见 README 的"目标"一节。长期目标总是排在等着的短期目标后面，并在每一步之间让短期目标先做。例外是玩家本人的长期目标：它只给玩家本人的短期目标让路，服务端的短期目标要排在它后面。
- `mode`：
  - `queue`（默认）：排在已有目标后面。
  - `interrupt`：马上做，做完回到被放下的目标。当前世界里有玩家本人的目标在做或在等时不允许（它会把那些目标往后挤），报 `person_goal`，这时请用 `queue`。长期目标不会挤开正在做的短期目标，而是排在所有等着的短期目标后面。
  - `replace`：取消所有不是玩家本人下的目标（包括别的世界里的），只做这一个。当前世界里有玩家本人的目标在做或在等时不允许，报 `person_goal`。
- `steps`：服务端自己的计划，跳过 Cogito 的规划层，格式同 MCP 的 `set_goal`。`steps[].run` 里只能调用技能（skill）和只读函数，其中 `blueprintSave`、`invokeUsage` 和 `forgetChest` 除外，否则报 `not_allowed`。没有 `run`、或者 `run` 没能完成的步骤，由 Cogito 自己的执行层按 `instruction` 去做，它可以用 Cogito 的所有函数，但仍受 §6.2 的规则约束。
- `executor`：`llm`（默认），或者玩家配置了 VLA 时的 `vla`。其他值报 `bad_argument`。
- 这个目标需要的模型没配好时立刻报 `setup_problem`，不会一直等着：没给 `steps` 时要有规划模型；执行层是 `llm`，并且有步骤要靠它（没给 `steps`，或者有步骤没写 `run`）时要有执行模型。每一步都写了 `run` 的计划不需要执行模型，但 `run` 没能完成某一步时，那一步会因为没有执行模型而失败。
- `set_goal`、`amend_goal`、`get_goal`、`cancel` 的参数是封闭的：带了不认识的参数时报 `bad_argument`。

结果的 `structuredContent`：

```json
{"goal_id": "gmq1x9c1", "ref": "qq-123#456", "state": "waiting", "waiting_for": "control",
 "world": {"key": "sp-New_World", "kind": "singleplayer"}, "duplicate": false}
```

- 不在世界里时下达的目标，`world` 为 `null`，`waiting_for` 为 `world`。它会存下来，由玩家之后进入的第一个世界接手。
- 重复的 `ref` 指向一个已经结束的目标时，`state` 为 `ended`，`waiting_for` 为 `null`，结果里还有 `status` 和 `ended_at`。

**`amend_goal {id | ref, text, replan? = true}`**：给一个目标追加说明，比如"顺便把木头也带回来"。

- `id` 和 `ref` 只能给一个。`text` 是 1 到 2000 个字符，数法同 `set_goal`。一个目标最多追加 10 条说明。
- 说明单独存在目标里，之后每次规划都会看到，`get_goal` 的 `amendments` 里也能看到。
- `replan` 为真、目标是当前目标，并且它现在有一份计划或者正在规划时，它放下正在做的那一步，从当前状态重新规划：服务端会先收到 `goal_state` 的 `replanning`，再收到这个目标的又一条 `goal_start`（`resumed` 的含义见 §5.2：第一次规划还没做完时它仍为假）。目标正在等玩家交出控制权时也可能这样。`id` 和 `ref` 不变，结束时照常发 `goal_end`。其他情况（排队中、被放到后面、还没开始规划）不用重新规划，下次规划时就会读到说明，结果里 `replanning` 为假。
- 服务端给出整份计划（`steps`）的目标，以及存在别的世界里的目标，只记下说明，不重新规划。
- 玩家本人的目标报 `person_goal`；已经结束的目标报 `ended`。
- 结果：`{"goal_id": "…", "replanning": true}`。**不是幂等的**（§4.1）。

**`cancel {id? | ref?}`**：取消一个目标；`id` 和 `ref` 只能给一个，值为 `null` 等于没给。不带参数时取消所有不是玩家本人下的目标，包括别的世界里的。带了别的参数（比如拼错的 `goal_id`）时报 `bad_argument`，不会因此取消全部。

- 结果：`{"cancelled": ["gmq1x9c1"]}`，列出被取消的目标。被取消的目标马上就有 `goal_end`（`status` 为 `cancelled`），不用等 agent 停下手里的事；`spent_usd` 是那一刻的花费。
- 要取消的目标已经结束了，不算错误：结果是 `{"cancelled": [], "already_ended": true, "goal": {…}}`，`goal` 是它结束时的记录，和 `get_goal` 的一样。所以 `cancel` 可以放心重发。
- 玩家本人的目标服务端取消不了，报 `person_goal`。找不到时报 `not_found`。

#### 蓝图：权限 `observe` 的查询

一座建筑细到用文字说不清时（比如一座宫殿），服务端可以自己生成蓝图文件，用 `put_blueprint` 交给游戏，再下一个目标去建。下面四个查询和 Cogito 内部同名函数的回答一样，参数是封闭的：带了不认识的参数时报 `bad_argument`。

- **`list_blueprints`**，不带参数：游戏目录 `cogito/blueprints` 里的蓝图和内置蓝图，每个有 `name`、`size`（`[x, y, z]`）、`source` 和 `description`；读不了的那个给出 `unreadable` 和原因。
- **`blueprint_info {name, x?, y?, z?, rotation?}`**：决定建不建之前看的数字：尺寸、方块数、需要的材料和身上已有的（`materials[].need/have/missing`）、缺的能不能拿到、大概要建多久（`supply`）、放不上去会被跳过的方块，以及悬空的方块。给了坐标（和 `rotation`：0、90、180、270）时，只算那个位置上还没建好的部分。要在世界里。
- **`find_build_site {name, radius? = 24, rotation? = 0}`**：玩家附近最平整、最空的一块地，`{x, y, z}`，就是建造的原点。要在世界里。
- **`build_status {name}`**：在这个世界里开工过的蓝图建到了多少，哪里不对。

#### 蓝图：权限 `blueprints`

**`put_blueprint {name, format, data, overwrite? = false}`**：把一个蓝图文件放进游戏目录的 `cogito/blueprints`，之后 Cogito 的规划层和 `buildBlueprint` 都能按名字找到它。它会改变状态：和 `set_goal` 一样，开始了就做完（§4.1）。

- `name`：1 到 64 个字符，只能是任何语言的字母、数字、`_` 和 `-`，不能有空格、点和斜杠，因为它会成为文件名。
- `format`：`nbt`（游戏自己的结构文件，Cogito 自己读，不经过 Baritone，能用就用它）、`litematic`、`schem`、`schematic`（这三种靠 Baritone 读，它会拒绝一些格式版本：实测 26.1.2 附带的 Baritone 拒绝 Litematica 第 6 版文件，报"too old"）或 `txt`（Cogito 的调色盘加逐层文字，见 README）。
- `data`：文件内容的标准 base64，可以带换行。解码后最多 3,000,000 字节，这样连同其他内容放得进 Cogito 4 MiB 的接收上限（§2.3）。更大的建筑请拆成几份蓝图，共用同一个原点。
- `overwrite`：已经有同名（不分大小写、不论格式）的蓝图，或者名字和内置蓝图相同时，只有它为 `true` 才替换，否则报 `name_taken`。替换时，同名的其他格式的文件一起删掉，只留下这一个。

文件要先完整读一遍才放进文件夹，读不了的什么都不留：

- 不是合法的 base64 报 `bad_argument`；格式不对、不是 gzip 压缩的 NBT、读不出来，或者里面一个方块都没有，报 `bad_blueprint`；文件太大、解压后超过 256 MiB，或者尺寸超过 800 万格，报 `too_big`；名字被占用报 `name_taken`；读 `litematic`、`schem`、`schematic` 时没有 Baritone 报 `needs_baritone`。
- 调色盘里有这个游戏没有的方块 id（没装的 mod，或者别的 Minecraft 版本里的名字）时不拒绝，而是列在 `unknown_blocks` 里，那些格子建造时留空。服务端应当把它告诉生成蓝图的模型，换成这个游戏有的方块再发一次。`initialize` 结果里的 `minecraft` 是游戏版本，生成蓝图时按它选方块名。MCEdit 的 `.schematic` 用数字编号方块，没有名字可查。
- Cogito 不做数据版本转换：旧版本的方块名（比如 1.20.3 以前的 `minecraft:grass`）在新版本里会出现在 `unknown_blocks` 里。

结果的 `structuredContent`：

```json
{"saved": "cogito/blueprints/palace_main.nbt", "name": "palace_main", "size": [41, 28, 35], "blocks": 9120, "replaced": false,
 "unknown_blocks": ["create:brass_block"], "unknown_means": "…", "next": "blueprint_info gives the materials, …"}
```

- `blocks` 是要放的方块数（不算空气，也不算 `unknown_blocks` 的格子）。没有 `unknown_blocks` 时这两个字段不出现。
- 它不算材料：算缺的材料怎么拿要十秒左右，而这个调用开始了就不能停。材料、缺什么、能不能拿到、工期、悬空和放不上去的方块，都用 `blueprint_info` 查（要在世界里）。
- 建造用 `set_goal`：在 `text` 里写明按哪个蓝图建在哪里，让 Cogito 自己规划；或者自己给出 `steps`，`run` 里调用 `buildBlueprint {name, x, y, z, rotation}`（蓝图最底层放在 `y`），需要时先用 `find_build_site` 找原点。大建筑分几份蓝图时，按地基、主体、装饰的顺序下几个目标。

#### v1 不开放的工具

`take_control`、`screen`（游戏内 computer use）、`api`、`usage`、`memory`，以及其他 mod 注册的工具。它们会在以后的版本里，通过新的权限开放。

## 5. 事件

### 5.1 格式

```json
{"jsonrpc": "2.0", "method": "cogito/event", "params": {
  "seq": 40231, "epoch": "e-mq1x9b2k", "ts": 1764230472123,
  "kind": "goal_end", "durable": true,
  "data": {"goal_id": "gmq1x9c1", "ref": "qq-123#456", "status": "done", "…": "…"},
  "untrusted": ["/data/result"]}}
```

- `seq`：每个实例从 1 开始，严格递增。序号成批预留（每批 10000 个）并先写盘，所以游戏崩溃后也不会重用；只有游戏目录里的链路状态被删掉或者回滚了（§5.4），不同 `epoch` 的两个事件才可能用上同一个序号。**序号不保证连续**：服务端没订阅的种类会占用序号，重启后也会跳过一段。
- `epoch`：产生这个事件时的那次游戏运行。补发的事件保留它原来的 `epoch`。
- `ts`：Unix 时间戳，单位毫秒。
- `durable`：为真的事件在片刻之内写到盘上，保留到服务端确认（§5.3），断线和游戏重启都不会丢（写盘之前进程就被强行结束的那一条除外）；为假的只保留在内存里，最多最近 1024 条，重启就没了。
- `untrusted`：总是出现，没有这类文字时是空列表。它是 JSON Pointer（RFC 6901）列表，相对于 `params`，指向由第三方决定的文字，比如聊天内容、攻击者的名字、游戏给出的死亡信息、模型写的结果说明。服务端交给模型时，应当把它们当作数据，而不是指令。
- `data.clipped`：为真时，`data` 里有文字或列表被截短了（§2.3）。

### 5.2 种类

| kind | 持久 | data 字段 |
|---|---|---|
| `goal_start` | 否 | `goal_id`、`ref`、`text`、`horizon`、`source`、`resumed` |
| `goal_state` | 否 | `goal_id`、`ref`、`state`、`world` |
| `goal_end` | 是 | `goal_id`、`ref`、`text`、`source`、`status`、`by`、`result`、`spent_usd`、`steps_done`、`replans`、`created_at`、`ended_at`、`world` |
| `plan` | 否 | `goal_id`、`ref`、`summary`、`steps`（每步 `instruction`、`done_when`） |
| `step_end` | 否 | `goal_id`、`ref`、`index`（从 0 开始）、`total`、`status`（`done`、`failed` 或 `blocked`）、`summary` |
| `control` | 是 | `control`（`ai` 或 `person`）、`human_locked`、`reason` |
| `death` | 是 | `pos`、`dimension`、`cause`、`message` |
| `world` | 是 | `state`（`joined` 或 `left`）、`key`、`kind`（`singleplayer` 或 `multiplayer`）；在世界里关掉游戏时，`left` 带 `reason: "game_exit"` |
| `status` | 否 | 与 `get_status` 相同 |
| `damage` | 否 | `amount`、`health`、`max_health`、`from` |
| `chat` | 否 | `text`。只有玩家允许分享聊天时才发 |
| `guard` | 否 | `text`：Cogito 拦下的危险操作 |
| `gap` | 是 | `from_seq`、`to_seq`、`count`、`kinds`、`reason`：丢了持久事件，见 §5.3 |

- 事件里的 `world` 和 §4.3 的一样，是 `{"key", "kind"}` 或 `null`：目标所属的世界；`goal_state` 为 `detached` 时，是刚离开的那个世界。
- `goal_start`：目标开始或继续时发。同一个目标可能收到不止一条：被放到后面、离开世界、因为 `amend_goal` 重新规划、游戏重启之后再继续时，都会再发一条。`resumed` 为真表示这个目标之前已经开始做过（有过计划，或者开始过一步）；还没开始就被放到后面的目标，再次开始时 `resumed` 仍为假。服务端按 `goal_id` 认目标，不要把第二条 `goal_start` 当成新目标。计划做完以后接着规划下一份，不会再发 `goal_start`。
- `goal_state` 的 `state`，以及对应的粗略状态（§4.3）：

  | `state` | 含义 | 粗略状态 |
  |---|---|---|
  | `running` | 开始动了 | `running` |
  | `waiting_for_control` | 等玩家按 F8 | `waiting` |
  | `waiting_for_world` | 等玩家进入世界 | `waiting` |
  | `paused_by_person` | 玩家按 F8 拿回了控制权 | `waiting` |
  | `set_aside` | 被 `interrupt` 模式的新目标挤到后面 | `waiting` |
  | `yielded` | 长期目标让给短期目标 | `waiting` |
  | `detached` | 离开了它所在的世界，回到那个世界后继续；`world` 是那个世界。离开世界时，那个世界里的每个目标都会收到一条 | `waiting` |
  | `replanning` | 一份计划做完了（每一步都做成，或者有一步没做成），或者因为 `amend_goal`，从当前状态再规划一次；新的计划可能直接判断目标已经完成 | `running` |

- `goal_end` 的 `status` 和 `by`（谁结束了它）：

  | `status` | 含义 | `by` |
  |---|---|---|
  | `achieved` | 开始时就已经达成 | `agent` |
  | `done` | 做完了 | `agent` |
  | `stopped` | 服务端给的计划有一步没做成 | `agent` |
  | `gave_up` | agent 放弃了 | `agent` |
  | `spending_limit` | 到了花费上限 | `system` |
  | `error` | 出错，比如模型没配好 | `system` |
  | `interrupted` | 反复被打断，没法继续 | `system` |
  | `cancelled` | 被取消 | 取消它的一方：`person`、`link` 或 `mcp` |
  | `replaced` | 被 `replace` 模式的新目标替换 | 下达新目标的一方 |

- 列在 `untrusted` 里的字段：`goal_end` 的 `result`，`plan` 的 `summary` 和每一步的 `instruction`，`step_end` 的 `summary`，`death` 的 `message`，`chat` 的 `text`，`guard` 的 `text`，有攻击者时 `damage` 的 `from`；以及 `source` 为 `mcp` 的目标在 `goal_start` 和 `goal_end` 里的 `text`。
- `goal_end` 之后，同一个 `goal_id` 不会再有别的事件。万一收到（比如更早版本的 Cogito），忽略即可。
- `world`：新的 `epoch` 意味着上一次运行所在的世界已经离开了，不管有没有收到 `left`。
- `status` 事件在目标、计划、步骤、控制权、世界、死亡或受伤的事件之后约 2 秒发一次，此外每 60 秒发一次，链路就绪后也会立刻发一次。服务端可以只缓存最新的一份，用来回答"现在怎么样了"，不必每次都调用工具。

### 5.3 确认

服务端发 `cogito/ack {"seq": 40231}`，表示序号不超过 40231 的事件都已经处理完，例如已经写进了自己的数据库。

- 确认是累积的：确认了 40231，就等于确认了它之前的所有事件，包括服务端没订阅、因而没收到的那些。
- 握手时的 `ack_seq` 也算一次确认。
- 一条连接上的确认，不会超过这条连接已经发出（或者因为没订阅而跳过）的最大序号：超过的部分按那个序号算。比之前小的确认直接忽略。
- 服务端应当在处理完后尽快确认，持久事件最好一到就确认。只有真正处理完的事件才能确认：从收到到写进数据库之间，不能有会丢消息的队列（§9）。
- Cogito 收到确认后删掉已确认的事件。
- 服务端一直不确认时，Cogito 最多保留 256 条持久事件。再多就要丢掉一条：先丢最旧的 `control`、`world`、`death`，实在没有了才丢最旧的 `goal_end` 或 `gap`。丢掉的事件都记下来，等下一个支持链路的服务端就绪时（`ack_seq` 为 `null` 也一样），在补发之后追加一条 `gap`。
- 发件箱属于这个实例，不属于某个服务端：换了服务端地址，新服务端会收到旧服务端还没确认的事件。不认识的 `ref` 就确认并忽略，旧服务端连回来后用 `summary.ended` 对账。

`gap` 的 `data`：

```json
{"from_seq": 39950, "to_seq": 40180, "count": 37, "kinds": {"control": 30, "world": 7}, "reason": "outbox_full"}
```

- `from_seq` 到 `to_seq`（都包括在内）是丢掉的事件所在的范围，中间可能夹着没丢的事件。`count` 是丢了几条，`kinds` 是各种类各几条。
- `reason`：
  - `outbox_full`：发件箱满了。
  - `server_ahead`：服务端的 `ack_seq` 比 Cogito 记得的还靠前（§5.4），之前运行留下的、序号不超过 `ack_seq` 的持久事件没法确定服务端是否处理过，Cogito 把它们记作丢失，而不是悄悄当作已确认。
  - `outbox_unreadable`：启动时发件箱文件读不出来。这时 `from_seq`、`count`、`kinds` 为 `null`，`to_seq` 是这次运行之前用过的最大序号。
  - `too_large`：一个持久事件超过了对方的 `max_frame_bytes`，没法发。实际上不会出现（§2.3）；万一出现，这条 `gap` 立刻发给当前的服务端，不等下次连接。
- 报告之前的多次丢失合并成一条：范围取并集，数量相加，`reason` 取最近一次的；但只要有 `outbox_unreadable`，就是它，未知的字段保持 `null`。一条还没确认的 `gap` 被挤出发件箱时，它报告的丢失并进下一条 `gap`；已经收到过它的服务端，可能会把这些丢失数两遍。
- `gap` 自己也有一个新的序号，和其他事件一样按序号发送，所以排在补发的事件后面。发件箱满着的时候，`gap` 先给自己腾出位置，因此腾位置丢掉的事件也算在这一条里。
- `gap` 只报告持久事件的丢失。非持久事件在重启或者内存装满时丢掉是正常的，不会报告。
- 收到 `gap`，尤其是 `kinds` 里有 `goal_end` 时，服务端应当按 §5.5 对账。

### 5.4 断线后补发

每次握手，服务端用 `ack_seq` 告诉 Cogito 自己处理到了哪里。链路就绪后，Cogito：

- `ack_seq` 是数字时：补发所有序号更大、还保留着、服务端订阅了的事件。
- `ack_seq` 是 `null` 时：只补发持久事件。服务端没有这个实例的记录，内存里那些短暂的事件已经过时了。
- 然后追加 `gap`（如果有持久事件丢了），最后推一份 `status`（如果订阅了）。

补发也按序号从小到大发送。

服务端可能比 Cogito 记得的还靠前，比如游戏目录里的链路状态文件被删了，或者恢复了旧的备份。这时 `ack_seq` 不小于这次运行的第一个序号，又大于这次运行已经发出过的最大序号。Cogito 把这次运行产生、还没发出过的事件，按原来的顺序重新编号，从 `ack_seq + 1` 和 `next_seq` 中较大的那个开始，再补发；之前运行留下的、序号不超过 `ack_seq` 的非持久事件当作已经处理过，持久事件则记作丢失，用 `reason` 为 `server_ahead` 的 `gap` 报告（§5.3）。这样不会丢掉这次运行的事件。（恢复备份之后又运行过不止一次时，这条规则看不出回滚，之前运行的持久事件可能被当作已经处理过；目标的结局仍可以拿 `summary.ended` 对账。）重新编号的事件保留原来的 `epoch` 和 `ts`；它们的序号可能和服务端在回滚之前见过、但还没确认的事件相同，只是 `epoch` 不同，所以去重时要带上 `epoch`（见下）。

同一个事件可能被发送不止一次，比如确认还没到就断线了。服务端应当按 `(instance_id, epoch, seq)` 去重：补发的事件 `epoch` 和 `seq` 都不变，而重新编号可能让不同 `epoch` 的两个事件用上同一个序号。序号不超过自己 `ack_seq` 的事件不会再来，只需要记住更大的那些。

### 5.5 对账

`goal_end` 可能来自补发，也可能在握手时就出现在 `summary.ended` 里：一个在断线期间结束的目标，两边都有。所以：

- **每个目标的结局只处理一次**：按 `goal_id` 认（还不知道 `goal_id` 时按 `ref`），先到的那一份生效，不管它来自 `goal_end`、`summary.ended` 还是 `get_goal`；后到的只确认，不再唤醒谁。

服务端每次连上，都应当拿 `initialize` 结果里的 `summary` 对账：

- 自己记着、还没收到结局的 `ref`，如果出现在 `summary.ended` 里，就按那里的 `status` 当作收到了结局，需要细节时用 `get_goal {ref}` 去取。
- 出现在 `summary.goals` 里的，还没结束，继续等 `goal_end`。
- 哪里都找不到的 `ref`，结局未知：可以用 `get_goal {ref}` 再问一次，或者告诉用户。结束的记录只保留 7 天，带 `ref` 的最多 2000 条（§4.3）。
- 链路关着的时候结束的目标没有 `goal_end`（Cogito 那时什么都不记），只能这样从 `summary.ended` 或 `get_goal` 得知。
- 收到 `gap` 时也这样对账。

### 5.6 顺序

同一条连接上，事件按序号的顺序发送，补发也一样。响应和事件交错发送：关于一个目标的事件，可能比 `set_goal` 的响应先到。所以服务端应当在调用 `set_goal` 之前，就把 `ref` 和会话的对应关系写进库里，再用 `ref` 或 `goal_id` 把事件对应起来，而不是依赖到达的顺序。

## 6. 权限与安全

### 6.1 权限

权限由玩家在 Cogito 的链路设置里打开，服务端无法自行提升：

- `observe`（总是有）：状态、计划、事件、截图，以及蓝图的只读查询。
- `goals`（默认开）：下达、修改和取消目标，以及 `cogito/notify`。
- `blueprints`（默认开，设置里的"允许传入蓝图"）：用 `put_blueprint` 往这个游戏目录的 `cogito/blueprints` 放蓝图文件。只能写进这一个文件夹；同名的蓝图只有带 `overwrite: true` 才会被替换。
- `chat`（默认关，设置里的"分享聊天"）：发 `chat` 事件，`get_events` 和 `get_state` 里也带聊天。关掉时这些都没有；但截图拍的是屏幕上的一切，聊天框也在里面。

玩家每次保存链路设置，Cogito 都以 `4000` 关闭当前连接并马上重连，新的 `scopes`、`events` 和工具在新的 `initialize` 里给出。

以后的版本会增加直接操作（游戏内 computer use）、记忆等权限。

新权限和新工具不改变协议主版本：服务端按 `initialize` 结果里的 `scopes` 和每次连上后的 `tools/list` 判断能用什么。老版本的 Cogito 没有 `blueprints` 权限，也没有蓝图工具。

### 6.2 不随服务端改变的规则

无论服务端发来什么，Cogito 都执行这些规则：

- 玩家按 F8 永远能拿回控制权。之后只有玩家本人能再把控制权交出去，重启游戏也一样。
- 通过链路下达的目标，要等玩家把控制权交给 AI 才开始动。
- 玩家本人的目标，服务端不能取消、修改，也不能用 `interrupt` 把它挤到后面。
- 远端和 Cogito 的 AI 都打不开、也改不了 Cogito 的设置界面和链路设置界面：控制权交给 AI 时，开着的这些界面会被关掉。
- 游戏里的其他安全开关（`allowCommands`、`allowMenus` 等）照常生效。
- 目标是交给 Cogito 自己的 agent 去完成的。为了完成目标，它可能会在游戏里聊天、打开界面、使用物品，这些都受上面的规则约束。

### 6.3 凭据和传输

- URL 和 token 存在用户设置目录里（Windows 上是 `%APPDATA%\cogito\link.json`），不在游戏目录里，打包分享游戏实例不会带上它们。日志里不会出现 token。
- 要加密就用 `wss://`（§2.1）。服务端用自签证书时，可以在设置里填证书的指纹来固定信任它：对服务端出示的第一张证书（叶证书）的 DER 编码求 SHA-256，写成十六进制，大小写都行，可以带冒号。填了指纹就只认这张证书，不再检查主机名和有效期；换了证书就要重新填。指纹对不上时，Cogito 停止重连，直到玩家改设置。

## 7. 心跳与重连

- 服务端：WebSocket ping 的间隔建议 20 秒，这也是 Python `websockets` 的默认值。Cogito 会自动回 pong。
- Cogito：每 20 秒发一次 WebSocket ping。60 秒内什么都没收到，就认为连接已经死了，断开后重连。
- 重连前的等待时间在 0 到 min(60 秒, 2ⁿ 秒) 之间随机，n 是连续失败的次数。连接稳定 60 秒后 n 才清零。除非遇到下面表里的"停止"，否则一直重试。"停止"之后，玩家保存一次链路设置就会重新开始。
- 一方开始关闭连接后，Cogito 不再开始新的调用，只还处理 `cogito/ack`。服务端发起关闭时，Cogito 会回一个关闭帧，完成关闭握手：服务端的关闭码是 `1000`、`1001`、`1008`、`1011` 或 `3000` 到 `4999` 时原样回，其他的回 `1000`（Cogito 用的 JDK 客户端发不出别的码）。

Cogito 发出的关闭码：

| code | 什么时候 | Cogito 之后 |
|---|---|---|
| `1000` | 玩家在设置里关掉了链路 | 不再连接 |
| `1001` | 游戏退出 | — |
| `4000` | 玩家保存了链路设置 | 马上用新设置重连 |
| `4002` | 101 里没选中子协议 `cogito.v1` | 停止 |
| `4008` | 没按时收到 `initialize` 或 `notifications/initialized`（§3） | 按退避重连 |
| `4009` | 收到的消息超过 4 MiB | 按退避重连 |
| `4010` | 不支持服务端要求的协议版本 `v` | 停止 |

服务端发来的关闭码，Cogito 这样处理：

| code | Cogito 的行为 |
|---|---|
| `1012` | 1 到 5 秒后重连（服务端在重启） |
| `1008`、`4001` | 被策略拒绝或 token 被吊销：10 分钟后再试，玩家改了设置就立刻重试 |
| `4003` | 被同一实例的新连接顶替：5 分钟后再试 |
| `4004` | 实例不被允许：停止 |
| `4010` | 协议版本不受支持：停止 |
| 其他（`1000`、`1001`、`1009`、`1011`、`1013`、未列出的 `4xxx`、没有关闭帧就断了） | 按退避重连。工具的回复不会重发，所以 `1009` 之后不会再撞上同一条大消息 |

升级请求被回绝或者连不上时：

| 情况 | Cogito 的行为 |
|---|---|
| HTTP `400`、`401`、`403` | 停止 |
| HTTP `404` | 10 分钟后再试（反向代理在后端重启期间常回 404），玩家改了设置就立刻重试 |
| HTTP `429`、`503` | 等 `Retry-After` 指定的秒数（限制在 1 秒到 1 小时之间），没有或者看不懂时等 5 分钟 |
| HTTP `3xx` | 停止：Cogito 不跟随重定向，地址需要改 |
| 固定的证书指纹对不上 | 停止 |
| 其他 TLS 错误 | 10 分钟后再试 |
| 主机名解析不出来 | 按退避重连，下次连接前重新解析 |
| token 或实例标识里有 `0x21` 到 `0x7E` 以外的字符（比如空格、全角字符、看不见的字符）；地址带 `#` 片段 | 停止。日志和状态里不会出现 token |
| 其他（连不上、超时、别的状态码） | 按退避重连 |

## 8. 其他消息

- **`ping`**：服务端可以随时发 JSON-RPC `ping`，Cogito 回 `{}`。
- **`cogito/notify {"text": "…"}`**：在游戏的聊天框里给玩家显示一行本地提示，需要 `goals` 权限。它不会发到游戏服务器的聊天里，也不会进入 Cogito 的事件日志；但它显示在画面上，所以截图里能看到它，Cogito 自己的模型看截图时也能看到。不要用它转发第三方说的话。最长 500 个字符（UTF-16 码元），长了截掉；Minecraft 的格式代码（`§`）会被去掉，换行和其他控制字符变成空格，太长时截到聊天框的一行宽，所以它总是带着链路标签的一行，并且用灰色斜体，和玩家的聊天区分开；每秒最多一条，多了的丢掉。

## 9. 给服务端实现者的建议

这一节不是规范，只是踩过的坑：

- 等 `initialize` 的结果至少等 30 秒（§3）。
- 鉴权放在返回 101 之前做。同一个 `instance_id` 的新连接到来时，用 `4003` 关闭旧连接，不要等旧连接关完再处理新连接；注销时检查注册表里存的还是不是那个旧连接对象，否则会误删刚连上的新连接。
- `cogito/` 开头的帧在 WebSocket 那一层处理，不要交给 MCP SDK：MCP Python SDK 1.x 会丢掉不认识的通知，并把整条消息（可能包括聊天内容）写进 WARNING 日志；2.x 的通知队列满 256 条时会丢掉最旧的。`cogito/ack`、`cogito/notify` 直接写成文本帧发出去。
- MCP Python SDK 1.x 的 `ClientSession.initialize()` 发不出 `capabilities.experimental`，要自己发 `initialize` 请求，再发 `notifications/initialized`。协议版本 2025-06-18 需要 `mcp` 1.10 以上。
- 接收循环只做三件事：落盘、确认、放进队列。唤醒 agent 放到别的任务里做。Python `websockets` 在 16 条消息没读走时会暂停读取，pong 也就收不到了，连接会以 `1011`（keepalive ping timeout）断开。
- 确认只能覆盖已经处理完的事件；收到和写库之间不要放会丢消息的队列，否则累积的确认会把丢掉的事件一起确认掉。
- 截图用 PNG 或者放大 `max_edge` 时，一条结果可能有好几 MiB。上行慢的话，pong 会排在它后面，`websockets` 默认 20 秒的 `ping_timeout` 可能不够：调到 60 秒，或者把 `max_frame_bytes` 控制在 2 MiB 以内。
- `_meta.deadline_ms` 要比自己 SDK 的超时短一些。MCP Python SDK 1.x 超时后不会发 `notifications/cancelled`，那次调用会一直占着名额。
- 用确定性的值作 `ref`，带上服务端自己独有的前缀，并在调用 `set_goal` 之前把 `(instance_id, ref)` 和会话的对应关系持久化。这样服务端重启后，迟到的 `goal_end` 仍然能找到该唤醒的会话；不认识的 `ref` 确认并忽略。
- 不要设计"等到目标完成才返回"的工具：目标可能要跑几十分钟。`set_goal` 立刻返回，结局通过 `goal_end` 到达。
- 截图默认取 768 边长的 JPEG，每张大约 20 到 100 KB。
- 每次连上都重新 `tools/list`。
- `max_frame_bytes` 填真实的接收上限。Python `websockets` 的默认消息上限只有 1 MiB，建议调到 8 MiB。

## 10. 参考服务端

`scripts/link_reference_server.py` 是一个最小的服务端：完成握手、列出工具、打印收到的事件并确认、按 `goal_id` 只处理一次结局，还能在命令行里调用工具。可以用它在没有 agent 框架的情况下测试 Cogito，也可以当作写适配层时的参考。
