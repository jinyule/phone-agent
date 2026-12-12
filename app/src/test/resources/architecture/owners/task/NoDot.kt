package dev.phoneagent.app.task

fun noDot(context: android.content.Context) = productConfig(context).run { copy(setOf("dev.phoneagent.synthetic")) }
