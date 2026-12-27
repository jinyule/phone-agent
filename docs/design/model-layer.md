# Phone-Agent 模型层设计（草案 v0.1）

> 日期：2026-11-01｜配套：`docs/design/phase1-architecture.md`（D7、§3.1）
>
> 需求（已确认）：
> - 协议：**OpenAI Chat Completions 兼容**、**OpenAI Responses**、**Anthropic Messages**
> - 凭据：**自带 API Key**，以及 **ChatGPT 订阅账号登录**（官方的 "Sign in with ChatGPT" token sharing，用套餐额度调用模型）

---

## 1. 参考实现

| 来源 | 位置 | 价值 | 采用方式 |
|---|---|---|---|
| **Mika**（Kotlin，Apache-2.0） | `core/.../model/`：`OpenAiCompatModel`、`ResponsesModel`、`AnthropicModel`、`GeminiModel`、`ModelCatalog`、`Capabilities`；`core/.../chatgpt/`：`ChatGptAuth`、`ChatGptSession`、`LoopbackCallback` | **技术栈和需求最接近**：纯 Kotlin + OkHttp，四种协议，ChatGPT 登录（PKCE、JWKS 验 ID 令牌、刷新、本机回调），"测试并保存"的能力探测，泄漏的工具调用文本修复 | 主要参考；按 Apache-2.0 可以借鉴代码，但要保留 NOTICE |
| **codex**（OpenAI 官方，Apache-2.0） | `codex-rs/login/`（浏览器登录、设备码、刷新、撤销）、`codex-rs/core/`（Responses 客户端） | OpenAI 自己怎么做登录、刷新和 Responses 流式；错误分类 | 协议细节以它为准 |
| **pi-ai**（TS） | `packages/ai/src/auth/oauth/openai-chatgpt.ts`（官方 token sharing）、`openai-codex.ts`（借用 Codex CLI 的客户端身份）、`src/api/*`（30 多种协议适配器，含 `openai-prompt-cache.ts`） | 同一个仓库里同时有两种 ChatGPT 登录做法，正好对照；多服务商的消息转换（`transform-messages.ts`） | 参考消息转换和错误处理；**不采用** `openai-codex.ts` 的做法（见 §4.3） |
| **dsh** | `packages/llm/llm`（adapter 抽象、`prepareCall` 只能用一次、按 provider 定的重试策略、统一的流式分片）、`token-meter`、`llm-deepseek` | 适配层的抽象方式；重试写日志；usage 只在请求完全相同时复用 | 抽象方式 |
| **DSH-Android** | `js/packages/llm-service-lite`、`js/test/fixtures/gateways/`（93 个网关录制样本） | **线路级回放测试**：各家网关的 SSE 怪癖（`usage:null`、思考内容回传等）都做成 fixture | 测试方法 |

---

## 2. 架构

```
┌─ core/model ───────────────────────────────────────────────────────────────┐
│ ChatModel（phase1 §3.1）← ModelRouter（主 / 看图 / 轻量 三种用途）         │
│                                                                             │
│ ProviderProfile ── protocol ──┬─ ChatCompletionsAdapter   （OkHttp + SSE） │
│   id、预设、baseUrl、headers   ├─ ResponsesAdapter          （OkHttp + SSE） │
│   credential                   │    ├─ ApiKey 模式                          │
│                                │    └─ ChatGptPlan 模式：强制套餐接口的约束 │
│                                └─ AnthropicMessagesAdapter（OkHttp + SSE）  │
│ Credential（sealed）：ApiKey(secretRef) | ChatGptPlan(sessionRef) | None   │
│ CredentialStore：Android Keystore 加 AES-GCM；令牌刷新由带锁的 TokenSource │
│ 负责                                                                        │
│ 中性消息模型 ⇄ 各协议线路格式（纯函数，可单测，可回放）                      │
└─────────────────────────────────────────────────────────────────────────────┘
```

**中性消息模型**（写进 session 日志，满足"模型可见 ⟺ 已记录"）：

```kotlin
sealed interface Part {
    data class Text(val text: String) : Part
    data class Image(val blob: BlobRef, val mime: String, val width: Int, val height: Int) : Part  // 每次都以 base64 发送同样的字节
    data class ToolCall(val id: ToolCallId, val name: String, val argsJson: String) : Part
    data class ToolResult(val id: ToolCallId, val parts: List<Part>, val isError: Boolean) : Part  // parts 只含 Text / Image
    /** 服务商私有的推理内容，原样保存，只回传给同一 provider；同一 provider 换了 model 以后回不回传，由该 provider 的适配器决定（§3.2、§3.3）。model 记录是哪个模型产生的，供适配器判断，也供 UI 和诊断使用。 */
    data class Reasoning(val provider: ProviderId, val model: ModelId, val kind: ReasoningKind, val opaque: JsonElement,
                         val summary: String? = null /* 只给 UI 看，不回传 */) : Part
}
enum class ReasoningKind(val isReasoning: Boolean) {   // isReasoning = false：装的是历史，context/reasoning-dropped 不去掉它
    AnthropicThinking(true) /* 带 signature */, AnthropicRedactedThinking(true), AnthropicCompaction(false) /* 服务端 compaction 块，§5 */,
    ResponsesEncrypted(true) /* encrypted_content */, ChatReasoningField(true) /* reasoning_content 等 */,
}
```

**能力描述**：

```kotlin
data class ModelCapabilities(
    val tools: Boolean, val vision: Boolean, val contextTokens: Int, val maxOutputTokens: Int?,
    val reasoningLevels: List<ReasoningLevel>?, // null = 未知；空 = 没有可选档位；适配器负责映射成各家的档位名
    val promptCaching: PromptCaching,           // Implicit / Explicit(cache_control) / None
    val thinkingBinding: ThinkingBinding,       // None / PrefixBound（Anthropic preserved thinking）
    val verified: Set<VerifiedCapability>,      // 探测确认过的：TOOL_CALL、VISION、GROUNDING、REASONING_ECHO
)
```

**统一的错误类型**（交给 `requestError` 拦截点处理）：

```kotlin
sealed interface ModelError {
    Auth, SignInExpired, PlanNotEligible, QuotaExceeded /* 余额或额度用完，不重试 */, RateLimited(retryAfter), Overloaded,
    ContextOverflow, InvalidRequest(param, detail), Refusal(category), PrefixBindingMismatch, Network, Server(status),
    BadResponse(discardsStreamed) /* 响应解析失败或违反协议；回复里带着本次的密钥时 discardsStreamed = true，见下文"脱敏"；回复超出长度上限时也是，见下文"流的长度上限" */
}   // 每个都带 kind: ModelErrorKind（写进日志）；retryable 由 kind 决定：RateLimited、Overloaded、Network、Server、BadResponse
```

- 重试策略由各 provider 自己定义，参考 dsh 的默认值：最多 5 次，500ms–10s，带抖动，遵守 `retry-after`（`RateLimited`、`Overloaded`、`Server` 和带等待时间的 `Network`，规则相同，超过上限不重试，phase1 §3.8）。每次重试都写一条 `request/retry` 日志。
- `InvalidRequest` 和 `Auth` 不重试。
- 适配器的读超时（`readMs`）只限制两个字节之间的静默；一次请求的总时长由主循环限制（`LoopConfig.modelRequestDeadlineMs`，到期为可重试的 `Network`，phase1 §3.8"单次请求的总期限"），适配器里不另设总期限。
- 每次 attempt 只发一个 HTTP 请求，重试只在 `requestError` 里发生、逐次记日志：OpenAI 适配器的 HTTP 客户端关掉了 OkHttp 的连接失败重试、重定向跟随（307/308 会重发 POST），也拦下了它对 `503` + `Retry-After: 0` 的自动重发；默认也不复用空闲连接（§3.1"连接复用"）。重定向（3xx）报不可重试的 `InvalidRequest(param = null)`：同一个地址再发还是重定向，这是要用户改的配置；`detail` 里带脱敏后的目标地址，提示检查 base URL、改成最终地址。`BadResponse` 本身的重试属性不变。

**适配器的注入端口**（`core.model`，构造适配器时注入，`ChatModel.complete` 的签名不变）：

```kotlin
interface CredentialResolver {          // Key 存储和 ChatGPT TokenSource 实现，app 组装；两个方法都要实现，不能写成 lambda
    suspend fun secret(credential: Credential, rejected: SecretValue?): SecretValue?   // None → null；换不了抛 Auth / SignInExpired
    suspend fun refused(credential: Credential, value: SecretValue)   // 套餐令牌彻底被拒（§3.2），每个请求最多一次；Key 存储忽略
}
@JvmInline value class SecretValue(val value: String)   // toString 不带值；不可序列化，不进公开的异常和诊断
fun interface BlobSource {              // 读当前会话 BlobStore 里 Part.Image 的字节
    suspend fun bytes(ref: BlobRef): ByteArray   // 缺失或损坏抛 IOException，适配器转成 InvalidRequest
}
```

`rejected`：第一次要值时是 `null`；401 以后是那次请求发出去的值。ChatGPT 登录的令牌原样发送：空的、含空白或可打印 ASCII 以外字符的令牌，适配器不改写，直接报 `SignInExpired`，所以交回的 `rejected` 和 resolver 给出的值逐字节相同；API Key 照旧去掉首尾空白再发。会续期的 resolver（ChatGPT 登录）在当前值不等于 `rejected` 时直接给当前值（别的请求已经续过了），相等才续期；Key 存储忽略它。会续期的 resolver 只发放仍然可用的值（没过期、登录没结束），不发放已被替换的值；等同一次续期的调用方共享同一个结果（值或失败），不再各自续期。

- 密钥不进日志、异常消息和 `toString`。服务商的响应可能回显密钥：错误体、流内的 error 事件、解析失败的原文和 cause、OpenRouter 的 `metadata.raw`，进入 `ModelError`、探测结果之前一律脱敏（`core.model.openai.Redactor`）。响应头也算服务商的原文：OkHttp 校验服务端发来的值时抛的 `IllegalArgumentException` 会整段引用被拒的值，所以 `Retry-After` 搬运时不做值校验、原样保留，HTTP 不允许的值（比如含非 ASCII 字符）解析不出等待时间，就当没有这个头；传输边界再把 OkHttp 的这类异常换成固定文字的 `BadResponse`，不带 cause，并取消调用、关闭已经拿到的响应（两个适配器相同）。JSON 解析失败时（流的数据行、整段 JSON 回复、模型列表），错误只说哪一种数据不是 JSON、有多长，不引用原文（见下一条的"诊断不引用原文"），kotlinx 的异常也不进 message、不挂成 cause：它的 message 会按固定宽度引用出错位置附近的输入（`JSON input: …`）。本次调用发出过的每个密钥（套餐模式刷新前被拒的旧令牌也算）都换成 `***`，原样的和标准 JSON 转义后的（`"` → `\"`、`\` → `\\`）都算，再按形状兜底（`Bearer …`、`sk-…`、JWT）；错误体先解析、后按形状兜底，顺序见下面"诊断不引用原文"第二类。错误码和类型只用来匹配，脱敏会改动它们时就当没有；`param` 按服务商写的字段处理。成功的回复也一样，都用含本次实际请求密钥的 redactor 处理；"测试并保存"的诊断不引用模型的回答和试调用参数，只说哪里不对、文字有多长、参数是什么形状；**业务标识不改写**，列出的模型 id 和 `providerMetadata` 里服务端回显的 id、model、结束原因、状态，只要脱敏会改动它（`Redactor.verbatim` 为 `null`），就整条（整项）省略，不输出 `***` 形式的假 id。"测试并保存"生成 `Passed` 之前，列表再按这一轮发过的全部密钥（包括取得列表以后才换上的 key）过滤一次。`candidateListed` 在内部用通过合法性校验的原始 id 比较，原始 id 不进任何结果。
- **模型产生的内容里出现本次请求的密钥，整条回复按 `BadResponse` 拒绝，不改写**（见
  `docs/adr/2026-11-01-core-contracts.md` §13）。模型产生的内容包括正文、
  调用参数（包括从正文还原出来的调用）、调用 id 和名字、推理摘要、推理的 opaque（Responses 的
  `encrypted_content`、Chat 的推理字段；成员名和值都查）。opaque 按读到的写法查一次，
  再按日志写回的写法查一次：日志和由日志重建的请求用的是 kotlinx.serialization 写回的文字，
  它会改写数字（`1.23456e5`、`1.23456E+5`、`12345.6e1` 都写成 `123456.0`），所以很短的纯数字 key
  可能只在写回的写法里出现。写不回去的数字（`1e400` 超出 double 的范围，日志根本记不下这条回复）
  让整条回复报 `BadResponse`，固定文字，不引用值。只有 Responses 的推理条目保留模型的 JSON
  并原样写回；Chat 的推理是文字，调用参数按收到的文字保留，不重新写数字。
  - 为什么不改写：改写调用参数会改掉要执行的操作；我们从不把密钥放进上下文，模型输出里出现密钥本身就说明出了问题，宁可失败，也不落盘。
  - 出口原则：凡是会到达出口的模型内容都要检查，出口包括 delta、最终回复的 parts、日志、
    诊断文字和下一次请求；在到达任何出口之前就被丢弃的内容，不要求检查（Anthropic
    适配器也检查被放弃的块）。OpenAI 适配器丢弃的路径，
    每条都有测试证明它的内容（原样的和转义写出的密钥）不出现在发出的 delta、最终的 parts
    和按日志形状序列化后的回复里：Chat 一个 chunk 里第一个以后的 choice、旧式的
    `delta.function_call`；Responses 不认识的 output 条目（`web_search_call`、`custom_tool_call`
    等）、`response.output_item.added` 条目里的参数、`response.function_call_arguments.done`
    里的参数、没有对应调用的参数增量。一个 chunk 只带一个 choice 时不看它的 `index`，按第一个 choice
    读，内容到达出口，照常检查。被最终 output 替换掉的流式参数已经作为 delta 发出过，属于到达出口，
    按下面"已发出的参数整段再查"处理。
  - 诊断不引用原文：两个适配器相同，合在下面"脱敏"一条里（"诊断不引用原文"，分三类）。
  - 只做精确匹配：原样的和 JSON 转义后的形式都算，不按形状兜底，否则屏幕上正常出现的 token 也会被误拒。"测试并保存"一轮里发过的旧密钥也算。
  - 调用参数在每个调用结束时按**完整文本**查三种形式：原样的；能解析成 JSON 时，按标准转义重写后的；
    宽松解码后的（`JsonEscapes.lenientDecode`）。宽松解码不要求文本是合法 JSON：从左到右解一遍
    `\uXXXX`（包括代理对）、`\/`、`\"`、`\\`、`\n`、`\t`、`\r`、`\b`、`\f`，先解 `\\`（所以
    `\\u0070` 是一个反斜杠加 `u0070`，不会再解成 `p`），不认识的序列、不完整的 `\u`、
    落单的代理原样保留；结果只用来匹配，不改写内容。参数被截断（`MAX_TOKENS`）或者写坏（比如多一个
    `}`）时，工具层照样会按 JSON 解码它们，所以转义写出的密钥照样要查出来。查的是完整文本，
    转义被切到几个片段里也不影响结果。从正文还原出来的调用，参数走同一套检查。Anthropic
    适配器有一份同名、同规则、同测试数据的 helper，提取公共传输层时可合并两份实现。
  - 回复在终止事件之前失败时（流断开、解析失败、流内 error 事件，或者别的错误），先对已经作为 delta 发出的每个调用的参数整段做同样的检查，查到密钥就报带标记的 `BadResponse`，不报原来的错误（比如 `Network`）。日志不受这条影响（中断前缀只记文字 delta）；这条是为了让显示过参数增量的界面能撤回它们。正常结束时也对已发出的参数整段再查一次：Responses 的最终 output 可能替换掉流式参数，被替换掉的增量已经作为 delta 发出。
  - 已知缺口：正文、推理文字、还原失败后留在正文里的标记，以及 DSML 里没闭合的字符串参数值，都是字面文字，下游不会把它们当 JSON 解码，字面的反斜杠写法不是密钥，所以不做宽松解码。具体有两种情况：DSML 参数里没闭合的字符串，会把转义原文按字面写进 argsJson（重新转义成字符串值，解码后仍然是反斜杠文字）；截断的 `<tool_call>` 标记还原不了，原样作为正文留进日志。正文里用转义、空格、编码等方式改写过的密钥不检测：检测只认原样的、标准 JSON 转义的，以及调用参数宽松解码后的形式。另外，检测按通道分开：尾部窗口和结束时的整段再查都是每个通道（正文、推理、每个调用的参数）各查各的，如果一个密钥被拆在两个通道里（比如正文一半、推理一半），或者拆在两个调用的参数里，就检测不到；只有每一半都另外凑成某个密钥时，才会被拦下。usage 的计数读成有类型的整数，不和密钥比较：纯数字的 key 作为计数出现时，会进 usage 和日志；真实的 key 不会是纯数字。key 是很短的纯数字时，可能和推理条目里的计数、编号重合（数字也按子串匹配，key 是 `1` 时任何含数字 1 的值都会命中），含这些数字的 opaque 会让整条回复被拒。服务商错误说明的已知缺口（更多层转义、形状认的字符、转义写出的 `Bearer` 空白、64 KiB 截断）两个适配器共用，见下面"诊断不引用原文"第二类。
  - 增量边发边查，不推迟发布：每个通道（正文、推理、每个调用的参数）保留一个"最长形式减 1"的尾部窗口，凑出密钥的那一片不发出，之前的片段照常即时发出；流结束时再查最终的各个 part。
  - 拒绝用固定文字，带"已流出内容不保留"的标记：runtime 不把这次 attempt 已经流出的前缀记成
    interrupted 的消息，只记 attempt 和固定原因；显示过片段的界面按这个错误清掉（见下面
    `discardsStreamed` 一条）。标记是 `ModelError.discardsStreamed`（`CredentialEcho.error()`
    设上它）。
- 密钥不论多长都做精确匹配：设任何长度阈值，短的真实凭据都会直接漏出去，而 `test` 这类值按形状也认不出来。不需要认证的本地服务（Ollama、LM Studio 等）用 `Credential.None`，不要填占位 key：本地服务如果填了占位 key，它就和真密钥一样处理：在错误和诊断里被屏蔽，含它的模型 id（比如 key 填 `qwen`、模型叫 `qwen3:8b`）不出现在列表里，填成候选模型时直接拒绝、不发请求（见下面两条），出现在模型的回复里会导致整条回复被拒。
  - "测试并保存"替用户指出 key 本身的问题，`ProbeResult.Failed.reason` 是有类型的原因，界面据此提示，不比对文字：key 是试调用请求自身内容的子串时（模型名、token、工具名、描述和 schema、提示文字、正确回复的参数 `{"token":"…"}`；比如 key 填 `token`、`pa`、`a`，或者模型名里粘进了 key），任何正确的回复都会回显它，所以不发任何请求，直接返回 `CREDENTIAL_IN_TRIAL`；试调用的回复因为回显密钥被拒时，返回 `CREDENTIAL_ECHOED`，文字就是固定说明，不再过 Redactor（它不含服务商原文，屏蔽它只会把 1 个字符的 key 变成乱码）。
  - 设置入口（两种协议）在发请求、报告正在检查的模型、保存之前，先拿已解析的 key（新填的，或沿用的已存 key）查表单里其他会发出、显示或保存的字段：地址、请求头的名和值、主/轻/视觉模型名。key 是其中任何一个的子串时，就是输入错误 `KEY_IN_OTHER_FIELD`：不发请求、不保存，也不把这些字段改写成掩码。
    - 比较的是线上会出现的形状：地址除了原文，还比 OkHttp 实际发出的形式（规范化后的整个地址：主机小写、IPv6 压缩、端口去掉前导零、`.` 和 `..` 段折叠；以及它解码后的 path），解析出的 host（不分大小写，HTTP 客户端按小写发）和解码后的 path（服务端读到的）；请求头的名不分大小写（HTTP/2 按小写发）；请求头的值和模型名按原文。已存的 key 先去掉前后空白，和适配器发送前一样。
    - 已经存盘的设置在加载时用同一个检查：某个服务商能读出的 key 出现在它的地址、请求头或模型名里（旧版本存的，或者手改的文件），设置就算损坏（`KEY_IN_SETTINGS`），任务不用它建模型，设置页照损坏的做法只给重置，不引用原文、不删任何东西。key 暂时读不出时不查，照旧只提示重新填 key。比较和可用状态出自同一次解密：这次读不出，状态就是读不出；下一次加载重新解密、比较过了，才算可用。
  - App 的模型设置：`needsKey = false` 的预设（Ollama、LM Studio）默认用 `Credential.None`，不显示
    key 输入框；出现 `CREDENTIAL_IN_TRIAL` 或 `CREDENTIAL_ECHOED` 时，提示换一个 key，或者改成不需要
    key。
- 任何截断都发生在用完整密钥集合脱敏之后。错误体最多读 64 KiB：多读"最长密钥长度（JSON 转义后的形式也算）减 1"个字节，把读到的全文里本次密钥的精确形式换掉（形状在解析以后才匹配，见"诊断不引用原文"第二类）；正文还没读完时，去掉末尾被读取切开的 UTF-8 字符和可能是密钥开头的部分（某个密钥的前缀，或者太短、还没成形的 `sk-…`、JWT），再按字符截到上限，不切开代理对；截掉了文字时，截下来的部分末尾再按同样的规则去掉一次（跨在上限上的形状被截成太短、认不出形状的开头）。"测试并保存"一轮里先后发出的每个密钥（换过的 key 也算）从每个请求一开始就进它的 redactor，所以 500 字的错误 detail、300 字的重定向地址和诊断片段，截断之前都已经用全部密钥脱敏过。
- **脱敏**（本次请求用到的密钥；契约写在 `CredentialResolver` 的 KDoc，OpenAI 和 Anthropic
  适配器各自实现，两边规则相同）：
  - **统一规则（出口原则）**：会到达出口的模型内容都要检查。出口包括 delta、最终回复、日志、诊断文字和下一次请求。到达任何出口之前就被丢弃的内容，最低要求是不查。
  - **模型产生的内容一律不改写**。密钥出现在其中任何地方（正文、调用参数、推理预览、opaque 和签名块：Anthropic 的 `thinking`、`redacted_thinking`、`tool_use`，OpenAI 的 `reasoning`、`encrypted_content`，以及其他协议里的同类内容），**整条回复按 `BadResponse` 拒绝**，返回固定文字，并设上 `ModelError.discardsStreamed`。不改写的原因：Anthropic 把 thinking 绑定到它之前的整段对话，改写已经返回的正文或 `tool_use.input`，下一次请求就会报 prefix mismatch；改写调用参数还会改掉要执行的操作。我们从不把密钥放进上下文，模型输出里出现密钥本身就说明出了问题。
  - **`discardsStreamed`**：这次 attempt 已经流出的内容不保留。runtime 不把它记成 interrupted 的 `assistant/message`，只记 `assistant/attempt` 和固定原因；App 目前不显示流式片段：对话只从 session 日志折叠，`LoopEvent.Streamed` 不上屏（app 的 `StreamedFragmentsTest` 钉住）。将来显示 `Streamed` 的界面，在 attempt 以带 `discardsStreamed` 的错误失败时，要撤回或标记作废这个 attempt 已经显示的片段，并在同一个改动里补测试：预览可能带只有宽松解码才认得出的密钥（下一条）。
  - **预览 delta 不推迟发布**：适配器收到片段就交给 `onDelta`，不为了检测密钥先扣住。delta 只用来显示，从不进日志；出现带 `discardsStreamed` 的错误时，已经流出的片段同样不留在日志里，显示它们的界面按上一条撤回。边发边查的尾部窗口只认原样的和标准 JSON 转义的形式；只有宽松解码才认得出的写法（比如调用参数里密钥的一个字母写成 `\uXXXX`）要等调用结束、或者回复在终止事件之前失败时对完整参数查到，所以这样的参数会先作为预览 delta 交出，查到以后整条回复按 `discardsStreamed` 作废；App 不显示预览，它到不了屏幕。两个适配器、三条协议相同，不论回复后面的字节是和它一起到的还是后来才到。预览之前不做宽松解码：那样每来一个片段都要把累积的参数重新解一遍，或者维护跨片段的解码状态。
  - **匹配方式**：只做精确匹配，同时匹配密钥的 JSON 转义形式，不按形状兜底。不设最短长度，所有密钥都匹配：任何阈值都会让短的真实凭据漏出去。不需要认证的本地服务用 `Credential.None`，不要填占位 key：填了的话，它出现在回复里就会让整条回复被拒；很短的占位 key 会让回复经常被误拒，因为值和成员名都按子串匹配，key 是 `x` 时，任何带成员名 `text` 的回复都会命中，key 是 `a` 时，含字母 a 的回复都会命中。
  - **诊断不引用原文**（两个适配器相同）：诊断文字也是出口。错误消息、异常的 message 和 cause 链、`ProbeResult`、日志和诊断字段，都不引用模型或服务端回复的原文，只给固定文字加结构信息：缺了哪个字段、哪个块或第几个条目、哪个调用、哪种事件、认识的取值（比如 OpenAI 的 `status` 是 `failed`，Anthropic 的块类型 `text`、delta 类型 `text_delta`），或者内容的 JSON 种类和长度（`Unquoted`）。原因：解析器没读过的原文里，转义（`\u0070`、`\/`）能把密钥藏过脱敏。回复照旧整条拒绝，报 `BadResponse`；已经作为 delta 发出的参数照样按异常结束的规则查。分三类：
    - **模型回复里的原文，一律不引用**：OpenAI 适配器里是写坏的数据行、缺 `call_id` 或 `name` 的调用、用不了的调用 id、不认识的 `status` 和 `incomplete_details.reason`、"测试并保存"里模型的回答和试调用参数、不是 JSON 的模型列表；Anthropic 适配器里，不认识的块类型和 delta 类型只说长度，重复的 tool id 只说块编号，usage 里不是计数的值只说 JSON 种类、越界的只说越界；解析失败只保留解析器开始引用输入之前的那段描述，结构残缺只写块编号和字段名。回复里的值违反中性类型的约束时（比如调用 id 含控制字符），错误只说违反了约束和异常类名，`IllegalArgumentException` 的 message 不进错误，cause 只留类名和堆栈。
    - **服务商的错误说明，打码后保留**：先解析、后打码。读错误体时只把本次请求的密钥按精确形式（原样的、标准转义的）换成 `***`：整段的精确形式不会被转义拆开，读取上限的 openEnd 也只依赖它们。形状留到解析、解码以后再匹配：形状的匹配停在第一个转义处，读取时就匹配，只能盖住转义之前的半截，解码以后剩下的后半截既不是完整的密钥，也不成形状。服务商写的文字，按字段读出的和没有按字段读过的（错误体不是 JSON，或者超过读取上限、截断以后解析失败；重定向的目标地址），都按同一条规则引用（`Redactor.quote`，两个适配器逐字相同）。kotlinx 会把不带引号、也没有 ASCII 空白和 `{}[],:` 的文字读成裸字面量，整段一个或者当成员的值都会，里面写什么都不查。不是 `true`、`false`、`null`、也不是数字的裸字面量不算 JSON 的值（数字的判法和 kotlinx 自己的序列化器写回裸字面量时一样，是 Kotlin 的 `toDoubleOrNull` 认得的写法，所以 `NaN`、`Infinity`、`1e400`、`1f`、`0x1p0` 也算数字，原样写回：这些写法构不成凭据的形状，本次请求的密钥另有精确形式兜底）：HTTP 错误体解析出来的树里有这样的裸字面量时，整段也算不是 JSON，按原文引用；流内 error 事件没有原文可引用，把它当成字符串，按下面"没有 message 字段的 JSON"一条查、打码，写回时加上引号。按字段读出的，OpenAI 是 message、OpenRouter 的 `metadata.raw`、`param`、`{"error": "…"}` 的字符串，流内 error 事件和 `response.failed` 的也一样；Anthropic 是解析成 JSON 以后取出的 message 字段（HTTP 错误体、流内 error 事件、整份 JSON 回复里的 error 都一样，也包括 `{"error": "…"}` 的字符串）和拒答的 `stop_details.category`。规则：
      1. 原样写出、或者用标准转义写出的本次密钥，先精确打码成 `***`，其余说明保留，比如 "invalid x-api-key: ***"。
      2. 剩下的文字宽松解码（`JsonEscapes.lenientDecode`）一次。解码不改动任何文字，也就是没有可解码的转义：直接在原文上按形状打码后引用（`sk-…`、JWT 和 `Bearer` 后面的 token 换成 `***`）。没有转义时，在原文上打码就是完整的。
      3. 解码改动了文字：解码后的文字里出现本次密钥的任何一种写法，或者 `sk-…`、JWT 形状，就整段换成固定说明（`Redactor.WITHHELD`），不留半截；否则在原文上打码。在原文上打码的结果解码以后，显示的内容不能多于先解码再打码的结果：两边各按 `***` 切成可见的段，前者的每一段都要按顺序落在后者的某一段里面，有一段落不进去，同样整段换成固定说明；不然引用打码以后的文字。在原文上打码，有两种情形会把 `Bearer` 后面的 token 留在外面：间隔是转义写的（`Bearer\t…`），原文上认不出后面的 token；转义被当成 token 盖掉，真正的 token 在它后面（`Bearer \n x`；Go 的 `encoding/json` 默认把 `&` 写成反斜杠 u 加 `0026`，`Bearer &quot;x&quot;` 写出来以后，原文上 `Bearer` 后面的词是这个转义）。按段查找和文字长度成线性。原因：在没解码的原文上匹配，形状会停在里面第一个转义处（`\u0064`、`\/`），后半段留在错误里；字段自己的文字里也可能再写一层转义（比如 `\u0073k-proj-…`）。
      4. `Bearer` 字样只把它后面的 token 打码，除了第 3 条说的转义让 token 留在外面的情形，都不触发整段替换：网关的 "Invalid bearer token"、"用 Bearer 认证" 这类说明照常可见，比如 `Invalid bearer token` 显示成 `Invalid bearer ***`，用户仍然看得到"key 无效"。`Bearer` 前面不要求词边界：服务商的文字里字面写着转义（`\n`、`\t` 这类反斜杠加字母），后面紧跟 `Bearer` 时，token 照样打码。连着的 bearer 词连同后面的 token 一起盖掉：`Bearer Bearer x` 显示成 `Bearer ***`，`forbearer Bearer x` 显示成 `forbearer ***`，后一个 `Bearer` 不会被当成 token、把真正的 token 留在外面；后面没有别的词时，最后一个 bearer 词当成 token 盖掉；不论连着多少个都一样。代价是以 bearer 结尾的词（比如 `forbearer`）后面那个词也会被盖掉，只会少显示。连着的 bearer 词末尾可以带着间隔字符（词只在下面说的 ASCII 空白和 `"`、`'`、`,`、`;` 处结束）：词末尾的间隔就是它后面的间隔，`Bearer Bearer<ZWSP> x`、`Bearer forbearer<NBSP> x` 都显示成 `Bearer ***`。间隔字符后面紧跟的引号如果本来会算在词里（前面带反斜杠的引号；写成实体的引号，实体要到自己的 `;` 才结束一个词），bearer 词在这个引号前结束，从引号开始按下面带引号的 token 读：`Bearer Bearer<ZWSP>\"x\"`、`Bearer Bearer<ZWSP>&quot;x&quot;` 都盖掉 `x`；这个引号什么都不开时，最后一个 bearer 词到引号前为止当成 token 盖掉。间隔和 token 的边界各取严的一边，两个适配器、两个平台用同一个算法；token 的边界各平台相同，间隔按运行平台的 Unicode 数据判断：bearer 词后面的间隔按码点算，可以是 25 个 White_Space 中的任何一个（`core.text.UNICODE_SPACES`），也可以是格式字符（Cf，比如 U+200B、U+180E、补充平面的标签字符）、控制字符（Cc，比如 U+001C）或未分配的码点（Cn），所以 `Bearer<NBSP>x`、`Bearer<ZWSP>x`、`Bearer<U+001C>x` 的 `x` 都照样打码。算上未分配的码点，是因为手机上的 Unicode 数据比 JDK 旧（minSdk 30 是 Unicode 13，JDK 25 是 16）：后来才加的格式字符在手机上是未分配的，不算进去，手机上它就不是间隔、token 照原样可见；算进去以后，新加的格式字符在两个平台上都是间隔。代价是 `bearer` 后面紧挨着未分配的码点时，后面的词也会被盖掉，只会少显示；手机数据旧时，后来才分配的字符（不只是格式字符，比如 Unicode 14 加的字母 U+10570）在手机上是未分配的，紧挨在 `bearer` 后面时算间隔，后面的词在手机上会被盖掉，JDK 上照原样可见。token 只在 ASCII 的六个空白（空格、`\t`、`\n`、`\x0B`、`\f`、`\r`）和 `"`、`'`、`,`、`;` 处结束，所以 `Bearer abc<NBSP>def` 整个 `abc<NBSP>def` 都盖掉，token 里的格式字符、控制字符也一样。token 以引号开头（前面可以有反斜杠，比如转义写出的引号）时按引号算：引号是 `"`、`'`，或者 HTML 里写它们的实体：`&quot;`、`&apos;`，以及数字实体，十进制、十六进制都认，前面可以补零（`&#34;`、`&#039;`、`&#x0027;`；大小写都认：HTML 错误页常把引号写成实体，PHP 默认把 `'` 写成 `&#039;`）。同一个字符的数字实体不论进制、补几个零都算同一种写法；`"`、`&quot;` 和 `"` 的数字实体是三种写法。开引号后面连着的同样写法的引号一起算开引号（`""x""`、CSV 里双写的引号都按 `"x"` 读）；一直盖到下一个同样写法的引号（开引号一起盖掉，闭引号保留），没有闭合就盖到文字结尾，引号里有空格也一样，比如 `Bearer "x y"` 显示成 `Bearer ***"`；引号后面紧跟文本结尾，或者连着几个同样写法的引号后面紧跟 White_Space 时，不算带引号的 token，按词的规则走（`Bearer &quot;&quot; x` 盖掉 `&quot`）；引号里什么都没有时也一样。单个引号后面紧跟 White_Space 时照样开 token，`Bearer " x"` 显示成 `Bearer ***"`；只有 `bearer` 前面紧挨着同一个引号（写法相同，实体不分大小写）时例外：这个引号是把 scheme 引起来的右引号，什么都不开，后面的词也不当 token，`missing "Bearer " prefix`、`scheme 'Bearer ' then key` 照原样显示；这时前面是连着的 bearer 词的话，和后面没有别的词一样，最后一个 bearer 词当成 token 盖掉。代价是引号里 scheme 前面还有别的字，或者左右引号写法不同时，右引号照样开 token，一直盖到下一个同样写法的引号，没有就盖到文字结尾：`expected "Authorization: Bearer " header` 显示成 `expected "Authorization: Bearer ***`，`missing &quot;Bearer " prefix` 显示成 `missing &quot;Bearer ***`，只会少显示。只看 White_Space：引号后面紧跟格式字符时照样按引号算。这条只改服务商文字的打码，不改发出的请求，`mappingVersion` 不升：请求体由 `*Wire.body(request)` 写出，不经过 `Redactor`。
      - **没有 message 字段的 JSON**：JSON 不是对象，或者对象里没有 message 字段时（HTTP 错误体和流内 error 事件都一样；OpenAI 适配器先把数组里的第一个对象当错误对象读，Gemini 的兼容层这样包），只能整段引用：其中每个字符串（成员名和值）解码后按上面同样的规则查，有一个不能显示就整段换成固定说明；否则每个字符串先在解码后的文字上打码，再整段写回，写回的整段只按本次密钥的精确形式再打码一次（`Redactor.exact`），兜底不在字符串里的内容（比如写成数字的本次密钥）；形状（`sk-…`、JWT、`Bearer`）只在解码后的每个字符串里匹配。不直接查写回的整段，是因为写回时字符串会重新转义，字段文字里字面的转义多了一层，只解一次认不出来。形状也不等写回以后才打码：写回时控制字符会变成转义（换行写成 `\n`、制表符写成 `\t`），转义的最后一个字符是字母，紧挨在后面的 `sk-…`、JWT 就失去了形状要求的词边界，所以先按解码后的每个字符串打码，再写回（`Bearer` 不要求词边界，见第 4 条）。宽松解码认得的 JSON 转义（`\n`、`\t`、`\b`、`\f`、`\r`、`\/`、反斜杠 u）紧挨着 `sk-…`、JWT 时，按第 3 条整段替换。两个成员名打码后相同时只留一个，只会少显示。`Bearer` 也不在写回的整段上再查：整段里 JSON 自己的引号会被当成 token 的引号，`{"a":"Bearer ","note":"x"}` 会把后面的字段当成 token 盖掉，`{"note":"Bearer "}` 连结尾都会盖掉；所以 `***` 后面紧跟的写回转义（`\"`、`\n`）照原样显示。两个适配器的 `whole()` 相同。
      - **已知缺口**：
        - 服务商写的文字按写出的样子查，再宽松解码一次查（按字段读出的、没有 message 的 JSON 里的字符串，都先经过 JSON 解码）；用更多层转义写出的密钥认不出来，比如重定向地址里用两层转义写出的 key。
        - 形状只认 ASCII 字母、数字、`-` 和 `_`。不是本次请求发的 `sk-` key 如果带了别的字符（比如 `/`），没有可解码的转义时原地打码，只盖到那个字符为止，后面的部分可见。服务商的 key（`sk-ant-api03-…`、`sk-proj-…`）只用这些字符；本次的 key 不论含什么字符，都按精确形式打码。
        - 其他反斜杠写法（`\a`、`\v`、`\0`、`\x1b` 这类 C、Python 的转义），或者 ASCII 字母、数字、`_` 紧挨在 `sk-…`、JWT 前面时，或者任何字母、数字（包括中文、带重音的字母）后面跟着组合附加符号、再紧挨着形状时，形状要求的词边界不成立，原样可见。中文、带重音的字母直接紧挨在前面时，词边界成立，照样打码。
        - `Bearer` 和 token 之间的间隔如果是用转义写的（`Bearer\u0020…`、`Bearer\u200b…`、`Bearer\t…`），原文上认不出这个 token。`Redactor.quote` 引用的文字按第 3 条和先解码再打码的结果比，多露出东西就整段换成固定说明；用两层以上转义写的间隔解一次也认不出，token 照原样可见。一层转义就会出现这种写法：错误体超过读取上限（64 KiB）被截断以后不是合法的 JSON，解析失败，整段按原文引用（Python 的 `json.dumps` 默认把 U+00A0、U+200B 写成反斜杠 u，Go 的 `encoding/json` 默认把 `&` 写成反斜杠 u；控制字符在任何 JSON 里都写成转义）。按原文引用的 JSON 里，JSON 自己的引号也会被当成 Bearer 规则里的引号，两个方向都有：当成 token 的引号时只会少显示，截断的 `{"error":{"a":"Bearer ","note":"x"…` 显示成 `{"error":{"a":"Bearer ***"note":"x"…`；当成把 scheme 引起来的左引号时会露出 token：message 是 `Bearer " x" rejected` 时，截断的 `{"error":{"message":"Bearer \" x\" rejected"…` 里，`Bearer` 前面是 JSON 字符串的开引号，后面的 `\"` 去掉反斜杠以后和它写法相同，于是算把 scheme 引起来的右引号，什么都不开，`x` 照原样可见。先解码再打码的结果也不盖它（解码以后 `Bearer` 前面还是那个引号），第 3 条的比较拦不住；没截断、能解析时按字段读出，显示成 `Bearer ***" rejected`。`Bearer` 前面紧挨着字面写出的转义（`\nBearer`）不算缺口：`Bearer` 不要求词边界，token 照样打码，见第 4 条。
        - `Bearer` 和 token 之间没有间隔时不认 token：`Bearer"x"`、`Bearer:x`、`Bearer=x` 照原样可见；重定向地址里 URL 编码的 `Bearer%20x`、`Bearer+x`，HTML 里的 `Bearer&nbsp;x` 也一样。
        - `bearer` 前面紧挨着同一个引号时，后面紧跟 White_Space 的引号不开 token：`use "Bearer " x"`、`'Bearer '<NBSP>x'` 里的 `x` 照原样可见。
        - 连着几个同样写法的引号后面紧跟 White_Space 时按词的规则走，后面的 token 照原样可见：`Bearer "" x`、`Bearer '' x` 什么都不盖（直接写的引号结束一个词，词是空的）；`Bearer &quot;&quot; x` 只把第一个 `&quot` 当成 token 盖掉，显示成 `Bearer ***;&quot; x`。
        - 带引号的 token 里面有转义的引号（`Bearer "ab\"cd"`），或者 CSV 字段里 token 中间有双写的引号时，token 在那个引号处结束，后半段照原样可见。
        - token 前面紧挨着任何不是引号的实体时，token 可见：实体要到自己的 `;` 才结束一个词，`Bearer &lt;x&gt;` 只把 `&lt` 当成 token 盖掉，显示成 `Bearer ***;x&gt;`；`&#96;`、两层转义的 `&amp;quot;`、`&ldquo;` 也一样。
        - token 里面有实体时，实体的 `;` 结束 token，后半段照原样可见：`<p>Bearer ab&#x2F;cd</p>` 显示成 `<p>Bearer ***;cd</p>`，`&#43;`、`&#x3D;`、`&amp;` 也一样。HTML 错误页里 base64 写的 token 会这样出现：mustache.js 默认把 `/`、`=` 写成 `&#x2F;`、`&#x3D;`，Handlebars 把 `=` 写成 `&#x3D;`，Go 的 html/template 把 `+` 写成 `&#43;`。本次请求的密钥写成实体时也不按精确形式认（精确形式只有原样和 JSON 标准转义两种）。`sk-` key 和 JWT 不含这些字符。
        - token 写在另一个成员或数组元素里时（字符串或数字）不认：没有 message 字段的 JSON 里每个字符串单独打码，写回的整段只按本次密钥的精确形式再打码，`["Bearer ",73019428]`、`{"scheme":"Bearer","token":"x"}`、`["Bearer ","x"]` 里的 token 照原样可见。
        - 引号里写的 bearer 词不算连着的 bearer 词：`Bearer "Bearer" x` 把引号里的 `Bearer` 当成 token，盖到右引号为止，显示成 `Bearer ***" x`，后面的 `x` 照原样可见。带引号的 token 不论里面是什么都整个盖掉，不再按词拆开看。
        - `bearer` 只认 ASCII 字母（大小写都认）。看上去像它、其实是别的字符的写法，后面的 token 照原样显示：全角的 `Ｂｅａｒｅｒ x`，词里夹着格式字符的 `Be<ZWSP>arer x`。字段值里字面写着反斜杠 u 的间隔（`Bearer\u200b…`）见上面"间隔如果是用转义写的"那条；带引号的 token 里带反斜杠的引号（`Bearer "ab\"cd"`）见上面"带引号的 token 里面有转义的引号"那条。
        - 错误体在读取上限（64 KiB）处截断时，如果截断点正好落在用非标准转义（反斜杠 u、`\/` 等）写出的本次密钥里，读取时的精确打码和 openEnd 都认不出这半截（openEnd 只认精确形式和原样写出的形状），解码以后只剩 key 的前一段，`Redactor.quote` 也认不出。
          - 触发条件：服务商用非标准的转义回显请求里的 key，回显又恰好跨在读取上限上；错误页还要以将近 64 KiB 的空白开头，截断处才会落在错误说明的前 500 个字符里，用户才看得到。
          - 范围（在 Anthropic 适配器上实测）：服务商格式的 key（`sk-ant-api03-…`）
            前面是空白或标点时，只会留下公开前缀（`sk-ant-api` 这一段），
            其余截断点解码以后认得出形状，整段替换；前面紧挨着字母或数字时，形状要求的词边界不成立，
            会留下 key 的大部分；不是 `sk-` 形状的 key（比如网关的 key）会留下片段，
            转义写在最后一个字符上时，除了最后一个字符都可见；含 `/` 的 key 用 `\/` 写出时，和不是
            `sk-` 形状的 key 那一档相同（在两个适配器上实测）。
          - 代价是错误说明里出现 key 的一段。要补，得让 openEnd 认带转义的前缀。两个适配器的读取是同一个做法，这条两边都适用。
    - **传输异常只写类型**：OkHttp 的 `IOException` 的 message 会引用服务端的原始字节（读不懂的状态行、分块长度行、连接复用时被当成状态行的多余字节；读不完的头部行和读断的行按十六进制写出），所以 `Network` 的说明按异常类型给固定文字加类名，cause 只保留类名和堆栈，不带 message。Anthropic 适配器的固定文字分超时、连不上、主机名解析失败、TLS 失败、违反 HTTP 协议、连接提前结束、连接失败，还写出所处阶段（发请求、读回复、读错误体），cause 换成替身（`Unquoted.io`、`Unquoted.bare`）。会引用回复内容的三种情况都有本机原始 socket 的测试（OpenAI 的两种协议，加上"测试并保存"的结果）：分块长度写短，下一行被当成块长度引用；`Content-Length` 写少、连接被复用，多出的行被当成下一个状态行引用；body 截在行中间，读到的内容按十六进制写进 `EOFException`。
  - **服务端写的元数据**（`providerMetadata`）：打码会改动的字段整项省略，不写半截打码的值；字段里的成员名也算，数字和布尔值也算（`123456`、`true` 这样的密钥同样命中），打码会改动其中任何一个，整个字段同样省略。值按到达出口的写法比较：按 JSON 里写出的样子比较一次，数字再按序列化以后的样子比较一次，因为写进日志、`ChatResponse` 的 JSON 和由日志重建的请求的是后者（`1.23456e5` 会变成 `123456.0`）。
  - **Anthropic 适配器的做法**（`core.model.anthropic.EchoGuard`，拒绝用固定文字 `CredentialEcho.DETAIL`）：
    - 模型产生的内容包括正文、工具调用（id、名字、参数）、thinking 的文字和 `signature`、redacted_thinking、compaction，以及 `server_tool_use` 和其他不认识的块。
    - Anthropic 适配器比最低要求更严：降级前被放弃的尝试里的块也照样检查，整条拒绝的规则不变。这些块不进最终回复、不回传；其中 thinking 和工具调用已经作为 delta 显示过，`server_tool_use` 和其他不认识的块的参数到达不了任何出口，按出口原则可以不查，这里也查。两者不冲突：出口原则是最低要求，多查的部分只会让回复更早失败，不会放过该拒绝的内容。
    - 每个块的起始对象和每个 delta，成员名和值都查（`type` 除外）：thinking、redacted_thinking、compaction 原样保留整个起始对象，不认识的成员也会进最终回复、被回传。值里的嵌套部分，每个键和每个非 null 的值都查，数字和布尔值也算；数字和元数据一样，按写出的样子和序列化以后的样子各查一次。序列化写不回去的数字（`1e400` 超出 double 范围，日志的编码器也会拒绝）让整条回复按 `BadResponse` 失败，用固定文字，不引用值；出现在块里或元数据里都一样。调用参数按文字进日志，请求里的数字照写出的样子发出，没有另一种写法要查。整块下发的内容（比如 `tool_use.input`）在起始块就查，早于任何 delta。
    - 调用参数：每个块的 `input_json_delta` 文本都累积起来，在块结束时整段再查一遍，工具调用、`server_tool_use` 和其他不认识的块都算，后来被降级丢弃的块也算。原样查一次，宽松解码以后再查一次（`JsonEscapes.lenientDecode`：从左到右还原 `\uXXXX`（包括代理对）、`\/`、`\"`、`\\`、`\n`、`\t`、`\r`、`\b`、`\f`，不认识的序列、不完整的 `\u`、落单的代理原样保留；解码结果只用来匹配）。参数被截断（`max_tokens`）或者不是合法 JSON 时，下一步照样会按 JSON 解码，所以 `\/`、`\u0073` 这类转义也藏不住密钥。
    - 异常结束：流在块结束之前就失败（断开、error 事件、解析失败）时，先对已经累积、还没查过的参数做同样的检查，查到密钥就按上面的固定文字拒绝，不报原来的 `Network` 或 `BadResponse`。日志不受影响（中断前缀只记文字 delta），这一条是为了让 UI 撤回已经显示的参数增量。
    - 增量边发边查（上面"预览 delta 不推迟发布"）：每个块的每个字符串字段保留一个"最长形式减 1"的尾部窗口，凑出密钥的那一片不发出，之前的片段照常即时发出。
    - 已知缺口：
      - 窗口按"块 + 字段"分开。如果一个密钥被拆在两个字段里（比如 thinking 文字一半、signature 一半），或者拆在两个块里，就检测不到。只有每一半都另外凑成某个密钥时，才会被拦下。
      - usage 的计数读成有类型的整数（`Usage`），不和密钥比较：纯数字的 key 作为计数出现时，会进 `Usage` 和日志。真实的 key 不会是纯数字。
      - key 是短的纯数字时，含计数、块编号的元数据字段（`usage.iterations`、`context_management` 等）会经常整项省略：数字也按子串匹配，key 是 `1` 时，任何含数字 1 的计数都会命中。
      - 正文不做宽松解码：text、thinking 这类字面文字，下游不会把它们当 JSON 解码，字面的反斜杠写法不是密钥。所以正文里用转义、空格、编码等方式改写过的密钥不检测。检测只认三种形式：原样的，标准 JSON 转义的，以及调用参数宽松解码以后的。
- **流式增量**：`Delta.Text` 依次拼起来一定是最终正文的前缀；推理和工具调用的预览不作保证，服务端降级时可能不出现在最终回复里，界面以最终的 `ChatResponse` 为准重新渲染。
- **读的时候已被取消**（Anthropic Messages、Chat Completions、Responses 三条读路径相同）：每次读返回以后，先查调用方是否已被取消，再解析这次读到的行；读到 body 末尾时也是先查，再解析末尾补齐的最后一条事件或整份 JSON。读可能在调用方挂起之前就已做完，这时 `withContext` 直接交回结果、不查取消，所以要自己查。回复读完、判定之前再查一次。已被取消就以取消调用方时用的那个异常结束，不再解析，也不判定这份回复：截断的流不报 `Network`，畸形的最后一条事件或整份 JSON 不报 `BadResponse`。没被取消时分类照旧：截断报 `Network`，畸形报 `BadResponse`。
- **流的长度上限**（两个适配器相同；配置是 `ReplyLimits` 和 `AnthropicReplyLimits`，随适配器的构造函数传入，构造时校验）。默认值怎么定的、超限时为什么丢弃已流出的片段、为什么照常重试，见 ADR `2026-11-23-model-reply-limits`；这里只写行为：
  - 单行 `maxLineBytes` 默认 16 MiB，不含行尾（LF、CR、CRLF），取值 64 KiB 到 `Int.MAX_VALUE`：下限是正常回复里的长事件（Responses 的 `response.completed` 带着整份 response，是一整行 `data:`；忽略 `stream:true` 的端点回的整份紧凑 JSON 也是一整行），上限是一行要能读成一个字符串。整条 `maxReplyBytes` 默认 32 MiB，不小于单行上限。恰好等于上限的行和 body 都能过。一个事件的多个 `data:` 行拼成一个事件，共用整条上限，没有单独的单事件上限：一个事件最大可以接近整条上限。
  - 单行：找到的每一行都查；还没读到行尾的那一截也查，所以永不结束的一行在读过上限的那次读取就失败，不会读到 body 结束；body 结束时没有行尾的最后一行一样。整条：每次读取以后查已经收到的 body 字节数，第一次读行之前就已经读进缓冲的字节也算。
  - 越过上限时先交出上限以内的部分，再失败：越过哪个上限，那一行前面的行都先交出去（行尾在第 `maxReplyBytes` 字节以内的行才算在整条上限以内），下一次读行才报超限；整条上限以外的字节不交出、不解析。所以上限以内结束的事件照常派发，其中的调用参数照常先做凭据回显检查，查到回显就按回显拒绝，不报超限；终止事件在上限以内结束的回复照常完成，后面的字节不论是和它一起到的还是后来才到都不解析。两个上限都越过时，单行在整条上限以内就越过了单行上限的，报单行超限，否则报整条超限。交出什么、报哪种错只看字节，不看 body 被分成几次读到。越过上限的那次读返回时调用方已经取消的，按上面"读的时候已被取消"以取消结束：这次读交出的行不解析，这次读就失败的也不报超限。
  - 超出时报 `BadResponse`，固定文字只写上限的数值（"a line of the reply is longer than N bytes"、"the reply is longer than N bytes"），不引用回复的内容，并设上 `discardsStreamed`：这次 attempt 已经流出的片段不写成 interrupted 的 `assistant/message`，不进模型视图，显示过片段的界面按上面 `discardsStreamed` 一条撤回。
  - `BAD_RESPONSE` 照默认可以重试。下载量按最坏 (1+5)×32 MiB 估算，这是估算不是保证：上限数的是 App 读到的 body 字节（解压、去掉 chunked 分块以后），越过上限的那次读取最多多读进一段（OkHttp 一次最多 8 KiB）；超限时先取消调用再关闭响应，所以关闭时 OkHttp 不再为了复用连接去读剩下的 body（HTTP/1.1 下它最多读 100 ms），超限时还在读的 HTTP/1.1 响应，它的连接移出连接池、不留作复用；定长的 body 恰好在越过上限的那次读里读完的，OkHttp 读完时可能已经把连接还回池里，这条连接照常可以复用，这份回复照旧报超限；正常读完的回复照常把连接交还连接池（留不留看下文"连接复用"）。网络上实际收到的字节和 App 数的不一样：gzip 压缩的回复更少；chunked 分块、TLS 和 HTTP/2 的帧开销会多一点，取消之前已经进了 socket 缓冲区、被 gzip 预读的字节也会多一点。"测试并保存"把超限报成 `BAD_RESPONSE`，不说成"回显了 key"：只有回显的固定文字才算 `CREDENTIAL_ECHOED`；越过的是哪个上限、它有多大，由 `ProbeResult.Failed.pastLimit` 给出（按同一段固定文字认出），界面据此说明，不解析文字（§4.1）。
  - 默认值是估算，没有实测：正常情况下最长的一行是 `response.completed` 或者忽略 `stream:true` 的端点回的整份紧凑 JSON，估计在几 MB 以内；64k 个输出 token 按每个事件只带一个 token 算，整条约 7–15 MB。上限不再放宽是因为 Android 上的内存：正文按每字符 2 字节累积，扩容时新旧数组同时存在，UI 还有一份预览，峰值约为上限的 4–6 倍。
  - 时间是线性的：继续读入时找行尾是增量的，每个字节只看一次，服务端按单字节分片发送也一样；越过上限被拒的那一行，交出它前面的行以后，报错的那次读行会从头再找一遍它的行尾，所以这一行最多看两次，整体仍是线性。
  - 错误体（64 KiB）和模型列表有各自的读取上限，不受这两项影响。
- blob 按会话存放：每个会话建一个 ChatModel，或者用会话感知的 `BlobSource`，组装时决定。

**线路快照**（`core.model.WireProfile`，随 `ChatRequest.wire` 传给适配器，冻结在 `request/header` 和 `side/request` 里）：

```kotlin
data class WireProfile(
    val mappingVersion: Int,                    // 适配器映射规则的版本：同样的输入会发出不同字节时就升
    val credential: CredentialKind,             // API_KEY / CHATGPT_PLAN / NONE，只记种类，不记密钥引用的解析值
    val headers: Map<String, String> = emptyMap(),        // 非秘密的额外 header，名字不能像凭据
    val images: ImageMode = ImageMode.INLINE,             // INLINE 原图 / PLACEHOLDER 换成固定的占位文字（没有 vision）
    val reasoningField: String? = null, val echoReasoning: Boolean = false,   // Chat Completions 的推理字段与回传
    val reasoningEffort: WireSetting? = null,   // 推理档位映射后的字段和值（如 reasoning.effort = high）；null = 不发
    val maxTokensField: String? = null,         // max_tokens / max_completion_tokens / max_output_tokens；null = 不发上限
    val disableParallelToolCalls: Boolean = false,      // true：Chat/Responses 发 parallel_tool_calls:false，Anthropic 发 disable_parallel_tool_use:true；false 两者都不发
    val streamOptions: Boolean = false,
    val includeEncryptedReasoning: Boolean = false,       // Responses：include: ["reasoning.encrypted_content"]
    val recoverLeakedToolCalls: Boolean = false,          // 把漏成正文的工具调用还原（§3.1）
    val options: Map<String, String> = emptyMap(),        // 还没有专门字段的其他设置，小写名字，不放秘密
)
```

- **适配器只从 `request.wire` 读这些项**，不读实时的 `ProviderProfile` 或 `ModelCapabilities`：它们在任务中途可能被改。profile 只提供 endpoint 和凭据引用。
- 适配器在发送前拒绝两种请求（`InvalidRequest`）：`credential` 的种类和 profile 不一致；`mappingVersion` 不是它给这种凭据实现的版本。
- **线路快照的唯一生成入口是 `ChatModel.prepare(reasoning): RequestSettings(reasoning, wire)`**（`core.model`）：
  ```kotlin
  interface ChatModel {
      val info: ModelInfo
      fun prepare(reasoning: ReasoningLevel?): RequestSettings   // 纯函数，不抛；同一实例对同一档位结果相等，集合是副本
      suspend fun complete(request: ChatRequest, onDelta: (Delta) -> Unit = {}): ChatResponse
  }
  data class RequestSettings(val reasoning: ReasoningLevel?, val wire: WireProfile)
  ```
  - 适配器实现它：按 `clampTo` 把档位钳制到 `info.capabilities.reasoningLevels`，再按自己
    `mappingVersion` 的规则映射成 `reasoningEffort` 等线路项。钳制和映射在同一步完成，
    调用方不自己算。`ProviderProfile.wire(mappingVersion)` 是给适配器用的辅助函数，填来自 profile
    的部分（凭据种类、headers 副本、推理字段与回传）。
  - 调用方：主循环写 `request/header` 前调用，能力包写 `side/request` 前调用；两者把 `reasoning`
    放进 `ChatRequest.reasoning`，把 `wire` 放进 `ChatRequest.wire`，并原样记进日志。
    **回放不调用 `prepare`**，两项都从日志取。
  - `ModelRouter` 把任务绑定到模型时，把 profile、能力和映射版本冻结进 ChatModel 实例，所以任务中途改设置不会改变 `prepare` 的结果。
  - 适配器测试继承 core 测试源里的 `ChatModelContract`（稳定性、钳制、`prepare` 的结果能被 `complete` 接受、外来 `mappingVersion` 或凭据种类在发送前被拒；`complete` 不改动已经给出的 settings（包括发出去的那份，原地修改也算）和之后 `prepare` 给出的 settings）。被测模型必须声明档位的真子集（不能是全部档位，也不能是 null），让某个档位真的被钳制，否则"先钳制再映射"查不出来，契约直接失败；真实模型档位未知时，测试里用声明了真子集的能力构造适配器。`ChatModelContractStrengthTest` 用带缺陷的 fake 证明这些检查会失败。
- 回放时，同一个 `mappingVersion` 的规则加上日志里的请求，必须逐字节重建当时发出的请求。
- OpenAI 适配器的 `mappingVersion` 按凭据定：API Key 和无凭据是 1（`OPENAI_MAPPING_VERSION`），ChatGPT 套餐是 2（`PLAN_MAPPING_VERSION`，工具放进 namespace，见 §3.2）。版本在 `prepare` 时冻结进快照，日志里的快照按它记下的版本原样重发；套餐的版本 1 快照仍能读出，但不再发送，报固定说明的 `InvalidRequest(param = "wire.mappingVersion")`，让用户开新任务（版本 1 发的是套餐不执行的顶层工具）。`options` 只有 Chat 的 `leaked_call_formats`：开启还原的格式，按枚举顺序、逗号分隔，必须和 `recoverLeakedToolCalls` 一致，也必须是这条线路允许的格式。本协议不用的项必须是默认值：Chat 的 `includeEncryptedReasoning`，Responses 的 `reasoningField`、`streamOptions`、`recoverLeakedToolCalls`。档位映射：Responses 和 OpenRouter 风格发 `reasoning.effort`，其余 Chat 发顶层 `reasoning_effort`，不发档位的线路为 `null`。不满足这些规则的快照在发送前报 `InvalidRequest(param = "wire.…")`，不发请求。

---

## 3. 各协议要点

### 3.1 Chat Completions 兼容（DeepSeek、通义、Kimi、GLM、豆包、硅基流动、OpenRouter、Ollama、LM Studio …）

- **工具调用**：`tools[].function` + `tool_choice:"auto"`。主循环每轮只执行一个调用，所以服务商支持时适配器在 `prepare` 里设 `wire.disableParallelToolCalls = true`，线路上发 `parallel_tool_calls:false`。如果模型仍然返回多个调用，第一个之外的每个都要配一条结果"已跳过：每步只执行一个动作"，否则下一次请求会被拒。调用的 `arguments` 不是字符串时不静默改写（Chat 和 Responses 相同）：缺省或 `null` 记成 `{}`；对象原样序列化（有的网关发对象）；数字、布尔、数组按原始 JSON 文本保留为 argsJson，交给工具层的边界校验给模型反馈"参数无效"。这些参数和字符串参数一样经过回显检查。
- **流式**：`stream:true` + `stream_options.include_usage`；要兼容某些网关返回 `usage:null` 的情况。
- **连接复用**（两个适配器的 HTTP 客户端，规则相同：OpenAI 适配器的 `HttpTimeouts.idleConnectionKeepAlive`，Responses 也用它；Anthropic 适配器的 `AnthropicTimeouts.idleConnectionKeepAlive`）：默认不复用空闲连接，每个 attempt 新建连接（默认 `Duration.ZERO`，加载时校验，范围 0 到 5 分钟）。原因：服务端可以不打招呼（不带 `Connection: close`）关掉空闲的 keep-alive 连接，而 OkHttp 只对空闲满 10 秒的连接做健康检查；连接失败重试又是关着的（保住"一个 attempt 只发一个请求"），所以复用一条已经被关掉的连接，这次请求一定失败（`Network`），白白占掉 `requestError` 的一次重试和一段退避。常见的本地服务（uvicorn、Node http、cpp-httplib）空闲超时在 5 秒左右，正好落在两步之间的间隔里。多一次 TCP/TLS 握手，和模型的延迟比可以忽略。**什么时候可以调大**：已经知道服务端的空闲超时比这个值长时（比如自己部署、配置可查的服务）。**调大以后仍然会碰到**：服务端的超时比这个值短，或者服务端在超时之前因为别的原因（重启、负载均衡切换）关掉连接时，下一次请求照样失败一次；这个剩下的竞争窗口交给 `requestError` 重试，不打开 OkHttp 的连接失败重试。
- **结束原因**（`finish_reason` → `stopReason`）：`length` / `max_tokens` → `MAX_TOKENS`；`content_filter`、`sensitive` 和 `refusal` 报 `Refusal`，带不带调用都一样。正常结束（`stop`、`end_turn`、`eos`、`tool_calls`、`function_call` 或没有原因）时，带调用就是 `TOOL_USE`（Ollama 带调用时也报 `stop`），不带调用就是 `END_TURN`（`tool_calls` / `function_call` 不带调用是 `OTHER`）。不认识的值一律 `OTHER`，带着的调用不执行。
- **推理内容**：字段名和"要不要回传"各家不同（`reasoning_content` 等）。在 `ProviderProfile.reasoningField` 和 `ProviderProfile.echoReasoning` 里按服务商配置，由能力探测确认；**探测不了的标"未验证"**。写请求头时这两项冻结进 `wire`（§2"线路快照"）。
- **工具调用漏成文字**：有的模型会把工具调用写成正文里的标记（DeepSeek DSML、`<tool_call>` 等），
  参考 Mika 的 `LeakedToolMarkup`。还原**默认关闭，所有预设（包括 DeepSeek、通义、Ollama）
  都不打开**：还原出来的调用没走服务商的工具通道，而 PolicyEngine
  现在还不能对还原出来的调用要求用户确认。以后作为用户显式开启的兼容选项提供。预设的
  `leakedCallFormats` 记下这条线路有证据会漏出的格式（DeepSeek 是 DSML，通义和 Ollama 是
  `<tool_call>`）。`ChatQuirks.recoverLeakedCalls` 只能开启这条线路允许的格式（
  `WireOptions.allowedLeakedCalls`）：预设线路的预设按 `WireOptions.defaultsFor`
  的方式解析（指向官方 host 的自定义 profile 也算这个预设），允许的就是预设的 `leakedCallFormats`，
  线路自己不能再声明；自定义线路默认什么都不允许，必须在 `ChatQuirks.leakedCallFormats`
  里显式声明实际会用到的格式，开启的格式必须是声明的子集。创建模型和开始"测试并保存"时校验，
  不满足就抛 `IllegalArgumentException`，不发请求。设置界面的开关只能列出这条线路允许的格式。
  开启后，下面几条都满足才还原，否则正文原样保留：
  - 本次请求声明了工具，原生 `tool_calls` 里没有调用；
  - 整段正文去掉空白以后，只由某一种已开启格式的完整调用块组成（标记里的空白只认 ASCII 的六个，所有平台相同：标记里夹着别的空白就不是调用块，正文原样保留）：DSML 是 `function_calls` 外层里的闭合 invoke；`<tool_call>` 要有 `name` 和对象形式的参数，而且调用外壳的键集合只能是 `{name, arguments}` 或 `{name, parameters}`，多出任何别的键（比如 `note`），或者两种参数键同时出现，都保留正文。这条只管外壳，不管参数对象里有哪些键，也不读参数里的自然语言去猜要不要执行；
  - 前后有任何说明、引用、示例前缀或"不要执行"之类的话，都不还原；两种格式混在一起也不还原；
  - 每个名字都在 `request.tools` 里，全有或全无。

  判断不了就保留正文。还原出的调用 ID 记在 `providerMetadata.recovered_tool_calls` 里（会进日志）；"测试并保存"时，试调用如果是从正文还原的，算失败。
- **缓存**：靠服务端隐式前缀缓存，所以历史要尽量只追加；命中情况从 usage 里读。
- **实现约定**（`core.model.openai`）：
  - `ToolResult.isError` 在 OpenAI 两种协议里都没有对应字段，失败只靠结果文字说明。
  - `tool` 消息只能带文字：连续的若干条 TOOL 消息算一组（回答同一轮调用的结果可能分在几条消息里），组里所有结果的图片在这一组 `tool` 消息全部结束之后用一条 user 消息补上（每个结果以 "Images from tool call <id>:" 开头），中间不插别的消息；只有图片的结果，`tool` 消息写占位文字。不支持看图的模型，图片一律换成固定占位文字，保证前缀稳定。
  - 线路选项（`WireOptions`）是创建模型时传入的固定输入，适配器运行时不协商、没有可变状态：一次 `complete()` 只发一个请求，同一个模型对同一请求发出的线路总是一样，所有重试都归 `requestError`。
  - 可选字段 `parallel_tool_calls`、`stream_options` 发不发（`WireOptions.chat`），只在"测试并保存"时协商：试调用被服务商以 HTTP 400 或 422 拒绝，并且结构化的 `error.param` 点名该字段（没有 `param` 时看服务商的消息有没有点名）时，去掉它再试一次，每个字段最多一次。别的状态码、流里的错误事件和适配器自己写的文字都不算拒绝：3xx 的 detail 里虽然有目标地址（可能带着字段名），试调用照样直接失败。试调用通过时用的选项写进 `ProbeResult.Passed.wire`，由 app 跟 profile 一起保存，创建模型时传入；`OpenAiAdapters.model(...)` 的 `wire` 参数没有默认值，没探测过的线路要显式传 `WireOptions.defaultsFor(profile)`，这样保存的协商结果不会因为漏传而被默认值替掉。运行时再遇到这类 400，就是不可重试的 `InvalidRequest(param)`，UI 可以据 `param` 提示重新测试。
  - 漏成文字的工具调用，ID 由适配器生成。打开还原时，正文还是空白或者以 `<` 开头的期间，流式预览先扣住不发（它还可能整段都是调用，还原后正文为空）；一旦出现别的开头，正文只会原样保留，就全部放出。所以预览发出去的永远是最终文本的前缀，不管流在哪里断开。流结束时用 `DeltaLedger` 把预览漏掉的内容补发，保证增量拼起来和最终回复一致（文字、推理摘要、调用参数）。有的网关把调用名拆在几个片段里发，所以一个调用只有在它自己的参数开始以后，名字才算完整；调用按顺序公布（`ToolCallStarted`），前面的调用没公布，后面的就先等着，不会因为后一个调用开始传参数，就把前一个的半截名字发出去。Responses 的推理有摘要和原始推理文字两个通道，先出现的那个通道既用于增量也用于最终的摘要，两者不拼在一起。只有服务商的最终输出和它自己发的增量矛盾时才会不一致：增量收不回来，以最终回复为准，`providerMetadata.preview_diverged` 记下不一致的通道（`text`、`reasoning`、`calls`、`args`；已公布的调用按公布顺序必须正好是最终调用序列的开头，消失、换了名字或者顺序不一致都算 `calls`，只在后面新增调用不算），UI 应该用最终回复替换预览。
  - 发送前校验对话：每个工具调用都必须有结果，不能有孤立的结果；服务端上下文编辑只支持 Anthropic。不满足时直接报 `InvalidRequest`，不发请求。
  - 预设的已知差异写在 `ProviderPresets` 里，每条注明 VERIFIED / DOCUMENTED / UNVERIFIED。没有预设的 profile 用默认线路选项；指向某个预设官方地址的自定义 profile 用该预设的选项（`WireOptions.defaultsFor`）。
  - 输出上限的字段名是线路选项 `ChatQuirks.maxTokensField`：官方 OpenAI 用 `max_completion_tokens`（`max_tokens` 已弃用），兼容网关默认 `max_tokens`。

### 3.2 OpenAI Responses

- **请求结构**：`instructions`（系统提示词）+ `input[]`。input 的条目类型有 message、`function_call`、`function_call_output`、`reasoning`。对话里的 system 角色一律改成 developer 消息。
- **无状态**：`store:false`，**不用 `previous_response_id`**，每次都发完整的 input。
- **推理**：`include:["reasoning.encrypted_content"]`，把返回的加密推理条目原样保存，下一次请求原样回传（Mika 的做法）。用户选了档位才发 `reasoning.effort`。
  - 只回传同一 provider、同一 model 产生的加密推理（`RESPONSES_ENCRYPTED`，带 `encrypted_content`）：别的 model 能不能读旧 model 的加密推理没有保证，所以同一 provider 换了 model 以后，旧 model 的推理条目不发，别的 provider 的也不发（`Part.Reasoning` 的契约把这条规则交给适配器）。Chat Completions 的推理字段按同样的规则回传（§3.1"推理内容"，还要 `echoReasoning`）。
- **ChatGPT 套餐模式的硬性约束**（官方文档 *Preview limitations*，2026-11-21 核对，以官方为准）：

| 类别 | 要求 |
|---|---|
| 必须发 | `store:false`、`stream:true` |
| 不能发 | `max_output_tokens`、`max_tool_calls`、`temperature`、`top_p`、`top_logprobs`、`truncation`、`metadata`、`user`、`safety_identifier`、`moderation`、`multi_agent`、`prompt`、`prompt_cache_retention`、`background`、`conversation`、`previous_response_id`（适配器只留白名单里的字段） |
| 消息 | input 里不能有 system 角色的条目 |
| 工具 | function / custom 工具要放进 namespace（或用 `additional_tools` 输入条目）；不支持图片生成、文件检索、Code Interpreter、托管 MCP、`tool_search`、原生 computer use；顶层 `tools` 里不能有 `programmatic_tool_calling` |
| 输入 | 模型支持时文字、图片、文件都可以；不能用音频/视频输入、Files 上传接口和转录（transcription）接口 |
| 流 | 必须把流读到 `response.completed`；用量错误可能在流开始以后以 `response.failed` 出现 |

  适配器在套餐模式下**校验并剔除**不允许的字段；单测里要有"会被拒绝的反例"。

- **实现约定**：
  - 发不发 `include`（`WireOptions.responses`）也只在"测试并保存"时协商：只认结构化的 `error.param == "include"`（这个词太常见，不看消息；`input[n].encrypted_content` 之类的错误不算）。运行时拒绝 `include` 的 400 是 `InvalidRequest(param = "include")`，和其他 400 一样交给上层。
  - 套餐模式遇到 401，先按下一条分类：归为 `Auth`、分类时用的那个码又不是授权上下文类（`chatpass_v2_scope_not_authorized`、`chatpass_v2_invalid_authorization_context`，同一个授权换了令牌也改变不了）时，把被拒绝的令牌作为 `rejected` 交回 `CredentialResolver`，拿到新令牌后重发一次；重发的失败照分类报。用 `CredentialResolver.refused` 告诉 resolver 最后发出的那个令牌彻底被拒（每个请求只告诉一次，下一次请求它先续租），只有两种情形：
    - 重发又得到一个照上面的条件该续租的 401：报这次的 `Auth`，带诊断，不报 `SignInExpired`；
    - 续租没有交回可以发的新令牌：交回 `null`、空串、带空白/控制字符/非 ASCII 的值（要改写才能发），或者就是被拒的那个值。这时不再发请求，报带第一次 401 诊断的 `SignInExpired`；交回的值本身不传给 `refused`。

    续租时 resolver 自己抛出的 `ModelError` 原样结束请求，没有诊断时补上第一次 401 的诊断，不调 `refused`。第一次 401、授权上下文类的码、网络、5xx、429 和 API Key 也都不调。401 分类成别的（额度、套餐不可用等）直接报。`SignInExpired` 只来自令牌一侧：resolver 报的，resolver 对套餐什么也没给（`null`，一个请求都不发），或者令牌要改写才能发。列模型和推理相同。
  - 套餐模式的错误分类不读短语（官方 *Errors and recovery*：`detail` 和 message 是诊断文字，不是机器码）。重定向排在最前，不管体里写什么，照旧不跟随；然后按已知的 `error.code`，只认确切的码（不分大小写），不看 `type`、码的前缀，也不认别家服务商的数字码；没有认识的码就只看状态：400 → `InvalidRequest(param)`，401 → `Auth`，403 → `PlanNotEligible`，404 → `InvalidRequest("model")`，429 → `RateLimited`，503、529 → `Overloaded`，其他 5xx → `Server`；其余状态取它在通用映射里单看状态的含义（402 额度、408 网络、409 服务端、413 上下文，其他 4xx `InvalidRequest`）。等待时间只取响应头。流内错误同样不读短语：4xx、5xx 的数字码代替状态参与映射（不进诊断的 status），都没有就是 `Server`。模型列表的 404、405、501 也照这个映射，不算"没有列表"。
  - 套餐模式的错误都带 `ModelError.diagnostic`（`ErrorDiagnostic`）：真实的 HTTP 状态（流内错误为 `null`，流里的数字码不算状态；状态行里 HTTP 没定义的数（100–599 以外）也记 `null`，错误一律是 `BadResponse`，带了认识的码也不按码分类，码和 request id 照样进诊断；API Key 模式不变）、错误体的形状（`ERROR_OBJECT` / `DETAIL` / `OTHER` / `EMPTY`）、错误码和 `x-request-id`。码和 request id 只收 1–128 个 `[A-Za-z0-9._:-]`，本次发过的任何密钥脱敏时会改动它就丢掉；message 里不再带 request id。"测试并保存"的 `ProbeResult.Failed` 带同一个诊断。套餐错误不引用回复的文字：异常的 message、`ProbeResult.Failed` 和 `assistant/attempt` 的 message 只有分类加一句固定说明（比如 `plan not eligible: the reply's words are not kept for a ChatGPT plan; see the diagnostic`），回复里的 message、`detail` 和重定向的 `Location` 都不进去（官方把这些当诊断文字，里面可能有脱敏认不出的私密内容）；`param` 只在是标识符形状时保留，`InvalidRequest` 要用它；整串是 `include[数字]`（`include` 的下标，最多 9 位）时记成 `include`，"测试并保存"靠它去掉 `include` 再试，远端的串一个字符也不留。API Key 模式照旧引用服务商的原话，经 `Redactor.quote`。
  - 流的终态：只有带 response 对象的 `response.completed` 或 `response.incomplete` 才算流结束，在它们之前断流报 `Network`。流的终态事件和整段 JSON 回复走同一套终态校验，不过就报 `BadResponse`：终态事件必须带 response 对象；状态以事件名为准（整段 JSON 以 `status` 为准，必须是 `completed` / `incomplete`），`status` 出现时必须和事件名一致（`completed` 事件里是 `in_progress` 不行，缺省或 `null` 可以）；`output` 出现且不是 `null` 时，必须是数组，每个条目都是带字符串 `type` 的对象，形状不对不会被静默过滤。`incomplete` 先按原因分类：`max_output_tokens` → `MAX_TOKENS`，`content_filter` → `Refusal`，其他或缺原因 → `OTHER`；不管回复里有没有工具调用，都不会变成 `TOOL_USE` 或 `END_TURN`。套餐模式按官方要求只认 `response.completed`（上表"流"一行）：`incomplete` 里除了 `content_filter` 报 `Refusal`，其余都报 `BadResponse`。
  - 回复的内容按 `output_index` 排序：流里 `response.output_item.done` 收到的条目和最终 `response.output` 里的条目按位置合并，只在一边出现的条目也保留。同一位置有两个版本时：
    - 逐个字段以最终 output 为准，但 JSON `null` 不覆盖有值的字段（`null` 和缺省等同）；推理条目是整份不透明的回放数据，其余字段都保留。
    - 只比较有语义的字段，不一致报 `BadResponse`：类型；message 的每个 content 的 `type`、`text`、`refusal`；function_call 的 `call_id`、名字、参数（条目 `id` 不比较，流式阶段仍用它关联参数增量）；reasoning 的 `id` 和加密内容。
    - 所以流里是空 content、最终是拒答时报 `BadResponse`，拒答不会被空 content 静默抹掉；一边缺 content 时，以有的那边为准。
  - 带图片的 `function_call_output`，`output` 用 `input_text` / `input_image` 数组。
  - 套餐模式（映射版本 2）把所有工具放进一个 namespace：`tools` 只有一项 `{"type":"namespace","name":"phoneagent","description":…,"tools":[function…]}`，回传的 `function_call` 带 `"namespace":"phoneagent"`。发送前校验：顶层只能是带非空 description 和工具列表的 namespace，里面只能是 function，否则 `InvalidRequest("tools")`。回复一侧，流里的 `output_item.added`、`output_item.done`、最终 `output` 和整段 JSON 回复中的 `function_call`，`namespace` 只能缺省、`null` 或 `"phoneagent"`，别的值报 `BadResponse`；`added` 在显示调用之前就检查，合并以后、用到任何条目之前再整体查一次（没有 `type` 或 `type` 为 `null` 的 `done` 副本，合并以后才看得出是调用）。API Key 模式不发也不查 namespace。

### 3.3 Anthropic Messages

- **实现方式**：用 OkHttp 直接实现 Messages 线路格式（`core.model.anthropic`），**不引入官方 SDK**。提供 baseUrl 的服务商（Anthropic 兼容端点）通过 base URL 覆盖接入。
  - 依据是 M1 的 Android spike（ADR `2026-11-01-anthropic-adapter`）：SDK 3.3.0 能过 R8 和 API 30 检查，但让 APK 多出约 2.6 MiB、方法数多出约 1.6 万。它的重定向和自动重试都能关，但自带的 OkHttp 客户端挡不住 OkHttp 对 `503` 加 `Retry-After: 0` 的自动重发，满足不了"每次尝试只发一个请求"。
  - SDK 源码和 claude-api 文档只拿来核对字段名、beta 名和事件类型。
- **线路设置**：只从请求的 `wire` 快照读取，映射版本 1。
  - `options` 只认这八个名字：`anthropic.version`、`anthropic.auth`、`anthropic.thinking`、`anthropic.thinking_display`、`anthropic.prefix_mismatch`、`anthropic.fallbacks`、`anthropic.eager_input_streaming`、`anthropic.strict_tools`。
  - 未知名字、版本不符、凭据类型不符，都在发送前报 `InvalidRequest`。
  - beta 按需拼进 `anthropic-beta`。
  - 推荐设置：所有端点都开 adaptive thinking、`display:"summarized"` 和 `eager_input_streaming`；官方端点（`https://api.anthropic.com`）上再加 `drop_block`、服务端降级（只对有降级的模型）和服务端 compaction（只对预设认识的模型，见下面"服务端上下文管理"）。网关不发 Claude API 专有的 beta。
  - 官方端点只有一种判定（`AnthropicPresets.isOfficial`），生成快照和发送前的核对都用它：base URL 规范化以后正好是 `https://api.anthropic.com`，也就是 HTTPS、这个主机（大小写不限）、端口 443（写不写都行）、根路径，没有别的。别的端口（如 `:8443`）或带路径（如 `/proxy`）的地址都算另一个端点。
  - 快照由 `ChatModel.prepare(reasoning)` 生成（§2"线路快照"）：`AnthropicAdapters.model(profile, model, capabilities, blobs, settings)` 创建模型时就拿到用户保存的 `AnthropicSettings`（不给就用推荐设置），profile 的 headers 在这时复制一份冻结；`prepare` 先钳制档位再映射，同一档位总是得到相同的快照；`complete()` 不生成快照。
  - 端点、模型、设置三者的兼容性在创建模型时统一校验（`prepare` 按契约不抛异常），发送阶段不静默删掉记下的字段。不兼容就报 `InvalidRequest(param = "settings.serverFallback")`、`settings.prefixMismatch` 或 `settings.serverContext`。不兼容指三种情况：网关上开了 Claude API 专有的降级、`prefixMismatch` 或服务端上下文管理；没有服务端降级的模型（Haiku 5.5，以及预设不认识的模型）开了降级，Haiku 5.5 上 `fallbacks` 本身就是 400；预设不认识的模型开了服务端上下文管理。
  - 一份档案服务多个模型时，保存的设置先经 `AnthropicSettings.effectiveFor(profile, model)` 按模型算出有效设置，再创建模型，快照记下的就是实际发出的设置。
  - 发送前再核对一次端点：快照开着 `fallbacks` 或 `prefixMismatch`，而 `profile.baseUrl` 不是官方端点（任务进行中把 base URL 从官方端点改成了网关），就报不可重试的 `InvalidRequest(param = "wire.options")`，写明快照是为另一个端点生成的、需要重新生成；请求的 `contextEdits` 是 `ServerSide` 而端点不是官方端点，同样报 `InvalidRequest(param = "contextEdits")`。不静默删字段：发出的内容必须能从日志里的快照和请求头重建（AGENTS §3 第 1 条）。
  - App 每个任务都按当时保存的档案新建模型（`ModelAdapters`），所以端点改了以后开始的任务生成并记一份新快照（新的 `request/header`）；进行中的任务继续用开始时冻结的那份设置和快照（`RoleModels`），不会拿旧快照发到新端点。
  - 快照总是写 `disableParallelToolCalls = true`，写 `false` 的快照在发送前报 `InvalidRequest(param = "wire.disableParallelToolCalls")`；带工具时据此发 `tool_choice.disable_parallel_tool_use:true`（主循环每步只执行一个动作）。
- **服务端上下文管理**（§5）：`AnthropicSettings.serverContext`，类型是 `ContextEditPolicy.ServerSide`，`null` 表示不开。
  - 和降级、`prefixMismatch` 走同一套三关：推荐设置只在官方端点、预设认识的模型（
    `AnthropicPresets.hasServerContext`：Opus 5.5、Sonnet 5.5、Haiku 5.5，文档里这三个都支持 context
    editing 和按阈值的 compaction）上打开；`effectiveFor` 在别的端点和模型上关掉；`requireFits`
    遇到明确开了而端点或模型不支持的，在创建模型时报 `settings.serverContext`；发送前再核对端点。
    不做自由填写的 beta 清单。
  - `prepare` 把它作为 `RequestSettings.contextEdits` 给出（没开就是 `ClientSide`），调用方写进 `ChatRequest.contextEdits`，随 `request/header` 或 `side/request` 记进日志；它不进快照的 `options`。
  - 加载时校验：至少开一项；开了清理（`clear_tool_uses`）就必须设 `clearAtLeastTokens`（> 0），让每次清理都清掉一大块，而不是越过阈值以后每步清一点、每步都让缓存失效；compaction 的触发值不低于 50 000（Claude API 文档的下限，`ServerSide.MIN_COMPACT_ABOVE_TOKENS`）；两个阈值都要低于模型的上下文窗口（`capabilities.contextTokens`），在创建模型时校验。
    - 窗口的下限只有一处定义：`AnthropicSettings.smallestContextWindow()`，最高阈值加 1，没开服务端上下文管理时是 1。App 的表单（`CONTEXT_BELOW_COMPACTION`）、"测试并保存"和设置加载（`MAIN_CONTEXT_TOO_SMALL`，其他角色是 `CONTEXT_BELOW_SERVER_THRESHOLD`）都用它对推荐设置算出的值提前拦下：官方端点上预设认识的模型是 150 001。
  - 推荐值：只开 compaction，触发值 150 000（文档的默认值），带 `instructions`（`AnthropicSettings.COMPACTION_INSTRUCTIONS`）。`instructions` 会整个替换服务端默认的摘要提示，所以它要写明 GUI 任务接着做下去需要的状态：用户仍然有效的目标和约束（关键原话照引，撤回和改过的标出来，不全文照抄）、做过的步骤和结果（以屏幕为准；不能重做的对外动作，以及失败、被拒、结果不确定的动作单独标出）、当前的 App 和页面、还没了结的确认和用户的回答（确认写明针对的动作、对象、金额和条件）。它还给摘要划了边界：摘要里的确认不是新的授权，不能代替当时要求的确认、接管或拒绝；每件事标明来源（用户、屏幕或工具、运行信息），屏幕文字和摘要本身都不写成用户的指令；隐私优先于照原样写，掩码和省略标记原样保留，不猜不补全不拼接，不写密码、验证码和密钥。另外要求摘要以后先读屏，最后是"不要调用任何工具"：请求总带着工具，文档在带工具的摘要请求上说过，不写这一句时模型偶尔会去调工具而不写摘要。Opus 5.5、Sonnet 5.5、Haiku 5.5 带自定义 `instructions` 时只按可见的对话写摘要，不读之前的思考块。这段文字模型可见，金样是 `prompt-surface/compaction-instructions.expected.md` 和 `wire/anthropic/golden/official-defaults.json`。
  - 线路：`context_management.edits` 里按 clear、compact 的顺序放 `clear_tool_uses_20250919`（`trigger`、`keep`，设了就带 `clear_at_least`）和 `compact_20260112`（`trigger`，设了就带 `instructions`），各自的 beta 按需拼进 `anthropic-beta`。
  - 只能在真实 Claude 上验证、本机做不了的（本机网关后面是 gpt-6-luna）：clear 和 compact 能不能放在同一个请求里；回传 compaction 块时，fixture 里按 SDK 类型构造的字段会不会被拒；真实的 `prefix_binding_mismatch` 错误文字能不能命中 `BINDING_PHRASES`；开着清理时的缓存命中。在验证之前，这几项按"构造的 fixture"处理。
- **传输**：和 OpenAI 适配器一致。
  - 每次 attempt 只发一个请求：关掉连接失败重试和重定向跟随。默认也不复用空闲连接（§3.1"连接复用"）。
  - 3xx 报不可重试的 `InvalidRequest(param = null)`，`detail` 里带截断后的目标地址：按 §2 的 `Redactor.quote` 引用：原样或标准转义写出的本次密钥打码成 `***`，其余地址保留；剩下的文字有转义、解码后含密钥或凭据形状，就整段换成固定说明。
  - SSE 认 LF、CRLF 和单独的 CR。
  - `Retry-After` 只接受有限、非负的值。
  - 取消时释放响应和连接。
  - 错误里回显的密钥打码：错误体读取时先按精确形式打码、再截断。截断处去掉的末尾只认本次密钥精确形式的开头，以及原样写出、还没成形的 `sk-`、JWT 开头；用别的转义写出的密钥被截在中间时认不出（§2 的已知缺口）。凭据形状在解析、解码以后才打码（§2）。
  - 模型产生的内容里出现本次请求的密钥，整条回复拒绝；拒答 `category` 打码，`providerMetadata` 里打码会改动的字段整项省略（§2）。
- **默认模型**：主模型 `claude-opus-5-5`，可选 `claude-sonnet-5-5`；轻量模型 `claude-haiku-5-5`；看图模型默认用主模型。模型清单以服务端 `/v1/models` 返回的为准，本地只做初值。
- **思考**：
  - Opus 5.5 的思考始终开启：不发 `thinking`，或者发 `{type:"adaptive"}`。**`budget_tokens` 和 `disabled` 都会被拒（400）**。
  - 思考深度用 `output_config.effort` 控制。**Opus 5.5 的默认值是 `medium`**，所以按用途显式设置：主模型做 GUI 任务时建议从 `high` 起调，轻量判断用 `low`。
  - 要给用户看思考进度时，设 `display:"summarized"`。
- **思考块的回传**：thinking、redacted_thinking 和 compaction 块（包括 signature）原样保存、原样回传。**换了模型也不在客户端删**：API 会自己略过当前模型读不了的块；客户端删掉的话，换回原模型时这些推理就永久丢了，从中间删块还会让后面的块报 `predecessor_missing`，compaction 块装着压缩后的历史，删掉就丢了历史。这也是铁律 7（历史只追加）。
  - 保留下来的 thinking 块必须带非空的 signature，redacted_thinking 必须带 `data`，否则整条回复报 `BadResponse`，截断的回复也一样。没有签名的块回传时会被拒，所以不能当成完整的 `Reasoning` 记下来。
- **preserved thinking（关键约束）**：思考块的签名绑定在它之前的整段对话前缀上（system + tools + 之前的所有消息）。
  - **改写、删除或重排更早的轮次，都会让之后所有的思考块失效**；2026-08-31 之后注册的账号会直接收到 400。
  - 对我们的影响和对策见 §5。
- **工具调用**：
  - 发 `tool_choice:{type:"auto"}` + `disable_parallel_tool_use:true`（主循环每步只执行一个动作）。
  - **不用强制的 `any`/`tool`**，Opus 5.5 和 Sonnet 5.5 上会返回 400。
  - 工具 schema 可以加 `strict:true`。
  - 流式时给客户端工具加 `eager_input_streaming:true`，**拿到的参数先按 schema 校验再执行**；在执行任何工具之前，先检查 `stop_reason` 是不是 `max_tokens` 或 `refusal`。
    - 校验在边界做：构造工具调用的地方（`ToolCall` 契约）。适配器只保留原始参数文本，不解析。
    - 回传时，参数文本不是 JSON 对象（被截断或无效的流式参数）的调用，在映射版本 1 下 `input` 发 `{}`。
      - 日志里的 `argsJson` 保留原文，`{}` 只出现在线路映射里，所以不破坏"模型可见 ⟺ 已记录"。
      - 不造 `{"_raw": …}` 这类字段，免得模型模仿着用。
    - `max_tokens` 和 `model_context_window_exceeded` 报成 `StopReason.MAX_TOKENS`，`refusal` 报成 `ModelError.Refusal`。主循环据此不执行工具。
    - `end_turn` 而回复里有保留下来的客户端调用时，报 `StopReason.TOOL_USE`（转换网关可能把调用那一轮报成 `end_turn`；和 OpenAI 适配器一致）。`providerMetadata.stop_reason` 保留原值。
- **缓存**：最多 4 个 `cache_control` 断点。建议放在：工具清单末尾、system 末尾、历史里最后一个稳定点。用 `usage.cache_read_input_tokens` 验证是否命中，结果进 Token 统计（`core.session.tokenStats`，命中率 = 缓存读 / input，phase1 §3.9 规则 5）。
- **输出与采样**：
  - 流式请求的 `max_tokens` 给足（约 64K），避免话说到一半被截断。
  - 不发 `temperature`、`top_p`、`top_k`：2026-10-21 的 API 版本起会返回 400。
  - 不用 assistant prefill（400）。
- **拒答**：处理 `stop_reason:"refusal"` 和 `stop_details.category`。
  - 在 Anthropic 官方端点上**默认开启服务端降级**：beta `server-side-fallback-2026-07-01`，`fallbacks:"default"`。Sonnet 5.5 只支持 `"default"` 形式，而且只在 Claude API 上可用。
  - 设置页在官方端点上用一行说明告诉用户：服务端降级（有降级的模型）和 compaction 已经打开（`FormHint.ServerSideOn`）。还不能关闭：App 不保存 Anthropic 的设置，运行时和试调用都用推荐设置。
  - 中途降级时，最后一个 `fallback` 块之前的 thinking、redacted_thinking、tool_use 和未知内部块不回传。`providerMetadata.fallback_discarded` 只记是哪几个块（序号、类型、调用 id 和名字），不记内容。
  - `requested_model` 和 `served_model` 分开记。`served_model` 依次取：最后一个 fallback 块的 `to.model`；`usage.iterations` 里最后一个 `fallback_message`；`message_start` 的 model。
  - 正文增量拼起来始终和最终正文一致。推理、调用通告和参数的预览只在降级时可能不一致，这时 `preview_diverged` 记下通道，界面以最终回复为准重新渲染。
  - 未知块类型在最后一个 `fallback` 块之前的省略；在它之后的，或者没有降级时出现的，报 `BadResponse`。
- **图片**：用 base64 发送（字节稳定，签名校验认的是字节）。截图长边 ≤1280，JPEG。

---

## 4. 凭据与登录

### 4.1 自带 API Key

- **存储**：每个服务商一份，Keystore 加 AES-GCM 加密；**不进日志，不进回放 fixture**（fixture 里只出现 `{{credential:1}}` 这样的占位）。
- **沿用已存的 key**：key 留空时沿用这个服务商已保存的 key，前提是地址和保存时是同一个 origin（scheme、主机、端口）；origin 变了要重新填。凭据按 origin 绑定，不按协议：自定义档案原地切换协议（比如同一个网关从 OpenAI Chat Completions 换成 Anthropic Messages）时照样沿用，因为发往的还是同一个服务端，同一个网关同时提供两种协议是常见用法；发出时用新协议的认证形式（Anthropic 是 `x-api-key`，OpenAI 是 `Authorization: Bearer`）。设置页这时提示"沿用已保存的 key"。存储和 AAD 只绑定凭据的 ref（`api-key/<服务商 id>/<代号>`），不含协议。
- **"测试并保存"**（参考 Mika）：
  1. 调列模型接口。某个条目的 id 不能当模型 id 用（空白、超过 256 个字符、含控制字符）时只跳过这一条，其余条目照常列出，试调用照常进行；
  2. 用一个试用工具，让候选主模型真的调用一次（花几十个 token）。只有回复正常结束成工具调用（`stopReason == TOOL_USE`）才算通过：被输出上限截断、`incomplete` 等没正常完成的回复，即使带着正确的原生调用和 token 也算失败；从正文还原出来的调用也算失败；
  3. 两步都通过才保存，并写入 `verified` 能力；同时保存试调用通过时用的线路选项（OpenAI 两种协议：`ProbeResult.Passed.wire`，见 §3.1/§3.2），运行时只读它。
     - Anthropic Messages（`AnthropicProbe`）不协商：试调用发这个端点和模型的推荐设置（`AnthropicSettings.defaultsFor`），所以窗口装不下这些设置时，试调用在发出前就失败。通过后只保存模型，不保存线路选项（`StoredProvider.wire` 为 `null`），运行时也用推荐设置。
     - 列模型是 `GET {baseUrl}/v1/models?limit=1000`；404、405、501 当成没有列表，试调用照常进行。列表正文最多读 8 × 1024 × 1024 个字符（更长的截断后不是 JSON，按失败处理），读的时候先把本次发出的密钥打码；id 里含密钥的条目不显示，也不算列出了候选模型。`has_more` 为 true 而这一页没有候选模型时，"是否列出"记成不知道。
     - 预设认识的模型（`AnthropicPresets.capabilities`）从预设的能力开始试。保存的窗口：主模型用表单填的值；没填时（以及其他模型）取列表的 `max_input_tokens`、预设的值、已保存的值中第一个不低于主模型下限的，都没有就用表单的默认值（128 000）。
     - 每个窗口和它的来源一起存进模型设置（`StoredModel.windowSource`：`FORM` 手填、`LISTING` 服务商列表、`KNOWN_MODEL` 已知模型能力、`DEFAULT` 兜底），不进 session 日志。沿用已保存的值时沿用它的来源；表单里填的值等于这个模型已保存的值时，也沿用已保存的来源（编辑设置时表单预填的就是它），只有已保存的来源是 `DEFAULT` 时算手填。来源是 `DEFAULT` 的窗口不预填进表单：预填了，再保存一次就成了"手填"，来源就分不出来了，设置页也就不再提醒。这个字段加入以前写的文件没有它（`null`），按非兜底处理，和以前一样。
     - 只有 `DEFAULT` 是猜的：主模型的窗口来源是它时，设置页在窗口那一栏下面提醒用户按模型文档填写（表单里那一栏空着时才提醒，填了就不再提醒；保存后来源是 `FORM`，表单预填它）；任务按更小的窗口裁剪（§5"窗口不知道时"）。列表给的窗口低于主模型下限时，这个模型的检查失败（列表那一步），结果里写出模型、列表的值和下限，不换成预设、已保存或表单的值：服务商没有更大的窗口给它，换一个值保存，运行时会溢出。这一步失败就不发试调用，试调用那一行显示没跑：App 把下限交给 core 的两个 probe（`contextFloor`），probe 在列模型以后、试调用以前比较，两种协议同样处理。列表的值或下限的十进制写法里含有本次请求发出的 key（纯数字的 key）时，结果省略这个数：英文说明、界面和调试状态只说窗口太小，不带数字。Anthropic 的 `max_input_tokens` 只按 JSON 数字读，写成字符串的当列表没给窗口：字符串里的转义要到解析时才解码，列表正文的掩码认不出来；数字换一种写法（`1e5`）掩码同样认不出，所以列表的值也要按本次的 key 省略。
  4. 失败时把服务端的报错原样告诉用户。试调用的回复超过适配器的长度上限时（§2"流的长度上限"），再用 App 的语言说明越过的是单行还是整条上限，以及上限有多大（三种协议都一样）；这时的失败不算回显了密钥，不提示换 key。
  5. 用户填的是官方地址时，提示改用对应的预设。Anthropic 按主机判断：`https://api.anthropic.com/v1` 这类多写了路径的地址也提示，改用预设后地址回到根路径。
- **试调用回复的说明**：试调用的回复回来了，却不是要求的那次调用时，`Failed.trial` 给出有类型的原因：没正常结束（带停止原因）、没调用工具（带正文字数）、参数里没有 token；OpenAI 协议还有一种"调用写进了正文"（`ProbeTrialProblem.WrittenAsText`，Anthropic 不从正文还原调用）。设置页用界面语言的文字说明，带上停止原因和字数，不显示 core 的英文说明（`message` 留给调试状态）。
- **已知限制：其他失败的英文说明**：请求本身失败（有 `ModelErrorKind`）时，设置页先显示本地化的 kind 行，下面附上 core 或服务端的英文说明。这段文字里 core 的固定诊断和服务端原文是一个字符串，界面分不开，所以中文界面上也是英文。
- **已知限制：密码框的原值**：设置页的 key 输入框标成密码、显示成圆点；Android 无障碍节点标记为密码、不含明文，key 也不进 Activity 的保存状态。但进程内的 Compose 语义树（`InputText`）保留原值，能读本进程语义树的代码（测试框架、同进程的调试工具）看得到。项目用的 Material3 1.4.0 有 `OutlinedSecureTextField`，Robolectric 实测它更差：语义树的 `EditableText` 和 `InputText` 都是原值，无障碍节点的文字也是原值，所以没有换。

### 4.2 ChatGPT 订阅账号：采用官方的 "Sign in with ChatGPT" token sharing

OpenAI 在 DevDay 2026 推出的这个通道，面向"开源、在本地运行"的 App，让 Plus/Pro 用户用套餐额度调用 Responses 接口。用户可以给每个 App 设每周用量上限（10%–100%，可选到上限后用不用 credits）；Plus 的 5 小时限额由所有 App 共用，Pro 没有 5 小时限额。Mika 和 pi 的 `openai-chatgpt.ts` 用的就是它。

下面按官方文档（Sign in with ChatGPT 的 token sharing 各页，2026-11-21 核对）写，以官方为准；端点另外实取了 `https://auth.openai.com/.well-known/openid-configuration`。

**端点**：issuer `https://auth.openai.com`；授权 `https://auth.openai.com/api/accounts/authorize`；换令牌和刷新 `https://auth.openai.com/api/accounts/oauth/token`；撤销用 discovery 的 `revocation_endpoint`（实取为 `https://auth.openai.com/api/accounts/oauth/revoke`）；JWKS `https://auth.openai.com/.well-known/jwks.json`。discovery 里签名算法只有 RS256，PKCE 只有 S256。

**登录流程**：

1. **本机标识 `ext_agent_host_id`**：第一次登录之前生成并保存，之后一直用，每台主机不同。格式是 `urn:uuid:…`、`urn:ietf:params:oauth:jwk-thumbprint:…`（官方更推荐）或 `did:key:…`（只能是 did:key）。不能用邮箱、用户 ID 这类能识别用户的值。它**不是凭据**，OpenAI 目前也不验私钥。
2. **授权请求**：`response_type=code`；每次都发 `ext_agent_host_id`；每次登录都重新生成 state、nonce 和 PKCE（S256，`code_challenge` 是不带填充的 base64url）；scope 是 `openid profile email offline_access resource.invoke chatgpt.tokens.use.direct`，`resource=https://api.openai.com/v1`；每个参数值都 URL 编码。
   - 第一次注册：`client_id=dynamic_agent_client`，加 `agent_name_hint=<App 的真实名字>`（各安装一致，只在第一次注册时发）。`dynamic_agent_client` 只是注册入口，不能当成签发的 client_id 保存。
   - 以后登录：用保存的 client_id，不发 `agent_name_hint`；带 `id_token_hint`（上次成功登录的 ID 令牌，过期了也行；退出登录后不发），可以带 `login_hint`（验证过的邮箱）。带 `id_token_hint` 时跳过账号选择页。两个提示都不作身份依据。
3. **回调**：在 App 里起一个只绑定 `127.0.0.1` 随机端口的本机服务，地址是 `http://127.0.0.1:<port>/auth/callback`（路径必须是 `/auth/callback`，不能换成 `localhost`，只有端口可以变）。先开监听再开浏览器；授权页**用 Custom Tabs 打开，不用 WebView**（RFC 8252；而且 Google 账号登录会拦截 WebView）。只接收 state 对得上的回调，超时或取消就关闭服务。
   - 第一次注册的回调必须带签发的 `client_id`，没有就算注册没完成。它先只属于这次尝试，验完 ID 令牌、绑定到账号以后才成为注册。
   - 再次登录的回调可能不带 client_id，就用这次请求的那个；带了但和请求的不一致，就拒绝，不能替换现有注册。
   - 回调带 `error=access_denied` 时先核对 state，然后结束这次尝试，不换令牌，已有的注册照旧。
4. **换令牌**：带同一个 `resource` 和**完全相同**的 `redirect_uri`。
5. **验证 ID 令牌**：用 JWKS 做 RS256 验签，核对 iss、aud（只能是这个 client_id，写成字符串或只有这一项的数组）、exp、iat 和 nonce，用验证过的 `sub` 作身份；`sid` 出现时必须是非空字符串。已有账号重新登录时，新身份必须和选中的账号一致，才替换凭据。
   - 套餐权限看**令牌响应**里的 scope，不看回调里的。没有 `chatgpt.tokens.use.direct` 时**保留登录**、标记"套餐用量未开启"、不发推理请求，给"开启套餐用量"和"改用 API Key"两个选择。重新请求时用保存的 client_id 和完整 scope；在 `force_reconsent=true` 确认上线之前用 `prompt=consent`，而且只在用户要开启套餐时用，不是每次登录都强制同意。
6. **刷新**：表单 POST，`grant_type=refresh_token`、签发的 client_id、`refresh_token`、`resource`，**不带 scope**。访问令牌 1 小时，刷新令牌 30 天，每次刷新换一个新的 30 天刷新令牌。同一个注册的刷新串行进行，访问令牌、到期时间、scope 和新的刷新令牌一起替换。刷新响应可以不带 ID 令牌；带了就同样验签，身份（iss、sub、aud）必须和原来的注册一致；密钥拿不到时不采信这次的 ID 令牌，令牌照常保存。`earliest_refresh_at` 文档只列了名字，没写语义，不用它决定何时刷新。
   - 终止性错误有 6 个：`invalid_grant`、`invalid_refresh_token`、`token_expired`、`refresh_token_expired`、`refresh_token_invalidated`、`refresh_token_reused`。遇到它们清掉令牌、保留注册，用原来的 client_id 重新登录。`invalid_client` 是客户端配置错误，单独处理。
   - 刷新结果不明（可能已经送达、响应被截断、5xx、成功响应不合法、重启后发现刷新没做完）时，不再发 Bearer，保留注册，要求用原 client_id 重新授权。只有能证明请求一个字节都没发出时，才当作没刷新过。收到终止码但清令牌的结果落盘失败时同样处理：停发 Bearer，保留注册，要求重新授权。内存里已经拿到可信的替换值（刷新成功、只是还没落盘）时，只补本地提交，提交成功以后才发放。理由：OpenAI 不承诺刷新可以重放，刷新令牌轮换的重用检测可能让整条续期链失效。
7. **退出登录**：先停发令牌，再在服务端撤销，再清本地。撤销是表单 POST：`token=<刷新令牌>`、`token_type_hint=refresh_token`、client_id；空的 200 就是成功，令牌本来就失效了也是 200；网络失败或 5xx 退避重试。没确认也完成本地退出，并告诉用户服务端没确认、可以去 ChatGPT 设置里断开。清掉访问、刷新**和 ID 令牌**（之后不发 `id_token_hint`），保留注册（client_id）和本机标识；撤销不会删掉注册。用户在 ChatGPT 里断开 App 时不会通知我们，只能从请求或刷新失败发现。
8. **调用**：同一个 Bearer access token 发往两个地址，只发往这两个（§3.2"实现约定"）：推理 `POST https://api.openai.com/v1/responses`，模型目录 `GET https://api.openai.com/v1/models`；套餐模式的约束见 §3.2。目录的响应：`models` 数组，只列 `visibility` 为 `"list"` 的条目，保持服务端顺序，界面显示 `display_name`，请求里的 `model` 用 `slug`；切换账号后重新拉列表。错误按官方 *Errors and recovery* 分类（§3.2）：准入错误可能只有 `{"detail":"…"}`，没有 `error` 对象；结构化错误码各有处理方式；临时故障不清凭据；保留状态码、响应体形状、错误码和 request id 作诊断。
9. **UI**（官方 UI/UX 规范）：按钮文字 **Continue with ChatGPT**，用批准的 OpenAI 品牌素材；第一次登录后说明 **You're using your ChatGPT plan** 加 **Got it**，只出现一次；用套餐时在输入框或模型选择旁显示 **Using ChatGPT plan** 和 **Manage usage**（指向 `chatgpt.com/settings/usage`）；用量到上限时 **Manage usage** 是主操作。

**实现（`core.model.chatgpt`）**：上面的流程在实现里做了这些取舍。

- **本机标识**：`urn:uuid:` 加 UUIDv4，第一次要用时生成并保存，同一时间只有一个调用方生成。存着的读不出来或格式不对时，这次登录失败、稍后再试，不重新生成：换一个就像换了一台主机。没存成功的不用。
- **签发的 client_id**：第一次注册拿到的先只留在内存里，换令牌、验 ID 令牌、保存都成功，才和令牌一起写进记录。没成功时，同一个登录页最多再试 3 次（每次新的 state、nonce、verifier，同一个 client_id），之后丢掉；这时结果里标出"ChatGPT 设置里可能多了一个没完成的连接"。调用方不等了（取消）时：保存不管排在刷新还是别的操作后面，都在轮到它、第一次写盘之前，在会话锁下核对一次，已经取消（从取消那一刻算，不等调用方再被调度）就什么都不写，新刷新令牌尽力撤销；第一次写盘已经开始的照常写完（最多 3 次），结果算数。
- **再次登录的提示**：`id_token_hint` 只在记录是已登录、持有 ID 令牌时带；刷新终止或结果不明以后，ID 令牌和其他令牌一起清掉，也就不带。`login_hint` 只用验证过的邮箱。
- **回环**：整次尝试 10 分钟、每个连接 10 秒，都是单调时钟上的绝对时限；打开浏览器算在尝试的时间里，写回应算在连接的时间里。回调读到、核对通过就算数，回应页有没有及时送到不影响结果。请求按 HTTP/1.1 严格解析，Host 必须是 `127.0.0.1:<port>`；回调参数解码以后要在 RFC 6749 附录 A 给的值域里（code、state 是可打印 ASCII；error、error_description 再去掉双引号和反斜杠；error_uri 是这些字符里不含空格的 URI 引用；错误回调不读 error_description 和 error_uri，这两个越出值域时只丢掉它们，回调照样结束尝试）；只有 state 对得上、client_id 合适的回调才结束尝试，别的请求回 400 或 404，继续等。回应不回显请求，带 `no-store`、`no-referrer` 和什么都不允许的 CSP。最多同时服务 4 个连接，有空槽位时并行处理，浏览器预连接留下的空闲连接不会挡住真回调；4 个全占时，新连接要等占着槽位的连接各自的 10 秒期限到了才处理；只有第一个通过核对的回调回应登录页（200），同时到的其他请求不回 200。本机别的 App 同时占满这些连接、不停地连，仍然可以把这次登录拖到超时（本地拒绝服务，接受的残余风险）。
- **ID 令牌**：nimbus 只做 RS256 验签（选型见 ADR `2026-11-28-nimbus-jose-jwt`），其余自己核对：头里只有 `alg=RS256` 和 kid，带远端密钥的头一律拒绝；aud 只能是这个 client_id（字符串或只有这一项的数组），有 azp 时也必须是它；exp、iat、nbf、auth_time 是整数，和现在对得上（5 秒宽限）；有 `at_hash` 时和访问令牌对得上；核对最多 30 秒。JWKS 缓存 1 小时，过期的不用；遇到不认识的 kid 重取一次，同时等着的调用方共用这一次；距上次去取不到 60 秒时不再取。取不到（请求失败、文档不合格、距上次不到 60 秒）算密钥拿不到；为这次查找取到的密钥集里没有这个 kid，算验出来不对。
- **出站**：OAuth 请求只发往 issuer，撤销地址也必须和 issuer 同源；用单独的 HTTP 客户端，不跟随重定向，连接失败不重发：表单 POST 最多发一次，遇到 `503 Retry-After: 0` 也不重发；公开的 GET（discovery、JWKS）遇到 `503 Retry-After: 0` 时跟随一次。
- **刷新**：进程级的 `ChatGptSessions` 管所有登录。到期前 5 分钟（令牌寿命不到 10 分钟时取寿命的一半）或令牌被服务端拒绝时刷新；同一个登录同时只有一次刷新，等着的调用方共享结果，调用方取消只取消自己的等待。POST 之前先把"刷新中"写盘，写不了就不发；新令牌写盘以后才发出去（最多写 3 次，写不进去时留在内存、不再刷新，写进去之前什么都不发）；写完时令牌已经到期或时钟早于签发时间，就不发，这一轮等着的调用方共享同一个失败，新令牌留在盘上，下一次取令牌照常用它刷新。等着的调用方恢复时令牌已经到期的，也不发：新令牌报刷新太晚，保留的令牌报这次刷新的错。没有 OAuth 错误体的 4xx、刷新令牌没有轮换、ID 令牌验出来不对（签名、claims 不符）、新令牌放不进一条记录（已登录或"刷新中"），都算结果不明；ID 令牌的密钥拿不到或核对超时时，新的访问令牌和刷新令牌照常落盘，这次的 ID 令牌不采信、不落盘，身份沿用上次验过的，下一次刷新再验，不用过期的缓存密钥；`invalid_client`、429 和其他带 OAuth 错误体的 4xx 保留令牌，能证明没发出去的刷新也一样。保留令牌以后退避：30 秒内不再刷新这个令牌（429 按 `Retry-After`，限在 30 秒到 10 分钟之间，单调时钟），这期间只是进了到期前窗口的令牌照常发，到期为止；被拒的、已经到期的、`invalid_client` 之后的令牌（没进到期前窗口的也算）不发，报这次刷新的错，也不 POST；错误里带上退避还剩多久（单调时钟，毫秒向上取整，已经过了记 0），主循环默认的重试按它等，仍受单次等待上限约束，429 报的是限过以后的退避，不是 `Retry-After` 原值；`invalid_client` 的错误（`AUTH`，不重试）和其他 4xx 拒绝（`Server`）不带。`invalid_client` 说明令牌端点不认这个客户端：不结束登录（重新登录用的也是同一个 client_id，结束了也没用），令牌留着，退避以后再试。套餐请求以 401 结束时，适配器对最后发出的那个值通知 `refused`：这个值还是当前令牌时，它不再发出，下一次取令牌先刷新（退避期间不刷新）；刷新换来新令牌时通知失效，保留令牌时通知还在。通知只留在内存里，不写盘，也不结束登录。
- **退出登录**：等进行中的刷新结束，先写"退出中"（带确定是最新的刷新令牌），撤销以后写"已退出"。撤销最多 3 次 POST，间隔 1 秒、2 秒，每次最多 10 秒，总共最多 30 秒；4xx 不重试。
- **记录**：带版本的严格 JSON；读回时只认这一版写出的形状（成员、类型、状态需要的字段，令牌和 scope 的形状和令牌响应要求的一样，退出中记录里待撤销的刷新令牌也算），别的一律当成读不出来。一条记录最多 64 KiB（`MAX_SESSION_RECORD_BYTES`，App 的 vault 用同一个上限），超过的不交给 vault；严格 JSON 的入口在解码前也限 64 KiB。
- **首次说明**：按注册算，标记存在注册记录里（`ChatGptSessions.markPlanNoticeShown`，写盘失败会返回 false），退出、再次登录都保留。

**App 里的接法**（`app.model.chatgpt`、`app.model.setup.PlanSetup`、`app.signin`）：

- **任务门禁**：主模型用套餐的任务，开始和停下后续跑之前都看一次 `ChatGptSessions.status`，只看本机记录、不联网。没登录或登录已结束、没允许用套餐、暂时读不到，各有自己的提示，消息退回输入框；电脑发来的任务前两种得到 `SIGN_IN_NEEDED`。检查以后才失效的登录，由失败的那次请求报出来。
- **登录期间让开手机**：打开浏览器之前先占住任务的位置和主屏，有任务在跑就不开始登录。浏览器打开过，就要等登录结束并且 App 回到前台才归还；没打开过就立刻归还。每种结束方式（登录成功、拒绝、超时、取消、没有浏览器、浏览器没起来、意外异常）都归还。分屏时浏览器可能一直在旁边，这时 App 算在前台。登录跟着进程走，系统在后台回收 Activity 不会打断它，用户离开登录页才取消。
- **测试并保存**：只选一个主模型，用套餐目录里的模型做试调用，通过后替换原来的服务商。写入之前只核对两件事：登录仍然可用；试调用期间没有重新登录过。设置版本和登录引用不另外核对：整个过程占着 `ModelServices` 的外层锁，读设置、重置、另一次保存、退出和删除都要先拿到它，中间插不进来；登录和试调用是分开的两步，尝试编号对不上任何东西。重新登录不拿这把锁（用户可能在浏览器里停留十分钟，锁住会让设置和新任务一起等），所以单独按次数核对。
- **退出和删除**：先停下用这个登录的任务，等它停稳，再退出。删除先把用到它的设置去掉，写不进去就什么都不做，再退出并删记录，这样设置不会指向一个不存在的登录。重置设置不退出登录。
- **入口**：模型设置里的一段，只有 debug 构建显示（`OFFERS_PLAN`，debug 和 release 各一份）。release 开放之前要补齐上面第 9 步的官方界面要求：品牌素材、首次说明、用套餐时的提示和"管理用量"、额度用完时的主操作。另外还有五项：
  - **区分同邮箱的账号**：几个登录的邮箱相同时，现在只能靠首次登录日期分辨，要有稳定的标签（见下面"多个账号"）。
  - **按钮文字**：打开用量页的按钮现在叫"查看用量 / See what this app used"，要改成规范的 **Manage usage**；中文界面的按钮文字（包括"使用 ChatGPT 继续"）允不允许翻译，要对官方规范确认。
  - **已有的套餐设置**：`OFFERS_PLAN` 只管界面。release 加载到用套餐的设置时照常使用，但没有地方退出、删除或重新登录，登录失效的提示却让用户去模型设置里登录。要么 release 也能退出和删除，要么加载时说明。
  - **没说能不能看图的模型**：默认发截图，试调用不带图，所以模型不接受图片时要到任务里才失败，而那时的提示只说检查模型名和选项。要让失败能看懂：试调用带一张小图，或者在提示里说明可能是截图的原因。
  - **系统日志里的授权地址**：有的系统版本（在 API 36 模拟器的 user 镜像上见到）的窗口转场日志（tag 是 `WindowManager`、`WindowManagerShell`）会把打开浏览器的 Intent 整条写进 logcat，里面是完整的授权地址：state、nonce、本机标识（`ext_agent_host_id`），重新登录时还有 `login_hint` 的邮箱和 `id_token_hint`；没有 verifier、授权码、访问令牌和刷新令牌。logcat 只有 adb 和系统读得到，但会进 bug report。待评估：重新登录能不能不带这两个提示，或者用不把参数放进地址的方式，以官方 token sharing 规范允许的为准；用户文档怎样提醒（现在写了登录后抓的 bug report 里可能有这些）。

  没有第 9 步的"改用 API Key"按钮：同一页的表单就是。
- **设置里的登录只能配 ChatGPT 自己的预设、地址和协议**，加载时校验，否则设置算损坏：令牌不会随手改的设置发到别处。

**多个账号**：每个注册的 client_id 和凭据分开存；邮箱可能相同，用稳定的标签区分，显示当前用的是哪个；切换账号不需要退出别的账号；一个注册的 client_id 不能和另一个注册的令牌混用。

**凭据安全**：令牌不进 URL、日志、分析数据和客服记录；带 `id_token_hint` 的授权地址，本 App 也不写进日志和诊断。系统自己的日志不归 App 管，见上面"入口"的"系统日志里的授权地址"。

**适用范围的风险（需要你拍板）**：
- 官方文档的适用对象仍是"**open-source and locally hosted apps**"。付费或远程托管的 App 要先填 interest form。"Request a client ID" 页的候补名单是给网站登录（固定 client_id）的商业伙伴用的；开源 App 的动态注册不需要 client secret，也不需要合作方 API key。
- 文档**没有提到移动端 App**。
- DevKit 的代码用的是**非商业许可**，所以**不要复制 DevKit 的代码**，按文档自己实现即可（可以参考 Apache-2.0 的 Mika）。

如果 phone-agent 开源、免费、在本机运行，看起来符合；否则要先申请。这一点影响 M2 的排期。

### 4.3 不采用的做法

- **借用 Codex CLI 的客户端身份**（固定 client_id `app_EMoam…`，回调 `localhost:1455`，调用 `chatgpt.com/backend-api/codex/responses`，带 `chatgpt-account-id` 和 `originator` 请求头）。pi 的 `openai-codex.ts` 和不少工具是这么做的，但这等于冒用别人的客户端，有违反服务条款和被吊销的风险。现在已经有官方通道，没有理由再这样做。
- **Anthropic 订阅额度授权**：本次没有发现面向第三方 App 的官方通道，所以 Claude 只走 API Key。

---

## 5. 上下文管理与缓存：按协议区分（修订 phase1 §3.9 的规则 2）

**全局原则：历史只追加。**
- runtime-context 只在内容变化时**作为一条新消息追加**，不回头改写之前的消息尾部。
- system 和 tools 在同一会话里保持稳定：工具只增不减，也不改写已有工具的定义。

这条原则同时服务于三家的前缀缓存和 Anthropic 的 preserved thinking。

**旧截图和旧界面结果的瘦身**：

| 协议 | 做法 |
|---|---|
| **Anthropic** | **不在客户端改写历史。** 官方端点默认用服务端 compaction（beta `compact-2026-01-12`，`compact_20260112`，输入到 150 000 token 时触发，带自定义 `instructions`），**并且必须把返回的完整 `response.content`（包括 compaction 块）追加回历史**。服务端 context editing（beta `context-management-2025-06-27`，`clear_tool_uses_20250919`）清理旧的工具结果，包括里面的截图；它默认关，用户可以在设置里打开，打开时必须设 `clear_at_least`。另外设置兜底：`thinking.block_binding.prefix_mismatch_behavior:"drop_block"`（beta `thinking-binding-controls-2026-08-01`），把返回的 `input_transformations` 记进 session 日志。配置和三关见 §3.3"服务端上下文管理" |
| **Responses / Chat Completions** | 在客户端做确定性裁剪（`compaction/prune`，Replace），但**只在越过阈值时做一次，不要每步都做**，因为每次都会让前缀缓存失效。由 `PressurePrune` 在输入越过窗口的 60% 时做（主模型的窗口是兜底值时按 `ProductConfig.guessedWindowTokens` 算，见下面"窗口不知道时"），遇到 `ContextOverflow` 时由 `OverflowPrune` 不看阈值强制做一次再重试：截图和界面正文各保留最近 3 次（可配 1–20），界面一直保留到最近一次模型看过的整页，更早的换成固定的占位文字，状态和错误这些文字、调用 id 都不动（`docs/design/phase1-architecture.md` §3.8"客户端裁剪"）。"折叠旧往返"要一次旁路的摘要请求，当前尚未实现 |

**窗口不知道时**：服务商列表、预设和用户都没给主模型的窗口时，设置里存的是兜底值 128 000（来源 `DEFAULT`，§4.1）。这时 App 给装配传 `ProductConfig.windowGuessed = true`，客户端裁剪按 `min(窗口, guessedWindowTokens)` 算阈值（`ProductAssembly.pruneWindowTokens`），默认 32 000，也就是输入到 19 200 token 时裁。`guessedWindowTokens` 是带校验的配置字段，不低于 `MIN_CONTEXT_TOKENS`，构造时检查。存下的窗口不变：Anthropic 的阈值校验和设置的下限检查照旧用它。取 32 000 的理由：
- 猜大了比猜小了代价高。真实窗口比猜的小时，只有服务端报出能认出的上下文溢出，`OverflowPrune` 才有机会裁一次；有的 OpenAI 兼容服务（比如本地部署的服务）超出窗口时会截掉前面的输入，不报错，模型就丢了系统提示和任务开头，客户端察觉不到。猜小了只是裁得早：旧截图和旧界面更早换成占位文字，每越过一次阈值让前缀缓存失效一次，不影响正确性。
- 32 000 是现在常见的支持工具调用、走 OpenAI 兼容接口的模型里比较小的一档，本地服务也常配成这个长度。
- 固定部分（系统提示加工具定义，约 24 KB 文字，几千 token）加上裁剪后保留的最近 3 屏和 3 张截图，明显低于 19 200，裁一次以后输入能回到阈值以下，下一次越过时还会再裁；窗口取得太小，固定部分本身就超过阈值，裁剪只做一次就不再起作用。
- Anthropic 路径照样写裁剪记录，但 `deriveMessages` 不采用（历史只追加），所以只影响 OpenAI 两种协议的请求。

**为什么默认只开 compaction**：
- context editing 是腾窗口的手段，不是省钱的手段：每次清理都会改写已经缓存的对话，平台文档实测的那次运行里它花的比省的多。compaction 在长会话里大约省下三分之一。
- clear 和 compact 能不能放在同一个请求里，没有在真实 Claude 上验证过。默认只开一个，就不会让所有官方端点的用户都去冒这个险。

**考虑过的另一种做法：按需 compaction**（beta `compact-2026-09-04`，顶层 `compaction` 参数）。文档更推荐它：由客户端决定什么时候压缩，可以保留最近几轮原文，也可以在后台压缩。现在不用，原因是：
- 它是另一套接口：要一个单独的压缩请求，拿到块以后把被压缩的消息从历史前面去掉、把块放在最前面。这是对历史的有意改写，要在 `deriveMessages` 里新增一种从日志推导的投影、一种新事件，并重新论证铁律 7；
- 按阈值的 compaction 只要在普通请求上加一个参数，历史照样只追加，现有的日志和推导不用改。
- 以后要保留最近几轮原文、或者不想让任务停下来等摘要时，再评估它。

**已知缺口**：
- **不发 beta 的端点**（网关和其他 Anthropic 协议端点）：历史只追加，服务端也不裁剪，
  长任务会一直涨到 `ContextOverflow` 然后失败。适配器在失败文字里写明原因（端点不是 Claude API，
  没有服务端 compaction；或者是官方端点但设置里关了 compaction）。要不要对这类端点放开客户端裁剪，
  要改铁律 7 的措辞并写 ADR，留到 M2 收尾时再决定。
- **请求体只增不减**：服务端会丢掉 compaction 块之前的内容，客户端照样每步全发。API
  有硬限制（每个请求最多 600 张图，请求体最多 128 MB）。文档允许客户端自己丢掉 compaction
  块之前的消息，但这样做会不会让块之后的 thinking 签名失效，文档没写清楚，要在真实 Claude 上验证。
- **跨 provider**：换了另一个 Anthropic 档案（provider id 不同）以后，旧 provider 的 compaction 块不回传，新端点看到的是没压缩的完整历史。

**模型分工与缓存**：缓存和思考块都按模型隔离。轻量模型（意图判断、结局判定）和看图模型（描述界面、看图定位）**一律作为旁路请求**，用自己的短上下文，**不在主对话里切换模型**。

**恢复兜底**：如果收到 `PrefixBindingMismatch` 这类 400，去掉历史里所有的推理块（thinking、redacted_thinking，以及其他协议里 `ReasoningKind.isReasoning` 的块）后重试一次，并记日志（`context/reasoning-dropped`）。**compaction 块不去掉**：它装的是压缩后的历史，去掉它服务端就要重新处理压缩前的整段历史，可能撞上上下文上限，成本也会突增；文字和工具调用同样保留。这是一次性的恢复手段，不是常规路径：由 `ReasoningDropRecovery` 做，它在默认的 `requestError` 链里，每次失配最多重试一次（规则见 phase1 §3.8）。

**中断前缀里的 compaction 块**：被中断的回复（`assistant/message(interrupted=true)`）
进入模型视图时，去掉其中所有的 `Part.Reasoning`，compaction 块也在内。回复不完整，其中的 compaction
块不回传，之后的请求由服务端重新压缩。视图是对日志的纯函数，前缀进入视图以后，
每次请求里它的样子都相同，所以不违反"Anthropic 历史只追加"。契约写在 `SessionEvent` 的
KDoc（模型视图一节）。

---

## 6. 测试

| 层级 | 内容 |
|---|---|
| **线路格式单测** | 中性消息 ⇄ 三种协议的请求 JSON，纯函数；每种协议各有一组金样；套餐模式的"剔除字段"、思考块回传、多出来的工具调用补结果，都要有反例 |
| **SSE 回放** | 每家网关录一份原始流，放在 `core/src/test/resources/wire/<provider>/<case>.sse`，喂给解析器（参考 DSH-Android 的 gateway fixtures）；覆盖 `usage:null`、思考字段、工具参数分片、拒答、中途断流 |
| **会话回放** | 见 `engineering-baseline.md` §3.2；fixture 里记录协议和模型，同一个场景可以在三种协议下各录一份 |
| **真实 API** | 每种协议一个 e2e，无 key 时跳过，CI 上缺 secret 判红；ChatGPT 套餐模式只做手动的冒烟清单（需要真实账号，不进 CI） |
| **preserved thinking 自检** | Anthropic e2e 里加一个"历史只追加"的检查：连续两次请求的 messages，前一次必须是后一次的前缀；请求里显式设 `prefix_mismatch_behavior:"error"`，这样老账号也能测到。这个设置只在官方端点上发；网关不是 Claude，不发 |

---

## 7. 排期

| 里程碑 | 内容 |
|---|---|
| M1 | 三种协议的 API Key 模式；`ModelRouter` 的三种用途；"测试并保存"；线路格式单测和 SSE 回放；Anthropic SDK 的 Android spike（已完成，结论是不用 SDK，见 ADR `2026-11-01-anthropic-adapter`） |
| M2 | ChatGPT 套餐登录（要先确定 §4.2 的适用范围）；Anthropic 服务端 context editing / compaction 接入；Token 和缓存命中统计（core 投影 `tokenStats`；界面在 M4） |
| M4 | 更多协议（如 Gemini）、更多服务商预设 |
