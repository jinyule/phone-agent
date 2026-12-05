# USB 兜底脚本只经 App 的 provider 交给 shell，在 shell 自己的目录里执行

- 日期：2026-11-22
- 状态：采纳

## 背景

没有无线调试的手机上，增强服务（shell 身份的助手）只能从电脑经 USB 拉起。开发者用仓库里的 `scripts/start-helper.sh`；普通用户手里没有仓库，要由 App 把一份脚本（模板 `app/src/main/res/raw/start_helper.sh`）交给手机上的 shell，用户照着界面在电脑上敲一行 `adb shell …`。

脚本以 uid 2000 运行：文件里写什么，shell 就执行什么。脚本里没有秘密（口令在手机上现生成，只把 SHA-256 交给 App），要保证的是**完整性**：从 App 给出脚本到 shell 执行它，中间不能有别的 App 改得了它。

第一版把脚本写到 App 的外部文件目录（`Android/data/<包名>/files/start-helper.sh`），命令是 `adb shell sh <路径>`。这个目录在共享存储上：

- Android 11/12 上，经系统文件选择器（DocumentsUI）拿到 `Android/data` 树授权的 App 能读写所有 App 的这个目录（当年文件管理、清理类 App 常用的做法，后来的版本封掉了）【推理，未在设备上核实】；
- 从写入到用户执行可以隔几分钟到几天，其间都可能被换掉。换掉它的 App 就以 shell 身份执行了自己的代码，比如给自己授开发者权限、打开自己的无障碍服务，重启后仍然有效。

## 决定

1. **脚本不落共享存储，只经 `HelperHandoffProvider.openFile` 交给 shell**（`content://<包名>.helper/start-helper.sh`）：
   - 调用方 uid 不是 2000 一律 `SecurityException`。provider 在 manifest 里还要求 `INTERACT_ACROSS_USERS_FULL`，普通 App 连调都调不进来；
   - 只认这一个路径，只认 `r` 模式；别的路径、写模式都是 `FileNotFoundException`，带原因；
   - 每次打开都从 APK 里的模板现渲染，经管道写出去，App 不写任何文件。

   `HelperHandoffProviderTest` 钉住：非 shell、写模式、别的路径各一格，shell 读到的就是渲染结果。

2. **界面给的命令**（`UsbStartScript.command`，手机上那部分在 `res/raw/start_helper_command.txt`）：

   ```
   adb shell "if content read --uri content://dev.phoneagent.helper/start-helper.sh > /data/local/tmp/pa-start.sh && grep -qxF 'start_helper; }' /data/local/tmp/pa-start.sh; then sh /data/local/tmp/pa-start.sh; else echo 'start-helper: copying the script failed' >&2; exit 1; fi"
   ```

   - `/data/local/tmp` 只有 shell 和 root 能写。从复制到执行这段时间，能改这份副本的只有本来就是 shell 的进程，不构成提权；
   - 复制成功、副本里有脚本的最后一行才执行。AOSP 的 `Content.java` 失败时（比如找不到 provider）接住异常、打印 "Error while accessing provider" 后照样以 0 退出【读源码推理】，重定向已经把副本建成了空文件或半截：`&&` 拦不住这种假的 0，要靠查最后一行。`&&` 拦的是重定向本身失败：副本已经存在、shell 能读不能写时（比如 root 留下的），shell 不运行 `content`，旧副本原样留着，查最后一行也会通过，所以两道检查都要。这些情况下命令都说明复制失败，以 1 退出；
   - 双引号在 cmd.exe、PowerShell、bash/zsh 里都能用：引号里没有 `"`、`$`、反引号、`%`、`!`、`^`、`\`（`UsbStartScriptTest` 钉住）；
   - 副本留在 `/data/local/tmp`，里面没有秘密，下次执行时覆盖。

3. **复制断在半截时一条命令也不跑**：命令不执行缺了最后一行的副本；副本被直接拿去跑也一样：整个脚本是一个 `{ … }` 命令组，从模板开头的 `{` 到最后一行 `start_helper; }`，shell 读完整个组才执行，断在任何地方都是语法错误。命令都在函数里，最后一行才调用（`UsbStartScriptTest` 钉住这种布局，以及只有最后一行是 `start_helper; }`）。主机测试 `scripts/test/usb-start-script-test.sh` 在假命令上跑：在每一行末尾、每一行中间、最后一行的每个字节截断副本，经命令跑时只执行了 `content` 和 `grep`、以 1 退出并说明复制失败，直接跑时一条命令也没执行（假命令里有每个函数名和最后一行的每个前缀）；`content` 失败但以 0 退出（空副本）时同样以 1 退出；已有一份完整的旧副本、shell 不能写它时，一条命令也不执行，以 1 退出。

   **只认这一次拉起的助手**：App 报的状态要正好是 `CONNECTED`，pid 要是不以 0 开头的数字；拉起前正在运行的同名进程的 pid、拉起前 App 报的 pid（那个助手可能已经退出、App 还没收到死亡通知）都不算；查状态时这个 pid 的同名进程要正在运行。否则接着等。认的是 pid，不是本次预约：拉起的助手恰好分到拉起前 App 报的那个 pid 时，脚本会报失败而不会误报成功。拉起的助手被 App 拒绝后会退出，第 6 次查状态起，已经没有新的助手进程就不再等。手机上缺 `sha256sum` 或 `pidof` 时，在预约之前就说明缺什么。主机测试覆盖这些情形。CI 装 mksh（Android 的 shell），用 `USB_START_SHELL` 指定它跑；装不上重试一次，还不行这一步失败。本机没有 mksh 时依次回落到 dash、sh，并打印用的是哪个；shell 不支持 `typeset -n` 时（dash），`typeset -x`、`typeset -n` 两份改过的副本不跑，打印一行说明。

4. **同时跑两份时结果不保证**：后一份会覆盖前一份正在读的副本，两份的状态轮询也可能把对方拉起的助手当成自己的。

5. **还没在设备上确认的**（接上界面时在模拟器上实测）：
   - 目标系统的 `content` 命令有 `read`，能把管道里的字节原样写到 stdout（读 AOSP 源码得出，没在设备上跑过）；
   - `/data/local/tmp` 对 shell 可写，`sh <文件>` 能执行；
   - SELinux 让 shell 域收下并读 App 建的管道 fd（`openFile` 经 Binder 交回的读端）。被拒时和 `content read` 失败一样：副本为空，命令说明复制失败、以 1 退出。androidTest `HelperHandoffProviderDeviceTest` 以 shell 身份读到 EOF，跑它用的是 debuggable 的调试包；正式签名、非 debuggable 的包要在设备上另外确认；
   - 命令读的是 `<包名>.helper` 这个 authority 当前的持有者。同一用户里两个包不能声明同一个 authority，后装的那个装不上【读 AOSP 源码推理，未在设备上核实】，所以 PhoneAgent 装着时别的 App 占不了它；PhoneAgent 没装在这个用户里时，占了这个 authority 的别的 App 给出的脚本会以 shell 身份执行。信任假设是：用户只在装着 PhoneAgent 的时候照着它的界面执行这条命令；
   - `content read` 失败时的退出码和输出（第 2 条按"以 0 退出、副本为空或半截"处理；退出码非 0 时命令直接说明复制失败）。

## Alternatives considered

- **外部文件目录，不校验**（第一版）：见背景。没有谁保证完整性，Android 11/12 上拿到 `Android/data` 授权的 App 改得了它，写入到执行之间的时间窗也长。写临时文件再改名只防读到半截，不防被换掉；两个写者同时写还会互相踩临时文件。
- **外部文件目录 + SHA-256 校验**：界面显示脚本的摘要，命令执行前先核对。用户要在电脑上手打 64 个十六进制字符（手机上的复制按钮到不了电脑）。核对和执行是两次打开同一路径，两次之间照样能被换掉；要避开，就得先在电脑上取一份快照、核对后再经 stdin 送回手机，步骤多，容易出错。
- **`content read … | sh` 管道**：命令短，不留副本。但脚本从 stdin 进 sh，脚本里的每条命令都继承这个 stdin，有一条读 stdin，后面的脚本就被它吃掉。要靠"整个脚本先读完再执行"和"每条命令都不读 stdin"两件事同时成立，以后改脚本的人也得记着，比落一份副本脆弱。出了问题，用户也没有一份副本可以 `cat` 出来看。
- **`adb push` 一份脚本再执行**：用户电脑上没有这份脚本，得先从 App 导出到电脑，又回到"中间经过别人改得了的存储"。

## 后果

- 多了一个给 shell 的 IPC 入口（`openFile`），属于安全边界：只读、只一个路径、只给 uid 2000，测试钉住。
- 命令比 `adb shell sh <路径>` 长得多（280 个字符左右），用户要在电脑上手打。界面要把它显示成一整行等宽文字，并说明每次重启后要再执行一次。
- 手机上留一份没有秘密的 `/data/local/tmp/pa-start.sh`。
- 重新评估的时机：设备实测 `content read` 不可用或行为不同；Android 收紧 shell 对 provider 的访问。
