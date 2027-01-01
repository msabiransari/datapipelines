package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE_TOKEN
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.refused
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The data of the packaged downgrade rehearsal (#1239), which `scripts/rehearse-oauth-grants-downgrade.py` runs as a process of
 * its own on a database the packaged build has migrated. The product has no writer of System registrations and no active
 * issuer, so this fixture registers a service, turns the issuer on and then leaves behind only what the shipped callers wrote:
 * a closure that waits for an admitted write and, with Business on, the session of a person nobody has linked.
 *
 * It says what it left as counts and states. It ends only when none of its connections and no lease of a worker remains.
 */
internal object OauthGrantsRehearsalSeed {
    private const val PROVIDER = "rehearsal"
    private const val PROVIDER_CLIENT = "rehearsal-client"
    private const val QUIET_SECONDS = 60L
    private const val POLL_MILLIS = 250L

    @JvmStatic
    fun main(arguments: Array<String>) {
        require(arguments.isEmpty()) { "The rehearsal is configured by its environment" }
        val database =
            SharedE2e.SharedPostgresRef(value("REHEARSAL_JDBC_URL"), value("REHEARSAL_DB_OWNER"), value("REHEARSAL_DB_PASSWORD"))
        val policies = BusinessLivePolicies().takeIf { value("REHEARSAL_BUSINESS").toBooleanStrict() }
        LiveRegistryApp.uninitialize(BusinessMetadataContractHarness(database))

        val shape = LivePairShape(PROVIDER, PROVIDER_CLIENT, settings(), policies?.policies)
        OauthLivePair(database, shape, value("DATAPIPELINES_DB_ENCRYPTION_KEY")).use { installation ->
            val server = installation.boot("rehearsal-seed")
            heldClosure(installation, server)
            if (policies != null) unlinkedSession(installation, server, policies)
        }
        quiet(JdbcTemplate(DriverManagerDataSource(database.jdbcUrl, database.username, database.password)), policies != null)
        println("SEEDED")
        // The embedded application may leave threads that would keep this process alive.
        exitProcess(0)
    }

    /** A service's own revoke that waits for the write admitted under its token, after one turn of the closure worker. */
    private fun heldClosure(
        installation: OauthLivePair,
        server: LivePeer,
    ) {
        val owner = migrator(installation)
        val rows = OauthLiveInstallation(owner, installation.script, PROVIDER)
        val service = rows.service()
        val token = accessToken(service.token(server.port, null))
        val write = OauthLiveWrites.system(server, token, rows.workspace)
        check(OauthLiveWrites.admit(server, write) is WriteAdmissionOutcome.Admitted) { "the write was not admitted" }
        check(refused(service.revoke(server.port, null, token)) == UNAVAILABLE_TOKEN) { "the revoke did not wait for the write" }
        server.maintain()
        println("closure: " + rows.count("oauth_revocations", "state = 'PENDING'") + " waiting for an admitted write")
    }

    /** A person no Business principal is linked to signs in at an application that takes newcomers, and opens a session. */
    private fun unlinkedSession(
        installation: OauthLivePair,
        server: LivePeer,
        policies: BusinessLivePolicies,
    ) {
        val digests = server.context.getBean(WriteAdmissionDigests::class.java)
        BusinessLiveInstallation(installation.database, digests, installation.key, PROVIDER).use { business ->
            val app = business.application()
            policies.onboarding += app.id
            val signIns = BusinessLiveSignIns(installation, PROVIDER, PROVIDER_CLIENT)
            val code = app.returned(signIns.comeBack(signIns.send(app, server), "newcomer", server)).getValue("code")
            val opened = app.open(server.port, accessToken(app.redeem(server.port, code)))
            check(opened.statusCode == OK) { "the session was not opened: ${opened.statusCode}" }
            println("session: " + business.count("sessions", "state = 'UNBOUND' AND subject_principal_id IS NULL") + " unbound")
        }
    }

    private fun migrator(installation: OauthLivePair) =
        JdbcTemplate(DriverManagerDataSource(installation.database.jdbcUrl, MetadataLogins.MIGRATOR, installation.database.password))

    /** Waits until nobody but the observer is connected and no worker holds a lease. */
    private fun quiet(
        observer: JdbcTemplate,
        business: Boolean,
    ) {
        val leases =
            listOf("public.write_recovery_work", "public.oauth_revocations") +
                if (business) listOf("business_auth.oauth_revocations") else emptyList()
        val busy =
            "SELECT (SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid())" +
                leases.joinToString("") { " + (SELECT count(*) FROM $it WHERE lease_id IS NOT NULL)" }
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(QUIET_SECONDS)
        while (observer.queryForObject(busy, Long::class.java) != 0L) {
            check(System.nanoTime() < end) { "connections or leases of the rehearsal remain" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun settings(): Map<String, String> =
        mapOf(
            LiveRegistryApp.REDIS_HOST to value("REHEARSAL_REDIS_HOST"),
            LiveRegistryApp.REDIS_PORT to value("REHEARSAL_REDIS_PORT"),
            "datapipelines.redis.password" to "",
            "datapipelines.jwt.secret" to value("DATAPIPELINES_JWT_SECRET"),
        )

    private fun value(name: String): String = requireNotNull(System.getenv(name)) { "$name is not set" }
}
