package dev.phoneagent.app.server

import dev.phoneagent.app.task.productConfig
import dev.phoneagent.core.assembly.assembleClient

fun bypassed(context: android.content.Context) = assembleClient(productConfig(context))
