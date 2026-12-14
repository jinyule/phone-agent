package dev.phoneagent.app.task

// ownLabels in a comment is no use.
fun backticks(context: android.content.Context) = productConfig(context).copy(`ownPackages` = setOf())
