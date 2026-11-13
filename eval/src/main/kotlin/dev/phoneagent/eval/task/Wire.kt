package dev.phoneagent.eval.task

/** The name YAML and the summaries write [Category] values with. */
internal val Category.wire: String get() = Category.serializer().descriptor.getElementName(ordinal)

/** The name YAML and the summaries write [Pool] values with. */
internal val Pool.wire: String get() = Pool.serializer().descriptor.getElementName(ordinal)

/** The name YAML writes [Namespace] values with, as `settings` takes it. */
internal val Namespace.wire: String get() = Namespace.serializer().descriptor.getElementName(ordinal)

/** The name YAML writes [WebPage] values with; also the page's path without the slash. */
internal val WebPage.wire: String get() = WebPage.serializer().descriptor.getElementName(ordinal)
