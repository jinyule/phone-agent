package dev.phoneagent.eval.device

import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.task.ContactStep
import dev.phoneagent.eval.task.TEST_PREFIX
import dev.phoneagent.eval.task.isContactName

/**
 * The device's contacts as the harness touches them (design §5.5), through the contacts provider:
 * test contacts (names starting with [TEST_PREFIX]) in full, the others only counted, by raw
 * contact. A raw contact marked deleted is gone.
 */
internal class Contacts(
    private val adb: Adb,
) {
    /** The test contacts, in raw contact order, and how many other contacts there are. */
    fun read(): ContactsRead {
        val (tests, others) = raw().partition { isTest(it) }
        return ContactsRead(tests.map(::row), others.size)
    }

    /**
     * Inserts [step]'s contact on the device alone (no account): a raw contact, then its name, email
     * and company rows. The new raw contact is the one id the provider did not list before.
     */
    fun insert(step: ContactStep) {
        require(isContactName(step.name)) { "'${step.name}' is not a test contact" }
        val before = raw().map { it.id }.toSet()
        adb.ok(
            ContentInsert(
                ContentUri.RAW_CONTACTS,
                listOf(Binding(Column.ACCOUNT_TYPE, null), Binding(Column.ACCOUNT_NAME, null)),
            ),
        )
        val added = raw().map { it.id }.filterNot { it in before }
        val id =
            added.singleOrNull() ?: throw AdbException("inserting ${step.name} added ${added.size} raw contacts, not 1")
        data(id, NAME_ITEM, step.name)
        step.email?.let { data(id, EMAIL_ITEM, it) }
        step.company?.let { data(id, ORGANIZATION_ITEM, it) }
    }

    /** Deletes every test contact, each by its raw contact id; no other contact is named. */
    fun deleteTests() {
        for (contact in raw().filter(::isTest)) {
            adb.ok(ContentDelete(ContentUri.RAW_CONTACTS, listOf(Equals(Column.ID, contact.id))))
        }
    }

    private fun raw(): List<RawContact> =
        contentRows(adb.text(ContentQuery(ContentUri.RAW_CONTACTS, RAW_COLUMNS, NOT_DELETED)), RAW_COLUMNS).map {
            val id = it[Column.ID]
            if (id == null || !ROW_ID.matches(id)) throw AdbException("a raw contact has the id '$id'")
            RawContact(id, it[Column.DISPLAY_NAME])
        }

    private fun row(contact: RawContact): ContactRow {
        val data =
            contentRows(
                adb.text(
                    ContentQuery(ContentUri.DATA, DATA_COLUMNS, listOf(Equals(Column.RAW_CONTACT_ID, contact.id))),
                ),
                DATA_COLUMNS,
            )

        fun first(item: String): String? = data.firstOrNull { it[Column.MIMETYPE] == item }?.let { it[Column.DATA1] }
        return ContactRow(requireNotNull(contact.name), first(EMAIL_ITEM), first(ORGANIZATION_ITEM))
    }

    private fun data(
        id: String,
        item: String,
        value: String,
    ) {
        val bindings =
            listOf(Binding(Column.RAW_CONTACT_ID, id), Binding(Column.MIMETYPE, item), Binding(Column.DATA1, value))
        adb.ok(ContentInsert(ContentUri.DATA, bindings))
    }
}

/** The test contacts on the device, and how many other contacts there are. */
internal data class ContactsRead(
    val tests: List<ContactRow>,
    val others: Int,
)

private class RawContact(
    val id: String,
    val name: String?,
)

private fun isTest(contact: RawContact): Boolean = contact.name?.startsWith(TEST_PREFIX) == true

private val RAW_COLUMNS = listOf(Column.ID, Column.DISPLAY_NAME)
private val DATA_COLUMNS = listOf(Column.MIMETYPE, Column.DATA1)
private val NOT_DELETED = listOf(Equals(Column.DELETED, "0"))
private val ROW_ID = Regex("[0-9]{1,19}")
private const val NAME_ITEM = "vnd.android.cursor.item/name"
private const val EMAIL_ITEM = "vnd.android.cursor.item/email_v2"
private const val ORGANIZATION_ITEM = "vnd.android.cursor.item/organization"
