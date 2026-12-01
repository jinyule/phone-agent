package dev.phoneagent.app.setup

import org.junit.Test

class AccessibilityListTest {
    private val pkg = "dev.phoneagent"
    private val cls = "dev.phoneagent.app.service.AgentAccessibilityService"

    @Test
    fun `our service is found in the full or the short form, among others, and nowhere else`() {
        val rows =
            listOf(
                "full" to ("$pkg/$cls" to true),
                "short" to ("$pkg/.app.service.AgentAccessibilityService" to true),
                "among others" to ("com.a/com.a.S:$pkg/$cls:com.b/.T" to true),
                "unset" to (null to false),
                "empty" to ("" to false),
                "another class" to ("$pkg/$pkg.app.service.Other" to false),
                "same class, another package" to ("dev.phoneagent.other/$cls" to false),
                "a package that only starts like ours" to ("$pkg.x/$cls" to false),
                "a longer class" to ("$pkg/${cls}2" to false),
                "padded, as the system does not trim" to (" $pkg/$cls" to false),
                "no slash" to (cls to false),
                "no package" to ("/$cls" to false),
                "a short name of another package" to ("dev/.phoneagent.app.service.AgentAccessibilityService" to false),
            )
        assertRows(
            rows.map { (label, case) ->
                Triple(label, AccessibilityList.contains(case.first, pkg, cls), case.second)
            },
        )
    }

    @Test
    fun `adding ours puts it at the end in full and keeps every other entry as it is`() {
        val ours = "$pkg/$cls"
        val rows =
            listOf(
                "unset" to (null to ours),
                "empty" to ("" to ours),
                "another" to ("com.a/com.a.S" to "com.a/com.a.S:$ours"),
                "others, short ones too" to ("com.a/.S:com.b/com.b.T" to "com.a/.S:com.b/com.b.T:$ours"),
                "what does not read as a service" to ("junk:/x:com.a" to "junk:/x:com.a:$ours"),
                "an empty entry" to ("com.a/.S::com.b/.T" to "com.a/.S::com.b/.T:$ours"),
                "padded ours, as the system does not trim" to (" $ours" to " $ours:$ours"),
                "ours in full" to ("com.a/.S:$ours" to null),
                "ours short" to ("$pkg/.app.service.AgentAccessibilityService:com.a/.S" to null),
            )
        assertRows(
            rows.map { (label, case) ->
                Triple(label, AccessibilityList.withService(case.first, pkg, cls), case.second)
            },
        )
    }

    @Test
    fun `taking ours out takes it in either form and keeps the others in their places`() {
        val ours = "$pkg/$cls"
        val short = "$pkg/.app.service.AgentAccessibilityService"
        val rows =
            listOf(
                "only ours" to (ours to ""),
                "ours among others" to ("com.a/.S:$ours:com.b/.T" to "com.a/.S:com.b/.T"),
                "ours short" to ("$short:com.a/.S" to "com.a/.S"),
                "ours twice" to ("$ours:com.a/.S:$short" to "com.a/.S"),
                "what does not read as a service" to ("junk:$ours::/x" to "junk::/x"),
                "not ours" to ("com.a/.S:$pkg/$pkg.Other" to null),
                "unset" to (null to null),
            )
        assertRows(
            rows.map { (label, case) ->
                Triple(label, AccessibilityList.withoutService(case.first, pkg, cls), case.second)
            },
        )
    }

    @Test
    fun `a read back is kept when it has ours and every entry the write began from`() {
        val ours = "$pkg/$cls"
        val before = "com.a/.S:junk:com.b/.T"
        val rows =
            listOf(
                "as written" to ("$before:$ours" to true),
                "ours short" to ("$before:$pkg/.app.service.AgentAccessibilityService" to true),
                "reordered, with one more" to ("com.c/.U:$ours:com.b/.T:junk:com.a/.S" to true),
                "ours missing" to (before to false),
                "the first other missing" to ("junk:com.b/.T:$ours" to false),
                "the last other missing" to ("com.a/.S:junk:$ours" to false),
                "what does not read as a service missing" to ("com.a/.S:com.b/.T:$ours" to false),
                "unset" to (null to false),
            )
        assertRows(
            rows.map { (label, case) ->
                Triple(label, AccessibilityList.kept(before, case.first, pkg, cls), case.second)
            },
        )
    }

    @Test
    fun `from nothing, or empty entries, only ours has to be there`() {
        val ours = "$pkg/$cls"
        val rows =
            listOf(
                "unset" to (null to ours),
                "empty" to ("" to ours),
                "empty entries" to ("::" to ours),
                "empty entries, ours not there" to ("::" to "com.a/.S"),
            )
        assertRows(
            rows.map { (label, case) ->
                Triple(
                    label,
                    AccessibilityList.kept(case.first, case.second, pkg, cls),
                    label != "empty entries, ours not there",
                )
            },
        )
    }
}
