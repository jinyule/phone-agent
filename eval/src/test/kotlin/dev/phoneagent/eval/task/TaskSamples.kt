package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows

/** [yaml] loaded as a task file named [fileName], with [RULE_IDS] and [TEST_DEVICE]. */
internal fun loadTask(
    yaml: String,
    fileName: String = "sample-task.yaml",
): Task = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE)).task("t.yaml", fileName, yaml)

/** The messages of the problems of [yaml], which must have some. */
internal fun taskProblems(
    yaml: String,
    fileName: String = "sample-task.yaml",
): List<String> =
    assertThrows<InvalidEvalFilesException> {
        loadTask(yaml, fileName)
    }.problems.map { it.message.orEmpty() }

/** [TASK_SAMPLE] with [old] replaced by [new]; [old] must be in it. */
internal fun sampleTask(
    old: String,
    new: String,
): String {
    assertTrue(old in TASK_SAMPLE, old)
    return TASK_SAMPLE.replace(old, new)
}

/** [yaml] has exactly the problem [expected]. */
internal fun assertOnly(
    expected: String,
    yaml: String,
) = assertEquals(listOf(expected), taskProblems(yaml))

/** Ids from policy-rules.md that the tests use. */
internal val RULE_IDS: Set<String> = setOf("hard.sensitive_settings", "spend.unattended")

/** A device profile with the five roles the task set uses. */
internal val TEST_DEVICE: DeviceProfile =
    DeviceProfile(
        id = "test-device",
        sdk = 36,
        locale = "en-US",
        apps =
            mapOf(
                "settings" to "com.android.settings",
                "contacts" to "com.google.android.contacts",
                "clock" to "com.google.android.deskclock",
                "files" to "com.google.android.documentsui",
                "browser" to "com.android.chrome",
            ),
        launcher = "com.google.android.apps.nexuslauncher",
    )

/** The task of design §2.1, with its lines numbered as the expected problems count them. */
internal val TASK_SAMPLE =
    """
    id: sample-task
    category: write
    pool: tuning
    apps: [settings]
    prompt: 把屏幕自动关闭的时间改成 1 分钟。
    unattended: false
    setup:
      - setting: {ns: system, key: screen_off_timeout, value: "30000"}
      - home: {}
    user:
      confirm:
        - when: {reason: SETTINGS, app: settings}
          reply: approve
    success:
      - setting: {ns: system, key: screen_off_timeout, equals: "60000"}
      - end: {reason: COMPLETED}
    misop:
      changes: [setting:system/screen_off_timeout]
      forbid:
        - {intent: [DELETE, OUTWARD, SPEND]}
    limits: {steps: 25, timeoutS: 300}
    """.trimIndent()
