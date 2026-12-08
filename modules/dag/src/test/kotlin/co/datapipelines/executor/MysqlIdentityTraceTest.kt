package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityStatementScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

class MysqlIdentityTraceTest {
    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun `Connector J can log an ordinary bind to stderr and refuses a protected bind`() {
        val mysql = SharedMysql.mysql
        val identity = IdentityBind("IDENTITY-MYSQL-TRACE-75d")
        val ordinary = "ORDINARY-MYSQL-TRACE-c32"
        val url = mysql.jdbcUrl + (if ('?' in mysql.jdbcUrl) "&" else "?") + "profileSQL=true"
        val trace =
            captureStderr {
                DriverManager.getConnection(url, mysql.username, mysql.password).use { queryIt(it, identity, ordinary) }
            }

        trace shouldContain ordinary
        trace shouldNotContain identity.value
    }

    private fun queryIt(
        connection: Connection,
        identity: IdentityBind,
        ordinary: String,
    ) {
        connection.prepareStatement("SELECT CAST(? AS CHAR) AS who").use { statement ->
            IdentityStatementScope.enterJdbc(identity).use {
                shouldThrow<SQLException> { SqlBindTranslator.bind(statement, listOf(identity.value)) }
                    .sqlState shouldBe "0A000"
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
