// Stands for android.jar's ContentProviderClient in the canary, whose classpath has no Android: a
// client's call to the settings provider resolves to the same name as the platform's method does.
package android.content

public open class ContentProviderClient {
    public fun call(method: String, arg: String?, extras: Any?): Any? =
        if (method == arg) arg else extras
}
