# core 公共契约：值类 id、`<域>/<名>` 事件类型、严格的 JSONL 日志、分层的错误类型，Konsist 守包依赖

- 日期：2026-11-01
- 状态：采纳

## 背景

M1/M2 的主循环、OpenAI 系适配器、Anthropic 适配器、PolicyEngine、屏幕格式与工具、Android ScreenPort
会并行开发，它们共用 `:core` 的类型和接口。这些契约一旦有人依赖就很难改，尤其是 session 日志：
**已写下的日志必须永远能按原意读回**（`docs/design/phase1-architecture.md` §3.9 规则 4），
而"模型可见 ⟺ 已记录"要求日志里的信息足够重建每次请求。

需要定下来的问题：可空性怎么用；id 长什么样；事件 type 怎么命名；错误分几层；多态类型怎么序列化；core 内部的包怎么划分、用什么工具守住依赖方向。

## 决定

### 1. 可空性

- `null` 只表示"没有 / 不知道 / 没做"，每个可空字段的 KDoc 写明 `null` 的具体含义。例：`ScreenSnapshot.ocr == null` 是没跑 OCR，`emptyList()` 是跑了没识别到；`Usage.reasoningTokens == null` 是 provider 没报。
- 集合和布尔值不可空：空集合就是"没有"，不用 `null` 表示空。
- 可选字段给默认值，只给大多数调用方不关心的字段。`Envelope.surfaceOp` 不可空，默认 `Append`（设计稿原为 `SurfaceOp? = null`，见下文"偏离"）。
- 互斥的几种状态用 sealed 类型，不用几个可空字段拼：`SurfaceAllocation`、`Verdict`、`ActionOutcome.Status`、`DecodedLine`。
- 字段之间的不变量写在 `init` 里 `require`（"`secret` ⇒ `value == null`"、"`interrupted` ⇔ `stopReason == null`"、"`answer` 存在 ⇔ `ANSWERED`"）。反序列化走同一个 `init`，所以坏数据在解码时就被拒绝。

### 2. id

- 跨边界的 id 都是 `@Serializable @JvmInline value class`，JSON 里是裸字符串，`toString()` 返回原值。
- 默认不透明：非空白、≤ 256 字符、无控制字符；core 不解析其内部结构，也不负责生成（主循环决定生成方式，测试里可注入）。
- 少数 id 有格式，因为它们会进文件路径或屏幕格式：
  - `SessionId`：一个文件名段 `[A-Za-z0-9._-]{1,128}`，不能是 `.` 或 `..`；
  - `BlobRef`：64 位小写 sha256 十六进制；
  - `ElementRef`：`[a-z]+[1-9][0-9]*`（屏幕格式里的 `e12`）；
  - `StoragePath`：相对路径，每段 `[A-Za-z0-9._-]{1,255}`。

### 3. 事件 type 命名

- 形如 `<域>/<名>`，全小写，单词间用 `-`（`[a-z]+(-[a-z]+)*/[a-z]+(-[a-z]+)*`），由各事件类的 `@SerialName` 给出。
- `SessionEventTypes` 是唯一登记处，同时登记每种类型的 `ignorable`。测试核对三者一致：登记表、`SessionEvent` 密封层次、样例。
- **`ignorable` 由类型决定，不由写入方决定。** 推导模型消息、回合结构、任务设置要用到的类型，以及不变量检查执行和运行规则要用到的类型，不可忽略：
  - `task/start`、`task/level-changed`、`task/stopped`、`session/resumed`；
  - `turn/*`、`step/*`、`inbox/spliced`、`user/message`；
  - `request/header`、`assistant/message`、`context/reasoning-dropped`；
  - `tool/call`、`tool/result`、`policy/verdict`、`tool/started`、`tool/executed`；
  - `compaction/summary`、`compaction/prune`。

  其余只用于轨迹、诊断、审计和回放，可以忽略：
  - `assistant/attempt`、`request/retry`、`side/request`、`side/response`；
  - `approval/*`、`question/*`、`handoff/*`、`prompt/withdrawn`；
  - `compaction/start|end`、`screen/*`。

  `policy/verdict` 和 `session/resumed` 是不可忽略的事件（第 13 节）。
- 名字和 `ignorable` 发布后不再改。改负载形状就升格式版本，并写迁移函数。

### 4. 错误分层

| 层 | 类型 | 谁处理 |
|---|---|---|
| 构造校验 | `IllegalArgumentException`（`require`） | 编程错误；边界处转换成本层错误（日志解码时成为 `SessionCorruptedException`，工具参数成为 `ToolStatus.INVALID_ARGS`） |
| 模型 | `sealed class ModelError : Exception`，带可序列化的 `kind: ModelErrorKind`，`retryable` 由 kind 决定 | 适配器只抛 `ModelError`；`CancellationException` 原样传播；日志里记 kind |
| 存储 | `IOException` 家族：`StoragePort` 的一切失败；`SessionLogException`（corrupted / unknown type / unsupported version / write / flush）；`BlobCorruptedException`；`ScreenUnavailableException` | 写或刷盘失败后 `SessionStore` 不再接受写入，调用方停止任务；重新 `open` 时修复截断的尾行 |
| 业务结局 | 不是异常：`ToolResult.status`、`Verdict`、`ActionOutcome` | 工具"现在做不了"用结果说明；`PolicyEngine.evaluate` 不抛异常 |

### 5. 多态序列化

- **嵌套的多态类型**都用 sealed 加 `@SerialName`（snake_case），判别字段是 kotlinx 默认的 `"type"`。不用 `SerializersModule` 开放多态，也不改 `classDiscriminator`。涉及的类型有：
  - `Part`、`Credential`、`ContextEditPolicy`；
  - `Target`、`UiAction`、`LaunchTarget`、`ActionOutcome.Status`、`SurfaceCapability`；
  - `Verdict`、`SurfaceOp`、`SideOutcome`。
- **事件不走 kotlinx 多态。** `Envelope.type` 就是判别符，`data` 是不带 `type` 的负载对象，由 `SessionEventTypes` 按 type 选 serializer。这样遇到未知 type 时可以先看 `ignorable` 再决定跳过还是拒绝，并报出 seq。
- **Json 配置**：
  - Envelope 用 `encodeDefaults = false`：默认值 `ignorable=false`、`surfaceOp=Append`、`sources=[]` 不写出。
  - 文件头和负载用 `encodeDefaults = true`：负载完整写出，以后改了默认值也不会改变旧日志的含义。
  - 不认识的键一律拒绝。加字段就要升版本。
  - enum 按常量名写出，**常量名是格式的一部分**，不能改名。所有落盘的 enum 常量名、sealed 判别名、事件 type 及其 `ignorable` 都列在 `core/src/test/resources/session-format/format-names.txt`，`FormatNamesTest` 逐项比对；core 里其余 `@Serializable` 的 enum / sealed 必须登记为"不落盘"。
- **格式版本**：
  - 第一行文件头 `{"format":"phoneagent.session","version":N,…}`；
  - `SessionMigration(fromVersion)` 在原始 envelope JSON 上把版本 v 迁到 v+1；迁移链必须连续到当前版本；
  - **v1 格式的发布点（冻结点）是第一次公开发布 APK。** 在那之前，
    `core/src/test/resources/session-format/v1/session.jsonl` 允许重新生成，只用下一条的生成任务，
    加字段也不升版本：手机上只有开发和测试用的构建，它们写的日志不要求新构建读得出；
    从那之后永不改写。本 ADR 最初的契约合入前，第 9、11、12、13 节的变更各重新生成过一次。
    当时还没有任何代码在测试之外写过 v1 日志。之后的重新生成记录在各节里。
    （原来定的冻结点是第一个 M1 PR；M1 的 PR 合入以后，各节照"v1 未发布"原地重新生成，2026-12-12 改成按发布算。）
  - **新增不升版本**：新增 enum 常量或事件类型，只在同一个提交里登记进 `format-names.txt`，不升版本，也不加迁移（`FormatNamesTest` 只对改名和删除要求新版本）。旧构建读新构建写出的日志不受支持：侧载不能降级安装，同一台手机上不会有旧构建去读它。改名、删除、加字段仍要升版本。
  - fixture 只由 `./gradlew :core:generateSessionFormatFixture` 生成（约定插件 `phoneagent.session-format`），它拒绝写入已经存在的版本目录；测试只读 fixture，没有写回开关。
- **代码里写 `serializer<X>()`，不写 `X.serializer()`**：detekt 做类型解析时不跑 serialization 插件，后者在它看来是未解析的引用。
- 不可序列化的类型（运行时对象，不进日志）：`Delta`、`Frame`、`agent` 包的类型、`PolicyContext`、`ElementRisk`。

### 6. 包结构与依赖测试

- **契约包**及其层次：
  - 第 0 层：`core` 根包、`ids`、`text`（2026-11-13 加，见第 18 节）；
  - 第 1 层：`model`、`ports`；
  - 第 2 层：`tool`；
  - 第 3 层：`policy`；
  - 第 4 层：`session`；
  - 第 5 层：`agent`。

  契约包只引用比自己低的层，不引用能力包。
- **能力包**是其余所有包，分两种：
  - 契约包的子包，按前两段算作一个能力：`model.openai`、`model.anthropic`、`policy.rules`；
  - 其他顶层包：`storage`、`screen`、`tools`。

  能力包只引用契约包和自己，能力之间互不引用，由装配包 `assembly` 组装（2026-11-13 修订，见 ADR `2026-11-13-product-assembly`；原来写的是由 app 组装）。
- 规则写在 `core/src/test/kotlin/dev/phoneagent/core/architecture/PackageDependencyTest.kt`，用 **Konsist** 检查 import（含通配符），以及代码里的全限定类名和全限定函数调用。注释和字符串、字符字面量的文字不算，但字符串模板 `${…}` 里的代码照样检查（含原始字符串和模板里嵌套的字符串）。没有 package 声明的文件直接算违规。
- `core/src/test/resources/architecture/counterexample/` 里放了会被拒绝的反例（2026-11-13 第 18 节又加了两个）：契约用了能力、契约向上引用、能力互相引用（import、全限定类名、全限定函数调用、引用词表的实现）、藏在字符串模板和原始字符串模板里的引用，以及没有 package 声明的文件。两个模板反例作为生产代码能编译通过。其中 `screen/MarksRisk.kt` 演示第 9 节的词表用法：引用契约 `policy.RiskLexicon` 是允许的，引用实现 `policy.rules` 会被拒绝。

### 7. 依赖与插件位置

- serialization 插件只加在 `core/build.gradle.kts`，不放进 `phoneagent.kotlin.jvm` 约定：目前只有 core 持久化 JSON。
- `kotlinx-serialization-json`、`kotlinx-coroutines-core` 是 core 的 `api` 依赖，因为契约里有 `JsonObject` 和 `StateFlow`。
- OkHttp 和 okhttp-sse 是 `implementation`：适配器会放在 `model.openai` / `model.anthropic`，HTTP 类型不出现在契约里。
- MockWebServer（mockwebserver3 + junit5）只用于测试。

### 8. 和设计稿不同的地方（已同步更新设计文档）

- `Envelope.surfaceOp` 不可空，默认 `Append`。
- blob 存为 `blobs/<sha256>`，没有扩展名，mime 记在事件里。
- `ToolDef` 放在 `core.model`：`ChatRequest` 要用它，而 `tool` 又依赖 `model`，放在 `tool` 会成环。
- `SurfaceManager.agentDisplay` 返回 `SurfaceAllocation`（`Ready` / `Unavailable(reason, detail)`），不返回 `Result<SurfaceRef>`。
- `Tool.concurrencySafe` 是抽象属性，没有默认值。
- 重试日志的 type 叫 `request/retry`，不叫 `llm/retry`。
- `ConfirmCard` 和 `Money` 放在 `core.ports`，不在 `core.policy`（见第 9 节）。
- `TaskRuntime.answer` 返回 `Boolean`；`UserReply` 是 `Approve` / `Reject` / `Answer` / `Decline` / `HandoffDone`。

### 9. 等待用户、工具控制信号、共用的风险词表

- **`UserInteraction`**（`core.ports`）：`ask(Question): AskResult`、`confirm(ConfirmCard): ConfirmResult`、`handOff(kind, reason): HandoffResult`。三个方法都是 suspend，由运行时实现。`ask` 和 `handOff` 由工具和运行时（处理 `Verdict.HandOff` 时）调用；`confirm` 只由运行时在处理 `Verdict.Confirm` 时调用。工具经 `ToolContext.interaction` 拿到的是只有 `ask` 和 `handOff` 的 `ToolInteraction`（第 12 节），每次调用一个实例。`request_confirmation` 也走 PolicyEngine 得到 Confirm（addendum §5），确认 UI 和 `approval/*` 事件只有一条路径。
  - 每个方法有自己的结果类型，工具不会收到不可能的回复，`when` 可以穷举。
  - 用户回复：`Answered` / `Declined`、`APPROVED` / `REJECTED`、`DONE` / `DECLINED`。
  - 超过等待时限：`EXPIRED`；没人能回答（无人值守）：立即返回 `UNAVAILABLE`。
  - 任务停止：调用被取消（`CancellationException`），没有结果，日志记 `prompt/withdrawn`。
  - 日志直接记这些结果类型：`approval/decided.result`、`question/answered.result`、`handoff/end.result`。日志和工具用同一套词汇，不再有单独的 outcome 枚举。
  - 放在 `ports` 是因为它是 core 通向用户的端口，而 `ToolContext`（`tool`，第 2 层）必须能引用它和 `ConfirmCard`。`ConfirmCard` 的 `kind: IntentKind` 改成 `reason: ConfirmReason`：确认的理由除了意图类型，还有"本任务首次进入某 App"和"模型用 `request_confirmation` 主动申报"。
- **`ToolResult.control: ToolControl?`**（`core.tool`）：目前只有 `EndTurn(reason: EndReason, summary)`，只能出现在 `OK` 结果上。主循环只认这个信号，不认工具名；`end_not_done` 返回它，本 turn 以 `END_NOT_DONE` 结束。
- **`RiskLexicon`**（`core.policy`，`fun interface`）：`activationRisk(element, screen): ElementRisk?`，`ElementRisk.kind` 只能是 OUTWARD / SPEND / DELETE / SETTINGS。
  - 实现在 policy 能力包；屏幕格式化器（`screen` 能力包）和 PolicyEngine 都只依赖这个契约，所以 ⚠
    标记和判定用的是同一份词表。
  - ⚠ 表示"高风险，可能触发确认"。是否真的弹出确认卡，还取决于安全级别和任务历史，格式化器不知道这些。

### 10. 契约的其他补充

这些都是只给接口、实现在别处的端口。新增的类型都不进日志，所以 v1 格式不变。

- **`core.ports.AppCatalog`**：`apps(): List<AppEntry>`，`AppEntry(packageName, label, launchable)` 在构造时校验包名和非空白的 label。由 app 实现，除取消外不抛异常。`ToolContext.apps` 为 `null` 表示没有这个能力，处理方式和 `screen == null` 一样。
- **`core.ports.SnapshotAnalyzer`**：`fingerprint`、`quality`、`diff` 都是纯函数。`fingerprint` 也读 OCR 结果：树为空或稀疏时（游戏、画布），只看元素算出的指纹永远不变，每个动作都会被误判为 NO_CHANGE。算法只在 core（`core.screen`）里写一份，`ScreenPort` 的实现经构造参数注入。这样 Android 侧和 core 不会各算一套指纹。
- **`core.policy.IntentResolver`**：`resolve(call, risk, screen): ActionIntent`，纯函数、不抛异常，`risk` 是下限。
  - "这次调用会干什么"也在 policy 里判定，工具少报效果绕不过去。
  - 代价是 policy 和工具各解析一遍 phase1 §5 的参数，由装配时的集成测试防止两边走样。
- **`PolicyContext.approved`**：批准后复核时传入刚批准的卡，新算出的卡与它完全相同（全部字段）才放行，"一次同意只绑定这张卡"也只在 PolicyEngine 里判定。
  - KDoc 写明 `operatedPackages` 和 `outwardConfirmedPackages` 怎么从日志算出来；
  - `PolicyContext` 本身仍不序列化，但必须能从日志推导。
- **`core.model.CredentialResolver` / `BlobSource`**：构造适配器时注入。`ChatModel.complete` 的签名不变，密钥和 blob 字节都不进请求以外的地方。
- **`phone_intent` 的字段键名**：以 `docs/design/phase1-architecture.md` §5 的字段表为准，
  `LaunchTarget.SystemIntent` 的 KDoc 引用它；类型不变，仍是 `Map<String, String>`。

### 11. 请求快照、日志事件与校验

这些改动都发生在 v1 发布之前，v1 fixture 重新生成了一次（第 5 节）。

- **线路快照 `WireProfile`**：`request/header.wire` 和 `ChatRequest.wire` 带上一切影响线路字节、
  但不属于中性内容的设置，字段见 `docs/design/model-layer.md` §2。只记凭据的种类，
  不记密钥引用的解析值；baseUrl 这类不影响模型输入的不记。
  - 适配器只从 `request.wire` 读这些项，不读实时的 `ProviderProfile`。`credential` 种类或 `mappingVersion` 对不上时，发送前以 `InvalidRequest` 拒绝。
  - `mappingVersion` 是适配器映射规则的版本，和 session 格式版本互相独立：同样的输入会发出不同字节时就升。回放用同版本的规则重建字节。
  - 具体取值由协议适配器的映射规则决定；core 只固定字段、校验和 `toString` 不输出 header 值。
    还没有专门字段的设置先放进 `options`（小写名字，不放秘密）。
  - `ChatRequest.reasoning` 记钳制以后的有效档位（`ReasoningLevel.clampTo`），线路上的字段和值在 `wire.reasoningEffort`。
- **旁路请求**：`request/header` 去掉 `role`，它和 `assistant/message` 只属于主对话。看图、
  轻量请求记成可忽略的 `side/request`（role、provider、model、protocol、完整的 `ChatRequest`）和
  `side/response`（`Completed(response)` 或 `Failed(kind, message, httpStatus, retryAfterMs)`）。
  `side/response` 的 sources 恰好是一条还没有回复的 `side/request`；`side/request` 的 sources
  指向触发它的主对话位置。
- **任务设置进日志**：选了不可忽略的 `task/start(level, unattended)` 事件，不放进文件头。
  - 文件头不经过迁移链（`SessionMigration` 只迁 envelope），在头里加字段以后就没法再改；而级别变化本来就要一个事件（`task/level-changed`），初值和变化用同一种机制，推导也只读事件。
  - `SessionStore.create` 把文件头和 `task/start` 一次原子写入，读取时第 1 条记录必须是它（被跳过的未知记录也不能顶替），其他位置不能出现。
  - `PolicyContextSourcesTest` 为 `PolicyContext` 的每个属性列出日志来源，新增属性不补来源就失败。
- **去掉 thinking 重试**：选了不可忽略的事件 `context/reasoning-dropped(upToSeq)`，
  不给请求头加字段。决定发生在 `requestError`，按日志顺序记一次就够；放在头里，
  之后每个头都得重复它。推导规则：之后的请求丢掉 seq ≤ upToSeq 的 `Part.Reasoning`，文字、
  工具调用和工具结果不变，丢光 parts 的消息整条省略。
- **中断前缀的投影**：interrupted 的 `assistant/message` 是否进模型视图，看它后面先出现的是另一条
  `assistant/message`（同一 step 的重试取代了它，只给 UI 看）还是 `user/message`（steer、或 stop /
  最终失败之后的下一次输入，前缀跟着进视图）。现有的记录顺序足够判断，不加新字段；interrupted 的消息
  parts 不能为空。规则写在 `SessionEvent` 的 KDoc 里，样例在测试源码的 `DeriveRuleSamples`，
  `deriveMessages` 的测试逐条运行。
- **`ModelError.retryAfterMs`**：基类属性，默认 `null`；`RateLimited`、`Overloaded`、`Server`
  可以带上服务端给的延迟。
- **跨记录不变量**：写入和读取都检查 `SessionInvariants`（surfaceOp 和类型匹配、每个调用 id 最多一条
  `tool/call` 和一条 `tool/result`、上面的旁路请求、任务设置和去掉推理的规则）。
- **追加与取消**：等锁时可以取消，什么都不写；拿到锁以后先检查取消；开始写的记录一定写完并计入，
  即使调用方已被取消（方法返回记录，job 报取消，调用方以 `records()` 为准）。
  写入过程中的任何失败都让 store 进入失败状态。收尾代码在 `withContext(NonCancellable)` 里追加。
- **存储的持久性**：新建目录后，从最深的新目录往上逐个 fsync 父目录，直到第一个原本存在的祖先；
  写入失败删除临时文件。（第 12 节改成每次都同步整条链。）`StoragePort.openAppender` 的契约：
  调用方在拿到句柄前被取消时，由实现关闭句柄。
- **工具参数的 schema 子集**：注册时只接受 `core.tool.ToolSchema` 的 KDoc 列出的子集（每个 schema
  一个 `type`；object / array / string / integer / number / boolean 各自允许的关键字；计数非负、
  下限不高于上限、enum 非空且不重复），并递归检查每一层。工具参数校验器照这个子集实现，模型看到的
  schema 就都能被完整执行。`ToolRegistry` 的 `expanded` 改为 `List<ToolGroup>`，
  展开顺序由调用方给出。
- **`ProviderProfile` 不泄漏密钥**：baseUrl 不能带 user info，出错信息不回显 URL；header 名里含
  key、token、secret、auth、cookie 的一律拒绝（和 `WireProfile.headers` 同一条规则）；`toString`
  只列 header 名。明文 http 只允许本机和局域网：loopback、私有、link-local、unique-local
  地址字面量，`localhost` 和 `*.local`，只看文本、不查 DNS。没有另设"本地服务器"标记：
  地址本身就能判断，多一个开关就多一种配错的方式。
- **值域校验**：turn、step、attempt ≥ 1，`request/retry.attempt` ≥ 2，延迟 ≥ 0，请求头按它产生的
  `ChatRequest` 校验。坏值在解码时成为所在行的 `SessionCorruptedException`。

### 12. 持久性、请求准备与执行记录

v1 仍未发布，fixture 和 `format-names.txt` 按新事件重新生成（生成器拒绝覆盖，先删旧的 v1 目录）。

- **目录链的持久性**：每次 `writeAtomically` 和 `openAppender` 都 fsync 整条链：文件所在目录、
  它上面直到根的每一层、根的父目录。目录是不是这次新建的不再参与判断：上一次同步失败后，
  目录已经存在，"只同步新目录"的重试会漏掉上级。代价是每次写多几次目录 fsync。
  根在构造时转成绝对路径。rename 之后的同步失败仍然抛错，此时新内容已经就位但不知道是否持久（
  `StoragePort` 的 KDoc 写明调用方不能假设旧内容还在）。
- **线路快照的生成入口**：`ChatModel.prepare(reasoning): RequestSettings(reasoning, wire)`，
  适配器实现，把档位钳制和线路映射放在同一步；主循环写 `request/header`、能力包写 `side/request`
  之前调用，回放不调用。同一实例对同一档位结果稳定（`ModelRouter` 冻结 profile、能力和映射版本）。
  `ChatModelContract` 是测试源码里的抽象契约测试，适配器测试继承它；core 里用 fake 跑一遍。
  `WireProfile.parallelToolCalls` 改名 `disableParallelToolCalls`，true 才发"禁止并行"的线路字段。
- **执行事实和停止进日志**：
  - `tool/started(callId, verdictSeq)`：真正调用 `Tool.execute` 之前追加并刷盘；`verdictSeq` 必须是这个调用最新的 verdict，而且是 Allow。拒绝、转交、审批未通过、拦截器短路都没有它。修复按它区分 NOT_STARTED 和 OUTCOME_UNKNOWN。
  - `tool/executed(callId, status)`：execute 返回后、`toolPostExecute` 之前写原始状态；取消和超时不写。
  - `task/stopped(cause)`：停止流程的最后一条。四种原因都只结束当前这次运行，见第 13 节。`StopCause`
    从 `core.agent` 移到 `core.session`（session 在第 4 层，不能引用第 5 层的 agent）。
  - 三者都不可忽略。`PolicyContext.operatedPackages` 和 `outwardConfirmedPackages` 改为按执行事实推导（KDoc），`PolicyContextSamples` 给出样例日志和期望值，`PolicyContextSourcesTest` 用参考推导核对样例并证明它们能区分常见的错误推导。
  - 不变量补充：结果之后不能再声明同一个调用；`tool/started` 要求已声明、没有结果、没开始过；
    `tool/executed` 要求已开始、没有结果、没记过。
- **工具拿不到 `confirm`**：`ToolContext.interaction` 的类型是 `ToolInteraction`（`ask`、
  `handOff`）；`UserInteraction` 继承它并加上 `confirm`。运行时用 `forTools()` 包一层视图交给工具，
  强转也拿不到 `confirm`。确认卡只来自 PolicyEngine 的 Confirm 判定。
- **其他**：integer 的上下界按 64 位整数比较；`retryAfterMs` 在构造时要求 ≥ 0，
  解析不了或为负的由适配器转成 `null`；推理去掉记录按 seq 生效、多条累加，中断前缀进视图时去掉其中的
  `Part.Reasoning`，样例在 `DeriveRuleSamples`，参考投影核对。

### 13. 停止与恢复、工具配对与模型投影

v1 仍未发布（冻结点是第一次公开发布 APK，第 5 节）。`session/resumed` 和 `policy/verdict` 改成不可忽略，fixture 和 `format-names.txt` 重新生成（先删旧的 v1 目录），不升版本。

- **停止没有终态**（`docs/design/phase1-architecture.md` §1 决策 D14）：`USER`、`LIMIT`、
  `SHUTDOWN`、`ERROR` 都只结束当前这次运行，同一个 session 可以继续。新的不变量放在
  `core.session.RunRules`，`SessionInvariants` 在写入和读取两端都调用它：
  - **需要答复的调用**：每条 `assistant/message` 里的工具调用（interrupted 的消息没有调用）加上每个
    `tool/call`。它们在 `step/end`、`turn/end`、`task/stopped`、`session/resumed` 之前都要有
    `tool/result`。停止、崩溃修复、截断跳过和模型视图配对都用这一个集合。只在 `task/stopped`
    上检查不够：崩溃修复不写 `task/stopped`，缩小了范围的修复会让之后的每个请求都被服务端拒绝。
  - `turn/end(STOPPED)` 后面紧跟 `task/stopped`；`task/stopped` 和 `session/resumed` 时没有打开的 turn；`task/stopped` 之前这次运行的所有 append（录入 inbox 的也算）都已完成，之后的下一条已知记录是 `session/resumed`，四种 cause 一样。
  - **不自动续跑**：每个 `task/stopped` 和 `session/resumed` 之后进入"等待用户输入"，只有 turn
    里一条 kind = USER 的 `user/message` 能结束它。
    等待期间可以先记后台消息（例如先记录排队中的后台消息，再记录用户的"继续"），但不能有 step、
    请求、回复、调用、提示、旁路请求或上下文改动。检查条件是"第一个 step 之前有 USER 输入"，不是"新
    turn 的第一条输入是 USER"。
  - **半截停止**：日志可以停在 `turn/end(STOPPED)`；下一条已知记录必须是 `task/stopped`，恢复时写
    `task/stopped(ERROR)`，含义是"停止收尾没有完成"，不猜原因。
  - **未知的可忽略记录对这些规则透明**：store 重新打开时只从它认识的记录恢复状态，读取端如果更严，
    store 自己写出的日志下次就读不回来。读写两端用同一份实现，未知记录只受"第 1 条是 `task/start`
    "这条信封规则约束。
  - 修复写的结果跟着落盘的 `tool/started` 走：有 `tool/started` 的不能是 NOT_STARTED，没有的不能是 OUTCOME_UNKNOWN。
  - `session/resumed` 的定义放宽为"新的 runtime 实例接管日志"：包括进程重建，
    也包括同一进程里停止以后由新实例继续。停下的实例不再接受输入，所以每次停止以后都由新实例写
    `session/resumed`。
- **截断的调用**：`MAX_TOKENS` 带调用时 `assistant/message` 原样记录，每个调用补一条
  `tool/result(SKIPPED)`，不写 `tool/call`：截断的参数可能解析不出合法的 `ToolCall`，而 `tool/call`
  装的是校验过的调用。`OTHER` 带调用是 BadResponse。
- **compaction 块不随推理去掉**：`ReasoningKind.isReasoning` 标出推理类；`context/reasoning-dropped`
  只去掉推理类，`ANTHROPIC_COMPACTION` 保留。没有把 compaction 从 `Part.Reasoning` 拆出去：
  它和推理块一样是服务商私有、只回传给同一 provider 的不透明块，拆出去要多一种 Part、改所有适配器和
  v1 格式，换来的只是去掉一个布尔属性。
- **跨模型回传**：`Part.Reasoning` 只回传给同一 provider；同一 provider 换了 model 以后回不回传由该
  provider 的适配器决定。Anthropic 一律原样回传，由 API 略过当前模型读不了的块。
- **回复里出现密钥**：适配器不改写模型产生的任何内容，整条回复按 `BadResponse` 拒绝，返回固定文字。
  `ModelError` 加 `discardsStreamed`（只有这种 `BadResponse` 为 true）：runtime 不把已流出的前缀记成
  interrupted 的 `assistant/message`，只记 `assistant/attempt`，UI 撤回或标记作废已显示的片段（预览
  delta 照常即时发布，不为检测密钥扣住）。匹配只做精确匹配（含 JSON 转义形式），不设最短长度。
  没有选"加一种 ModelError"：它仍是一次违反约定的回复，分类还是 BAD_RESPONSE，
  只是已流出的内容不能留；也没有选"改写成 `***`"：会破坏 Anthropic 的推理绑定，
  改写调用参数还会改掉要执行的操作。
- **外发免确认资格**：只认 `tool/started.verdictSeq` 那条 Allow 之前这个调用最后一张 APPROVED 的卡，
  并且要求它是 OUTWARD、pkg 等于那条 Allow 的 intent.pkg。

### 14. 快照的详细度

v1 仍未发布。`ScreenSnapshot` 加 `detail: SnapshotDetail = BRIEF`：端口实际按什么详细度读的这一屏，由端口填写（`snapshot` 是请求的那一档，动作和启动之后的回读是端口回读用的那一档）。字段带 `@EncodeDefault(NEVER)`：BRIEF 不写进日志，v1 fixture 逐字节不变，没有这个字段的日志读出来是 BRIEF，所以不升版本、不重新生成 fixture；`format-names.txt` 加上 `SnapshotDetail`。

- 用途：批准后复核读 S′ 时按计划屏（判定时的 `PolicyContext.screen`）的详细度读，和执行器对齐计划快照时数层用的详细度相同（phase1 §3.3"对齐的前提"、§3.8 批准后复核）。
- 它是元数据：屏幕格式不打印它，不进模型请求。

### 15. 收不回来的交接

`HandoffResult` 加 `NOT_TAKEN_BACK`。原来的 FAILED 同时代表两种结局：交出时端口抛 `ScreenUnavailableException`，什么都没移动；用户答完以后收回时端口抛 IOException，App 留在主屏，用户做了什么也不知道。`handOff` 的调用方分不出这两种，hand_to_user 的卡片也就没法只在位置未知时显示 UNKNOWN。

- 现在：交出失败记 FAILED（交出时抛别的 IOException 也记 FAILED，但交出没有落定，`handOff` 抛异常，调用方拿不到它）；收回失败记 `NOT_TAKEN_BACK`。`handoff/end` 两种都可以带 detail（`hand over failed: …`、`take back failed: …`）。
- 调用方：hand_to_user 把两种结局分开告诉模型，卡片分别是 FAILED 和 UNKNOWN（`details.handoff` 是 `failed`、`not_taken_back`）。PolicyEngine 判的转交两种都按没有执行处理（`REFUSED` + `LoopTexts.handoffFailed`），和以前一样。
- policy 不读 `HandoffResult`：`handoff/start`、`handoff/end` 不论结局都是作废边界，`operatedPackages` 和 `outwardConfirmedPackages` 都不看交接，所以加这个值不会让任何判定变松。
- v1 未发布（第一次公开发布 APK 才冻结，第 5 节），加枚举值不升版本；v1 fixture 里的 FAILED 样本照旧有效，`format-names.txt` 加上新值。

### 16. 工具读到的屏先判定

工具读到的每一屏（读屏、动作和启动的回读、截图前后的两屏），runtime 先合成一次 `phone_observe`（`core.policy.SCREEN_JUDGMENT_TOOL`，没有参数）交给 PolicyEngine，只有 Allow 才交给工具（phase1 §3.8"屏幕判定"）。为此改了这些契约：

- `screen/judged`（`ScreenJudged`，ignorable = false）：`callId`、`snapshot`、`purpose`（`TOOL` / `FRAME_PRECHECK`）、`outcome`（`SHOWN` / `WITHHELD`）、`rule?`、`hint?`。扣下时必须有 `rule`（规则名，或者 `confirm`、`hand_off`），只有扣下时才能有 `hint`，加载时校验。两个枚举和其他枚举一样按常量名大写序列化。每次判定都记，不只记被拒的：设备重执行要逐条比判定，"没有记录"也就不能当作放行。
- `ScreenFlag.WITHHELD`：扣下的屏给工具的副本带它，只留 id、surface、pkg、detail。
- `ScreenDiff.base` 必填：差分是和哪一屏比的。runtime 只在 base 就是模型最近看到的那一屏时给差分，
  否则给整页（`docs/design/phase1-architecture.md` §3.8 "屏幕判定"）：基准是模型没看过的屏时，
  差分会把它的内容当成"去掉的行"带出来；基准是更早看过的屏时，
  模型会把差分没列出的行当成最近那一屏的样子。
- `ScreenFrame` 的 `som`、`snapshotId`、`checkedOn` 都必填：截图之前读的 S（编号框按它画）和截图之后核对、给模型看的 S2。只在图随 S2 返回时记。
- `ToolContext.framedSnapshot` 和 `FramedSnapshot`（`core.tool` 的公共契约）：工具要图只走这里，
  `ToolContext.screen` 的 `frame()` 返回 null。截图前后各读一屏（S、S2），图只在 S2 放行、和 S
  同包时随 S2 返回；带编号框的图还要求 S2 的元素编号和位置与 S 一致，因为框是按 S 画的。
  接口方法没有默认实现，所有 `ToolContext` 实现都要跟着改。
- `ToolResult.SCREEN`（`details.screen`）是契约："结果显示的那一屏"。runtime 按它认模型看过的屏、给扣下的屏追加提示。
- `LoopTexts.screenWithheld`、`reasonWithheld`：扣下时的说明和替换端口自由文字的固定文字。

v1 未发布（第一次公开发布 APK 才冻结，第 5 节），以上都不升版本；v1 fixture 原地补字段和样本，`format-names.txt` 跟着加。

### 17. 每次运行记下判定用的规则

- `policy/rules`（`PolicyRulesRecorded`，ignorable = true）：`rulesVersion`（`PolicyTuning.RULES_VERSION`，加载时校验 >= 1）和 `tuning`（`PolicyTuning.byName()` 的全部字段，含默认值，按声明顺序写成 JSON 对象）。
- 由 runtime 写，来源是 `AgentSetup.rules`：`start` 在 `task/start` 之后写一条，刷盘以后才接收输入；`resume` 在 `session/resumed` 之后再写一条，因为两次运行之间升级了 App，规则就可能变。每个 `policy/verdict` 归它前面最近的一条。`AgentSetup.rules` 为 null 时不写（只有测试这样用，产品装配总会给）。
- 运行规则：等待用户期间可以写它（`RunRules` 的等待集合）。它不进模型视图，也不是 step 的上下文事件。
- ignorable 的理由：模型视图、回合结构和任务设置都不依赖它，runtime 也不从它推导 PolicyContext；它只供回放比对。旧版本读到它会跳过，没有它的日志（它出现之前写的）照样能读。
- 为什么是新事件，不放进 `task/start`：见 ADR `2026-11-13-product-assembly` 的 Alternatives considered。

v1 未发布，不升版本；v1 fixture 用生成任务重新生成（第 2 条记录是新样本，其余只是 seq 顺延），`format-names.txt` 跟着加。

### 18. 共用的空白字符集：`core.text`（2026-11-13 修订）

正则在 JVM 和 Android 上要读法相同（engineering-baseline §2）。所以"哪些字符是空白"只定义一处：`core.text` 的 `UNICODE_SPACES`（Unicode White_Space 全部 25 个）和 `ASCII_SPACES`。policy、screen、tools、model 和 app 都引用它们，adb 也要用。

- `text` 登记为**第 0 层契约包**，和 `ids` 同层。它自己不引用任何包，连同层的 `ids` 和根包也不引用，这样谁都能用它。
- **隔离能力包按能力登记许可**：隔离能力包不引用任何契约包，只有下表登记的例外（`PackageDependencyTest` 的 `ISOLATED_MAY_USE`）。

  | 隔离能力包 | 许可的契约包 | 为什么许可 | 为什么别的不许 |
  |---|---|---|---|
  | `adb` | `text` | adb 要隔离，是为了防止它被实现成工具；`text` 里没有工具契约，只有字符集，这条理由不受影响 | `tool`、`agent`、`session` 会让它被接成工具或进入主循环；`ids`、`model` 它用不着，许可越少越好查 |
  | `model.chatgpt` | `model` | 它保管套餐令牌，只经 `model` 的凭据契约（`Credential`、`CredentialResolver`、被拒绝的令牌怎么交回来）和 App 打交道 | `tool` 和装配会让工具碰到令牌；`text`、`ids` 它用不着；其余契约包和凭据无关 |

  反过来，装配包和 core 里别的包都不能引用隔离能力包，只由 App 接进来（phase1 §2.1）。
- 反例：`adb/UsesIds.kt`、`adb/UsesModel.kt`（adb 用 `ids`、`model`，被拒绝）、`model/chatgpt/UsesIds.kt`、`model/chatgpt/UsesText.kt`、`model/chatgpt/ImplementsTool.kt`（`model.chatgpt` 用 `ids`、`text`、`tool`，被拒绝）、`text/UsesIds.kt`（`text` 引用别的包，被拒绝）；`model/chatgpt/Allowed.kt` 是许可的写法。

### 19. App 在哪、开在用户 App 里的页面

- `handoff/moved`（`HandoffMoved`，ignorable = true）：`promptId`、`to`（`HandoffPlace`：`USER` / `AGENT` / `UNKNOWN`，和其他枚举一样按常量名大写序列化）。
  - `Prompts.Moves` 在 `NonCancellable` 里写：交出返回 ticket 写 `USER`；交出没有落定写 `UNKNOWN`；交出时端口抛 `ScreenUnavailableException` 什么都没移动，不写。
  - **收回之前预写**：每次调用端口的 `takeBack` 之前先写 `UNKNOWN`，收回结束后只在位置确定时再写：返回写 `AGENT`（只有这时才写 `AGENT`），端口抛 `ScreenUnavailableException` 写 `USER`；其余结局不再写，预写的 `UNKNOWN` 就是实话，相邻两条不会重复。这样停止或崩溃落在收回途中时，最后一条是 `UNKNOWN`，不会是交出时那条已经不成立的 `USER`。停止路径不用改：停止时照旧不再写。
  - 只在收回之前预写，交出之前不预写：交出时端口抛 `ScreenUnavailableException` 什么都没移动，预写了就得再补一条 `AGENT`；交出途中被截断、停止或崩溃时，没有记录、提示也没有 `handoff/end`，本来就按位置未知读。
  - 规则和写入点见 phase1 §7.3 第 5 条。
  - 用途：UI 和轨迹按 promptId 取最后一条，就知道 App 在不在用户那边，不用再解析结果正文。
  - ignorable：没有规则读它。PolicyContexts 和读屏作废边界照旧只看 `handoff/start`、`handoff/end`，加这条记录不会让任何判定变松或变紧。
- `ActionOutcome.Effect.OPENED_FOR_USER`：后台屏上的动作在用户正在用的主屏 App 里开了页面，页面留给用户，没有挪动。效果行告诉模型不要重复这个动作，需要时 ask_user（模型可见，金样 `results/effect-lines.expected.txt`）。
- v1 未发布，以上都不升版本：v1 fixture 原地重新生成，只多了三条 `handoff/moved` 样本；`format-names.txt` 加上 `HandoffPlace` 和新的 Effect 值。

### 20. 工具结果的界面部分（2026-11-13）

客户端裁剪要把旧结果里的界面换成占位文字，同时保留状态、效果和错误这些文字。原来这些和界面拼在同一个
`Part.Text` 里，只能按字符串去猜。改成按结构认：

- 结果里显示一屏的文字（`ScreenPresenter` 给的整页、差分或"没读到屏"的一行）单独放一个 `Part.Text`；工具自己的话是别的 Text；主循环追加的提示（`noted()`）也各自成一个 Text，接在最后。
- `details.screenPart`（`ToolResult.SCREEN_PART`）：这段文字在 `content` 里的下标。`details.screenForm`（`SCREEN_FORM`）：`page`、`diff` 或 `note`（`ScreenForm.value`）。
- `ScreenPresenter.afterAction` 返回 `ScreenText(text, form)`，形式由给出文字的一方说，工具不猜。被扣下的屏按 `page` 算。
- `ToolResult` 在构造时和从日志读出时校验：两个键同时出现；下标指向一个 Text；形式是这三种之一；`page`、`diff` 必须有 `details.screen`，`note` 不能有。
- 模型可见的字节变了：Anthropic 一个 `tool_result` 里是几个 text 块；OpenAI 两个适配器用 `"\n\n"` 连接几段（Responses 带图时是几个 `input_text` 项）。文字本身一个字没改。

v1 未发布，不升版本：`details` 本来就是自由的 JSON 对象，v1 fixture 原地重新生成，样本里的 `phone_tap` 结果带上这两个键。

### 21. 快照带上屏幕怎么接触摸

policy 判按压式的滑动（policy-rules §2）要知道那块屏的 touch slop 和长按时间：固定的 24 个归一化坐标在窄屏、高密度或调大了"显示大小"的屏上比 Android 的 8 dp 小。

- `ScreenSnapshot` 加 `touch: TouchSurface? = null`（`core.ports`）：宽、高（像素）、`touchSlopPx`、`longPressTimeoutMs`，构造和解码时校验。由端口按读屏的那块屏填写（app 从无障碍服务取 `ViewConfiguration`，经那块屏的配置 context 读，主屏、后台屏一样）。系统给的 slop 照用（设备自己改过的也是正数）；给不出时（读出负数）按那块屏的 density 估 8 dp：那块屏上的 View 读到的也是这个负数，触点比任何 ≥ 0 的 slop 都先出界，所以估多少都只会多算按压。给不出长按时间时取 1 ms（任何按住的滑动都可能是长按）。估的都记日志；屏已经不在了，按端口的不可用处理。
- 判定用的就是日志里那张快照（初判是最新一屏，复核是 S′），所以屏幕参数和快照一起从 session 日志重建，`PolicyContext` 不变。屏幕格式不打印它，不进模型请求。
- 字段带 `@EncodeDefault(NEVER)`：null 时不写进日志，没有它的日志读出来是 null，policy 退回 `PolicyTuning.pressSlop` 和 `longPressMs`。v1 未发布，不升版本：v1 fixture 原地重新生成，样本里的一张快照带上 `touch`；它没有枚举和多态，`format-names.txt` 不变。
- `TouchSurface` 再加 `gestureSampleMs: Int? = null`（同样 `@EncodeDefault(NEVER)`，构造和解码时校验 ≥ 1，`Int.MAX_VALUE` 合法）：主屏上系统给无障碍手势取点的间隔，按 `AccessibilityService.dispatchGesture` 的算法（11 上固定 16 ms；12 起 `1000 / getRefreshRate()` 取整，小于 1 时 100，刷新率读成 0 时是 `Int.MAX_VALUE`），由端口填这个端口启动以来在这块屏上见过的最大值。系统取点没有 30 Hz 下限，policy 判主屏的长按时取它和 `gestureFrameMs` 里大的一个；后台屏不填（helper 送的就是 policy 看的点）。主屏滑动派发前端口再算一次，比计划那屏记的慢就不发（模型看到"没有做成"和新读的一屏）。没有这个字段的日志照旧按 `gestureFrameMs` 判。v1 未发布，不升版本：v1 fixture 原地重新生成，样本里多一张带这个字段的主屏快照。
- 取点的节奏（`Strokes`）也挪进 `core.ports`，app 注入和 policy 判定用同一个函数。
- 格和像素的换算也在 `core.ports`（`ScreenPixels`）：端口按它瞄准一格（`aim`）、把像素归到格（`cellOf`），policy 按它算一次按坐标的触摸按下点可能落进的格（`reach`，policy-rules §2）。宽高每边至少 64 px（`TouchSurface.MIN_SIDE_PX`，端口建的最小的屏）：轴越短，一个像素占的格越多，这个下限限住了每次触摸要看的格子数。

### 22. 屏幕端口知道调用是在哪一屏上放行的

执行器按计划快照 `on` 找回目标、对齐按压目标，PolicyEngine 判的却是 `PolicyContext.screen`。普通流程里两者是同一屏（带 ref 的调用必须用最新一屏，`call.stale_screen`）；批准后复核时 policy 判的是新读的 S′。S′ 之后屏幕又变回 S 的话，执行器在 S 上对齐成功，按到的却可能是 policy 在 S′ 上没判过的元素。所以端口要知道放行用的是哪一屏：

- `ScreenPort.act` 加参数 `judged: SnapshotId?`，没有默认值：PolicyEngine 放行这次动作时判的那一屏，policy 没有屏可判时为 null。runtime 总是传：Gate 放行时把判定用的屏随调用交出（`Ruling.Run.judged`），这个调用的 `RecordingScreen` 把它带进每一次 `act`，工具自己传的值不算。端口怎么用它见 phase1 §3.3"对齐的前提"。
- 不记进日志，v1 格式不变，因为日志推得出来：看 `tool/started.verdictSeq` 指向的那条 Allow。它是这个调用的第一次判定时，`judged` 就是那次判定的 `PolicyContext.screen`，也就是它之前记的最新一屏（`latestSnapshot`）；否则调用经过批准，`judged` 是这条 Allow 和这个调用前一次判定之间记在调用名下的 `screen/snapshot`（复核读的 S′），没有这一条（复核没读到屏）就是 null。测试钉住"日志推出来的屏 = 实际传给 `act` 的屏"。
- 不给默认值，免得新的调用方不知不觉漏传：不经过 Gate 的调用方（测试、调试自检）显式传 null，工具也传 null（由 runtime 换成判定用的屏）；包在端口外面的适配器原样转交收到的值。null 时端口只按 `on` 判，和以前一样。

### 23. 执行前重新裁定

PolicyEngine 判的是计划（或批准复核）时那一屏，执行器在动作前另读一屏，只按配对把目标找回来。配对只看标签上下文：同一行的输入框移走、焦点换了、草稿改了、别的行变了，配对都照样成立，沿用旧裁定照做。所以执行前要在执行器读的那一屏上再判一次（理由和备选见 ADR `2026-12-08-rejudge-at-execution`）。

- `ScreenPort.act` 加参数 `check: ActionCheck`（`core.ports` 的 fun interface，`proceed(read)`；端口问的是 `proceed(read, match: TouchMatch)`，默认实现只在 `match == EXACT` 时转给 `proceed(read)`，否则答 false；`ActionCheck.UNCHECKED` 放行一切 EXACT），没有默认值，和 `judged` 同理：工具传 `UNCHECKED`，由 runtime 换成自己的；不经过 Gate 的调用方（测试、调试自检）显式写 `UNCHECKED`；包在端口外面的适配器原样转交。
- 端口在自己的核对都通过以后、碰设备以前，把动作开始时读的那一屏登记成快照，问 `check` 一次；答 false 就什么都不做，返回 `StaleRef(REJUDGED)`，那一屏作为 `after`。按引用的动作要求找回的元素在那一屏上就是调用写的编号，否则 MOVED，不问。契约写在 `ScreenPort.act` 的 KDoc 里，phase1 §3.3"执行前重新裁定"。
- `StaleReason.REJUDGED`：新增枚举常量，按第 5 节不升版本，`format-names.txt` 跟着加。工具结果用自己的一段话（中文，和别的过期文字同构），`hint` 只是说明，到不了模型。
- `TouchMatch`（`EXACT`、`DIGITS_ONLY`，`core.ports` 的新枚举，`format-names.txt` 登记）：端口怎么找回按坐标点的落点。只有按配对是 MOVED、窗口上下文去掉数字以后才配上并通过别的核对时是 `DIGITS_ONLY`（phase1 §3.3"只认配对"），别的一律 `EXACT`。默认实现让不认识它的 `check` 拒绝 `DIGITS_ONLY`：失败时是不做。
- runtime 的 `check`：Gate 放行时把这次判定的 `PolicyContext` 和 Allow 的 seq 绑进一个 `ActionCheck`，`RecordingScreen` 把它带进每一次 `act`（phase1 §3.8"执行前重新裁定"）。判定入口是 `core.policy` 的 `rejudge(call, risk, read, match, allowedIn, resolver, engine)`：在端口读的那一屏上解析和判定，`screen` 换成那一屏，`approved` 照旧。
- `PolicyContext.execution: ExecutionRead?`（默认 null）：执行前重新裁定时是放行那一屏、它上面解析出的 intent 和端口给的 `match`，别的判定都是 null。`PolicyContext` 仍不序列化（第 5 节）；它的来源是 `policy/rejudged` 所指的那条 Allow 和这个调用放行前的日志，`PolicyContextSourcesTest` 列出。RulesEngine 用它跳过快照核对，并对没有批准的有风险放行比较两屏的 kind 和卡（policy-rules §6.5，`call.changed_at_execution`，RULES_VERSION 10），`match` 是 `DIGITS_ONLY` 时只放行没有批准的 READ、NAVIGATE（`call.changed_digits`，RULES_VERSION 11）。
- 新事件 `policy/rejudged`（`PolicyRejudged`：`callId`、`verdictSeq`、`snapshot`（端口读的那一屏全文）、`match`、`intent`、`verdict`），不可忽略：它记下了一次放行之后才做的判定，跳过它就重建不出这次动作为什么没做。新增事件类型按第 5 节不升版本，登记 `format-names.txt`，v1 fixture 原地重新生成。不进模型请求，不参与 `PolicyContext.screen` 的推导；`SessionInvariants` 要求它在这个调用的 `tool/started` 之后、`tool/executed` 和结果之前，`verdictSeq` 等于 `tool/started.verdictSeq`。回放按它记下的那一屏重判，结论和记录的结果（REJUDGED 与否）不一致就失败。

### 24. 快照带上这个包最近一次的 Activity

屏幕头里的 activity 改成只取顶层窗口自己的窗口状态事件（phase1 §3.3"activity 只认顶层窗口自己的事件"）。顶层窗口自己没说是哪个 Activity 时（盖在页面上的对话框、获得焦点的弹出层，或者没看到它自己的事件），activity 是 null，不再借同包别的窗口的事件。模态的窗口盖住下层时，系统不把下层窗口报给无障碍，树里只有这扇对话框；policy 原来靠借来的 Activity 名认出"这是无障碍页上的对话框"，只换成新值会让敏感设置页的硬拒和应用信息页的识别变松。

- `ScreenSnapshot` 加 `packageActivity: String? = null`：这个包在本屏最近一次窗口状态变化的 Activity，不看是哪扇窗口（也就是原来屏幕头里的那个值）；和 `activity` 相同或者没有时为 null。由端口填写。
- 只给 policy 用：屏幕格式不打印，fingerprint 不算它，不进模型请求；扣下的屏（`withheld()`）和 activity 一起清掉。`SettingsPages` 判 Activity 名片段时两个值都看，任何一个命中就算（policy-rules §2），所以按 Activity 名的判断只会不变或变严，不会变松。同一张带这个字段的快照，旧规则和新规则判的可能不同，所以 `PolicyTuning.RULES_VERSION` 升到 12（policy-rules §8），日志里的 `policy/rules` 由此分得清是哪一版判的。
- 判定用的就是日志里那张快照（初判是最新一屏，复核是 S′），兜底值和快照一起从 session 日志重建，`PolicyContext` 不变。
- 字段带 `@EncodeDefault(NEVER)`：null 时不写进日志，没有它的日志读出来是 null。v1 未发布，不升版本：v1 fixture 原地重新生成，样本里 `policy/rejudged` 的那张快照带上这个字段；它没有枚举和多态，`format-names.txt` 不变。
- 备选：policy 把"设置 App 并且 activity 为 null"一律当敏感页。也不会变松，但设置 App 里普通的对话框（Wi-Fi 密码框、下拉菜单）都会被硬拒，没有采用。

### 25. 批准还要绑定发送的原样

卡上的草稿是遮盖过的，收件对象只取页面标题，所以只比卡挡不住"遮盖以后相同的号码"和"标题不变、换了收件人"。会发出东西的调用另比一份发送绑定（policy-rules §6.5，理由和备选见 ADR `2026-12-12-send-binding`）。没有执行时的比较在 `execution` 里本来就有两屏；批准后复核比 S′ 和问用户的那一屏，那一屏不在 `PolicyContext` 里：

- `PolicyContext.approvedOn: JudgedRead?`（默认 null，放在最后）：和 `approved` 一起，是问用户的那次判定的 `PolicyContext.screen` 和那次解析出的 intent（`JudgedRead(screen, intent)`）。Gate 在复核时传：第一次复核是计划那次判定，再问以后是上一次复核。`approved` 有、`approvedOn` 是 null（不经 Gate 的调用方忘了传）时，只有不发送的调用能放行，所以漏传只会更严。
- 不记进日志，v1 格式不变：它推得出来，是这个调用在这次批准之前最后一条 `policy/verdict`（一条 Confirm，卡就是批准的那张）的 intent，屏按 `screen` 的推导截到那条判定（和第 22 节推 `judged` 同理）。`PolicyContextSourcesTest` 登记来源；测试钉住每次复核传的就是问用户的那次判定。
- `ConfirmCard.unverifiable: Boolean`（默认 false，`@EncodeDefault(NEVER)`，false 时不写）：会发出东西的调用在这一屏上读不到发送绑定时为 true，读不到的发送没有批准时各档都问用户。它是卡的一个字段，卡相等时一起比。`approval/asked`、`policy/verdict`、`policy/rejudged` 里的卡带上它；按第 5 节 v1 未发布，不升版本，v1 fixture 原地重新生成，样本里加一张带记号的卡；`format-names.txt` 不变。
- 执行前重新裁定（第 23 节）不用它：E 和放行那一屏（`execution.judged`，批准过的就是复核放行的 S′）比，S′ 已经和问用户的那一屏比过。

### 26. 快照带上截掉的文字的摘要和读得不全的窗口

端口给的名字和值最多 500 字，读屏还有深度和节点预算；第 25 节的发送绑定只比快照里有的东西，所以只在第 500 字以后改了的草稿、收件人，和读得不全的窗口里没读到的草稿，它都看不出来。

- `ScreenSnapshot` 加 `cut: Map<ElementRef, CutText> = emptyMap()` 和 `partialWindows: Set<Int> = emptySet()`，接在 `packageActivity` 后面，由端口填写。`CutText(name, value)`：这个元素自己的名字、值被截掉时，整段文字的摘要，没截的一项是 null；键是这一屏显示的元素的编号。可点容器借子节点拼出来的名字不给（拼它的子节点各自是元素）。`partialWindows` 是端口没有走完的窗口：太深、超出节点预算、有读不出的子节点；还有根节点读不到的应用窗口（App 自己的窗口、对话框、弹出层），它们没有元素，policy 只在找不到确定的草稿框（或锚点没有窗口信息）时用到。无障碍报成 TYPE_SYSTEM 的窗口（系统的窗口：通知栏、悬浮通知、音量面板、系统对话框；以及 App 的悬浮窗，不论是谁的）根节点读不到时不算：端口保证的只是：根读不到时这扇窗口里什么都点不了（按坐标点判 COVERED，没有元素可按编号点），回车和不带编号的输入也到不了它。通知栏里的内联回复这类界面，草稿由同一扇窗口里的发送钮发出，所以发不出去；App 的悬浮窗里的草稿不会由别的窗口里的控件发出，只是假设，窗口类型证明不了这一点。走了树但读不全的不分类型都算（policy-rules §6.5 已知边界）。
- 摘要是 HMAC-SHA256 的前 128 位（十六进制），key 是每个端口实例一把、只在内存里的随机数，不写日志、不落盘、不出进程（`ScreenPort` 的 KDoc）。被截的那一段的开头在日志里是明文，只有尾巴未知、可能很短；不带 key 的哈希能离线穷举出尾巴，带进程内的 key 就不行。policy 只比两个摘要是否相等，不算摘要，回放读日志里记下的摘要，不需要 key。
- 只给 policy 用：屏幕格式不打印，fingerprint 不算，不进模型请求；扣下的屏（`withheld()`）一起清掉。policy 读它们的办法见 policy-rules §6.5：截掉的文字按摘要比，锚点所在的窗口读得不全算读不到，找不到确定的草稿框（按编号指的输入目标，或者有焦点的框）时任何一扇读得不全都算。同一张带这两个字段的快照，13 版和 14 版判的可能不同，`PolicyTuning.RULES_VERSION` 升到 14。
- 两个字段都带 `@EncodeDefault(NEVER)`：空时不写进日志，没有它们的日志读出来是空。按第 5 节 v1 未发布，不升版本，v1 fixture 原地重新生成，样本里 `policy/rejudged` 的那张快照带上两个字段；`CutText` 不是多态、没有枚举，`format-names.txt` 不变。

### 27. 快照带上每个元素所在的列表和行

第 25 节的发送绑定要知道一个元素在哪些列表里、在每个列表的哪一行。原来从快照的 `parent` 链推，但简略读屏（BRIEF）只留有名字或可交互的节点：不能滚动的列表、普通的行容器都不在快照里，推出来的范围在 BRIEF 下比在完整读屏下小，表单列表里写着收件人的那一行、锚点那一行里的名字都绑不住。模型默认按 BRIEF 读，执行前和复核时的读屏也按计划那一屏的详细度。

- `ScreenSnapshot` 加 `lists: Map<ElementRef, List<ListRow>>? = null`，接在 `partialWindows` 后面，由端口填写。`ListRow(list, row)`：元素所在的一个列表和它在这个列表里的那一行，从外到内；列表是端口读到的、角色是 `LIST` 的节点，行是列表在元素那条路径上的直接子节点（可能就是元素自己），不管这一屏的详细度显示不显示它们。数字是端口这一次读屏里节点的序号，只在同一张快照里区分列表和行，换一张快照没有意义；policy 只在一屏之内比"同一个列表、同一行"，绑定里不放这些数字。
- 端口读的每一屏都给（没有元素在列表里时是空 map）；`null` 表示不是端口读的屏（测试和脚本里拼出来的快照、这个字段以前的日志），policy 退回按 `parent` 推，所以旧日志回放的结论不变。
- 只给 policy 用，和第 26 节的两个字段一样：屏幕格式不打印，fingerprint 不算，不进模型请求，扣下的屏清掉（置 `null`）。
- `@EncodeDefault(NEVER)`：`null` 时不写进日志，没有它的日志读出来是 `null`。v1 未发布，不升版本，v1 fixture 原地重新生成，样本里 `policy/rejudged` 的那张快照带上它；`ListRow` 不是多态、没有枚举，`format-names.txt` 不变。判定只在端口给了 `lists` 的快照上变；13、14 都还没有合入，并进 14，不另升版本。

### 28. 端口拒绝操作本 App 自己的界面

端口拒绝落在本 App 自己界面上的动作（触摸、本 App 在最上面时的按键、会打开本 App 的启动），原来记成 `Refused("PhoneAgent does not operate its own screens")`。这时没有判过放行的回读屏，reason 按 policy-rules §6.4 换成固定的"具体原因按安全规则不显示"，模型拿不到 `hard.own_app` 那句"用 phone_launch 打开别的 App"的指引，只能猜。

- `ActionOutcome.Status` 加 `OwnApp`（`own_app`），不带 reason：没有屏幕上的文字要扣，工具结果是固定文字，带着 `hard.own_app` 的同一句指引，回读屏放没放行都一样；`details.outcome` 是 `own_app`。`Refused` 留给别的端口防护，规则照旧。
- 新增 sealed 名按第 5 节不升版本，登记进 `format-names.txt`；v1 未发布，v1 fixture 原地重新生成，样本里多一条 `screen/action`（HOME 被拒）。原来那条 `Refused` 样本的 reason 改成中性的字样。

### 29. 按类别拒绝的启动

后台屏上助手不启动的理由有固定的几类（用户正在主屏用这个 App、别的任务占着、页面要复用的任务在别处、锁屏、别的 App 没导出的页面、缺页面要求的权限、权限的 app op 不允许或读不出、action 绑定的运行时权限没获得、请求本身不合规），链接或系统意图解析到选择器也是一类。App 原来把每一类翻成一句英文放进 `Failed` 的 reason；启动被拒时没有回读屏，reason 按 policy-rules §6.4 换成"具体原因按安全规则不显示"，模型分不出是哪一类，也拿不到各自的下一步。

- `ActionOutcome.Status` 加 `LaunchRefused(reason: LaunchRefusal)`（`launch_refused`），只由 `ScreenPort.launch` 返回。`ActionOutcome.LaunchRefusal` 每个常量带英文的 `hint`，只说类别，不说是哪个页面、权限或 app op（那是别的 App 的内部信息，只进助手的 logcat）。它不带自由文本，`RecordingScreen` 原样交给工具，回读屏放没放行都一样（和 `OwnApp`、`StaleRef` 同理）；端口对动作返回它是违约，日志照原样记，工具拿到的是 reason 换成固定文字的 `Failed`，回读屏照常判定；`Failed`、`Refused` 的规则照旧。
- 工具结果是 `REFUSED`：`ToolStatus.REFUSED` 本来就包括设备一侧防护的拒绝，什么都没启动；用户看到的步骤卡是"被拒绝"。文字是固定模板："手机拒绝打开它：<hint>。<下一步>"，hint 不经遮盖。下一步看类别和启动目标：App 不肯让别的 App 打开的页面（没导出、缺权限、app op、action 权限），链接和系统意图被拒时让模型先用 `phone_launch app=…` 打开 App 再进去，App 本身被拒时说这个 App 这样打不开，不要再用 phone_launch 打开它；选择器让模型打开其中一个 App；任务在别处的让模型请用户在最近任务里划掉它再试；其余说不要重试。`details.outcome` 是 `launch_refused`，`details.launchRefusal` 是常量名。目标由 `phone_launch`、`phone_intent` 传给结果；没传的按 App 处理，不会出现"用 phone_launch 打开它"这种自指的建议。
- 助手的码不变，协议不升：App 只把码（和选择器）映射成类别，`ERROR`、未知码、`NOT_FOUND` 仍是 `Failed` 的自由文本。锁着和读不到锁屏状态共用一个码，所以 `LOCKED` 的 hint 两种都说（锁着，或者确认不了没锁），不说用户不在场；app op 不允许和读不出也是这样（`APP_OP_UNCONFIRMED`）。
- 新增 sealed 名和枚举按第 5 节不升版本，登记进 `format-names.txt`；v1 未发布，v1 fixture 原地重新生成，样本里多一条 `screen/launch`（链接被 NOT_EXPORTED 拒）。
- 备选：在 `Failed` 上加一个可选的类别字段。加字段要升版本，而且 `Failed` 的 reason 仍可能引屏，同一个状态里一半放行一半遮掩，规则不如单独一个状态清楚；也考虑过让 `RecordingScreen` 认出 App 的固定字样放行，那等于按字符串信任端口的文字，没有采用。

### 30. 出卡前问端口会不会判过期

锚点窗口读不全的发送在各档都先问用户（第 26 节，policy-rules §6.5）。端口对同一种窗口有一条更早的规则：读不全的窗口里不按坐标点，截断路径上的元素按编号也不点。两条放在一起，用户批准以后端口照样不做，模型换个写法再试又问一次，用户白批了。所以出卡以前先问端口做不做得了：

- `ScreenPort.staleBeforeCheck(action, on, judged): StaleReason?`，带默认实现（返回 null，"说不清"），现有的端口和替身不用改：按现在的画面，`act` 在问 `check` 以前就会判这个动作过期时给出原因，否则 null；永远不是 REJUDGED。端口可以像 `act` 一样先读一次显示，但不碰设备、不登记快照（不占编号、不传递编号）、不返回屏幕内容，只像 `snapshot` 那样抛 `ScreenUnavailableException`，可以取消。Android 端和 `act` 走同一段代码（phase1 §3.3"执行前重新裁定"）。包在端口外面的适配器原样转交（租约下的端口也在租约下问）。
- `Tool.staleOnScreen(call, query: StaleQuery): ToolResult?`，带默认实现（null）：Gate 不认识工具参数，也不能引用 `tools` 能力包，所以由工具解析参数、经 `StaleQuery`（`core.tool` 的 fun interface，`reasonFor(action, on)`）问端口，有原因时给出和执行时同一份过期结果。工具只拿到这个窄接口，拿不到端口本身，也就做不了动作；Gate 把这次判定的 `ctx.screen` 绑成 `judged`。
- Gate 在 `interaction.confirm` 紧前面问，第一次出卡和复核后再出卡都问；答了原因就以那份结果作答，调用不执行（phase1 §3.8"出卡前问端口"）。要卡的 `policy/verdict` 已经先记下，结局只可能是不执行，判定照旧只在 PolicyEngine。答不出（没有屏幕端口、不可用、超过 `recheckScreenTimeoutMs`，或者询问抛出别的异常，包括端口自己漏出的取消）照原样出卡：询问只是为了少问一次，失败了不该比不问更糟，也就不让这一轮失败；调用自己被取消时照常传出。无人值守的任务不问。
- 不记进日志，v1 格式不变：模型看到的全在 `tool/result` 里，请求仍是日志的纯函数；那次读屏不登记、不给模型，和 `awaitChange` 一样。日志推得出端口当时的回答：一个调用的结果带 `details.staleReason`、却没有 `tool/started`，就是出卡前被端口判过期的，原因就是它，问在这个调用的 `approval/asked` 都出过以后；别的每一次问都答 null。回放照这个推导答（测试钉住第一次出卡前、复核后再出卡前、出卡等待中被停止、无人值守或拒绝时这几种日志）。
- 备选：只问读不全的窗口造成的过期。MOVED、COVERED 也有别的来由，划不干净；而屏在计划后变了的过期一样是批了也不做，所以不分原因。新增事件 `screen/prechecked` 记下端口的回答：日志本来推得出，加事件要登记 `format-names.txt`、不变量和 v1 fixture，没有采用。端口只按计划屏静态判断、不读显示：要另写一套和 `act` 平行的规则，两边容易走样。Gate 自己解析工具参数：违反包的依赖方向，参数也会解析两遍。

## Alternatives considered

- **id 用裸 `String` 或 typealias**：编译器分不清 `TaskId` 和 `SessionId`，传错参数只能靠测试发现。
- **事件直接用 kotlinx 多态**（`SessionEvent` 序列化成 `{"type":…, 字段…}`）：
  - 未知 type 在多态解码时直接失败，没法按 `ignorable` 跳过；
  - envelope 字段和负载字段混在一个对象里，负载加字段可能撞名。
- **`ignoreUnknownKeys = true`**：旧代码读新日志时会静默丢字段，重建出的请求和当时发出的不同，违反"模型可见 ⟺ 已记录"。
- **负载也用 `encodeDefaults = false`**：行更短，但旧日志的含义会随代码里的默认值变化。
- **ArchUnit**：
  - 它检查字节码：Kotlin 的顶层函数在 `*Kt` 类里，内联函数和值类在字节码里形状不同，规则要绕着写；
  - 反例必须参与编译才能被检查，会混进测试类路径。
  - Konsist 直接读源码，反例可以作为普通资源文件放着，不参与编译。代价见"后果"。
- **serialization 插件放进约定插件**：所有 JVM 模块都会带上，眼下只有 core 需要。
- **保留设计稿的 `SurfaceOp? = null`**：`null` 和 `Append` 表示同一件事，同一条记录就有两种写法。
- **blob 文件名带 `.jpg`**：内容寻址不该依赖扩展名，而且 PNG / WebP 也会存进来。
- **`agentDisplay` 返回 `Result<SurfaceRef>`**：`Result` 里装的是任意 `Throwable`，UI 无法穷举"为什么不能用后台屏"。
- **`concurrencySafe` 默认 `false`**：新工具忘了声明也能编译，与"每个工具都要说明能不能并行"的要求冲突。
- **`UserInteraction` 三个方法共用一个 `UserReply` 返回类型**：`confirm` 也得处理"回答了一段文字"这种不可能的情况；超时和无人值守也不是用户的回复。
- **任务停止时返回 `CANCELLED` 结果**：工具可能把它当成普通结果继续往下执行；用协程取消，"停止"就只有一种表达。
- **`ConfirmCard` 留在 `policy`，把 `UserInteraction` 放进新的 `interaction` 契约层**：要多加一层，而且 `IntentKind` 和 `Money` 仍要跟着下移。
- **`ElementRisk` 带上"在当前级别下是否确认"**：格式化器拿不到安全级别和任务历史。要传进来，屏幕格式就得依赖 `PolicyContext`；而且同一屏的格式会随设置变化，回放和金样也要跟着分情况。
- **快照不加字段，policy 把"设置 App 并且 activity 为 null"一律当敏感页**（第 24 节）：不加格式，也不会变松，但设置 App 里的普通对话框和下拉菜单都会被硬拒，变严太多。
- **快照里直接放被截掉的整段原文**（第 26 节）：日志变大，超过 500 字的原文原样进日志，和"值最多 500 字"的约定冲突。
- **摘要用不带 key 的哈希**（第 26 节）：回放和日志读者都不需要 key，但被截那一段的开头在日志里是明文，尾巴能离线穷举出来。
- **简略读屏总是保留列表和行容器**（第 27 节）：它们要进 `elements` 才有 `parent`，等于往快照里放不显示的元素；屏幕格式、fingerprint、编号延续和差分都得绕开它们，改动面比一个只给 policy 的字段大得多。
- **快照里放每个元素的整条祖先链**（第 27 节）：policy 只用得到列表和行，整条链让日志变大，还要说明祖先里哪些节点不显示。
- **v1 加了字段就升到 v2**：v1 还没有合入，也没有任何代码写过 v1 日志；升版本只会留下一个永远用不到的空迁移。
- **给 `Tool` 加 `plan(call): PlannedEffect`，由工具自己申报效果**：要改每个工具和 fake，而且安全结论会依赖工具的申报（AGENTS.md §3.3）。所以改用 policy 里的 `IntentResolver`。
- **`ScreenPort` 实现自带指纹和差分算法**：Android 侧和 core 会各有一套，回放和单测对不上。

- **任务设置放进 `SessionHeader`**（第 11 节）：文件头不经过迁移链，字段一旦发布就改不了；
  级别变化仍然需要事件，同一个事实会有两种来源。
- **`RequestHeader.dropReasoningUpTo`**（第 11 节）：每个后续请求头都要重复它，漏写一次就会把旧
  Reasoning 又发出去。
- **`request/header` 保留 `role`，旁路请求也写请求头**：主视图推导就得按 role 过滤所有头和回复，旁路的回复还会混进 `assistant/message`。
- **线路设置在回放时从当时的 `ProviderProfile` 取**：profile 会被用户修改，日志就不再能单独重建请求。
- **fixture 用环境变量开关写回**：一次误设就会改写已发布的版本；改用拒绝覆盖的生成任务。
- **执行事实从现有事件推导，不加 `tool/started`**（第 12 节）：有两个反例。工具进入 execute 后再
  handOff，最后一条是 `handoff/start`，却已执行一次；真实执行返回 OK 和 `toolExecute` 拦截器短路返回
  OK，日志完全相同，执行次数却是 1 和 0。
- **停止只写进 `turn/end`**：停在 turn 之外时没有 `turn/end`，而且 stop 前后日志相同，恢复时分不清"被用户停了"和"进程被杀"。
- **`ChatModel.wire(reasoning): WireProfile`，档位由调用方用 `clampTo` 自己算**（第 12 节）：
  钳制和映射分在两处，主循环和能力包可能各算出不同的档位；`RequestSettings` 把两者一次给出。
- **只同步这次新建的目录，失败的记在内存里下次补**（第 12 节）：换一个 port 实例或进程重启就丢了；
  整条链每次都同步，不需要记状态。
- **`ToolContext` 保留 `confirm`，运行时忽略工具造的卡**：工具造的卡仍然会显示给用户，而且"安全历史只认策略来源的卡"要在运行时另记来源；从类型上去掉更简单。
- **`USER`、`LIMIT` 作为终态**（第 13 节撤回的早先做法）：与
  `docs/design/phase1-architecture.md` §1 决策 D14 的"停止后说‘继续’"冲突。
  用户每停一次都得重开任务，丢掉整段上下文。跨 turn 的续跑上限（`StopCause.LIMIT`）一到，
  session 也就再也不能继续。改用"等待用户输入"状态，用不变量保证不会自动续跑。
- **`USER`、`LIMIT` 停止以后由同一个实例直接开新 turn，不写 `session/resumed`**（第 13 节）：
  `task/stopped` 和下一个 turn 之间就能夹进 inbox 等记录，"停止之后写了什么"要按 cause 分别判断；而
  `TaskRuntime` 停止以后本来就不再接受输入，继续的总是新实例。统一成"每次停止之后先
  `session/resumed`"，规则和恢复路径只有一条。
- **密钥按最短长度兜底**（短于 8 个字符视为占位值、不匹配）：任何阈值都会让短的真实凭据漏出去。不需要认证的本地服务用 `Credential.None`。
- **`turn/end(STOPPED)` 和 `task/stopped` 之间不许出现未知记录**：store 重新打开时看不到未知记录，读写两端的判断就会不一致，停在这个位置的日志也无法恢复。
- **只在 `task/stopped` 检查未答复的调用**：崩溃修复不写 `task/stopped`，漏补结果的修复拦不住；所以 `step/end`、`turn/end`、`session/resumed` 上也检查。
- **详细度记在 `screen/snapshot` 事件上，而不是快照里**（第 14 节的另一个选项）：动作和启动之后回读的屏不经过这条记录，它们的详细度由端口决定，runtime 只能猜，"在 FULL 屏上点一下、再在回读屏上按 ref 点要确认的控件"这条路径照样两边详细度不同。
- **收回失败时 `handOff` 抛 `ScreenUnavailableException`**（第 15 节的方案 B，不加枚举值）：和交出没有落定时一样走 runtime 的 ERROR。要改 `ToolInteraction.handOff` 的语义；模型拿到的从"App 还留在用户屏幕上"变成一个异常类名；PolicyEngine 判的转交也从 REFUSED 变成 ERROR。
- **只改 `details.handoff` 的值**（第 15 节）：工具只拿到 `HandoffResult`，FAILED 分不出交出失败和收回失败，写不出两个值；要分就得解析 `handoff/end` 的 detail 文字，或者让工具去读日志。
- **屏幕的触摸参数单独记一种事件**（第 21 节的另一个选项）：新加一种 surface 事件，由 `PolicyContexts` 跟踪、并进 `PolicyContext`。要动 `core.agent`、端口和 `RecordingScreen`，复核时还得说清用哪一次的参数；放在快照上，判哪张屏就用哪张屏的参数。
- **runtime 在内存里记每个快照的详细度**（第 14 节的另一个选项）：不进日志，要在 runtime 里复刻端口"回读按计划屏的详细度"的规则，进程重建后也没有了。
- **在 `toolPostExecute` 拦截器里判新屏、剥结果**（第 16 节的另一个选项）：拦截器只看得到成品 `ToolResult`，要反向解析屏幕格式；截图那时已经进了 blob；拦截器还可能漏装或被重排。
- **扣下时给工具一个不带标记的空快照，或者让 `snapshot()` 抛异常**（第 16 节）：空快照和真的空屏分不出来，工具和 wait 会据此下结论；抛异常时动作的结果连状态都丢了，模型也不知道屏幕被扣下。
- **日志只记扣下的副本**（第 16 节）：PolicyEngine 要靠完整屏才认得出敏感页，下一个调用也得在完整屏上判。
- **只在被拒时记 `screen/judged`**（第 16 节）：设备重执行没法区分"放行了"和"没判"。
- **在 `ToolResults` 的出口过滤自由文字**（第 16 节）：那里已经分不出文字来自哪一屏；而且每个工具、每条出口都得记着过滤。
- **端口的自由文字一律换掉**（第 16 节 v1）：放行屏上动作失败的有用原因也丢了。
- **没有放行的新屏时，自由文字回退到 Gate 的屏或旧的放行屏**（第 16 节 v2）：失败的新读报的文字不一定来自旧屏（A 放行以后界面进了被拒的 B，读 B 失败，异常里写的是 B 的内容）。
- **由 formatter 判断差分基线能不能用**（第 16 节）：formatter 不读日志，不知道模型看过哪些屏；base 也不在差分里。
- **关掉截图**（第 16 节）：树读不全的页面（游戏、画布、WebView）只能靠图。
- **截图只带上包名**（第 16 节）：只能看出截图时的 App，看不出那一屏能不能给模型看。
- **截图以后给模型看 S，`latestSnapshot` 跳过 S2**（第 16 节 v2）：S2 放行、同包，但同一坐标上的控件可能已经从"返回"变成"发送"；下一个调用在旧屏 S 上判，会绕过确认。
- **差分的基准只要是模型看过的任何一屏**（第 16 节）：基准是更早看过的屏时，
  模型会把差分套在它最近看到的那一屏上，把差分没列出的行当成最近那一屏的样子；Anthropic
  路径上更早那一屏的整页还在历史里也一样误导。
- **按下一次请求的协议和裁剪后的视图判断：基准还在那个视图里就给差分**（第 16 节）：结果记下时，
  下一次请求走哪个协议还不在日志里，最新的请求头只是猜测；core 允许任务中途换协议（例如 Responses →
  Anthropic → Responses），在 Anthropic 时记下的差分，切回 OpenAI 以后就会被裁掉基准，
  而结果记下以后不再改，所以判断要对所有协议都安全。而且基准即使还在视图里，
  只要不是最近看到的那一屏，差分照样误导（上一条）。代价写在 `docs/design/phase1-architecture.md`
  §3.8：规则读的是原始日志，以后接入摘要或服务端清理时要重新核对。
- **给 `handoff/end` 加位置字段，不加新事件**（第 19 节）：截断和意外结束的接管只有 `prompt/withdrawn`，没有 `handoff/end`，字段覆盖不到；交出成功、用户还没答复时也没有记录可放。
- **UI 解析结果正文判断 App 在哪**（第 19 节）：正文是给模型看的中文，随时会改；
  截断的接管还会被换成异常类名。
- **`handoff/moved` 带 detail**（第 19 节考虑过的写法）：正常收回的失败原因已经在
  `handoff/end` 的 detail 里；截断后的收回失败只有动作名或异常类名，UI 用不上。
  字段少一个，回放归一化也少登记一项。
- **只写确定的位置，不写 `UNKNOWN`**（第 19 节）：收回失败以后最后一条还是交出时的 `USER`，可 App 可能已经回到后台屏，或者停在半路。
- **不预写，只在挪动落定后写一条**（第 19 节初稿的做法）：停止或崩溃落在收回途中时，
  最后一条仍是交出时的 `USER`，可收回可能已经完成，日志说的不是实话。
- **交出之前也预写**（第 19 节）：交出时端口抛 `ScreenUnavailableException` 要再补一条 `AGENT`；交出途中断掉的情况，没有记录本来就按位置未知读，预写不多说什么。
- **收回结束时照写 `UNKNOWN`**（第 19 节，方案 A）：只是把预写的那条重复一遍；这些写入去掉了也只有钉住"多一条重复记录"的测试会失败，截断后收回抛 Error 时还得多一段防止日志失败盖掉 Error 的写法。
- **不加 `OPENED_FOR_USER`，用 `UNKNOWN` 加端口原因带过去**（第 19 节）：效果行"不确定有没有效果"会让模型以为没点上，一遍遍重复，在用户的 App 里开更多页面。用 `SPILLED_BACK` 也不对：它说 App 已经挪回来了。
- **界面文字仍和工具的话拼在一起，在 `details` 里记它的字符偏移**（第 20 节）：没被裁剪的请求字节不变，但偏移要靠"之后只在末尾追加"这个约定维持，太脆；投影读到坏偏移时也没有好的处理。
- **裁剪时从 `screen/snapshot` 重新渲染、再到文字里找这一段**（第 20 节）：还是按字符串匹配，而且 session 投影要依赖 screen 能力。
- **主屏的取点间隔不记进快照，派发时低于 30 Hz 就按过期重读，文字写明假定 ≥ 30 Hz**（第 21 节）：改动更小，但 16 起刷新率读的是此刻排的渲染帧率，闲时可能低于 30，主屏上就一次都滑不了；34 ms 和可调的 `gestureFrameMs` 还要在端口里再写一份。
- **快照只记读屏那一刻的取点间隔，不取见过的最大值**（第 21 节）：读屏时快、派发时慢的屏每次滑动都会被退回去重读，可能一直重读下去；取最大值的代价是见过一次慢档以后，这个端口上主屏滑动的长按一直按慢档判，只会多确认。
- **截断的调用也写 `tool/call`**：`tool/call` 装的是校验过的 `ToolCall`，截断的参数可能根本不是 JSON；而且它们从未派发，写了反而让"有 `tool/call` = 派发过"不再成立。
- **把 `judged` 记进 `screen/action`**（第 22 节）：日志本来就推得出来，同一个事实会有两个来源；还要给 v1 加字段、重新生成 fixture。
- **复核时 policy 对 ref 按调用写明的那一屏 S 判，页面级规则仍看 S′**（第 22 节）：复核变弱。按钮在 S′ 上从"支付 ¥10"变成"支付 ¥1000"、身份没变时，复核看不到金额变了，执行器找回目标也不看文字，会按下去；复核本来就是为了抓"批准以后屏变了"。
- **复核时 policy 要求 S′ 和 S 上的按压目标是同一个元素**（第 22 节）：也能关上这个窗口，但要在 policy 里加一种模型可见的拒绝原因，还要分别证明 S′ 和 S 相同、实时屏和 S 相同，才推得出实时屏和 S′ 相同。
- **复核时把问用户的那一屏记进 `approval/asked`**（第 25 节）：日志本来就推得出来，同一个事实会有两个来源，还要给 v1 加字段。
- **`approvedOn` 缺省时按读不到算**（第 25 节）：两边都读不到时只比卡，漏传的调用方在读不到的页面上会按卡放行；按"无可绑定"算，漏传的发送一律再问。
- **端口不收参数，按自己最新读到的屏对齐**（第 22 节）：它默认"端口最新的一屏就是 policy 判的屏"，可是溢出检查、截图前后的读屏、启动后的回读都会往端口历史里加屏，这个约定从日志上也核对不了。

## 后果

- 加一个字段就要升格式版本、写迁移函数、提交新版本的 fixture。这是换取"旧日志永远按原意读"的代价。
- `SessionStore.open` 只接受当前版本的日志。旧版本日志只能经迁移用 `read` 读出，不能接着追加；需要原地升级时再加。
- Konsist 只看源码，有两处看不到：
  - 不调用的全限定顶层属性引用（`dev.phoneagent.core.x.value`）；全限定的函数调用（`dev.phoneagent.core.x.foo()`、`….build { }`，带类型实参的 `….foo<A<B>>()` 也算，类型实参可以嵌套）能看到；
  - 不按目录放置的 package 声明（这类文件按 `package` 声明归类）。

  需要更严时，改用编译后检查或加 detekt 规则。
- 以下情况要重新评估本 ADR：
  - 出现插件式的第三方工具或 provider，需要开放多态；
  - 日志体积成为问题，需要更紧凑的编码。
