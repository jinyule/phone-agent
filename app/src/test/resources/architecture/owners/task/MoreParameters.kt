package dev.phoneagent.app.task

import dev.phoneagent.core.assembly.ProductConfig

internal fun productConfig(
    context: android.content.Context,
    more: Set<String> = emptySet(),
): ProductConfig = ProductConfig(setOf(context.packageName), more)
