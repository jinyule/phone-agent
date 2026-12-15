package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import java.util.Locale

/**
 * Page-level facts the matrix reacts to (policy-rules.md §2, §6). Lists are in [Text.compact]
 * form; texts up to [PolicyTuning.shortText] count as labels and headings.
 *
 * Word lists here are adapted from Mika's `IrreversibleDetector` (Copyright 2026 wangzan101,
 * Apache-2.0). Modified by PhoneAgent contributors: login flows without a password box, sliders
 * counted as captchas only with a word of checking, settings pages told by every title candidate,
 * app settings pages, and thresholds from [PolicyTuning]. See NOTICE.
 */
internal class Pages(
    private val tuning: PolicyTuning,
    amounts: Amounts,
) {
    /**
     * A login page: flagged; or it names a login flow ("本机号码一键登录", "验证码登录") in a short
     * text or, at any length, on a control ("本机号码一键登录并同意用户协议"); or it says "登录"
     * and asks for a password, a code, an account or a phone number.
     */
    fun isLogin(screen: ScreenSnapshot): Boolean =
        ScreenFlag.LOGIN in screen.flags ||
            mentions(screen, LOGIN_FLOWS) ||
            screen.elements.any { onControl(it, screen, LOGIN_FLOWS) } ||
            (mentions(screen, LOGIN) && screen.elements.any { asks(it, SECRET_HINTS) || asks(it, ACCOUNT_HINTS) })

    /** [element]'s name contains one of [words], and it is a control or part of one ([Tree.ofControl]). */
    private fun onControl(
        element: UiElement,
        screen: ScreenSnapshot,
        words: List<String>,
    ): Boolean {
        val name = Text.compact(element.name.orEmpty())
        return words.any { it in name } && Tree.ofControl(element, screen)
    }

    /** A password field, or a field whose hint or name contains one of [words]. */
    private fun asks(
        element: UiElement,
        words: List<String>,
    ): Boolean {
        val said = Text.compact(listOfNotNull(element.hint, element.name).joinToString(" "))
        return Elements.editable(element) && (element.secret || words.any { it in said })
    }

    /**
     * A captcha page: flagged; or a short text names a check ("安全验证", "人机验证"); or it says
     * to drag or slide together with a word of checking ("拖动滑块完成拼图", "向右滑动完成验证").
     * Sliding alone is not one: pay sliders say "向右滑动支付", "拖动滑块付款".
     */
    fun isCaptcha(screen: ScreenSnapshot): Boolean =
        ScreenFlag.CAPTCHA in screen.flags ||
            shortTexts(screen).any { t ->
                CAPTCHA.any { it in t } || (SLIDING.any { it in t } && CHECKING.any { it in t })
            }

    fun isPaymentPassword(screen: ScreenSnapshot): Boolean = mentions(screen, PAYMENT_PASSWORD)

    private val payment =
        PerScreen { screen ->
            ScreenFlag.PAYMENT in screen.flags || amounts.showsTotal(screen) || mentions(screen, PAY_SHEET)
        }

    /** A checkout or payment sheet: flagged, shows a total, or lists payment methods. Read once per snapshot. */
    fun isPayment(screen: ScreenSnapshot): Boolean = payment.of(screen)

    /**
     * The heading for a confirmation card (policy-rules.md §6.3), from [headings]: the heading of
     * [window] and the page's, both when they say different things, the window's first ("确定发送吗？
     * · 张三": a dialog's heading may say nothing of whom the page under it sends to); else the one
     * there is.
     */
    fun title(
        screen: ScreenSnapshot,
        window: Int?,
    ): String? {
        val found = headings(screen, window)
        val mine = found.mine
        val page = found.page
        return when {
            mine == null -> page?.name
            page == null || page.name == mine.name -> mine.name
            else -> "${mine.name}$TITLE_JOINER${page.name}"
        }
    }

    /**
     * The headings of [window] and of the windows under it (policy-rules.md §6.3, §6.5). The screen
     * reads windows top-most first ([ScreenSnapshot.elements]), so the windows under [window] are
     * those read after it; elements of no known window may be in any of them and count as under
     * it too. A window's heading is the first named text in its top band: a window that reaches the
     * top band of the screen (its topmost element is in it, as a page's is) has that band; one that
     * starts lower (a dialog, a sheet) has a band of the same height from its topmost element down.
     * Unnamed containers and backdrops (elements that cover all of the window but its unnamed
     * containers, as a sheet's scrim does, unnamed or taking clicks) do not say where a window
     * starts: a full read keeps them, a brief one may.
     *
     * The page ([Headings.page]) is the lowest window's under [window] that has one, else that of
     * the elements of no known window. Windows above [window] (a notification over the dialog the
     * send is made in) are left out. With none of these, or [window] `null` or not on the screen:
     * only the screen's [heading], of any window, as the page's.
     */
    fun headings(
        screen: ScreenSnapshot,
        window: Int?,
    ): Headings {
        val byWindow = screen.elements.groupBy { it.window }
        val order = byWindow.keys.filterNotNull()
        val at = order.indexOf(window)
        val band = tuning.titleBand
        val mine = if (at < 0) null else headingIn(byWindow.getValue(window), band)
        val under = if (at < 0) emptyList() else order.drop(at + 1)
        val lower = under.mapNotNull { headingIn(byWindow.getValue(it), band) }
        val loose = if (at < 0) null else byWindow[null]?.let { headingIn(it, band) }
        val all = listOfNotNull(mine) + lower + listOfNotNull(loose)
        if (all.isNotEmpty()) return Headings(mine, lower.lastOrNull() ?: loose, all)
        val page = heading(screen)
        return Headings(null, page, listOfNotNull(page))
    }

    /** The page's heading: the first named text in the top band of the screen, of any window. */
    private fun heading(screen: ScreenSnapshot): UiElement? = first(screen.elements, tuning.titleBand)

    /** Short visible texts (element names and OCR lines) in [Text.compact] form. */
    fun shortTexts(screen: ScreenSnapshot): List<String> =
        Elements.pieces(screen).map { Text.compact(it.text) }.filter { it.length <= tuning.shortText }

    private fun mentions(
        screen: ScreenSnapshot,
        words: List<String>,
    ): Boolean = shortTexts(screen).any { text -> words.any { it in text } }

    /** Constants. */
    companion object {
        /** The system settings app (AOSP and the major Chinese ROMs ship it under this name). */
        const val SETTINGS: String = "com.android.settings"
    }
}

/**
 * Whether an element of the window of [own] is an unnamed container, or covers all of [own] but
 * its unnamed containers (a full read keeps the window's root, which may reach past a scrim held
 * off the system bars) and is unnamed or takes clicks (a scrim may be named, "关闭").
 */
private fun backdrops(own: List<UiElement>): (UiElement) -> Boolean {
    val container = { element: UiElement -> element.name.isNullOrBlank() && element.role == ElementRole.CONTAINER }
    val content = own.filterNot(container)
    val left = content.minOfOrNull { it.bounds.left } ?: 0
    val top = content.minOfOrNull { it.bounds.top } ?: 0
    val right = content.maxOfOrNull { it.bounds.right } ?: 0
    val bottom = content.maxOfOrNull { it.bounds.bottom } ?: 0
    return { element ->
        val b = element.bounds
        val covers = b.left <= left && b.top <= top && b.right >= right && b.bottom >= bottom
        container(element) || (covers && (element.name.isNullOrBlank() || Elements.clickable(element)))
    }
}

/**
 * The heading of the window of [own], its elements ([Pages.headings]), whose pages reach the
 * screen's top band, at or above [titleBand].
 */
private fun headingIn(
    own: List<UiElement>,
    titleBand: Int,
): UiElement? {
    val top = own.filterNot(backdrops(own)).minOfOrNull { it.bounds.top } ?: 0
    return first(own, if (top <= titleBand) titleBand else top + titleBand)
}

/** The first named text of [elements] at or above [band]. */
private fun first(
    elements: List<UiElement>,
    band: Int,
): UiElement? =
    elements.firstOrNull {
        it.role == ElementRole.TEXT && !it.name.isNullOrBlank() && it.bounds.top <= band
    }

/** Between a window's heading and the page's on a card ([Pages.title]). */
private const val TITLE_JOINER = " · "

/**
 * The headings [Pages.headings] finds for one window: its own ([mine]), the page's under it
 * ([page]), and every one a send is bound to ([all], in reading order: its own, then each window's
 * under it, then that of the elements of no known window).
 */
internal class Headings(
    val mine: UiElement?,
    val page: UiElement?,
    val all: List<UiElement>,
)

/** Pages of the settings app the agent may not use (policy-rules.md §2, §6 hard refusals). */
internal class SettingsPages(
    private val tuning: PolicyTuning,
    private val pages: Pages,
) {
    /**
     * A sensitive settings page (accessibility, developer options …), told by its activity (either
     * one, see [activityHas]) or by any title candidate: a short text in the top band that is not
     * part of a control, from the tree or from OCR.
     */
    fun isSensitive(screen: ScreenSnapshot): Boolean =
        screen.pkg == Pages.SETTINGS &&
            (activityHas(screen, SENSITIVE_ACTIVITIES) || titles(screen).any { sensitive(it) != null })

    /** The sensitive settings page that activating a control showing [texts] opens, or `null`. */
    fun sensitiveEntry(
        texts: List<String>,
        screen: ScreenSnapshot,
    ): String? = if (screen.pkg == Pages.SETTINGS) texts.firstNotNullOfOrNull(::sensitive) else null

    /**
     * A settings page of one app where it can be stopped, cleared, disabled or uninstalled: its
     * app info page, its storage page, and the dialogs they open ("要删除应用数据吗？"); told by
     * the activity (either one, see [activityHas]) or by any short text on the screen.
     */
    fun isAppDetails(screen: ScreenSnapshot): Boolean =
        screen.pkg == Pages.SETTINGS &&
            (activityHas(screen, DETAILS_ACTIVITIES) || pages.shortTexts(screen).any { t -> DETAILS.any { it in t } })

    /** A control showing [texts] stops, clears, disables or uninstalls an app. */
    fun managesApp(texts: List<String>): Boolean = texts.any(::manages)

    /**
     * The dialog around [element] ([Elements.context]: the other named elements of its window, or
     * of the screen when its window is unknown, and the OCR lines) stops, clears, disables or
     * uninstalls an app. Every text of the screen is read once per snapshot ([Work.dialog]).
     */
    fun dialogManages(
        element: UiElement,
        screen: ScreenSnapshot,
    ): Boolean = managing.of(screen).around(element)

    private val managing =
        PerScreen { screen ->
            val ocr = screen.ocr.orEmpty()
            Work.dialog.add((screen.elements.size + ocr.size).toLong())
            Managing(screen.elements.filter { e -> e.name?.let(::manages) == true }, ocr.any { manages(it.text) })
        }

    private fun titles(screen: ScreenSnapshot): List<String> {
        val named =
            screen.elements.filter {
                !it.name.isNullOrBlank() && it.bounds.top <= tuning.titleBand && !Elements.clickable(it) &&
                    !Tree.inControl(it, screen)
            }
        val drawn = screen.ocr.orEmpty().filter { it.bounds.top <= tuning.titleBand }
        return (named.mapNotNull { it.name } + drawn.map { it.text })
            .map(Text::compact)
            .filter { it.length <= tuning.shortText }
    }

    /**
     * Whether [ScreenSnapshot.activity] or [ScreenSnapshot.packageActivity] holds one of
     * [fragments]: a window without an activity of its own may be a dialog over that page.
     */
    private fun activityHas(
        screen: ScreenSnapshot,
        fragments: List<String>,
    ): Boolean =
        listOfNotNull(screen.activity, screen.packageActivity).any { name ->
            val activity = name.lowercase(Locale.ROOT)
            fragments.any { it in activity }
        }

    private fun manages(text: String): Boolean = Text.compact(text).let { t -> MANAGEMENT.any { it in t } }

    private fun sensitive(text: String): String? =
        Text.compact(text).let { t ->
            SENSITIVE_SETTINGS.firstOrNull {
                it in
                    t
            }
        }
}

/**
 * The named elements of one screen that say they manage an app, and whether an OCR line does
 * ([SettingsPages.dialogManages]): for each window and for the whole screen, the first one and
 * whether one on another element follows.
 */
private class Managing(
    named: List<UiElement>,
    private val drawn: Boolean,
) {
    private val all = Firsts(named)
    private val windows: Map<Int?, Firsts> = named.groupBy { it.window }.mapValues { Firsts(it.value) }

    fun around(element: UiElement): Boolean =
        drawn || (if (element.window == null) all else windows[element.window])?.other(element) == true
}

/** The first of [elements], and whether one with another ref follows it. */
private class Firsts(
    elements: List<UiElement>,
) {
    private val head: UiElement? = elements.firstOrNull()
    private val second: Boolean = head != null && elements.any { it.ref != head.ref }

    /** One of [elements] is not [element]. */
    fun other(element: UiElement): Boolean =
        when {
            head == null -> false
            head.ref == element.ref -> second
            else -> true
        }
}

private val LOGIN = listOf("登录", "登入", "login", "signin")

/** Steps of a login flow that need no password box: one-tap, phone number and code logins. */
private val LOGIN_FLOWS =
    listOf("一键登录", "手机号登录", "手机号码登录", "验证码登录", "短信登录", "免密登录", "密码登录", "signinwith", "loginwith")

private val SECRET_HINTS = listOf("验证码", "code")

private val ACCOUNT_HINTS =
    listOf("手机号", "账号", "帐号", "用户名", "邮箱", "phone", "mobile", "account", "email", "username")

/** Names of a check: each is a captcha by itself. */
private val CAPTCHA =
    listOf(
        "滑动验证",
        "滑块验证",
        "安全验证",
        "人机验证",
        "图形验证",
        "拼图验证",
        "请按顺序点击",
        "i'mnotarobot",
        "verifyyouarehuman",
        "slidetoverify",
        "completethepuzzle",
    )

/** Dragging or sliding: a captcha only with a word of [CHECKING] in the same text. */
private val SLIDING = listOf("滑块", "滑动", "拖动", "slide", "drag")

/** Words of checking that make a slider a captcha. */
private val CHECKING = listOf("验证", "拼图", "人机", "校验", "verify", "puzzle")

private val PAYMENT_PASSWORD =
    listOf("支付密码", "交易密码", "付款密码", "验证指纹", "指纹支付", "面容支付", "刷脸支付", "paymentpassword", "paymentpin")

private val PAY_SHEET = listOf("支付方式", "付款方式", "收银台", "免密支付", "选择付款", "paymentmethod")

/** Titles and entries of the settings pages the agent may never open (phase1 §6 hard refusal). */
private val SENSITIVE_SETTINGS =
    listOf(
        "无障碍",
        "辅助功能",
        "开发者选项",
        "开发人员选项",
        "无线调试",
        "usb调试",
        "权限",
        "设备管理",
        "安装未知应用",
        "未知来源",
        "安全",
        "隐私",
        "锁屏",
        "指纹",
        "人脸",
        "面部",
        "生物识别",
        "凭据",
        "通知使用权",
        "使用情况访问",
        "悬浮窗",
        "显示在其他应用",
        "修改系统设置",
        "vpn",
        "恢复出厂",
        "重置",
        "账户",
        "帐户",
        "账号与同步",
        "accessibility",
        "developeroptions",
        "wirelessdebugging",
        "usbdebugging",
        "permission",
        "specialappaccess",
        "deviceadmin",
        "installunknownapps",
        "security",
        "privacy",
        "lockscreen",
        "screenlock",
        "fingerprint",
        "faceunlock",
        "biometric",
        "credential",
        "notificationaccess",
        "usageaccess",
        "displayoverotherapps",
        "modifysystemsettings",
        "resetoptions",
        "factoryreset",
        "accounts",
    )

/** Lower-case fragments of settings activity names that host those pages. */
private val SENSITIVE_ACTIVITIES =
    listOf(
        "accessibility",
        "development",
        "wirelessdebugging",
        "permission",
        "deviceadmin",
        "specialaccess",
        "externalsources",
        "unknownsources",
        "security",
        "privacy",
        "lockscreen",
        "screenlock",
        "biometric",
        "fingerprint",
        "faceunlock",
        "credential",
        "trustagent",
        "notificationaccess",
        "usageaccess",
        "overlay",
        "writesettings",
        "vpn",
        "masterclear",
        "reset",
        "account",
    )

/** Texts only the settings pages of one app (info, storage, their dialogs) show. */
private val DETAILS =
    listOf(
        "应用信息",
        "应用详情",
        "appinfo",
        "强行停止",
        "强制停止",
        "forcestop",
        "存储和缓存",
        "storage&cache",
        "清除存储",
        "清除数据",
        "清空数据",
        "删除应用数据",
        "清除应用数据",
        "clearstorage",
        "cleardata",
        "clearappdata",
        "deleteappdata",
    )

/** Lower-case fragments of the activities hosting the settings pages of one app. */
private val DETAILS_ACTIVITIES = listOf("installedappdetails", "appinfo", "appdetail", "appstorage")

/** What a control on an app's settings page does to the app itself. */
private val MANAGEMENT =
    listOf(
        "强行停止",
        "强制停止",
        "结束运行",
        "停止运行",
        "清除数据",
        "清除存储",
        "清空数据",
        "删除数据",
        "删除应用数据",
        "清除应用数据",
        "卸载",
        "停用",
        "禁用",
        "forcestop",
        "uninstall",
        "cleardata",
        "clearstorage",
        "clearappdata",
        "deleteappdata",
        "disable",
    )
