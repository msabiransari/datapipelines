package co.datapipelines.application.pages

import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection

/**
 * Several reads of one committed metadata state (#1431): a read-only transaction of its own at [isolation], closed before the
 * caller reads the witness again. It never joins a caller's transaction. The connection returns as it was borrowed.
 */
internal fun <T : Any> JdbcOperations.snapshot(
    isolation: Int = Connection.TRANSACTION_REPEATABLE_READ,
    read: (Connection) -> T,
): T =
    checkNotNull(
        execute(
            ConnectionCallback { db ->
                check(db.autoCommit) { "A metadata snapshot opens its own transaction" }
                val previous = db.transactionIsolation
                db.transactionIsolation = isolation
                db.isReadOnly = true
                db.autoCommit = false
                try {
                    read(db).also { db.commit() }
                } finally {
                    // After a commit this rolls back nothing; after a failure it ends the transaction before the reset.
                    db.rollback()
                    db.autoCommit = true
                    db.isReadOnly = false
                    db.transactionIsolation = previous
                }
            },
        ),
    )
