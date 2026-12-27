# 内置 ADB 在 App 侧的接线：Android 12 起步，封存身份，异步自动拉起

- 日期：2026-11-03
- 状态：采纳

## 背景

`core.adb` 只提供协议：配对、连接、跑固定命令。App 侧要补上这几件事：

- 平台 TLS exporter；
- 身份私钥的存储；
- mDNS；
- 拉起助手，并在助手死掉或过期时重新拉起。

约束：

- `HelperClient` 会在一把锁里调用监听者和 `onLaunchNeeded`，所以拉起不能在回调里同步等待交接；
- App 重启时，上一个进程留下的孤儿助手会带着续接口令回来，不能每次重启都并发拉起一个新助手；
- 口令只走 stdin；
- 扫描只扫回环，并且排除 App 自己占用的端口；
- 只有拉起所在的包和 debug 自检可以引用 `core.adb`。

## 决定

1. **只在 Android 12（API 31）及以上提供内置 ADB。** 配对要的 TLS 1.3 exporter 在 Android 上只有 `android.net.ssl.SSLSockets.exportKeyingMaterial`，它从 API 31 才有（`SSLSockets` 类本身从 29 就有）。Android 11 走兜底：Shizuku 或 USB 脚本（已被 2026-11-14-onboarding 决定 4 修订：M2 不做 Shizuku）。`BuiltinAdb` 标了 `@RequiresApi(S)`，调用方先判断 `SDK_INT`。
2. **身份私钥封存在 App 私有存储里。** PKCS#8 私钥用 AndroidKeyStore 里的 AES-256-GCM 密钥加密（别名 `phoneagent_adb_key_wrap`），写进 `noBackupFilesDir/adb/adbkey.sealed`：
   - 文件格式是一个格式字节加上 IV 和密文，经 AtomicFile 写入；
   - 只有确定打不开的才当作不可用。确定打不开的有三种，各打一行 Log.w，只说是哪一种，不带文件内容和异常：
     - 封存密钥没了（Keystore 里找不到这个别名，`WrapKeyLost`）；
     - 密文认证不过（`AEADBadTagException`：文件坏了，或者是别的密钥封存的；比 IV 加 tag 还短的也算）；
     - 空文件，或者格式字节不认识。
   - 自动拉起不替换不可用的身份（2026-11-21 修订）：拉起用 `AdbIdentity.loadStoredOrCreate`，存着的字节打不开或不是可用的密钥时返回 null，不写文件；`BuiltinAdb.connect` 返回 `Connection.IdentityUnusable`，不搜端口、不连 adbd，拉起报 `IdentityUnusable`，状态页在配对那一步请用户重新配对。配对记录不动，结果也不缓存：下一次拉起重新读，封存密钥又能用了就照常用旧身份。原来的做法是 `loadOrCreate` 在拉起时就换新身份：设备只认旧公钥，新身份必然被拒，白白多一次被拒；旧身份也就此丢了，哪怕封存密钥后来又能用。只有用户发起的配对才换新身份，见下面"例外"。什么都没存的时候（第一次用）照旧自动生成。
   - 其他打开失败（检查型的 `GeneralSecurityException`、Keystore 内部的 `ProviderException`）可能是一时的：`read` 抛 IOException，文件不动，下一次请求再试，和 core 的 `AdbKeyStore.read` 约定一致。一次偶发的 Keystore 失败不能永久换掉身份。
   - 例外是用户自己发起的配对（`BuiltinAdb.pair`）：这时旧身份读不出或者不可用，就把旧文件改名留底（`adbkey.sealed.unreadable-<毫秒时间>`，只留最近一份），换一个新身份去配对；原来有配对记录的，原因记为 `IDENTITY_REPLACED`。读不出时打一行 Log.w，只写异常链上的类名。否则一直读不出（比如 Keystore 一直报 `UnrecoverableKeyException`）的时候，连重新配对都做不了。自动拉起不论读不出还是不可用，都不换。
   - 封存失败时 `write` 抛 IOException，旧文件不动；自动拉起记一笔日志，等下一次请求再试。
   - 没有写进文件也抛 IOException：`AtomicFile.finishWrite` 对同步、关闭、改名的失败只打日志。所以在 `finishWrite` 之前自己先同步一次（`fd.sync()`），失败就 `failWrite` 回滚、抛 IOException；写完还要读回来比对，兜住关闭和改名的失败。否则下一个进程读到的是旧文件或者没有文件，会悄悄换掉身份。
   - Keystore 自己内部的失败是非检查型的 `ProviderException`，封存和打开时都和检查型的 `GeneralSecurityException` 一样处理（凭据存储的 `KeystoreCipher` 也是这样）。
3. **配对记录、"上次被拒"和端口缓存放在 SharedPreferences 里，用 `apply` 写**（用户收回的两处用 `commit`，见本条末尾）（`AdbPairingRecord`）。本机任何进程都能冒充 adbd（`docs/adr/2026-11-03-adb-trust-model.md`），所以它能给出的结果都不当成定论：
   - 新建或替换了身份，清掉配对记录。清掉以后不再自动拉起，直到用户重新配对。配对成功时连同身份指纹（`AdbIdentity.fingerprint`，公钥的 SHA-256）一起记下，加载身份时比对：不是配对时那个身份，也按替换处理。身份文件和配对记录是两处存储，写完新身份、还没清配对记录时进程死了，下一个进程会把新身份读成"已存储"，靠指纹才认得出来；
   - 没有配对记录时，原因也记下来（`notPaired`），拉起报 `NotPaired(reason)`，给界面解释用：从来没配对过是 `NEVER_PAIRED`；已经配对的身份被换掉（文件没了、新建了身份，或者配对时旧身份不可用、留底后新建了身份）是 `IDENTITY_REPLACED`，一直保留到配对成功。身份是在连接时才加载的，所以那一次搜索失败也报 `NotPaired`，不报 `Unauthorized`；
   - 搜索以 UNAUTHORIZED 结束（`AdbConnectPort` 已经对同一个端点试过两次）：配对记录保留，只记下"上次被拒"（`lastRefused`），拉起报 `Unauthorized`，下一次请求照样去连（受 `minLaunchIntervalMs` 约束）。配对成功、或者以后有一次拉起连上了，"上次被拒"就清掉；
   - 端口缓存只在交接成功（`Launched`）以后写，`AdbConnectPort` 连上时自己的写入被丢掉（`portCache`）。搜索试过缓存端口而没有在它上面连上，就清掉缓存（失败在哪都算：被拒、超时、TLS、连不上；最后从别处连上了也算）；在缓存端口上连上以后，`NoHandoff`、`CommandFailed` 也清掉它，`AlreadyConnected`、`NoNonce` 不动它。清掉以后，下一次搜索回到 mDNS 和扫描。

   重新配对成功以后，本进程立即请求一次拉起（`startIfPaired` 第二次调用时转给 `requestLaunch`，仍受 `minLaunchIntervalMs` 约束），不用等进程重启。写丢了的代价只有这些：下次搜索多花点时间，多要一次配对，或者"上次被拒"晚一次才准。

   用户可以解除配对（2026-12-25 修订）：原因记为 `USER_UNPAIRED`，直到配对成功。这时删掉封存的身份、它的备份和留底，连同 Keystore 里的封存密钥。先清记录再删文件：删文件可能失败，自动拉起只看记录，记录先清掉，失败了也不会再拉起。清记录用 `commit` 写：用 `apply` 写，真机上可能排在删密钥之后才落盘，进程死在中间，下一个进程读到"已配对、没有密钥"，会新建一把钥匙去连一次 adbd。没写进盘时照实报失败，密钥照样删，再解除一次会重写。解除分几步做，哪一步失败都接着做后面的，最后合起来报：用户要的是收回，前面一步失败不能让后面的都留着。

   没删掉的密钥不会再用（2026-12-26 修订）：原因是 `USER_UNPAIRED` 时，读身份和配对以前都先删存着的文件，删不掉就留底，再新建身份；连留底也做不到，就报存不了，不拿旧身份去连。进程启动时（`startIfPaired`）也再删一次。"没有删干净"不另外存：原因是 `USER_UNPAIRED` 而文件还在，就是没有删干净。所以重启 App 以后页面仍会照实说，删掉以后才不说。

   解除配对和配对共用一把锁，在身份的锁外面：配对要等网络，身份的锁不能跟着等，否则设置页和自检读身份都会被拖住。

   用户收回自动设置的同意时，另记一个"自动拉起已停"的标记（2026-12-25 修订），它和配对记录放在一起，用 `commit` 写：写丢了，下一个进程就会违背用户刚做的决定。它写在"收回同意"之前，两次写之间进程死了，留下的是"同意还在、拉起已停"，不会自动拉起。两次写都看 `commit` 的返回值：没写进盘时，本进程仍按已停处理，页面照实说重启以后可能恢复，再停一次会重写。标记只由收回同意写下，由再次同意、重新配对和解除配对清掉。它不等于"没同意"：从没同意过的用户配对以后照常自动拉起。
4. **自动拉起是异步的，沿用现有交接接口。** `HelperAutoLaunch` 挂在 HelperClient 上，
   作为一个普通监听者，`onLaunchNeeded` 保持原样：
   - 监听者和启动检查只负责发请求，拉起在协程里执行；
   - 同一时间只跑一次拉起，期间来的请求合并成之后再跑一次；
   - 每次真正拉起之前，先看是不是已经连上；
   - 两次拉起的开始时间至少相隔 `minLaunchIntervalMs`（默认 10 s）；
   - 失败只记日志，不自动重试。
   - 无线调试从关到开也请求一次拉起（2026-12-25 修订）：`HelperAutoLaunch` 看着 `adb_wifi_enabled`，只请求拉起，从不写这个设置。读不到时照样请求，和 `HelperLauncher` 对读不到的处理一致。发现无线调试关着的那次拉起没有碰 adbd，不计入最小间隔，否则刚打开无线调试还要白等 10 s。
   - 助手交接以后很快就死（`earlyExitWindowMs` 内，默认 30 s）算早退：它每次死都会产生 NeedsLaunch，不加限制就会每 10 s 重拉一次，一直循环下去。连续早退时拉起间隔按 `earlyExitBackoffMs` 拉长（默认 10 s → 30 s → 2 min）；到 `maxEarlyExits`（默认 5 次）就停下，每次请求记成 `LaunchOutcome.TooManyEarlyExits`。有助手活过窗口、重新配对、进程重启，计数都清零。窗口、退避序列、上限都是 `LaunchConfig` 的字段，构造时校验。
5. **进程启动时先等孤儿助手** `orphanResumeMs`（默认 5 s）：
   - 孤儿助手一看到 App 进程就会交接，失败后依次等 1 s、3 s、10 s 再试（`HelperLifecycle.DEFAULT_RETRY_DELAYS_MS`），所以 5 s 能盖住第 0、1、4 s 的三次尝试；
   - 时间过了还没连上（NotConnected 或 NeedsLaunch），才拉起；
   - 启动时已经是 NeedsLaunch（过期助手在监听者挂上之前就被拒了），就立即拉起，不等。
6. **拉起命令和 `scripts/start-helper.sh` 同形**：`read n; (echo "$n" | CLASSPATH=… setsid app_process … &); sleep 1`。stdin 是口令加 `\n`；`exec:` 下 stdin 不会关闭，`read` 要靠这个 `\n` 才能返回。口令在发命令之前才申请（`issueLaunchNonce`），所以不会出现在命令行和日志里。命令的输出也不进日志：冒充 adbd 的一方可以把 stdin 原样回显，所以 `CommandFailed` 只留退出码、失败类型和输出的长度，`LaunchOutcome` 的 `toString`（自动拉起按它记日志）里没有原始输出。
7. **在 Conscrypt 上靠 BoringSSL 的原因认出对端 alert**（core 改动）：
   - 实测未配对的 key 收到的是 `SSLProtocolException`，消息里带着
     `SSLV3_ALERT_CERTIFICATE_UNKNOWN`，而 `core.adb` 原来只看类型，会把它误判成 TLS；
   - 现在，消息里报的是对端 alert 的 `SSLProtocolException`，不再算我们自己的错误，在可能是拒绝的阶段归为 UNAUTHORIZED。JDK 收到的 alert 也按同一规则认，具体写法见 phase1 §7.1；
   - BoringSSL 把收到的 alert 记成原因码 1000 + alert 编号：有名字的写成 `SSLV3_*` / `TLSV1_*`（Android 12 起都带 `ALERT_`；Android 11 的表里 1110–1116 没有 `ALERT_`，例如 `TLSV1_CERTIFICATE_REQUIRED`），没有名字的写成 `reason(1NNN)`。它自己发现的错误都有自己的名字，没有以这两个前缀开头的（例如 `DECRYPTION_FAILED_OR_BAD_RECORD_MAC`、`BAD_ALERT`），仍然算 TLS。不按原因码的数值判断，因为它自己的原因也有 1000 以上的（1122 `PAKE_AND_KEY_SHARE_NOT_ALLOWED`）。
8. **扫描范围**：App 读不到 `/proc/sys/net/ipv4/ip_local_port_range`（Android 16 上是 EACCES），就退回 `LocalPortScan.FALLBACK_RANGE`（30000..65535），覆盖 Linux 默认的 32768..60999。`ownPorts` 现在为空：App 还没监听任何端口；ToolServer（phase1 §8）落地时要把自己的端口加进去。扫描只由 `loopbackScan` 构造，`BuiltinAdb` 和 debug 自检的 scan 场景用的是同一个。
9. **架构检查按字节码做**（build-logic 的 `verify<Variant>ClassBoundaries`，挂在 `check` 上，规则在 `AppClassBoundaries.kt`）：
   - 检查 debug 和 release 两个变体自己编译出的类（AGP 的 project 范围 `CLASSES`，Kotlin 和 javac 的产物都在里面）。一个类的字节里出现了包名（内部形式 `a/b/c/`，或者带点的形式，例如反射用的字符串常量），就算引用了这个包。
   - `dev.phoneagent.core.adb` 只能由 `dev.phoneagent.app.adb`（含子包）和 debug 自检引用。自检只放行 `AdbSelfCheck.kt` 编译出的 `AdbSelfCheck`、`AdbSelfCheckKt` 两个类（含它们的嵌套类和合成类），不再放行整个 `app.debug`。
   - `dev.phoneagent.app.adb` 只能由 `PhoneAgentApplication`（开启自动拉起）和同一个自检引用。所以经第三个包转手 `app.adb` 给出的东西，也要先在这里登记。
   - 源码里的写法都会落到字节码上：反引号、typealias（使用方写的是展开后的类型）、`src/main/java` 下的 .kt、.java、内联函数、经允许的类转手。所以原来的文本扫描 `CoreAdbBoundaryTest` 删掉了。
   - 已知的放宽和收紧：编译期常量会被拷贝，Kotlin 可能不留引用（常量本身不带能力）；字符串里带点的包名也算引用。
   - 扫描函数有单测（`ClassBoundariesTest`，构造的 class 字节和 javac 现编译的类）。规则本身是 build-logic 的代码，改清单就是改构建逻辑，要经过评审。

## Alternatives considered

- **Android 11 上反射调用 Conscrypt 的隐藏 exporter**：
  - 要用非 SDK 接口，受 hidden API 限制，版本之间也不稳定；
  - Android 11 的用户可以走 Shizuku 或 USB 脚本（已被 2026-11-14-onboarding 决定 4 修订：M2 不做 Shizuku）；
  - 所以不选。
- **私钥明文放在 `noBackupFilesDir`**：
  - 只有 App 自己读得到，但 core 的 `AdbKeyStore` 约定要求宿主加密存放；
  - Keystore 封存的代价只是密钥丢失时重新配对一次；
  - 所以不选。
- **用 androidx.security 的 EncryptedFile**：要新增依赖，而且这个库已经弃用；自己用 Keystore 加 GCM 只要几十行。不选。
- **改 `onLaunchNeeded`，在回调里直接拉起**：这个回调在 HelperClient 的锁里执行，等交接会死锁；
  改成监听者，就不用改交接接口。不选。
- **进程启动时立即拉起**：每次重启都会让新旧两个助手同时交接，两次交接并发就会成为常态，触发
  `docs/adr/2026-11-01-privileged-handoff.md` 决定 3 的口令窗口。不选。
- **失败后自动重试**：无线调试关着、或者没配对时，重试只是空转。不选，只记日志。
- **把无线调试开关的监听放进设置向导或 TaskService**（原来的打算，2026-12-25 修订）：
  - 重启以后用户手动打开无线调试时，这两个都不一定存在，助手就回不来；
  - 监听只请求拉起、不写设置，和自动拉起同生同灭，放在 `HelperAutoLaunch` 里最简单；
  - 所以不选。自动重新打开无线调试仍然属于断线恢复流程（`docs/design/phase1-architecture.md` §7.1）。
- **解除配对时只清配对记录，留着密钥**：
  - 实现最简单，重新配对还能沿用旧身份；
  - 但系统那边的记录要用户自己删，没删以前这把密钥仍然能连上 adbd。用户要的是"收回"，留着能用的密钥就没有收回；
  - 所以不选。
- **解除配对时替用户删掉系统里的那一条**：系统只在设置页里提供删除，没有给 App 的接口。不选，写明步骤，请用户自己删。
- **自动拉起直接看用户有没有同意自动设置，不另存标记**：
  - 从没点过"开始"、只配对过的用户会因此不再自动拉起，改变了现有行为；
  - `app.adb` 也不能依赖 `app.setup`；
  - 所以不选。
- **收回同意时把正在运行的助手也停掉**：正在后台屏上执行的任务会跟着停，而用户收回的是以后的自动动作。要马上停掉，有解除配对。不选，在确认框里写明。
- **给 core 加一个平台钩子，由宿主判断异常是不是对端 alert**：
  - 判断依据还是 BoringSSL 的原因，放到宿主里也一样要匹配文本；
  - 在 JVM 上又测不到 Conscrypt；
  - 写在 core 里，至少能用实测的原文做单测。
  - 所以不选。

## 后果

- Android 11 没有内置 ADB，首次设置要走兜底路径。
- 恢复出厂或清除凭据以后，要重新配对一次。
- Android 12–13 上 mDNS 的解析（`resolveService`）取消不了，系统对每个 NsdManager 同一时间只解析一个服务。所以一次没在时限内回调的解析，会一直占着本进程的 mDNS 解析，直到它回调为止：
  - 这期间每次搜索都直接跳过 mDNS，`NsdAdbServiceFinder.of` 保证全进程只有一个 finder；
  - 连接会退到扫描；配对端口只能靠 mDNS，所以这期间找不到配对端口。
  - 这一条在 API 31–33 的设备或模拟器上都没有验证过。
- 缓存状态的 App 进程会被系统冻结（Android 14 起的 cached apps freezer）。实测：
  - 冻结期间收不到助手的死亡通知；
  - 进程下次运行时才收到通知并拉起。

  任务进行期间有 TaskService 前台服务，不受影响；空闲时助手死了，要等用户下次打开 App 或下一个任务。
- 对端 alert 的识别依赖 BoringSSL 写进消息的原因。要重新评估这一条的情况：Conscrypt 换了 TLS 实现，或者开始把对端 alert 报成单独的异常类型。到时以设备上的 `unpaired` 自检结果为准。
- `ownPorts` 要随 ToolServer 一起补上；否则扫描可能探测到自己的端口（不会误连：探测要求对端回 STLS）。
