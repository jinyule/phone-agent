// Stands for android.jar's AccessibilityNodeInfo in the canary, whose classpath has no Android:
// recycle resolves to the same name as the platform's method does.
package android.view.accessibility

public open class AccessibilityNodeInfo {
    public var recycled: Boolean = false

    public fun recycle() {
        recycled = true
    }
}
