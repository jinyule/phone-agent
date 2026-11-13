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
}
