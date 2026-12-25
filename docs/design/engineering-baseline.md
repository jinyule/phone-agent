# Phone-Agent 工程基线（v0.2）

> 日期：2026-11-01
>
> 依据：`docs/research/deepseek-harness-agentloop-and-engineering.md`（dsh 的工程体系），以及 Mika 的金样和真机评测做法
>
> 定位：小团队 + AI 编码代理协作的 Kotlin/Android 项目。取 dsh 的"机制骨架"，不取它为大团队设计的治理。
>
> 优先级：**P0** = 第一行业务代码之前就位；**P1** = M2–M3 期间补齐；**P2** = 有外部用户或贡献者之后再做。
>
> v0.2（2026-11-01）：M0 已落地，见 §9；和原计划不同的做法已直接改进正文，理由见 `docs/adr/2026-11-01-m0-toolchain.md`。

---

## 1. 仓库布局（P0）

```
phone-agent/
├─ AGENTS.md                 常驻规则（≤1500 词，一个事实只有一个归属）
├─ CLAUDE.md -> AGENTS.md    软链
├─ .agents/skills/           代理技能（见 §8）
├─ .claude/skills -> ../.agents/skills
├─ build-logic/              Gradle 约定插件（included build）：kotlin-jvm、android-app、quality、coverage
├─ gradle/libs.versions.toml 版本目录；verification-metadata.xml（SHA-256）+ 禁止动态版本，不用 lockfile
├─ gradle/gradle-daemon-jvm.properties  构建 JDK（Temurin 25）
├─ config/detekt/            detekt.yml + canary/（已知坏代码与必须报出的规则清单）+ canary-aidl/（同上，证明 privileged 的 detekt 能解析 AIDL 生成的类型）
├─ core/  privileged/  app/  模块划分见 phase1-architecture §2（eval/ 在 M1 加）
├─ core/src/testFixtures/     core 的测试替身，别的模块的单测也用（§3.1）
├─ core/src/test/resources/
│   ├─ sessions/<scenario>/  会话回放 fixture（§3.2）
│   └─ prompt-surface/       提示词与工具定义的金样
├─ docs/
│   ├─ design/  research/    设计与调研文档
│   ├─ adr/                  yyyy-mm-dd-topic.md，"Alternatives considered"必填（TEMPLATE.md）
│   └─ postmortem/           NNNN-slug.md，固定章节（P1）
├─ lefthook.yml  .editorconfig  .gitattributes  .gitleaks.toml
└─ .github/workflows/        见 §5
```

---

## 2. 编码规范与执行手段（P0）

原则（来自 dsh）：
- **能机械检查的规则，必须接进 CI 门禁，并且至少有一个会被它拒绝的反例**。
  - CI 不跑 `check`，只跑 ci.yml 列出的任务。约定插件挂在 `check` 上的 verify 任务，都要在 ci.yml 里、`all-checks-passed` 的 `needs` 列出的 job 里有一条 run 命令点名：`verifyCiRunsChecks` 核对这一点（§5）。
- 存量问题做成基线，**只能减少，不能增加**。

| 规则 | 执行手段 |
|---|---|
| core 模块开 `explicitApi()`，`allWarningsAsErrors = true` | Kotlin 编译器 |
| 公开 API 必须有 KDoc，写清不明显的契约（前置条件、失败方式、线程/协程语义） | detekt `UndocumentedPublicClass/Function/Property`（仅 core、privileged） |
| 禁用 `!!` | detekt `UnsafeCallOnNullableType` |
| 禁用 `GlobalScope`；core 里禁用 `runBlocking` 和 `Thread.sleep`；协程必须结构化 | detekt `GlobalCoroutineUsage`、`ForbiddenMethodCall` |
| App 拿到 WRITE_SECURE_SETTINGS 以后，只有 `app.setup` 的 `SecureSettings.kt` 能写 `Settings.Secure`、`Settings.Global` 和 `Settings.System`（ADR 2026-11-14-onboarding 决定 3） | 门禁：`:app:verify<Variant>SettingsWriters` 查编译后的 class（App 每个 variant 的，加上链进 App 的项目模块的），常量池里的方法引用指向下面的方法表就拒绝，只放过 App 自己的 `AndroidSecureSettings`，以及和它从同一个源文件（SourceFile）编出来的 `$` 类，链进来的模块里没有豁免；第三方库不扫。方法表：`Settings` 上全部公开的静态写入口（三张表的各个 `put*`、`System.putConfiguration` 和两个已废弃的 `set*`），它们父类 `Settings.NameValueTable` 的 `putString`，`ContentResolver.call` 和 `ContentProviderClient.call`。早提示：detekt `ForbiddenMethodCall/secureSettings`，同一张表，查 App 的 main、debug、release 源码，以及链进 App 的 privileged 源码（main、debug、release），只有 `SecureSettings.kt` 除外；`@Suppress` 只压得住它，压不住门禁。测试照样能布置设置。detekt 只读 Kotlin，`verifyKotlinOnly` 拒绝 app 和 privileged 的 Java 源文件。已知缺口：通用的 `insert/update/delete/bulkInsert/applyBatch` 分不出 URI；反射和 JNI；第三方库；App 里别的目录或源集另一个也叫 `SecureSettings.kt` 的文件取名 `AndroidSecureSettings$…`（detekt 仍报） |
| App 里不对无障碍节点调 `AccessibilityNodeInfo.recycle()`：读屏会留住同边界的同类容器和直接在它们下面的节点，和后面几屏的比（phase1 §3.3）；API 33 以前，回收的节点会被当成别的节点再发出来 | detekt `ForbiddenMethodCall/recycledNodes`，查 App 的 main、debug、release 源码 |
| 判别分支用 sealed + 穷尽的 `when`，不写 `else` 兜底 | 编译器 + detekt `ElseCaseInsteadOfExhaustiveWhen` |
| 跨边界的 id 用 `@JvmInline value class`（`TaskId`、`SessionId`、`SnapshotId`、`ToolCallId`），不用裸 `String` | 人工 review；code-review 技能列为必查项 |
| **只在边界做校验**：模型输出的工具 JSON、配置、文件、Binder/IPC、网络。同进程内有类型的值信任编译器 | 人工 review |
| **配置错误要大声失败**：在加载时校验，不静默跳过；可调参数是带校验的配置字段，不是散落的 `DEFAULT_*` 常量 | 人工 review + 配置加载的单测 |
| 不允许空 `catch`。`catch` 必须给错误命名并说明原因，`try` 只包一条语句；协程里不能吞掉 `CancellationException`（DSH-Android 踩过这个坑） | detekt `EmptyCatchBlock`（不允许任何名字豁免）、`SwallowedException`、`TooGenericExceptionCaught`、`SuspendFunSwallowedCancellation`（检查 `runCatching` 包住挂起调用） |
| UI 文案走 `stringResource`，Compose 里不写字面量 | Android Lint `HardcodedText` 设为 error；Compose 部分加一个自定义 detekt 规则（`Text("…")` 字面量，M1 有 UI 代码时加） |
| 格式统一 | Spotless + ktlint；`.editorconfig`；文件以恰好一个换行结尾（`git diff --cached --check`） |
| **正则在 JVM 和 Android 上读法相同**（Android 的 java.util.regex 是 ICU）：空白写成 `core.text` 的 `[$UNICODE_SPACES]`、`[^$UNICODE_SPACES]` 或 `[$ASCII_SPACES]`，数字写 `[0-9]` 或 `\p{Nd}`，词边界写环视；不用 `\s \d \w \b` 这类预定义类、一般类别以外的 `\p{…}`、POSIX 类、`.`、`$`、`\Z`、内联标志和大小写折叠、多行选项；字面的 `{` `}` 要转义（`}` 在 Android 上是语法错误） | build-logic `verifyRegexPortability`（`check` 的一部分）：读 main、debug、release 源码里的每个正则（`:eval` 不读：它只在电脑的 JVM 上跑，没有模块能依赖它，进不了 APK），模式只能由字面量和字符串常量拼成。**读哪些**：`Regex(…)`、`toRegex()`、`toPattern()`、`Pattern.compile(…)`、`Pattern.matches(…)`、`String.matches("…")` 和 `Scanner` 的模式参数，字符串模板 `${…}` 里的代码也读。`Scanner` 的 `hasNext`、`next`、`skip` 不看接收者是什么：只要带一个参数，后面也没有 trailing lambda，就当成 Scanner 的模式；参数只是一个不带符号、以数字开头、可以带小数部分的字面量（`skip(1)`、`skip(0x10)`、`skip(1L)`、`next(1.5)`、`next(1e3)`）时不算；其他写法都照样当模式读，读不出就保守地报 unresolved，包括数后面还有别的（`next(0.toString() + p)`、`skip(2 * 1024)`）、以小数点开头的 `.5`、指数带正负号的 `1e-3` 和 `1e+3`、一元的 `-1`，以及反引号里的名字（`` next(`1`) ``、`` next(1.`2`) ``）；`useDelimiter`、`findInLine`、`findWithinHorizon` 读第一个参数。没写接收者的调用（`with(scanner) { next(p) }`、扩展函数里的 `next(p)`）按同样的规则读，`String.matches` 除外（见下面的已知限制）；同一个文件声明了同名的 `fun` 时，模式读得出来照样检查，读不出来不报 unresolved（见下面的已知限制）。对这些调用的引用（`::Regex`、`scanner::next`、`Pattern::matches`）读不出，`String.matches` 的引用除外（见已知限制）。**常量**：函数外声明的 `const val`，在同一文件、同一个包或导入里能看到，也可以用对象名限定；同一个文件里函数外的 `val` 也算，别的文件里不是 `const` 的 `val` 读不出。同一文件里同名的参数、局部变量、lambda 和循环变量会让这个名字读不出，`var`、可覆盖的 `val`、带 getter 的 `val`（`get() = …`、`get() { … }`，前面可以有修饰符和注解，包括 `@[…]`）和其他写法的值也读不出。选项要写成 `RegexOption.X`、`setOf(…)` 或 `Pattern.X or …`。给正则类起别名的 `typealias`、改名的 import 也会报出。**代价**：任何类的 `hasNext`、`next`、`skip`，只要带一个读不出的参数就报 unresolved，例如 `input.skip(n)`、`input.skip(2 * 1024)`、带类型参数的声明 `fun <T> next(x: T)`，以及接收者可空或带类型实参的声明（`fun Scanner?.skip(`、`fun List<String>.next(`）；`w.next(k) { … }` 这种跟 trailing lambda 的不报；同一个文件声明了同名 `fun` 时，它自己带字面量的调用也按 Scanner 的模式查，例如 `next("a.b")` 报 `.`。碰到误报，改名（EchoGuard 的 `Window.next` 就改成了 `feed`），或者在 `exceptions.txt` 里给这个文件写一条 `unresolved`，带理由。canary 在 `config/regex-portability/canary/`，每一行都要报出东西；例外写在 `config/regex-portability/exceptions.txt`，每条带理由，用不上的条目也会失败 |
| 不提交密钥，fixture 和截图不含真实隐私 | gitleaks（pre-commit + CI）；fixture 一律来自测试账号（§3.2） |
| **模型可见 ⟺ 已记录**：进入模型请求的内容都能从 session 日志重建 | 回放测试：用日志重建请求，与录制时逐字节比较（§3.2） |
| **主循环只能通过固定拦截点扩展**；改 `agent/` 包必须同时更新 `docs/design/phase1-architecture.md` §3.8 | 依赖测试 + PR 模板勾选项 |
| core 内部的依赖方向：agent 不认识具体能力，能力之间不互相引用 | Konsist 写的 `core` 包依赖测试 `PackageDependencyTest`，带会被拒绝的反例（规则见 ADR `2026-11-01-core-contracts`） |

`verifyRegexPortability` 读不到下面这些入口，里面的正则不会被检查，写的时候要自己按上表的规则写：
- `Scanner.findAll(…)`：没加进规则，因为 `Regex.findAll(input)` 也叫这个名字，加了全仓会多 13 处误报，其中 1 处在 shipped 代码里；
- `FileSystem.getPathMatcher("regex:…")`；
- 没写接收者的 `java.lang.String.matches(p)`（`with(s) { matches(p) }`），以及对它的引用（`::matches`、`s::matches`、`java.lang.String::matches`）。Kotlin 自己的 `String` 没有 `matches(String)`，这种写法要把类型显式写成 `java.lang.String`，还要压掉 `PLATFORM_CLASS_MAPPED_TO_KOTLIN` 才能编译，很少见。写出接收者的 `s.matches("…")` 照样检查；
- 没写接收者、同一个文件又声明了同名 `fun`、模式又读不出的调用：可能是那个 `fun` 的调用，所以不报 unresolved。例如同一个文件里有 `fun next(…)` 时的 `with(scanner) { next(p) }`，或者在 Scanner 上实现 Iterator 时的 `override fun next() = next(p)`，p 是参数。模式读得出来的（`next(SEP)`）照样检查。字符串模板 `${…}` 的代码里声明的 `fun` 不算这个文件声明的：同名的调用照样按 Scanner 的模式读，读不出就报 unresolved，例如 `"${run { fun next(s: String): String { return s }; next(input) }}"` 里的 `next(input)`。这是误报，碰到了就改名，或者在 `exceptions.txt` 里写一条例外。

detekt 的类型解析自己建分析环境，不加载 Kotlin serialization 编译器插件，看不到插件给同一源码集里 `@Serializable` 类型生成的成员：这种类型的序列化器写 `serializer<T>()`（`kotlinx.serialization.serializer`），不写 `T.serializer()`，否则 detekt 报编译错误，涉及的代码分析不准。别的模块编译好的类型不受影响。

detekt 的分析遇到编译错误时不失败：它只打一行 `There were N compiler errors found during analysis. This affects accuracy of reporting.`，接着做不完整的分析，Gradle 照样成功；detekt 2.0.0-alpha.6 没有让它失败的开关。CI 的 static 把 detekt 那一步的 Gradle 输出（`--console=plain`）交给 `scripts/ci/detekt-compiler-errors.sh`，N ≥ 1 的这一行出现就让这一步失败，打印这一行和它前面最近的 `> Task` 所在的任务；反例是 `scripts/test/detekt-compiler-errors-test.sh` 的合成日志。
- 从 build cache 取出（FROM-CACHE）或 UP-TO-DATE 的 detekt 任务这次没做分析，不打这一行，有错也看不到；`Detekt` 任务是可缓存的，main 上一次带编译错误的运行会把结果存进缓存。所以这一步传 `-Pphoneagent.ci.freshDetekt=true`：约定插件（`FreshDetekt.kt`）让每个 `Detekt` 任务（模块的 detektMain/detektTest/detektTestFixtures 和 Android 变体任务、两个 canary）不读也不存 build cache、不算 up to date，别的任务照样用缓存；这个属性只认 `true`、`false` 或不设，别的值配置时失败。本地不传，detekt 照旧可缓存。
- 脚本对日志里任务头带标记的 detekt 任务也报错（FROM-CACHE、UP-TO-DATE、SKIPPED，以及以后 Gradle 新加的标记；开关失效时不会悄悄放行）；NO-SOURCE（没东西可分析）和 FAILED（分析做了，Gradle 本身会让这一步失败）不算。Android 模块的 `detektMain`、`detektTest` 只是聚合任务，日志里有同模块的 `detektDebug` 或 `detektRelease` 时，它们的 UP-TO-DATE 也不算。

已知限制：
- 只认这一版的整行文案，Kotlin 自己的 `e:`、`w:` 和规则的发现都不看；**升级 detekt 时要核对这句文案**，变了以后脚本会静默放行；
- 本地的 `check` 不查。本地看到这一行，给该任务设 `debug = true`（`detekt { debug = true }`）就能看到每条诊断。

---

## 3. 测试体系

### 3.1 分层

| 层级 | 内容 | 何时跑 | 优先级 |
|---|---|---|---|
| L1 core 单测 | JUnit5 + kotlinx-coroutines-test；`FakeChatModel`（按剧本回复）+ `ScriptedScreen`（快照序列） | 本地 + PR | P0 |
| L2 会话回放 | §3.2 | 本地 + PR | P0 |
| L3 提示词金样 | 系统提示词、工具 schema、反馈文字的全文，与 L2 的边车文件共用 | 本地 + PR | P0 |
| L4 Android 单测 | Robolectric 测适配层（树转快照、格式化、PolicyEngine 与 Android 类型的接缝） | PR | P0 |
| L5 端口契约 | ScreenPort 和 IPrivilegedCore 的同一套用例在模拟器上跑 | 主干 | P1 |
| L6 真实 API | `e2e.yml` 分别运行 OpenAI 兼容 API 和 Anthropic Messages 的 `core` 端到端用例。缺 API key secret、端点或模型变量时，跳过对应套件并在运行摘要说明原因 | 目前仅手动触发（`workflow_dispatch`）。配置 secret 后再加主干、每日触发和缺 secret 时的失败检查 | P1 |
| L7 真机评测 | 任务 YAML，分调优池和保留池；在自建 runner 上接 USB 真机 | 每日 + 发版前 | P1 |
| L8 UI 截图 | Roborazzi | PR | P2 |
| L9 性能 | kotlinx-benchmark 测 core 的格式化和压缩；Macrobenchmark 测冷启动 | 主干 | P2 |

**覆盖率（Kover）**：
- `core` 按类统计，行覆盖 ≥ 90%；`core.policy`、`core.agent`、`core.protocol`（含 `core.protocol.http`）、`core.model.chatgpt` 要求分支覆盖 100%（安全判定、主循环、ToolServer 的边界校验和 ChatGPT 登录令牌的处理是最不能出错的地方）。
- `app` 不设门槛，只出报告。
- 豁免必须用注解 `@ExcludeFromCoverage(reason = "...")`，reason 不能为空，由测试检查。

**core 的测试替身（testFixtures）**：
- 位置是 `core/src/testFixtures/kotlin/dev/phoneagent/core/testing/`，由约定插件 `phoneagent.test-fixtures` 打开。里面有：
  - `FakeChatModel`；
  - `FakeTool`；
  - `InMemoryStoragePort`；
  - `TEST_WIRE`；
  - `idleAdbSession()`：一个什么都没连上的 `AdbSession`，只能拿着或者关掉；
  - `PRODUCT_OWN_PACKAGES`、`PRODUCT_OWN_LABELS`：手机上产品的 policy 认自己用的包名和标签（app 的 `productConfig`，各语言的 App 名和无障碍服务名）。app 的单测在 debug、release 两个变体上都钉住两边相等（`AppTasksTest`、`ReleaseProductOwnersTest`），两处任务装配（`AppTaskLauncher`、`AppClientLauncher`）交给装配的 config 也钉住（`AppTasksTest`、`AppClientLauncherTest`）；`ProductOwnersSourceTest` 按名字数 App 生产代码里给出它们的地方，绕得过，是评审后面的第二道；core 的 live 导入拿它们核对 `live.json`（§3.2）。
- 怎么用：
  - core 自己的测试直接用，和用 main 的类一样；
  - 别的模块的单测加一行 `testImplementation(testFixtures(project(":core")))`，app 已经加了；
  - 不要再把它们复制进别的模块。
- 放什么：只放别的模块的测试也要用的。只有 core 自己的测试用的（`ScriptedScreen`、金样工具、会话回放）留在 `core/src/test`。
- 规则：
  - 和测试一样，不受 explicitApi 约束，可以用 core 的 internal；
  - detekt 照样查，带类型解析（`detektTestFixtures`，在 `check` 里）；
  - Kover 不统计它们；
  - 上面两条接线由 `verifyTestFixturesWiring` 核对：`check` 直接或经别的任务（`verifyTestFixturesWiring` 自己的依赖也算）都不依赖本模块的 `detektTestFixtures`（按任务的完整路径认，别的模块的同名任务不算），或者 Kover 没有排除 testFixtures 源集，它就失败。它在 `check` 里，CI 的 static 也单独跑它。
  - 核对的是 `check` 声明的传递任务依赖（不含读取任务），不是这一次构建的执行计划：命令行用 `-x` 排除的任务照样算，只经 `finalizedBy` 接上的不算，这两种由 Gradle 另行调度，不在核对范围内。
  - `check` 依赖哪些任务，由 `readTestFixturesWiring` 的依赖在建任务图时读出来，交给 `verifyTestFixturesWiring`。读的时候哪个模块的 `readTestFixturesWiring` 都不进：两个模块的 `check` 各自经过对方的核对任务时，一边的读取不会套进另一边的读取里。
  - 读取任务用 `is ReadTestFixturesWiringTask` 识别。如果两个模块的 buildscript 类路径让不同的类加载器分别定义了该任务类，两边拿到的类身份就不同，类型检查认不出对方的读取任务。同一份约定 JAR 在两处声明时仍可能共享类身份。如果类身份不同、两边的 `check` 又各自经过对方的核对任务，两个读取会互相求值，Gradle 报 `Circular evaluation detected`。本仓库只经根 settings 的 `pluginManagement { includeBuild("build-logic") }` 加载一次约定。

### 3.2 会话回放测试（P0，最重要）

**为什么要做**：主循环、提示词、上下文压缩、安全判定的回归，都能在没有真机、没有 key 的情况下确定性地复现。这是 dsh 最有价值的工程做法。手机场景的不同之处在于，工具的另一端是设备，所以**设备侧也要回放**。代码在 `core` 的测试源集 `dev.phoneagent.core.replay`。

**fixture 结构**：
```
core/src/test/resources/sessions/<scenario>/
├─ scenario.json                录制方式（authored|live）、说明、模型和能力、task/start 的档位、
│                               和默认值不同的装配参数（含 tuning 覆盖）、policy pin、设备
├─ session.jsonl                事件溯源日志（phase1-architecture §3.9），归一化后
├─ requests.expected.jsonl      录制时模型收到的每个请求
├─ blobs/<sha256>               截图等大对象，文件名是内容的 SHA-256（可以没有）
├─ system-prompt.expected.md    边车：系统提示词全文
├─ tool-schemas.expected.json   边车：工具定义
└─ replay.override.json         可选：日志里没有的设备事实，和人为注入的故障
```
- `scenario.json` 用 kotlinx.serialization 严格读：未知键、缺键都失败。设备相关的值（surface、分辨率、dpi、ROM、App 版本、AppCatalog）只放这里，不进日志。policy pin 是录制时的 `RULES_VERSION` 和**完整**的 `PolicyTuning`（每个字段一项，不只是改过的）：默认值改了也会被比出来。
- `requests.expected.jsonl` 每行是一个 `ChatRequest`：`n`、`logSeq`（发出时日志最后一条记录的 seq）、`model` 和 `settings`（变化时才写，否则为 null）、`keep`（和上一个请求共有的前缀消息数）、`append`（其余消息）。为什么要存：`ReplayChecker` 证明"发出的 = 日志推出的"，事件比较证明"日志没变"，但两者都用当前代码推导；`deriveMessages` 或 `toRequest` 改了，它们照样通过，只有和录制时的请求比才看得出来。
- 比 `ChatRequest` 这一层，不比线路字节：`prepare` 的输出（wire 快照、钳制后的档位）本来就在请求里；线路字节是适配器在同一 `mappingVersion` 下的纯函数，由各适配器的线路金样覆盖；图片在请求里是内容哈希，比哈希一样严格。
- `replay.override.json` 的每条事实按（调用的 `{{call:n}}` token，这个调用的第几次端口调用）定位，计数时记录的和没记录的都算：`awaitChange` 的返回值（它从不进日志）、`frame` 返回 null、`snapshot`/`frame`/`awaitChange` 抛出或挂起、动作记成 `threw X` 时异常的 message、设备耗时 `delayMs`。`frame` 调用总能从日志里数出来（见下面 `ReplayScreen` 一条），所以 `frame` 的事实只标注那一次调用，不另占位置。

**回放怎么跑**：
- 装配：录制和回放都用产品装配 `core.assembly.assemble`，和 App 是同一个纯函数（ADR `2026-11-13-product-assembly`）。`ProductConfig` 取 scenario 的包名、名称和 tuning，其余配置用默认值；vision 取自 scenario 里模型的能力；scenario 的 `maxOutputTokens`、`reasoning` 叠加在产品的请求计划上（产品现在两者都不设）；没有 SurfaceManager。所以每个 fixture 的日志在 `task/start` 之后都有一条 `policy/rules`，事件比较会比到它，policy pin 另外单独比。
- `ReplayChatModel`：请求 n 的结局是 `logSeq_n` 之后、`logSeq_{n+1}` 之前（含）的 `assistant/message` 或 `assistant/attempt`。正常回复先把文字作为 delta 流出再原样返回；中断前缀加 `assistant/attempt` 是先流出前缀、再抛按 kind 重建的 `ModelError`（重建后的 message 必须和记录逐字相同，否则装载失败）；只有中断前缀、没有结局的，流出前缀后挂到被取消。`prepare(level)` 钳制后必须等于录制时的档位，返回录下的 wire。多出的请求报 "script exhausted at request #n"；结束时 `assertConsumed()`，少调用也失败。
- `{{fromRequest:REGEX}}`：只能是 `argsJson` 里一个完整的 JSON 字符串值，REGEX 按 JSON 转义写、至少一个分组；取实时请求全部文字（含工具结果里的）中最后一个匹配的第 1 组，作为 JSON 字符串插入，`argsJson` 其余部分逐字保留。写 fixture 时 `assistant/message` 恢复成模板。
- 用户一侧（`UserScript`、`SessionDriver`）从日志读出：`inbox/spliced` 的每条新增输入、`task/level-changed`、`task/stopped` 的 USER/LIMIT/SHUTDOWN/SERVER_CLOSED、`session/resumed`、对第 n 个提示的回答。输入和档位在回放日志写到录制时它前面那一条时给出（seq 必须正好相等）；停止的位置要退回到停止本身写下的记录（收尾的 CANCELLED、撤回的提示、被打断的回复、清空的 inbox）之前；回答在第 n 个提示进入等待时给出。ERROR 停止不给，看回放是否同样停下。装载即失败的：SurfaceManager 移屏失败的 hand-off（`FAILED`、`NOT_TAKEN_BACK`）、崩溃后的恢复（`session/resumed` 前面不是 `task/stopped`）、一次加多条输入的 `inbox/spliced`。
- `ReplayScreen`：每个调用一个队列，当前调用从回放日志推出（最后一条点名了某个调用、且它还没有 `tool/result` 的记录）。每次端口调用的方法必须和录制时一致；`act`、`launch` 还要比 `UiAction` 和 `on`、或 `LaunchTarget`。不一致就当场失败，并记进结束时的检查。快照的 fingerprint 和 quality 用当前的 analyzer 重算（quality 影响自动附图，是模型可见的；改 analyzer 要 refresh fixture），diff 按录制值给。设备耗时在虚拟时间里 delay。带帧的 observe：端口上的顺序是 S、`frame`、S2，日志里是 S、判定、S2、判定，帧留下时最后才有 `screen/frame{snapshotId = S}`。runtime 只在记下 `screen/judged` FRAME_PRECHECK SHOWN 之后抓帧，所以每条这样的判定就是一次 `frame`，排在 S 和 S2 之间。有 S 的 `screen/frame` 就给这一帧；没有（runtime 丢掉了：S2 被扣下、换了 App、框对不上、S2 读失败）就给 null。runtime 拿到 null 和丢帧走同一条路，日志和工具结果都不变。
- 断言（全部收集，一次报出）：
  - 请求文件逐字节一致，加上每次请求的 `ReplayChecker` 严格检查；
  - 判定序列一致：每条 `policy/verdict` 和 `screen/judged` 的完整 data，Confirm 的卡片和原因也在内；`scenario.json` 的 `rulesVersion`、`tuning` 和当前值严格相等，判定序列变了而版本没变时单独提示"没升 RULES_VERSION"；
  - 事件序列一致（两边都解码、用当前编解码器重写、再归一化）；
  - 两个边车文件一致（由第一个请求渲染，写法和 prompt-surface 金样相同）；
  - 脚本、设备队列、override、外部输入全部用完。
  - 不一致的文件留在 `core/build/session-actual/<scenario>/`，失败信息里给出第一个不同的请求或记录和它的 JSON 路径。

**三种模式**（Gradle 属性 `-PsessionSnapshot=`，由约定插件 `phoneagent.session-replay` 解析并传给 `:core:test`）：
- `replay`：默认，CI 只跑这个。取值非法，或 `CI=true` 时不是 `replay`，在配置阶段就失败。
- `record`：跑录制来源并写出新 fixture。来源有两种：JVM 上的 authored 场景；从模拟器上用真模型跑的调优池日志导入的 live 会话（模式 B，`-PliveSession`、`-PliveName`，导入器 `LiveLogSource`，命令见 `.agents/skills/record-session/SKILL.md` §2；`live.json` 写明 APK 构建时的 git commit，约定插件用 git 比它和当前检出，`core/src/main` 有差异就不导入，App 自己的包名和标签可能的来源文件（`LiveBuildSource.OWNERS`：各构建脚本、`settings.gradle.kts`、`libs.versions.toml`、全部约定插件、任何一层的 `values*/`、`AppTasks.kt`、`ProductOwners.kt`，整文件比）有差异或找不到也不导入，被这两条拒了就在那个 commit 的检出里导入，录出来的 `scenario.json` 也记下这个 commit）。live 来源另有四条规则：`live.json` 的装配要是这次运行的，自己的包名和标签必须和手机上的产品用的完全一样（日志不记它们，app 的单测在两个变体上把 `productConfig` 钉在 core testFixtures 的常量上，§3.1；常量是检出的，等于手机那次构建的前提是 APK 从过了门禁的提交、在干净的检出上构建，`live.json` 记的就是它，再加上面比来源文件；工作区有改动时打的 APK、git 被告知不看的文件不在比对之内，依赖 AAR 在别的设备限定符下的名字和源码规则认不出的给法钉子钉不住），调优参数必须和日志里每条 `policy/rules` 记的一样，日志里没有 `policy/rules` 也不导入；手机日志里有被扣下的屏（`screen/judged` WITHHELD），或者有没人判过、但用这份装配按 runtime 判工具读屏的办法补判会被扣下的屏（批准后的复核屏、转交或恢复后的读屏、动作前重判的读屏、判定前被打断的读屏），就不导入，日志存的是这一屏的全文，fixture 会原样留下，只留屏头又回放不了（回放要在完整屏上重判）；JVM 上重跑出来的 `session.jsonl` 归一化以后，必须和手机日志归一化以后逐行相同；本次运行的 key 在日志里或 fixture 里有一处，就失败。跑完自动归一化，先写到 `core/build/session-record/<scenario>/fixture/` 暂存，在那里用 gitleaks 扫描；扫描干净才搬进 `src`。扫出泄漏或 gitleaks 自身出错时，`src` 一个字节都不动。本机没装 gitleaks 时，authored 且没有密钥的来源只警告（清单里写"未扫描"，CI 扫全历史兜底），`recording: live` 或带 `secrets` 的来源直接失败。同时生成一份**人工隐私审查清单** `core/build/session-record/<scenario>/privacy-checklist.md`（不提交；截图、通讯录、聊天内容只允许来自测试账号）。
- `refresh`：无 key。用 fixture 里的模型回复、设备事实和外部输入跑一遍，先要求"走了同一条路"（模型和设备的脚本、外部输入都恰好用完，铁律 1 严格检查通过），再就地重写日志、请求文件、边车和 policy pin；模型回复和设备事实永远不会被它改掉。它不碰 prompt-surface 金样和 loop 金样：三者共用比对和接受的写法，各自一个接受开关。
- `record` 和 `refresh` 只跑回放测试，并且不进缓存、不算 up-to-date（它们写 `src/`）。

**归一化**（每个数值字段和 id 字段的类别登记在 `core/src/test/resources/replay/normalized-fields.txt`，新字段没登记测试就失败）：
- N1 `time`、`createdAt` 置 0；
- N2 `approval/asked.expiresAt` 改成相对本条记录的时间；
- N3 `request/retry.delayMs` 置 0（含随机抖动）；
- N4 task、session、call、prompt 四类 id 按首次出现换成 `{{task:1}}` 这样的 token，回放时换成 `task-1`（SessionId 只允许 `[A-Za-z0-9._-]`）；SnapshotId、元素 ref、BlobRef、provider、model、seq 引用、opaque、providerMetadata 不换；文字和 JSON 参数一律不改；
- N5 录制时把本次用到的 key 换成 `{{credential:n}}`（原样、转义一层、转义两层都换）；**每种模式**装载 fixture 时都检查，出现 `sk-`、JWT、`Bearer` 形状的文字就失败；
- N6 设备相关的值放进 `scenario.json`；
- N7 恢复 `{{fromRequest:…}}` 模板。

归一化器的锁定测试：模型可见的每一类改动（文字、参数、工具名、结果、两个调用的结果互换、两个不同的 id、header、压缩范围、opaque、图片……）归一化后仍然不同，每种一个测试；交换律（先归一化再 `deriveMessages` 和反过来逐字节相同；在每个 fixture 上，也在 `SessionSamples` 的每个位置上，含压缩、reasoning 截断、图片、side 请求，以及 wire header 里带密钥的 N5）；字段登记表完整；会丢值的类别（time、duration、expiry）只有 N1–N3 这四个字段，清单钉死在测试里，再加一个要在这里写理由（没进 fixture 的字段被改成丢值类别，回放也看不出来）。

**现有 fixture 守护的路径**（都是 authored，每个场景的 KDoc 写全它守护什么，见 `AuthoredScenarios`）：
- `observe-tap`（Anthropic 协议）：读屏，用 `{{fromRequest:…}}` 从屏上取 ref，再点击。
- `refused-and-moved`（Anthropic 协议）：三种不带新屏的结果各进一次下一个请求：按旧屏编号的坐标点按被拒绝（`call.stale_screen`），原地的滑动被当点按拒绝（`call.swipe_in_place`），这两次设备都没动；按最新一屏的 ref 点按时目标已经变了（`StaleRef` MOVED），设备也没动。
- `swipe-stale`（Anthropic 协议）：向上滑会话列表，端口发现起点那里已经变了（`StaleRef` MOVED），设备没动；结果按这次滑动和起点坐标说明（滑动不带 ref），不给新屏，模型重新看屏。
- `confirm-send-approved`（OpenAI Responses）：外发要确认，用户批准，再复核重读的屏 S′。
- `refused-finance-app`（Chat Completions）：打开金融 App 被硬拒绝，设备没动。
- `cold-launch-not-restarted`（OpenAI Responses）：cold 启动没有确认进程已经重启，结果带 `OutcomeNote.NOT_RESTARTED`，状态行告诉模型没有确认重启、原来的状态可能还在；守护这条说明经过日志、回放的端口和从日志重建的请求。
- `anthropic-thinking`：Claude 路径，带 thinking 块和 compaction 块、服务端压缩设置、非默认的 maxOutputTokens 和档位。回复流到一半断网，同一步重试，断掉的前缀只给界面看；签名过期，默认恢复链写 `context/reasoning-dropped`，重试时去掉截止那条回复的 thinking。
- `cart-cautious`、`cart-autonomous`：谨慎和自主两档下的 DELETE 和 SPEND（带金额）；自主档删除不问。
- `steer-mid-reply`：回复流到一半被 steer 打断，前缀和 steer 进入下一个请求。authored 刺激带 `after`，就在回复流出的时候给出。
- `prune-responses`（OpenAI Responses）：客户端裁剪真的生效。主模型能看图、窗口 10 000，五次带截图的 observe，第五条回复报的输入超过窗口的 60%；下一步先写 `compaction/start`、两条 `compaction/prune`、`compaction/end`，下一个请求里最早两条结果的截图和界面换成占位，后三条原样（默认各留 3）。
- `prune-anthropic-append-only`：同一段会话走 Anthropic。裁剪记录照样写，但每个请求都只在前一个后面追加，没有占位（`AGENTS.md` §3 铁律 7）。如果在 Anthropic 请求里应用客户端裁剪，这个回放会失败。
- `late-page-new-app`（Chat Completions）：点按以后，别的 App 的页面在稳定以后才出来。见 `docs/design/phase1-architecture.md` §3.3 的"点按和 ENTER 多等一个窗口"。端口第一次读回还是旧屏，等到窗口事件后重读，返回 NEW_APP 和重读的那一屏 s3；这个结果就是设备事实。锁定 `screen/action`、对 s3 的 `screen/judged`、工具结果（新 App 的整页）和下一次请求。app 的 JVM 测试照旧管事件时序。
- `late-read-unfinished`（Chat Completions）：点按后首读没有变化，之后来了窗口事件但没来得及重读，结果带 `OutcomeNote.LATE_READ_UNFINISHED`，状态行不说"画面没有变化"，模型随后重新看屏；守护这条说明经过日志、回放的端口和从日志重建的请求。效果不是"没有变化"时（比如页面留在用户的主屏）状态行照常说效果、note 跟在后面，由 prompt-surface 金样守护。
- `rejudged-before-tap`（Anthropic 协议）：执行前重新裁定（`docs/design/phase1-architecture.md` §3.8）。在订单页上点"查看订单"判 Allow，端口执行前读的那一屏上同一个按钮变成"立即支付"（SPEND，要问）：不执行，结果是 `StaleRef` REJUDGED 带那一屏，不问用户；模型在那一屏再点，付款带金额来问，用户拒绝。守护 `policy/rejudged` 和它的回放，以及执行时判得不同的调用只能经新的调用到达设备。
- `stable-after-withholding`（Chat Completions）：`phone_wait` 等画面稳定，先读到被扣下的一屏（`hard.finance_app`，WITHHELD），快到期时才出来可以显示的一屏，来不及确认稳定；结果是 ERROR，说期间有画面不能显示、恢复后没来得及确认稳定，并给出可以显示的那一屏。
- `send-unverifiable-approved`（Chat Completions，自主档）：在辅助功能读不进去的聊天页上发送（页面稀疏、没有草稿框），绑定不了发出去的内容（`docs/design/policy-rules.md` §6.5）。自主档本来不问发送，这里照样问，卡片标明核对不了；用户批准，重读的 S′ 同样绑定不了、卡片相同（Allow），端口点按前的读屏也一样。守护 `policy/verdict` 和 `approval/asked` 里的标记，以及批准了的不可核对发送会执行。
- `own-app-refused`（Chat Completions，主屏）：任务从本 App 自己的聊天页开始。observe 时整屏被扣下，结果给 `hard.own_app` 的提示（用 phone_launch 打开别的 App，或者请用户离开）；在这一屏按坐标点按，policy 以 `hard.own_app` 拒绝，设备没动；按返回，policy 放行、端口在本 App 的窗口上拒绝，没有读回，结果扣下端口的原因、让模型 phone_observe；模型按提示用 phone_launch 打开微信。守护这三处模型读到的文字；端口的原因只在日志里，和 app 端口的文字由 core 测试共享件里的 `PortTexts` 和 app 测试一起对住。
- `launch-refused-page`（Chat Completions，后台屏）：模型打开一个链接，它指向的页面它的 App 不让别的 App 打开，端口按类别拒绝（`LaunchRefused` NOT_EXPORTED），没有读回。没有放行的屏，结果照样说出类别，并让模型先用 phone_launch 打开 App 再进去；模型照做，打开了 App。守护按类别拒绝的启动经日志、回放端口和由日志重建的请求到达模型的文字；哪个助手的码给哪个类别由 app 的测试对住。
- `swipe-sampled-slower`（OpenAI Responses，主屏）：翻照片要滑动；计划时主屏每 16 ms 发一个滑动的点，执行时变成 66 ms，端口不做这次滑动（`Failed`，固定原因，读回内容不变、带更慢的采样、差分为空）；读回被显示，所以原因和"没有可见变化"进了下一个请求；模型按读回再滑一次，做成了。原因的文字同样由 `PortTexts` 和 app 测试对住。
- `send-partly-read-stale`（Chat Completions，自主档）：在读不全的窗口上按 ref 发送（`docs/design/policy-rules.md` §6.5），规则照样要问；出卡前端口说这一按会判过期（UNRELIABLE），不出卡，模型拿到过期结果；它重新看屏，这次窗口读全了，自主档发送不问、做成了。守护出卡前端口的回答在回放时从日志推出来（有过期结果、没有 `tool/started` 的调用），以及端口不会做的点按不问用户（`docs/design/phase1-architecture.md` §3.8）。

**尚无 fixture 的路径**（回放这一层没有守护：单测各有覆盖，但没有请求文件能对上）：
- 带 Replace 的 `compaction/summary`：core 里还没有生产者。`compaction/prune` 由第一个生产者 ContextPrune 写入，`prune-responses` 守 OpenAI 路径上的裁剪，`prune-anthropic-append-only` 守"Anthropic 路径不做客户端压缩"（铁律 7）。
- `ask_user`（`question/*`）和 `hand_to_user`（`handoff/*`）：还没有对应的回放 fixture。SurfaceManager 移屏失败的 hand-off 装载即失败。
- 被扣下的屏（`screen/judged` WITHHELD）、`side/*` 请求。被扣下的屏只能写成 authored 场景，live 导入拒绝带它的日志，没人判过但补判会被扣下的屏也一样。带帧的 observe（vision、`screen/frame`、blobs）只有 `prune-*` 两个 fixture 走过，都是放行的屏、同一张两字节的图。帧的端口顺序和丢帧由 `RecordingRoundTripTest` 守护。
- 停止、关闭和恢复（`task/stopped`、`session/resumed`）、中途切换档位、inject 输入：驱动支持，`SessionDriverTest` 覆盖了，但还没有 fixture。
- live 录制：导入器有了，往返测试把 authored fixture 当成手机日志导入，逐字节得到原样（只有 `recording`、commit 和自己的包名、标签不同：`live.json` 里写的是手机上产品用的）。手机日志给不出的（等画面稳定的 `phone_wait`）、带被扣下的屏的、带补判会扣下的没人判过的屏的除外：这些只核对拒绝信息里有对应的原因；还没有从调优池会话导入的 live fixture。
- 电脑驱动的任务（EXTERNAL）：还不能回放。`ReplayHarness` 走产品装配（`assemble`），和电脑任务的 `McpInstructions`、列给电脑的工具对不上。

**原则**：修 fixture，不修归一化器。任何非平凡的、模型可见或用户可见的改动，**同一个 PR 里**就要更新相应的 fixture（`record-session` 技能列出要跑的命令）。

---

## 4. 本地钩子（P0，lefthook）

**原则**：本地快，CI 全。

| 钩子 | 做什么 |
|---|---|
| pre-commit | 有 Kotlin/kts 暂存时跑 `spotlessApply` 并重新暂存；`git diff --cached --check`；`gitleaks git --staged`（本机没装 gitleaks 时提示并跳过，CI 兜底） |
| pre-push | `./gradlew :core:compileKotlin :core:detektMain --offline`，控制在 1 分钟内 |

**选择性检查**：由 `.agents/skills/pre-push-checks` 指导。先看变更面，再挑最小的检查集。不默认跑全量，也不为了 push 重复跑已经通过的检查。

---

## 5. CI（GitHub Actions）

所有 workflow 的共同约定：
- 默认 `permissions: contents: read`；
- `concurrency` 设 `cancel-in-progress`；
- `gradle/actions/setup-gradle` 在 PR 上只读缓存；
- 带 secret 的 workflow **只用 `pull_request` 或 `push` 触发，不用 `pull_request_target`**。

| Workflow | 触发 | Job | 优先级 |
|---|---|---|---|
| `ci.yml` | pull_request、push main、手动 | `static`（spotlessCheck、detektMain/detektTest/detektTestFixtures（带 `-Pphoneagent.ci.freshDetekt=true`，detekt 的分析每次都真跑、不用缓存；输出交给 `scripts/ci/detekt-compiler-errors.sh`，分析报了编译错误、或者有 detekt 任务没真跑，这一步就失败，见 §2；脚本自己由 `scripts/test/detekt-compiler-errors-test.sh` 用合成日志测；这一步的退出码先取 Gradle 的，再取写日志的 tee 的，最后取脚本的，`scripts/test/ci-static-step-test.sh` 从 ci.yml 抽出这一步、对假 gradlew 跑）、detekt canary、`verifyTestFixturesWiring`、`verifyRegexPortability`、app 和 privileged 的 `verifyKotlinOnly`（没有 Java 源文件）、`verifyCiRunsChecks`（任何模块的 `check` 直接依赖的 verify 任务，都要在 `all-checks-passed` 等着的 job 里有一条 run 命令点名）、Android lint、`scripts/test/start-helper-test.sh`（用假 adb 测 `start-helper.sh`）、`scripts/test/usb-start-script-test.sh`（用假的手机命令测 USB 兜底脚本和界面给的命令；CI 装 mksh、用 `USB_START_SHELL` 指定它跑，装不上重试一次，还不行这一步失败）、`scripts/test/protocol-base-ref-test.sh`（用临时 git 仓库测 `protocol-base-ref.sh`）、gitleaks 扫全历史）· `core`（core 和 eval 的 test、`koverVerify`、`koverVerifyCritical`，core 的会话回放，build-logic 测试）· `app`（assembleDebug + debug 变体的 Robolectric 单测 + release 变体只跑 `src/testRelease` 里 release 与 debug 差异的检查 + 两个变体的类边界检查 `verify<Variant>ClassBoundaries` + 两个变体的写设置检查 `verify<Variant>SettingsWriters`，含链进来的模块）· `privileged-build`（构建 dex + 单测，`verifyPrivilegedProtocol` 检查 AIDL 版本常量）· **`all-checks-passed`**（汇总以上 job：failure、cancelled、skipped 都判红；**唯一的必过检查**） | P0 |
| `main.yml` | push main | ci.yml 的全部内容 + 模拟器端口契约测试（API 34/35/36，`reactivecircus/android-emulator-runner`）+ 构建未签名的 release 包 | P1 |
| `e2e.yml` | 每日定时 + 手动 | 真实模型 API 测试；secret 为空时直接判红 | P1 |
| `eval.yml` | 每日定时 + 手动 | 自建 runner 接 USB 真机跑保留池，产出 `summary.md` 和 `metrics.json`；成功率下降超过阈值就标红 | P1 |
| `release.yml` | 手动触发，只接受 `v*` tag | 见 §6；走 environment `release`，需要人工审批 | P0（M2 前） |
| `dependabot.yml` | 每周 | gradle 和 github-actions 两个生态；设 cooldown（新版本冷却期），自动打标签 | P0 |

**分工**：PR 负责合并判定，主干负责完整性参考。CI 从不写仓库。

---

## 6. 版本与发布（CD）

**版本号**
- `gradle.properties` 是唯一来源，`versionName` 用 semver，例如 `0.3.0-alpha.2`、`0.3.0-rc.1`、`0.3.0`。
- `versionCode` 由公式计算，保证单调递增：`M*1_000_000 + m*10_000 + p*100 + s`。其中 `s` 的取值是：alpha 为 0–29，beta 为 30–59，rc 为 60–89，正式版为 99。有对应的单测。

**发布流程**
1. 本地运行 `./gradlew bumpVersion`，提交 release PR。
2. release PR 合并后，**人工**打 `vX.Y.Z` tag。
3. 手动触发 `release.yml`，经 environment 审批后依次执行：
   1. 用 secrets 里的 keystore 构建签名 APK（arm64-v8a；x86_64 只给开发用）；
   2. `apksigner verify --print-certs`，**核对证书指纹等于仓库里记录的指纹**；
   3. **验证打包产物**：在模拟器上安装 release APK，拉起 helper，跑一次冒烟测试（对应 dsh 的"装进临时项目跑一遍"）；
   4. 生成 SHA-256 和更新清单 `latest.json`，内容包括 versionCode、versionName、url、sha256、证书指纹、最低系统版本、渠道（stable/beta）；
   5. 创建 **draft** GitHub Release，附上 APK、SHA256 和清单；人工检查后再发布。
4. **可以安全重跑**：同一个 tag 已经有 Release 且产物哈希相同 → 跳过；哈希不同 → 失败（用来抓"改了代码没升版本"）。

**App 内更新**
- 只读取 GitHub Releases 上的清单；**只接受更高的 versionCode，禁止降级**。
- 安装前校验：SHA-256、包名、签名证书与当前安装的一致；系统安装器还会再验一次签名。

**特权助手与版本错配（必须遵守）**
- helper 是从 `base.apk` 加载的，**App 更新后，旧的 helper 进程可能还在运行旧代码**。
- 交接时比对 `protocolVersion` 和 APK 的 versionCode；不一致就让旧 helper `releaseAll()` 并退出，再重新拉起。
- CI 检查 AIDL 版本常量：改了 AIDL 文件就必须升版本号。实现如下。
  - `privileged/protocol-history.txt` 是只追加的 `<版本号> <指纹>` 列表；指纹是所有 `.aidl` 文件按相对路径、按 AIDL 词元算的 SHA-256（去掉注释和词元之间的空白，字符串常量原样保留），所以只改注释或排版不算协议变更；
  - `:privileged:verifyPrivilegedProtocol`（挂在 `check` 上，CI 的 `privileged-build` 也单独跑）要求最后一行等于当前的 `PrivilegedProtocol.VERSION` 和当前指纹，失败时直接给出要追加的那一行；
  - AIDL 的 1–4 号事务（`protocolVersion`、`identity`、`releaseAll`、`shutdown`）永久冻结，任何版本的 App 都能让任何版本的旧 helper 释放并退出（phase1-architecture §3.5）。这四条的完整声明（返回类型、方法名、参数、`oneway`、事务号）写死在检查器里（`PrivilegedProtocolCheck.FROZEN`），AIDL 里少了或改了任何一条都失败，升版本也不行；
  - history 只追加：CI 的 `privileged-build` 传 `-PprivilegedProtocolBaseRef=<基线 sha>`（`pull_request` 用 `pull_request.base.sha`，`push` 用 `before`；基线不在 clone 里时 `scripts/ci/protocol-base-ref.sh` 按 sha 补拉，补拉不到就失败），检查器用 `git show` 读出基线的 history，要求它是当前 history 的前缀；基线里没有这个文件就当作空前缀。属性只接受完整 sha，分支名和短 sha 会被拒绝（它们会移动，任务却会按 up-to-date 跳过）。**这一项只在 CI 上做**：本地不传这个属性，只跑上面几项。

**签名密钥**
- release keystore 离线保存两份。CI 只通过 environment secret 使用它。
- 启用 APK Signature Scheme v3，保留日后轮换密钥的能力。

---

## 7. 轻量治理

| 项 | 做法 | 优先级 |
|---|---|---|
| PR 模板 | 三节：Motivation（关联 Issue）/ Changes / Testing（每种验证方式附证据：命令输出、回放 diff、真机录屏）；外加勾选项"改了主循环 → 已更新架构文档""改了模型可见内容 → 已更新回放 fixture" | P0 |
| 标签 | 只用 `kind/*`（feat/fix/refactor/docs/infra/test），不强制 area | P0 |
| ADR | 需要长期保留的决策理由，写进 `docs/adr/`，"Alternatives considered"必填；机械性改动不写 | P0 |
| postmortem | 只给"微妙、系统性、重新排查代价高"的问题写；固定章节：摘要 / 影响 / 时间线 / 根因 / **为什么测试没抓住** / 新增的防护 / 教训 | P1 |
| 持久化变更 | Room 导出 schema + `MigrationTestHelper`；session 日志格式升版本时，旧版本的 fixture **永不改写**：新版本的 fixture 只由 `./gradlew :core:generateSessionFormatFixture` 生成，它拒绝覆盖已有的版本目录；落盘的 enum 和判别名登记在 `session-format/format-names.txt` | P1 |
| 升级指南、CHANGELOG | 先用 Release notes 代替；有外部用户和配置项之后再加升级指南 | P2 |
| 不采用 | 基于 blame 的加权审批、Issue 策略机器人、强制堆叠 PR、双语配对门禁 | — |

---

## 8. 与 AI 编码代理协作

**AGENTS.md 的骨架**（每条 1–3 行，链接到它的归属文档）：
1. 项目一句话说明和模块地图；
2. 常用命令：build / test / 回放录制 / 评测；
3. 架构铁律：
   - 模型可见 ⟺ 已记录；
   - 只通过拦截点扩展主循环；
   - 安全判定只在 PolicyEngine；
   - 不向模型暴露任意 shell；
   - 每次工具调用都带 taskId；
4. 编码规范：只列 §2 里机器检查不了的那几条；
5. 测试义务：什么改动要更新什么 fixture；
6. 隐私：fixture、截图、日志只用测试账号；不提交密钥。

**技能**（`.agents/skills/`）：

| 技能 | 用途 | 优先级 |
|---|---|---|
| `pre-push-checks` | 按变更面挑最小检查集 | P0 |
| `code-review` | 必查项：taskId 贯穿、取消语义、只在边界校验、模型可见内容进日志、PolicyEngine 绕过风险、隐藏 API 的降级路径 | P0 |
| `add-tool` | 新增工具的流程：schema → RiskClass 和 PolicyEngine 分类 → 展示函数 → authored 场景并 refresh 全部 fixture → prompt-surface 金样 | P0 |
| `record-session` | 什么时候 record、refresh 或改 authored 脚本；回放失败怎么看；隐私审查；改了模型可见内容时要跑的全部命令 | P0 |
| `android-device-debug` | 真机或模拟器上调试 helper 和虚拟屏 | P1 |

**文档纪律**：
- 一个事实只有一个归属；
- 注释只写契约（行为、失败、时序、归属），不写推理过程；
- AGENTS.md 有字数上限，要加内容只能"搬走或压缩"。

---

## 9. M0 落地情况（2026-11-01）

| 项 | 状态 | 位置 |
|---|---|---|
| Gradle 约定插件 | ✅ `phoneagent.root / kotlin.jvm / android.application / android.library / quality / coverage` | `build-logic/convention` |
| 版本号公式与单测 | ✅ | `AppVersion.kt`、`AppVersionTest` |
| 静态检查 | ✅ Spotless + ktlint 1.8；detekt 2.0.0-alpha.6（带类型解析）；Android lint（警告即错误）；explicitApi + allWarningsAsErrors。ktlint、detekt 和 Android lint（AGP 默认在进程内跑 lint）都在 Gradle JVM 里启动 IntelliJ。ktlint 启动时把 JVM 级的 `idea.config.path` 设成临时值，原来为空就再清掉；detekt 和 lint 只在它为空时才设置，稍后再读一次。清空落在这两步之间时，detekt 报 "Could not find installation home path"，lint 报 "Could not find the installation home path"；之后复用同一个类加载器里 `PluginEnabler` 的任务都报它初始化失败。所以下面这些任务按类型共用一个 `maxParallelUsages = 1` 的 BuildService，不同时跑：Spotless 跑 ktlint 的任务（格式化、diagnose），detekt 的三个任务类型，AGP 交给 lint 执行的任务（分析；报告、修复和基线；库模块的注解提取）。已知限制：Kotlin 编译退回进程内执行时（显式 in-process，或连不上 Kotlin daemon 时的回退）也可能读写这个属性，这把锁不管；本构建默认用 daemon 编译 | `config/detekt/`、`InJvmIntellijLock.kt` |
| "至少一个会被拒绝的反例" | ✅ `verifyDetektCanary`；手动验证过 explicitApi、Kover 两条规则、detekt 在真实模块里都会拦截。Android 模块的 detekt 类型解析要带上本模块 javac 的输出（AIDL 生成的 Java 只作为 Kotlin 的源码出现，不在编译任务的 libraries 里）；`:privileged:verifyDetektCanary` 在这一点失效时报错 | `config/detekt/canary/`、`config/detekt/canary-aidl/`、`AndroidConventions.kt` |
| Kover | ✅ 每类行覆盖 ≥ 90%；`critical` 变体校验 policy/agent/protocol 分支覆盖 100%；`@ExcludeFromCoverage` 的 reason 由测试检查 | `CoverageConventionPlugin.kt` |
| 依赖可复现 | ✅ 校验文件 + 禁止动态版本 | `gradle/verification-metadata.xml` |
| lefthook、gitleaks、.editorconfig、.gitattributes | ✅ | 仓库根目录 |
| CI：`ci.yml` + `all-checks-passed`、Dependabot、PR 模板 | ✅ 2026-11-01 在 GitHub 上首次跑通（前两次失败暴露了校验文件的冷缓存和 aapt2 平台问题，见 ADR）；main 已设为必须通过 `all-checks-passed` | `.github/` |
| AGENTS.md + 技能 | ✅ `pre-push-checks`、`code-review` | `.agents/skills/` |
| 推迟 | `add-tool`、`record-session` 两个技能（对应的工具注册和回放设施在 M1 落地，先写会误导代理）；Compose 字面量规则（M1）；`release.yml`（M2 前）；`eval/` 模块（M1） | — |
