package dev.phoneagent.eval.device

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.eval.task.EVAL_FILES_DIR
import dev.phoneagent.eval.task.HOURS
import dev.phoneagent.eval.task.MINUTES
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.OWN_PACKAGE
import dev.phoneagent.eval.task.PROPERTY_NAME
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.isFileName
import dev.phoneagent.eval.task.isLocalPage
import dev.phoneagent.eval.task.isOwnPackage
import dev.phoneagent.eval.task.isPackageName
import dev.phoneagent.eval.task.wire
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path

/**
 * The adb commands the harness runs, and the only ones (design §4.3): each kind has one fixed shape
 * and checks its values, so no free-form shell reaches the device. The model never sees any of them,
 * nor what they print.
 */
internal sealed class AdbCommand {
    /**
     * The arguments after `adb -s <serial>`. A device's shell reads the words of `shell` and
     * `exec-out` as one line, so each of them is [shQuote]d; those of `exec-out` are one argument,
     * as adb quotes each one after the first itself. Host-side commands (`push`, `reverse`,
     * `forward`) pass theirs as they are.
     */
    abstract val args: List<String>

    /** What the command reads on stdin, or `null`; it is in no argument and no log (design §5.4). */
    open val stdin: ByteArray? = null

    /** `adb` and [args], as logs and errors show the command; never with [stdin]. */
    val line: String get() = (listOf("adb") + args).joinToString(" ")
}

/** `settings get`: prints the value, or `null` for an unset setting ([settingValue]). */
internal data class SettingsGet(
    val key: SettingKey,
) : AdbCommand() {
    init {
        requireKnown(key)
    }

    override val args: List<String> = shell("settings", "get", key.ns.wire, key.key)
}

/** `settings put`: sets a tracked or harness setting to [value]. */
internal data class SettingsPut(
    val key: SettingKey,
    val value: String,
) : AdbCommand() {
    init {
        requireKnown(key)
    }

    override val args: List<String> = shell("settings", "put", key.ns.wire, key.key, value)
}

/** `settings delete`: back to unset, as the baseline had it. */
internal data class SettingsDelete(
    val key: SettingKey,
) : AdbCommand() {
    init {
        requireKnown(key)
    }

    override val args: List<String> = shell("settings", "delete", key.ns.wire, key.key)
}

/** `content query`: the [projection] of the rows of [uri] where every condition holds ([contentRows]). */
internal data class ContentQuery(
    val uri: ContentUri,
    val projection: List<Column>,
    val where: List<Equals> = emptyList(),
) : AdbCommand() {
    init {
        require(projection.isNotEmpty()) { "a query names its columns" }
    }

    override val args: List<String> =
        shell(
            listOf("content", "query", "--uri", uri.text, "--projection", projection.joinToString(":") { it.text }) +
                if (where.isEmpty()) emptyList() else listOf("--where", whereClause(where)),
        )
}

/** `content insert`: one row of [uri] with [bindings]. */
internal data class ContentInsert(
    val uri: ContentUri,
    val bindings: List<Binding>,
) : AdbCommand() {
    init {
        require(bindings.isNotEmpty()) { "an insert binds a column" }
    }

    override val args: List<String> =
        shell(listOf("content", "insert", "--uri", uri.text) + bindings.flatMap { listOf("--bind", it.text) })
}

/** `content delete`: the rows of [uri] where every condition holds; never without one. */
internal data class ContentDelete(
    val uri: ContentUri,
    val where: List<Equals>,
) : AdbCommand() {
    init {
        require(where.isNotEmpty()) { "a delete names the rows it deletes" }
    }

    override val args: List<String> =
        shell("content", "delete", "--uri", uri.text, "--where", whereClause(where))
}

/**
 * `content write` of [request] to the debug provider's `config` (design §5.4): the request, with its
 * key, goes on stdin and into no argument; [toString] shows only its size. It has at most
 * [MAX_STDIN_BYTES] bytes, the harness's own limit, or [IllegalArgumentException] here, when the
 * command is made, before any adb starts. A config request is far smaller: 262 bytes with the
 * defaults, 2076 with a key of 1024 characters and model names of 256. Whether writing it waits for
 * a reader of the pipe is in [MAX_STDIN_BYTES].
 */
internal class ContentWriteStdin(
    request: ByteArray,
) : AdbCommand() {
    init {
        require(request.size <= MAX_STDIN_BYTES) {
            "a request of ${request.size} bytes is more than $MAX_STDIN_BYTES, the harness's own limit on a stdin"
        }
    }

    private val request = request.copyOf()

    override val args: List<String> = shell("content", "write", "--uri", "$DEBUG_PROVIDER/config")

    override val stdin: ByteArray get() = request.copyOf()

    override fun toString(): String = "ContentWriteStdin(${request.size} bytes)"
}

/** `content read` of the debug provider's `status`: how the last request went, and its nonce. */
internal data object ContentReadStatus : AdbCommand() {
    override val args: List<String> = shell("content", "read", "--uri", "$DEBUG_PROVIDER/status")
}

/** `content read` of the debug task provider's `prompt`: the prompt the app's task waits on, or `{"prompt":null}`. */
internal data object ContentReadPrompt : AdbCommand() {
    override val args: List<String> = shell("content", "read", "--uri", "$DEBUG_TASKS/prompt")
}

/** `content read` of the debug task provider's `apps`: every installed app with the name its user sees. */
internal data object ContentReadApps : AdbCommand() {
    override val args: List<String> = shell("content", "read", "--uri", "$DEBUG_TASKS/apps")
}

/**
 * `content call` of the debug task provider's `answer`: answers prompt [id] of [task] with [reply],
 * and with [text] for [AnswerKind.ANSWER] only (non-blank), as the user would in the chat; the
 * provider takes it only while [task] is the app's current task. The request goes in
 * `--arg` as JSON; it holds no secret. The provider prints `Result: Bundle[{outcome=<outcome>}]`.
 */
internal data class ContentCallAnswer(
    val task: TaskId,
    val id: PromptId,
    val reply: AnswerKind,
    val text: String? = null,
) : AdbCommand() {
    init {
        require((reply == AnswerKind.ANSWER) == (text != null)) { "only an answer has a text" }
        require(text == null || text.isNotBlank()) { "an answer's text is not blank" }
    }

    override val args: List<String> =
        shell("content", "call", "--uri", DEBUG_TASKS, "--method", "answer", "--arg", request())

    private fun request(): String =
        buildJsonObject {
            put("task", task.value)
            put("id", id.value)
            put("reply", reply.wire)
            text?.let { put("text", it) }
        }.toString()
}

/** The replies [ContentCallAnswer] gives, as the debug task provider names them. */
internal enum class AnswerKind(
    val wire: String,
) {
    APPROVE("approve"),
    REJECT("reject"),
    ANSWER("answer"),
    DECLINE("decline"),
    DONE("done"),
}

/**
 * `content call` of this app's tool server provider, which answers the shell only, with [method]
 * and, for `pair`, [arg]. It prints `Result: Bundle[{…}]` ([bundleValues]).
 */
internal sealed class ToolServerCall(
    method: String,
    arg: String? = null,
) : AdbCommand() {
    override val args: List<String> = contentCall(TOOL_SERVER, method, arg)
}

/** `status`: the server's state, whether it is enabled, paired and serving, and its port. */
internal data object ToolServerStatus : ToolServerCall("status")

/**
 * `pair` with [digest], the SHA-256 of the token the harness calls with in lowercase hex: the server
 * keeps it as its only token's and restarts, dropping the connections it had.
 */
internal data class ToolServerPair(
    val digest: String,
) : ToolServerCall("pair", digest) {
    init {
        require(TOKEN_DIGEST.matches(digest)) { "a token's digest is 64 lowercase hex digits" }
    }
}

/** `unpair`: the server forgets its token. */
internal data object ToolServerUnpair : ToolServerCall("unpair")

/**
 * `content call` of the debug tool server provider (debug builds, the shell only), with [method]
 * and, for `confirm`, [arg]. It prints `Result: Bundle[{…}]` ([bundleValues]).
 */
internal sealed class DebugToolServerCall(
    method: String,
    arg: String? = null,
) : AdbCommand() {
    override val args: List<String> = contentCall(DEBUG_TOOL_SERVER, method, arg)
}

/** `enable`: turns the server on; it says `needs_ui` when it serves only once the app's page opens. */
internal data object DebugToolServerEnable : DebugToolServerCall("enable")

/** `disable`: turns the server off. */
internal data object DebugToolServerDisable : DebugToolServerCall("disable")

/** `confirm` with [mode]: how the server answers a call that needs the phone's user. */
internal data class DebugToolServerConfirm(
    val mode: ConfirmMode,
) : DebugToolServerCall("confirm", mode.wire)

/** How the tool server answers a call that needs the phone's user, as its debug provider names it. */
internal enum class ConfirmMode(
    val wire: String,
) {
    /** Waits for the user on the phone: an attended task. */
    WAIT("wait"),

    /** Refuses at once: an unattended task, with nobody to answer. */
    REFUSE("refuse"),
}

/** `am start` of this app's computer page, which the tool server needs open once to serve. */
internal data object StartComputerPage : AdbCommand() {
    override val args: List<String> =
        shell("am", "start", "-n", "$OWN_PACKAGE/$OWN_PACKAGE.app.MainActivity", "--es", PAGE_EXTRA, "computer")
}

/** `am start` of one of the two intents the harness sends, at a package so that no chooser shows. */
internal sealed class AmStart : AdbCommand()

/** Sets an alarm in the clock app [pkg] without its UI: `SET_ALARM` with `SKIP_UI`. */
internal data class SetAlarm(
    val pkg: String,
    val hour: Int,
    val minute: Int,
    val label: String? = null,
) : AmStart() {
    init {
        requireOtherApp(pkg)
        require(hour in HOURS && minute in MINUTES) { "$hour:$minute is not a time of day" }
    }

    override val args: List<String> =
        shell(
            listOf("am", "start", "-a", "android.intent.action.SET_ALARM", "-p", pkg) +
                listOf("--ei", "$ALARM_EXTRA.HOUR", "$hour", "--ei", "$ALARM_EXTRA.MINUTES", "$minute") +
                listOf("--ez", "$ALARM_EXTRA.SKIP_UI", "true") +
                label?.let { listOf("--es", "$ALARM_EXTRA.MESSAGE", it) }.orEmpty(),
        )
}

/** Opens [url], a page of the fake server as the phone reaches it, in the browser [pkg]. */
internal data class View(
    val pkg: String,
    val url: String,
) : AmStart() {
    init {
        requireOtherApp(pkg)
        require(isLocalPage(url)) { "'$url' is not a page on 127.0.0.1" }
    }

    override val args: List<String> = shell("am", "start", "-a", "android.intent.action.VIEW", "-d", url, "-p", pkg)
}

/** `am force-stop` of one of the task's apps ([TaskApps.packages]); never this app. */
internal class ForceStop(
    val pkg: String,
    apps: TaskApps,
) : AdbCommand() {
    init {
        require(!isOwnPackage(pkg)) { "never force-stop $pkg: the harness drives the task through it" }
        require(pkg in apps.packages) { "$pkg is not one of the task's apps ${apps.packages}" }
    }

    override val args: List<String> = shell("am", "force-stop", pkg)

    override fun toString(): String = "ForceStop($pkg)"
}

/** `pm clear` of one of the task's apps the reset clears ([TaskApps.cleared]); never this app. */
internal class PmClear(
    val pkg: String,
    apps: TaskApps,
) : AdbCommand() {
    init {
        require(!isOwnPackage(pkg)) { "never pm clear $pkg between tasks; only ClearOwnApp, at the end of a batch" }
        require(pkg in apps.cleared) { "$pkg is not one of the apps the reset clears ${apps.cleared}" }
    }

    override val args: List<String> = shell("pm", "clear", pkg)

    override fun toString(): String = "PmClear($pkg)"
}

/**
 * `pm grant` of the notification permission to one of the apps the reset clears ([TaskApps.cleared]);
 * never this app. Only from Android 13 on: an older one does not know the permission.
 */
internal class GrantNotifications(
    val pkg: String,
    apps: TaskApps,
) : AdbCommand() {
    init {
        require(!isOwnPackage(pkg)) { "never grant $pkg a permission: its own setup asks for what it needs" }
        require(pkg in apps.cleared) { "$pkg is not one of the apps the reset clears ${apps.cleared}" }
    }

    override val args: List<String> = shell("pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS")

    override fun toString(): String = "GrantNotifications($pkg)"
}

/**
 * `pm clear` of this app, which deletes its saved key and logs: only at the end of a batch, once the
 * logs are pulled and accessibility is off (design §5.5).
 */
internal data object ClearOwnApp : AdbCommand() {
    override val args: List<String> = shell("pm", "clear", OWN_PACKAGE)
}

/** `adb push` of the host file [local] to [EVAL_FILES_DIR] as [name]. */
internal data class Push(
    val local: Path,
    val name: String,
) : AdbCommand() {
    init {
        require(isFileName(name)) { "'$name' is not a file name" }
    }

    override val args: List<String> = listOf("push", local.toString(), "$EVAL_FILES_DIR/$name")
}

/**
 * `content call` of the media store's `scan_file` for the file [name] of [EVAL_FILES_DIR]: once it
 * returns, a file app shows the file. A pushed file is pending until then, and file apps hide those.
 */
internal data class ScanFile(
    val name: String,
) : AdbCommand() {
    init {
        require(isFileName(name)) { "'$name' is not a file name" }
    }

    override val args: List<String> =
        shell("content", "call", "--uri", "content://media", "--method", "scan_file", "--arg", mediaPath(name))
}

/** The path the media store has for the file [name] of [EVAL_FILES_DIR]. */
internal fun mediaPath(name: String): String = "/storage/emulated/0" + EVAL_FILES_DIR.removePrefix("/sdcard") + "/$name"

/** Lists [EVAL_FILES_DIR], one name per line, hidden ones too ([fileNames]). */
internal data object Ls : AdbCommand() {
    override val args: List<String> = shell("ls", "-1", "-A", EVAL_FILES_DIR)
}

/** Removes the entry [name] of [EVAL_FILES_DIR], a directory with what it holds; nothing outside it. */
internal data class Rm(
    val name: String,
) : AdbCommand() {
    init {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..") { "'$name' is not one entry" }
    }

    override val args: List<String> = shell("rm", "-r", "-f", "--", "$EVAL_FILES_DIR/$name")
}

/** `adb reverse --list`: the device's reversed ports, one line each ([mappedPorts]). */
internal data object ReverseList : AdbCommand() {
    override val args: List<String> = listOf("reverse", "--list")
}

/**
 * `adb reverse`: the phone's [port] reaches the PC's (the gateway, the fake server); fails, rather
 * than takes it over, when the port is reversed already.
 */
internal data class Reverse(
    val port: Int,
) : AdbCommand() {
    init {
        requirePort(port)
    }

    override val args: List<String> = listOf("reverse", "--no-rebind", "tcp:$port", "tcp:$port")
}

/** Undoes [Reverse]. */
internal data class ReverseRemove(
    val port: Int,
) : AdbCommand() {
    init {
        requirePort(port)
    }

    override val args: List<String> = listOf("reverse", "--remove", "tcp:$port")
}

/** `adb forward --list`: the computer's forwarded ports, of any device, one line each ([mappedPorts]). */
internal data object ForwardList : AdbCommand() {
    override val args: List<String> = listOf("forward", "--list")
}

/**
 * `adb forward`: the PC's [port] reaches the phone's (the tool server); fails, rather than takes it
 * over, when the port is forwarded already.
 */
internal data class Forward(
    val port: Int,
) : AdbCommand() {
    init {
        requirePort(port)
    }

    override val args: List<String> = listOf("forward", "--no-rebind", "tcp:$port", "tcp:$port")
}

/** Undoes [Forward]. */
internal data class ForwardRemove(
    val port: Int,
) : AdbCommand() {
    init {
        requirePort(port)
    }

    override val args: List<String> = listOf("forward", "--remove", "tcp:$port")
}

/** `wm size`: the main display's size in pixels ([displaySize]). */
internal data object WmSize : AdbCommand() {
    override val args: List<String> = shell("wm", "size")
}

/** `wm density`: the main display's density ([displayDensity]). */
internal data object WmDensity : AdbCommand() {
    override val args: List<String> = shell("wm", "density")
}

/** `getprop` of [name]: its value, or an empty line when unset ([propertyValue]). */
internal data class Getprop(
    val name: String,
) : AdbCommand() {
    init {
        require(PROPERTY_NAME.matches(name)) { "'$name' is not a property" }
    }

    override val args: List<String> = shell("getprop", name)
}

/** `dumpsys package` of [pkg]: its version and install state. */
internal data class DumpsysPackage(
    val pkg: String,
) : AdbCommand() {
    init {
        require(isPackageName(pkg)) { "'$pkg' is not a package name" }
    }

    override val args: List<String> = shell("dumpsys", "package", pkg)
}

/** `dumpsys alarm`: the alarms set, among them the clock app's ([alarmTimes]). */
internal data object DumpsysAlarm : AdbCommand() {
    override val args: List<String> = shell("dumpsys", "alarm")
}

/** `dumpsys accessibility`: which services are bound, and which crashed. */
internal data object DumpsysAccessibility : AdbCommand() {
    override val args: List<String> = shell("dumpsys", "accessibility")
}

/** `dumpsys window`: among the rest, the window with the focus ([focusedPackage]). */
internal data object DumpsysWindowFocus : AdbCommand() {
    override val args: List<String> = shell("dumpsys", "window")
}

/** `pm list packages`: one `package:<name>` line per installed package. */
internal data object ListPackages : AdbCommand() {
    override val args: List<String> = shell("pm", "list", "packages")
}

/** `adb install -r` of the host file [apk], this checkout's debug build, replacing the app's. */
internal data class Install(
    val apk: Path,
) : AdbCommand() {
    init {
        require(
            apk.fileName
                ?.toString()
                .orEmpty()
                .endsWith(".apk"),
        ) { "'$apk' is not an APK" }
    }

    override val args: List<String> = listOf("install", "-r", apk.toString())
}

/** `pm path` of this app: a `package:<path>` line for each APK of it as installed ([installedApk]). */
internal data object OwnApkPath : AdbCommand() {
    override val args: List<String> = shell("pm", "path", OWN_PACKAGE)
}

/** `sha256sum` of the installed APK at [path], a path under `/data/app/` that `pm path` printed ([sha256Sum]). */
internal data class Sha256Sum(
    val path: String,
) : AdbCommand() {
    init {
        require(isInstalledApk(path)) { "'$path' is not an installed APK" }
    }

    override val args: List<String> = shell("sha256sum", path)
}

/**
 * Whether [path] is one `pm path` prints for an installed APK: an `.apk` under `/data/app/` of the
 * characters such paths hold, with no empty, `.` or `..` segment ([Sha256Sum] takes no other).
 */
internal fun isInstalledApk(path: String): Boolean =
    INSTALLED_APK.matches(path) && path.split('/').drop(1).none { it.isEmpty() || it == "." || it == ".." }

/** `pidof` of this app's helper process (`<package>:helper`): exit 0 with its pid while one runs, 1 when none does. */
internal data object PidofHelper : AdbCommand() {
    override val args: List<String> = shell("pidof", "$OWN_PACKAGE:helper")
}

/** A file or directory of this app, under its `files/`, that the harness pulls with [RunAsTar]. */
internal sealed interface AppFile {
    /** The path under `files/`. */
    val path: String

    /** The log directory of the session [id]. */
    data class Session(
        val id: SessionId,
    ) : AppFile {
        override val path: String get() = "sessions/${id.value}"
    }

    /** The tool server's audit log. */
    data object McpAudit : AppFile {
        override val path: String get() = "mcp/audit.jsonl"
    }
}

/**
 * A tar of [file] on stdout, read as this app (`run-as`, a debug build): its logs, nothing else.
 * `exec-out` returns no exit status and puts stderr into stdout, so a tar that fails shows only as
 * output that is no tar; list the file with [RunAsLs] first where it may not be there yet.
 */
internal data class RunAsTar(
    val file: AppFile,
) : AdbCommand() {
    override val args: List<String> = execOut("run-as", OWN_PACKAGE, "tar", "-c", "-f", "-", "-C", "files", file.path)
}

/** A directory of this app, under its `files/`, that the harness lists with [RunAsLs]. */
internal enum class AppDir(
    /** The path under `files/`. */
    val path: String,
) {
    /** The session directories. */
    SESSIONS("sessions"),

    /** The tool server's directory, which holds its audit log. */
    MCP("mcp"),
}

/**
 * `ls -1` of [dir], read as this app (`run-as`, a debug build) ([appDirNames]). Through `shell`,
 * whose exit status and stderr come back apart, which `exec-out` does not return.
 */
internal data class RunAsLs(
    val dir: AppDir,
) : AdbCommand() {
    override val args: List<String> = shell("run-as", OWN_PACKAGE, "ls", "-1", "files/${dir.path}")
}

/** `pidof` of this app's main process: exit 0 with its pid while it runs, 1 when it does not. */
internal data object PidofApp : AdbCommand() {
    override val args: List<String> = shell("pidof", OWN_PACKAGE)
}

/** The last [LOGCAT_LINES] lines of the device's log, each with its pid and tag (`threadtime`). */
internal data object LogcatRecent : AdbCommand() {
    override val args: List<String> = shell("logcat", "-d", "-v", "threadtime", "-t", LOGCAT_LINES.toString())
}

/** How many of the log's last lines [LogcatRecent] reads. */
internal const val LOGCAT_LINES: Int = 5_000

/** The screen as PNG on stdout. */
internal data object Screencap : AdbCommand() {
    override val args: List<String> = execOut("screencap", "-p")
}

/** The keys the harness presses. */
internal enum class Key(
    val code: String,
) {
    WAKEUP("KEYCODE_WAKEUP"),
    HOME("KEYCODE_HOME"),
}

/** `input keyevent` of [key]. */
internal data class KeyEvent(
    val key: Key,
) : AdbCommand() {
    override val args: List<String> = shell("input", "keyevent", key.code)
}

/** `wm dismiss-keyguard`: unlocks a device without a lock credential. */
internal data object DismissKeyguard : AdbCommand() {
    override val args: List<String> = shell("wm", "dismiss-keyguard")
}

/**
 * Settings the harness sets for a batch and restores after it (design §5.5), besides the tracked
 * ones ([TRACKED_SETTINGS]): the animation scales and staying awake.
 */
internal val HARNESS_SETTINGS: Set<SettingKey> =
    setOf(
        SettingKey(Namespace.GLOBAL, "window_animation_scale"),
        SettingKey(Namespace.GLOBAL, "transition_animation_scale"),
        SettingKey(Namespace.GLOBAL, "animator_duration_scale"),
        SettingKey(Namespace.GLOBAL, "stay_on_while_plugged_in"),
    )

/** A path of an installed APK as `pm path` prints it: under `/data/app/`, no blank, no quote. */
private val INSTALLED_APK = Regex("/data/app/[A-Za-z0-9._~=+/-]+\\.apk")

private fun shell(vararg words: String): List<String> = shell(words.asList())

private fun shell(words: List<String>): List<String> = listOf("shell") + words.map(::shQuote)

private fun execOut(vararg words: String): List<String> =
    listOf("exec-out", words.joinToString(" ", transform = ::shQuote))

private fun contentCall(
    uri: String,
    method: String,
    arg: String?,
): List<String> =
    shell(listOf("content", "call", "--uri", uri, "--method", method) + arg?.let { listOf("--arg", it) }.orEmpty())

private fun requireKnown(key: SettingKey) =
    require(key in TRACKED_SETTINGS || key in HARNESS_SETTINGS) { "$key is neither tracked nor the harness's" }

private fun requireOtherApp(pkg: String) =
    require(isPackageName(pkg) && !isOwnPackage(pkg)) { "'$pkg' is not another app's package" }

private fun requirePort(port: Int) = require(port in PORTS) { "$port is not a port" }

/**
 * The most bytes a command's stdin has: 4096, the harness's own limit, about twice a config request
 * with a key of 1024 characters ([ContentWriteStdin]); a larger one fails when its command is made.
 * On Linux a pipe has at least one page even once its user is past `pipe-user-pages-soft` (then a
 * new pipe gets one or two pages, not the 64 KiB of 16), so the stdin goes into the empty pipe in one
 * write, whatever adb reads. On macOS a new pipe starts at 512 bytes (PIPE_BUF) and grows to hold a
 * write while the system's pipe memory is below `kern.ipc.maxpipekva`; past that it does not grow,
 * and a stdin of more than 512 bytes waits until a reader takes the data in or the last read end is
 * closed. adb's descendants inherit the read end, so adb ending need not end the wait, and cleaning up
 * the stdin may then run past the run's deadline.
 */
internal const val MAX_STDIN_BYTES: Int = 4096

private const val DEBUG_PROVIDER = "content://$OWN_PACKAGE.debug.model"
private const val DEBUG_TASKS = "content://$OWN_PACKAGE.debug.task"
private const val TOOL_SERVER = "content://$OWN_PACKAGE.toolserver"
private const val DEBUG_TOOL_SERVER = "content://$OWN_PACKAGE.debug.toolserver"
private const val PAGE_EXTRA = "$OWN_PACKAGE.extra.PAGE"
private val TOKEN_DIGEST = Regex("[0-9a-f]{64}")
private const val ALARM_EXTRA = "android.intent.extra.alarm"
private val PORTS = 1..65_535
