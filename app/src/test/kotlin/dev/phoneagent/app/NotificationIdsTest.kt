package dev.phoneagent.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Each notification has its own id, and the app posts each by its id in [NotificationIds]. */
class NotificationIdsTest {
    @Test
    fun noTwoNotificationsShareAnId() {
        assertEquals(NotificationIds.all.distinct(), NotificationIds.all)
    }

    /**
     * Reads app/src/main (the test runs in the module's directory): every call that posts,
     * updates or withdraws a notification by id, or puts a service in the foreground, passes an
     * id from [NotificationIds]. The calls are those of NotificationManager(Compat) and
     * ServiceCompat that take an id first.
     */
    @Test
    fun everyNotificationIsPostedByItsIdFromTheTable() {
        val sources = File("src/main/kotlin").walk().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("reads the app's sources", sources.size > MIN_SOURCES)
        val calls = Regex("""\.(notify|cancel)\(\s*([^,)]+)[,)]|startForeground\(\s*this\s*,\s*([^,)]+),""")
        val posts =
            sources.flatMap { file ->
                calls.findAll(file.readText()).map { match ->
                    val id = match.groupValues[2].ifEmpty { match.groupValues[3] }.trim()
                    "${file.name}: ${match.value.substringBefore('(')}($id"
                }
            }
        assertTrue("finds the notifications: $posts", posts.size >= MIN_CALLS)
        assertEquals(
            "ids not from the table",
            emptyList<String>(),
            posts.filterNot { it.substringAfter('(').startsWith("NotificationIds.") },
        )
    }
}

private const val MIN_SOURCES = 50
private const val MIN_CALLS = 8
