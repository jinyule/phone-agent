// Outside the paths the recycledNodes rule reads: expected-rules.txt says it has no finding here.
package canary.unscoped

internal fun unscopedRecycle(node: android.view.accessibility.AccessibilityNodeInfo): Unit = node.recycle()
