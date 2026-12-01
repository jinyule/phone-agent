package dev.phoneagent.eval.task

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@Serializable
internal data class SampleItem(
    val name: String,
    val count: Int = 1,
)

@Serializable
internal enum class SampleKind { READ, WRITE }

@Serializable
internal data class Sample(
    val item: SampleItem,
    val items: List<SampleItem> = emptyList(),
    val byRole: Map<String, SampleItem> = emptyMap(),
    val kind: SampleKind = SampleKind.READ,
    val note: String? = null,
)

@Serializable
internal data class TwoRequired(
    val first: String,
    val second: String,
)

/** Fails with a message that names no path, like a hand-written serializer would. */
internal object Refusing : KSerializer<String> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("Refusing", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String = throw SerializationException("refused\nsecond line")

    override fun serialize(
        encoder: Encoder,
        value: String,
    ): Unit = throw UnsupportedOperationException("decode only")
}

@Serializable
internal data class WithRefusing(
    @Serializable(with = Refusing::class) val value: String,
)

class EvalYamlTest {
    private fun decode(text: String): Decoded<Sample> = EvalYaml.decode("s.yaml", text, serializer<Sample>())

    private fun rejected(text: String): EvalFileException = assertThrows<EvalFileException> { decode(text) }

    @Test
    fun aValidFileDecodes() {
        val decoded = decode("item: {name: a}\nitems:\n  - {name: b, count: 2}\nbyRole: {x: {name: c}}\nkind: WRITE\n")
        assertEquals(
            Sample(
                item = SampleItem("a"),
                items = listOf(SampleItem("b", 2)),
                byRole = mapOf("x" to SampleItem("c")),
                kind = SampleKind.WRITE,
            ),
            decoded.value,
        )
    }

    @Test
    fun aProblemFoundLaterPointsAtItsNode() {
        val decoded = decode("item: {name: a}\nitems:\n  - name: b\n    count: 2\n")
        assertEquals("s.yaml:4:12: items[0].count: too many", decoded.problemAt("$.items[0].count", "too many").message)
        assertEquals("s.yaml:3:5: items[0].other: no", decoded.problemAt("$.items[0].other", "no").message)
    }

    @Test
    fun anUnknownKeyFailsAtTheKeysValue() {
        val error = rejected("item:\n  name: a\n  colour: red\n")
        assertEquals("s.yaml:3:11: item.colour: unknown key 'colour'", error.message)
    }

    @Test
    fun anUnknownKeyAtTheRootFails() {
        val error = rejected("item: {name: a}\nextra: 1\n")
        assertEquals("s.yaml:2:8: extra: unknown key 'extra'", error.message)
    }

    @Test
    fun aMissingKeyFailsAtItsObject() {
        val error = rejected("item: {name: a}\nitems:\n  - {name: b}\n  - {count: 2}\n")
        assertEquals("s.yaml:4:5: items[1]: Field 'name' is required", error.message)
    }

    @Test
    fun aMissingKeyAtTheRootFails() {
        assertEquals("s.yaml:1:1: Field 'item' is required", rejected("kind: READ\n").message)
    }

    @Test
    fun severalMissingKeysAreNamedTogether() {
        val error = assertThrows<EvalFileException> { EvalYaml.decode("s.yaml", "{}\n", serializer<SampleItem>()) }
        assertEquals("s.yaml:1:1: Field 'name' is required", error.message)
        val both = assertThrows<EvalFileException> { EvalYaml.decode("t.yaml", "{}\n", serializer<TwoRequired>()) }
        assertEquals("t.yaml:1:1: Fields [first, second] are required", both.message)
    }

    @Test
    fun aPlainNumberWhereAStringIsExpectedFails() {
        val error = rejected("item: {name: 30000}\n")
        assertEquals("$.item.name", error.path)
        assertEquals(YamlMark(1, 14), error.mark)
        assertEquals("Expected quotation mark '\"', but had '3' instead", error.problem)
    }

    /** kotlinx reads a quoted number as the number; harmless, and pinned so a change is noticed. */
    @Test
    fun aQuotedNumberWhereANumberIsExpectedIsTheNumber() {
        assertEquals(SampleItem("a", 2), decode("item: {name: a, count: '2'}\n").value.item)
    }

    @Test
    fun aStringWhereANumberIsExpectedFails() {
        val error = rejected("item: {name: a, count: two}\n")
        assertEquals("$.item.count", error.path)
        assertEquals(YamlMark(1, 24), error.mark)
    }

    @Test
    fun aNumberOutOfRangeFails() {
        val error = rejected("item: {name: a, count: 3000000000}\n")
        assertEquals("$.item.count", error.path)
        assertEquals("Failed to parse int for input '3000000000'", error.problem)
    }

    @Test
    fun aNullForANonNullKeyFails() {
        val error = rejected("item: ~\n")
        assertEquals("$.item", error.path)
        assertEquals(YamlMark(1, 7), error.mark)
    }

    @Test
    fun aNullForANullableKeyIsNull() {
        assertEquals(null, decode("item: {name: a}\nnote: ~\n").value.note)
    }

    @Test
    fun anUnknownEnumValueFails() {
        val error = rejected("item: {name: a}\nkind: DELETE\n")
        assertEquals("$.kind", error.path)
        assertEquals(YamlMark(2, 7), error.mark)
        assertEquals("dev.phoneagent.eval.task.SampleKind does not contain element with name 'DELETE'", error.problem)
    }

    @Test
    fun enumValuesAreCaseSensitive() {
        assertEquals("$.kind", rejected("item: {name: a}\nkind: write\n").path)
    }

    @Test
    fun aProblemInAMapValueFailsAtItsNode() {
        val error = rejected("item: {name: a}\nbyRole:\n  x: {name: 1}\n")
        assertEquals("$.byRole.x.name", error.path)
        assertEquals(YamlMark(3, 13), error.mark)
    }

    @Test
    fun aWrongShapeFails() {
        val error = rejected("item: [a]\n")
        assertEquals("$.item", error.path)
        assertEquals(YamlMark(1, 7), error.mark)
    }

    @Test
    fun aFailureWithoutAPathIsAtTheRootAndKeepsItsFirstLine() {
        val error =
            assertThrows<EvalFileException> {
                EvalYaml.decode("w.yaml", "\nvalue: x\n", serializer<WithRefusing>())
            }
        assertEquals("w.yaml:2:1: refused", error.message)
    }

    @Test
    fun yamlProblemsComeFirst() {
        assertEquals("s.yaml:2:1: item: duplicate key 'item'", rejected("item: {name: a}\nitem: {name: b}\n").message)
    }
}
