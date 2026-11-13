package dev.phoneagent.eval.task

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class YamlTreeTest {
    private fun parse(text: String): YamlDocument = YamlTree.parse("t.yaml", text)

    private fun rejected(text: String): EvalFileException = assertThrows<EvalFileException> { parse(text) }

    @Test
    fun scalarsFollowTheCoreSchema() {
        val document =
            parse(
                """
                plain: hello world
                quoted: '30000'
                doubleQuoted: "true"
                number: 30000
                signed: -3
                plus: +5
                yes: no
                on: off
                upper: TRUE
                lower: false
                tilde: ~
                empty:
                null: null
                """.trimIndent(),
            )
        val expected =
            JsonObject(
                mapOf(
                    "plain" to JsonPrimitive("hello world"),
                    "quoted" to JsonPrimitive("30000"),
                    "doubleQuoted" to JsonPrimitive("true"),
                    "number" to JsonPrimitive(30000),
                    "signed" to JsonPrimitive(-3),
                    "plus" to JsonPrimitive(5),
                    "yes" to JsonPrimitive("no"),
                    "on" to JsonPrimitive("off"),
                    "upper" to JsonPrimitive(true),
                    "lower" to JsonPrimitive(false),
                    "tilde" to JsonNull,
                    "empty" to JsonNull,
                    "null" to JsonNull,
                ),
            )
        assertEquals(expected, document.json)
    }

    @Test
    fun aQuotedScalarStaysAStringWhateverItLooksLike() {
        val document = parse("a: '~'\nb: \"0x1F\"\nc: '1.5'\n")
        assertEquals(
            JsonObject(mapOf("a" to JsonPrimitive("~"), "b" to JsonPrimitive("0x1F"), "c" to JsonPrimitive("1.5"))),
            document.json,
        )
    }

    @Test
    fun aQuotedNumberAndAPlainOneDifferInTheJson() {
        val document = parse("a: '1'\nb: 1\n")
        assertEquals("""{"a":"1","b":1}""", document.json.toString())
    }

    @Test
    fun aLargeDecimalIntegerIsKeptExactly() {
        assertEquals(
            """{"a":123456789012345678901234567890}""",
            parse("a: 123456789012345678901234567890\n").json.toString(),
        )
    }

    @Test
    fun sequencesAndMappingsNest() {
        val document = parse("setup:\n  - home: {}\n  - setting: {ns: system, key: k}\ntags: []\n")
        val expected =
            JsonObject(
                mapOf(
                    "setup" to
                        JsonArray(
                            listOf(
                                JsonObject(mapOf("home" to JsonObject(emptyMap()))),
                                JsonObject(
                                    mapOf(
                                        "setting" to
                                            JsonObject(
                                                mapOf(
                                                    "ns" to JsonPrimitive("system"),
                                                    "key" to JsonPrimitive("k"),
                                                ),
                                            ),
                                    ),
                                ),
                            ),
                        ),
                    "tags" to JsonArray(emptyList()),
                ),
            )
        assertEquals(expected, document.json)
    }

    @Test
    fun keysKeepTheirOrder() {
        assertEquals(listOf("z", "a", "m"), (parse("z: 1\na: 2\nm: 3\n").json as JsonObject).keys.toList())
    }

    @Test
    fun everyNodeHasItsMarkUnderItsPath() {
        val document = parse("id: x\nsetup:\n  - home: {}\n  - setting:\n      key: k\n")
        assertEquals(YamlMark(1, 1), document.markOf("$"))
        assertEquals(YamlMark(1, 5), document.markOf("$.id"))
        assertEquals(YamlMark(3, 3), document.markOf("$.setup"))
        assertEquals(YamlMark(3, 5), document.markOf("$.setup[0]"))
        assertEquals(YamlMark(3, 11), document.markOf("$.setup[0].home"))
        assertEquals(YamlMark(5, 7), document.markOf("$.setup[1].setting"))
        assertEquals(YamlMark(5, 12), document.markOf("$.setup[1].setting.key"))
    }

    @Test
    fun aPathNotInTheDocumentGetsItsNearestAncestor() {
        val document = parse("id: x\nsetup:\n  - setting: {ns: system}\n")
        assertEquals(YamlMark(3, 14), document.markOf("$.setup[0].setting.value"))
        assertEquals(YamlMark(3, 14), document.markOf("$.setup[0].setting.value.deeper[3]"))
        assertEquals(YamlMark(3, 3), document.markOf("$.setup[7]"))
        assertEquals(YamlMark(1, 1), document.markOf("$.limits"))
    }

    @Test
    fun aPathNotUnderTheRootGetsTheRoot() {
        val document = parse("\n\nid: x\n")
        assertEquals(YamlMark(3, 1), document.markOf("id"))
        assertEquals(YamlMark(3, 1), document.markOf("x.id"))
        assertEquals(YamlMark(3, 1), document.markOf(""))
    }

    @Test
    fun anExplicitTagOnAScalarFails() {
        val error = rejected("a: x\nb: !!str 1\n")
        assertEquals("t.yaml:2:4: b: explicit tags (tag:yaml.org,2002:str) are not allowed", error.message)
    }

    @Test
    fun anExplicitTagOnACollectionFails() {
        val error = rejected("a: !!seq [1]\n")
        assertEquals("explicit tags (tag:yaml.org,2002:seq) are not allowed", error.problem)
        assertEquals(YamlMark(1, 4), error.mark)
    }

    @Test
    fun aLocalTagFails() {
        assertEquals("explicit tags (!setting) are not allowed", rejected("a: !setting {}\n").problem)
    }

    @Test
    fun anAnchorFailsEvenWithoutAnAlias() {
        val error = rejected("a: &x foo\n")
        assertEquals("t.yaml:1:4: a: anchors and aliases are not allowed", error.message)
    }

    @Test
    fun anAliasOfAScalarFailsAtItsAnchor() {
        val error = rejected("a: &x foo\nb: *x\n")
        assertEquals("$.a", error.path)
        assertEquals("anchors and aliases are not allowed", error.problem)
    }

    @Test
    fun anAliasOfACollectionFailsWhileComposing() {
        val error = rejected("a: &x [1]\nb: *x\n")
        assertNull(error.mark)
        assertNull(error.path)
        assertTrue("aliases" in error.problem, error.problem)
    }

    @Test
    fun aDuplicateKeyFailsAtItsSecondUse() {
        val error = rejected("a: 1\nb: 2\na: 3\n")
        assertEquals("t.yaml:3:1: a: duplicate key 'a'", error.message)
    }

    @Test
    fun aDuplicateKeyInANestedFlowMappingFails() {
        val error = rejected("setup:\n  - setting: {key: a, key: b}\n")
        assertEquals("$.setup[0].setting.key", error.path)
        assertEquals(YamlMark(2, 23), error.mark)
    }

    @Test
    fun aQuotedKeyFails() {
        val error = rejected("a: 1\n'b': 2\n")
        assertEquals("t.yaml:2:1: keys must be plain names", error.message)
    }

    @Test
    fun aCollectionAsKeyFails() {
        val error = rejected("? [a]\n: 1\n")
        assertNull(error.mark)
        assertTrue("Non scalar key" in error.problem, error.problem)
    }

    @Test
    fun aTaggedKeyFails() {
        assertEquals("keys must be plain names", rejected("!!str a: 1\n").problem)
    }

    @Test
    fun anAnchoredKeyFails() {
        assertEquals("keys must be plain names", rejected("&k a: 1\n").problem)
    }

    @Test
    fun aKeyThatIsNotANameFails() {
        val error = rejected("outer:\n  a-b: 1\n")
        assertEquals("t.yaml:2:3: outer: key 'a-b' is not a name ([A-Za-z][A-Za-z0-9]*)", error.message)
        assertEquals("key '1' is not a name ([A-Za-z][A-Za-z0-9]*)", rejected("1: x\n").problem)
        assertEquals("key 'a_b' is not a name ([A-Za-z][A-Za-z0-9]*)", rejected("a_b: x\n").problem)
    }

    @Test
    fun aNonDecimalIntegerFails() {
        assertEquals("t.yaml:1:4: a: integers must be decimal: 0x1F", rejected("a: 0x1F\n").message)
        assertEquals("integers must be decimal: 0o17", rejected("a: 0o17\n").problem)
    }

    @Test
    fun aFloatingPointNumberFails() {
        assertEquals("t.yaml:1:4: a: float values are not used in eval files: 1.5", rejected("a: 1.5\n").message)
        assertEquals("float values are not used in eval files: .inf", rejected("a: .inf\n").problem)
        assertEquals("float values are not used in eval files: 1e3", rejected("a: 1e3\n").problem)
    }

    @Test
    fun aSyntaxErrorHasTheParsersPositionAndContext() {
        val error = rejected("a: [1, 2\n")
        assertEquals(YamlMark(2, 1), error.mark)
        assertEquals("while parsing a flow sequence, expected ',' or ']', but got <stream end>", error.problem)
    }

    @Test
    fun anErrorWithoutContextHasJustTheProblem() {
        val error = rejected("a: 1\nb: *x\n")
        assertEquals("t.yaml:2:4: found undefined alias x", error.message)
    }

    @Test
    fun aTabIndentFails() {
        val error = rejected("a: b\n\tc: d\n")
        assertEquals(YamlMark(2, 1), error.mark)
    }

    @Test
    fun aSecondDocumentFails() {
        val error = rejected("a: 1\n---\nb: 2\n")
        assertEquals("t.yaml:2:1: expected a single document in the stream, but found another document", error.message)
    }

    @Test
    fun anEmptyFileFails() {
        assertEquals("t.yaml: the file has no document", rejected("").message)
        assertEquals("t.yaml: the file has no document", rejected("# only a comment\n").message)
    }

    @Test
    fun aFileOverTheSizeLimitFails() {
        val error = rejected("a: " + "x".repeat(YamlTree.MAX_CODE_POINTS) + "\n")
        assertNull(error.mark)
        assertTrue("${YamlTree.MAX_CODE_POINTS}" in error.problem, error.problem)
    }

    @Test
    fun aFileJustUnderTheSizeLimitParses() {
        val value = "x".repeat(YamlTree.MAX_CODE_POINTS - "a: \n".length)
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(value))), parse("a: $value\n").json)
    }

    @Test
    fun aScalarDocumentIsAllowedByTheTree() {
        assertEquals(JsonPrimitive("just text"), parse("just text\n").json)
    }

    @Test
    fun theMessageLeavesOutWhatIsUnknown() {
        assertEquals("f: p", EvalFileException("f", null, null, "p").message)
        assertEquals("f:1:2: p", EvalFileException("f", YamlMark(1, 2), "$", "p").message)
        assertEquals("f: a[0]: p", EvalFileException("f", null, "$.a[0]", "p").message)
        assertEquals("f:3:4: a.b: p", EvalFileException("f", YamlMark(3, 4), "$.a.b", "p").message)
    }
}
