package dev.phoneagent.eval.task

import kotlinx.serialization.serializer

/** The name YAML and the summaries write [Category] values with. */
internal val Category.wire: String get() = serializer<Category>().descriptor.getElementName(ordinal)

/** The name YAML and the summaries write [Pool] values with. */
internal val Pool.wire: String get() = serializer<Pool>().descriptor.getElementName(ordinal)

/** The name YAML writes [Namespace] values with, as `settings` takes it. */
internal val Namespace.wire: String get() = serializer<Namespace>().descriptor.getElementName(ordinal)

/** The name YAML writes [WebPage] values with; also the page's path without the slash. */
internal val WebPage.wire: String get() = serializer<WebPage>().descriptor.getElementName(ordinal)
