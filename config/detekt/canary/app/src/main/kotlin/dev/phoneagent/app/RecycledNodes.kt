// The recycledNodes rule reads the app's main sources: a node given back to the pool.
package dev.phoneagent.app

internal fun recycledNode(node: android.view.accessibility.AccessibilityNodeInfo): Unit = node.recycle()
