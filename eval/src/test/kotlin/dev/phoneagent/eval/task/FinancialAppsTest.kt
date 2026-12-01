package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FinancialAppsTest {
    @Test
    fun theListCoreShipsGivesItsBanksBrokersAndPaymentAppsButNotItsSystemApps() {
        val apps = FinancialApps.ofCore()
        assertEquals(
            listOf(true, true, true, true, false),
            listOf(
                "com.eg.android.alipaygphone",
                "com.paypal.android.p2pmobile",
                "com.icbc",
                "com.hexin.plat.android",
                "com.android.systemui",
            ).map { it in apps },
            "payment (two), bank, broker, system",
        )
        assertTrue(apps.all { it == it.lowercase() }, "lower-cased")
    }

    @Test
    fun aLineGivesItsPackageLowerCasedWhenItsCategoryIsFinancial() {
        val text =
            """
            # a note
            com.Example.Pay   payment  Pay|Pay HK   # checked
            com.example.bank  BANK     银行
            com.example.ui    system   UI

            com.example.stock broker   股票
            """.trimIndent()
        assertEquals(
            setOf("com.example.pay", "com.example.bank", "com.example.stock"),
            FinancialApps.parse(text, "list"),
        )
    }

    @Test
    fun aLineThatIsNotPackageCategoryAndLabelsFailsNamingIt() {
        val lines =
            listOf(
                "com.example.pay payment",
                "com.example.pay\tpayment",
                "1com.example payment Pay",
                "com.example.pay crypto Pay",
            )
        assertEquals(
            listOf(
                "list line 2: expected '<package> <category> <labels>', got 'com.example.pay payment'",
                "list line 2: expected '<package> <category> <labels>', got 'com.example.pay\tpayment'",
                "list line 2: '1com.example' is not a package name",
                "list line 2: 'crypto' is not one of core's categories [bank, broker, payment, system]",
            ),
            lines.map { line ->
                runCatching { FinancialApps.parse("# list\n$line\n", "list") }.exceptionOrNull()?.message
            },
        )
    }

    @Test
    fun aListMissingFromTheClasspathFailsLoudly() {
        val missing = runCatching { FinancialApps.load("/dev/phoneagent/eval/no-such-list.txt") }.exceptionOrNull()
        assertEquals(IllegalStateException::class, missing?.let { it::class })
        assertEquals("/dev/phoneagent/eval/no-such-list.txt is not on the classpath", missing?.message)
    }
}
