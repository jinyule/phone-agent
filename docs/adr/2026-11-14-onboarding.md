# 手机设置向导：不越过用户，自动写设置只在一个包里，M2 不做 Shizuku 和 TOFU

- 日期：2026-11-14
- 状态：采纳

## 背景

普通用户要走完这几步，PhoneAgent 才能在后台屏上执行任务（phase1 §7.1）：

- Wi-Fi 和开发者选项；
- 无线调试，并配对一次；
- 拉起 shell 身份的助手（界面上叫"增强服务"）；
- 助手给 App 授予 WRITE_SECURE_SETTINGS；
- 打开无障碍服务；
- 后台屏的能力探针。

App 拿到 WRITE_SECURE_SETTINGS 以后，自己就能改安全设置：

- 能打开无障碍；
- 能在重启或换网络以后重新打开无线调试。

这带来几个问题：

- 哪些设置可以不问用户就改；
- 改了被系统拨回去时怎么办；
- 进程里哪些代码能改。

另外，`docs/design/phase1-architecture.md` §1 决策 D3 原本写着"已装 Shizuku 的用户可选 Shizuku"。
按公钥钉住 adbd（TOFU）的取舍见 `docs/adr/2026-11-03-adb-trust-model.md` 决定 1，
以及其中 Alternatives considered 的 TOFU 一条。

设置向导分为三部分：

- 只读的状态页；
- 配对通知、授权、无障碍、探针；
- 断线恢复、解除配对、兜底。

下面的决定适用于这三部分。

## 决定

1. **用户自己关掉的无障碍，不自动重开。**
   - 我们的组件从 `enabled_accessibility_services` 里消失时，如果不是 App 自己删的，也不是清数据或重装造成的，就记为"用户关掉了"。
   - 这时状态页和对话页的横幅只提示，并给一个"重新打开"按钮。用户按了，就算同意，App 再写设置。
   - 如果设置里还开着、服务却一直没绑上（Crashed），那是系统坏了，用户的选择没变。这种情况允许有限次自动修复：
     - 最多 2 次，两次之间退避；
     - 修不好就只把我们这一项放回列表，别的服务照当前的样子（修复期间用户可能改过），再引导用户手动关一次再开。
     - 写法是"读、改、整值写"：平台只能把 `enabled_accessibility_services` 整个写回去。读和写之间如果别的 App（比如系统设置）改了列表，那次改动可能被覆盖。修复只动我们这一项，别的条目按写的那一刻读到的值。同意页上也这么写。
2. **自动重开无线调试要用户同意，每个 Wi-Fi 连接最多自动写一次。**
   - 同意项：
     - 放在向导最后一步，默认勾上；
     - 旁边用一句话写明会做什么："重启手机或换 Wi-Fi 以后，自动重新打开无线调试"；
     - 状态页上随时可以关掉。
   - 写之前，这些条件都要满足：
     - 已配对、用户同意过、App 有权限、连着 Wi-Fi；
     - 开关是关着的（或者读不到）；
     - 助手没连着；
     - 这个 Wi-Fi 连接上还没写过。
   - 写完立即回读，再看一会儿：
     - 系统把开关拨回 0，就认为这个网络没被允许。这时停下，这次连接上不再写，并提示用户去点"允许"、勾上"始终允许"；
     - 换一个 Wi-Fi 连接，或者用户按"重试"，才允许再写；
     - 没有定时重试。
3. **写安全设置只允许在 `app.setup` 包里。**
   - 门禁是编译后的 class 检查：`verify<Variant>SettingsWriters`（在 `check` 里）读 App 每个 variant 编出来的 class，以及链进 App 的项目模块（`:core`、`:privileged`）的 class，看常量池里的方法引用（Methodref、InterfaceMethodref）。指向下面方法表任何一项的就拒绝；经扫描范围里的子类去调，也按父类算。只放过 App 自己的 `AndroidSecureSettings`，以及 SourceFile 和它相同的 `$` 类（嵌套类、合成类）：`$` 类的 SourceFile 属性要和 `AndroidSecureSettings` 本身的相同，拿不到 SourceFile 就不放过。`AndroidSecureSettings` 本身只按类名认，App 里同名的类只能有一个。同一个包里的其他类、别的包里同名的类、别的文件用 `@file:JvmName` 或反引号名字取的 `AndroidSecureSettings$…`、Java 写的 `AndroidSecureSettings$…`，以及链进来的模块里的任何类（不管声明的是哪个包），都不放过。第三方库不扫。Java 源文件、`@Suppress` 都绕不过它。
   - detekt 的 ForbiddenMethodCall（`secureSettings`）用同一张方法表，是写代码时的早提示；
     build-logic 的测试断言两份一致。`@Suppress` 只压得住 detekt，压不住门禁。
     方法表包括 `Settings` 上全部公开的静态写入口：`Settings.Secure.put*`、
     `Settings.Global.put*`、`Settings.System.put*`、`Settings.System.putConfiguration`，
     以及已废弃的 `Settings.System.setShowGTalkServiceStatus`、
     `Settings.Secure.setLocationProviderEnabled`。只有写设置的 `SecureSettings.kt`
     （`AndroidSecureSettings`）放开，有 canary 覆盖。`app.setup` 的其他文件也不能直接写，
     要经过 `SecureSettings`。
     - `Settings.System` 也禁：App 拿到 WRITE_SECURE_SETTINGS 以后，写 system 表不用再另外授权；App 自己用不到它。
     - 三张表共同的父类 `Settings.NameValueTable` 有一个 protected 的静态 `putString`，按 URI 写任何一张表，子类里就能调到，一起禁掉。它只属于设置，按名字禁不会误伤别的 provider。
   - 设置 provider 自己的 `call` 也禁掉，`ContentResolver.call` 和 `ContentProviderClient.call` 都禁，不分 authority。canary 对每个方法各有一个反例，删掉任何一条映射，`verifyDetektCanary` 都会失败。
   - detekt 的规则查 App，以及链进 App、在 App 进程里跑的 privileged 源码（`privileged/src/{main,debug,release}`）。detekt 只读 Kotlin，为了让早提示也看得到，这两个模块都不许有 Java 源文件：`verifyKotlinOnly`（`:app` 和 `:privileged` 各一个，在 `check` 里）拒绝 `src` 下任何 `.java`。AIDL 生成的 Java 在 `build` 下，不受影响。
   - 设计上没有让助手（shell 身份）写设置的需求。以后要加，先改这条决定。
   - 已知缺口，只能靠评审：
     - 通用的 provider 方法（`insert`、`update`、`delete`、`bulkInsert`、`applyBatch`，`ContentResolver` 和 `ContentProviderClient` 上的都算）没禁。检查按类和方法名匹配，分不出写的是不是设置的 URI；
     - 运行时按名字的调用（反射、JNI）；
     - 第三方库：它们的 class 不扫，经库里的子类（比如库里继承 `ContentResolver` 的类）去调也认不出；
     - SourceFile 只记文件名：App 里另一个也叫 `SecureSettings.kt` 的文件（别的目录或源集），用 `@file:JvmName` 或反引号名字取 `AndroidSecureSettings$…`，门禁会放过。detekt 的 excludes 写的是完整路径，这种文件 detekt 仍会报，要加 `@Suppress` 才过得去。
   - `APP_CLASS_BOUNDARIES` 规定：
     - `app.setup` 可以引用 `app.adb`，但不直接引用 `core.adb`；
     - 来自 `app.setup` 及其子包以外的引用，只能是设置的界面（`ui.setup`）、`MainActivity`，以及之后登记的启动点；
     - 来自 `ui.setup` 及其子包以外的引用，只能是 `MainActivity`。类边界按类名认这三个类，连同它们的嵌套类：`MainActivity`、`MainActivityKt`，以及 Compose 放不捕获变量的 lambda 的 `ComposableSingletons$MainActivityKt`。这些名字只能来自 `MainActivity.kt`：别的文件不能用 `@file:JvmName` 或者反引号名字去取，这一点由评审把关；Java 源文件由 `:app:verifyKotlinOnly` 拒绝。`MainActivity.kt` 里另外声明的类不算，它们引用 `ui.setup` 会被拒。
   - 所以工具和 agent 不能按名字引用写设置的能力：直接引用不行，经过 `ui.setup` 的类中转也不行。
   - `MainActivity` 是最后一个中转点。谁都可以引用它（`TaskService` 的通知要打开它），类边界也管不到单个类被谁引用。所以 `MainActivity.kt` 里的声明由评审把关（code-review 必查项），上面三个类都算在内：
     - 生命周期方法（`onCreate` 这类由系统调用的 override）可以装配界面，设置页也在内；
     - 面向外部调用者的非 private API 不能提供设置能力，包括 companion 和文件顶层的声明。
   - 把能力当成函数值、接口或 CompositionLocal 交出去的，类边界也管不到，同样由评审把关。
     只读状态页的按钮只打开系统设置、重试一次拉起，或者复制诊断信息。
   - `PhoneAgentApplication` 引用 `app.adb`：经它的 `startUp()` 只能请求一次拉起，
     碰不到写设置的能力。
4. **M2 不做 Shizuku。** `docs/design/phase1-architecture.md` §1 决策 D3 里"已装 Shizuku 的用户可选
   Shizuku"这一句，挪到 M3 以后再评估。M2 的兜底只有两条：
   - 有电脑的用户：USB 启动脚本；
   - Android 11 和没有无线调试的 ROM：手动开无障碍，用主屏模式。
5. **M2 不做按公钥钉住 adbd（TOFU），只测量。**
   - 测公钥在开关无线调试、撤销授权、重启以后是否稳定，结论写进信任 ADR。
   - 以后要做的话：
     - 在第一次交接成功的那次连接上钉住；
     - 对不上时只把那个端点排到后面，不拦死。
6. **无线配对的授权 7 天过期，重连续不上。**
   TLS 不续期，配对密钥和主机密钥共用 keystore，这两点有实测。
   到期后密钥删除、连接被拒的依据是源码。
   - 读 AOSP 源码（[AdbDebuggingManager，android-14.0.0_r1](https://android.googlesource.com/platform/frameworks/base/+/android-14.0.0_r1/services/core/java/com/android/server/adb/AdbDebuggingManager.java)；另外核对了 main 和 Android 11 的源码，结论相同）：无线配对的密钥和 USB 授权存在同一个 AdbKeyStore 里，按 `adb_allowed_connection_time` 过期，默认 7 天。无线 TLS 连接不刷新最后连接时间，所以配对 7 天以后系统会忘掉这把密钥，拉起持续报 `Unauthorized`。
   - 实测（2026-11-21，API 36 模拟器）：App 经 TLS 拉起新助手前后，AdbKeyStore
     里我们这把密钥的最后连接时间没变，还是配对那一刻；它和主机的 USB 密钥在同一个 keystore 里。
     到期以后删除、拉起被拒这一半没有实测：把期限设短会让系统马上清理过期的密钥，
     主机那把也可能被删，删了要有人在模拟器上点"允许"。持续被拒时状态页给"要重新配对"和 [重新配对]，
     由单测钉住（`HelperStepTest`、`RefusalsAcrossProcessesTest`、`SetupTextTest`）。
   - 所以"每天连一次 adbd"续不上授权，不拿它当缓解。状态页在持续被拒时把它列为最常见的原因，并提到用户可以自己打开"停用 adb 授权超时功能"。这是用户自己的设置，App 不代写。
   - 真机上也不改这个期限，只读出原值记下。哪天实测到期以后的行为和源码不同，就修订这一条。

## Alternatives considered

- **按同意开关恢复设置**：照 Mika 的做法，只要 App 内的同意开关开着，
  助手每次连上就把还没生效的项打开，包括用户在系统设置里关掉的无障碍（Mika
  `RecoveryPermissions.kt`）。
  - 好处：用户不用再点一次。
  - 没选的原因：
    - 关掉无障碍是用户明确的决定，App 在后台改回去就是越过用户；
    - ProductConfig 已经规定代理不操作本 App 的无障碍设置页，同样的原则也适用于 App 自己的后台逻辑。
  - 代价：用户在任务开始时会被问一次"要重新打开吗"。
- **不问用户，一律自动重开无线调试。**
  - 没选的原因：
    - 开着无线调试，局域网上就多一个 adbd 端口（虽然要配对过的密钥才能用）；
    - 每写一次，系统都可能弹出它自己的确认框。用户应该知道这是 App 做的。
- **自动重开无线调试的同意开关默认不勾。** 没选的原因：
  - 不勾的话，重启或换 Wi-Fi 以后什么都不能用，大多数用户会以为 App 坏了；
  - 写明了做什么、又随时能关，默认勾上的代价是可以接受的。
- **照 Mika 的做法定时重试（10 s、20 s……最多 3 次）。**
  - 没选的原因：拨回去说明这个网络没被允许，再写只会让系统再弹一次框；
  - 换网络和用户按"重试"已经覆盖了能恢复的情况。
- **不限写设置的位置，只靠评审。**
  - 没选的原因：拿到 WRITE_SECURE_SETTINGS 以后，进程里任何代码都能改安全设置，其中也包括以后给模型用的工具；
  - 规则能挡住评审漏看的改动。
- **M2 就接 Shizuku**（DSH-Android 用 `dev.rikka.shizuku:api` 13.1.5）。没选的原因：
  - 没 root 的手机上，Shizuku 自己也要靠无线调试配对来启动，没有无线调试的 ROM 用它也得不到好处。真正多得到的只有 root 用户和已经在用 Shizuku 的人。
  - Shizuku 由 root 启动时，UserService 的 uid 是 0。交接的第一条检查要求 uid 2000（信任 ADR 决定 3），这一条不能放宽；要支持就得另设一条交接路径，再写一份 ADR。
  - 多一个依赖、多一条启动路径，受益的用户却很少。
- **M2 就按公钥钉住 adbd。** 没选的原因：
  - 收益只有两项：搜索这一层的拒绝服务，以及伪造命令输出。信任 ADR 已经接受了这两项；
  - 公钥在重启和撤销授权以后是否稳定还不知道，误报会把用户关在门外；
  - 要做就要改 `core.adb` 的连接结果和搜索顺序。
- **助手活着时也每天连一次 adbd，什么都不执行，给授权续期**。没选的原因：按源码，无线 TLS
  连接不刷新最后连接时间（模拟器上实测确认，见决定 6），连了也续不上。

## 后果

- 用户关掉无障碍以后，要在 App 里点一次"重新打开"，任务才能继续。
- 在没被允许的 Wi-Fi 上，自动恢复只会试一次。用户在系统里点了"允许"，或者换了网络，才会再试。
- 以后新加写设置的代码，只能放进 `app.setup`。detekt 规则和类边界检查会拦住放在别处的。
- 只有 Shizuku、没有无线调试的用户，M2 里用不了后台屏。
- 本机冒充 adbd 的进程仍然能让每一轮拉起都报 Unauthorized（信任 ADR"不能防"），状态页会把它列为可能的原因之一。
- 重新评估的条件：
  - 有用户反馈"只有 Shizuku 能用"，或者到了 M3 → 重新评估决定 4；
  - 公钥在重启和撤销授权以后都稳定，并在真机上复核过 → 重新评估决定 5，核对
    `docs/adr/2026-11-03-adb-trust-model.md` 的 Alternatives considered；
  - 加了开机广播或定时任务（M4）→ 重新看"每个 Wi-Fi 连接最多写一次"在无人值守时是否够用。
