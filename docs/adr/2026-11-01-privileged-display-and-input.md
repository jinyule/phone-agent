# 后台虚拟屏与输入：助手自己保证的边界、反射的降级方式、能力探针

- 日期：2026-11-01
- 状态：提议
- 修订：2026-11-13。改写 Alternatives considered 中“用 UiAutomation 或无障碍手势注入”一条。
  原文称后台屏上无障碍手势和助手注入并存。按 `docs/design/phase1-architecture.md` §3.3，修订后明确
  后台屏上不用无障碍手势。决定 1 补上了 HOME 拒绝原因的英文原文。

## 背景

`docs/design/phase1-architecture.md` §3.5 列出了 `IPrivilegedCore` 的能力面，
`docs/research/phone-agent-tech-routes.md` §2.4 给出了虚拟屏的通用配方。同一份调研的 §5.3 第 7
条要求"所有隐藏 API 调用都要能力探针 + 软降级，并把失败原因回传给模型"。助手进程、交接和身份见
`docs/adr/2026-11-01-privileged-handoff.md` 的"决定"。本文定义助手可提供的能力。

落地时要回答的问题：
1. 助手在多大程度上替 App 把关？安全判定本该只在 PolicyEngine（D8、§6），但助手是 uid 2000，一个写错的参数就能打扰用户、甚至把用户正在用的 App 挪走。
2. 隐藏接口缺失或被拒时怎么办。
3. 一个 App 从虚拟屏跳到主屏后，怎么在"能挪回来"和"不碰用户自己的任务"之间取得平衡。
4. 静音和授权用反射还是命令。
5. 这些设备相关的代码怎么测。

## 决定

1. **助手只保证"不越界"，不替 PolicyEngine 做内容判断**。助手不看 intent 的语义（哪个 App、什么链接、是不是付款），那是 App 侧 PolicyEngine 的事。助手只保证下面这些，无论 App 传什么：
   - 只往自己建的屏启动和注入；主屏、别人的屏一律拒绝（`StartResult.REFUSED` / false）。
   - 用户在主屏**可见**地用着的 App 不启动（`IN_USE_ON_MAIN`）；agent 的另一块屏正在用它也不启动（`IN_USE_BY_AGENT`）；任务列表读不出来时同样不启动。
   - 进命令行的包名先校验（`PackageNames`）：Java 包名格式，并且已安装；UID、`u0aNN`、`--` 开头的选项都会被命令读成别的东西，一律拒绝。`setAudioMuted` 返回 false，冷启动的目标不合格时整个启动返回 `REFUSED`。
   - 锁屏时什么都不启动（`LOCKED`，协议 2 新增）：用户不在场时，agent 不该打开任何 App。锁屏状态读不到也按锁屏处理，`probe()` 的 lock 一项会报出原因（协议 4 起，见决定 4）。
   - 冷启动只在"这个 App 的任务全在这块屏上"时才 `am force-stop`，否则降级为普通启动并返回 `COLD_IGNORED`。
   - **启动边界：助手代 App 启动的，只能是 App 自己调用 startActivity 也能启动的那个 Activity，并且不能借 shell 身份多带任何权限。** 助手以 shell 身份运行，权限远多于 App；这一条只管"调用身份的权限上限"，付款、发送这类内容判定仍归 PolicyEngine。它由代码（`LaunchTargets`、`AppGrants`）和负例矩阵（`LaunchBoundaryTest`，每一类都在直接启动、`am start` 回退以及两者的冷启动上各断言一次）守住，不靠评审：
     - 每条启动路径都先过同一个检查：直接 `startActivityAsUser`、`am start` 回退、冷启动的 `am force-stop`，用的都是检查返回的那个 `Allowed`（component 已固定成检查过的 Activity）。启动代码只接受 `Allowed`；`Allowed` 的构造器是私有的，只有 `LaunchTargets.check` 能创建它，对外只给 intent 的副本，每次读取都是新的一份，所以检查之后没有地方能换目标，哪条路径改了自己拿到的副本，也影响不到别的路径。
     - intent 先解析成唯一的 Activity：解析不出来是 `NOT_FOUND`，不止一个候选是 `REFUSED`（助手问不了用户选哪个）。
     - 然后按系统在 App 自己调用 `startActivity` 时的检查（`ActivityTaskSupervisor.checkStartAnyActivityPermission`），对 App 的 uid 逐条判断：
       - 不属于本 App 的 Activity 必须已导出。"属于本 App"按 app id 判断，与系统一致，不按包名。
       - 不属于本 App 时，它要求的权限 App 的 uid 必须已获得（`checkPermission(perm, appUid)`）。要求的权限以系统解析后的 `ActivityInfo.permission` 为准，也就是系统启动检查用的那个值：Activity 没声明权限时，PackageManager 解析清单时已经把它所在 application 的权限填进去；显式写空（`android:permission=""`）时就没有权限。助手不再自己回退到 application 的权限，否则会把系统允许的启动拒掉。
       - activity-alias 只看 alias 自己的 `exported` 和权限，不继承 target 和 application 的权限，与系统一致（"alias overrides permissions"）。
       - 这个权限有对应的 app op 时，App 的模式必须是 `MODE_ALLOWED`。其他模式（包括 `MODE_DEFAULT`）系统也会拒绝；助手读不到模式时同样拒绝。这一条对本 App 的 Activity 也适用，与系统一致。
       - 系统把 `ACTION_CALL`、拍照、录像（`IMAGE_CAPTURE`、`MOTION_PHOTO_CAPTURE`、`VIDEO_CAPTURE`）绑定到运行时权限：App 的清单申请了这个权限、却没有获得或 app op 不允许时拒绝；没申请时不限制，与系统一致。
       - 例如 PhoneAgent 没有 `CALL_PHONE`，`ACTION_CALL tel:` 就被拒绝。
     - 不借 shell 的权限：`FLAG_GRANT_READ_URI_PERMISSION`、`FLAG_GRANT_WRITE_URI_PERMISSION`、`FLAG_GRANT_PERSISTABLE_URI_PERMISSION`、`FLAG_GRANT_PREFIX_URI_PERMISSION` 在检查返回的 intent 上已经清零，每条路径启动的都是这个 intent，所以 data 和 ClipData 里的 URI 都不会以 shell 的身份授出去。`am start` 写不出 ClipData，带 ClipData 的 intent 不走回退（协议 6 起，见决定 3）。
     - 解析和检查都在助手自己的用户里、对 App 的 uid 做；启动也固定在这个用户：`startActivityAsUser` 传助手的 userId，`am start` 带 `--user`（协议 6 起，之前传的是 `USER_CURRENT`，前台若是另一个用户就会启动到那边）。
     - 拒绝原因有类型（`LaunchRefusal`），不靠异常文字。对 App 仍然只是 `REFUSED` 或 `NOT_FOUND`，原因写进 logcat。
   - 可能夹带 intent 的请求一律拒绝（`REFUSED`，`NestedIntents`）。嵌套的 intent 会被接收方再启动一次，助手没检查过它启动什么、用谁的权限。
     - `ACTION_CHOOSER`、selector、带 intent 的 ClipData 条目拒绝；ClipData 里的普通 URI 照旧允许。
     - extras 用**允许清单**（协议 4 起），不再去找 intent：实测了 6 种藏 intent 的形状（SparseArray、Map 的值、作为 extra 的 ClipData、`RunningTaskInfo.baseIntent`、`ShortcutInfo` 的 intent、`ChooserTarget` 的 Bundle 里的 `EXTRA_INTENT`），逐个补分支封不完。
     - 允许：null、primitive 及其数组；String、CharSequence、Uri 及其数组和 ArrayList（ArrayList 也可以是装箱整数，`putIntegerArrayListExtra`）；值也在清单内的 Bundle；ContentValues 组成的 ArrayList，每个值只能是前两类叶子（联系人插入的 `ContactsContract.Intents.Insert.DATA`）。
     - 其余一律拒绝：任意其他 Parcelable 和 Parcelable 数组、SparseArray、Map、Serializable、ClipData、IBinder。要放行别的类型，必须连同"检查它里面装了什么"一起加进清单；其他纯数据 Parcelable 等有实际需要时再加。
     - Bundle、数组、列表、ContentValues 共用一个嵌套深度上限；extras 读不出来也拒绝。
   - 只支持主用户：`userId` 必须是助手自己的用户或 `USER_CURRENT`，`USER_CURRENT` 按助手自己的用户处理（协议 6 起）。分身和工作资料留到以后。
   - `injectKey` 只放行导航和编辑键（`PressKeys`）。音量、电源、Home、最近任务、助手、相机、媒体键作用于整机而不是 agent 的屏，一律拒绝。
     `phone_key` 的 schema 仍然有 `home`（`docs/design/phase1-architecture.md` §5）：
     主屏模式下由无障碍的 `performGlobalAction` 实现；后台屏上由 ScreenPort 直接返回 Failed，不调用
     `injectKey`。原因和别的端口原因一样是英文："there is no home screen on the background display;
     use phone_launch to switch apps"（意思是后台屏上没有桌面，请用 phone_launch 切换 App）。
   - `injectStroke` 校验点数（≤1024）、时间从 0 开始且单调不减、总时长 ≤10 秒、每个点都在本屏尺寸内。
   - `grantSelf` 只接受 `WRITE_SECURE_SETTINGS`，而且写完回读 `checkPermission` 再报成功。

2. **`moveTask` 以"任务归属"为准**（`TaskOwnership`）。可以挪的只有两类：
   - agent 自己启动的任务（启动成功后记下 taskId，挪到主屏做接管后仍然算自己的，所以能挪回来）；
   - 在 `watchMainScreen` 的窗口内冒到主屏的任务——这正是"虚拟屏上的 App 从后台打开了另一个 App"的情形（研究 §2.4 第 6 步），那个新任务不是 agent 启动的，但必须能挪回去。
   目标屏也只能是主屏或 agent 自己的屏。用户自己打开的任务永远不会被拉进后台屏。

3. **隐藏接口统一经 `SystemBridge` 反射，失败带原因**。`CapabilityUnavailable` 的消息里有缺的是什么，调用方要么回退、要么把原因报给上层：
   - `moveRootTaskToDisplay` 失败回退 `am display move-stack`；
   - `startActivityAsUser`（12 参数）不可用时回退 `am start --user <助手的用户> --display`，把检查过的 intent 完整写成参数：`-n` 检查过的组件，加上 `-a` action（MAIN 也带上，协议 5 起：MAIN+LAUNCHER 去掉 MAIN 就成了另一个 intent）、`-d` data、`-t` type、每个 `-c` category、`-f` flags（十进制，`am` 用 `Integer.decode` 读；URI 授权位已经清零）。带 extras（协议 4 起）或 ClipData（协议 6 起）的 intent 不走这条回退，返回 `ERROR`：它们还写不成等价的参数，丢掉就是启动了另一个 intent（完整映射留在暂缓项）。这在冷启动的 `force-stop` 之前就判断：系统里找不到 `startActivityAsUser`、回退又写不出这个 intent 时，直接返回 `ERROR`，不碰目标 App。`startActivityAsUser` 存在、只是调用时才失败的情况，要调用了才知道，那时 force-stop 已经做了；
   - `getTasks` 读不出来时，启动和挪任务一律拒绝，而不是猜；
   - `setDisplayImePolicy` 设完一定回读。设不上、回读不是 LOCAL，或者回读做不了（getter 不存在、调用失败、答复不是整数，都算"IME 未验证"，协议 4 起），就把刚建的屏释放掉，`createDisplay` 返回 `FAILED`：键盘弹到用户屏上是不能接受的，不存在"不打字就照常用"的屏。释放本身失败时，这块屏进"待清理"集合（协议 4 起）：`owns`/`sizeOf`/`ids` 和所有能力（启动、注入、移任务）都不认它，`releaseAll` 再释放它，释放成功才移出集合；失败原因写"没能释放、等待清理"，不写"已释放"。`probe()` 的 IME 一项照常报告原因；
   - API 34 以下 `createDisplay` 返回 `REFUSED`，不建屏（没有 `OWN_FOCUS`，屏会抢用户的焦点，D2）；`probe()` 在建屏之前就报告"background displays need API 34+"；
   - 整个能力层构建失败时降级成 `NoCapabilities`：交接照常，每个能力返回失败值，`probe()` 和 `mainArrivals()` 抛带原因的 `NOT_IMPLEMENTED`。

4. **`probe()` 在助手自己的 `ImageReader` 上跑**：建一块 360x720 的小屏 → 设 IME 策略 → 读任务列表 → 注入一次落在空屏中间的点击 → 注册主屏监听 → 读锁屏状态 → 释放。返回 `steps`/`results` 两个平行数组，每项是 `ok` 或原因，`ok` 是全部通过。不需要 App 传 Surface，帧也不出助手进程。
   - 释放一步（`release`）：协议 5 起如实报告，释放失败时写原因、`ok` 为 false，这块屏进"待清理"集合等 `releaseAll`（见决定 3）；之前这一步永远是 `ok`。
   - 锁屏一步（`lock`，协议 4 起）：读到"锁着"或"没锁"都是 `ok`，值本身不影响结果；`isKeyguardLocked` 不存在、调用失败、答复不是 Boolean 时写原因，`ok` 为 false。读不到时每次启动都会返回 `LOCKED`，这正是 onboarding 要点名的 ROM 问题。probe 和 `startActivity` 共用同一份读取（`Keyguard.read()`）和同一个带原因的结果（`LockState`），两边不会各说各的。

5. **静音和授权用平台命令，程序名有白名单**（`ShellCommands`：`am`/`pm`/`appops`/`input`，参数由助手拼）。`appops` 的 `PLAY_AUDIO` 反射需要 `AppOpsManager` 的隐藏重载和 `MANAGE_APP_OPS_MODES`，各版本差异大；命令形式 Mika 已在真机验证过。仍然没有"执行任意命令"的接口。
   静音前的模式记在 `/data/local/tmp/phoneagent_audio_mute_<user>`，助手启动时先把上一个助手没来得及恢复的包还原。原本没设置过的包恢复成 `allow` 而不是显式 `default`（显式 `default` 会让 App 一直没声音）。账本里没有记录的包，解除静音什么都不做（返回 true）：不是本助手静音的，别人设的模式不去动。原模式要先写进账本文件，写不进去就不静音（返回 false）：重启后的助手恢复不了的静音不能发生。启动时恢复账本，只认"包名格式 + `appops` 认识的模式"的行，其余丢弃并记日志，不会交给 `appops`。

6. **测试分两层**：
   - 判断逻辑全部写成纯函数或纯状态类（`DisplaySpec`、`PressKeys`、`StrokeSpec`、`LaunchGate`、`TaskOwnership`、`MainScreenLog`、`AudioMuteLedger`、`GrantSpec`），JVM 单测覆盖每个分支，并用变异（去掉某项保护看测试是否变红）证明断言有效。
   - 反射和系统交互在授权的模拟器上验证，入口是 debug 构建里的自检广播（`display` 和 `launch` 两个场景），它把每一步打进 logcat 并用 `PASS`/`FAIL` 作为广播结果，可以脚本化。

7. **屏固定竖向**：不加 `VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT`。坐标契约是"建屏时的尺寸"：
   `injectStroke` 的坐标、截图的尺寸始终是建屏的宽高，不会因为 App 要横屏而对调。想横屏的 App 由系统
   letterbox。ScreenPort 按这个契约换算坐标。

## Alternatives considered

- **助手不做任何把关，全交给 PolicyEngine**（接近 Mika 的 `phone_system_command` 思路）。一个参数写错就能打扰用户；而且助手是 uid 2000，错误代价比 App 大。现在这几条都是"不越界"而不是"判断内容"，不会和 PolicyEngine 的职责重叠。
- **从 `phone_key` 的 schema 里去掉 `home`**（最初的做法）。工具清单要保持稳定；主屏模式下 `home`
  由无障碍实现，是能用的。所以 schema 保留 `home`，后台屏上由 ScreenPort 给出带原因的失败，
  助手照样拒绝注入 HOME。
- **启动边界只查"已导出"和"Activity 自己声明的权限"**（最初的 `LaunchTargets`）。application 级权限、app op、action 绑定的运行时权限都会漏掉，"属于本 App"按包名判断也和系统不一致；am 回退和冷启动是否过了同一个检查，也只能靠评审确认。后来改成按系统的检查逐条复刻，并让所有启动路径只接受检查的结果（`Allowed`）。
- **由 App 自己启动，让系统做检查**（App 进程调用 `startActivity` 带 `setLaunchDisplayId`，或交给助手一个 App 创建的 `PendingIntent`）。启动方就是 App，系统的检查原样生效，也不存在"启动方是 shell"的差别（见"后果"）。但 App 往 shell 建的虚拟屏上启动，要过系统对显示屏访问的检查，这一点没有验证；而且要改协议和 App 侧的启动流程。现在先在助手里复刻系统检查，并用矩阵钉住。
- **助手也做 intent 白名单**（Mika 的 `ShellLinks` / `SystemIntents`）。那会出现两份规则，而设计明确要求判定点只有一个（D8）。助手只处理与身份有关的东西：启动边界（只启动 App 自己也能启动的 Activity，清掉 URI 授权标志），拒绝嵌套 intent。
- **`moveTask` 不做归属检查**（Mika 的做法）。那样 App 一个错误的 taskId 就能把用户正在用的 App 拉进后台屏。代价是跳出回收需要 `watchMainScreen` 的窗口配合，见"后果"。
- **用 `UiAutomation` 或无障碍手势注入**，而不是 `injectInputEvent`。无障碍手势（`dispatchGesture` +
  `setDisplayId`）只用在主屏模式，照旧是 `docs/design/phase1-architecture.md` §3.3
  "点击逐级回退"里的一级。后台屏上不用无障碍手势：找不到接点击的元素时的中心按压，以及按坐标点、
  滑动、滚动，都直接走助手的 `injectStroke`。理由是手势绝不能落到用户的屏上：无障碍手势是否真按
  displayId 分发要看 ROM，助手的注入则只往自己的屏去、主屏一律拒绝（决定 1）。所以在后台屏上，
  助手的注入不是最底层的回退，而是唯一的触摸路径。`ACTION_CLICK` 答 false 时两种屏都不补（
  `docs/adr/2026-11-12-no-touch-after-refused-press.md` 决定 1）。
- **`createDisplay` 用 `VirtualDisplayConfig`**（API 34+ 的新接口，可以设更多属性）。它要求构造隐藏的 builder，收益只有几个暂时用不上的属性，不如 6 参数重载稳。
- **appops / grant 用反射**。签名在 API 30–36 之间变化多（`setMode` 有 int 和 String 两种 op 形式，`unsafeCheckOpRawNoThrow` 有四个重载），而命令形式是稳定的。真要省掉一次 fork，以后可以在反射成功时优先走反射。
- **把 `PLAY_AUDIO` 恢复成显式 `default`**。那会让 App 一直没声音（Mika 踩过）；没设置过的恢复成 `allow` 与系统默认一致，`appops get` 也回到"没有设置"的语义。
- **屏跟着内容旋转**（`ROTATES_WITH_CONTENT`，Mika 的做法）。横屏 App 会让屏的宽高对调，agent
  正在用的坐标和截图尺寸随之失效，ScreenPort 还得跟踪旋转。固定竖向更简单，代价是横屏 App 有黑边。
- **主屏监视用轮询**。轮询有延迟也耗电；`ITaskStackListener` 是系统主动通知，只当"变了"的信号用（各版本回调参数不同，不解析），注册不上时才退回轮询。
- **帧在助手侧编码后经 Binder 回传**。那要在 Binder 上传大块数据，还要在助手里做图像处理。App 自己的 `ImageReader` 直接拿到 Surface，帧不多走一跳。

## 后果

- 跳出回收依赖 App 先调 `watchMainScreen`：没开窗口时冒到主屏的任务不算 `spilled`，`moveTask`
  会拒绝。ScreenPort 在每个动作前开窗，见 `docs/design/phase1-architecture.md` §7.2 第 6 步。
- 窗口内冒到主屏的任务都可以被挪回，包括用户在这 3 秒内自己切换到的 App。窗口短、且只有 App
  显式调用才会挪，但这是一个真实的权衡；要更严格的话，需要把"是不是 agent 引起的"判定（Mika 的
  `MainScreenSpill`）也做进来，那属于 App 的 ScreenPort。
- 只支持主用户：分身、工作资料里的 App 现在启动不了（`StartResult.REFUSED`）。
- 启动边界复刻的是系统的检查，系统以后加了新的维度，助手要跟着补。矩阵按 `ActivityTaskSupervisor` 当前的规则写；升 compileSdk 或 targetSdk 时要对照新版本复核一遍。
- 启动边界管的是"启动哪个 Activity、带什么权限"，管不到两点：
  - 目标 Activity 看到的启动方是 shell（uid 2000），不是 App。用 `startActivityAsUser` 或 `am start` 启动时，这一点改不了；要让启动方变成 App，需要换启动方式（见 Alternatives 第二条），这属于协议层面的改动。
  - 时机：App 在后台时自己启动不了 Activity，助手可以。后台屏本来就要这样用。
- 有多个 App 能处理的链接（比如装了两个浏览器）会被拒绝：助手问不了用户选哪个。ScreenPort 要先在 App
  侧解析出用户的默认处理者，再把明确的 component 传进来。
- ScreenPort 要在后台屏上把 `phone_key home` 直接变成 Failed（原因见决定 1），不能交给 `injectKey`：
  助手的拒绝只是一个 false，模型看不到原因。
- 只在 API 36 模拟器上验证过。API 30–33 没有 `OWN_FOCUS`，虚拟屏会抢主屏焦点，这正是 D2 "后台屏要求 API 34+"的原因，所以协议 3 起这些版本上直接拒绝建屏；API 34/35 的行为未实测。
- `releaseAll` 会解除静音、释放所有屏、清掉任务归属，屏上的任务随之销毁（
  `DESTROY_CONTENT_ON_REMOVAL`）。三类资源分开释放，每类里的每个资源（每块屏、每个被静音的包）
  也单独释放：某一个抛异常只记日志，其余照常释放，失败的那个留到下一次 `releaseAll` 再试；
  `releaseAll` 本身不抛（与 `HeldResource` 的语义一致，代码在 `cap/Release.kt`）。单独的
  `releaseDisplay` 失败时，屏同样进"待清理"集合：App 已经要求释放，它不再可用，只由下一次
  `releaseAll` 重试。App 死后的宽限期语义不变，所以 App 重启后虚拟屏上的任务不会保留。要让任务跨 App
  重启存活，需要新的协议方法，见 `docs/adr/2026-11-01-privileged-handoff.md` 的"后果"。
- `probe()` 会建一块小屏并注入一次点击，大约几百毫秒；它只在 onboarding 和诊断时调用。
