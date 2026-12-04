@file:OptIn(ExperimentalSerializationApi::class)

package dev.phoneagent.core.replay

import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.SessionCorruptedException
import dev.phoneagent.core.session.SessionFlushException
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.core.session.SessionWriteException
import dev.phoneagent.core.session.UnknownEventTypeException
import dev.phoneagent.core.session.UnsupportedSessionVersionException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.serializer

/**
 * The live import's reasons, made of three things only: a fixed reason, a place
 * the import's own code found (a line and column it counted, a seq the log reader checked the
 * order of, a path of [LiveManifest]'s own field names, list items and map entries by number, a
 * blob by number) and counts. Never the input's text, its field names, a value of it no check
 * stands behind (a seq not checked yet, a version, an attempt number, or one worked out from
 * them), or anything of an exception's message or cause, a place found in one included: another
 * code's message may quote the input, and a seq or a request number in it may be the input too.
 */
object LiveDiagnostics {
    /** Why a live import's test fails when its installed fixture does not replay ([installedReplay]). */
    const val INSTALLED: String =
        "the installed fixture does not replay; replay mode (-PsessionSnapshot=replay, the default) says why"

    /** Why `live.json` [text], which did not decode, is refused. */
    @Suppress("SwallowedException") // The parser's message quotes the text; only that it is not JSON is said.
    fun manifest(text: String): String {
        val element =
            try {
                Json.parseToJsonElement(text)
            } catch (notJson: SerializationException) {
                // Where it fails is only in the parser's message, which quotes the text.
                return "${LiveLogSource.MANIFEST} is not JSON"
            }
        val problem = shape(serializer<LiveManifest>().descriptor, element, "") ?: outOfRange(element as JsonObject)
        return "${LiveLogSource.MANIFEST}: $problem"
    }

    /**
     * Why `session.jsonl` did not decode ([failure]): the line the reader counted, and for a
     * version, the ones this build reads. The record's seq and the header's version are the
     * input's: the reader refused the log before it checked them.
     */
    fun log(failure: SessionLogException): String =
        when (failure) {
            is SessionCorruptedException -> {
                "${ReplayFiles.SESSION} line ${failure.line} does not decode " +
                    "(not UTF-8, not JSON, or not a record this build reads)"
            }

            is UnknownEventTypeException -> {
                "${ReplayFiles.SESSION} line ${failure.line}: a record of a type this build does not know"
            }

            is UnsupportedSessionVersionException -> {
                "${ReplayFiles.SESSION} line 1, the header: a format version this build does not read; this " +
                    "build reads ${failure.supported}"
            }

            // Thrown by writing, flushing and taking a log over, which an import does not do.
            is SessionWriteException, is SessionFlushException, is SessionBusyException -> {
                "${ReplayFiles.SESSION} does not decode"
            }
        }

    /**
     * Runs [block], code a fixture's replay shares ([UserScript], [ModelScript], [DeviceScript],
     * the normalizer); a refusal of it is reported as [reason] and the refusal's class, without
     * its message or a cause.
     */
    @Suppress("SwallowedException") // The message may quote the log; the reason and the class say what failed.
    fun <T> script(
        reason: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (refused: IllegalArgumentException) {
            throw IllegalArgumentException("$reason: ${refused.javaClass.simpleName}")
        }

    /**
     * Runs [block], the replay of a live fixture just installed; a failure of it is said as
     * [INSTALLED] and the failure's class, without its message or a cause: the checks name the
     * fixture and quote its files. Replay mode says it all, the fixture being in the sources then.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // Whatever failed, only its class is said.
    fun installedReplay(block: () -> Unit) {
        try {
            block()
        } catch (failed: AssertionError) {
            throw AssertionError("$INSTALLED: ${failed.javaClass.simpleName}")
        } catch (failed: Exception) {
            // As above: a check's exception, or one of the replay's own.
            throw AssertionError("$INSTALLED: ${failed.javaClass.simpleName}")
        }
    }

    /** The first value of [element] that [descriptor] does not admit, as `path: reason`, or `null`. */
    private fun shape(
        descriptor: SerialDescriptor,
        element: JsonElement,
        at: String,
    ): String? {
        val where = at.ifEmpty { "the top level" }
        if (element is JsonNull) return if (descriptor.isNullable) null else "$where: null where a value is required"
        return when (val kind = descriptor.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> fields(descriptor, element, at)
            StructureKind.LIST -> items(descriptor, element, at)
            StructureKind.MAP -> entries(descriptor, element, at)
            SerialKind.ENUM -> "$where: not one of its values".takeUnless { element.string() in descriptor.names() }
            is PrimitiveKind -> primitive(kind, element)?.let { "$where: $it" }
            is PolymorphicKind, SerialKind.CONTEXTUAL -> null
        }
    }

    private fun fields(
        descriptor: SerialDescriptor,
        element: JsonElement,
        at: String,
    ): String? {
        val where = at.ifEmpty { "the top level" }
        val unknown = (element as? JsonObject)?.keys?.count { it !in descriptor.names() }
        return when {
            element !is JsonObject -> "$where: not an object"
            unknown != 0 -> "$where: fields this build does not read: $unknown"
            else -> (0 until descriptor.elementsCount).firstNotNullOfOrNull { field(descriptor, it, element, at) }
        }
    }

    private fun field(
        descriptor: SerialDescriptor,
        index: Int,
        element: JsonObject,
        at: String,
    ): String? {
        val name = descriptor.getElementName(index)
        val path = if (at.isEmpty()) name else "$at.$name"
        val value = element[name]
        return when {
            value != null -> shape(descriptor.getElementDescriptor(index), value, path)
            descriptor.isElementOptional(index) -> null
            else -> "$path: missing"
        }
    }

    private fun items(
        descriptor: SerialDescriptor,
        element: JsonElement,
        at: String,
    ): String? {
        if (element !is JsonArray) return "$at: not a list"
        return element.withIndex().firstNotNullOfOrNull { (i, item) ->
            shape(descriptor.getElementDescriptor(0), item, "$at[$i]")
        }
    }

    private fun entries(
        descriptor: SerialDescriptor,
        element: JsonElement,
        at: String,
    ): String? {
        if (element !is JsonObject) return "$at: not an object"
        return element.values.withIndex().firstNotNullOfOrNull { (i, value) ->
            shape(descriptor.getElementDescriptor(1), value, "$at[entry ${i + 1}]")
        }
    }

    private fun primitive(
        kind: PrimitiveKind,
        element: JsonElement,
    ): String? {
        val value = element as? JsonPrimitive
        val literal = value?.takeUnless { it.isString }
        return when (kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> {
                "not a string".takeIf { value?.isString != true }
            }

            PrimitiveKind.BOOLEAN -> {
                "not true or false".takeIf { literal?.booleanOrNull == null }
            }

            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> {
                "not a number".takeIf { literal?.doubleOrNull == null }
            }

            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> {
                "not a whole number".takeIf { literal?.longOrNull == null }
            }
        }
    }

    private fun JsonElement.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun SerialDescriptor.names(): Set<String> = (0 until elementsCount).map(::getElementName).toSet()

    /**
     * Where [manifest], of the right shape, fails a check of its values: the part that does not
     * decode alone (an app of `device.apps`, `device`, `capabilities`, `assembly`), else the
     * manifest's own checks (`format`, `description`, `commit`).
     */
    private fun outOfRange(manifest: JsonObject): String {
        val device = manifest["device"] as JsonObject
        val apps = (device["apps"] as? JsonArray).orEmpty()
        val parts =
            apps.mapIndexed { i, app -> "device.apps[$i]" to decodes(serializer<AppEntry>(), app) } +
                listOf(
                    "device" to decodes(serializer<Device>(), device),
                    "capabilities" to decodes(serializer<ModelCapabilities>(), manifest.getValue("capabilities")),
                    "assembly" to decodes(serializer<Assembly>(), manifest.getValue("assembly")),
                )
        val failed = parts.firstOrNull { !it.second }?.first
        val format = (manifest["format"] as JsonPrimitive).longOrNull
        val commit = (manifest["commit"] as JsonPrimitive).content
        return when {
            failed != null -> "$failed: a value out of range"
            format != LiveManifest.FORMAT.toLong() -> "format: not the format this build reads (${LiveManifest.FORMAT})"
            (manifest["description"] as JsonPrimitive).content.isBlank() -> "description: blank"
            !LiveManifest.FULL_COMMIT.matches(commit) -> "commit: not a full commit (40 lowercase hex digits, a SHA-1)"
            else -> "the top level: a value out of range"
        }
    }

    @Suppress("SwallowedException") // Only whether it decodes is asked.
    private fun decodes(
        deserializer: DeserializationStrategy<*>,
        element: JsonElement,
    ): Boolean =
        try {
            Json.decodeFromJsonElement(deserializer, element)
            true
        } catch (invalid: IllegalArgumentException) {
            // SerializationException and failed `require`s alike.
            false
        }
}
