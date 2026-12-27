package co.datapipelines.pages.store

import co.datapipelines.pages.OperationalInventory
import org.postgresql.ds.PGSimpleDataSource

/** One snapshot under host exclusion. This is additional evidence, never proof of an unused deployment on its own. */
internal object StockMetadata {
    private const val TIMEOUT_SECONDS = 5

    fun requireEmpty(
        profile: StoreProfile,
        mounts: MountedCredentials,
    ) {
        val target = profile.metadata.database
        mounts.login(CredentialPurpose.METADATA, profile.metadata.operator) { user, password ->
            val source =
                PGSimpleDataSource().apply {
                    serverNames = arrayOf(target.host)
                    portNumbers = intArrayOf(target.port)
                    databaseName = target.database
                    sslMode = "verify-full"
                    targetServerType = "primary"
                    connectTimeout = TIMEOUT_SECONDS
                    socketTimeout = TIMEOUT_SECONDS
                }
            source.getConnection(user, password).use { db ->
                db.isReadOnly = true
                try {
                    OperationalInventory.requireEmpty(db)
                } catch (_: IllegalStateException) {
                    throw StoreRefusal(StoreFailure.HOLD)
                }
            }
        }
    }
}
