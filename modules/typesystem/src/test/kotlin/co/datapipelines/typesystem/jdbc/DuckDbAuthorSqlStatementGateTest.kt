package co.datapipelines.typesystem.jdbc

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * The statement half of the gate's standing part (datasources.md §5.8, #1229), on
 * [DuckDbAuthorSqlGate.check] alone — no driver. `DuckDbAuthorSqlStatementSweepTest` in `datasources`
 * asks the pinned engine which forms it runs; the cases here are the forms measured on it.
 */
class DuckDbAuthorSqlStatementGateTest {
    private fun refusal(sql: String): DuckDbAuthorSqlRefusal =
        withClue(sql) { shouldThrow<DuckDbAuthorSqlRefusal> { DuckDbAuthorSqlGate.check(sql) } }

    /** Refused as [statement], with the standing message and the guard's SQLState, whatever the text's case. */
    private fun refusedAs(
        statement: String,
        sqls: List<String>,
    ) = sqls.flatMap { listOf(it, it.lowercase(), it.uppercase()) }.forEach { sql ->
        val refusal = refusal(sql)
        withClue(sql) {
            refusal.sqlState shouldBe "42501"
            refusal.message shouldContain "DuckDB statement `$statement` is not offered to author SQL."
            refusal.message shouldNotContain "temporary"
        }
    }

    private fun passes(sqls: List<String>) = sqls.forEach { sql -> withClue(sql) { shouldNotThrowAny { DuckDbAuthorSqlGate.check(sql) } } }

    @Test
    fun `ATTACH is refused whatever follows the keyword`() {
        refusedAs(
            "ATTACH",
            listOf(
                "ATTACH ':memory:' AS dp_probe",
                "ATTACH':memory:' AS dp_probe",
                "AtTaCh DATABASE IF NOT EXISTS ':memory:' AS dp_probe",
                "ATTACH OR REPLACE ':memory:' AS dp_probe",
                "ATTACH(':memory:') AS dp_probe",
                "ATTACH/* c */':memory:' AS dp_probe",
                "ATTACH-- c\n':memory:' AS dp_probe",
                "ATTACH\n\t':memory:' AS dp_probe",
                "ATTACH\"dp_probe\"",
                "ATTACH \$\$:memory:\$\$ AS dp_probe",
                "ATTACH E':mem\\157ry:' AS dp_probe",
                "ATTACH ? AS dp_probe",
                "ATTACH \$1 AS dp_probe",
                "ATTACH chr(58) || 'memory:' AS dp_probe",
                "ATTACH getvariable('where') AS dp_probe",
                "SELECT 1;ATTACH ':memory:' AS dp_probe",
                "/* c */ATTACH ':memory:' AS dp_probe",
                "ATTACH",
            ),
        )
    }

    @Test
    fun `ATTACH is refused however its storage type is given`() {
        // A type named by an expression, a parameter or a variable never appears in the text: the statement is the rule.
        refusedAs(
            "ATTACH",
            listOf("zz_q", "'zz_q'", "\"zz_q\"", "chr(122) || 'z_q'", "getvariable('kind')", "?", "\$kind")
                .map { type -> "ATTACH 'x' AS dp_probe (TYPE $type)" } +
                "ATTACH 'zz_q:x' AS dp_probe",
        )
    }

    @Test
    fun `the bare word in a string, a comment or an identifier is refused too`() {
        refusedAs(
            "ATTACH",
            listOf(
                "SELECT 'please attach the file' AS s",
                "SELECT 1 -- attach",
                "SELECT 1 /* attach */",
                "SELECT \"attach\" FROM t",
                "SELECT t.attach FROM t",
                "SELECT reattach FROM t",
            ),
        )
    }

    @Test
    fun `a word that merely starts with the keyword passes, and so does its opposite`() {
        passes(
            listOf(
                "SELECT attachment, attachments, attached, attached_at, attach_id, attach1, attaches FROM t",
                "SELECT 'an attachment' AS s -- attached",
                "SELECT detached FROM t",
                // Not refused: it opens nothing. Its text does not hold the keyword.
                "DETACH dp_probe",
            ),
        )
    }

    @Test
    fun `IMPORT DATABASE is refused whatever separates its keywords`() {
        refusedAs(
            "IMPORT DATABASE",
            listOf(
                "IMPORT DATABASE '/data/export'",
                "IMPORT  \n\tDATABASE '/data/export'",
                "IMPORT/* c */DATABASE '/data/export'",
                "IMPORT -- c\nDATABASE '/data/export'",
                "IMPORT DATABASE '/data/export'",
                "IMPORT​　DATABASE '/data/export'",
                "SELECT 1;IMPORT DATABASE '/data/export'",
                "/* c */IMPORT DATABASE '/data/export'",
                "SELECT 'import database' AS s",
            ),
        )
        refusal("PRAGMA import_database('/data/export')").message shouldBe
            "DuckDB capability `import_database` is not offered to author SQL."
    }

    @Test
    fun `ordinary words around import pass`() {
        passes(
            listOf(
                "SELECT import, important, import_date, imported_at FROM imports",
                "SELECT 'import the database' AS s",
                "SELECT reimport FROM t",
                "SELECT import AS i FROM database_imports",
            ),
        )
    }

    @Test
    fun `CONNECT is refused as a statement and as a bare name`() {
        refusedAs(
            "CONNECT",
            listOf(
                "CONNECT ':memory:'",
                "CONNECT':memory:'",
                "CONNECT \$\$:memory:\$\$",
                "CONNECT E':memory:'",
                "CONNECT/* c */':memory:'",
                "CONNECT ':memory:'",
                "CONNECT LOCAL",
                "SELECT 1;CONNECT ':memory:'",
                "SELECT 1 /*'*/CONNECT ':memory:'",
                "-- c\nCONNECT ':memory:'",
                "SELECT connect FROM t",
                "SELECT 'please connect' AS s",
            ),
        )
        passes(
            listOf(
                "SELECT 'connect' AS kind, \"connect\" FROM t",
                "SELECT disconnect, reconnect, connected, connection_id, connect_rate, connects FROM t",
            ),
        )
    }

    @Test
    fun `the external resource statements are refused and the single words pass`() {
        refusedAs(
            "EXTERNAL RESOURCE",
            listOf(
                "SHOW EXTERNAL RESOURCES",
                "SHOW ALL EXTERNAL RESOURCES",
                "SHOW EXTERNAL RESOURCE TYPES",
                "SELECT * FROM (SHOW EXTERNAL RESOURCES)",
                "CREATE EXTERNAL/* c */RESOURCE r (TYPE zz_q)",
                "CREATE EXTERNAL RESOURCE r (TYPE zz_q)",
                "REGISTER EXTERNAL RESOURCE r (TYPE zz_q)",
                "DESTROY EXTERNAL RESOURCE r",
            ),
        )
        passes(listOf("SELECT external, resource, external_id, resources FROM external_resources_seen", "SELECT 'external' AS kind"))
    }

    @Test
    fun `only the sequence call itself is refused, not a name that contains it`() {
        listOf(
            "SELECT setval('s', 1)",
            "SELECT SETVAL ('s', 1)",
            "SELECT \"setval\"('s', 1)",
            "SELECT main.setval('s', 1)",
            "SELECT 's'.setval(1)",
            "SELECT setval/* c */('s', 1)",
            "SELECT setval ('s', 1)",
        ).forEach { sql -> refusal(sql).message shouldBe "DuckDB capability `setval` is not offered to author SQL." }
        passes(listOf("SELECT assetvalue, offsetvalue, resetvalue, setvalue, setval_1 FROM t"))
    }

    @Test
    fun `a statement refusal points to what the author can do and never echoes the text`() {
        val attach = refusal("ATTACH 's3://bucket/secret-4111.db' AS x").message
        attach shouldContain "`attach` setting"
        attach shouldNotContain "4111"
        refusal("IMPORT DATABASE 's3://bucket/secret-4111'").message shouldNotContain "4111"
        refusal("CONNECT 's3://bucket/secret-4111'").message shouldNotContain "4111"
    }
}
