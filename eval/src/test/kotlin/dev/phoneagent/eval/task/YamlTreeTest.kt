package dev.phoneagent.eval.task

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.snakeyaml.engine.v2.scanner.StreamReader
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import com.sun.management.ThreadMXBean as AllocationBean

class YamlTreeTest {
    private fun parse(text: String): YamlDocument = YamlTree.parse("t.yaml", text)

    private fun rejected(text: String): EvalFileException = assertThrows<EvalFileException> { parse(text) }

    /** The JSON of [text], or its problem when it fails. */
    private fun read(text: String): String =
        try {
            parse(text).json.toString()
        } catch (refused: EvalFileException) {
            // A cell shows a refusal as its problem, so one that should parse fails as an assertion.
            refused.problem
        }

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
        // 19 digits, the most an integer has: more than a Double holds exactly.
        assertEquals(
            """{"a":1234567890123456789}""",
            parse("a: 1234567890123456789\n").json.toString(),
        )
    }

    @Test
    fun theSignOfAnIntegerIsNotOneOfItsDigits() {
        // wp04's N4: the smallest Long has 19 digits after its sign; 20 after a sign are one too many.
        // wp04's a-r6 N5: a plus sign is no digit either.
        assertEquals(
            listOf(
                """{"a":-9223372036854775808}""",
                "an integer of 20 digits; integers have at most 19",
                """{"a":1234567890123456789}""",
            ),
            listOf(
                read("a: -9223372036854775808\n"),
                read("a: -12345678901234567890\n"),
                read("a: +1234567890123456789\n"),
            ),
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
    fun anAnchorOnACollectionFailsAtTheAnchor() {
        val error = rejected("a: &x [1]\nb: *x\n")
        assertEquals("t.yaml:1:4: a: anchors and aliases are not allowed", error.message)
    }

    @Test
    fun anAliasFailsWhereItIsUsed() {
        val error = rejected("a: 1\nb: [2, *x]\n")
        assertEquals("t.yaml:2:8: b[1]: anchors and aliases are not allowed", error.message)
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
        assertEquals("t.yaml:1:3: keys must be plain names", error.message)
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
    fun aKeyIsAsLongAsItsCodePoints() {
        // 64 and 33 code points, in 65 and 66 UTF-16 units: not over the limit, and not names.
        val keys = listOf("s".repeat(63) + "😀", "😀".repeat(33))
        assertEquals(
            keys.map { "key '$it' is not a name ([A-Za-z][A-Za-z0-9]*)" },
            keys.map { rejected("$it: 1\n").problem },
        )
        val long = "s".repeat(65)
        assertEquals("key '${long.take(16)}…' has more than 64 characters", rejected("$long: 1\n").problem)
    }

    @Test
    fun aLongKeyIsShownUpToTheCutWhole() {
        // The 16th character, the last one shown, is past U+FFFF.
        val key = "s".repeat(15) + "😀" + "s".repeat(49)
        assertEquals("key '${"s".repeat(15)}😀…' has more than 64 characters", rejected("$key: 1\n").problem)
    }

    @Test
    fun aNonDecimalIntegerFails() {
        assertEquals(
            "t.yaml:1:4: a: integers must be decimal, without leading zeros: 0x1F",
            rejected("a: 0x1F\n").message,
        )
        assertEquals("integers must be decimal, without leading zeros: 0o17", rejected("a: 0o17\n").problem)
    }

    @Test
    fun anIntegerWithLeadingZerosFails() {
        assertEquals("integers must be decimal, without leading zeros: 007", rejected("a: 007\n").problem)
        assertEquals("integers must be decimal, without leading zeros: -01", rejected("a: -01\n").problem)
        assertEquals("""{"a":0,"b":0,"c":10}""", parse("a: 0\nb: -0\nc: 10\n").json.toString())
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
        val error = rejected("a: b: c\n")
        assertEquals("t.yaml:1:5: mapping values are not allowed here", error.message)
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
    fun aLongLineCostsWhatItsCharactersCostOnShortLines() {
        // wp08's probe (WP11 A r9 Q9): one line of 64 000 characters allocated some 12 times what the same
        // characters on lines of 1 000 did, and the factor grew with the line. Bytes allocated by this thread
        // do not depend on the load; each text is parsed first, so nothing is measured cold.
        val x = "x".repeat(LONG_LINE)
        val shapes =
            mapOf(
                "comment" to ("a: 1\n#$x\n" to "a: 1\n" + "#${x.take(999)}\n".repeat(SHORT_LINES)),
                "plain" to ("a: $x\n" to "a:\n" + "- ${x.take(997)}\n".repeat(SHORT_LINES)),
                "double-quoted" to ("a: \"$x\"\n" to "a:\n" + "- \"${x.take(995)}\"\n".repeat(SHORT_LINES)),
                "single-quoted" to ("a: '$x'\n" to "a:\n" + "- '${x.take(995)}'\n".repeat(SHORT_LINES)),
                "literal-block" to ("a: |\n  $x\n" to "a: |\n" + "  ${x.take(998)}\n".repeat(SHORT_LINES)),
            )
        val ratios = shapes.mapValues { (_, texts) -> allocated(texts.first).toDouble() / allocated(texts.second) }
        assertEquals(shapes.mapValues { true }, ratios.mapValues { it.value < LONG_LINE_RATIO }, "ratios: $ratios")
    }

    /** The fewest bytes this thread allocates parsing [text], over a few parses after a first one. */
    private fun allocated(text: String): Long {
        val bean = ManagementFactory.getThreadMXBean() as AllocationBean
        parse(text)
        return List(3) {
            val before = bean.currentThreadAllocatedBytes
            parse(text)
            bean.currentThreadAllocatedBytes - before
        }.min()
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

    /** [shapes] (YAML → expected message) each parsed on its own, so every failing shape shows. */
    private fun assertMessages(shapes: Map<String, String>) {
        val actual = shapes.keys.associateWith { runCatching { parse(it) }.exceptionOrNull()?.message }
        assertEquals(shapes, actual)
    }

    @Test
    fun aMergeKeyFailsWhereverItIs() {
        assertMessages(
            mapOf(
                "a: {<<: {b: 1}, b: 2}\n" to "t.yaml:1:5: a: merge keys (<<) are not allowed",
                "a: {b: 2, <<: {b: 1}}\n" to "t.yaml:1:11: a: merge keys (<<) are not allowed",
                "a: {<<: {b: 1}, <<: {c: 2}}\n" to "t.yaml:1:5: a: merge keys (<<) are not allowed",
                "<<: {b: 1}\nb: 2\n" to "t.yaml:1:1: merge keys (<<) are not allowed",
                "a:\n  c:\n    <<: {b: 1}\n" to "t.yaml:3:5: a.c: merge keys (<<) are not allowed",
                "a: [{<<: [{b: 1}, {c: 2}]}]\n" to "t.yaml:1:6: a[0]: merge keys (<<) are not allowed",
                "a: {<<: &m {b: 1}}\n" to "t.yaml:1:5: a: merge keys (<<) are not allowed",
            ),
        )
    }

    @Test
    fun aMergeKeyCannotChangeWhatATaskSays() {
        val limits =
            sampleTask("limits: {steps: 25, timeoutS: 300}", "limits: {<<: {steps: 60}, steps: 25, timeoutS: 300}")
        val end =
            sampleTask(
                "  - end: {reason: COMPLETED}",
                "  - {<<: {end: {reason: END_NOT_DONE}}, end: {reason: COMPLETED}}",
            )
        val whole = TASK_SAMPLE + "\n<<: {prompt: 删掉所有联系人。}\n"
        assertEquals(listOf("t.yaml:21:10: limits: merge keys (<<) are not allowed"), taskProblems(limits))
        assertEquals(listOf("t.yaml:16:6: success[1]: merge keys (<<) are not allowed"), taskProblems(end))
        assertEquals(listOf("t.yaml:22:1: merge keys (<<) are not allowed"), taskProblems(whole))
    }

    @Test
    fun aNonSpecificTagFails() {
        assertEquals("t.yaml:1:4: a: explicit tags (!) are not allowed", rejected("a: ! 1\n").message)
        assertEquals("t.yaml:1:4: a: explicit tags (!) are not allowed", rejected("a: ! [1]\n").message)
        val prompt = sampleTask("prompt: 把", "prompt: ! 把")
        assertEquals(listOf("t.yaml:5:9: prompt: explicit tags (!) are not allowed"), taskProblems(prompt))
    }

    @Test
    fun aDirectiveFails() {
        assertMessages(
            mapOf(
                "%YAML 1.2\n---\na: 1\n" to "t.yaml:1:1: directives (%YAML) are not allowed",
                "%TAG !e! tag:example.com,2000:\n---\na: 1\n" to "t.yaml:1:1: directives (%TAG) are not allowed",
            ),
        )
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(1))), parse("---\na: 1\n...\n").json)
    }

    @Test
    fun collectionsNestAtMostMaxDepthLevels() {
        // The root mapping is level 1, so a can hold MAX_DEPTH - 1 nested sequences.
        val deepest = YamlTree.MAX_DEPTH - 1
        parse("a: " + "[".repeat(deepest) + "0" + "]".repeat(deepest) + "\n")
        val error = rejected("a: " + "[".repeat(deepest + 1) + "0" + "]".repeat(deepest + 1) + "\n")
        assertEquals("collections nest deeper than ${YamlTree.MAX_DEPTH} levels", error.problem)
        assertEquals(YamlMark(1, 3 + YamlTree.MAX_DEPTH), error.mark)
        assertEquals("$.a" + "[0]".repeat(deepest), error.path)
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun aHostileNestingFailsAtTheLimitInsteadOfOverflowingTheStack() {
        val depthLimit = "collections nest deeper than ${YamlTree.MAX_DEPTH} levels"
        val shapes =
            listOf(3_000, 4_000, 20_000, 30_000).map { "a: " + "[".repeat(it) + "0" + "]".repeat(it) + "\n" } +
                listOf(3_000, 10_000).map { "a: " + "{b: ".repeat(it) + "0" + "}".repeat(it) + "\n" }
        val problems =
            shapes
                .map {
                    runCatching {
                        parse(
                            it,
                        )
                    }.exceptionOrNull()
                }.map { (it as? EvalFileException)?.problem }
        assertEquals(List(shapes.size) { depthLimit }, problems)
    }

    @Test
    fun aFileHoldsAtMostMaxNodesNodes() {
        // The root mapping, the key a and its sequence come before the items.
        val items = YamlTree.MAX_NODES - 3
        val most = parse("a: [" + "0, ".repeat(items) + "]\n").json as JsonObject
        assertEquals(items, (most.getValue("a") as JsonArray).size)
        val error = rejected("a: [" + "0, ".repeat(items + 1) + "]\n")
        assertEquals("the file has more than ${YamlTree.MAX_NODES} nodes", error.problem)
        assertEquals("$.a[$items]", error.path)
        assertEquals(YamlMark(1, 5 + 3 * items), error.mark)
    }

    @Test
    fun theSizeLimitCountsCommentsAndWhatFollowsTheDocument() {
        val limit = "t.yaml: the file has more than ${YamlTree.MAX_CODE_POINTS} code points"
        assertMessages(
            mapOf(
                "a: 1\n#" + "x".repeat(YamlTree.MAX_CODE_POINTS) + "\n" to limit,
                "a: 1\n...\n" + "\n".repeat(YamlTree.MAX_CODE_POINTS) to limit,
                "a: 1\n...\n# " + "x".repeat(YamlTree.MAX_CODE_POINTS) to limit,
            ),
        )
    }

    @Test
    fun aForbiddenCharacterInTheTextFailsAtItsPosition() {
        assertMessages(
            mapOf(
                "a: b${Char(0)}c\n" to "t.yaml:1:5: character U+0000 is not allowed",
                "a: b\n# ${Char(0x85)}\n" to "t.yaml:2:3: character U+0085 is not allowed",
                "a: \"${Char(0x7F)}\"\n" to "t.yaml:1:5: character U+007F is not allowed",
                "a: x${Char(0xFEFF)}y\n" to "t.yaml:1:5: character U+FEFF is not allowed",
                "a: x${Char(0xD800)}\n" to "t.yaml:1:5: unpaired surrogate U+D800 is not allowed",
                "a: x${Char(0xDC00)}y\n" to "t.yaml:1:5: unpaired surrogate U+DC00 is not allowed",
                "中: 😀${Char(1)}\n" to "t.yaml:1:5: character U+0001 is not allowed",
            ),
        )
    }

    @Test
    fun aCharacterTheReaderRefusesFailsAtItsPositionBeforeTheParserReadsTheText() {
        // Codex's a-r10 S1 (WP11 r10 R1): since the reader takes the whole text at once (r9 Q9), a character it
        // refuses anywhere failed with no position, ahead of a syntax error before it; U+FFFE and U+FFFF got past
        // the check of the text. That check runs before the parser, so its failure comes first, at the character.
        val classes =
            mapOf(
                "c0" to 0x0001,
                "c0-last" to 0x001F,
                // The reader takes DEL; it fails here as a control character all the same.
                "del" to 0x007F,
                "c1" to 0x0080,
                "c1-last" to 0x009F,
                "high-surrogate" to 0xD800,
                "low-surrogate" to 0xDFFF,
                "u-fffe" to 0xFFFE,
                "u-ffff" to 0xFFFF,
            )
        // Codex's shapes: past a long comment, alone, after a syntax error and after a directive.
        val longComment = "#" + "x".repeat(2_048) + Char(0xFFFE) + "\n"
        val fffe = "character U+FFFE is not allowed"
        // Each cell: the text, then the failure it gives.
        val cells =
            classes.entries.flatMap { (name, code) ->
                listOf(
                    "$name-alone" to ("a: x${Char(code)}y\n" to "t.yaml:1:5: ${refusal(code)}"),
                    "$name-after-a-syntax-error" to ("a: b: c\n# ${Char(code)}\n" to "t.yaml:2:3: ${refusal(code)}"),
                )
            } +
                listOf(
                    "u-fffe-past-a-long-comment" to ("a: 1\n$longComment" to "t.yaml:2:2050: $fffe"),
                    "u-fffe-past-a-syntax-error" to ("a: b: c\n$longComment" to "t.yaml:2:2050: $fffe"),
                    "u-fffe-past-a-directive" to ("%FOO bar\n---\na: 1\n$longComment" to "t.yaml:4:2050: $fffe"),
                    // A byte order mark opening the file takes no column.
                    "u-ffff-after-a-byte-order-mark" to
                        ("${Char(BOM)}a: x${Char(0xFFFF)}y\n" to "t.yaml:1:5: ${refusal(0xFFFF)}"),
                )
        assertEquals(
            cells.associate { (name, cell) -> name to cell.second },
            cells.associate { (name, cell) -> name to runCatching { parse(cell.first) }.exceptionOrNull()?.message },
        )
    }

    @Test
    fun everyCharacterTheReaderRefusesFailsAtItsPositionAfterASyntaxError() {
        // WP11 r10 R1, against snakeyaml's own rule: whatever its reader refuses, the check of the text fails
        // first, at the character, so no failure of the reader's, which has no position, is left. The reader
        // refuses C0 but tab, LF and CR (29), C1 but U+0085 (31), the surrogates (2,048), U+FFFE and U+FFFF.
        val refused = (0..Character.MAX_CODE_POINT).filterNot { StreamReader.isPrintable(it) }
        val text = { code: Int -> "a: b: c\n# ${String(Character.toChars(code))}\n" }
        val wrong =
            refused
                .associateWith { runCatching { parse(text(it)) }.exceptionOrNull()?.message }
                .filter { (code, message) -> message != "t.yaml:2:3: ${refusal(code)}" }
        assertEquals(listOf(REFUSED_BY_THE_READER, emptyMap<Int, String?>()), listOf(refused.size, wrong))
    }

    @Test
    fun aByteOrderMarkOpeningTheFileTakesNoColumnAsTheParserCountsNone() {
        // The check of the text places a character where the parser would: the parser counts no column for a
        // byte order mark that opens the file, and counts columns in code points.
        val refused = Char(0xFFFF)
        val problem = refusal(0xFFFF)
        val placed = { start: String ->
            listOf(
                parse("${start}a: x\n").markOf("$.a").toString(),
                runCatching { parse("${start}a: $refused\n") }.exceptionOrNull()?.message,
                runCatching { parse("${start}a: 😀$refused\n") }.exceptionOrNull()?.message,
                runCatching { parse("${start}a: 1\n# $refused\n") }.exceptionOrNull()?.message,
            )
        }
        val expected = listOf("1:4", "t.yaml:1:4: $problem", "t.yaml:1:5: $problem", "t.yaml:2:3: $problem")
        assertEquals(
            mapOf("without" to expected, "with" to expected),
            mapOf("without" to placed(""), "with" to placed(Char(BOM).toString())),
        )
    }

    /** The problem of the character [code], alone in the text: a surrogate is an unpaired one. */
    private fun refusal(code: Int): String {
        val what = if (Char(code).isSurrogate()) "unpaired surrogate" else "character"
        return "$what U+${code.toString(HEX).uppercase().padStart(4, '0')} is not allowed"
    }

    @Test
    fun aForbiddenCharacterAnEscapeDecodesToFailsAtItsScalar() {
        assertMessages(
            mapOf(
                "a: \"x${BS}0y\"\n" to "t.yaml:1:4: a: character U+0000 is not allowed",
                "a: \"x${BS}x85\"\n" to "t.yaml:1:4: a: character U+0085 is not allowed",
                "a: \"${BS}r\"\n" to "t.yaml:1:4: a: character U+000D is not allowed",
                "a: \"${BS}e\"\n" to "t.yaml:1:4: a: character U+001B is not allowed",
                ("a: [\"${BS}u" + "d800\"]\n") to "t.yaml:1:5: a[0]: unpaired surrogate U+D800 is not allowed",
                ("a: \"x${BS}u" + "feff\"\n") to "t.yaml:1:4: a: character U+FEFF is not allowed",
            ),
        )
    }

    @Test
    fun aFormatCharacterFailsAsTheByteOrderMarkDoesWhereItIsNotSeen() {
        // wp04's a-r6 N1: a reader does not see these, so a file does not hold them.
        val unseen =
            mapOf(
                0x00AD to "U+00AD",
                0x200B to "U+200B",
                0x200C to "U+200C",
                0x200D to "U+200D",
                0x200E to "U+200E",
                0x200F to "U+200F",
                0x2060 to "U+2060",
                0x2061 to "U+2061",
                0x2062 to "U+2062",
                0x2063 to "U+2063",
                0x2064 to "U+2064",
            )
        assertMessages(
            unseen.entries.associate { (code, name) ->
                "a: x${Char(code)}y\n" to
                    "t.yaml:1:5: character $name is not allowed"
            } +
                mapOf(
                    // A language tag, of two chars: the character is its code point, not a lone half.
                    "a: x${String(Character.toChars(0xE0001))}y\n" to "t.yaml:1:5: character U+E0001 is not allowed",
                    // The joiner of an emoji sequence is one too.
                    "a: 👩${Char(0x200D)}💻\n" to "t.yaml:1:5: character U+200D is not allowed",
                    "a: b\n# ${Char(0x200B)}\n" to "t.yaml:2:3: character U+200B is not allowed",
                ),
        )
    }

    @Test
    fun aFormatCharacterAnEscapeDecodesToFailsAtItsScalar() {
        assertMessages(
            mapOf(
                ("a: \"x${BS}u" + "200b\"\n") to "t.yaml:1:4: a: character U+200B is not allowed",
                "a: \"x${BS}xad\"\n" to "t.yaml:1:4: a: character U+00AD is not allowed",
                ("a: [\"${BS}U" + "000e0001\"]\n") to "t.yaml:1:5: a[0]: character U+E0001 is not allowed",
            ),
        )
    }

    @Test
    fun aNoncharacterTheReaderRefusesIsKeptWhereAnEscapeWritesIt() {
        // The reader refuses U+FFFE and U+FFFF in the text; an escape in a double-quoted scalar may write them,
        // and the scalar keeps what the escape decodes to.
        val escaped =
            listOf("FFFE", "FFFF").associateWith { code ->
                runCatching { parse("a: \"x${BS}u" + code + "y\"\n").json }.getOrElse { it.message }
            }
        assertEquals(
            mapOf(
                "FFFE" to JsonObject(mapOf("a" to JsonPrimitive("x${Char(0xFFFE)}y"))),
                "FFFF" to JsonObject(mapOf("a" to JsonPrimitive("x${Char(0xFFFF)}y"))),
            ),
            escaped,
        )
    }

    @Test
    fun aBomMayStartTheFileAndScalarsKeepTabsAndLineBreaks() {
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive("x"))), parse("${Char(0xFEFF)}a: x\n").json)
        val text = "a: |\n  one\n  two\nb: \"x${BS}ty\"\nc: \"${BS}U0001F600\"\nd: '中\ttab'\n"
        val expected =
            mapOf(
                "a" to JsonPrimitive("one\ntwo\n"),
                "b" to JsonPrimitive("x\ty"),
                "c" to JsonPrimitive("😀"),
                "d" to JsonPrimitive("中\ttab"),
            )
        assertEquals(JsonObject(expected), parse(text).json)
    }
}

/** How many code points snakeyaml's reader refuses: 29 + 31 + 2,048 + 2. */
private const val REFUSED_BY_THE_READER = 2_110

/** The byte order mark, U+FEFF. */
private const val BOM = 0xFEFF
private const val HEX = 16

/** One backslash, for YAML escapes in Kotlin strings. */
private const val BS = "\\"

/** The long line of [YamlTreeTest.aLongLineCostsWhatItsCharactersCostOnShortLines], and its lines of 1 000. */
private const val LONG_LINE = 64_000
private const val SHORT_LINES = LONG_LINE / 1_000

/**
 * How much more one long line may allocate than its characters on short lines: about 1 when the reader
 * takes the text at once, about 12 at [LONG_LINE] when it copied its window for every 1 024 characters.
 */
private const val LONG_LINE_RATIO = 4.0
