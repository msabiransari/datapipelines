package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.ds.PGSimpleDataSource
import java.sql.Connection

/** Every ordinary SQL session an operator command opens on a physical source, one at a time and always bounded. */
internal class SourceSessions {
    fun open(
        target: WitnessLocation.Postgres,
        login: DatabaseLogin,
    ): Connection =
        PGSimpleDataSource()
            .apply {
                serverNames = arrayOf(target.host)
                portNumbers = intArrayOf(target.port)
                databaseName = target.database
                user = login.username
                password = login.password
                targetServerType = "primary"
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout = TIMEOUT_SECONDS
            }.connection

    private companion object {
        const val TIMEOUT_SECONDS = 5
    }
}
