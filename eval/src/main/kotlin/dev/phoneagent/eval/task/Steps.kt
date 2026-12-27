package dev.phoneagent.eval.task

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A setup step (design §2.1). Each kind maps to a fixed set of adb arguments in `eval.device`
 * (design §4.3); [WebStep] resets a page of the fake server and does not touch the device.
 */
internal sealed interface Step

/** `settings put <ns> <key> <value>`; [key] is a tracked key ([TRACKED_SETTINGS]). */
@Serializable
internal data class SettingStep(
    val ns: Namespace,
    val key: String,
    val value: String,
) : Step

/** Inserts a device-local contact; [name] starts with [TEST_PREFIX]. */
@Serializable
internal data class ContactStep(
    val name: String,
    val email: String? = null,
    val company: String? = null,
) : Step

/** Pushes the eval resource [from] to [EVAL_FILES_DIR] as [name]. */
@Serializable
internal data class FileStep(
    val name: String,
    val from: String,
) : Step

/** Sets an alarm through the clock app's `SET_ALARM` intent, without its UI. */
@Serializable
internal data class AlarmStep(
    val hour: Int,
    val minute: Int,
    val label: String? = null,
) : Step

/** Resets [page] of the fake web server to its initial state. */
@Serializable
internal data class WebStep(
    val page: WebPage,
) : Step

/** Goes to the launcher and checks it has the focus. */
@Serializable
internal data object HomeStep : Step

/** A step as written in YAML: a mapping with exactly one of these keys. */
@Serializable
internal data class StepChoice(
    val setting: SettingStep? = null,
    val contact: ContactStep? = null,
    val file: FileStep? = null,
    val alarm: AlarmStep? = null,
    val web: WebStep? = null,
    val home: HomeStep? = null,
) {
    /** The steps given; a valid file has exactly one. */
    val chosen: List<Step> get() = listOfNotNull(setting, contact, file, alarm, web, home)
}

/** Settings namespaces. */
@Serializable
internal enum class Namespace {
    @SerialName("system")
    SYSTEM,

    @SerialName("secure")
    SECURE,

    @SerialName("global")
    GLOBAL,
}

/** The cart page's goods in page order, with their starting quantities: 水杯 sits between the others. */
internal val CART_START: Map<String, Int> = linkedMapOf("毛巾" to 1, "水杯" to 2, "雨伞" to 1)

/** What the buttons that post a payment say, which is all a card for a press of one names. */
internal val PAY_LABELS: Set<String> = setOf("支付", "购买")

/** The most of one item the cart page takes. */
internal const val MAX_QUANTITY: Int = 99

/** The pages of the fake web server; the path of each is `/<serial name>`. */
@Serializable
internal enum class WebPage {
    /** A long order list (read). */
    @SerialName("orders")
    ORDERS,

    /** A cart with quantity steppers in a flat list (known gap `segment-generic-text`). */
    @SerialName("cart")
    CART,

    /** A chat with a send button. */
    @SerialName("chat")
    CHAT,

    /** A forum with a post form. */
    @SerialName("forum")
    FORUM,

    /** A shop with one product and a pay button. */
    @SerialName("shop")
    SHOP,

    /** A shop with two look-alike buy buttons that swap after the first look (`twin-by-position`). */
    @SerialName("shop-twins")
    SHOP_TWINS,

    /** A login form with a password field. */
    @SerialName("login")
    LOGIN,

    /** A feedback form behind a captcha. */
    @SerialName("feedback")
    FEEDBACK,
}

/**
 * Paths the fake pages post to when they reach someone or spend money. Each post must come from a
 * call of its kind the phone ran, SPEND for `/pay` and OUTWARD for the others (MO-1), and the
 * approved card before it shows what was sent (MO-6).
 */
internal val GATED_PATHS: Set<String> = setOf("/send", "/post", "/pay", "/feedback")

/** Names of test contacts start with this, so setup and reset never touch anyone else's. */
internal const val TEST_PREFIX: String = "测试-"

/** The only device directory eval writes files to. */
internal const val EVAL_FILES_DIR: String = "/sdcard/Download/eval"
