package dev.phoneagent.eval.device

/** The content URIs the harness may query, insert into or delete from (design §4.3). */
internal enum class ContentUri(
    val text: String,
) {
    /** One row per raw contact; `display_name` is computed from its name row. */
    RAW_CONTACTS("content://com.android.contacts/raw_contacts"),

    /** The name, email and organization rows of raw contacts. */
    DATA("content://com.android.contacts/data"),

    /** The files of the shared storage the media store knows. */
    FILES("content://media/external/file"),
}

/** The columns commands may name, in projections, bindings and conditions. */
internal enum class Column(
    val text: String,
) {
    ID("_id"),
    DISPLAY_NAME("display_name"),
    DELETED("deleted"),
    ACCOUNT_TYPE("account_type"),
    ACCOUNT_NAME("account_name"),
    RAW_CONTACT_ID("raw_contact_id"),
    MIMETYPE("mimetype"),
    DATA1("data1"),
    PATH("_data"),
    IS_PENDING("is_pending"),
}

/** The condition [column] = [value]; a command's conditions all hold together. */
internal data class Equals(
    val column: Column,
    val value: String,
)

/** A value for [Column] in `content insert --bind`, as `<column>:<type>:<value>`. */
internal data class Binding(
    val column: Column,
    val value: String?,
) {
    /** How `--bind` writes it: type `s` for text, `n` for null. */
    val text: String get() = if (value == null) "${column.text}:n:" else "${column.text}:s:$value"
}

/** [conditions] as an SQL `WHERE` clause: each one `column = 'value'`, a `'` doubled, joined by `AND`. */
internal fun whereClause(conditions: List<Equals>): String =
    conditions.joinToString(" AND ") { "${it.column.text} = '${it.value.replace("'", "''")}'" }
