---
name: record-session
description: Use when a phone-agent change touches anything model-visible or user-visible (prompts, tool schemas or feedback text, the loop, policy, screen format), when a session replay test fails, or when adding a session fixture; says when to record, refresh or edit an authored script, how to read a replay failure, and the privacy review.
---

# Record and refresh session fixtures

规则在 `docs/design/engineering-baseline.md` §3.2，这里只写操作步骤。**修 fixture，不修归一化器**：归一化规则是封闭的，回放失败时要改的是 fixture 或产品代码。

回放测试是 `SessionReplayTest`（`core/src/test/kotlin/dev/phoneagent/core/replay/`），每个 fixture 目录一个动态测试；authored 场景在同一个包的 `AuthoredScenarios.kt`。

## 1. 选哪种做法

| 情况 | 做法 |
|---|---|
| 模型输入没变，只是产品输出变了（提示词措辞、工具反馈、事件内容、判定、`RULES_VERSION`、analyzer） | `refresh` |
| 新场景，或者场景的剧情（模型怎么回、屏幕上有什么、用户怎么答）要变 | 改 `AuthoredScenarios.kt`（新场景要加进 `ALL`），再 `record` |
| 真模型在模拟器上的调优池会话（模式 B） | `./gradlew :core:test -PsessionSnapshot=record -PliveSession=<拉回来的目录> -PliveName=<名字>`（见第 2 节）；必须做第 4 节的隐私审查 |

`refresh` 永远不会改模型回复和设备事实。如果改动让录下的模型回复不再合理（比如工具改名了），那是剧情变了，走第二行。

## 2. 命令

录制 authored 场景（重写 `ALL` 里的每一个；剧情没变的场景写出来和原来逐字节相同；`record`、`refresh` 只跑 `dev.phoneagent.core.replay` 包）：

```bash
./gradlew :core:test -PsessionSnapshot=record
git status core/src/test/resources/sessions/            # 新目录和改动都要审阅，然后做第 4 节
```

导入一个 live 会话（`LiveLogSource`）。目录里只能有 `live.json`（`LiveManifest`：pool、mode、emulator、说明、APK 构建时的完整 git commit（40 位小写十六进制的 SHA-1）、模型能力、assembly（自己的包名和标签写手机上产品用的，即 core testFixtures 里的 `PRODUCT_OWN_PACKAGES`、`PRODUCT_OWN_LABELS`；调优参数写日志 `policy/rules` 里记的）、device；必须是 UTF-8，且是 `LiveManifest.encode` 写出来的样子，逐字节相同）、手机上拉回来的 `session.jsonl`，有帧时再加 `blobs/`（导入目录本身和这些文件都不能是链接，`blobs/` 里只能是按 SHA-256 命名的普通文件，每个都要是日志里声明的那种图片：PNG、JPEG、WebP，按文件头查）。环境变量 `PA_EVAL_API_KEY` 里要有那次运行的 key，不要写在命令行上。要在有那个 commit 的 clone 里跑，`core/src/main` 和它一样，App 自己的包名和标签可能的来源文件也和它一样（build-logic 里 `LiveBuildSource.OWNERS` 列的：根目录、`app/`、`privileged/` 的构建脚本，`settings.gradle.kts`，`gradle/libs.versions.toml`，build-logic 的全部约定插件，仓库里任何一层的 `values*/` 目录（新加 Android 库模块要把它的构建文件加进 `OWNERS`），`AppTasks.kt`，`ProductOwners.kt`；整文件比，文案改了也算）。手机判屏用的是那次构建的名字，导入补判用的是检出的常量。两边相同的前提是：APK 从过了门禁的提交构建（debug、release 两个变体的 app 单测都过：它们把 `productConfig` 和两处任务装配实际拿到的 config 钉在常量上；另有一条按名字数的源码规则查 App 的生产代码里有没有别处给出别的包名和标签，它绕得过，是评审后面的第二道），在干净的检出上构建，`live.json` 记的就是那个提交。没比的：工作区有改动时打的 APK，git 被告知不看的文件（assume-unchanged、skip-worktree、被 ignore 的）。钉子钉不住的：第三方依赖的 AAR 在别的设备限定符下给的名字（App 自己各模块的名字只许写在 `values/` 和 App 读的语言目录里，有单测查），以及按名字数的源码规则认不出的给法。彻底的做法是运行时把有效的包名和标签的摘要记进日志，还没做。被 core 或这些文件的比对拒了，在 `live.json` 的 commit 上建一个 worktree 导入，再把 fixture 带回当前分支：

```bash
./gradlew :core:test -PsessionSnapshot=record -PliveSession=<拉回来的目录> -PliveName=<名字>
```

导入前先检查，不过就报 "not imported: …"，一次列出全部原因。live 的诊断（导入和录制都是）只由三样东西拼成：代码里写死的固定原因、导入和录制自己找到的位置（自己数的行和列、日志读者核对过顺序的 seq、`live.json` 的字段路径、附件序号）、计数。不从任何异常的信息或 cause 里取内容，也不从里面找 seq 或请求号；日志里没有经过校验的数值也不报（核对顺序以前的 seq、头部的格式版本、attempt 号，以及由它们算出来的值）：类型不认识只报行号，格式版本不支持只报头部和这个构建读的范围，attempt 接不上只报那条记录的 seq；不出现拉回来的目录、名字、目标目录和暂存路径，没有 cause，不会出现 key，也不复述日志或 `live.json` 的内容。要看具体是什么，按位置去拉回来的目录里查：key 出现在 `live.json`、日志或附件的字节里（附件只报第几个）；`live.json` 不是 JSON（不报位置）、不是 UTF-8 或者不是 `LiveManifest.encode` 写出来的样子（只报行和列）；保留池、模式 A、真机；手机上的构建和这个检出不同（"the phone's build and this checkout differ in core/src/main"，插件用 git 比 `live.json` 的 commit 和工作区；commit 不是本 clone 里的 commit（tag 名、tag 对象都不算）、不经 Gradle 跑也拒绝）；App 名字的来源文件和这个检出不同（"the app's own packages or labels may have changed since live.json's commit"，报改了几个文件；这些文件有一个在检出里找不到也拒，列表要跟着文件挪；和 core 那条一样，末尾是固定的 "import in a checkout of live.json's commit"，两样都不同时两条都报）；`live.json` 的装配不是这次运行的（自己的包名或标签和 App 的不完全一样，多一个少一个都算：手机上的产品总用 App 自己的包名和各语言的 App 名、无障碍服务名，日志里不记；调优参数和日志里某条 `policy/rules` 记的不同，报那条的 seq；日志里没有 `policy/rules`）：只报是哪个字段，不报值，在 JVM 上重跑之前就拒，`build/` 下也不会有暂存副本，因为补判没人判过的屏用的就是这份装配；日志不是当前构建写的；附件不是日志声明的图片；有回放给不出的东西（`phone_wait` 等画面稳定或没等到、`side/*`、`session/resumed`、多个模型）；日志里有被扣下的屏（`screen/judged` WITHHELD，不论哪条规则、为什么读）：手机日志里存的是这一屏的全文，正是银行、密码、敏感设置这类最敏感的屏，导进来 fixture 也会原样留下，所以只报那条判定的 seq，在 JVM 上重跑之前就拒，`build/` 下也不会有暂存副本（只留屏头也不行：回放要在完整屏上重判这一屏和之后的调用）。要录这条路径，重跑任务、别让它读到被扣下的屏，或者写成 authored 场景，用合成数据；日志里有没人判过、但 runtime 的读屏判定会扣下的屏（没有 `screen/judged` 的读屏：批准后复核读到的、转交或恢复以后读的、动作前端口读来重判的、判定前被打断的；导入时用 `live.json` 的装配（导入通过须先核对它是这次运行的，见上面装配那条；装配不对时两条原因一起报，补判结果不会让导入通过），在这一屏之前的日志上按 runtime 判工具读屏的办法补判一次，比如复核读到的是银行 App 的页面）：同样只报保存这一屏的那条记录的 seq，在重跑之前就拒；普通的复核屏（比如付款页）不会被扣下，照样导入，列进隐私清单的第二节；`live.json` 的装配被规则拒绝（自己的包名、标签或调优参数）时，除了上面对应的那条，有没人判过的屏还多报一条固定原因（装配做不出 policy）；日志看不出最后一个请求发没发（停止或 steer 发生时这次 attempt 还没有可写入日志的非空文本前缀，或者日志停在请求中间："whether it was sent cannot be told from the log"）；同一个 attempt 有两个结局（被打断的前缀后面紧跟它自己的失败除外）；前缀和它自己的失败之间夹了别的记录（日志合法，但当前回放还不支持这种形状）；一步里 attempt 之后又出现 runtime context（比如 `requestError` 钩子写的），超出当前回放装配支持的日志形状；日志停在一个 turn 中间，`turn/end(STOPPED)` 后面没有 `task/stopped`，或者两轮之间清空了收件箱、后面没有 `task/stopped`（崩溃或停止超过期限留下的形状）；停止落在 steer 打断请求以后、运行时取走这个 steer 以前（运行时在这两步之间不等待，回放只能在它等待的地方给停止；重试退避中来的 steer 没有打断请求，退避中停止按"看不出最后一个请求发没发"拒绝；重试已经发出时 steer 和停止紧挨着来，停止先清掉 steer、再写重试被打断的前缀，日志看不出是谁打断了重试，按两者重叠拒绝）；名字和 authored 的重名；回放的用户、模型、设备三侧给不出来（只报是哪一侧和异常的类名，比如 "the user side (UserScript) cannot be given again: IllegalArgumentException"）。检查通过以后在 JVM 上重跑，归一化以后的 `session.jsonl` 和手机日志对不上（"the session is not the one the phone logged"）也不装进 `src`：通常是日志里少了设备事实，或者构建有检查没覆盖到的差异（比如依赖版本）。录制阶段的失败也一样（"not recorded, the fixture directory untouched: …"）：刺激只报类型、第几个和等在哪个 seq 之后，跑崩了或别处失败只报异常的类名，gitleaks 只报条数（要看内容，再扫一遍暂存目录 `core/build/session-record/<名字>/fixture/`），没装 gitleaks 时的警告也不带路径；附件只报个数、第几个或第一个引用它的 seq；文件读不了只报是哪个文件。Gradle 读不了 `live.json` 时不报错，交给测试 JVM 按文件报；`-PliveSession` 不是合法路径（比如带 NUL）只报属性名。这个动态测试叫 "live import 1"，不用名字；装进 `src` 以后的回放失败只报类名，细节用 replay 模式（默认）跑一遍看。

改了模型可见内容时要跑的全部命令：

```bash
./gradlew :core:test                                    # 看哪些期望变了
# prompt-surface 金样和 loop 金样：审阅 core/build/prompt-surface-actual/ 以后接受
cp -R core/build/prompt-surface-actual/. core/src/test/resources/prompt-surface/
./gradlew :core:test -PsessionSnapshot=refresh          # 会话 fixture 就地重写
git diff core/src/test/resources/                       # 逐个审阅：每处变化都要说得出原因
./gradlew :core:test                                    # 回到 replay，确认全绿
```

prompt-surface 金样和 loop 金样用上面同一条 `cp -R` 接受，会话 fixture 用 `refresh` 重写；`refresh` 不会顺带重写两类金样。fixture 和代码改动放在**同一个 PR**。

## 3. 回放失败怎么看

一个 fixture 的失败一次全部列出（`assertAll`，标题是场景名）；不一致的文件留在 `core/build/session-actual/<scenario>/`，可以直接和 fixture 做 diff。先看"走没走同一条路"，再看"产出变没变"：

1. **走了另一条路**：模型或设备的不一致（"script exhausted at request #n"、"prepare after the last recorded request"、"the recording made n requests, the replay m"、"no recorded port call left"、"call-n op k: the recording did …"），"stimuli never given"，"escaped the loop"，"requests the log does not rebuild"（铁律 1）。说明循环的行为变了，`refresh` 也救不了：要么是回归，要么剧情要改（第 1 节第二行）。
2. **policy pin**：`policy.rulesVersion: …` 或 `policy.tuning.<字段>: …`。规则版本或 tuning 和 fixture 录制时不同；审阅判定的变化以后 `refresh`。
3. **请求文件**（`requests.expected.jsonl`）：报出第一个不同的请求、它的位置（`.append[0].parts[0].text` 这样的 JSON 路径）和两边的整行。送进模型的东西变了；确认是有意的就 `refresh`。
4. **事件序列**（`session.jsonl`，归一化以后逐行比），同样报第一个不同的记录和字段。
5. **判定序列**（"policy/verdict and screen/judged, one line per decision"）：每行是一条 `policy/verdict` 或 `screen/judged`，写类型和用当前编解码器写出的完整 data。`policy/verdict` 含调用、档位、intent 和整个判定：Confirm 的卡片和原因，HandOff 的 kind，Refuse 的原因和提示。`screen/judged` 含屏、用途、结论、规则和提示。另有一条 "verdicts changed while RULES_VERSION is still N" 时，判定变了而规则版本没动：先在 `PolicyTuning` 里升 `RULES_VERSION`，再 `refresh`。
6. **边车**（系统提示词、工具定义）：和 prompt-surface 金样同一种写法，通常和金样一起变。

其他失败：
- `NormalizedFieldsTest` 报"unclassified fields"：日志或请求里新增了数值或 id 字段。按 `core/build/replay/normalized-fields.actual.txt` 把它加进 `core/src/test/resources/replay/normalized-fields.txt`，选一个类别（time、expiry、duration、seq、value、kept、task、session、call、prompt）。
- 装载失败（`ReplayFiles.load`）：信息里有文件名。"not normalized" 说明 fixture 被手改过，用 `record` 或 `refresh` 重新生成；"text shaped like a ..." 见第 4 节。
- `{{fromRequest:…}} matches nothing`：请求里已经没有模板要找的文字，剧情要改。
- 装载时 `UserScript` 失败：日志里有回放给不出的用户动作。目前不支持的是 SurfaceManager 移屏失败的 hand-off（结局 `FAILED`、`NOT_TAKEN_BACK`）和崩溃后的恢复（`session/resumed` 前面不是 `task/stopped`）；一次添加多条输入的 `inbox/spliced` 也不支持。这类会话先不做成 fixture。

## 4. 隐私审查（每次 record 之后，提交之前）

- 打开 `core/build/session-record/<scenario>/privacy-checklist.md`，逐项确认截图和用户图片、屏幕文字、用户输入和回答、App 列表、App 版本和 ROM build、设备抛出的异常消息都来自测试账号。最前面一节是被扣下的屏（`screen/judged` WITHHELD，标着"没给模型看过"）：live 导入遇到它就拒了（第 2 节），所以只有 authored 场景会列出来，那是合成数据，模型没看到，但文字照样在 fixture 里，一样要看；第二节是没人判过的屏（日志里没有它的 `screen/judged`，标着"模型没看过"）：runtime 自己读的屏，比如批准后复核读的那一屏（常常是付款页）、转交或恢复以后读的屏、动作前端口读来重判的那一屏（`policy/rejudged`）、判定前被打断的读屏。live 导入会先按 runtime 的读屏判定补判这些屏，会被扣下的就拒（第 2 节），所以 live 的清单里这一节只剩判了也不会被扣下的屏。每一项带着保存它的那条记录的 seq、屏号和记录类型，空白的文字不列，没有文字（或者只有空白文字，比如空输入框）的屏也有一项（"no text"），要按 seq 回到暂存的 `session.jsonl` 里逐个看；"设备给的原因"一节里，读回屏没人判过的也写明模型没看到；标着"suspected number"的项（像卡号、手机号）要逐个看；看一遍 `blobs/` 里的每张图。
- 录制先把 fixture 写到 `core/build/session-record/<scenario>/fixture/`，用 gitleaks 扫这份暂存，扫描干净才搬进 `src`。扫出东西录制就失败，信息里有规则、文件和行（密钥是 REDACTED），`src` 里的 fixture 不动，暂存那份留着看。gitleaks 自己出错（配置读不了、超时）时录制也失败、`src` 不动，信息写的是 "gitleaks failed"、fixture 没扫过，不是"有泄漏"。本机没装 gitleaks 时，只有 authored 且没有密钥的来源会搬进 `src`（测试输出里有警告，清单写"gitleaks 未扫描"：本机装上 gitleaks 再扫一次，或者在 PR 里写明）；live 来源或带 `secrets` 的来源直接失败。
- 清单里 `{{credential:n}}` 有命中，说明 key 进了日志：先查清楚是怎么进去的。live 来源更严：key 在 `live.json` 或手机日志里就不导入，录出来的 fixture 里有命中、或者暂存 fixture 的任何文本文件里有 key（原样、转义一层、转义两层），也不装进 `src`。只认这三种写法，大小写不同或者拆成几段的 key 查不到。`blobs/` 里每个文件的字节也按这三种写法查（命中只报第几个附件）；图片的画面查不了，要按清单一张张看，导入时已经核对过每个附件都是日志声明的图片。
- 任何模式装载 fixture 时，出现 `sk-`、JWT、`Bearer` 形状的文字都会失败。不要为了过检查去改写这类文字：它本来就不该在 fixture 里。
- 测试用的假 key 写成明显的占位，例如 `sk-test-not-a-real-key`，只放在单测里，不放进 fixture。
