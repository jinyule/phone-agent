# ToolServer：无状态的双时代 MCP 服务器，电脑当作模型驱动主循环

- 日期：2026-11-13
- 状态：采纳

## 背景

phase1 D9、§8 要求手机上有一个 ToolServer：电脑上的 agent 和评测 harness 经 MCP（Streamable HTTP）调用手机，分两层接口。

- 工具级：`phone_*`，和 App 内是同一份 ToolRegistry，同样经过 PolicyEngine。
- 任务级：`task_run`、`task_status`、`task_wait`、`task_cancel`。

约束：

- 只监听 127.0.0.1，要令牌。
- 铁律 1（模型可见即已记录）、铁律 2（主循环只经固定拦截点扩展）、铁律 3（安全判定只在 PolicyEngine）、铁律 4（不暴露任意 shell）、铁律 5（每次调用带 taskId）都要成立。

MCP 规格在 2026-07-28 版有大改（2026-11-13 核对 modelcontextprotocol.io 和 context7）：

- 协议变成无状态：没有 `initialize` 握手，没有 `Mcp-Session-Id`，没有 GET 流，也没有 `ping`。
- 每个请求在 `_meta` 和 `MCP-Protocol-Version`、`Mcp-Method`、`Mcp-Name` 几个头里自带版本和身份。
- HTTP 上关闭响应流就是取消。

在用的客户端里，还有大量只会旧版握手的：2025-11-25、2025-06-18。

App 一侧（服务、电脑页、配对、任务槽）见 phase1 §8。

## 决定

### 1. 协议版本：两代都支持，都不保存状态

- **服务的版本**：2026-07-28（现行），加上旧版 2025-11-25、2025-06-18。
- **不支持的**：2025-03-26 及更早，以及 2024-11-05 的 HTTP+SSE 传输。
- **怎么判断一个请求属于哪一代**（`McpDispatcher`）：
  - `initialize`：只要版本头不是现行版本，就走旧版握手。协商结果是客户端要的旧版本；客户端要的不在服务范围内，就回 2025-11-25。**不发会话号**，规格允许服务器不分配会话。`capabilities` 和 `clientInfo` 在旧版 schema 里是必填的对象，缺了或不是对象回 `-32602`；服务不保存状态，用不到它们，但网络输入在边界照 schema 校验。
  - 版本头是 2026-07-28：按现行版本检查。
    - `_meta` 里必须有 `protocolVersion` 和 `clientCapabilities`，否则回 400 + `-32602`。
    - `_meta` 里的版本要和请求头一致；`Mcp-Method` 要和请求体一致；`tools/call` 的 `Mcp-Name` 解码 base64 后要和 `params.name` 一致。任一不符回 400 + `-32020`。
  - 版本头是服务范围内的旧版本：按那个版本回答。
    - 例外：请求带着现行版本的 `_meta`（里面有 `io.modelcontextprotocol/protocolVersion`）时，回 400 + `-32020`。规格 2026-07-28 Versioning 的 "Backward Compatibility with Initialization-Based Versions" 原文是 "A dual-era server selects its behavior from how the client opens: A request carrying modern per-request `_meta` is served statelessly according to this revision. An `initialize` request selects legacy semantics"。所以这个请求按现行版本处理，头就和 `_meta` 不一致。`initialize` 按同一段照旧走旧版握手。
  - 没有版本头：400 + `-32020`，这一条按规格 Server Validation。
  - 其他版本：400 + `-32022`，`data` 里列出服务的版本。
- **通知**：回 202。版本头写了、但不是服务的版本时，回 400 + `-32022`，不带 id。旧版规格（2025-11-25、2025-06-18 的 Protocol Version Header）原文是 "If the server receives a request with an invalid or unsupported `MCP-Protocol-Version`, it MUST respond with `400 Bad Request`"，这个头要求出现在握手以后的每个 HTTP 请求上，通知的 POST 也算。没有版本头的通知照旧收下。
- **方法不存在**：现行版本回 404，旧版回 200，都是 `-32601`。
- **批处理**：回 400 + `-32600`。
- **客户端发来的 response**：回 400。
- **id 和 progress token 的上限**：
  - 字符串 id 最多 128 个字符，整数 id 要在 Long 范围内，写成 `1.0`、`1e2` 的不算整数。超出的请求回 400 + `-32600`。规格只要求 "a string or integer ID"。这两个上限是规格之外另加的（`JsonRpcId`），保留不改。
  - progress token 的类型照规格（"Progress tokens MUST be a string or integer value"）：不是字符串也不是整数的，比如 `1.5`，回 `-32602`。类型对、只是超出上面两个上限的，不发进度，调用照常执行，依据规格 Progress 的原文 "The receiver is not obligated to provide these notifications"。
- **合法 JSON 的边界检查**：嵌套超过 64 层、对象里有重复的 key，都在解析前用一次线性扫描拒绝，不用正则。
- **错误信息**：一律是固定的英文文字。除了 `-32022` 规格要求带回的 `requested`，不回显客户端的任何值。

### 2. 工具级：电脑当作模型（ClientDriver）

core.protocol 里放一个 `ChatModel` 实现，它的每次"回复"就是电脑发来的一个 `tools/call`。调用照常走 `AgentLoop`：

- 回复校验；
- `tool/call` → `toolPreExecute`（PolicyEngine 是最后一道）→ 确认或转交（都在手机上）→ `tool/started` → 执行 → `tool/result`。

电脑收到的，是这次调用 `tool/result` 的模型视图（`ToolResult.toPart`，`CallToolResult.of` 投影）。投影规则：

- 逐个 Part 对应，Text 变 text 块，Image 变 base64 的 image 块，顺序不变；
- `isError` 等于 `status != OK`；
- `_meta` 带 `dev.phoneagent/status`、`task`、`call` 三个键；结果里有一段文字显示屏幕时，再加 `dev.phoneagent/screen`：`{snapshot, part, form}`，分别是快照 id（note 没有）、这段文字在 `content` 里的下标、`page`/`diff`/`note`。电脑端按它只裁掉旧屏幕那一段；
- `details` 的其他内容和 `control` 不出手机；
- 图片的 blob 读不到时不回结果（`-32603`），也不另编文字。
- 禁止截屏（SECURE）的页面：结果里有页面的文字（打码照旧），没有图，vision 关着也一样。这和 App 里的模型看到的是同一份投影：禁止截屏只扣下截图，不扣下文字。

**agent 包一行不改**。电脑的调用归到一个按令牌建的"电脑任务"：它是普通任务，有自己的 TaskId 和 session 日志，占唯一的任务槽。

**需要确认的动作**：

- 调用阻塞，等手机上的用户点，最多 `waitForUserMs`（默认 5 分钟）；
- 客户端放弃这个调用就停止这次运行，确认卡撤回；
- 设置成"无人值守"时直接拒绝。

**电脑任务的生命周期**（`ClientTasks`）：

- **打开**：同一时刻最多一个，第一个调用来时打开。任务由装配的 `ClientLauncher` 搭好，第一条用户消息是固定文字。
  - 手机只有一个任务槽。槽被手机自己的任务占着时，`ClientLauncher` 返回 null，这个调用回固定文字"手机上正在进行另一个任务"，不打开任务，下一个调用再试。打开以后槽归电脑任务，之后的调用不会碰到这种情况。
  - `ClientLauncher` 是在 `ClientTasks` 的锁里调的，手机要暂停电脑任务时也要拿这把锁，所以它只能立刻回答，不能等槽空出来。它拿了槽、任务却没开成（loop 起不来，或者调用在打开时被放弃）时，`ClientTasks` 调它的 `withdraw` 把槽还回去；从问它之前到开成或失败，`ClientTasks.opening` 为真，手机据此知道槽正被占着。
- **排队**：调用按到达顺序一次跑一个，每个都是这个任务的一步；队列满了（默认 4）立刻回固定的拒绝文字。
- **回答**：从日志读出这次调用的 `tool/result` 再投影，被 policy 拒的调用回的就是日志里那条。日志读不了、没有这条记录、blob 坏了，都回 `-32603`。
- **放弃**：客户端断流或发 `notifications/cancelled`。
  - 旧版的取消只带 request id，又是另一个连接上的 POST，认不出是哪个客户端发的。同一个 id 下有不止一个在途调用时，这个取消一律忽略：宁可不取消，也不取消错别的客户端的调用。被忽略的调用照样可以关流放弃，用户也可以在手机上停止。
  - 排队中的调用直接出队，不会执行。
  - 正在执行的调用：这次运行以 `StopCause.USER` 停止，调用记 CANCELLED。任务保留，下一个调用来时 resume；`session/resumed` 让 policy 忘掉屏幕，屏幕动作要先 observe。
  - 两种情况下，这个调用都不再有回答，它的流直接结束。旧版取消原文是 "SHOULD Not send a response"。这也包括流以别的方式结束、却还没有回答的时候，比如 `ToolServer.close()` 取消了连接：结束前照样放弃这个调用，确认卡撤回。
- **结束**：空闲（默认 10 分钟，ClientDriver 给出最终回答）、到步数上限（默认 400）、工具结束了这一轮、失败，或别的停止。还在排队的调用回"没有执行"，下一个调用开新任务。
- **暂停**：用户在手机上停止电脑任务（`task_run` 开的也算，见第 8 节），或 App 调 `pause()`：任务结束，之后的调用都回"已暂停"，直到用户允许（`allow()`）。暂停跨过服务器的重启（2026-12-15 修订，ADR `2026-12-15-toolserver-pause-across-restarts`）：`ClientTasks` 可以一开始就是暂停的（`pausedAtStart`），Hub 按上一次开始的暂停建下一次开始的任务。暂停也跨过进程（2026-12-25 修订，ADR `2026-12-25-toolserver-pause-persisted`）：写进 `noBackupFilesDir/toolserver/pause.json`，进程里的第一次开始按它。
- **拒绝的审计**（`McpAudit`）：回"队列已满""已暂停""没有执行""另一个任务在进行"这四种固定文字之前，服务器先往自己的审计文件 `mcp/audit.jsonl`（走 StoragePort）追加一行，再发送；写不进去就回 `-32603`，不发那段文字。
  - 一行记时间、JSON-RPC id、工具名、文字的键（`queueFull`、`paused`、`notRun`、`busy`，不是全文）和 taskId（没有任务时为 null）。不记参数：参数里可能有要输入的文字。
  - 不写进 session 日志：回 paused、notRun 的时候，那个任务的日志通常已经关了；回 queueFull 的时候，日志在 AgentLoop 手里；要写进去就得改 agent 包，还会碰到 SessionInvariants。
  - 文件至少留最近 `maxLines` 行（`McpAudit`，默认 1000，可设 10–10000），最多是它的两倍：再多就改写成只剩最近那些行，末尾写了一半的行丢掉。每一行在写之前就计数，所以调用方在写完后被取消也算数；没写成的行只会让改写提前。
  - 一个存储同一时间只开一个审计：拥有存储的一方创建 `McpAudit`，交给这个存储上的 `ClientTasks`，关掉以后才建下一个。App 的服务器每次启动建一个，这次启动的任务收尾以后关掉。同一个存储上同时开着两个审计会丢行：一个改写文件时，另一个打开着的句柄还指着旧文件。`ClientTasks.close()` 不关审计，所以服务器关闭过程中的拒绝照样记下。
  - **边界**：
    - 只有不带手机数据的固定文字，可以不经记录直接给电脑：instructions 和进度通知，它们由金样钉住；进度里回显的 progressToken 是客户端自己的值。
    - 被拒的回答一定先进审计文件。
    - 审计文件和 session 日志一样留在手机上，默认不上传（AGENTS §6）。
  - **电脑发来的内容留下哪些**（都只在手机上，不进 logcat，默认不上传）：
    - session 日志：已接纳调用的工具名、参数和 reason，以及客户端自报的名字（任务的第一条用户消息）。它们是模型可见的步骤，回放靠它们重建请求，不能省。
    - 审计：被拒调用的 JSON-RPC id 和工具名。字符串 id 最长 128 个字符（`JsonRpcId.MAX_LENGTH`），更长的请求本身无效，走不到审计。被拒调用的参数不记。
    - 令牌只留 SHA-256 摘要。

### 3. tools/list 和 instructions：和 App 同一份定义

- **tools/list**：
  - `name`、`description`、`inputSchema` 就是 `ToolDef` 的原样；
  - annotations 由 `RiskClass` 推导：READ 只读，其他都标 destructive、非幂等；全部 openWorld；
  - 例外是 `hand_to_user`：标 `readOnlyHint=false`、`destructiveHint=false`、非幂等（`ToolAnnotations.INTERRUPTS_USER`）。它不改 App 里的东西，但会把任务挪到用户的屏上、打断用户；标只读的话，客户端可能不问用户就调。它的 `RiskClass` 不变，`RiskClass` 是给 policy 用的；
  - 结果不分页。现行版本还带 `ttlMs`（24 小时）和 `cacheScope: "private"`。
- **暴露的工具**：PHONE 组的 10 个，加上 `hand_to_user`；App 的服务器还在它们后面列出任务级的 4 个（§8）。
- **instructions**：MCP 引导块（`McpInstructions.INTRO`）加上 `SystemPrompt.SCREEN_FORMAT` 原块。这几块同时也是电脑任务的系统提示，所以 `request/header` 记下的就是电脑看到的东西。
- **金样**：都在 `prompt-surface/mcp/`。

### 4. 包和覆盖

- **`core.protocol` 是能力包**，`core.protocol.http` 也算在它里面（`PackageDependencyTest` 有反例）：
  - 可以引用契约包，最高到 agent；
  - 不引用任何别的能力包：工具清单和屏幕格式块都由装配作为值传进来；
  - agent 等契约包不认识它。
- **覆盖门槛**：`core.protocol` 和 `core.protocol.http` 都进 `koverVerifyCritical`，要求 100% 分支覆盖。

### 5. HTTP、令牌和服务（这里只记结论）

- **HTTP 服务**：手写 HTTP/1.1，放在 `core.protocol.http`，不新增依赖。
  - 请求体只认 `Content-Length`：带 `Transfer-Encoding` 的请求拒绝，不解析 chunked。实测的三个客户端（§7"请求行前面有空行"一条列出）发的请求都带 `Content-Length`，没有一个用 chunked；其他客户端未实测。
  - **头值里有非法字符**（可见 ASCII、空格、制表符以外的字符）：回 400，正文是不带 id 的 JSON-RPC 错误 `-32020`，文字固定。规格 2026-07-28 Server Validation 的原文是 "When rejecting a request due to header validation failure, servers MUST return HTTP status 400 Bad Request and MUST include a JSON-RPC error response using the following error code"，列出的失败条件里有 "A header value contains invalid characters"，对应的码是 `-32020`。空正文会让两代都支持的客户端以为这是旧版服务器，退回去发 `initialize`。请求行不合格、头名不是 token、折行这些是 HTTP 本身的格式错误，照旧回不带正文的 400。
  - 不支持流水线：前一个响应没写完时到了下一个请求，就关闭连接。
  - 只绑 127.0.0.1，默认端口 29470，默认关闭。端口选在别的程序取端口的范围之外：
    - Linux 和 Android 的临时端口是 32768–60999，adbd 的无线调试端口和各个 App 的出站连接都从这里取。原来的 47311 就在里面，偶尔会撞上。
    - macOS 和 Windows 的临时端口是 49152–65535。电脑上 `adb forward tcp:<端口>` 绑的是电脑这头的同一个端口。
    - App 找无线调试端口时，回退扫描的是 30000–65535，29470 不在里面，扫描不会碰到自己的服务器。
    - IANA 的 29170–29998 整段没有分配。开发机上常见的 adb 服务（5037）、模拟器（5554–5585）、frida（27042）也都避开了。
  - 每个请求都要校验 Host、Origin 和 Bearer 令牌。
  - **检查顺序**（`Gate`）：Host → Origin → 限速 → 令牌 → 路径 → 方法 → `Content-Type` → 请求体长度。令牌验过以后才读请求体；没令牌的请求看不出后面哪一项有问题。
    - 所以不带令牌的 `OPTIONS` 回 401，带令牌的才回 405；不发任何 CORS 头。依据是 2026-07-28 Streamable HTTP 的 "Security & Endpoint"，原文是 "Servers MUST validate the `Origin` header on all incoming connections to prevent DNS rebinding attacks."、"If the `Origin` header is present and invalid, servers MUST respond with HTTP 403 Forbidden." 和 "Servers SHOULD implement proper authentication for all connections."；2025-11-25 Transports 的 "Security Warning" 是同样的三句。Origin 那句和认证那句说的都是所有连接，没有给 `OPTIONS` 开例外，所以它和别的请求一样先查 Origin，再查令牌。前提有两条：不支持浏览器里的 MCP 客户端（浏览器要带 `Authorization` 就得先发预检，预检不带令牌，过不了 401）；Origin 检查排在令牌前面，浏览器发来的跨源请求在 403 就停下。
  - **限速**：一分钟内认证失败 10 次，之后一分钟所有请求都回 429 + `Retry-After`，正确的令牌也一样。
    - 只有带了 `Authorization` 头、校验又失败的请求才算一次失败。不带的回 401，不计数：网页里的 `<img src>`、链接预取既不带 `Origin` 也不带令牌，要是也计数，手机或电脑上随便一个网页每分钟发 10 个请求，就能把电脑一直挡在 429 外面。浏览器的跨源请求要带 `Authorization`，得先发预检，预检带 `Origin`，在计数前就被 403 挡掉。
    - 本机的恶意 App 故意发错令牌造成锁定，这种情况我们接受。它得先装在手机上；锁定期间令牌也照样猜不出来。
  - **上限**：
    - 请求头最多 16 KiB、64 行；
    - 请求体默认 256 KiB；
    - 同时最多 6 个连接，多出的回 503 + `Retry-After`。连接数至少要是排队上限 + 2：每个排队的调用占一条流，正在跑的调用一条，再留一条给通知（比如旧版的取消）；不满足就在构造服务器时失败。默认排队上限是 4，所以连接数默认 6，不然第 5 个并发调用拿到的是 503，走不到"队列已满"。
    - 回 503 的同时也最多 6 个（`maxTurnedAway`，1–16，带校验的配置字段）。回完先结束输出，再读客户端还在发的内容，最多 1 秒，然后关：带着没读的字节关连接会发 RST，客户端可能还没读到 503 就丢了。超过这 6 个的连接直接关，什么也不回。这样一大批连接涌进来，服务器最多也只为它们占 6 个线程、每个至多 1 秒。
    - 1 秒的等待不缩短：有了上一条的上限，它的代价已经有界；缩到 100–200 ms，经 `adb forward` 这类慢一点的路径时，客户端的请求可能还没到齐连接就关了，503 被 RST 冲掉。
    - 本机的 App 不带令牌也能占满连接槽：每条连接要到读头期限（默认 10 秒）才被关，它关一条就再开一条，电脑的新连接就一直拿到 503。这种情况我们接受，理由和上面的锁定一样：它得先装在手机上，拿不到令牌，也调不了工具。缩短读头期限挡不住它（实测 2 秒时，25 秒里电脑只连进来 1 次），反而会切掉慢一点的合法连接。
    - 阻塞的 socket 调用（accept 也算）跑在服务器自己的 `Dispatchers.IO.limitedParallelism(2 × 连接数 + 回 503 数 + 1)` 上：服务中的流同时有一个读（看客户端走没走）和一个写，回 503 的连接一个，accept 一个。这个视图不占 `Dispatchers.IO` 的 64 个线程，所以服务器占不满 App 的 IO 线程，App 的 IO 线程占满了服务器也照样 accept 和回答。洪泛时 App 的 IO 派发等待在 50 ms 以下、服务器线程不超过这个数，都有常驻测试。
  - **期限**：
    - 请求头从第一个字节算起总共 10 秒，不是每次读 10 秒，所以一秒一个字节的慢连接也会被切断；
    - 请求体 10 秒；
    - 每次写 10 秒；
    - keep-alive 空闲 30 秒。
  - **`tools/call` 的回答**：用 SSE 流。等待期间每 15 秒发一个 keep-alive 注释。调用在等手机上的用户，并且请求带了 `progressToken` 时，改发 `notifications/progress`；它的 message 是固定文字，不带确认卡的任何内容。其他请求回 JSON。
  - **拒绝之后**：先半关输出，再把客户端还在发的内容读 1 秒丢掉。直接关闭会触发 RST，响应可能丢。
- **令牌**：
  - 通常由电脑上的脚本（`scripts/toolserver.sh`）生成，经一个只接受 shell uid 的 ContentProvider，把它的 SHA-256 交给手机；
  - 也可以在手机的电脑页生成：只显示一次，显示它的对话框禁止截屏和录屏（`FLAG_SECURE`），关掉以后手机上就没有原文了；
  - 手机只存摘要，比较用常量时间；
  - 令牌和摘要都不进 logcat。
- **前台服务**：用单独的 `ToolServerService`，设置开着时从可见的页面启动（phase1 §8）。

### 6. 旧版里断线也算取消

旧版规格（2025-11-25、2025-06-18 的 Streamable HTTP，"Sending Messages to the Server"）原文是 "Disconnection SHOULD NOT be interpreted as the client cancelling its request." 和 "To cancel, the client SHOULD explicitly send an MCP `CancelledNotification`."。我们不支持续传：流一断，结果就送不到了。为一个没人会收到结果的 GUI 动作继续执行，比停下更危险，所以旧版的断线也按取消处理：停止这次运行，确认卡撤回，调用记 CANCELLED。这是有意偏离那条 SHOULD NOT；2026-07-28 本来就改成了 "Closing the SSE response stream MUST be treated by the server as cancellation"。`notifications/cancelled` 照样有效（`McpOutcome.Cancel`）。

### 7. 规格里的其他读法和偏离

规格原文取自 modelcontextprotocol 仓库提交 `06e9234`。

- **不发 priming 事件**：2025-11-25 的 Streamable HTTP 原文是 "The server SHOULD immediately send an SSE event consisting of an event ID and an empty `data` field in order to prime the client to reconnect (using that event ID as `Last-Event-ID`)."。我们不支持 GET，也不支持 `Last-Event-ID` 续传，发了 priming 只会让客户端来一个回 405 的 GET。2025-06-18 没有这一条，2026-07-28 删掉了。
- **`initialize` 要 2026-07-28 时回 2025-11-25**：2025-11-25 Lifecycle 的原文是 "If the server supports the requested protocol version, it MUST respond with the same version. Otherwise, the server MUST respond with another protocol version it supports. This SHOULD be the _latest_ version supported by the server."。我们的读法：2026-07-28 没有握手，Versioning 里 "An `initialize` request selects legacy semantics"，所以握手只能谈成一个旧版本，回的是最新的旧版本 2025-11-25。
- **电脑任务跨调用延续，客户端不传 id**：2026-07-28 Statelessness 的原文是 "State that needs to span multiple requests (e.g., long-running tasks, application-level handles) MUST be referenced by an explicit identifier the client passes on each request."。我们的读法：电脑任务是手机这台设备的状态，和前台是哪个 App、屏幕上是什么一样，不是客户端的会话。手机上只有一个任务槽，客户端怎么连都进当前这一个任务。协议层面的上下文（版本、能力、客户端身份）每个请求自带，不靠之前的请求或连接推断。评测 harness 要让两个用例之间不串任务，用 `task_cancel`。
- **静态 Bearer 令牌，不走 MCP 的 OAuth**：Authorization 的原文是 "Authorization is OPTIONAL for MCP implementations."，Base Protocol 的原文是 "clients and servers MAY negotiate their own custom authentication and authorization strategies."。401 只带 `WWW-Authenticate: Bearer`，没有 `resource_metadata`；令牌在路径前检查，所以 `/.well-known/oauth-protected-resource` 也回 401。
- **没实现的方法先回 404，再查 `Mcp-Name`**：2026-07-28 的 Streamable HTTP 有两条 MUST："If the server does not implement the requested RPC method, it MUST respond with `404 Not Found` and a JSON-RPC error with code `-32601`"；Server Validation 里 "A required standard header (`MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name`) is missing" 回 `-32020`。规格没说两条谁先。`resources/read` 这类方法我们不执行，回 `-32601` 对客户端更有用，所以先查方法。
- **半关闭就算离开**：客户端发完 `tools/call` 就关掉自己的发送方向（`shutdownOutput`），流上读到 EOF，这次调用按断流放弃，确认卡撤回。MCP 规范没有相关条文，这是本项目的兼容性决定。拒绝以后读 1 秒再关（§5）是服务器自己的做法，不说明客户端会半关闭。
- **请求行前面有空行时回 400**：RFC 9112 §2.2 的原文是 "In the interest of robustness, a server that is expecting to receive and parse a request-line SHOULD ignore at least one empty line (CRLF) received prior to the request-line."。我们不跳过：实测的三个客户端都不这样发，服务器只服务本机的客户端，请求边界保持一种解析路径。实测（2026-11）用 MCP Inspector CLI 2.16.0、官方 Python SDK 2.3.0、Claude Code 2.1.330 的 `claude mcp list`，连本机 JVM 上的服务器，抓线上字节：同一连接上连发的请求，请求行前面都没有空行。其他客户端未实测。

### 8. 任务级：把整件事交给手机上的模型

- **工具**（`TaskTools`）：`task_run`、`task_status`、`task_wait`、`task_cancel`。
  - 和 phone 工具在同一个 `/mcp`、同一个 `tools/list` 里，排在它们后面（`ToolServer` 构造时检查）；
  - 由服务器自己回答（`TaskCalls`），不是电脑任务的步骤：不填 `reason`，不进电脑任务的队列，也不经过 ClientDriver。手机上的任务是 App 的普通任务，照常经过 PolicyEngine；
  - 定义、拒绝文字（`TaskTexts`）和报告的格式都是模型可见的，金样在 `prompt-surface/mcp/`。
  - `tools/list` = 电脑任务的工具 + `TaskTools.listed(ClientConfig)`。任务级的定义只由构建和 `ClientConfig` 决定，不进任何日志：电脑一侧"可见 ⟺ 已记录"的例外。`maxWaitMs` 写进 `task_wait` 的说明里，要记进日志就得改 session 格式，现在不做，算已知例外。
- **手机这一侧**是 `PhoneTasks`：core 只调它，App 用任务槽实现（`AppPhoneTasks` 接 `TaskController`）。
- **`task_run`**：参数 `prompt`（1–4000 个码点）、`unattended`、`maxSteps`（1–1000）。
  - 用手机上设置的主模型和安全档位开一个新任务，和对话页的任务一样；prompt 就是第一条命令；
  - `unattended` 只会往严里改：请求里是 true，或者电脑页设成"直接拒绝"，要确认的动作都直接拒绝，提问和转交也不等用户；
  - `maxSteps` 只会往小里改：比手机上的每轮步数上限大时，按手机上的；
  - 两项都在任务开始时定下（`task/start` 记下 unattended；步数上限在任务的装配里），之后每一轮都一样；
  - 任务固定在主屏上跑，开之前不问用户（不走选屏和开始前的检查），和电脑的工具任务一样：电脑要立刻得到回答，无人值守时也没有人能回答；
  - 手机上没有工作的任务（做完了、停住了）让位，和在手机上开新任务一样；
  - 开成了立刻回报告，这时任务可能还在打开；
  - 开不了时回固定文字，先进审计文件：服务器暂停中（"已暂停"，和工具级同一句）；手机的任务有工作（电脑的工具任务正在打开时也回这句：它从拿到任务槽到开成之间，槽归它，开不成或调用被放弃时把槽还回来）；电脑的工具任务还在（文字里带它的 taskId，让电脑先 `task_cancel` 它）；没设好主模型；主模型要重新输入 key；建不了任务的记录；其他错误。
- **找任务**：`task_status`、`task_wait`、`task_cancel` 只认 `PhoneTasks.find` 给的任务：电脑开的（`task_run` 开的，或者 phone 工具调用所在的电脑任务），而且仍是手机上当前的任务。
  - 用户在手机上开了新任务、别的任务占了槽、服务器关了，旧任务就查不到，回"没有这个任务。"；
  - 等待和停止之后再查一次：等的时候任务被换掉了，也回"没有这个任务。"，不回别的任务的报告。
- **报告**（`TaskReport`）：从 phase 和日志推出。一个紧凑的 JSON 对象，放在 structuredContent，序列化以后也放进 text。
  - 有：state（running、waiting_for_user 和等什么、done、idle、stopped 和原因）、最后一轮怎么结束、最终回答（没做完时是它的说明）、步数、模型请求数、开始和更新的时间；
  - 没有：屏幕文字、截图、工具结果、调用参数、reason、确认卡和问题的内容、用户在手机上的回复；
  - 最终回答可能引用屏幕内容（"余额是…"），它就是电脑要的产出，所以给；
  - 停止原因只报 user、shutdown、limit、error。服务器关掉（`SERVER_CLOSED`）报成 shutdown；它出现时电脑已经查不到这个任务了。
- **`task_wait`**：等到任务不再运行（做完、停住、被停止、在等手机上的用户），或者到了 `timeoutMs`（1 秒到 `maxWaitMs`，`maxWaitMs` 默认 1 分钟、最多 5 分钟；不填时是 30 秒，`maxWaitMs` 更短时取 `maxWaitMs`），到期时 `timedOut` 是 true。期限只管等待本身。
- **`task_cancel`**：以 `StopCause.USER` 停止，等它停下再回报告。电脑的工具任务也能这样结束：服务器不暂停，下一个 phone 工具调用开新任务。这时报告里是它最后那个运行的结局：停止，或者这一轮先结束了的完成、空闲（空闲期限、工具结束本轮、步数上限），和跟随协程跟上以后一样：`ClientTasks.end` 交回任务结束时的运行（它是最后一个，之后不会再有），等这个运行到了结局（停下、完成或空闲）才交回：空闲期限到时任务已经结束，运行还在记这一轮的结束；回报告以前就发布出来，手机的任务槽还没跟上这个运行也一样；任务已经结束、之后也没开新任务的，再 `task_cancel` 也交回这个运行，什么都不做。这和手机上的用户停止它不同，那会暂停服务器。
- **放弃**：电脑断流或取消时，只读的 `task_status`、`task_wait` 连同它们的工作一起结束；`task_run`、`task_cancel` 照常做完，电脑收不到结果，instructions 里让它用 `task_status` 核实。
- **手机上**：`task_run` 的任务出现在对话页，轨迹卡、确认卡、停止按钮都和手机自己的任务一样。
  - 用户停止它（对话页的停止按钮，或服务器通知里的"停止"），就以 `StopCause.USER` 停这个任务，同时暂停服务器（`ClientTasks.pause()`，和停工具任务一样）：之后的调用，`task_run` 也一样，回"已暂停"，直到用户点"允许继续"。只停任务的话，电脑下一次 `task_run` 马上又开一个。电脑的一次 `task_run` 正在等它让位时，用户停止它或暂停服务器，这次 `task_run` 也不开新任务，回"手机的任务有工作"那句。暂停要等 `ClientTasks` 的锁（另一个调用可能正拿着），所以从点下的那一刻就算数：每次暂停记一个只增不减的序号（和下面"正在暂停"的登记是同一份：`ClientTasks` 一步改两项，App 的任务槽和 `task_run` 都从它读，不另记），`task_run` 在让位以后、新任务开好以后、把第一条命令交给它的那一刻各对一次，序号变了就不开（开好了就以 `USER` 停下、不交命令；交命令那一刻对的是交出前最后一次，在那之后才记下的暂停看到的是已经交了命令的任务），"允许继续"以后也一样；之后新来的 `task_run` 照常开。电脑新来的 `task_run` 也从点下的那一刻算：暂停还在等锁时来的，回"已暂停"，不去问任务槽。phone 工具调用也从点下的那一刻算：`ClientTasks` 在等锁以前就记下"正在暂停"，之后拿到锁的调用（包括点下以前就在等锁的）都回"已暂停"，不开任务、不进已开的任务；任务槽也不再给电脑的工具任务；任务里已经排着的调用也不再交给 loop：driver 取下一条时在自己的锁里读这份登记，登记在先，调用就留在队列里，等暂停拿到锁回"已暂停"，取出在先的就是正在执行的那一条，照常做完、随后被暂停停下；暂停在等锁时被取消，队列照常往下走；只是 driver 的空闲期限把暂停待处理的时间也算在内，期限到时暂停还在待处理，driver 就关闭，排着的调用回"未执行"，暂停随后被取消也不补跑。因电脑放弃调用而停下、保留着的任务，暂停提出以后也不再续开新运行，在暂停之前就在等锁的 run 的 watcher 也一样；这时暂停在等锁时被取消，任务就停着，排着的调用等电脑的下一个调用把它续上（这个调用因为队列满被拒，也照样续上）；电脑这时 `task_cancel` 它，排着的调用回"未执行"。只有点下时正拿着锁的那一条照常往下走：已经拿到任务槽的开成任务，或者排进已开的任务，但同样不交给 loop，随后暂停把这个任务停掉、排着的调用回"已暂停"；还没拿到任务槽的拿不到，回"已暂停"。电脑自己的 `task_cancel` 不暂停；
  - 它有工作时，服务器通知给"停止"，不给"暂停"。通知的 intent 带着任务 id，送到时手机上已经换了任务就什么都不做；它还在打开、没有 id 时也给"停止"，intent 带的是它在本进程里的序号（`TaskView.started`，开始打开时就定下），送到时序号对得上才停，和对话页这时的停止一样：当场暂停服务器，任务一开好就以 `USER` 停下、不交第一条命令；换成了下一个任务，或者它已经变成手机自己的任务，就什么都不做。过时的"暂停"送到时它有工作，也按停止处理。服务器已暂停、任务还没停下时，通知写任务正在停止，停下以后才写已暂停；
  - 用户发命令时，先停掉它、等它停下，命令进手机自己的新任务；
  - 有工作时服务拿 partial wake lock，时长是 App 任务等用户的三个上限（确认、提问、转交）中最长的，再加 10 分钟。
- **服务器关掉**：设置关掉、重启（改端口、改截图、配对、取消配对）、服务结束，都算。
  - 电脑开的任务（工具任务也一样）都查不到了，下一个服务器也查不到；
  - `task_run` 开的任务变成手机自己的。还有工作的，以 `StopCause.SERVER_CLOSED` 停下，session 日志里看得出是服务器关了；没有工作的不动。用户再发消息就接着做，仍按开始时定下的 unattended 和步数上限；
  - 关的顺序照旧：先关电脑的工具任务，再关服务器，等连接和工具任务收尾；然后从任务槽撤下，这时才停 `task_run` 的任务，再等它的停止记录写完（phase 到 Stopped）。几段等待合起来最多 10 秒，到期还没写完的留在后台，命令要等它停下；重启时这段时间状态是"正在启动"。关服务器本身失败（抛异常）时，照样从任务槽撤下、停任务，失败随后照常传出；后面的收尾步骤也失败的，附在这个失败上（suppressed），不顶替它；
  - 服务结束时，`onDestroy` 不等收尾（它在主线程上，等就会卡死收尾），服务的 wake lock 随之放掉。收尾由 Hub 在上面的 10 秒以内尽力做完：收尾期间它拿一把自己的 partial wake lock，最多 10 秒，收尾结束就放；
  - 电脑的工具任务照旧由 `ClientTasks.close()` 以 SHUTDOWN 结束；
  - `task_run` 开任务途中服务器关了（从开始关闭算起，不等连接和工具任务收尾、从任务槽撤下）：还在等旧任务让位时就关了的，不开新任务，回"手机的任务有工作"那句；新任务开成时才发现关了的，不给电脑跟进，不交第一条命令，在放开任务槽之前以 `StopCause.SERVER_CLOSED` 停下。任务槽没有服务器、或者服务器已经开始关闭时，`task_run` 回"手机的任务有工作"那句；
  - **代价**：配对第二台电脑也会重启服务器，第一台电脑正在跑的 `task_run` 任务就被停掉。

## Alternatives considered

- **只做现行版本**：2026-11 还有不少客户端只会旧版握手，接不上。**只做旧版**：现行版本的客户端先发现行请求，旧版服务器回的 400 认不出来，客户端只能自己退回去，有的客户端不会退。所以两代都做。
- **旧版发会话号、在服务器上保存会话状态**：多出一份连接状态要管（过期、DELETE、404），而规格允许服务器不发。工具调用归哪个任务按令牌定，不按连接定，和现行版本的无状态模型一致。
- **另写一个派发器，直接调 `Tool.execute`**：PolicyContext 的推导、屏幕判定（WITHHELD）、执行事实、单提示锁、停止和修复都要再写一遍，两份实现迟早不一致，危及铁律 1、3。**给 AgentLoop 加一个"外部步骤"入口**：要改 agent 包和 phase1 §3.8，效果和 ClientDriver 一样，代码更多。
- **需要确认的动作先回 pending**：主循环里那个调用这时还没有结果，下一个调用照样得等，而且电脑看到的和日志对不上。**用 MCP 的 tasks 扩展**：客户端支持情况不明，M2 以后再评估。**用 elicitation 让电脑那边确认**：违反"花钱确认只能在手机上点"。
- **用官方 MCP Kotlin SDK（`kotlin-sdk-server` 0.16.0）**：会带上整套 Ktor 3.5.2 和 kotlin-logging；对 2026-07-28 支持到什么程度没核实；边界校验和各项上限也不由我们控制。
- **用 Ktor server CIO 3.6.1**：依赖树大（ktor-server-core 会拉进 kotlin-reflect、typesafe config、slf4j-api），慢连接和头大小的限制要去查 CIO 的配置。
- **用 NanoHTTPD 2.3.1**：2016 年以后没有发布，没有 SSE。
- **令牌的交付方式**：
  - `run-as` 读文件：release 构建用不了，手机上还得存明文；
  - 只在设置页显示：用户得手抄到电脑上；对话框不禁止截屏的话，录屏和截图会带出去；
  - 打进 logcat：违反隐私规则；
  - 写到 /sdcard：别的 App 能读。

  所以主路径是 shell 专用的 provider，只交摘要；电脑页生成令牌是备用的，只显示一次，禁止截屏。
- **把 MCP 类型放进契约包**：只有 assembly 需要组合它们，放进契约包会让 agent 能看到电脑驱动。
- **`hand_to_user` 按 RiskClass 标只读**：客户端会当它没有副作用，不问用户就调，可它会打断手机上的用户。**为它改 RiskClass**：会改变 policy 的判定，而 policy 只看它对 App 的影响。所以只在 annotations 映射里开一个例外。
- **请求头每次读一个超时**：一秒一个字节的连接永远不会超时，一个连接槽就被一直占着。所以从第一个字节起算总期限。
- **调用放弃后结束整个任务**：客户端断一次线任务就没了，接下来的调用落到新任务、新日志里，同一件事的记录被切成几段。所以保留任务，下一个调用来时 resume，记录还在同一份日志里。
- **`task_run` 也进电脑任务的队列（`ClientTasks`）**：它要等手机上的模型做完整件事，排在队里会挡住后面的 phone 工具调用；它也不是电脑任务的一步，日志里没有它的位置。**由 ClientDriver 跑**：电脑任务的"模型"是电脑，`task_run` 的模型是手机上的，两种回复混在一个任务里，报告分不清是谁做的。所以任务级由服务器自己回答，任务走 App 的路径。
- **`task_status` 这几个认任何 TaskId**：电脑就能读到用户在手机上自己开的任务的最终回答。所以只认电脑开的、仍是当前的任务。
- **`task_run` 的任务也走选屏、开始前也问**：任务槽在开任务时持锁，电脑的调用要等用户回答才有结果；无人值守时没有人回答，调用就一直挂着。所以和电脑的工具任务一样固定在主屏、不问。电脑的任务上后台屏，等工具任务那边一起定。
- **服务器关掉时任务照常做完**：没有电脑能再查到它，结果只有手机上的人看得到；它的确认卡还在手机上等人，电脑那边却已经断了。停下更好懂，用户发消息就能接着做。
- **新服务器还能查到旧任务**：新服务器可能连着另一台电脑（重新配对以后），它会拿到前一台电脑交给手机的事和最终回答。所以服务器一关，旧任务都查不到。
- **服务器关掉时只停、不改归属**：停止的提示说"发消息可以接着做"，可是电脑开的任务收到命令会先停、再开新任务，提示就不对了；而且也没有电脑能再跟进它。所以它变成手机自己的任务。
- **停止原因记成 SHUTDOWN**：日志里就分不清是服务器关了，还是 App 的服务没了。所以加 `SERVER_CLOSED`。报告的停止原因不加新值：它出现时电脑已经查不到这个任务，报告的格式和金样也就不用改。
- **用户停 `task_run` 的任务时只停任务、不暂停服务器**：电脑下一次 `task_run` 马上又开一个，用户的停止等于没用。用户在手机上停止，意思是"别再动我的手机"，和停电脑的工具任务一样暂停。
- **服务结束时 `onDestroy` 等收尾写完**：它在主线程上，收尾也要主线程，等就卡死。`goAsync` 只有广播有；在 `onDestroy` 里重起前台服务，服务已经在结束，也撑不住进程。所以 Hub 自己拿一把有期限的 wake lock，尽力在期限内写完。
- **工具任务打开期间按"显示的任务还没有 runtime"判断槽被占**：`task_run` 自己开任务时也是这个状态，两种分不清；工具任务在拿槽之前的那段也看不到。所以由 `ClientTasks` 自己标记"正在打开"，从问启动器之前到开成或失败。
- **在关电脑的工具任务时就停 `task_run` 的任务**：要在撤下任务槽之前多一步，而撤下任务槽时用的是工具任务最后的 run，顺序已经定好；停在撤下的时候，几段等待照样合用一个上限。
- **只在配对另一台电脑时才停 `task_run` 的任务**：要分辨哪种重启换了电脑；现在不做，见"后果"。

## 后果

- **对客户端的要求**：
  - 要能配 Bearer 请求头。只支持 OAuth 的客户端连不上，我们不实现 MCP 的 OAuth 授权，规格允许自定义认证。
  - 现行版本的客户端必须发齐 `Mcp-Method`、`Mcp-Name`，不发的会被拒绝。
- **确认等待可能比客户端默认的工具超时长**（电脑任务默认等 5 分钟）。要在接入说明里写明，让用户调高超时；客户端带了 progressToken 时，等待期间会收到进度通知。
- **契约变更**：电脑任务的请求头协议记 `ModelProtocol.EXTERNAL`。
- **服务器的每次重启都停掉 `task_run` 正在做的任务**，配对第二台电脑也一样：第一台电脑的任务被停，只能由电脑重新开，或者由手机上的用户发消息接着做。
- **打开中的"停止"按进程计序号**：序号每个进程从 1 数。旧进程留下的"停止"（例如被通知监听类 App 缓存后重放）理论上能对上新进程里第 1 个正在打开的 `task_run` 任务，结果是停掉它并暂停服务器，方向是保守的。进程没了，前台服务的通知也跟着消失，用户自己点不到旧的"停止"。
- **什么时候重新评估**：
  - 规格变了（2026-07-28 刚发布几个月）；
  - 主流客户端都用上了现行版本：可以去掉旧版；
  - 有客户端要发 chunked 请求体：实测的三个客户端都不发（§5），其他客户端未实测；
  - 要支持局域网监听：M1 没有这个设置项，要做必须另写 ADR。

## 修订

- 2026-12-13：只改端口或截图的重启不再停掉电脑 `task_run` 开的任务，见 ADR `2026-12-13-toolserver-restart-keeps-run-task`。上面"服务器关掉"一节和"代价"一条在这种重启下以那份 ADR 为准。
