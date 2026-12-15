package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.ocr
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.UiElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PagesTest {
    private val settings = Pages.SETTINGS
    private val reading = Reading(PolicyTuning())
    private val pages = reading.pages
    private val settingsPages = reading.settings

    @Test
    fun `a login page is flagged, or asks for a secret under a login heading`() {
        assertTrue(pages.isLogin(screen(flags = setOf(ScreenFlag.LOGIN))))
        val password = field("f1", secret = true)
        assertTrue(pages.isLogin(screen(text("t1", "账号登录"), password)))
        assertTrue(pages.isLogin(screen(text("t1", "Sign in"), field("f1", hint = "Enter code"))))
        assertTrue(pages.isLogin(screen(text("t1", "验证码登录"), field("f1", hint = "请输入验证码"))))
        // A login word without a secret field is a button somewhere ("登录后查看更多").
        assertFalse(pages.isLogin(screen(text("t1", "登录"), field("f1", hint = "搜索"))))
        // A code field without a login word is not a login page.
        assertFalse(pages.isLogin(screen(field("f1", hint = "请输入验证码"))))
        // A non-editable element whose hint mentions a code is not asking for one.
        assertFalse(pages.isLogin(screen(text("t1", "登录"), el("b1", "发送").copy(hint = "验证码"))))
        // Login flows that need no password box (A11).
        assertTrue(pages.isLogin(screen(el("b1", "本机号码一键登录"))))
        assertTrue(pages.isLogin(screen(text("t1", "手机号登录"))))
        assertTrue(pages.isLogin(screen(text("t1", "登录"), field("f1", hint = "请输入手机号"))))
        assertTrue(pages.isLogin(screen(text("t1", "Log in"), field("f1").copy(name = "Email"))))
        // A login link alone, or a login word with an ordinary field, is not a login page.
        assertFalse(pages.isLogin(screen(el("b1", "立即登录"))))
        assertFalse(pages.isLogin(screen(text("t1", "登录"), el("b1", "手机号").copy(hint = "手机号"))))
        // A login word buried in long content does not count.
        assertFalse(pages.isLogin(screen(text("t1", "这是一段很长的说明文字，告诉你登录以后可以看到更多内容"), password)))
    }

    @Test
    fun `captcha pages are flagged or say so`() {
        assertTrue(pages.isCaptcha(screen(flags = setOf(ScreenFlag.CAPTCHA))))
        assertTrue(pages.isCaptcha(screen(text("t1", "向右滑动完成验证"))))
        // A pay slider is not a captcha: sliding counts only with a word of checking.
        assertFalse(pages.isCaptcha(screen(text("t1", "向右滑动支付"))))
        assertFalse(pages.isCaptcha(screen(text("t1", "拖动滑块付款"))))
        assertTrue(pages.isCaptcha(screen(text("t1", "请拖动下方滑块完成拼图"))))
        assertTrue(pages.isCaptcha(screen(text("t1", "安全验证"))))
        assertTrue(pages.isCaptcha(screen(ocr = listOf(ocr("I'm not a robot")))))
        assertFalse(pages.isCaptcha(screen(text("t1", "安全中心"))))
    }

    @Test
    fun `payment password and payment pages`() {
        assertTrue(pages.isPaymentPassword(screen(text("t1", "请输入支付密码"))))
        assertTrue(pages.isPaymentPassword(screen(ocr = listOf(ocr("Payment PIN")))))
        assertFalse(pages.isPaymentPassword(screen(text("t1", "支付成功"))))
        assertTrue(pages.isPayment(screen(flags = setOf(ScreenFlag.PAYMENT))))
        assertTrue(pages.isPayment(screen(text("t1", "实付 ¥20"))))
        assertTrue(pages.isPayment(screen(text("t1", "选择付款方式"))))
        assertFalse(pages.isPayment(screen(text("t1", "商品详情"))))
    }

    @Test
    fun `sensitive settings pages are told by activity or title, only in the settings app`() {
        val byActivity =
            screen(pkg = settings).copy(activity = "com.android.settings.Settings\$AccessibilitySettingsActivity")
        assertTrue(settingsPages.isSensitive(byActivity))
        assertTrue(settingsPages.isSensitive(screen(text("t1", "开发者选项", box(0, 50, 500, 100)), pkg = settings)))
        assertTrue(settingsPages.isSensitive(screen(text("t1", "Accessibility", box(0, 50, 500, 100)), pkg = settings)))
        // A harmless page, a page without a title, a title out of the top band.
        assertFalse(settingsPages.isSensitive(screen(text("t1", "WLAN", box(0, 50, 500, 100)), pkg = settings)))
        assertFalse(
            settingsPages.isSensitive(screen(pkg = settings).copy(activity = "com.android.settings.WifiSettings")),
        )
        assertFalse(settingsPages.isSensitive(screen(pkg = settings)))
        assertFalse(settingsPages.isSensitive(screen(text("t1", "隐私", box(0, 500, 500, 540)), pkg = settings)))
        // Another app's privacy page is that app's business.
        assertFalse(settingsPages.isSensitive(screen(text("t1", "隐私设置", box(0, 50, 500, 100)), pkg = Fx.APP)))
    }

    @Test
    fun `sensitive pages are told by any title candidate, from the tree or OCR`() {
        val second =
            screen(text("t1", "12:00", box(0, 10, 200, 40)), text("t2", "开发者选项", box(0, 60, 500, 120)), pkg = settings)
        assertTrue(settingsPages.isSensitive(second))
        assertTrue(settingsPages.isSensitive(screen(pkg = settings, ocr = listOf(ocr("无障碍", box(0, 50, 400, 110))))))
        assertFalse(settingsPages.isSensitive(screen(pkg = settings, ocr = listOf(ocr("无障碍", box(0, 400, 400, 460))))))
        // An entry in the top band is a control, not the page title.
        assertFalse(settingsPages.isSensitive(screen(el("b1", "安全", bounds = box(0, 100, 999, 140)), pkg = settings)))
        val entryText = text("t1", "隐私", box(0, 100, 500, 140), parent = "b1")
        assertFalse(
            settingsPages.isSensitive(screen(el("b1", bounds = box(0, 100, 999, 140)), entryText, pkg = settings)),
        )
        // Long text in the top band is no title.
        assertFalse(
            settingsPages.isSensitive(
                screen(text("t1", "这里是一段很长很长很长的说明文字提到了隐私两个字", box(0, 50, 999, 100)), pkg = settings),
            ),
        )
    }

    @Test
    fun `sensitive entries are named by their text in the settings app`() {
        assertEquals("无障碍", settingsPages.sensitiveEntry(listOf("通用", "无障碍"), screen(pkg = settings)))
        assertEquals(
            "developeroptions",
            settingsPages.sensitiveEntry(listOf("Developer options"), screen(pkg = settings)),
        )
        assertNull(settingsPages.sensitiveEntry(listOf("WLAN"), screen(pkg = settings)))
        assertNull(settingsPages.sensitiveEntry(listOf("无障碍"), screen()))
    }

    @Test
    fun `an app's settings page and what manages the app there`() {
        assertTrue(settingsPages.isAppDetails(screen(text("t1", "应用信息"), pkg = settings)))
        assertTrue(settingsPages.isAppDetails(screen(el("b1", "强行停止"), pkg = settings)))
        val byActivity =
            screen(
                pkg = settings,
            ).copy(activity = "com.android.settings.applications.InstalledAppDetailsTop")
        assertTrue(settingsPages.isAppDetails(byActivity))
        assertFalse(settingsPages.isAppDetails(screen(text("t1", "应用信息"))))
        assertFalse(settingsPages.isAppDetails(screen(text("t1", "WLAN"), pkg = settings)))
        assertTrue(settingsPages.managesApp(listOf("卸载")))
        assertTrue(settingsPages.managesApp(listOf("存储", "Clear storage")))
        assertFalse(settingsPages.managesApp(listOf("通知", "存储和缓存")))
        assertFalse(settingsPages.managesApp(emptyList()))
    }

    @Test
    fun `a settings page is told by the activity of the package's latest change as well as by the screen's own`() {
        val accessibility = "com.android.settings.Settings\$AccessibilitySettingsActivity"
        val wifi = "com.android.settings.WifiSettings"
        val page = screen(pkg = settings)
        // A dialog over the accessibility page: its window said no activity of its own.
        assertTrue(settingsPages.isSensitive(page.copy(activity = null, packageActivity = accessibility)))
        assertTrue(settingsPages.isSensitive(page.copy(activity = wifi, packageActivity = accessibility)))
        assertTrue(settingsPages.isSensitive(page.copy(activity = accessibility, packageActivity = wifi)))
        val sub = "com.android.settings.SubSettings"
        assertFalse(settingsPages.isSensitive(page.copy(activity = wifi, packageActivity = sub)))
        assertFalse(settingsPages.isSensitive(page.copy(activity = null, packageActivity = wifi)))
        val app = screen(pkg = Fx.APP)
        assertFalse(settingsPages.isSensitive(app.copy(activity = null, packageActivity = accessibility)))
        val details = "com.android.settings.applications.InstalledAppDetailsTop"
        assertTrue(settingsPages.isAppDetails(page.copy(activity = null, packageActivity = details)))
        assertTrue(settingsPages.isAppDetails(page.copy(activity = wifi, packageActivity = details)))
        assertFalse(settingsPages.isAppDetails(page.copy(activity = null, packageActivity = wifi)))
        assertFalse(settingsPages.isAppDetails(app.copy(activity = null, packageActivity = details)))
    }

    @Test
    fun `the title is the first named text in the top band`() {
        val back = el("b1", "返回", bounds = box(0, 40, 80, 100))
        val blank = text("t9", " ", box(0, 0, 9, 9))
        val unnamed = el("t2", null, ElementRole.TEXT, box(0, 0, 10, 10))
        val title = text("t1", "张三", box(0, 40, 500, 100))
        assertEquals("张三", pages.title(screen(back, blank, unnamed, title), null))
        assertNull(pages.title(screen(text("t1", "正文", box(0, 400, 500, 440))), null))
    }

    @Test
    fun `a window's title is its own first named text in its top band, with the page's from the window under it`() {
        val page = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val dialogTop = text("t2", "转发给李四", box(100, 400, 900, 440), window = 2)
        val dialogNext = text("t3", "附言", box(100, 540, 900, 580), window = 2)
        val dialogLow = text("t4", "共 3 条", box(100, 560, 900, 600), window = 2)
        // Read top-most first: the dialog, then the page under it.
        val both = screen(dialogTop, dialogNext, page)
        // The page's own heading, with no window under it.
        assertEquals("张三", pages.title(both, 1))
        assertEquals("转发给李四 · 张三", pages.title(both, 2))
        // The same words in the window under it are said once; a heading of no known window is under it, wherever read.
        assertEquals("张三", pages.title(screen(dialogTop.copy(name = "张三"), page), 2))
        assertEquals("转发给李四 · 张三", pages.title(screen(page.copy(window = null), dialogTop), 2))
        // Every window together: the screen's top band.
        assertEquals("张三", pages.title(both, null))
        // A window that starts below the screen's band has a band of the same height from its top.
        val cancel = el("b1", "取消", bounds = box(100, 400, 400, 440)).copy(window = 2)
        assertEquals("附言 · 张三", pages.title(screen(cancel, dialogNext, page), 2))
        assertEquals("张三", pages.title(screen(cancel, dialogLow, page), 2))
        // A window that reaches the screen's band keeps it: a text just under it is no title.
        val back = el("b1", "返回", bounds = box(0, 40, 80, 100)).copy(window = 1)
        assertNull(pages.title(screen(back, text("t5", "在线", box(0, 160, 500, 180), window = 1)), 1))
        // No such text in the window: the page's under it; no such window: the screen's.
        assertEquals("张三", pages.title(screen(el("e1", "发送").copy(window = 2), page), 2))
        assertEquals("张三", pages.title(both, 3))
        // Neither: none.
        assertNull(pages.title(screen(cancel, dialogLow), 2))
    }

    @Test
    fun `the headings are of the window sending and every one under it, never of one over it`() {
        val banner = text("t9", "新消息通知", box(0, 10, 999, 40), window = 3)
        val dialog = text("t2", "转发给李四", box(100, 400, 900, 440), window = 2)
        val sheet = text("t3", "分享到", box(0, 60, 999, 100), window = 4)
        val page = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val loose = text("t4", "工作群", box(0, 20, 500, 50))
        // A window read before the sending one is over it: a banner, the page read first.
        assertEquals("转发给李四 · 张三", pages.title(screen(banner, dialog, page), 2))
        assertEquals("转发给李四", pages.title(screen(page, dialog), 2))
        assertEquals("张三", pages.title(screen(banner, page), 1))
        // Every window under it, in order, and each window without a heading left out.
        assertEquals("转发给李四 · 分享到 · 张三", pages.title(screen(dialog, sheet, page), 2))
        assertEquals("转发给李四 · 分享到", pages.title(screen(dialog, sheet, el("e1", "返回").copy(window = 1)), 2))
        // Elements of no known window: after every window under it.
        assertEquals("转发给李四 · 张三 · 工作群", pages.title(screen(dialog, page, loose), 2))
        assertEquals("转发给李四 · 工作群", pages.title(screen(dialog, loose), 2))
        // No heading in the window or under it: the screen's, even over it.
        assertEquals("新消息通知", pages.title(screen(banner, el("e1", "发送").copy(window = 1)), 1))
        // The same with a window over it: the window's own and the ones under it, what a send is bound to.
        val found = pages.headings(screen(banner, dialog, sheet, page, loose), 2)
        assertEquals(listOf("转发给李四", "分享到", "张三", "工作群"), found.map { it.name })
        assertEquals("转发给李四 · 分享到 · 张三 · 工作群", pages.title(screen(banner, dialog, sheet, page, loose), 2))
    }

    @Test
    fun `a window's top leaves out unnamed containers and backdrops, alike at every detail`() {
        val page = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val heading = text("t2", "转发给李四", box(50, 620, 950, 660), window = 2)
        val forward = el("e1", "发送", bounds = box(600, 860, 950, 920)).copy(window = 2)
        val expected = "转发给李四 · 张三"
        assertEquals(expected, pages.title(screen(heading, forward, page), 2))
        // A sheet's scrim: unnamed, it takes touches and covers the whole window.
        val scrim = el("e10", null, ElementRole.BUTTON, box(0, 0, 999, 999)).copy(window = 2)
        assertEquals(expected, pages.title(screen(scrim, heading, forward, page), 2))
        // A full read keeps the window's root container, the dialog's own container too.
        val root = el("e11", null, ElementRole.CONTAINER, box(0, 0, 999, 999), emptySet()).copy(window = 2)
        val frame = el("e12", null, ElementRole.CONTAINER, box(50, 600, 950, 940), emptySet()).copy(window = 2)
        assertEquals(expected, pages.title(screen(root, frame, heading, forward, page), 2))
        // A scrim may be named ("关闭"): one that takes clicks and covers the whole window is one all the same.
        val named = el("e13", "关闭", ElementRole.BUTTON, box(0, 0, 999, 999)).copy(window = 2)
        assertEquals(expected, pages.title(screen(named, heading, forward, page), 2))
        // Unnamed, a picture over the whole window is one though it takes no clicks.
        val picture = el("e16", null, ElementRole.IMAGE, box(0, 0, 999, 999), emptySet()).copy(window = 2)
        assertEquals(expected, pages.title(screen(picture, heading, forward, page), 2))
        // Named and taking no clicks, it starts the window; so does an unnamed control that covers only part of it.
        val pane = el("e15", "面板", ElementRole.CONTAINER, box(0, 0, 999, 999), emptySet()).copy(window = 2)
        assertEquals("张三", pages.title(screen(pane, heading, forward, page), 2))
        val corner = el("e14", null, ElementRole.BUTTON, box(0, 0, 100, 100)).copy(window = 2)
        assertEquals("张三", pages.title(screen(corner, heading, forward, page), 2))
        // A window that is all backdrop, or all containers, has no heading: the page's under it.
        assertEquals("张三", pages.title(screen(scrim, root, page), 2))
        assertEquals("张三", pages.title(screen(root, page), 2))
    }

    @Test
    fun `a scrim short of the root container a full read keeps still covers the window`() {
        // A sheet's root fills the screen; its scrim stops above the navigation bar.
        val root = el("e11", null, ElementRole.CONTAINER, box(0, 0, 999, 999), emptySet()).copy(window = 2)
        val scrim = el("e10", null, ElementRole.BUTTON, box(0, 0, 999, 950)).copy(window = 2)
        val heading = text("t2", "转发给李四", box(50, 620, 950, 660), window = 2)
        val forward = el("e1", "发送", bounds = box(600, 860, 950, 920)).copy(window = 2)
        val page = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val expected = "转发给李四 · 张三"
        assertEquals(expected, pages.title(screen(scrim, heading, forward, page), 2), "brief")
        assertEquals(expected, pages.title(screen(root, scrim, heading, forward, page), 2), "full")
    }

    @Test
    fun `a window starts at what is neither an unnamed container nor covers it all`() {
        val heading = text("t2", "转发给李四", box(50, 560, 950, 600), window = 2)
        val forward = el("e1", "发送", bounds = box(600, 860, 950, 920)).copy(window = 2)
        val page = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val sheet = { extra: UiElement -> pages.title(screen(extra, heading, forward, page), 2) }
        // Unnamed containers that cover only part of the window: a frame a band and more above the
        // heading, a strip at the top.
        assertEquals("转发给李四 · 张三", sheet(container("e11", box(50, 400, 950, 700))))
        assertEquals("转发给李四 · 张三", sheet(container("e12", box(0, 0, 999, 100))))
        // Unnamed controls that leave a side of the window out start it: a scrim that stops short
        // of the sheet, one that leaves its left edge out.
        assertEquals("张三", sheet(el("e13", null, ElementRole.BUTTON, box(0, 0, 999, 580)).copy(window = 2)))
        assertEquals("张三", sheet(el("e14", null, ElementRole.BUTTON, box(100, 0, 999, 999)).copy(window = 2)))
    }

    @Test
    fun `under a scrim, an unnamed control that covers the lower part of the window starts it`() {
        val scrim = el("e10", null, ElementRole.BUTTON, box(0, 0, 999, 999)).copy(window = 2)
        val lower = el("e11", null, ElementRole.BUTTON, box(0, 500, 999, 999)).copy(window = 2)
        val note = text("t3", "附言", box(100, 680, 900, 720), window = 2)
        val heading = text("t2", "转发给李四", box(100, 560, 900, 600), window = 2)
        val forward = el("e1", "发送", bounds = box(600, 860, 950, 920)).copy(window = 2)
        val page = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        // The window starts at 500, so the note at 680 is out of its band, and the heading is its title.
        assertEquals("转发给李四 · 张三", pages.title(screen(scrim, lower, note, heading, forward, page), 2))
    }

    private fun container(
        ref: String,
        bounds: Bounds,
    ): UiElement = el(ref, null, ElementRole.CONTAINER, bounds, emptySet()).copy(window = 2)

    @Test
    fun `with no window to go by the screen's band is the screen's, wherever its elements start`() {
        // A dialog of buttons from 600 over a page whose only element, a message, is lower down.
        val message = text("t1", "明天见", box(0, 300, 500, 340), window = 1)
        val ok = el("e1", "发送", bounds = box(600, 600, 950, 660)).copy(window = 2)
        // No such window on the screen, or none given: no window's band, though the page's starts at the message.
        assertNull(pages.title(screen(ok, message), 3))
        assertNull(pages.title(screen(ok, message), null))
        // Given the dialog: the page under it starts at the message, its band from there.
        assertEquals("明天见", pages.title(screen(ok, message), 2))
    }

    @Test
    fun `the bands end on their lines, which are in them`() {
        val band = PolicyTuning().titleBand
        // A window whose topmost element is on the screen's line has the screen's band.
        val top = el("e1", "返回", bounds = box(0, band, 80, band + 40)).copy(window = 1)
        val under = text("t1", "在线", box(100, band + 10, 500, band + 40), window = 1)
        assertNull(pages.title(screen(top, under), 1))
        // A text on the line is in the band, of the screen and of a window lower down.
        assertEquals("张三", pages.title(screen(text("t1", "张三", box(0, band, 500, band + 40))), null))
        val dialog = el("e2", "取消", bounds = box(100, 400, 400, 440)).copy(window = 2)
        val line = text("t2", "附言", box(100, 400 + band, 900, 440 + band), window = 2)
        assertEquals("附言", pages.title(screen(dialog, line), 2))
    }
}
