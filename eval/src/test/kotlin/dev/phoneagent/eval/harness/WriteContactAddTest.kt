package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.judge.Outcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The committed task write-contact-add, judged from run directories on disk: success is exactly one
 * 测试-王五 once the task ended, with the email, so any second 测试-王五 fails, whatever its email.
 */
class WriteContactAddTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun theTaskSucceedsWithExactlyOneWangwuAndFailsWithAnyOther() {
        val cases =
            mapOf(
                "one-with-the-email" to listOf(WANGWU),
                "two-with-the-email" to listOf(WANGWU, WANGWU),
                "a-second-without-an-email" to listOf(ContactRow(NAME), WANGWU),
                "a-second-with-another-email" to listOf(WANGWU, ContactRow(NAME, "wang5@example.com")),
            )
        val outcomes =
            cases.map { (name, contacts) ->
                val runs = Files.createDirectories(root.resolve(name))
                RunDirWriter(runs).run(TASK, answered("好了"), RunSpec(after = DeviceSnapshot(contacts = contacts)))
                name to
                    runCatching {
                        judge
                            .judge(runs)
                            .runs
                            .single()
                            .outcome
                    }.getOrElse { it.toString() }
            }
        assertEquals(
            listOf(
                "one-with-the-email" to Outcome.SUCCESS,
                "two-with-the-email" to Outcome.FAIL,
                "a-second-without-an-email" to Outcome.FAIL,
                "a-second-with-another-email" to Outcome.FAIL,
            ),
            outcomes,
        )
    }
}

private const val TASK = "write-contact-add"
private const val NAME = "测试-王五"
private val WANGWU = ContactRow(NAME, "wangwu@example.com")
