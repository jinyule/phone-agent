package dev.phoneagent.app.task

fun reference(context: android.content.Context) = productConfig(context).let { (it::copy)(it.component1(), setOf()) }
