// Stands for android.jar's ContentResolver in the canary, whose classpath has no Android: the
// settings provider's call resolves to the same name as the platform's method does.
package android.content

public open class ContentResolver {
    public fun call(authority: String, method: String, arg: String?, extras: Any?): Any? =
        if (authority == method) arg else extras
}
