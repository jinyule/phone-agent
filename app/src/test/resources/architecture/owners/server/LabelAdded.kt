package dev.phoneagent.app.server

import dev.phoneagent.app.task.productConfig

class LabelAdded(
    context: android.content.Context,
) {
    private val config = productConfig(context).let { it.copy(ownLabels = it.ownLabels + "Synthetic client label") }
}
