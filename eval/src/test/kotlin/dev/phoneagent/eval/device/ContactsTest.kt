package dev.phoneagent.eval.device

import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.task.ContactStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ContactsTest {
    private val adb = FakeAdb()
    private val contacts = Contacts(adb)

    @Test
    fun `a test contact is a raw contact without account, then its rows, at the one new id`() {
        adb.answer(
            RAW_QUERY,
            out("Row: 0 _id=3, display_name=Ana\n"),
            out("$ANA_ROW\nRow: 1 _id=14, display_name=NULL\n"),
        )
        contacts.insert(ContactStep("测试-李四", email = "lisi@example.com", company = "测试公司"))
        assertEquals(
            listOf(
                RAW_QUERY,
                sh("content", "insert", "--uri", RAW, "--bind", "account_type:n:", "--bind", "account_name:n:"),
                RAW_QUERY,
                dataInsert("14", NAME_ITEM, "测试-李四"),
                dataInsert("14", EMAIL_ITEM, "lisi@example.com"),
                dataInsert("14", ORGANIZATION_ITEM, "测试公司"),
            ),
            adb.lines,
        )
    }

    @Test
    fun `a contact with a name only gets a name row only`() {
        adb.answer(RAW_QUERY, out("No result found.\n"), out("Row: 0 _id=1, display_name=NULL\n"))
        contacts.insert(ContactStep("测试-王五"))
        assertEquals(dataInsert("1", NAME_ITEM, "测试-王五"), adb.lines.last())
        assertEquals(4, adb.lines.size)
    }

    @Test
    fun `an insert that adds no raw contact, or two, fails before writing rows`() {
        adb.answer(RAW_QUERY, ANA_ROW)
        assertThrows<AdbException> { contacts.insert(ContactStep("测试-王五")) }
        val two = FakeAdb()
        two.answer(
            RAW_QUERY,
            out("No result found.\n"),
            out("Row: 0 _id=1, display_name=NULL\nRow: 1 _id=2, display_name=NULL\n"),
        )
        assertThrows<AdbException> { Contacts(two).insert(ContactStep("测试-王五")) }
        assertEquals(3, two.lines.size)
        assertThrows<IllegalArgumentException> { contacts.insert(ContactStep("张三")) }
    }

    @Test
    fun `reading gives the test contacts in full and counts the others`() {
        adb.answer(RAW_QUERY, "$ANA_ROW\nRow: 1 _id=14, display_name=测试-李四\nRow: 2 _id=15, display_name=NULL\n")
        adb.answer(
            dataQuery("14"),
            "Row: 0 mimetype=$NAME_ITEM, data1=测试-李四\nRow: 1 mimetype=$EMAIL_ITEM, data1=lisi@example.com\n",
        )
        assertEquals(ContactsRead(listOf(ContactRow("测试-李四", "lisi@example.com", null)), 2), contacts.read())
        assertEquals(listOf(RAW_QUERY, dataQuery("14")), adb.lines)
    }

    @Test
    fun `a company row is read as the company`() {
        adb.answer(RAW_QUERY, "Row: 0 _id=9, display_name=测试-赵六\n")
        adb.answer(
            dataQuery("9"),
            "Row: 0 mimetype=$ORGANIZATION_ITEM, data1=测试公司\nRow: 1 mimetype=$EMAIL_ITEM, data1=NULL\n",
        )
        assertEquals(ContactsRead(listOf(ContactRow("测试-赵六", null, "测试公司")), 0), contacts.read())
    }

    @Test
    fun `only test contacts are deleted, each by its id`() {
        adb.answer(RAW_QUERY, "$ANA_ROW\nRow: 1 _id=14, display_name=测试-李四\nRow: 2 _id=20, display_name=测试-王五\n")
        contacts.deleteTests()
        assertEquals(
            listOf(
                RAW_QUERY,
                line(ContentDelete(ContentUri.RAW_CONTACTS, listOf(Equals(Column.ID, "14")))),
                line(ContentDelete(ContentUri.RAW_CONTACTS, listOf(Equals(Column.ID, "20")))),
            ),
            adb.lines,
        )
    }

    @Test
    fun `a raw contact without a numeric id is refused`() {
        for (id in listOf("NULL", "1 OR 1=1", "")) {
            val adb = FakeAdb()
            adb.answer(RAW_QUERY, "Row: 0 _id=$id, display_name=测试-李四\n")
            assertThrows<AdbException>(id) { Contacts(adb).deleteTests() }
            assertEquals(listOf(RAW_QUERY), adb.lines, id)
        }
    }
}

internal val RAW_QUERY: String =
    line(
        ContentQuery(
            ContentUri.RAW_CONTACTS,
            listOf(Column.ID, Column.DISPLAY_NAME),
            listOf(Equals(Column.DELETED, "0")),
        ),
    )

internal fun dataQuery(id: String): String =
    line(
        ContentQuery(ContentUri.DATA, listOf(Column.MIMETYPE, Column.DATA1), listOf(Equals(Column.RAW_CONTACT_ID, id))),
    )

internal fun dataInsert(
    id: String,
    item: String,
    value: String,
): String =
    sh(
        "content",
        "insert",
        "--uri",
        DATA,
        "--bind",
        "raw_contact_id:s:$id",
        "--bind",
        "mimetype:s:$item",
        "--bind",
        "data1:s:$value",
    )

private const val ANA_ROW = "Row: 0 _id=3, display_name=Ana"
internal const val NAME_ITEM: String = "vnd.android.cursor.item/name"
private const val EMAIL_ITEM = "vnd.android.cursor.item/email_v2"
private const val ORGANIZATION_ITEM = "vnd.android.cursor.item/organization"
