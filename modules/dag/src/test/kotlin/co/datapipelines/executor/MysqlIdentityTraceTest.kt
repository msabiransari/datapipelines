package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityStatementScope
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.sql.Connection
import java.sql.DriverManager

/**
 * The 2026-12-08 ruling (#1124 r10): a supported query executes with its bound id even when the
 * driver can trace it. Connector/J with `profileSQL=true` is the trace the ruling accepts — it
 * logs both binds to stderr, and both queries read back the exact bound values inside the
 * existing identity scope. The ordinary value stays as the control.
 */
class MysqlIdentityTraceTest {
    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun `Connector J traces the identity bind and both queries return the exact bound values`() {
        val mysql = SharedMysql.mysql
        val identity = IdentityBind("IDENTITY-MYSQL-TRACE-75d")
        val ordinary = "ORDINARY-MYSQL-TRACE-c32"
        val url = mysql.jdbcUrl + (if ('?' in mysql.jdbcUrl) "&" else "?") + "profileSQL=true"
        val trace =
            captureStderr {
                DriverManager.getConnection(url, mysql.username, mysql.password).use { queryIt(it, identity, ordinary) }
            }

        trace shouldContain identity.value
        trace shouldContain ordinary
    }

    private fun queryIt(
        connection: Connection,
        identity: IdentityBind,
        ordinary: String,
    ) {
        connection.prepareStatement("SELECT CAST(? AS CHAR) AS who").use { statement ->
            IdentityStatementScope.enterJdbc(identity).use {
                SqlBindTranslator.bind(statement, listOf(identity.value))
                statement.executeQuery().use {
                    it.next() shouldBe true
                    it.getString(1) shouldBe identity.value
                }
            }
            SqlBindTranslator.bind(statement, listOf(ordinary))
            statement.executeQuery().use {
                it.next() shouldBe true
                it.getString(1) shouldBe ordinary
            }
        }
    }

    private fun captureStderr(block: () -> Unit): String {
        val trace = ByteArrayOutputStream()
        val stderr = System.err
        PrintStream(trace, true).use { stream ->
            try {
                System.setErr(stream)
                block()
            } finally {
                System.setErr(stderr)
            }
        }
        return trace.toString()
    }
}
