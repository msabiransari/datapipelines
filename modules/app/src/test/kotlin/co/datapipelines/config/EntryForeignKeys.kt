package co.datapipelines.config

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * The foreign keys the V79 and Business V4 migrations add (#1338), read from the catalog and tried one at a time: in one
 * transaction that is rolled back, every other foreign key touching the child or the parent is dropped, so a refusal can
 * only be the key under test.
 */
internal class EntryForeignKeys(
    private val database: DataSource,
) {
    data class Key(
        val name: String,
        val child: String,
        val parent: String,
        val childColumns: List<String>,
        val parentColumns: List<String>,
        val deleteRule: String,
    )

    fun all(): List<Key> =
        JdbcTemplate(database).query(
            "SELECT conname, conrelid::regclass::text, confrelid::regclass::text, confdeltype::text, " +
                "(SELECT string_agg(a.attname, ',' ORDER BY k.n) FROM unnest(conkey) WITH ORDINALITY k(att, n) " +
                "JOIN pg_attribute a ON a.attrelid = conrelid AND a.attnum = k.att), " +
                "(SELECT string_agg(a.attname, ',' ORDER BY k.n) FROM unnest(confkey) WITH ORDINALITY k(att, n) " +
                "JOIN pg_attribute a ON a.attrelid = confrelid AND a.attnum = k.att) " +
                "FROM pg_constraint WHERE contype = 'f' AND (conrelid IN ($NEW_TABLES) OR conname = 'fk_auth_registry_audit_approval')",
        ) { row, _ ->
            Key(
                name = row.getString(1),
                child = row.getString(2),
                parent = row.getString(3),
                childColumns = row.getString(5).split(','),
                parentColumns = row.getString(6).split(','),
                deleteRule = row.getString(4),
            )
        }

    /** The constraint that refuses the same child again, whole but for the ID that names its parent. */
    fun refusalOfChildWithoutParent(key: Key): String? =
        rolledBack { jdbc ->
            dropOthers(jdbc, key)
            val row = "SELECT to_jsonb(c)::text FROM ${key.child} c WHERE ${key.childColumns.first()} IS NOT NULL LIMIT 1"
            val valid = requireNotNull(jdbc.queryForObject(row, String::class.java)) { "no row to repeat for ${key.name}" }
            jdbc.update("DELETE FROM ${key.child} WHERE ${key.childColumns.first()} IS NOT NULL")
            refusal {
                jdbc.update(
                    "INSERT INTO ${key.child} SELECT * FROM jsonb_populate_record(NULL::${key.child}, " +
                        "CAST(? AS jsonb) || jsonb_build_object(${absentParent(key)}))",
                    valid,
                )
            }
        }

    fun refusalOfParentDeletion(key: Key): String? =
        rolledBack { jdbc ->
            dropOthers(jdbc, key)
            refusal { deleteParent(jdbc, key) }
        }

    /** The control: the same deletion with the key itself dropped too. */
    fun parentsDeletedWithout(key: Key): Int =
        rolledBack { jdbc ->
            dropOthers(jdbc, key)
            jdbc.execute("ALTER TABLE ${key.child} DROP CONSTRAINT ${key.name}")
            deleteParent(jdbc, key)
        }

    private fun deleteParent(
        jdbc: JdbcTemplate,
        key: Key,
    ): Int =
        jdbc.update(
            "DELETE FROM ${key.parent} WHERE (${key.parentColumns.joinToString()}) IN " +
                "(SELECT ${key.childColumns.joinToString()} FROM ${key.child} WHERE ${key.childColumns.first()} IS NOT NULL)",
        )

    /** An ID no parent has. An application's key is its founding client's, so those two move together. */
    private fun absentParent(key: Key): String {
        val absent = UUID.randomUUID()
        val column = if ("app_key" in key.childColumns) "app_key" else key.childColumns.first()
        val seed = if (key.name == "fk_business_applications_founding_client") ", 'app_key', '$absent'" else ""
        return "'$column', '$absent'$seed"
    }

    private fun dropOthers(
        jdbc: JdbcTemplate,
        key: Key,
    ) {
        val tables = "('${key.child}'::regclass, '${key.parent}'::regclass)"
        jdbc
            .queryForList(
                "SELECT format('ALTER TABLE %s DROP CONSTRAINT %I', conrelid::regclass, conname) FROM pg_constraint " +
                    "WHERE contype = 'f' AND conname <> ? AND (conrelid IN $tables OR confrelid IN $tables)",
                String::class.java,
                key.name,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
            .forEach(jdbc::execute)
    }

    /** The key a refusal names; another failure comes back as its whole message, and none as null. */
    private fun refusal(statement: () -> Unit): String? =
        runCatching(statement)
            .exceptionOrNull()
            ?.let { failure -> generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().first() }
            ?.let { refused -> FOREIGN_KEY.find(refused.message.orEmpty())?.groupValues?.get(1) ?: refused.message }

    private fun <T> rolledBack(block: (JdbcTemplate) -> T): T =
        database.connection.use { connection ->
            connection.autoCommit = false
            try {
                block(JdbcTemplate(SingleConnectionDataSource(connection, true)))
            } finally {
                connection.rollback()
            }
        }

    private companion object {
        val FOREIGN_KEY = Regex("violates (?:RESTRICT setting of )?foreign key constraint \"([a-z_]+)\"")
        const val NEW_TABLES =
            "'public.auth_entry_approvals'::regclass, 'public.auth_system_entries'::regclass, " +
                "'business_auth.applications'::regclass, 'business_auth.client_entries'::regclass"
    }
}
