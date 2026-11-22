package dev.phoneagent.core.protocol

import dev.phoneagent.core.model.ToolDef
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The task-level tools: the computer hands the phone a whole task, run by the
 * phone's own model, and follows it by its report. They are listed in the same `tools/list` as the
 * phone tools, after them, and answered by the server itself, never as steps of the computer's
 * tool task; so they take no `reason`. Their schemas keep to the subset `ToolRegistry` accepts.
 *
 * Model-visible: a change to a definition updates the prompt-surface goldens (`prompt-surface/mcp/`)
 * in the same commit (AGENTS.md §5).
 */
public object TaskTools {
    /** Starts a task. */
    public const val RUN: String = "task_run"

    /** The report of a task. */
    public const val STATUS: String = "task_status"

    /** Waits for a task to stop running, then reports it. */
    public const val WAIT: String = "task_wait"

    /** Stops a task, then reports it. */
    public const val CANCEL: String = "task_cancel"

    /** The longest `prompt` of [RUN], in code points. */
    public const val MAX_PROMPT_LENGTH: Int = 4000

    /** The largest `maxSteps` of [RUN] a client may ask for; the phone's own limit applies when smaller. */
    public const val MAX_STEPS: Int = 1000

    /** The shortest `timeoutMs` of [WAIT]. */
    public const val MIN_WAIT_MS: Long = 1_000

    /** How long [WAIT] waits when the call gives no `timeoutMs` (at most `ClientConfig.maxWaitMs`). */
    public const val DEFAULT_WAIT_MS: Long = 30_000

    /** The four names. */
    public val names: Set<String> get() = NAMES

    /**
     * The tools as `tools/list` shows them, in this order: [RUN], [STATUS], [WAIT], [CANCEL]. The
     * bounds of [WAIT] come from [config] ([ClientConfig.maxWaitMs]).
     *
     * Hints: [RUN] has the phone act on its own, so it is open-world, destructive and not
     * idempotent, like a phone tool that changes something; [STATUS] and [WAIT] only read the
     * task's state; [CANCEL] stops work under way (destructive) and changes nothing more when
     * repeated (idempotent). Only [RUN] reaches past the task's own state.
     */
    public fun listed(config: ClientConfig): List<McpTool> =
        listOf(
            McpTool(run(), ACTS),
            McpTool(status(), READS),
            McpTool(wait(config), READS),
            McpTool(cancel(), STOPS),
        )

    /** How long [WAIT] waits when the call gives no `timeoutMs`, under [config]. */
    internal fun defaultWaitMs(config: ClientConfig): Long = minOf(DEFAULT_WAIT_MS, config.maxWaitMs)

    private fun run(): ToolDef =
        ToolDef(
            RUN,
            "把一件事交给手机上的 PhoneAgent 去做：它用手机上设置的模型，自己读屏、操作，做完给出最终回答。" +
                "立即返回这个任务的报告（格式见 $STATUS），之后用 $WAIT 等它、$STATUS 查它、$CANCEL 停止它。" +
                "手机上同时只能有一个任务，另有任务在做时会被拒绝。" +
                "付款、发消息这类要确认的操作，由手机上的用户在手机上确认；unattended=true 时这些操作直接被拒绝。",
            schema(
                listOf("prompt"),
                "prompt" to
                    buildJsonObject {
                        put("type", "string")
                        put("description", "要手机做的事，像对手机上的助手说话那样写清楚。")
                        put("minLength", 1)
                        put("maxLength", MAX_PROMPT_LENGTH)
                    },
                "unattended" to
                    buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "true 表示手机旁边没有人：要确认的操作一律拒绝，不等确认。默认 false，按手机上的设置。",
                        )
                    },
                "maxSteps" to
                    buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "最多走几步（手机上的模型回复一次、做完它要的操作，算一步），到了就停下，turnEnd 是 LIMIT。" +
                                "比手机上的设置大时按手机上的设置；不填就按手机上的设置。",
                        )
                        put("minimum", 1)
                        put("maximum", MAX_STEPS)
                    },
            ),
        )

    private fun status(): ToolDef =
        ToolDef(
            STATUS,
            "返回任务现在的报告。state：running 在做；waiting_for_user 在等手机上的用户，waitingFor 说等什么" +
                "（confirm 确认、question 回答问题、handoff 用户接手操作、unlock 解锁）；done 做完了；" +
                "idle 没做完就停住了，看 turnEnd；stopped 被停止，stopCause 说为什么（user、shutdown、limit、error）。" +
                "turnEnd 是最后一轮怎么结束的；answer 是最终回答，turnEnd 是 END_NOT_DONE 时是没做完的说明；" +
                "steps、requests 是步数和手机上的模型请求数；startedAt、updatedAt 是毫秒时间戳。" +
                "报告里没有屏幕内容，也没有每一步操作的结果。",
            schema(listOf("taskId"), "taskId" to TASK_ID),
        )

    private fun wait(config: ClientConfig): ToolDef {
        val default = defaultWaitMs(config)
        return ToolDef(
            WAIT,
            "等任务不再运行：做完、停住、被停止，或者在等手机上的用户。" +
                "timeoutMs 最多 ${config.maxWaitMs}，默认 $default；到时间还在运行就返回，这时 timedOut 是 true。" +
                "返回任务的报告（格式见 $STATUS）。" +
                "等待期间手机上的用户开了新任务时，旧任务就查不到了，返回的是查不到任务的错误，不是报告。",
            schema(
                listOf("taskId"),
                "taskId" to TASK_ID,
                "timeoutMs" to
                    buildJsonObject {
                        put("type", "integer")
                        put("description", "最多等多久（毫秒）。默认 $default。")
                        put("minimum", MIN_WAIT_MS)
                        put("maximum", config.maxWaitMs)
                    },
            ),
        )
    }

    private fun cancel(): ToolDef =
        ToolDef(
            CANCEL,
            "停止任务：在等确认的会撤回，正在做的操作可能已经生效。等它停下后返回报告（格式见 $STATUS）。" +
                "电脑用 phone_* 工具操作手机的那个任务也能这样结束，服务不会暂停，之后的工具调用会开一个新任务。",
            schema(listOf("taskId"), "taskId" to TASK_ID),
        )
}

private val NAMES = setOf(TaskTools.RUN, TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL)

private val ACTS = ToolAnnotations(readOnly = false, destructive = true, idempotent = false, openWorld = true)
private val READS = ToolAnnotations(readOnly = true, destructive = null, idempotent = null, openWorld = false)
private val STOPS = ToolAnnotations(readOnly = false, destructive = true, idempotent = true, openWorld = false)

private val TASK_ID =
    buildJsonObject {
        put("type", "string")
        put(
            "description",
            "${TaskTools.RUN} 返回的 taskId，或者 phone_* 工具结果 _meta 里的 dev.phoneagent/task。" +
                "只认电脑开的、而且仍是手机上当前的任务：手机上的用户开了新任务以后，旧的就查不到了。",
        )
        put("minLength", 1)
        put("maxLength", MAX_TASK_ID_LENGTH)
    }

/** The longest task id (`TaskId`). */
private const val MAX_TASK_ID_LENGTH = 256

/** An object schema with [properties] in order, [required] of them, and no others. */
private fun schema(
    required: List<String>,
    vararg properties: Pair<String, JsonObject>,
): JsonObject =
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { properties.forEach { (name, property) -> put(name, property) } }
        putJsonArray("required") { required.forEach { add(it) } }
        put("additionalProperties", false)
    }
