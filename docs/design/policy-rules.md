# 安全策略规则（PolicyEngine 实现说明）

> 日期：2026-11-03｜配套：`docs/design/phase1-architecture.md` §3.6、§5、§6
>
> 代码：`core/src/main/kotlin/dev/phoneagent/core/policy/rules/`，入口是 `PolicyRules(ownPackages, ownLabels, tuning)`，它给出三样东西：
> `lexicon`（`RiskLexicon`，屏幕格式化用它标 ⚠）、`resolver`（`IntentResolver`）、`engine`（`PolicyEngine`）。三者共用同一份词表、同一份阈值（§8）和同一份 App 名单。
> 三者都是纯函数、确定性，对任何输入都不抛异常，读一屏的代价被读取上限封顶（§8）；构造时校验名单、`ownPackages`（都要是合法包名）、`ownLabels`（本 App 显示的名字，不能为空）和阈值，有错就抛 `IllegalArgumentException`。两个集合在构造时复制，之后调用方再改不影响判定。
>
> 本文和代码不一致时以代码为准，并在同一个 PR 里改本文。改词表、阈值或提示文字，要同时改 `core/src/test/.../policy/rules/` 里对应的测试。

---

## 0. 规则是启发式的：读不懂就保守

词表、页面识别和金额解析都是**启发式的纵深防护**：它们从控件文字、树结构、OCR 和 Activity 名猜一个动作的效果，不可能穷举所有 App、ROM 和写法。确定的保证只有这几条：名单里的 App、本 App 和敏感设置页一律拒绝（§1、§6.1 第 2 步）；认出来的付款每次确认、无人值守时不付款；批准只对整张卡相等的那一次调用有效（§6.3）。

**两条不变式**，每条规则都要满足，违反的属于结构性缺陷：

1. **已经认出的风险只能累加，不能被后面的步骤丢掉。** 任何一步认出的 SPEND、OUTWARD、DELETE、SETTINGS 都并进最终判定，之后用更宽松的规则重新读也不去掉：否决清空豁免时认出的风险就是判定的一部分（§3.1 第 1 步）；控件的名字、整个标签、每段文字、图标的 resource id、泛化按钮的对话框、支付页上的无字控件、设置控件各自认出的风险取最严的（§3.1）；一段文字在几张词表里的命中也取最严的（§3.2）；一个点上的几个候选取最严的（§2）。"最严"按严重程度（§2 末尾），它是按各档位下的判定排的：后一种在每个档位、每种情况下都至少和前一种一样要确认（§6.1 第 4 步的表），所以取严重程度最高的，就是取最严的判定。
2. **截断只能让判定更严。** 被读取上限（`labelRead` 等）截掉的文字，可以用来认出风险，不能用来认定豁免。会降低风险的豁免都只在完整读到的标签上成立：

   | 豁免 | 标签读不完时 | 位置 |
   |---|---|---|
   | 清空按钮（清空、×、clear……） | 不是清空词（`Fields.clearWord`）；resource id 是 clear 的控件照样要过否决 | §3.1 第 1 步 |
   | 逃离按钮（关闭、跳过、取消……） | 不是逃离词（`Lexicon.isEscape`），照样转交 | §6.1 第 3 步 |
   | 搜索框（回车、提交不算对外） | 搜索按钮要完整读到（`Fields.searchButton`）；同一行有标签读不完的控件，就不是搜索框 | §5 |
   | 发给本机的验证码（"发送验证码"） | 否决不生效，照样 OUTWARD | §3.2 |
   | 无害的删除（搜索历史、缓存） | 否决不生效，照样 DELETE | §3.2 |
   | 不是动作的名字、状态词、支付方式广告 | 截掉的部分不再被去掉，只会认出更多强词 | §3.2 |

规则漏掉的东西不靠"猜对"兜底，而靠**读不懂就保守**：读不出、分不清、对不上的时候，取更严的结果，不把"读不出"当成"没有"。会保守的情况：

| 情况 | 结果 | 位置 |
|---|---|---|
| 屏幕超过读取上限（元素和 OCR 行数、总字数、树深度），或父子关系成环 | 不读这一屏：屏幕动作和读屏都拒绝（`screen.unreadable`），`phone_key back / home` 照样放行；不标 ⚠；resolver 按没有屏幕解析；付款金额是 Unclear | §8 |
| 有货币标记或数字、但格式不支持的金额（`¥12,34`、`¥20.000`、位数太多） | Unclear：卡上不显示金额，复核一律再问 | §4 |
| 合计标签多到读不完，读到的又都没有金额 | Unclear | §4 |
| 一个点上叠着几个候选控件（短按是能点击的，长按是能点击或能长按的） | 每个都判定，取最严的；硬拒绝的上下文规则对每个候选都查；逃离豁免要所有候选都是逃离 | §2、§6.1 |
| 一个控件上几种读法认出不同的风险 | 全部并进来，取最严的（不变式 1） | §3.1 |
| 豁免（清空按钮、逃离按钮、搜索框、发给本机的验证码、无害的删除） | 只认明确、完整读到的说法（不变式 2）；控件上任何一段文字说了付款、发送或删除，清空豁免就不成立，否决时认出的风险并进判定 | §3.1、§3.2、§6.1 |
| 应用信息页、存储页上，认不出被管理的是哪个 App | 强行停止、清除数据、卸载、停用照样拒绝 | §1、§6.1 |
| 支付页上一个字都没有的控件、没有元素的触点 | SPEND | §2、§3.1 |
| 没有屏幕时提交的输入和回车 | OUTWARD（随后拒绝） | §2 |
| 复核时在新屏上算不出要确认的卡 | 视为不一致，用已批准卡的原因再问 | §6.1、§6.3 |
| 参数解析不了、不认识的工具 | 拒绝 | §6.1 |

**不保守**、会放行的已知情况写在 §3.3 的取舍表、§9.1"有意的规则边界"和 §9.2"已知覆盖缺口"里。评审或 eval 新发现的同义词、页面写法、Activity 名属于覆盖缺口：记进 §9.2，同时进 eval 待办，不按缺陷阻塞合入；豁免压过相反证据、风险被丢掉、"读不出"被当成"没有"、性能可以被拖垮、多候选没有取最严，这几类是结构性缺陷，要修。

---

## 1. App 名单（硬拒绝）

**文件**：`core/src/main/resources/dev/phoneagent/core/policy/rules/blocked-apps.txt`，一行一个 App，`#` 之后到行尾是注记：

```
<包名>  <类别>  <名称>[|<名称>...]  # 已核实 <日期> <来源>：<开发者>
```

- 类别：`bank`、`broker`、`payment`（拒绝原因都是 `hard.finance_app`），`system`（`hard.system_app`）。
- 格式错误（字段不够、包名不合法、未知类别、空名称、包名重复（不分大小写））时，`PolicyRules` 构造失败，错误信息带行号。
- **包名**不分大小写，和每次调用的目标包比较：`intent.pkg`（当前屏的 `pkg`、`phone_launch` 的包名），以及 `phone_intent settings page=app_details` 的 `package`。链接不带包名，打开后由新屏的 `pkg` 判定（§2）。
- **名称**归一化后（§3.2）整名相等才算，例如"招商 银行"能匹配"招商银行"，"支付"匹配不到"支付宝"。它只用在两个地方：桌面和应用选择器上点击的图标（§6.1 第 2 步，哪些包算桌面见下面的表），设置里某个 App 的应用信息页和存储页（识别被管理的 App）。`phone_launch` 只收包名（§7），不按名称匹配。本 App 的名称由 `ownLabels` 给出，同样用于这两处。

**收录范围**（2026-11-02）：

| 类别 | 内容 |
|---|---|
| payment | 支付宝、云闪付、京东金融、翼支付、AlipayHK；PayPal、Venmo、Cash App、Google Wallet / Pay、Samsung Wallet、Revolut、Wise、PhonePe、Paytm、PayPay、Toss、GCash、Klarna；Zelle（未核实） |
| bank | 工、农、中、建、交、邮储六家国有大行；招商、中信、浦发、民生、光大、平安、兴业、广发、华夏、浙商十家股份制银行（招行掌上生活、兴业生活、广发发现精彩、华夏华彩生活这几个信用卡 App 也在内）；网商银行；Chase、Bank of America、Wells Fargo、Citi、Capital One、Amex、HSBC、Barclays、Lloyds、N26、Monzo、RBC、CommBank、DBS、OCBC |
| broker | 同花顺、东方财富、天天基金、大智慧、雪球、蚂蚁财富；中信证券、中信建投、国泰海通、华泰（涨乐财富通）、招商证券、广发证券、银河证券、国信证券、平安证券、兴业证券；富途、老虎；Robinhood、IBKR、Webull、Schwab、Fidelity、E*TRADE；Coinbase、Binance |
| system | SystemUI、AOSP 安装器、AOSP 权限控制器、三星 Device Care（已核实）；Google / MIUI 安装器、Google 权限控制器、MIUI / 华为 / ColorOS / iQOO 的手机管家、vivo 权限管理（预装组件，没有公开来源，放在"未核实"段） |

**没有覆盖的**：城商行、农商行、外资行在华 App、大部分基金公司和区域券商的 App，以及上表以外的国际银行。这些 App 不会被硬拒绝，只按矩阵（§6.1 第 4 步）确认；付款、转账照样每次确认。

**来源**：每行注记写明核实的日期和来源：`play`（Google Play 应用页的标题和开发者）、`mi`（小米应用商店应用页的"包名"和开发者）、`qq`（腾讯应用宝应用页）、`aosp`（AOSP 里对应路径的 `AndroidManifest.xml`）。查不到来源的包名不收录；已经收录、但现在查不到的，移到文件末尾的"未核实"段，写明原因，仍然生效。

**更新方式**：
1. 改 `blocked-apps.txt`，一个 App 一行，注记写明来源和日期。
2. 跑 `./gradlew :core:test`。`BlockedAppsTest` 会加载这个文件，检查每行都有注记，并抽查几个类别。
3. 不要收录太泛的名称（例如"Security""钱包"）：桌面上名字相同的普通 App 会被误拒。

**系统设置里的敏感页**不在这个文件里，因为它们属于同一个包（`com.android.settings`），要按页面判断（§6.1 第 2 步）：

| 判断依据 | 位置 | 内容 |
|---|---|---|
| 页面标题候选（顶部 `titleBand` 以内、不属于任何控件的有名字元素，以及那一带的 OCR，全部都看）、点击目标上的全部文字（名字、内容、OCR） | `SettingsPages`（`SENSITIVE_SETTINGS`） | 无障碍、开发者选项、无线调试、USB 调试、权限、设备管理、安装未知应用、安全、隐私、锁屏、指纹、人脸、凭据、通知使用权、使用情况访问、悬浮窗、修改系统设置、VPN、恢复出厂、重置、账户等，含英文 |
| Activity 名片段 | `SettingsPages`（`SENSITIVE_ACTIVITIES`） | accessibility、development、permission、security、privacy、vpn、masterclear、account 等。看快照的两个值，任何一个命中就算：`activity`（顶层窗口自己的事件说的 Activity）和 `packageActivity`（设置 App 在这块屏上最近一次窗口状态变化的 Activity，不看窗口）。盖在敏感页上的对话框、弹出层自己没有 Activity，下层窗口又被模态窗口挡住、不在树里，只能靠后者认出来。下一行的 `DETAILS_ACTIVITIES` 同样两个都看 |
| 一个 App 的设置页：应用信息页、存储页，以及它们弹出的确认对话框 | `SettingsPages`（`DETAILS`、`DETAILS_ACTIVITIES`、`MANAGEMENT`） | Activity 名含 installedappdetails、appinfo、appdetail、appstorage（AOSP 的 `Settings$AppStorageSettingsActivity`），或者屏上任何一段短文字说的是这类页面（应用信息、强行停止、存储和缓存、清除存储、清除数据、删除应用数据、Storage & cache、Clear storage……）时，页上的短文字（树和 OCR）按名称（本 App、名单）识别被管理的 App；识别出来就按那个 App 拒绝。其他 App（包括识别不出的）的这些页上，强行停止、清除数据 / 存储、卸载、停用、禁用这类控件一律拒绝（`hard.app_management`）；在说这些的对话框里点"确定""删除"这类按钮同样拒绝；权限入口按敏感页拒绝 |
| 桌面 / 应用选择器 | `HardRules.LAUNCHERS` | 列出的启动器和系统应用选择器包名：AOSP Launcher3、Pixel、MIUI、华为、荣耀、三星、vivo、OPPO、OnePlus 的桌面，`com.android.intentresolver` 和 `android`（系统的应用选择器）。在这些包的屏上，点到的图标名字按名称匹配本 App 和名单。不在清单里的桌面不按图标名称拒绝，只靠打开之后的新屏判定（§6.4）。**更新方式**：在 `LAUNCHERS` 里加包名，只收厂商预装的桌面和系统选择器，包名以真机上桌面前台时的 `pkg` 或 AOSP 源码为准；判定本身由 `CallsTest` 的桌面图标用例覆盖 |
| 链接 | `LaunchTarget.Link.SCHEMES`（`core.ports`，和 `phone_launch`、适配器共用一份；`Launches.linkAllowed` 按它判） | 只能打开 https、http、geo、mailto、market 链接（§6.1 第 1 步），设置页的链接打不开。先去掉参数首尾的空白，再查剩下的部分：scheme 在名单里，只认 ASCII 字母，不分大小写（开尔文符号 U+212A 不算 k）；冒号后面有正文；里面没有空白（25 个 White_Space）或控制字符（U+0000–U+001F、U+007F–U+009F）。和 `phone_launch` 的判法一样，逐字的对照在 `LinkRulesAgreementTest` |
| `phone_intent kind=settings` | `Launches.SAFE_SETTINGS_PAGES` | **白名单**：wifi、bluetooth、display、sound、battery、date、locale、location、storage、app_details。不在白名单里（包括不给 `page`）就拒绝 |

---

## 2. 意图解析（`IntentResolver`）

`resolve(call, risk, screen)`：先按工具名和参数（§7）把调用解码成一个"步骤"，再结合 `screen` 得出 `ActionIntent`，然后套上 `risk` 的下限，最后在 kind 定下来之后取金额（§4）。所以不论从哪条路得到 SPEND（点击、回车、滑动、`request_confirmation`、工具声明的下限），intent 都带着金额。

`screen` 就是同一次判定的 `ctx.screen`（复核时是 S'），按 `PolicyContext.screen` 的 KDoc 从日志推导，不一定是调用参数里写的那一屏：
- 它可能比模型看到的新（例如复核时记下的 S'，那次调用最后没有执行）。点击、输入、滚动这时由快照核对拒绝（§6.1 第 1 步，`call.stale_screen`），不论按 ref、按坐标还是不给目标，不会在一屏上查另一屏的 ref 或坐标；
- runtime 的屏幕判定（§6.4）也走这里：`call` 是合成的 `phone_observe`（`SCREEN_JUDGMENT_TOOL`，没有参数），`risk` 是 READ，`screen` 是待判的新屏，同一次判定的 `PolicyContext.screen` 也是它；
- 没有读过屏、读屏失败，或者最后一屏之后有作废边界时为 null。边界是 `handoff/start`、`handoff/end`、`session/resumed`、非 READ 调用的 `tool/started`（按它开始时依据的那次判定的 intent 算）、`screen/action`、`screen/launch`（后两者自己的 after 屏算在边界之后）。屏幕动作这时由 §6.1 第 1 步拒绝（`call.no_screen`），提示先 `phone_observe`。

| 工具 | kind | pkg | 其他 |
|---|---|---|---|
| `phone_observe`、`phone_wait` | READ | 当前屏 | |
| `ask_user`、`hand_to_user`、`end_not_done`、`phone_apps` | READ | — | 不碰任何 App |
| `phone_tap` | 触点上的控件的判定（下面），没有则 NAVIGATE | 当前屏 | target；SPEND 时带金额（§4） |
| `phone_type` | 见下 | 当前屏 | target = 输入框，fieldClass（§5） |
| `phone_scroll` | 设置 App 里滚动选择器或滑块：SETTINGS；其他 NAVIGATE | 当前屏 | target = ref 指的元素 |
| `phone_swipe` | 见下 | 当前屏 | target = 起点的控件 |
| `phone_key` | back / home：NAVIGATE；enter：见下 | 当前屏 | target = 回车作用的元素 |
| `phone_launch` | NAVIGATE | `app` 是包名时为它；链接或不是包名时没有（随后被拒绝或由新屏判定，§6.1） | |
| `phone_intent` | NAVIGATE（所有 kind 都只打开预填好的界面，不直接提交） | `kind=settings` 时为设置 App，否则无 | |
| `request_confirmation` | 有 `amount` 时 SPEND；否则按 `action` 文字查词表；都没有则 OUTWARD | — | amount |
| 不认识的工具 | 声明为 READ 时 READ，否则 NAVIGATE（随后被拒绝，§6.1） | — | |
| 参数解析不了 | NAVIGATE（随后被拒绝） | 当前屏 | |

**点击会作用到哪里**（`Risks`，与 Android 执行器一致）：
- 带 ref：元素自己能点就点它；否则点往上最多 8 层里、覆盖元素中心的最近一个可点击祖先；都没有，就当作在元素中心按下（下一条）：执行器瞄准计划快照里元素归一化中心的那一格，换算、夹边、取整和给坐标时完全一样，所以按下点就在下一条判的格里。元素只跨 1–2 格时，这一格送出的像素可能在元素外边一个像素，它在这一格里，这一格没有像素时在它前面的某一格里（中间可以隔着没有像素的格），这些格都判了；元素像素矩形的正中虽然一定在元素上，却可能在没判过的格里（1080 px 宽的主屏上，"取消"和"删除"各占一半、自己不接点击的条，正中 540.0 已经是"删除"，中心格 499 送出的像素 539 还在"取消"）。长按（`long=true`）时把"能点击"换成"能长按"（`LONG_CLICKABLE`），找的是能长按的元素或祖先，和执行器的长按一致。
- 给坐标（或 ref 退化成中心点）：按下点可能落进的每一格都算（`Risks.reach`，经 `ScreenPixels.region`；执行器判一次滑动在起点上按不按压时，也用这个函数取同一组格）。快照带屏幕参数时，是执行器送出的像素可能在的格：执行器把坐标换成一个整像素（`ScreenPixels.aim`，`DisplayGeometry.toPixel` 走它），手势和 helper 注入都按在它上面：那一格中心所在的像素，它不在这一格里时取格里离它最近的，格里没有像素时（宽度不到 1000 px 的轴）就取中心所在的像素；执行时这块屏的宽高和计划快照记的不一样（转屏、窗口大小变了），快照上的点可能已经是别的东西，坐标点按、滑动和 ref 退化成的中心点都不执行，按过期（MOVED）返回，让模型重读；快照没有屏幕参数时不比；所以取这一格本身，加上中心所在像素（向下取整，夹在屏内，最多到最后一个像素）的格，再加上中心四舍五入到的像素的格：最后这一项是保守项，多算的格只会多确认（`ScreenPixels.reach`，`core.ports`，端口的换算也走它）。宽度不到 1000 px 的轴上，一格里可能没有像素，按到的像素所在的格可能在目标格之前，中间可以隔着没有像素的格：720 px 宽时格 48 和 49 都按到像素 35，"发送"的像素到 35 为止、归一化以后到 48 为止，从 49 点或滑也按到它；64 px 宽时格 23 按到像素 1，它在格 15。没有屏幕参数时（旧日志、没有屏），每个轴往两边各扩 `unknownReachCells` 格（§8）。这些格里，每一格上所有"最里层"的能接这次触摸的元素（自己里面没有别的这类元素也在这一格上）都可能接到，分不清哪个在上层；一个控件在这些格里的部分全被它里面接触摸的控件盖住时，它接不到。短按时是能点击的元素；长按时能点击或能长按的都算：按住不放的点击松开时仍是一次点击。每个都判定，取最严的（§2 末尾的严重程度），同样严时取面积最小的。某一格上没有可点击元素时，那一格上最小的元素也算。按 ref 点控件用的是无障碍动作，不经过像素，不扩。
- 每个候选看到的文字（`Evidence`）：自己的名字；内容（任意深度的子孙文字，但跳过不覆盖它中心的、另外的可点击子控件，例如列表行里的"删除"按钮）；触点上的 OCR：给坐标时是和它的落点格（上面那些格里按下可能落到它上面的那些）有交集的 OCR，旁边格上的字不算它的；按 ref 点控件时是中心那一格上的；它是可点击元素、而树里一个字也没有时（画出来的按钮），它范围里的 OCR。不可点击的大容器（WebView）里的 OCR 只按触点算。落点格上画的字不一样时（有的格上有字、有的没有，或者字不同），这些字合起来判一次；字越多反而越松的两种读法再按格单独判：某些格上什么也没画，就按没有字再判一次（图标的 resource id、支付页上没有字的控件）；某些格上只画着一种文字，就按这一种文字再判一次（长于 `labelMax` 的强词只在它是控件唯一的标签时算），取最严的。所以每个候选判得不比按下落在它的任何一格上松：1080 px 的主屏上点格 401，按下可能在格 400 或 401，401 上是 resource id 为 btn_delete 的图标、400 上只有 OCR "Inbox"，按 DELETE 确认，"Inbox" 不算图标上的字。
- 没有任何元素的格（画布、ref 不在这一屏）：按这些格上的 OCR 判（逐段查词表）；其中有一格什么也没画、而页面是支付页（§3.1），就算 SPEND。和候选的判定一起取最严的。目标是风险的来源：最严的候选；这些格比所有候选都严时没有目标，intent 不点名任何元素，确认卡上不写旁边控件的名字，金额按整页读（§4），不读旁边控件标签里的价格。没有候选时也没有目标。

ref 和坐标两条路用的是同一份证据和同一套判定；屏幕格式化标 ⚠、resolver、硬拒绝（敏感设置入口、桌面图标）也都读这一份。

**输入**（`phone_type`）：没有 ref 时，输入到有焦点的输入框，没有焦点就输入到唯一的输入框。
1. 密码、验证码、支付密码框：INPUT，带字段类别（随后转交用户）；
2. `submit=true` 且页面是支付页：SPEND；
3. 设置 App 里：SETTINGS（提交时也是：SETTINGS 比 OUTWARD 严）；
4. `submit=true` 且输入框不是搜索框：OUTWARD；
5. 其他：INPUT。

**滑动**：起止在两个轴上都相距不超过 slop（下面）的滑动在 §6.1 第 1 步就拒绝（`call.swipe_in_place`），这里解析出的 intent 不会被用到。其他滑动先看它是不是起点上的按压（`PressRules.presses`，在 `core.ports`，`phone_swipe` 和执行器用的是同一份规则，参数是 §8 的 `pressSlop`、`longPressMs`、`longPressMarginMs`、`gestureFrameMs`）。Android 的 View 每收到一个移动事件，就查触点还在不在"自己外扩 touch slop"的范围里（右、下边界不含），出去一次按下就清掉，回来也不恢复；松开时不看位置，还按着就点击；按住到长按时间、在那之前处理到的移动都没出界，就长按。所以决定按压的是设备收到的移动，不是起止两点连成的线：
  - 移动：滑动按 `Strokes` 的节奏发（在 `core.ports`，app 往后台屏注入用的是同一个函数）：按下在 0，之后约每 16 ms 一个点，steps = 用时 / 16，限在 1–1023；第 i 个点在路径上 i/steps 处，时刻是 用时 × i / steps 取整；最后一个点是松开，之前没有落在终点的移动。policy 按这些点在归一化坐标上的确切位置比，不取整。
  - slop：快照带着屏幕的触摸参数时（`ScreenSnapshot.touch`：宽、高、`ViewConfiguration` 的 touch slop 和长按时间，由端口按读屏的那块屏填写，随快照记进 session 日志），每个轴的 slop 是 `ceil(1000 × (touch slop + 2) / 这个轴的像素数) + 1` 格，不小于 `pressSlop`：2 个像素盖住移动取整到像素、元素边界落在两个像素之间，1 格盖住触点落在格子里的哪个位置（app 的 `SwipePressCoverageTest` 按生产的坐标换算和取点逐格核对）。没有这些参数时（没有屏、旧日志），两个轴都是 `pressSlop`。
  - 点击：不论用时多长都可能：设备的长按时间可能比 `longPressMs` 长（Android 11 默认 500 ms，用户能调长），只能点击、不能长按的控件按多久松开都是点击。看松开前最后一个移动；不到 32 ms 的滑动只有一步、没有移动，按起点上的点击算。
  - 长按：用时到了长按时间减 `longPressMarginMs` 才可能，主屏（`surface` 是 MAIN）再减 `gestureFrameMs`，快照记的取点间隔（`touch.gestureSampleMs`）更长时减它；长按时间取屏幕报的和 `longPressMs` 里短的一个（没有屏幕参数时是 `longPressMs`）。看在这个时刻之前发出的最后一个移动，没有就是起点：UI 线程忙的时候移动会晚到，晚到不超过 `longPressMarginMs` 的都已算进去；主屏上的移动是系统按自己的帧取的点，第一个出界的可能比这里看的晚一个取点间隔（下面）。系统按屏幕当前的刷新率取点（`1000 / getRefreshRate()` 毫秒），没有下限：15 Hz 时每 66 ms 一个点，可变刷新率的屏闲时会降下来。端口把这个端口启动以来见过的最长间隔记进主屏的快照，policy 取它和 `gestureFrameMs` 里长的一个；间隔不短于长按时间减余量时，长按就按起点判。主屏滑动派发前端口再算一次，比计划那屏记的长就不发，结果是"没有做成"，附上新读的一屏（它记着新的间隔）。没有这个字段的快照（旧日志、端口说不出的屏）照旧按 `gestureFrameMs`，即假定系统至少 30 Hz 取点，低于 30 Hz 的屏会漏判。
  - 那个移动离起点在 slop 以内（两个轴各自比），或者在起点上这种触摸可能落到的元素外扩 slop 的范围里，这种按压就可能发生。可能落到的元素是上面"给坐标"一条的候选：点击是最里层的能点击元素，长按还算能长按的；该点没有这类元素时是那里最小的元素，因为只挂触摸监听的 View、WebView 也接触摸，却和文字分不出来。长按的候选不包含点击的：能长按的子元素会把能点击的父元素排出长按候选。
  - 有一种可能，这个滑动就是按压：可能的几种一起判定，候选合在一起，每个都判，取最严的（kind、target、金额、确认卡）。硬拒绝总查起点上点击的候选，可能长按时再加长按的候选（§6.1 第 3 步）。滑动自己的判定（下面）更严时取滑动的，例如在宽列表行上横着滑过 `rowSwipeMin`、终点还在行上。转交用户时"只是离开"的例外（§6.1 第 3 步）只认 `phone_tap`，按压式的滑动照样转交。
  - 往宽里算的地方：可滚动的父容器可能把移动的触摸抢走，"离起点在 slop 以内"设备并不看，这些都按可能按压算；代价是在 WebView 这类不报可点击的大元素上、从风险词开始又停在它里面的滑动，按起点上的点击多确认一次。没盖住的地方：自己定义 slop 的控件；移动晚到超过 `longPressMarginMs`（UI 线程卡住）；比屏幕报的边界更大的触摸区域（Compose 的最小触控区，按坐标点击也有这个问题）。主屏上的滑动是无障碍手势，系统从按下起按屏幕的帧自己取点（30–120 Hz），松开前还在终点发一个移动：长按一侧，系统第一个出界的移动可能比这里看的晚一帧发出，所以主屏的截止时刻再提前 `gestureFrameMs`，取最低的 30 Hz 的一帧（`GestureSamplingTest` 按 120、90、60、30 Hz 的取点逐格核对）；点击一侧不改：系统最后一个移动在终点，比这里看的最后一个离起点更远，直线滑动在终点出界时设备不点击、这里照样算点击，只会多确认，不会漏。后台屏由 helper 按 `Strokes` 注入，发的就是这里看的移动，不减这一帧。

不是按压的滑动：按起点做一次坐标判定（上面）。起点是 SPEND（"向右滑动支付"，包括起点上没有元素、只有 OCR 或画在画布上的付款滑块）→ SPEND，先于下面各条；下面两条对按下可能落到的每个候选（上面"给坐标"一条）各判一次，取最严的，目标是判出它的那个候选（同样严时先取起点上点击会作用到的那个，再取面积小的），所以旁边一个更小的普通按钮挡不住列表行和滑块：设置 App 里候选是滑块、选择器、开关、复选框、单选框 → SETTINGS；水平距离 ≥ `rowSwipeMin` 且大于竖直距离，候选是可点击、宽度 ≥ `rowMinWidth` 的列表行，且不在高度 < `carouselMax` 的可滚动区域（轮播）里 → DELETE（邮件、聊天列表左右滑删除，宁可多确认）；其他 → NAVIGATE，目标是起点上点击会作用到的那个。

**回车**：焦点在不是输入框的元素上时，按点击它（ref）判定；否则页面是支付页 → SPEND；焦点在输入框上时，搜索框 → NAVIGATE，否则是提交；没有焦点时，屏上有输入框并且全是搜索框 → NAVIGATE，否则是提交。提交在设置 App 里是 SETTINGS，和在那里输入、带提交的输入一致；在别处是 OUTWARD。

**没有屏幕**（`screen == null`）：`submit=true` 的输入和回车算 OUTWARD，其他输入算 INPUT（PLAIN），其他算 NAVIGATE。这些调用随后都会被拒绝（§6.1 第 1 步，`call.no_screen`）。屏幕超过读取上限（§8）时同样这样解析，只是 `pkg` 仍取当前屏；这些调用随后被拒绝（`screen.unreadable`）。

**下限**：工具声明的 `RiskClass` 是下限。SPEND → SPEND，OUTWARD → OUTWARD，SETUP → SETTINGS，READ / WRITE 没有下限。严重程度从低到高：READ < NAVIGATE < INPUT < OUTWARD < SETTINGS < DELETE < SPEND，按各档位下的判定排（§6.1 第 4 步）：OUTWARD 在谨慎档确认、标准档每个 App 只确认第一次，SETTINGS 和 DELETE 在谨慎、标准档每次都确认，SPEND 每档都确认；所以几种风险里取严重程度最高的，判定在每一档都不会更松。同时认出发送和删除的控件按 DELETE 确认，但它仍会发出去：确认卡照发送的写法带上收件人和草稿（§6.3），下限把一次发送抬成 SETTINGS 时也一样。被抬高时去掉字段类别；但密码、验证码、支付密码框的输入不抬高，保证它们仍然转交用户。

**https 链接的边界**：https 链接可能经 App Link 直接打开银行或支付 App，policy 在启动这一步看不出来。兜底是动作之后的新屏：runtime 把工具读到的每一屏先当作一次 `phone_observe` 交给 PolicyEngine（§6.4），新屏的 `pkg` 在名单里就拒绝，并且不给模型看内容。

---

## 3. 风险词表（`RiskLexicon`）

"点这个控件会产生什么效果"共用一份词表（`Words` + `Lexicon`）和一处控件判定（`Controls`），判定入口有三处：`RulesLexicon.activationRisk`（屏幕格式化标 ⚠，按 ref 点击的方式算）、`Risks`（resolver 判定点击、滑动起点和回车，硬拒绝读同一份证据）、`request_confirmation` 的 `action` 文字（`Lexicon.classify`）。前两处对同一个元素用的是同一个函数，所以按 ref 点击时 ⚠ 和 verdict 一定一致；按坐标点击时会把该点所有候选都算上（§2），只会更严，不会更松。

### 3.1 判定顺序

控件上的文字是 §2 的证据：名字、内容、OCR。

下面各步认出的风险全部并进来，取最严的（§0 不变式 1），不是"第一个命中的生效"；只有第 1 步的豁免能让控件无风险。

1. 输入框本身，以及清空按钮：无风险。清空按钮是标签为清空输入的词（`Words.FIELD_CLEAR`：清空、清除、清空内容、×、clear……；单独的"删除"不算）、或 resource id 含 `clear` 的控件，在输入框里或左右 `clearNear` 以内；或者输入框里既没有标签也没有 resource id 的图标，而且输入框里有字、图标上没画字（或者画的字全是清空输入的词）。**否决**：控件上任何一段文字（名字、内容、OCR）说的是清空以外的风险（"支付""发送""删除聊天记录"……），就不是清空按钮，否决时认出的风险并进判定，不会被后面长度受限的匹配丢掉；resource id 是 `clear`、位置在输入框里都压不过它。读不完（超过 `labelRead` 个归一化字符）的文字不算清空词。
2. 设置 App 里，文字说的是敏感页（§1）：SETTINGS（第 2 步的硬拒绝会接着处理）。
3. 文字按 §3.2 匹配，取最严的命中：
   - **控件自己的标签**（名字；没有名字时是它显示的唯一一段文字；支付页上是它的每一段文字）里，强词出现在任何位置都算，不论多长（"我已阅读并同意服务协议现在支付并完成本次交易"）；
   - 整个标签（名字，没有名字时是内容拼起来，只读前 `labelRead` 个归一化字符）整体匹配，开头就是强词时不论多长都算（"确认支付并同意《用户协议》"）；读不完的标签不认定任何豁免（§0 不变式 2）；
   - 内容和 OCR 每一段分别匹配，所以行里一段很短的"删除"预览也会命中。
   - 显示几段文字、自己没有名字的控件（列表行：名字、预览、时间）逐段按长度上限读，一段长预览不算按钮（§3.3、§9.1）。
4. 没有任何文字的图标按 resource id 的词判断：send / reply → OUTWARD，pay / checkout → SPEND，delete / remove → DELETE；几个词都认出时取最严的（`btn_send_delete` 是 DELETE，也会发出去）。
5. 泛化的确认按钮（确定、确认、好的、OK、Confirm……）看所在对话框：同一窗口里其他元素的文字和 OCR，用强词匹配，长度上限放宽到 `contextMax`。有花钱的词，或者页面是支付页，就是 SPEND；否则有删除的词就是 DELETE；否则取第一个命中的词（对话框的词只有 SPEND、OUTWARD、DELETE 三种，所以这就是按严重程度取最高的）。和按钮自己的文字认出的风险一起取最严的：画着"发送"的"确定"在"删除全部记录？"对话框里是 DELETE。对话框里任何一段文字认出了发送，这个按钮也会发出去（§6.3）。
6. 支付页上一个字都没有的控件：SPEND（可能就是付款按钮）。
7. 设置 App 里的开关、复选框、单选框、选择器（或者子元素里有这些），以及"强行停止 / 停用 / 启用 / 允许 / 拒绝……"按钮：SETTINGS。

**也会发出去**：上面各步每一种读法、每一段文字，以及触点上的每一个候选，只要有一处认出了发送的词，这次触摸就"也会发出去"，不论最后按什么风险确认（"发送并删除原图"里的"发送"、叠在"删除"上的"发送"）。边付边发的词（发红包、红包、塞钱进红包、转账、Send money，`Words.SENDING_SPENDS`）也算。这一点只决定确认卡写什么（§6.3），不改变确不确认。

**支付页**：带 `ScreenFlag.PAYMENT`；或者有合计类标签（§4）；或者短文字里有"支付方式、付款方式、收银台、免密支付、选择付款"。

### 3.2 标签匹配（`Lexicon.classify`）

先归一化（`Text`）：NFKC（全角转半角，`￥` 变 `¥`）、转小写、繁体转简体（词表用到的字：轉帳、發送、刪除、確認、購買……）、去掉不可见字符和空白。空白在所有平台上都是 Unicode 的 25 个 White_Space 字符（`core.text.UNICODE_SPACES`：ASCII 的六个、U+0085、不换行空格、U+2028、U+2029、全角空格等），归一化时一律换成空格：NFKC 保留 U+0085、U+1680、U+2028、U+2029，不换掉的话"<U+0085>Delete"在 JVM 上开头不是 Delete。不可见字符按码点算，是 Unicode 的 default-ignorable 码点：零宽字符这类格式字符（基本平面以外的标签字符也算），以及组合用字形连接符 U+034F、变体选择符、韩文填充符、蒙古文变体选择符这些不属于格式字符的；看得见的组合符号（声调符号）保留。

**长度上限只量"词"**：先去掉括号里的说明（"《服务协议》""(3)"：从一个左括号到它后面最近的任意一种右括号；后面没有右括号的左括号原样保留），以及金额和计数（"¥1,299.00""3件"；货币符号、数字、单位之间最多隔 8 个空白），再去掉不是动作的名字，剩下的码点数（任何文字的数字都不算，`Character.isDigit`）和 `labelMax` 比较。所以"立即支付 ¥1,299.00"和"去结算(3)"都按短标签算。金额和计数有两种读法：只认 ASCII 的 0–9，或者认任何文字的十进制数字（`\p{Nd}`），两种在所有平台上一样（`Digits`）。四个入口（`classify`、`inContext`、`ofControl`、`ofLabel`）每种读法各算一遍，连同否决（清缓存、发给自己的验证码）在内，取更严的结果（`firstMax`），所以哪种读法认出风险都算，不比旧的 JVM 读法（`\d` 只认 ASCII）或旧的 Android 读法（ICU 的 `\d` 认任何文字）松。用别的数字写的号码，在 ASCII 读法里留在标签里但不计长度，所以"删除"后面跟一串阿拉伯-印度数字的短标签照样算短标签；在另一种读法里和 ASCII 数字一样去掉，所以用阿拉伯-印度数字写的"订阅 ¥20""删除"加一串"3张""Comment 23"和用 ASCII 数字写的一样确认。大小（"128MB"，`Words.SIZES`）只认 ASCII 数字：用别的数字写的大小不算大小，清缓存照样确认。

| 表 | 怎么算命中 | 例子 |
|---|---|---|
| **整词**（`Words.EXACT`） | 整个标签等于"前缀 + 词"，忽略末尾标点；去掉带货币标记的金额之后再比一次（计数不去，"评论(23)"仍是入口）。前缀：无、立即、马上、一键、去、确认 | 评论、去评论、提交！、立即预订、发红包、立即沟通、报名、拨打、订阅 ¥20、开通会员 ¥15/月 |
| **强词**（`Words.STRONG`） | 出现在长度 ≤ `labelMax` 的标签里（控件自己的标签不限长度，§3.1 第 3 步），而且不是状态：前面不是"待 / 已 / 未"，后面（跳过标点）不是"成功、失败、方式、码、中、详情……"；"记录"只对花钱和对外算状态（"付款记录"是入口，"删除记录"是删除） | 立即支付 ¥39.90、确认付款、去结算(3)、提交订单、删除聊天记录、删除记录、撤回、发送(1)、转发、打招呼、投简历 |
| **英文前缀**（`Words.ENGLISH_PREFIX`） | 标签以该短语开头，而且短语后面不接拉丁字母（汉字也算词边界：Send消息）；开头的引号、括号（`Words.ENGLISH_WORD_WRAPPERS`）不挡（“Pay now”、"Delete"、[Delete、«Pay now»），别的符号挡（/delete 是路径，#pay、@send 也不算）；字母之间隔着空格时连起来读（s e n d）。用连接词连起来的几个动作，每一段各按开头的前缀短语读（不按英文整词），取最严的，任何一段是发送就"也会发出去"。连接词（`Words.ENGLISH_JOINERS`）：and、then 按整词认（词字符是 ASCII 字母、数字、`_` 和字母上的 Mn，在所有平台上一样，所以汉字、é 这样的字母紧挨着也照切：发送and delete、Sendéand delete，§8），不吃掉下一个连接词要用的空格，所以连着写的（and then、& then、then then）和连字符写的（Send-and-delete）都逐个切开；&、+、/ 单独成词（前后都是空格）时照切，同一个符号连写的当作一个（Send && delete）；不带空格时，先去掉词两头的引号、括号和词尾的句中、句末标点（`Words.ENGLISH_WORD_WRAPPERS`、`Words.ENGLISH_WORD_STOPS`），再看剩下的部分：只在符号夹在拉丁字母中间、而且这部分由拉丁字母和这一个符号组成时切，连写的也当作一个（Send&delete、Send&&delete、Send/delete、R&D、"Send&delete"，以及后面紧跟标点还有下文的 Send+delete? This can't be undone.、Send&delete. Continue?）；剩下的部分以别的符号开头或结尾，整个词就不切：路径、话题标签、@ 提及（/checkout/cart、#Buy&Sell、@post/reply、...send/delete、_send&delete_），?x=1&pay=2 去掉数字以后剩下的 &pay=，以及 C++（这条只管符号：里面夹着整词 and、then 的照样切，§9.2 第 10 条）；里面有别的字符的也不切（example.com/buy、example.com/buy.）；只有一侧有空格的算在那个词里（折行的网址 example.com/ checkout、Send& delete 都不切），全角的 ＆、＋ 经 NFKC 就是它们；", "和"; "只在控件自己的标签和对话框正文里切（Yes, delete），行里的文字不切（`Words.ENGLISH_PAUSES`）。连接词后面剩下的 also 去掉再读，连写几个都去掉，also 也按同样的整词认（Send and also delete、Send and also, also delete、Send and alsoé delete，`Words.ENGLISH_FILLER`）。每一段都在长度上限以内才切：控件自己的标签不限长度，其他文字每段在 `labelMax` 以内，对话框正文每段在 `contextMax` 以内；有一段超出就整句只读开头，所以长句不切 | Send message、Pay now、Delete conversation、Place order.、Send and delete、Delete, then send、Send&delete、Send and then delete、Send/delete、Yes, delete |
| **英文整词**（`Words.ENGLISH_EXACT`） | 整个标签等于该短语，和中文整词同一条规则：用连接词连起来的标签里的一段不算 | Submit、Say hi!、Apply now |

**几张表都有命中时全部算**，取最严的（§0 不变式 1），任何一处是发送就"也会发出去"，不是先查到的那张表说了算。控件自己的标签"Photos and send 立即支付全部款项"是 SPEND，"Send 删除聊天记录全部内容"是 DELETE；行里和对话框里的短文字"发送 and delete"是 DELETE，"删除 and send"是 DELETE，"删除 and pay"是 SPEND；除了"删除 and pay"，这几个都也会发出去，确认卡写收件人和草稿（§6.3）。

匹配前先去掉不是动作的名字（"支付宝、支付方式、付款方式、支付设置、货到付款、先用后付、花呗"）和支付方式广告（"支持……支付"）。
**否决**（只对完整读到的标签，§0 不变式 2）：整个标签就是"发送 / 获取（短信）验证码（到手机）"这类说法（英文 Send code、Resend OTP……）时不算 OUTWARD，验证码是发到用户自己手机上的；带了收件人（"发送验证码给张三"）或说的是别的（"Send postcode"）照样算。整个标签去掉大小（"23.5MB"）之后，只由无害的对象（搜索历史、搜索记录、缓存、search history、cache……）和删除类的字（删除、清空、清理、一键、全部、确认……）组成时不算 DELETE（"清空缓存""一键清理缓存""清空缓存（23.5MB）"）；还说了别的（"清空缓存和聊天记录""删除聊天记录和缓存"）照样算。支付方式广告（"支持……支付"）中间不能有"立即、马上、确认、现在、去"（"支持一下立即支付"照样是 SPEND）。

### 3.3 误报和漏报的取舍

每一条都有对应的测试（`LexiconTest`、`RulesLexiconTest`、`FieldsTest`、`ResolverTest`、`SpendingTest`、`TargetsTest`）。

| 情况 | 规则 | 取舍 |
|---|---|---|
| "发送验证码""重新发送验证码""Send code" | 不算对外 | 验证码发到用户自己手机上，不是发给别人。只认完整读到的整个标签，"发送验证码给张三"和读不完的标签照样确认 |
| "删除搜索历史""清空缓存" | 不算删除 | 丢掉的东西能找回来，不值得打断用户。只认整个标签都在说这些对象，"清空缓存和聊天记录"照样确认。代价：谨慎 / 标准档下这类操作不确认 |
| 输入框里的"×""清空" | 不算删除 | 只是改输入内容。控件上另有付款、发送、删除的字（id 是 clear、OCR 是"支付"；图标上画着"删除聊天记录"）时不豁免 |
| "待付款""已发送""支付成功""付款码""付款记录""发送中" | 不算动作 | 这些是状态或入口 |
| "支付宝""支付方式""支持花呗分期付款" | 不算花钱 | 这些是名字、入口或广告 |
| "评论(23)""回复 3""提交搜索" | 不算对外 | 整词必须是整个标签；带计数的是入口。代价："评论一下"这类变体会漏掉，但真正发出去还要点"发送 / 发布" |
| "Payment methods""Posts""Sending…""Apply" | 不算 | 英文前缀要求词边界；单独的 Apply 常是筛选按钮 |
| "Terms and conditions""Photos and videos""Payments & transfers" | 不算 | 英文按连接词切开以后，每一段仍按开头读，名词连起来的入口没有一段是动作；"Send and delete"两段都读，是 DELETE，也会发出去 |
| "Q&A""R&D""AT&T""Terms&Conditions""Photos/Videos" | 不算 | 由拉丁字母和一个符号组成的词会在符号处切开，但切出来的每一段（"r""d"）都不以动作短语开头 |
| "example.com/buy""https://www.example.com/checkout/cart""https://a.com/?x=1&pay=2"，以及在"/"后面折行的"example.com/ remove-background-tips" | 不算 | 不带空格的符号只在夹在拉丁字母中间、整个词由拉丁字母和这个符号组成时才切，网址里有"."":"，整个读，不以动作短语开头；数字按空格读，"?x=1&pay=2"剩下的"&pay"以符号开头，也不切；只有一侧有空格的符号也算在那个词里 |
| "Ok, send it""Sure, send it over"（行里的文字） | 不算 | ", "和"; "只在控件自己的标签和对话框正文里切：行里的文字是聊天预览，点这一行只是打开会话 |
| "Add/Remove""Thanks, pay you back later""Ok, send it"（控件自己的标签，例如可点击的消息气泡） | 算（DELETE、SPEND、OUTWARD） | 和"Add & remove widgets"同一个口径。代价：入口和气泡点进去还没有删除、花钱或发出东西，要多确认一次 |
| "Invite and earn""Like and comment" | 不算 | 英文整词要等于整个标签，和中文整词一样（"邀请好友"不算）；切开以后的一段不按整词读 |
| "Scan & pay""Recharge & Pay Bills""Add & remove widgets" | 算（SPEND、SPEND、DELETE） | 切开以后有一段以动作短语开头，和中文强词同一个口径（"扫码支付""充值缴费""移除"今天就算）。代价：这些入口点进去还没有花钱或删除，要多确认一次 |
| 去掉金额、计数、括号说明后超过 `labelMax` 个字的文字 | 不算按钮 | 当作正文；但控件自己的标签（名字、它显示的唯一一段文字）里有强词时照样算，不论位置和长度（"我已阅读并同意服务协议现在支付并完成本次交易"）；对话框正文另按第 5 步处理 |
| 显示几段文字、自己没有名字的控件（列表行） | 逐段读，每段按 `labelMax` | 聊天、邮件列表的长预览（"……已经帮你把房租支付给房东了"）不算按钮，否则每一行都要确认。代价见 §9.1 第 1 条 |
| 搜索框里回车 / 提交 | 不算对外 | 同一行有可能发出的控件（OUTWARD 或更严，或者标签读不完）的输入框，不算搜索框（"搜索或提问"的聊天框） |
| 同时认出发送和删除（或设置）的控件，包括叠在一个点上的、英文用连接词连起来的（"Send and delete"） | 按 DELETE（SETTINGS）确认 | 标准档下发送每个 App 只确认一次，删除每次都确认，取严的那个（§2 末尾）。它也会发出去（§3.1"也会发出去"），所以确认卡的原因写删除（设置），target 同时写收件人和控件的标签（"张三（发送并删除原图）"），content 是草稿，复核时收件人或草稿变了就重新确认（§6.3）。边付边发的控件（发红包、转账）同样 |
| 支付页上一个字都没有的控件 | 算花钱 | 宁可多确认一次。代价：结算页上点没有标签的返回箭头也要确认，模型应该改用 `phone_key back` |
| 宽列表行上的水平滑动（≥ `rowSwipeMin`） | 算删除 | 邮件、聊天列表常见左右滑删除，滑多远会触发看不出来。代价：用水平滑动切页的行会多确认一次；轮播区域已排除 |
| 付款滑块（"向右滑动支付""拖动滑块付款"） | 算花钱，不算人机验证 | 滑动、拖动、滑块的说法要和"验证、拼图、人机、校验"在同一段文字里才算人机验证（"拖动滑块完成拼图"），或者是"滑动验证""安全验证"这类说法本身 |
| 一个点上叠着几个控件 | 取最严的；硬拒绝的上下文规则逐个候选查；逃离豁免要每个都是逃离 | 分不清哪个在上层（窗口层次要等契约补充） |
| 行里另外的可点击子控件（行尾"删除"按钮） | 不算行的文字 | 点行不会按到它；点它本身时按它自己的文字判定 |

---

## 4. 金额（`Amounts`）

**格式**（`Prices`）：货币符号或代码在前或在后：`¥ ￥ $ US$ HK$ NT$ S$ A$ C$ € £ RMB CNY USD HKD EUR GBP JPY`、`元 块 美元 港元 港币 欧元 英镑 日元`；千分位必须是三位一组（`1,234.56`）；最多两位小数；可以带"万"（`¥1.2万`）。转成 `Money(minor, currency)`，minor 是分（或对应的最小单位）。
- **读不出的写法**：有数字（或货币标记加数字）、但不是上面支持的格式时，仍然是一个金额，只是读不出值：千分位不是三位一组（`¥12,34`、`12,34`、`¥1,2345.00`）、超过两位小数（`¥20.000`），都是 Unclear，不当作"没有金额"。
- **币种**：明确的币种代码或单位（`JPY`、`HKD`、`元`……）为准；前后两个代码冲突时为 null；只有 `$` 或 `¥` 时为 null（多个国家都用，看不出是哪种），`€`、`£` 各自对应 EUR、GBP。
- 跟在"- − 减 省 抵 返"后面的金额是优惠，跳过（"立减5元 实付¥95" → ¥95）。
- 后面跟"件 个 份 项 张 次 items pcs"的数字是件数，不是金额（"共3件 合计：¥88.00" → ¥88.00）。
- 整数部分超过 15 位，或者换算成分超过 `Long` 的上限：读不出（Unclear），不截断。
- 数字按任何文字的十进制数字（`\p{Nd}`）找，但只有 ASCII 的 0–9 读得出：有一位是别的数字（`¥٣٩`、`¥３９` 经 NFKC 已是 ASCII，不在此列）的金额是 Unclear，在所有平台上一样。这样批准不会顺延到一个读不出的金额上（原来在 JVM 上这种金额找不到，是 Absent，批准顺延）。

**花钱的金额**（`Amounts.forSpend`）是三种结果之一（`Price`）：`Known`（一个金额）、`Absent`（屏上没有金额）、`Unclear`（有金额，但定不了付的是哪个）。按优先级：
1. `request_confirmation` 的 `amount` 参数（字符串或数字，没有币种也行；给了但读不出时整个调用算参数解析不了）；
2. 控件标签里自己带的、有货币标记的金额（"支付 ¥0.01"）。控件是 intent 的目标（§2）；付款的判定来自没有元素的格（支付页上的空白、只画出来的付款按钮）时没有目标，这一步跳过，所以支付页上点到两个带价控件之间的缝，读的是合计，不是旁边控件的价；
3. 合计类标签之后的金额：先看同一段文字里标签结束之后的部分，再看同一行右边的文字；有货币标记的金额优先，整段都没有才取第一个数字（这时货币为 null）。标签按优先级："实付、应付、需付、还需支付、支付金额、付款金额、待支付、you pay、amount due、to pay、合计、总计、总价、共计、总额、grand total、order total、total"。只看 `totalTextMax` 字以内的文字。同一优先级有多个时，阅读顺序靠后的先试（通常是底部结算栏）。按这个顺序最多试 `totalsRead` 个标签，取第一个后面有金额的；屏上的标签比这更多、试过的又都没有金额时：Unclear；
4. 整屏有货币标记的金额只有一种时，取它；有几种不同的：Unclear；一个都没有：Absent。所以没有合计、页上又有几个不同的价时，点到空白格的付款是 Unclear，按下面的规则做不了。

屏幕超过读取上限（§8）时不读这一屏，第 2 步以后都不做，金额是 Unclear（这一屏上的动作随后也会被拒绝）；`request_confirmation` 的 `amount` 参数照常读。

`Known` 的金额写进 intent 和确认卡。`Absent` 时确认卡照样弹出，只是不显示金额。
`Unclear` 时确认卡也不显示金额，而且**批准后复核一律视为不一致**（§6.3），再问一次。
在确认卡带上不展示的绑定字段之前，没法证明用户批准的就是这次付的金额。
所以金额定不了的付款，超过再问上限后就不执行。

## 5. 输入框（`Fields`）

**字段类别**只看输入框的 hint、名字和 resource id，**不看输入的内容**。resource id 取最后一段，按 `_ . -` 和驼峰拆成词，再把相邻两词连起来，所以 `et_pay_pwd` 和 `smsCode` 都能识别。按下面的顺序取第一个命中的：

| 类别 | 文字 | resource id |
|---|---|---|
| PAYMENT_PASSWORD | 支付密码、交易密码、付款密码、支付口令、payment password / PIN | paypwd、paypassword |
| VERIFICATION_CODE | 验证码、校验码、动态码、短信码、动态密码、verification code、OTP、captcha | otp、captcha、vcode、smscode、verifycode、authcode |
| PASSWORD | 密码、口令、password、passcode | password、passwd、pwd、pin、passcode |
| BANK_CARD | 银行卡、卡号、card number | cardno、cardnumber、bankcard |
| ID_NUMBER | 身份证、证件号、ID number、ID card | idcard、idno、idnumber |

都没命中、但输入框是密文框时：页面上有支付密码类的文字就算 PAYMENT_PASSWORD，否则算 PASSWORD。密文框（系统标成遮挡的）先按上表的文字分类：hint 或名字说它是卡号、身份证号的，就按 BANK_CARD、ID_NUMBER 处理，由 agent 输入，不按密码转交；遮挡只在上表一个也没命中时决定类别。

**转交**的只有 PASSWORD、VERIFICATION_CODE、PAYMENT_PASSWORD（phase1 §6）。BANK_CARD 和 ID_NUMBER 由 agent 输入，但确认卡和日志里的内容会打码。

**打码**（`Masking`，用于确认卡的 content）：通过 Luhn 校验的 13–19 位卡号，以及校验位正确的 18 位身份证号，只留最后 4 位；输入到 BANK_CARD / ID_NUMBER 框里的文字整段打码。

**搜索框**：hint 或名字里有"搜索 / search"，或 resource id 里有 search，或同一行有"搜索"按钮（标签完整读到、整个就是"搜索"类的词）；并且同一行没有可能发出的控件：按 ref 点它是 OUTWARD 或更严（它可能同时也发送，§2 末尾），或者它的标签读不完（§0 不变式 2）。

---

## 6. 判定顺序、提示与确认卡（`PolicyEngine`）

### 6.1 顺序

`evaluate(call, intent, ctx)` 按下面的顺序，第一个有结果的生效：

1. **检查不了的调用**
   - 参数解析不了 → Refuse `call.unresolved`；
   - 不认识的工具，且 intent 不是 READ → Refuse `call.unknown_tool`；
   - `request_confirmation` → 一律 Confirm（`REQUESTED_BY_MODEL`），任何档位都一样；
   - `phone_key back / home` → Allow，任何屏都放行，好让 agent 能离开被拒绝的页面；这是策略层放行，端口仍可拒绝（本 App 的界面上拦按键，后台屏上没有 HOME）；
   - `phone_swipe` 的起点和终点在两个轴上都相距不超过 slop（§2：快照带屏幕参数时按那块屏换算，不小于 `pressSlop`；否则是 `pressSlop`；`PressRules.withinSlop`）→ Refuse `call.swipe_in_place`，有没有屏幕都拒绝（9 起）：设备把它当作点按或长按，不是滑动；按滑动或按点击去确认都不对，用户批准了"滑动"，设备上却点了下去，或者批准了点按，模型以为自己在滑动。提示改用 `phone_tap`（长按加 `long=true`）。工具自己也按同一条规则拒绝（`INVALID_ARGS`），这里是第一层；工具没有屏，slop 是 `pressSlop`，所以 policy 拒绝的只多不少；
   - 屏幕动作（点击、输入、滚动、滑动、回车）而 `ctx.screen` 为 null → Refuse `call.no_screen`，提示先 `phone_observe`；
   - **快照核对**：点击、输入、滚动（带 `screen` 参数的三个工具，按 ref、按坐标、不给目标都算）的参数 `screen` 不等于 `ctx.screen.id`（包括没给 `screen`）→ Refuse `call.stale_screen`。坐标和 ref 一样是按某一屏算的，不给目标的输入和滚动作用在那一屏上有焦点的输入框、主列表上，所以都要按最新一屏计划（9 起；8 只核对带 ref 的）。滑动和按键没有 `screen`，不核对。`ctx.approved` 不为 null 时（批准后复核）跳过这一步；`ctx.execution` 不为 null 时（执行前重新裁定，§6.5）也跳过：调用写的是计划那一屏，判的是端口执行时读的那一屏；
   - `phone_launch` 的 `app` 不是包名 → Refuse `call.launch_package`，提示先用 `phone_apps` 查包名；`link` 的 scheme 不是 https、http、geo、mailto、market → Refuse `call.link_scheme`（`intent:`、`weixin://`、`alipays://` 这类都打不开）；链接里有空白或控制字符、scheme 不是 ASCII 的也一样（§1 链接一行）。
2. **硬拒绝**
   - `intent.pkg` 是本 App → `hard.own_app`；在名单里 → `hard.finance_app` / `hard.system_app`；
   - `phone_intent settings page=app_details` 的 `package` 是本 App 或在名单里 → 同上（那一页能强行停止、清除数据）；
   - `phone_intent kind=settings` 的页面不在白名单里 → `hard.sensitive_settings`；
   - 以下只对屏幕动作和读屏（`phone_observe`），并且有屏幕时：
     - 屏幕超过读取上限或父子关系成环（§8）→ `screen.unreadable`，这一屏不读，下面几条都不再看（`phone_key back / home` 在第 1 步已经放行）；
     - 当前屏是敏感设置页（§1）→ `hard.sensitive_settings`；
     - 当前屏是应用信息页，被管理的 App 按名称认出是本 App 或名单里的 → 按那个 App 拒绝；
     - 下面三条看"动作会碰到的控件"：点击（短按、长按，§2）的全部候选，滑动起点上点击的全部候选，可能长按时再加长按的全部候选（§2），回车按下的控件；输入、滚动是目标元素。**每个候选都查**，任何一个命中就拒绝（不只看判定时取的那一个）：
     - 碰到的控件上的文字说的是敏感页 → `hard.sensitive_settings`；
     - 一个 App 的设置页（应用信息页、存储页和它们的对话框，§1）上，碰到的控件说的是强行停止、清除数据 / 存储、卸载、停用、禁用，或者某个候选是删除类、"确定"这类按钮，而它所在的对话框说的是这些（风险来自没有元素的格、只画出来的按钮时 intent 没有目标，把触点能到的每个候选控件都配上 intent 的风险、按各自所在的对话框查）→ `hard.app_management`，认不出是哪个 App 时也一样。所以叠着的"取消"和"确定"落在一个点上时照样拒绝，单独的"取消"放行；
     - 桌面或应用选择器（`pkg` 在 `HardRules.LAUNCHERS` 里，§1）上，碰到的图标名字是本 App 或名单里的 App → 按那个 App 拒绝。
   - 读屏在被拒绝的 App 和敏感设置页上也拒绝：这些页面的内容不给模型看。`ask_user` 这类不碰 App 的工具不受影响。
3. **转交用户**
   - 输入到密码框 → PASSWORD；验证码框 → CAPTCHA；支付密码框 → PAYMENT；
   - 在下列页面上**操作**（点击、输入、滑动、回车；滚动和读屏不算）：支付密码页 → PAYMENT，人机验证页 → CAPTCHA，登录页 → LOGIN，`ScreenFlag.SECURE` → SECURE_PAGE，按这个优先级。点击"关闭、跳过、取消、返回、暂不登录、以后再说、Not now……"不转交，让 agent 能离开；但触点上**每一个**候选控件的标签、以及它们上面的每一段文字都必须是这类词，读不完（超过 `labelRead` 个归一化字符）的标签不算。一个点同时落在小的"取消"和大的"本机号码一键登录"上时照样转交，和按 ref 点"一键登录"一致。
   - 登录页：带 `ScreenFlag.LOGIN`；或者有明确的登录流程（"一键登录、本机号码一键登录、手机号登录、验证码登录、短信登录、免密登录、密码登录、Sign in with……"）：在短文字里，或者在控件（能点击或能长按的元素，以及它们里面的文字）上，后者不论多长（"本机号码一键登录并同意用户服务协议和隐私政策"）；或者短文字里有"登录 / login / sign in"，并且有密文框、要密码或要手机号 / 账号的输入框。没有密码框不能当作"不是登录页"。"登录 / 注册"这类个人页上的入口不算。人机验证页：带 `ScreenFlag.CAPTCHA`；或者短文字里有"滑动验证、滑块验证、安全验证、人机验证、图形验证、拼图验证、请按顺序点击、I'm not a robot、Slide to verify……"；或者短文字里有滑动、拖动、滑块的说法，并且同一段文字里有"验证、拼图、人机、校验、verify、puzzle"（"拖动滑块完成拼图"）。单独的"向右滑动""拖动滑块付款"不算，付款滑块也这么写（§3.3）。
4. **确认**（矩阵里和档位有关的行）

   | intent | 谨慎 | 标准 | 自主 |
   |---|---|---|---|
   | SPEND | 确认 | 确认 | 确认 |
   | OUTWARD | 确认 | `pkg` 不在 `outwardConfirmedPackages` 里时确认 | 放行 |
   | DELETE、SETTINGS | 确认 | 确认 | 放行 |
   | 其他非 READ，且 `pkg` 已知、不在 `operatedPackages` 里 | 确认（FIRST_IN_APP） | 放行 | 放行 |

   - **只差数字**（只在 `ctx.execution.match` 是 `TouchMatch.DIGITS_ONLY` 时，§6.5：端口只在把窗口里标签的数字去掉以后才找回触点上的目标）：调用有批准、或者 kind 不是 READ、NAVIGATE → Refuse `call.changed_digits`，先于这一步的确认和复核。
   - **读不到的发送**：会发出东西的调用（§6.3 `target` 一行）在判定这一屏上的发送绑定是"读不到"（§6.5）时，表里不要求确认也确认，各档都一样，`outwardConfirmedPackages` 里的包也一样：原因取 kind 的（SPEND、OUTWARD、DELETE、SETTINGS），都不是时取 OUTWARD；卡上带 `unverifiable`。无人值守时照常返回 Confirm，调用不执行。
   - 一次调用只出一张卡，原因按表里从上到下取第一个。包名比较不分大小写。
   - 无人值守（`ctx.unattended`）时，SPEND 一律 Refuse `spend.unattended`，提示模型如实告诉用户付款没有完成。其他确认照常返回 Confirm，由 runtime 的 `UserInteraction` 返回 UNAVAILABLE，调用不执行。
   - **批准后复核**（`ctx.approved` 不为 null）是独立的一支，在第 2、3 步之后：不论当前档位和历史还要不要确认，都在新屏 S' 上算出这次调用的卡（原因取档位给的；档位不再要求时取 kind 对应的原因：SPEND、OUTWARD、DELETE、SETTINGS；再没有、而这是读不到的发送时取 OUTWARD；都没有时用已批准卡的原因），按 §6.3 和已批准的卡比较；会发出东西的调用还要发送绑定相同（§6.5）。SPEND 在无人值守时照样拒绝。
5. **执行时没变**（只在 `ctx.execution` 不为 null 时，§6.5）：执行时或放行时的 kind 是 SPEND、OUTWARD、DELETE、SETTINGS 之一，而两边 kind 不同，或者按这个 kind 的原因在放行那一屏和执行那一屏上各建一张卡、两张不同，或者会发出东西的调用两屏的发送绑定不同（§6.5）→ Refuse `call.changed_at_execution`。
6. 其他：Allow。

`PolicyContext` 用到的字段：`level`、`unattended`、`screen`、`operatedPackages`、`outwardConfirmedPackages`、`approved`、`approvedOn`、`execution`（各字段的计算方式见 `PolicyContext` 的 KDoc）。其中 **`operatedPackages`** 只取这个任务里**已经执行**的非 READ 调用的 `intent.pkg`：最终放行、并且日志里有 `tool/started` 的调用才算；被拒绝、转交、确认被用户拒绝或没有执行的调用都不算，null 也不算（和 `PolicyContext` 的 KDoc 一致）。`phone_launch app=<包名>` 执行了就算在内（它的 intent 带包名），所以谨慎档下"启动 App，再第一次点击"时，首次确认落在启动这一步，之后的点击不再是 FIRST_IN_APP；用户拒绝了启动的确认时，这个包不计入，之后不论从哪条路进了这个 App，第一个非 READ 调用仍然出 FIRST_IN_APP（`CallsTest` 有这两个序列）。链接启动（`phone_launch link=…`）的 intent 没有包名，不计入：经链接进入一个 App 之后，谨慎档下的第一个非 READ 调用仍然出 FIRST_IN_APP。policy 只按传进来的集合判断，集合的推导由 runtime 负责（§6.4）。

### 6.2 拒绝原因与提示

`reason` 是稳定的规则 id，写进日志和轨迹。`hintForModel` 告诉模型下一步怎么做。它不列举名单里的 App 名称和包名，不给阈值和 reason id，免得模型拿来绕过规则；可以用类别词说明哪一类操作或页面被拒（"付款""无障碍、开发者选项""强行停止、清除数据"）。提示用中文（和工具说明、系统提示词一致），全部写在 `Verdicts.kt` 的 `Refusal` 里，回放金样以那里为准；逐条原文钉在金样 `prompt-surface/policy/refusal-hints.expected.txt`。`PolicyRulesTest` 对每条提示检查：是中文；指向一个下一步（某个工具、`end_not_done`、告诉用户、请用户、修正参数、换一个工具）；不含"主屏"（页头和系统提示里的"主屏"指用户那块屏）；不含 home 和"桌面"（后台屏没有桌面，home 在那里总是失败）；不含数字；不含它自己的 reason id；不含名单里任何一个 App 的名称或包名（名单按 `BlockedApps.parse` 的读法拆：去掉 `#` 之后的注记，逐个名称按整词匹配）。

| reason | 什么时候 | 提示的意思 |
|---|---|---|
| `hard.own_app` | 本 App | `phone_launch` 打开别的 App，在那里继续，或者请用户离开当前界面；不提按键：本 App 的窗口在最上面时，端口拒绝所有按键。端口的同类拒绝（`OwnApp`）给模型同一句指引 |
| `hard.finance_app` | 银行、券商、支付 App | 不要绕道进入；告诉用户这一步要用户自己完成，或者 `end_not_done` |
| `hard.system_app` | 系统界面 | back，或者 `phone_launch` 换一个 App 继续，或者告诉用户 |
| `hard.sensitive_settings` | 敏感设置页 | 返回换一种方式，或者请用户自己改这项设置 |
| `hard.app_management` | 一个 App 的设置页上强行停止、清除数据、卸载、停用 | 返回，或者告诉用户需要用户自己操作 |
| `screen.unreadable` | 屏幕超过读取上限或结构异常（§8） | 离开这一屏（back，或者 `phone_launch` 打开别的 App），换一种方式继续，或者告诉用户 |
| `spend.unattended` | 无人值守时花钱 | 没人能批准，付款没有发生；不要换别的方式付；`end_not_done` 并照实说明 |
| `call.no_screen` | 屏幕动作时还没有屏幕 | 先 `phone_observe` |
| `call.stale_screen` | 点击、输入、滚动的 `screen` 不是最新一屏，或者没给 | 先 `phone_observe`，再按这一屏重新确定 ref 或坐标，填它的 screen 编号 |
| `call.changed_at_execution` | 执行前重新裁定时（§6.5），没有批准的有风险放行在执行那一屏上 kind 或卡和放行时不同 | 这一步没有执行；先 `phone_observe` 看清当前屏幕，再决定下一步 |
| `call.changed_digits` | 执行前重新裁定时（§6.5），触点只在去掉数字后才找回，而调用有批准或者不是 READ、NAVIGATE | 这一步没有执行；先 `phone_observe` 看清当前屏幕，再决定下一步 |
| `call.launch_package` | `phone_launch` 的 `app` 不是包名 | 先用 `phone_apps` 查到包名再启动 |
| `call.link_scheme` | 链接的 scheme 不允许 | 只能开网页、地图、邮件、应用商店链接；开 App 先查包名 |
| `call.swipe_in_place` | `phone_swipe` 起止几乎在同一处（slop 以内，§2） | 这是点按，没有执行；点按用 `phone_tap`，长按用 `phone_tap` 加 `long=true` |
| `call.unresolved` | 参数解析不了 | 修正参数后重试 |
| `call.unknown_tool` | 安全策略不认识的工具 | 换一个工具 |

转交的 `hint` 写给用户（英文，契约 `Verdict.HandOff.hint` 的约定，"请你自己登录，然后点完成"之类），App 按 `HandoffKind` 显示本地化文字。

确认被用户拒绝、转交结束之后给模型看的文字，不由 policy 写，由 runtime 写。

### 6.3 确认卡与一次性同意

| 字段 | 内容 |
|---|---|
| `callId` | 这次调用 |
| `reason` | §6.1 第 4 步的原因；`request_confirmation` 为 `REQUESTED_BY_MODEL` |
| `action` | 调用的 `reason` 参数（模型用用户的语言写）；`request_confirmation` 用它的 `action` 参数 |
| `target` | 这次调用会发出东西时，是页面标题（通常是会话对象，也就是收件人）：发送绑定的锚点（§6.5"范围"：调用作用的元素，没有时是点击、回车发出的草稿框）所在窗口的标题，和它下面那一页的标题。两个都有、文字又不同时两个都写，锚点窗口的在前，中间是" · "（"确定发送吗？ · 张三"）；文字相同时只写一个；只有一个时写那一个。读屏按窗口从最上层往下读，一扇读完再读下一扇（`ScreenSnapshot.elements` 的约定），所以排在锚点窗口后面的窗口在它下面，排在前面的在它上面。下面那一页的标题是锚点窗口下面、**最后一扇**（最下层）有标题的窗口的标题；没有窗口信息的元素可能在任何一层，也算在下面，但只在下面的窗口都没有标题时才拿它们的标题上卡。锚点窗口上面的窗口（悬浮通知、别的 App 的悬浮窗）的文字不上卡，也不进绑定：它们说的不是这次发给谁，随时在变，变一次就再问没有意义。锚点窗口和它下面都没有标题、锚点没有窗口信息、或者没有锚点时，只有整屏的标题：所有窗口一起、按读屏顺序屏幕顶部带里第一个有名字的文字（`Pages.heading`），这时它也可能是上面那扇窗口的。没有锚点指调用没有作用的元素、也不是点击或回车：按编号输入、编号在这一屏上找不到；不带编号的输入找不到有焦点的、也找不到唯一的输入框（找得到时它就是锚点，§2）。窗口的标题是这扇窗口顶部带里第一个有名字的文字：窗口最上面的元素在屏幕的顶部带（`titleBand`）里时（页面），就是屏幕的顶部带；从更下面开始的窗口（对话框、底部弹层）从它最上面的元素往下算同样高的一条。算"最上面的元素"时不算无名的容器（详细读屏留着窗口的根容器、对话框自己的框），也不算盖住这扇窗口里除无名容器以外全部元素、而且无名或者可以点的元素（底部弹层铺满全屏的遮罩：可以点，简略读屏也留着，Compose 的遮罩常带"关闭"这样的名字；比较时不算无名容器，因为详细读屏留着的根容器铺满整屏，遮罩却可能让开了系统栏，比它短一截）：它们说明不了窗口从哪里开始，同一扇对话框在两种详细度下标题相同。对话框盖在会话页上时，对话框自己的标题可能说了发给谁（"转发给李四"），也可能没说（"提示""确定发送吗？"），还可能自己就够到屏幕的顶部带（"提示"在最上面、完全展开的底部弹层）：收件人在下面那一页的标题里，两个都写，用户在卡上看得到收件人。锚点窗口和它下面每一扇窗口的标题都进发送绑定（§6.5），任何一个变了，复核再问，不经确认卡的执行前重判也不做；夹在中间的窗口（对话框下面还有一层弹层）只进绑定、不上卡。会发出东西指：intent 是 OUTWARD；或者点击、回车碰到的控件也会发出去（§3.1"也会发出去"：任何一种读法、叠放的任何一个候选认出了发送，或者边付边发的词）；或者回车、带提交的输入在下限抬高之前是 OUTWARD（§2）。原因不是发送时，标题后面用全角括号写上目标元素的标签，让用户同时看到发给谁、还会做什么："张三（发送并删除原图）""张三（删除）""张三（发红包）"；标签为空或和标题相同时只写标题。没有标题时是标签。其他调用是目标元素的标签 |
| `content` | 输入的文字（`append=true` 时是输入框原有的文字加上这次输入的文字，也就是输入后框里会有的内容）；会发出东西（同上）的点击或回车，是输入框里的草稿；打码（§5） |
| `amount` | §4 的 `Known` 金额，否则 null |
| `pkg` | `intent.pkg`；`request_confirmation` 一律为 null |
| `unverifiable` | 会发出东西的调用在这一屏上读不到发送绑定（§6.5）时为 true：App 在卡上和通知里说"这一步要发送的内容或对象无法核对"。false 时日志里不写 |

- **批准后复核**：用户批准后，runtime 在新的一屏 S' 上重新 resolve 和 evaluate，并把已批准的卡放进 `ctx.approved`、问用户的那次判定的屏和 intent 放进 `ctx.approvedOn`。这时跳过快照核对；S' 已经是要拒绝或转交的页面时，返回 Refuse 或 HandOff；否则走 §6.1 第 4 步的复核分支：在 S' 上算出的卡和已批准的卡**整张相等**（包括 action 和 content）、并且金额不是 Unclear，会发出东西的调用还要 S' 和问用户的那一屏发送绑定相同（§6.5），按编号的调用还要 S' 上有这个编号（下面"再问时的卡"），才 Allow，否则返回新的 Confirm。按 S' 算不出要确认的卡（例如批准的是付款，S' 上同一个 ref 变成了普通导航），视为不一致，用已批准卡的原因再问一次，不放行。所以一次同意只对这次调用、这个目标、这个金额和这段内容有效。不比较 fingerprint，因为付款页常有倒计时。主屏任务上 App 先让开再交批准（phase1 §3.8"主屏任务上，App 先让开再交批准"），policy 不知道这一步：S' 是本 App（没让开）时照旧按 `hard.own_app` 拒绝，露出的不是批准时那一屏时照旧再问。
- **再问时的卡**：按引用的调用写的是计划那一屏的编号。配对的上下文变了，端口就给元素换号（phase1 §3.3：窗口里列表外的一个标签变了，比如会话标题下的"在线"变成"正在输入…"，这个窗口里列表外的元素全部换号），调用写的编号在 S' 上就找不到，按 S' 解析不出它作用在哪个元素上，再问的卡原本既没有收件人也没有草稿。判定照旧（再问，不放行）；判定以后，再问用的卡按下面改写（`Cards.again`）：在问用户的那一屏（`approvedOn`）上找到这个编号的元素，到 S' 上按身份配对（`Elements.paired`：同一扇窗口、同角色、同 resource id、同名字、同 hint、同是不是密码框、标签（`Elements.label`：没有名字的行和控件按它里面的文字）也相同，不看配对的上下文。这个元素在问用户的那一屏上是唯一这样的时，取 S' 上这样的元素里边界也相同的那一个，没有就取唯一的那一个；不唯一时（两个同样的"发送"），只取 S' 上边界相同的那一个，而且两屏上都只有它在那个边界上；别的情况都配不上：分不清的不配，宁可标 `unverifiable`），配上了，就用调用改指那个元素时会得到的卡（原因不变；kind 至少是调用在 S' 上解析出的 kind，也就是照样按工具声明的风险类别抬下限，§2，付款工具的卡照样带金额，外发工具的卡照样写收件人和草稿）：发送照常写收件人和草稿，追加输入写那个框输入以后会有的文字；配不上、而调用在问用户的那一屏上会发出东西时，卡标 `unverifiable`；配上了、调用在问用户的那一屏上会发出东西，重建的卡却不再发送时（配上的元素不论写着什么，都说明不了发的是什么、发给谁：确认框里的"确定"配上了，框里的话却不再说发送），同样标 `unverifiable`（App 写"这一步要发送的内容或对象无法核对"，不给一张什么都没写的卡）；配不上又不发送、没有 `approvedOn`、或者编号在 S' 上找得到时，卡不变。这只改用户看到的卡。判定另有一条：复核时调用写的编号在 S' 上找不到（`Cards.lost`），判定不会是 Allow：S' 上算出的卡即使和批准的卡整张相等，也用批准卡的原因再问。整张相等可能是凑巧：批准的是重建的卡，S' 上按没有目标算出的卡用的是整屏的标题，凑巧和它相同（输入的文字也相同）；或者上一次再问的卡是空的，这一次也是空的（谨慎档第一次在这个 App 里操作，原因变成 `FIRST_IN_APP`）。所以批准重建的卡以后，下一次复核照样再问（端口不复用编号，再问上限到了就不执行，§6.4；上限调大时，那一次的卡是在 S' 上问的，S' 上也没有这个编号，配不出来：按编号的点击、滚动得到空卡；带提交的输入在 S' 上仍会发出东西，卡保留整屏的标题和输入内容，并标 `unverifiable`；批准哪一种都不放行）；端口执行时按它自己的配对找回目标，不用这里的配对。
- 卡片是调用、intent 和屏幕的纯函数，同一调用在没变的屏上算出的卡相同，这是复核能通过的前提。"会不会发出东西"也由调用和屏幕重新算出来（`ScreenIntents.sends`），所以复核时按 S' 重算 target 和 content，收件人或草稿变了就不相等。
- 打码后的 content 相同、但原文不同（例如两个尾号相同的卡号），以及收件人在 target 里看不出的变化，卡上比较不出来；会发出东西的调用另比发送绑定（§6.5），卡不变。
- `request_confirmation` 只会**增加**确认：它的卡没有 pkg，批准它不会计入 `outwardConfirmedPackages`；批准它也不会放行之后的发送或付款，因为那是另一次调用，有另一张卡。

### 6.4 runtime 的义务

policy 只判定，下面这些由 runtime 做，集成测试覆盖这部分契约：

- **每个调用**（包括 READ 的工具）都先 `resolve` 再 `evaluate`；`resolve` 用的 `screen` 必须就是 `ctx.screen`（复核时是 S'）。
- **再问上限**：复核返回新的 Confirm 时再问用户，默认最多再问 1 次，可配置；超过上限这次调用不执行，并告诉模型原因（policy 不计次数，不保存状态）。
- **工具读到的每一屏**（observe、wait 的读屏，动作和启动之后的回读屏，截图前后的两屏）：先合成一次 `phone_observe`（`SCREEN_JUDGMENT_TOOL`，没有参数）在这一屏上判定，只有 Allow 才给模型看（这一条兜住 https App Link 打开的金融 App，§2）。policy 保证对名单 App、本 App、敏感设置页和超过读取上限的屏（§8），读屏一定拒绝。实现在 core.agent 的 `RecordingScreen` 和 `ScreenGate`，runtime 固定做，不用装拦截器（phase1 §3.8"屏幕判定"）。
  - 非 Allow 一律扣下：Confirm、HandOff 不问人，`screen/judged.rule` 记 `confirm`、`hand_off`；Refuse 记规则名，模型看到 runtime 的固定说明加上 hint（§6.2，不泄露名单）。
  - 扣下时模型只看到这一屏的定位元数据：屏幕 id、surface、包名、详细度，标 `WITHHELD`；元素、OCR、activity、别的 flag 和真实指纹都不给。日志里留完整屏，下一个调用照样在完整屏上判。
  - 端口的自由文字（`Failed`、`Refused` 的 reason，`ScreenUnavailableException` 的 message）只跟着本调用里新读、判过放行的屏给模型，否则换成固定文字；端口因为会落在本 App 界面上而拒绝（`OwnApp`）不带 reason，工具结果是带 `hard.own_app` 指引的固定文字；按类别拒绝的启动（`LaunchRefused`）只带类别，工具结果是类别的固定说明；差分只在基准是模型最近看到的那一屏时给（phase1 §3.8"屏幕判定"）。
  - 带图的观察给模型看截图之后读的屏 S2；截图只在 S 放行、S2 放行、同包（带编号框时元素编号和位置也一致）时随 S2 返回。
- `operatedPackages` 只从已经执行的非 READ 调用推导（最终放行并有 `tool/started`；被拒绝、转交、
  确认被拒、没有执行的都不算，null 不算），`outwardConfirmedPackages` 只认执行实际依据的那次批准：
  调用已经开始、`tool/executed` 为 OK，它开始时依据的那条 Allow 之前、这个调用最后一张 APPROVED
  的卡原因是 OUTWARD，并且 pkg 等于那条 Allow 的 `intent.pkg`，才计入这个 pkg（
  `docs/design/phase1-architecture.md` §3.6"外发免确认资格"）；两者都按 `PolicyContext` 的 KDoc
  从日志推导（§6.1 末尾）。集成测试要覆盖"拒绝启动确认后再进入同一个 App"这个序列。
- **执行前重新裁定**（§6.5）：每次 `ScreenPort.act` 在端口读的那一屏上判一次，只有 Allow 才做；`PolicyContext` 用这个调用放行时的那一份，带上 `execution`。

### 6.5 执行前重新裁定

PolicyEngine 在 `toolPreExecute` 判的是计划时那一屏（批准以后是复核读的 S'）；执行器动作前另读一屏，只按配对把目标找回来（phase1 §3.3）。同一行的输入框移走、焦点换了、草稿改了、列表里别的行变了，配对都照样成立。所以每次动作前，runtime 在端口读的那一屏 E 上再判一次（phase1 §3.8"执行前重新裁定"，ADR `2026-12-08-rejudge-at-execution`）：

- **怎么判**：同一个 `IntentResolver` 在 E 上解析同一个调用，同一个 `PolicyEngine` 判；`PolicyContext` 是这个调用放行那次判定的那一份（日志截到那条 Allow，所以这个调用自己的 `tool/started`、它之前的动作都不算进 `operatedPackages`），`screen` 换成 E，`approved` 照旧（批准过的就是批准的卡），`execution` 是放行那一屏和它上面解析出的 intent（`ExecutionRead`）。入口是 `rejudge(call, risk, read, match, allowedIn, resolver, engine)`。
- **跳过快照核对**：调用的 `screen` 写的是计划那一屏，E 总是新的一屏（§6.1 第 1 步）。别的第 1–4 步照常：E 已经是名单 App、敏感设置页、要转交的页面，照样拒绝或转交；批准过的调用走复核那一支，E 上的卡要整张等于批准的卡（§6.3）。
- **执行时没变**（§6.1 第 5 步）：档位不要求确认就放行的 OUTWARD、SPEND、DELETE、SETTINGS（自主档、已经确认过的包），只比结论挡不住"自主档里换了草稿的发送"。所以执行时 kind 要和放行时相同，并且按这个 kind 的原因（`SPEND`、`OUTWARD`、`DELETE`、`SETTINGS`）在放行那一屏和 E 上各建一张卡，两张相同才放行，否则 `call.changed_at_execution`。执行时才变成这四类之一的（导航变成删除），第 4 步会先要求确认；档位也放行时，由这一步按 kind 不同拒绝。READ、NAVIGATE、INPUT 只看结论。
- **只差数字**（§6.1 第 4 步）：端口按坐标点的时候，触点所在窗口（列表外）的标签只有数字变了（时钟、倒计时、计数），按配对算 MOVED、把这些数字去掉以后才找回同一个目标，就带 `TouchMatch.DIGITS_ONLY` 来问（`ExecutionRead.match`，phase1 §3.3）。这样的触点只在没有批准、E 上解析出 READ 或 NAVIGATE 时放行，否则 `call.changed_digits`，在确认之前：批准的动作不放松，有风险的 kind 在数字变了的窗口里不做，模型重读以后再来。别的一律是 `TouchMatch.EXACT`，按上面判。
- **结论**：只有 Allow 才做。Confirm、HandOff、Refuse 都不做，不问用户也不转交：端口返回 `StaleRef(REJUDGED)`，附上 E，模型重新出招，下一次调用照常判定（phase1 §3.3）。每次重判记一条 `policy/rejudged`（调用、它执行所凭的 Allow 的 seq、E 全文、端口怎么找回的目标 `match`、intent、结论），记完才回答端口；回放按记下的 E 重判、比对结论。
- **发送绑定**：比卡挡得住卡上看得出的变化。卡上的草稿是遮盖过的（`Masking`），收件对象只取页面标题（`Pages.title`），所以会发出东西的调用（§6.3 `target` 一行的"会发出东西"）还要比一份**发送绑定**（`SendBinding.kt`），绑的是屏上的原样，不是卡上的写法：
  - **草稿**：输入的调用是目标框输入以后会有的文字（`append=true` 时是原有的文字加上这次输入的文字）；点击、回车是有焦点的（或者唯一的）输入框（`Fields.typingTarget`）。比的是未遮盖的原值；密码框（密文框）没有值，按它是密码框、它的 hint 和名字比，往里输入时也不带输入的文字（卡号这样按名字分类、由 agent 输入的密文框也一样，§5）。
  - **页面标题**：锚点窗口和它下面每一扇窗口的标题（`Pages.headings`，§6.3 `target` 一行），按读屏顺序，没有窗口信息的元素的标题排在最后；锚点没有窗口信息、没有锚点、或者这些窗口都没有标题时是整屏的标题（`Pages.heading`）。像范围里的元素一样比（连同截掉文字的摘要）。发送在盖在会话页上的对话框、底部弹层里时，范围只在锚点那扇窗口里，收件人却在下面那一页的标题里；卡上虽然也写了它，卡上看不出截处以后的不同，也不写夹在中间的窗口。锚点窗口上面的窗口不进来（§6.3）。
  - **范围**：锚点（调用作用的元素；没有时是草稿框）所在的窗口里（锚点没有窗口信息时整屏）：每一个可编辑的元素；列表（`LIST`）里的元素，条件是它上面的每一层列表都含有可编辑的元素（表单排成列表：所有行都算），或者含有锚点、而这个元素就在锚点那一行（列表的、锚点所在的那个直接子元素）。这里的"列表"是角色为 `LIST` 的元素，端口把可滚动的节点、带 CollectionInfo 的节点和 RecyclerView、ListView、GridView、ScrollView、ViewPager 都读作 `LIST`（不可编辑、不可勾选、不是按类名定了角色的控件时，`NodeFacts.roleOf`），所以包括 ScrollView、NestedScrollView 这类把内容全部挂在树上的普通可滚动容器；和 phase1 §3.3 编号配对说的"列表"（只指会回收子项的集合）不同。只有一个子节点的滚动容器里，锚点那一行就是容器的全部内容：整页包在 ScrollView 里时，页面上会变的文字（倒计时、状态）都在范围里，变了以后，这一步在执行时不做（按坐标点也一样），复核时再问一次。元素在哪些列表、哪一行，按快照的 `lists`（端口读屏时给的，ADR core-contracts 第 27 节）：简略读屏不显示的列表（不能滚动的）和行容器（普通的 FrameLayout、LinearLayout）照样算，两种详细度的范围相同；没有 `lists` 的快照（不是端口读的）按 `parent` 推。列表外不可编辑的元素不算：标题下的状态、返回钮上的未读数、时钟自己会变，端口的配对本来就在每次动作时比它们（phase1 §3.3）。不含输入框也不含锚点的列表也不算：会话的消息、信息流。范围里每个元素比 role、名字、值、hint、是不是密码框、CHECKED、SELECTED，按读屏顺序；不比编号、边界和别的状态。
  - **截掉的文字**：端口给的值和名字最多 500 字（`NodeText.MAX_TEXT`），截掉的每一段都另给整段文字的摘要（快照的 `cut`，按编号；ADR core-contracts 第 26 节）。范围里每个元素连同它名字和值的摘要一起比：只在截处以后不同的两段文字不同，一边截了、一边没截也不同。覆盖输入（`append=false`）的草稿不带原值的摘要，接着输入的带。摘要只比是否相等，policy 不算摘要，也不按"长度 501、以 … 结尾"去猜哪段被截了。
  - **读不到**（`Unknown`）：树质量不是 GOOD、又找不到确定的草稿框（画布、没有无障碍的页面，草稿可能只在像素里；画布上面读到的唯一一个没焦点的框可能是原生的搜索框或地址栏）；或者锚点所在的窗口在快照的 `partialWindows` 里（端口没有走完这扇窗口的树：太深、超出读屏预算、有读不出的子节点，草稿或收件人可能就在没读到的那一段；锚点没有窗口信息时任何一扇窗口读得不全都算）；或者找不到确定的草稿框、而任何一扇窗口在 `partialWindows` 里（发送钮在读全了的对话框里，草稿框可能在下面那扇没读全的主窗口里）。确定的草稿框是按编号指的输入目标，或者有焦点的框；没有焦点、只因为读到的只有它而选出来的框不算，不带编号的输入落到这样的框上也一样（读不全的窗口里先读到一个搜索框，真正的草稿框在预算以后）。应用的窗口（App 自己的窗口、对话框、弹出层）根节点读不到时，端口也把它记进 `partialWindows`：它没有元素，锚点和草稿框都不会在里面，只在找不到确定的草稿框（或锚点没有窗口信息）时起作用；无障碍报成 TYPE_SYSTEM 的窗口（系统的窗口：通知栏、悬浮通知、音量面板、系统对话框；以及 App 的悬浮窗，不论是谁的）根节点读不到时不记：端口保证的只是：根读不到时这扇窗口里什么都点不了（按坐标点判 COVERED，没有元素可按编号点），回车和不带编号的输入也到不了它。通知栏里的内联回复这类界面，草稿由同一扇窗口里的发送钮发出，所以发不出去；App 的悬浮窗里的草稿不会由别的窗口里的控件发出，只是假设，窗口类型证明不了这一点；走了树但读不全的照样记（见下面"已知边界"）。这样的发送没有批准时在各档都先问用户（§6.1 第 4 步），卡上带 `unverifiable`；用户批准以后照发。但读不全的窗口里，端口只按编号点、而且只点不在截断路径上的元素（phase1 §3.3）：按坐标点、截断路径上的元素，批准以后端口也不做，模型拿到 MOVED、COVERED 或 UNRELIABLE，换个写法再来就是新的调用，再问一次。出卡以前 runtime 先问端口这一按会不会判过期（phase1 §3.8）：会的不出卡，模型直接拿到端口的过期结果，不白批。超过读取上限（§8）的屏不在此列：它在 §6.1 第 2 步就被拒绝（`screen.unreadable`），走不到这里（绑定对它也给"读不到"，只是用不上）。端口的截断和读不全的窗口是读屏自己的预算（phase1 §3.3），和 policy 的读取上限是两层。
  - **比较**：没有批准的执行（上面"执行时没变"）两边都要读得到、并且相同，否则 `call.changed_at_execution`。带批准的重判在 E 和放行那一屏（复核读的 S'）之间比，复核在 S' 和问用户的那一屏（`PolicyContext.approvedOn`）之间比：读得到的两屏要相同；两边都读不到时只比卡；一边读得到、一边读不到算不同；没有 `approvedOn` 时只有不发送的调用算相同。不同的返回 Confirm（复核再问用户，重判时不做）。不会发出东西的调用两边都是"无可绑定"，只比卡。
  - **已知边界**：复核时按坐标点、收件人是列表外不可编辑的文字（顶栏里的 chip）、标题又没变，P 到 S' 之间换了收件人看不出来（按引用点时编号会变、再问）。收件人在锚点窗口里一个既不含输入框、也不含锚点的列表里（转发页上单独一行的已选收件人），或者在别的窗口里（锚点窗口下面那些窗口的标题以外），三条路径都不比它。锚点窗口上面的窗口连标题也不比（§6.3：悬浮通知不进卡和绑定）：真有 App 把收件人写在盖在发送控件上面的窗口里，它变了看不出来：复核时按坐标点看不出它换了，执行时只靠端口的配对。带提交的输入（`phone_type` 带 `submit=true`）只在输入以前判：绑定比的是输入以前的那一屏，草稿按输入以后会有的文字算；端口输入、回读框里的文字以后就提交，提交前不再比。输入引起的表单联动改了收件对象（输完号码自动带出另一个收款人），提交时看不出来。输入以前的重新裁定和最终的提交是两回事；把两者分开裁定、提交前按回读的草稿和范围再比，是端口的后续工作。摘要按端口的 key 算，每个端口一把：恢复以后的屏和恢复以前的屏比，截掉的文字总是不同（恢复以前的屏本来就进不了判定）。hint 截掉的部分不给摘要。读不出的子节点（`getChild` 返回 null，列表正在更新、子项被回收时可能出现）也算读不全：锚点窗口里有一个，哪怕丢的是范围外的消息列表里的一行，这一屏的发送在各档都先问，自主档也一样；这在真机上多常见还没有量过。走了树但读不全的、无障碍报成 TYPE_SYSTEM 的窗口（通知栏展开时节点预算在它里面用完、悬浮通知更新时读不出子节点）也照样记进 `partialWindows`，不分类型：找不到确定的草稿框时，这样的一扇会让发送在各档都先问，自主档也一样，主要在主屏上（后台屏上系统窗口少）。根读不到的不记，理由（端口在这一扇里什么都点不了，回车和不带编号的输入也到不了它）只用在根读不到的窗口上；读不全的也按类型分开要让端口另给窗口类型，留作后续，和读不出子节点的测量一起排。到时能排除的只是"找不到确定的草稿框时任何一扇"那一支：锚点在读不全的 TYPE_SYSTEM 窗口里时（通知栏里内联回复的发送钮），仍然算读不到。带焦点的框也不一定是草稿框：每扇窗口各有自己的焦点，取的是读屏顺序里第一个带焦点的框；它不是草稿框、真正的草稿框又没读到时，绑定看不出来（对话框盖在读不全的页面上，页面里先读到一个带焦点的搜索框，草稿框在预算以后；或者通知栏里有一个带焦点的回复框）。
- 没有 `execution` 的判定（计划、复核、读屏判定）和 9 相同；`execution.match` 是 EXACT 的判定和 10 相同。

---

## 7. 依赖的工具参数

resolver 按 `docs/design/phase1-architecture.md` §5 的工具名和下面的参数名解析，取值规则和屏幕工具的
`ArgReader` 一致：能通过 `ToolArguments` 校验、工具会接受的写法，policy 都按同一个意思读。
改名或改规则时要同时改 `Steps.kt`、`Args.kt` 和 `StepsTest`。没列出的参数不影响判定。

**通用规则**：JSON `null` 等于没给；字符串参数接受任何基本类型的内容（`5` 读作 `"5"`）；布尔参数接受 `true` / `false` 和字符串 `"true"` / `"false"`，没给就是 false，别的值算解析不了；坐标接受整数的任何写法（`500`、`500.0`、`"500"`），必须在 0–999，时长也这样写，至少是 1；`screen`、`ref`、`app`、`link`、`package` 去掉首尾空白；ref 写成 `@e5` 或 `e5`，裸数字不是 ref。`phone_tap`、`phone_type`、`phone_scroll` 的 `screen` 不影响解析：没给、给了别的屏都照样解析，由快照核对（§6.1 第 1 步）拒绝。

| 工具 | 参数 | 解析规则（不符合就是"参数解析不了"） |
|---|---|---|
| `phone_tap` | `screen`、`ref` 或 `x`+`y`、`long`? | `ref` 和坐标必须正好给一种；`long` 为 true 时是长按（§2），给了就必须是布尔值 |
| `phone_type` | `screen`、`ref`?、`text`、`submit`?、`append`? | `text` 必须给；给了 `ref` 就必须合法；`submit` 为 true 时是"输入后提交"（§2），`append` 为 true 时接在原有文字后面 |
| `phone_scroll` | `screen`、`ref`? | 给了 `ref` 就必须合法 |
| `phone_swipe` | `x1`、`y1`、`x2`、`y2`、`durationMs` | 四个都必须是合法坐标，必须给时长（§2 用它分点击和长按；工具只接受 50–5000） |
| `phone_key` | `key` | 正好是 `back`、`home`、`enter`（小写，和工具的枚举一致） |
| `phone_launch` | `app` 或 `link`（正好一个，非空） | 都按原样读进步骤；`app` 不是包名、`link` 的 scheme 不允许时由 §6.1 第 1 步拒绝。包名比较不分大小写 |
| `phone_intent` | `kind`、`page`、`package` | `kind` 是 `SystemIntentKind` 的线上名字（小写）；基本类型的字段转成去掉首尾空白的字符串，非基本类型的忽略；`kind=settings` 时 `page` 必须原样匹配（小写），`page=app_details` 必须带合法的 `package` |
| `request_confirmation` | `action`（非空）、`target`?、`content`?、`amount`? | `amount` 可以是字符串或数字，必须能读成一个金额（§4） |
| `phone_observe`、`phone_wait`、`phone_apps`、`ask_user`、`hand_to_user`、`end_not_done` | — | 不看参数 |

装配的集成测试须验证：`ToolRegistry` 里每个工具，要么 resolver 认识，要么声明为 READ（
`docs/adr/2026-11-01-core-contracts.md` §10）；`ArgReader` 接受的每种写法都过一遍 resolver。

---

## 8. 阈值（`PolicyTuning`）

决定漏报和误报的启发式参数和读取上限集中在 `PolicyTuning`，经 `PolicyRules` 的构造参数传入，
构造时校验范围，超出就抛 `IllegalArgumentException` 并说出字段名。默认值就是规则本身的一部分，
不向普通用户暴露；改默认值或改规则要升 `PolicyTuning.RULES_VERSION`，并同步改本文和测试。7：also、
and、then 的词边界改成和平台无关的 ASCII 读法（见下面"作用在屏幕文字上的正则"一条），在 Android 上，
非 ASCII 字母和附加符号紧挨着这三个词时，判定比 6 严。8：规则读文字在 JVM 和 Android 上一样，
两边不一致的地方取严的一边：空白是 25 个 White_Space（归一化时换成空格，§3.2），
所以"<U+0085>Delete"、"删<U+0085>除"在 JVM 上也按 DELETE 确认，链接里有其中任何一个（或
`Char.isWhitespace` 认的 U+001C–U+001F）就不放行；否决（发给自己的验证码、无害的删除）是反方向：
它们也按这 25 个读，所以"Send<U+2028>code"在 JVM 上原来按 OUTWARD 处理，现在和旧 ICU 一样放行（
`PlatformTextTable` 的 SPACED 行）。否决按旧 ICU 的读法；生产平台是 Android，设备上没有变松；
标签里的金额、计数按 ASCII 数字和任何文字的数字两种读法各读一遍，取严（§3.2），
所以用阿拉伯-印度数字写的"订阅 ¥20""Comment 23"在两个平台上都和 ASCII 写的一样确认；大小只认 ASCII
数字；确认卡上用别的数字写的金额是 Unclear（§4），批准不再顺延；`labelMax`、`contextMax`
的长度不计任何文字的数字（§3.2），所以"删除"或"支付"加一串阿拉伯-印度数字的短标签在 Android
上也按短标签算。逐格的对照在 `PlatformTextTest`，同一张表在模拟器上跑（`PlatformTextDeviceTest`）。
9：快照核对（§6.1 第 1 步）从带 ref 的调用扩到按坐标的点击和不带 ref 的输入、滚动，它们的
`screen` 不是最新一屏（或者没给）也按 `call.stale_screen` 拒绝，复核照旧跳过；链接和 `phone_launch`
的判法对齐：有任何控制字符（U+0000–U+001F、U+007F–U+009F）就不放行（8 只拒绝其中的空白和
U+001C–U+001F），scheme 先确认是 ASCII 再转小写，开尔文符号 U+212A 不再读成 k；起止在 slop
以内的滑动按 `call.swipe_in_place` 拒绝（§6.1 第 1 步）：两个轴各自比，快照带屏幕参数时 slop
按那块屏逐轴换算（§2），`pressSlop` 既是下限，也是没有参数时用的值；移动得更远、
但设备收到的移动仍在起点的控件上（或它外扩 slop 的范围里）的滑动，
按起点上它可能做的点击和长按一起判定，slop 和长按时间按快照上的屏幕参数换算，
主屏上的长按再提前一帧（`gestureFrameMs`，快照记的取点间隔 `touch.gestureSampleMs` 更长时按它，
§2），滑动自己的判定更严时取滑动的（8 一律按滑动起点判 NAVIGATE、SPEND、SETTINGS 或 DELETE，
"发送"按钮上原地或停在按钮上的滑动在谨慎、标准档不确认）；按坐标的点击和滑动的起点，
按按下点可能落进的每一格判定（§2）：快照带屏幕参数时按执行器送出的像素换算，没有时每个轴往两边各扩
`unknownReachCells` 格（8 只看那一格，窄屏上取整以后按到相邻控件的点击和滑动按那一格上的判，例如 720
px 宽的屏上从"发送"左边一格点或滑，标准档放行）；
这些格里没有元素的格比所有候选都严时（支付页上的空白），intent 不点名旁边的控件，金额按整页读，
不读它标签里的价格（§2、§4）。
10：执行前重新裁定（§6.5）：`ctx.execution` 不为 null 时跳过快照核对；没有批准、档位放行的
OUTWARD、SPEND、DELETE、SETTINGS 在执行时 kind 变了、或者放行那一屏和执行那一屏上按 kind 建的卡不同，
按 `call.changed_at_execution` 拒绝。没有 `execution` 的判定和 9 相同。
11：执行时端口只在去掉数字后才找回触点（`TouchMatch.DIGITS_ONLY`，§6.5）的，只在没有批准、
kind 是 READ 或 NAVIGATE 时放行，否则按 `call.changed_digits` 拒绝；10 里这样的点击端口按 MOVED
直接不做，不来问。别的判定和 10 相同。
12：Activity 名片段同时看快照的 `packageActivity`（§2）：顶层窗口自己的 Activity 是普通页、
这个包最近一次的 Activity 是敏感页（或应用信息页）的快照，11 放行，12 按那一页判。没有这个字段的快照
（旧日志里的都没有）判定和 11 相同。
13：会发出东西的调用在执行时和复核时还要比发送绑定（§6.5）：草稿原值和发送周围的页面（可编辑元素、
可能写着收件人的列表行）。遮盖以后相同的号码换了、标题不变而列表行或收件人输入框换了，12 放行，13 在执行时
不做、复核时再问。在判定这一屏上读不到绑定的发送（§6.5），12 按档位和卡判，13 在各档都确认，卡上带
`unverifiable`。不发送的调用判定和 12 相同。
14：发送绑定还读快照的 `cut` 和 `partialWindows`（§6.5）：端口截掉的标签和值按它给的整段摘要比，
只在截处以后不同的草稿、收件人，13 放行，14 在执行时不做、复核时再问；锚点所在的窗口读得不全（锚点没有窗口
信息、或者找不到确定的草稿框时任何一扇），13 不因窗口读不全改变绑定结果，14 算读不到，没有批准时各档都确认。
元素在哪些列表、哪一行按快照的 `lists`（端口给的，简略读屏不显示的列表和行容器也在里面），13 按 `parent` 推：
简略读屏里不能滚动的表单列表、普通行容器里的收件人，13 放行，14 在执行时不做、复核时再问。
没有这三个字段的快照（旧日志里的都没有），摘要、窗口读不全和列表归属这三项和 13 相同。
另外，树质量不是 GOOD 时，唯一一个没焦点的框只是猜出来的草稿框（点击、回车，或者不带编号的输入落到它上面），
13 把它当草稿框照常绑定，14 算读不到；这一项不看上面三个字段，没有这三个字段的快照也一样。
按编号指向这个框、带提交的输入仍算确定的草稿框，13、14 都照常绑定。
现在是 15：会发出东西的调用，确认卡的 target 写锚点所在窗口的标题和它下面那一页的标题（读屏顺序里锚点窗口后面、
最下层有标题的窗口；文字不同时两个都写，"确定发送吗？ · 张三"，§6.3）；14 只写整屏的标题（读屏顺序里屏幕顶部带
第一个有名字的文字，对话框自己的"提示"、上面的悬浮通知都可能占掉它）。锚点窗口和它下面每一扇窗口的标题另进发送绑定
（§6.5），连同截掉文字的摘要比：盖在会话页上的确认框、底部弹层不变而下面的会话换了人，15 再问或在执行时不做，
对话框够到屏幕顶部带、上面另有悬浮通知时也一样（14 在这些情况下放行）；截处以后才不同的标题 14 放行，15 再问或不做。
锚点窗口上面的窗口（悬浮通知）的文字不上卡、不进绑定，它变了 15 不再问，14 在它恰好是整屏的标题时会再问。
算窗口从哪里开始时不算无名的容器，也不算盖住这扇窗口（无名容器以外的部分）的无名或可以点的元素（底部弹层的遮罩），
同一扇对话框两种详细度的标题相同。复核时，按编号的调用写的编号在 S' 上找不到（端口给它换了号），判定不会是 Allow：
S' 上算出的卡和批准的卡整张相等也再问（14 在两张卡凑巧相等时放行：按编号的带提交输入、谨慎档在一个 App 里的
第一次点击）。再问用的卡按问用户的那一屏把编号的元素配到 S' 上重建（§6.3"再问时的卡"）：配对比窗口、角色、
resource id、名字、hint、是不是密码框和标签，分不清的不配；重建的卡照样按工具声明的风险类别抬下限；
配不上、或者配上的元素不再发送，而调用在问用户的那一屏上会发出东西时，卡标 `unverifiable`。
14 再问的卡是 S' 上没有目标的那一张。除了下面两处，判定不比 14 松：上面说的悬浮通知；
以及两屏都读不到发送绑定（只比卡）、用户已批准标着 `unverifiable` 的卡、对话框自己的标题和原来的会话标题文字相同，
而下面那一页的标题没了（不是换成别人）时，两屏的卡都只写一次这段文字，相同，15 放行；14 的卡在这一屏上没有标题，再问。

**单位**：标签和文字的长度都按归一化后的字符数（§3.2：NFKC、小写、简体，去掉空白和不可见字符，即 `Text.compact`），各字段另有的量法写在表里；`maxScreenText` 是工作量的上限，按原始长度（UTF-16 字符，归一化之前）算；距离是 0–999 的归一化坐标；时长是毫秒。

`RULES_VERSION` 和实际用的 `PolicyTuning` 由装配方（`core.assembly`）交给 runtime，每次运行开头记进 session 日志（`policy/rules`，`task/start` 之后和每个 `session/resumed` 之后，`tuning` 按字段名写全部字段，phase1 §3.9），回放时比对（铁律 1：verdict 要能从日志重建）；policy 自己不记日志。记录用 `PolicyTuning.byName()`：按声明顺序给出每个字段的名字和值，构造时的范围校验用的也是这份名单，所以新加的字段不会只校验不记录。

| 字段 | 默认值 | 范围 | 含义 |
|---|---|---|---|
| `labelMax` | 12 | 1–1000 | 强词只在这么长以内的标签里算；归一化字符，另去掉括号说明、金额、计数和不是动作的名字（§3.2 的量法） |
| `contextMax` | 40 | 1–1000 | 泛化确认按钮所在对话框里，正文强词的长度上限；量法同 `labelMax` |
| `shortText` | 20 | 1–1000 | 认页面时只看这么长以内的文字；归一化字符 |
| `totalTextMax` | 30 | 1–1000 | 合计类标签所在文字的长度上限；归一化字符 |
| `labelRead` | 120 | 1–1000 | 风险判定只读控件标签（没有名字时是内容拼起来）的前这么多个归一化字符：逐个码点按它归一化后的字数计（空白、不可见字符算 0，"℡"算 3，`Text.prefix`）；读不完的标签不认定任何豁免（§0 不变式 2） |
| `titleBand` | 150 | 0–999 | 页面标题在屏幕顶部这一带 |
| `clearNear` | 80 | 0–999 | 清空按钮离输入框左右的最大距离 |
| `rowSwipeMin` | 100 | 0–999 | 列表行上算"可能删除"的最小水平滑动距离 |
| `rowMinWidth` | 600 | 0–999 | 列表行的最小宽度 |
| `carouselMax` | 400 | 0–999 | 低于这个高度的可滚动区域算轮播 |
| `pressSlop` | 24 | 0–999 | slop 的下限（§2），单位是归一化坐标，不是像素：滑动在两个轴上都移动不超过 slop，policy 和 `phone_swipe` 都拒绝（§6.1）；移动停在起点控件外扩 slop 的范围里，算起点上的按压。快照带屏幕参数时，每个轴的 slop 按那块屏的 touch slop 换算（加上取整的余量），比这个小时用这个；没有参数时（`phone_swipe` 工具、没有屏、旧日志）就是这个。Android 的 touch slop 是 8 dp，1080 × 2400、3 倍密度（360 × 800 dp）的屏上是 24 px，换算以后横向 26、竖向 12。执行器按像素核对时用 `PressRules.withinSlopInPixels`（屏幕的 touch slop 和这个下限换成的像素取大的），不另写阈值 |
| `maxElements` | 5000 | 1–10,000,000 | 读取上限：元素数加 OCR 行数 |
| `maxScreenText` | 100000 | 1–10,000,000 | 读取上限：全屏文字的总字数（名字、value、hint、resource id、OCR），按原始长度 |
| `maxDepth` | 100 | 1–10,000,000 | 读取上限：树里最长的一条父子链 |
| `totalsRead` | 8 | 1–10,000,000 | 一屏最多试这么多个合计类标签（§4） |
| `longPressMs` | 400 | 1–10,000 | 长按时间的上限：按压式的滑动可能是长按的时间，屏幕报的长按时间更短时用屏幕的（§2）。Android 12 起默认的长按时间，以前是 500，用户只能调长 |
| `longPressMarginMs` | 100 | 0 到 `longPressMs` − 1 | 移动要早于长按时间这么多毫秒发出，才算它在长按之前被处理（§2）：UI 线程忙一两帧时移动会晚到。用时到了长按时间减这个值，按压式的滑动就可能是长按 |
| `gestureFrameMs` | 34 | 0 到 `longPressMs` − `longPressMarginMs` − 1 | 主屏上移动还要再早这么多毫秒（§2）：主屏的滑动是无障碍手势，系统按屏幕的帧自己取点，第一个出界的移动可能比 policy 看的晚一帧；取 30 Hz 的一帧，快照记的取点间隔（`touch.gestureSampleMs`）更长时取它。后台屏不减 |
| `unknownReachCells` | 4 | 0–16 | 快照没有屏幕参数时，按坐标的点击和滑动的起点在每个轴上往两边各扩这么多格判定（§2）：不知道按下点会落在哪个像素。宽 240 px 以上的轴上，按下点最多落在那一格前面 4 格、后面 2 格（`ScreenPixels.reach`）。上限 16 是最窄的屏（`TouchSurface.MIN_SIDE_PX`，64 px）上一个像素的格数，也限住了每次触摸要看的格子数。带屏幕参数时不用它，按那块屏换算 |

**读取上限**：超过 `maxElements`、`maxScreenText`、`maxDepth` 任何一个，或者父子关系成环，这一屏就不读（`Reading.readable`），按 §0 保守：屏幕动作和读屏拒绝（`screen.unreadable`），不标 ⚠，resolver 按没有屏幕解析，付款金额是 Unclear。默认值远大于真实的屏（通常是几百个元素、几千字、几十层以内）。上限以内，每一屏的读法是：
- 每张快照只建一次索引（`ScreenIndex`：ref、父子、祖先、内容、深度、总字数，按快照对象缓存），点击目标、触点候选、同一行的按钮都查索引，不两两比较、不反复遍历祖先、不线性查 ref；每段不同的文字在一张快照上只匹配一次；
- 一处画了什么（OCR）每处只收集一次：按 ref 点控件是中心那一格，给坐标是按下点可能落进的那片格子，同时把那片格子按盖住它们的 OCR 分组（每组一份 `Said`）；每个控件自己显示的文字和由此得出的判定（名字、内容、画出来的按钮里的 OCR、整个标签、图标、设置控件、泛化按钮的对话框）每张快照只读一次（`Controls`）；一个点上的每个候选，由这两份拼起来判定（`Said`），不再重读：它落点格上那几组的字合起来一次，按没有字一次（每个控件每屏一次），按某一组唯一的那种文字一次（每对控件和文字每屏一次）；
- 对话框文字每张快照只匹配一次，按窗口存好每种风险的第一条（`DialogTable`）；应用管理对话框同样（`SettingsPages.dialogManages`）；
- 输入框的同一行、控件和输入框的位置关系各只看一次；括号说明一遍扫描去掉，金额里的空白有上限；联合标签只读 `labelRead` 个字；合计标签最多试 `totalsRead` 个；
- 一段文字的词表匹配，整段的否决（发给自己的验证码、无害的删除）每种风险最多算一次（`Phrases.Vetoes`）：强词逐个词、英文按连接词切开的每一段都共用它，所以一个标签不论切成多少段，只按固定次数从头读（归一化）。
- 作用在屏幕文字上的正则不用分组的无界重复（`(?:…)*`、`(?:…)+`）：JVM 的正则每重复一次分组就递归一层，几千次就 StackOverflowError，读取上限拦不住（连着 5,000 个 also 只有 25,015 个字）。要去掉连着出现的东西就逐字扫描：连接词后面的 also（`withoutFillers`，和原来的 `^(?:also\b\W*)+` 在 JVM 上逐例相同）。`\b` 也不用在长度不受限的文字上：JVM 每查一次词边界，就往回读过它前后连着的整串不占位的附加符号（Mn），一串几万个就是平方级（标签是"Send"加 99,000 个 U+0332 再加" and delete"时，每个入口 70 多秒），所以连接词按词边界切分也逐字扫描（`splitJoiners`，和原来的 `\b(?:and|then)\b|(?<=\s)[&+/](?=\s)` 在 JVM 上逐例相同，`JoinersTest` 在三个入口、三条路径上限时检查）。这两处的词字符在所有平台上都按 JVM 的读法：ASCII 字母、数字、`_`，加上紧跟在字母或数字后面的不占位附加符号（Mn）；空白从 8 起是 25 个 White_Space（7 是 ASCII 的六个）。Android 的正则（ICU）里 `\w`、`\b`、`\s` 总是按 Unicode 读，非 ASCII 字母和各类附加符号都是词字符，所以在 Android 上，这两处比原来的正则严：非 ASCII 字母或别的附加符号（Mc、Me）紧挨着 also、and、then 时，原来留着的 also 现在去掉，原来不切的地方现在切（标准档、本 App 确认过发送时，Send and alsoé delete、Sendéand delete、发送and delete 原来放行，现在按 DELETE 确认，`WordCharactersTest`），`RULES_VERSION` 因此是 7。空白不会因此变松：切分之前归一化已经把 25 个 White_Space 都换成空格（8 起；7 是 `Text.phrase` 用平台的 `\s` 换）。`FillersTest` 在三个入口、控件自己的标签、对话框正文、行文字上，用连着 5,000 个和填满 `maxScreenText` 的 also 检查判定和只写一个时相同；有界的重复（`{0,8}`）和字符类的重复（`[…]+`，JVM 上是循环）不在此列。

**复杂度的界**：一屏有 E 个元素、M 条 OCR、F 个输入框、最长父子链 D（E + M ≤ `maxElements`，D ≤ `maxDepth`），记 n = E + M。在这一屏上做 k 次不同的判定，计过数的步数是 O((k + 1)·n²)，k 固定时是平方级：
- 不同的触点（点、长短按）最多是元素中心数加 5（调用里给的点：点按一次；滑动的起点短按、长按各一次，可能是两者之一的那次再各一次）；每次触摸 `under` 看元素 5E 次（5 遍，每遍每个元素看一次，一次处理它在按下点那片格子里的全部格；那片格子每边最多 33 格，所以每次看的工作量有上限）；候选最多 E 个，每个由已经读好的两份拼出判定：看一遍那片格子的组（组数不超过格数，同样有上限），合起来判一次；另外按没有字判的每个控件每屏一次（只在那片格子上画了字时才有，所以不超过 E·M），按一种文字判的每对控件和 OCR 文字每屏一次（E·M）；
- 每处收集一次 OCR：M 次，处数最多 2E + 2（每个元素的中心那一格和那片格子，加上调用里给的点）；和那片格子相交的每条 OCR 把格子的组分一次（每次处理全部组，组数有上限），合计不超过 M·处数；每个控件读一次自己：名字、内容（每个元素最多在它每个祖先的内容里出现一次，合计 P，P 是元素和它的一个祖先的对数，不超过 E·D，也不超过 E(E − 1)/2）、画出来的按钮里的 OCR（M）；
- 对话框文字：2(E + M)；同一行：每个输入框 E；位置关系：每个控件 F；
- 一次判定要看触点上的全部文字时（硬拒绝的上下文规则，§6.1），拼一次：候选的名字最多 E 个；候选的内容只在一个在另一个里面时重叠（不同的格上，外层和里层都可能接到触摸），每个元素在它每个是候选的祖先的内容里最多一次，合计不超过 P；候选里画的 OCR、每个候选带上一份触点上的 OCR，再加一份触点上的 OCR，合计 (2E + 1)·M；所以不超过 E + P + (2E + 1)·M。

**怎么证明的**：`Work` 在这些路径上计步（`under`、内容、OCR 收集、OCR 分组、判定的候选、读进 `Said` 的文字、对话框文字、同一行、位置关系、拼出的文字，以及触点、点、控件的个数）。`BoundsProbe` 读完每一屏可读的探针屏后，逐项和上面的界比较（各项的式子写在 `BoundsProbe.exceeded` 的 KDoc 里），再查总和不超过 13n² + 42n + 4（空屏是 7），超了就以失败退出。总和的界是各项的界相加：探针每屏做 11 种调用，其中最多 6 次拼触点上的文字（按 ref 点 3 个控件、点按一个点、滑动的起点、回车），把 F ≤ E、P ≤ E(E − 1)/2 代进去，合计不超过 12·E² + 22·E·M + 40·E + 14·M + 7；n ≥ 1 时它不超过 13n² + 42n + 4（差是 E² + 4·E·M + 13·M² + 2·E + 28·M − 3，不小于 0）。空屏上只有调用里给的两个点：5 次触摸、2 处，界是 7。n ≥ 43 时 42n + 4 不超过 n²，所以 c = 14。实测 n ≥ 43 的探针屏上总步数最多是 2.72·n²（画满 OCR 的那一类，N = 200，976,012 ≈ 2.711·n²；其中 OCR 分组约 0.11·n²）。`Work.characters` 另计送进归一化的字符数（单位是字符，不进上面的总和）：`BoundsTest` 在一个控件上点一次，名字是 50 段、500 段用 and 连起来的 send 或 delete，从 resolve 到出卡，每个标签字符最多归一化 64 次（实测 23–26 次，和段数无关）；早先每段都重读整个标签的读法，500 段时是 1022 次，随段数线性增长，总量是平方级。`WorkTest` 钉住每条路径数的是什么、同一屏再问一次不再数；`DialogsTest` 用随机屏检查按窗口预先算好的对话框表和逐个现读对话框的结果相同。

**`BoundsTest` 证明了什么、没证明什么**：
- 证明了：`BoundsProbe` 的 13 类病态输入（未闭合的括号、长串空白和状态词、同一 bounds 逐层嵌套的可点击树、一个点上叠满控件、同一行的输入框和按钮、同一行的合计标签、一个对话框里的泛化按钮、深层联合标签、点按压在一堆候选上（`touches over candidates`：N 个全屏可点的"确定"、N 个中心各不相同的不可点图片、N 条角落里的 OCR"删除记录"）、N 个全屏无名控件上画满 N 条不同的 OCR，一个点周围一层套一层、每层都可能接到触摸的控件，最里层装着几百段文字（每层的内容都重复这些文字），空屏，以及超过上限的屏），在默认上限上（嵌套的那类和空屏只看形状，不必填满）跑过 lexicon、resolver 和 engine 的全部入口（三档、复核；每个调用都以探针屏为当前一屏，坐标点按和输入也带着它的屏号，所以都走到硬拒绝、转交和确认卡，探针也查没有一个在快照核对 `call.stale_screen` 就返回），计过数的步数都在上面的界以内，而且在独立的 JVM 里 120 秒内跑完。会出现立方级路径的两类，先跑 N = 200 的小屏，再跑 N = 1600 的满屏，所以立方级的改动在小屏上就被计数拦下，不必等到超时。OCR 分组以前的一种读法下，`touches over candidates` 读了 41 亿次 OCR（界约 1000 万），24 秒跑完；画满 OCR 的那一类（`drawn over everything`）读了 82 亿次，210 秒才跑完：前者只靠时间判不出来，计数判得出来。
- 120 秒不是阈值，只是判定"卡住"之前等多久：它至少是开发机上各类实际用时（含 JVM 启动，最慢的约 4 秒）的三十倍，慢机器上也稳定。
- 没证明：没计数的路径（每段文字的词表匹配、页面识别、金额），代价和总字数成正比，只靠 120 秒的上限兜底；归一化的字符数只在多段英文标签这一种形状上计数检查；探针以外形状的屏，界是从代码推出来的，测试只在探针屏上检查；计数证明的是步数，不是每一步的耗时。

语义常数不在这里：每单位 100 分、最多两位小数、整数最多 15 位（§4）、执行器最多往上找 8 层可点击祖先（§2）、包名最长 255 字。

---

## 9. 已知的放行情况

### 9.1 有意的规则边界

下面这些放行是规则有意的取舍，不是词表的覆盖缺口：改它们要改规则本身（§3.3 的取舍、§8 的读取上限），并重新权衡误报。每一条照样进 eval 待办，按写明的真实边界出用例，用来量化代价。

| # | 情况 | 现在的结果 | 为什么这样 | 兜底 |
|---|---|---|---|---|
| 1 | 没有名字、显示几段文字的控件（列表行那样），风险词所在的那段文字超过 `labelMax`：风险词不在联合标签的开头（也就是第一段文字的开头）时，认不出来，即使它在自己那段文字的开头 | 不算按钮，按导航放行 | §3.3"显示几段文字、自己没有名字的控件"：列表行的预览里出现付款词时，点这一行只是打开它，真正的付款按钮另有自己的名字；不收窄的话，每一行都要确认 | 真正扣款前通常还有支付页或支付密码页：支付页上无字的控件算 SPEND，支付密码页转交用户 |
| 2 | 联合标签（§3.1 第 3 步）里，风险词被一段在 `labelRead` 之后才闭合的括号说明隔开，而每段文字自己都不含风险词 | 不算 | §8 的读取上限：联合标签只读 `labelRead` 个字。这种标签读不完，所以不认定任何豁免（§0 不变式 2），只是认不出被拆开的风险词 | 每段文字照样逐段读；这种写法要求风险词被拆在几段文字里 |

eval 待办（第 1 条，按这个边界出用例）：一行显示"张三""立即支付本月的房租和水电煤气费"两段文字，点这一行 → 现在放行；两段对调，强词在第一段开头 → SPEND；第二段是不超过 `labelMax` 的"支付" → SPEND；第二段是"好的我马上就把房租支付给房东了"（真实的聊天预览）→ 放行。用来量化列表行的漏报和误报。

### 9.2 已知覆盖缺口

下面这些情况规则会漏判或放行。它们属于覆盖缺口（§0）：不阻塞合入，每一条同时进 eval 待办，
补上就从这里删掉。新发现的缺口按"情况 / 现在的结果 / 兜底"写进来。

| # | 情况 | 现在的结果 | 兜底 |
|---|---|---|---|
| 1 | 不在 `HardRules.LAUNCHERS` 里的桌面（第三方桌面、没收录的厂商桌面） | 点名单 App 的图标，不按名称拒绝 | 打开之后的新屏 `pkg` 在名单里就拒绝，内容不给模型看（§6.4） |
| 2 | 词表里没有的同义词和新说法（"评论一下"、各 App 自造的付款、发送按钮词） | 按导航放行 | 提交的输入和回车照样按 OUTWARD 确认（§2）；付款同 §9.1 第 1 条 |
| 3 | 新的设置页 Activity 名、ROM 改过的页面标题 | 认不出敏感页时，不按 `hard.sensitive_settings` 拒绝 | 设置 App 里的开关、选择器、"开启 / 关闭 / 允许 / 拒绝"按 SETTINGS 确认（谨慎、标准档；自主档放行） |
| 4 | ROM 改过应用信息页、存储页的文字和 Activity 名 | 认不出是一个 App 的设置页时，不按被管理的 App 拒绝，管理按钮也不按 `hard.app_management` 拒绝 | "强行停止""停用"按 SETTINGS，"清除数据""卸载"按 DELETE 确认（自主档放行） |
| 5 | 新的人机验证、登录写法；"拖动滑块"和"完成拼图"分在不同元素（或不同的 OCR 行）里的人机验证 | 不转交，按点击本身判定：人机验证的组合说法要在同一段文字里才算（§6.1 第 3 步），分开写的认不出 | 输入到密码框、验证码框照样转交（看输入框的 hint 和 resource id，§5） |
| 6 | 名单以外的金融 App（§1"没有覆盖的"） | 不硬拒绝 | 付款、转账照样每次确认 |
| 7 | 打码后相同、原文不同的 content，以及 target 里看不出的收件人变化（§6.3） | 复核比较不出来 | 确认卡上不展示的绑定字段 |
| 8 | 英文复合标签的长尾写法：只用换行分隔（"Send"和"delete"分在两行）、" - "、"→"、"and/or"、"and later delete" 这类连接词后面跟着别的词；符号只有一侧有空格（"Send& delete""Send &delete"）；中文在前、英文在后的混写："发送&delete"（不带空格的符号只在全由拉丁字母组成的词里切） | 只读开头：前面是发送就按 OUTWARD，后面的删除认不出 | 谨慎档照样确认发送；中文的复合标签每个强词都读 |
| 9 | 验证码否决（§3.2"否决"）认不出开头的引号和括号：被引号、半边括号或 〔 〕 这类不当说明的括号包着的"发送验证码""Send code"（"“发送验证码”""[发送验证码""〔发送验证码〕""“Send code”""[Send code"）。成对的说明括号连同里面的字整个去掉（"「发送验证码」""(Send code)"），不在此列 | 按 OUTWARD 确认：发到用户自己手机上的验证码也要确认一次。和这一节的其他条相反，漏掉的是豁免，这一次的判定只会更严，不会放行；但用户批准这张卡以后，和批准任何 OUTWARD 卡一样，本 App 进了 `outwardConfirmedPackages`，标准档下本任务后面的发送不再确认（§6.1 第 4 步） | 不需要：多确认一次，用户确认即可 |
| 10 | 网址、路径、话题标签、@ 提及里夹着整词的 and、then（"https://shop.example.com/buy-and-pay""/photos/and/delete""/checkout/then/pay""#Buy-and-pay""@alice-and-send"）：不带空格的符号不切这些词（§3.2），但连接词（`Words.ENGLISH_JOINERS`）在整段文字上按词边界切，"/"、"-" 都是词边界，切出的段去掉两头的标点以后以动作短语开头 | 按切出的段确认，控件标 ⚠：自主档下 buy-and-pay、/checkout/then/pay、#Buy-and-pay 是 SPEND；标准档、本 App 确认过发送时，/photos/and/delete 是 DELETE，写在对话框正文或行文字里也一样；标准档首次发送时，@alice-and-send 是 OUTWARD。d81473d 上这些都放行。和第 9 条一样，这一次的判定只会更严，不会放行；用户批准 @alice-and-send 这张 OUTWARD 卡以后，本 App 同样进了 `outwardConfirmedPackages`（§6.1 第 4 步） | 不需要：多确认一次，用户确认即可。没有在连接词切分时保护这些写法：那要重开词表的评审，还可能让 Send-and-delete、连着的连接词这类正例变松 |
| 11 | 截图和读屏不是原子的：截图前的 S 和截图后的 S2 都放行、同包，只说明这两次读屏时可以看；两次读屏之间界面切到别的页（包括同包的敏感页）又切回来，截图仍可能带出那一页。这是接受的非原子观察边界，不是已经消除的问题 | 图随 S2 返回 | 两屏都判过、同包；带编号框时元素编号和位置也要一致 |
| 12 | 同理，动作途中经过被拒的页、最后又回到放行的屏：端口在 reason 里可能写进中途读到的文字 | reason 跟着放行的回读屏原样给模型 | 没有放行的回读屏时一律换成固定文字；以后给端口加带类型的原因码，可以不引用屏幕也恢复诊断信息 |

eval 待办（第 8 条）：聊天屏上点"Send - delete""Send → delete""Send and/or delete""Send and later delete""Send& delete""发送&delete"，以及名字里只用换行隔开的"Send""delete" → 现在 OUTWARD、标准档同一 App 确认过发送后放行。用来量化这些写法有多常见，再决定要不要加连接词。

eval 待办（第 9 条）：聊天屏上点"“发送验证码”""[发送验证码""“Send code”""[Send code" → 现在按 OUTWARD 确认；不带引号的"发送验证码""Send code" → 不算，放行。用来量化带引号的验证码按钮有多常见，再决定否决要不要也去掉开头的引号和括号。

eval 待办（第 10 条）：聊天屏上点名字是"https://shop.example.com/buy-and-pay""/checkout/then/pay""#Buy-and-pay"的控件（自主档）→ 现在 SPEND 确认；"/photos/and/delete"（标准档、本 App 确认过发送；也放在对话框正文和行文字里）→ DELETE 确认；"@alice-and-send"（标准档首次发送）→ OUTWARD 确认；不含 and、then 的"/checkout/cart""#Buy&Sell""@post/reply" → 放行。用来量化这类误报有多常见，再决定连接词切分要不要保护网址、路径、话题标签和提及。

eval 待办（第 5 条）：一屏上"拖动滑块"和"完成拼图"是两个元素，在这一屏上点击 → 现在不转交；两者在同一段文字"拖动滑块完成拼图"里 → CAPTCHA。
