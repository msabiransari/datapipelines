package co.datapipelines.integration

import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.application.registry.ProviderCreateCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderConfigImporter
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.ProviderNamespaceAdapterEvidence
import co.datapipelines.auth.ProviderNamespaceBackfill
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.ReviewedProviderContracts
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.util.UUID

/**
 * #1337 r3 D2: one resolver and the reviewed contracts decide a provider's namespace on all three paths that write one —
 * the start-up backfill of providers that predate V78, the one-time configuration import, and System provider management.
 * The same five providers go through each path and the stored namespace rows are read back: a standard OIDC provider (its
 * pinned discovery metadata) and the GitHub contract are VERIFIED, a reviewed alias (a test adapter) shares the OIDC
 * namespace, and an unreviewed OAuth 2.0 entry and an unresolved alias stay QUARANTINED.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderNamespaceEvidenceIntegrationTest {
    private val idp = RegistryContractFixtures.startMultiIssuerIdp()
    private val issuer get() = idp.issuer("std")

    /** The test adapter: the production contracts, plus one reviewed alias contract that exists only in test sources. */
    private val adapter =
        ProviderNamespaceAdapter { row, pinned ->
            if (row.registrationId == ALIAS) aliasContract() else ReviewedProviderContracts.evidenceFor(row, pinned)
        }

    @AfterAll
    fun stopIdp() = idp.close()

    @Test
    fun `the start-up backfill classifies providers that predate V78 and holds a legacy person of an unreviewed one`() {
        val db = SharedE2e.scratchDatabase("namespace_backfill_1337")
        MetadataLogins.provision(db.jdbcUrl, db.username, db.password)
        migrate(db, "77")
        val migrator = JdbcTemplate(DriverManagerDataSource(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password))
        val ids = definitions().associate { it.registration to insertLegacyProvider(migrator, it) }
        val stranded = legacyPerson(migrator, "generic@example.test", GENERIC, "g-1")
        val bound = legacyPerson(migrator, "std@example.test", STD, "s-1")
        migrate(db, "78")
        // V78 writes no namespace row any more: only the resolver does.
        migrator.queryForObject("SELECT count(*) FROM public.auth_provider_namespaces", Long::class.java) shouldBe 0L

        backfill(db, migrator, historical = true) shouldBe definitions().size
        expectClassified(migrator, ids)
        backfill(db, migrator, historical = true) shouldBe 0
        expectClassified(migrator, ids)

        migrator.execute(resource("db/reconciliation/V78__shared_login_directory_reconcile.sql").readText())
        disposition(migrator, stranded) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
        disposition(migrator, bound) shouldBe "RECONCILED"
        migrator.queryForObject(
            "SELECT phase || ':' || hold_reason FROM public.auth_directory_readiness",
            String::class.java,
        ) shouldBe "HELD:inventory_conflicts_outstanding"

        migrate(db, "79")
        backfill(db, migrator) shouldBe 0
        expectClassified(migrator, ids)
    }

    @Test
    fun `the current repository backfills namespaces on the migrated schema`() {
        val db = SharedE2e.scratchDatabase("namespace_backfill_current_1337")
        MetadataLogins.provision(db.jdbcUrl, db.username, db.password)
        migrate(db, "79")
        val migrator = JdbcTemplate(DriverManagerDataSource(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password))
        val ids = definitions().associate { it.registration to insertLegacyProvider(migrator, it) }

        backfill(db, migrator) shouldBe definitions().size
        expectClassified(migrator, ids)
        backfill(db, migrator) shouldBe 0
    }

    @Test
    fun `the one-time configuration import classifies the same providers the same way`() {
        val db = SharedE2e.scratchDatabase("namespace_import_1337")
        DpAdminCli.migrateWithSplitLogins(db)
        val runtime = DriverManagerDataSource(db.jdbcUrl, MetadataLogins.RUNTIME, db.password)
        val mapper = ObjectMapper()
        val properties =
            AuthProperties(
                baseUrl = "http://localhost:8080",
                local = AuthProperties.Local(enabled = true),
                oidc = AuthProperties.Oidc(providers = definitions().map(::configured)),
            )
        AuthProviderConfigImporter(
            repository = AuthProviderRepository(JdbcTemplate(runtime), mapper),
            authProperties = properties,
            metadataHttpClient = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true),
            secretSealer = RegistryContractReplica.createAesSealer(mapOf(1 to ByteArray(32) { 7 }), activeVersion = 1),
            objectMapper = mapper,
            transactionManager = DataSourceTransactionManager(runtime),
            namespaceAdapter = adapter,
        ).importOnceOrCheckDrift().importedCount shouldBe definitions().size

        val migrator = JdbcTemplate(DriverManagerDataSource(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password))
        expectClassified(migrator, providerIds(migrator))
        migrator.queryForList("SELECT DISTINCT trust_revision FROM public.auth_providers", Long::class.java) shouldBe listOf(1L)
        backfill(db, migrator) shouldBe 0
    }

    @Test
    fun `System provider management classifies the same providers, commits a benign edit and keeps everything on a refused one`() {
        val harness = BusinessMetadataContractHarness(SharedE2e.scratchDatabase("namespace_registry_1337"))
        harness.provisionAndMigrate()
        harness.openReplica().use { replica ->
            val key = RegistryContractReplica.newKeyBase64()
            RegistryContractReplica(replica, harness.digests, key, namespaceAdapter = adapter).use { registry ->
                val operator = RegistryContractFixtures.seedSuperAdmin(harness)
                definitions().forEach { definition ->
                    registry.systemService
                        .createProvider(operator, created(definition))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                }
                val ids = providerIds(harness.migrator)
                expectClassified(harness.migrator, ids)

                // A new claim through an unreviewed provider is refused whatever space the caller names.
                val rows = SharedLoginDirectoryRepository(replica.jdbc, jacksonObjectMapper())
                val directory = SharedLoginDirectoryCoordinator(rows, replica.transactionManager)
                val generic = ids.getValue(GENERIC)
                val throughGeneric = VerifiedCredentialInput(generic, 1L, NamespaceKind.OAUTH2_PROVIDER, "$generic", "g-2")
                val refused = claim(directory, "fresh@example.test", throughGeneric)
                refused.shouldBeInstanceOf<DirectoryReservationOutcome.Denied>().reasonCode shouldBe
                    SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED

                // A reservation through the alias, then a benign edit and a refused one.
                val alias = ids.getValue(ALIAS)
                val throughAlias = VerifiedCredentialInput(alias, 1L, NamespaceKind.OIDC_ISSUER, issuer, "shared-sub")
                claim(directory, "alias@example.test", throughAlias).shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
                val before = registryState(harness.migrator, alias)

                registry.systemService
                    .updateProvider(operator, ids.getValue(GITHUB), ProviderUpdateCommand(1L, displayName = "GitHub, renamed"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                namespaceRow(harness.migrator, ids.getValue(GITHUB), 2L).substringBeforeLast("|") shouldBe
                    namespaceRow(harness.migrator, ids.getValue(GITHUB), 1L).substringBeforeLast("|")

                registry.systemService
                    .updateProvider(operator, alias, ProviderUpdateCommand(1L, clientId = "another-client"))
                    .shouldBeRefused(HTTP_CONFLICT, "alias_contract_pin_mismatch")
                registryState(harness.migrator, alias) shouldBe before
            }
        }
    }

    /** #1337 r4 E7: the production adapter, exactly as the application wires it; no test contract takes part. */
    @Test
    fun `with the production contracts an OIDC client change waits until nothing is reserved and GitHub's commits`() {
        val harness = BusinessMetadataContractHarness(SharedE2e.scratchDatabase("namespace_client_change_1337"))
        harness.provisionAndMigrate()
        harness.openReplica().use { replica ->
            RegistryContractReplica(replica, harness.digests, RegistryContractReplica.newKeyBase64()).use { registry ->
                val operator = RegistryContractFixtures.seedSuperAdmin(harness)
                definitions().filter { it.registration == STD || it.registration == GITHUB }.forEach {
                    registry.systemService
                        .createProvider(operator, created(it))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                }
                val ids = providerIds(harness.migrator)
                val oidc = ids.getValue(STD)
                val github = ids.getValue(GITHUB)
                val update = { provider: UUID, command: ProviderUpdateCommand ->
                    registry.systemService.updateProvider(operator, provider, command)
                }
                val commits = { provider: UUID, command: ProviderUpdateCommand ->
                    withClue(command) { update(provider, command).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>() }
                }
                val directory =
                    SharedLoginDirectoryCoordinator(
                        SharedLoginDirectoryRepository(replica.jdbc, jacksonObjectMapper()),
                        replica.transactionManager,
                    )

                // Nothing reserved: no subject space to keep.
                commits(oidc, ProviderUpdateCommand(1L, clientId = "client-second"))
                val first = VerifiedCredentialInput(oidc, 2L, NamespaceKind.OIDC_ISSUER, issuer, "s-1")
                claim(directory, "std@example.test", first).shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()

                val refusesClientChange = { revision: Long ->
                    val before = trustState(harness.migrator, oidc)
                    update(oidc, ProviderUpdateCommand(revision, clientId = "client-third"))
                        .shouldBeRefused(HTTP_CONFLICT, "client_id_changes_subject_space")
                    trustState(harness.migrator, oidc) shouldBe before
                }
                refusesClientChange(2L)

                // Edits that leave the client alone commit and carry the same mapping.
                val mapping = namespaceRow(harness.migrator, oidc, 2L)
                commits(oidc, ProviderUpdateCommand(2L, displayName = "Renamed"))
                commits(oidc, ProviderUpdateCommand(3L, clientSecret = "rotated"))
                commits(oidc, ProviderUpdateCommand(4L, systemEnabled = false))
                commits(oidc, ProviderUpdateCommand(5L, systemEnabled = true))
                (3L..6L).forEach { namespaceRow(harness.migrator, oidc, it) shouldBe mapping }
                refusesClientChange(6L)

                // A tombstone still reserves the subject.
                harness.migrator.update(
                    "UPDATE public.auth_identity_bindings SET state = 'REVOKED', revoked_at = NOW() WHERE provider_id = ?",
                    oidc,
                ) shouldBe 1
                refusesClientChange(6L)

                val throughGitHub = VerifiedCredentialInput(github, 1L, NamespaceKind.OAUTH2_PROVIDER, "github", "4242")
                claim(directory, "hub@example.test", throughGitHub).shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
                val reserved = bindings(harness.migrator)
                commits(github, ProviderUpdateCommand(1L, clientId = "github-second"))
                namespaceRow(harness.migrator, github, 2L) shouldStartWith "VERIFIED|oauth2_provider|github|oauth2:github:"
                bindings(harness.migrator) shouldBe reserved
            }
        }
    }

    /**
     * #1337 r11 D1, production contracts: two registrations of GitHub are one identity space. A subject bound through the
     * first is neither a new credential through the second nor accepted by it, and nothing is written for the attempt.
     */
    @Test
    fun `two GitHub registrations share one namespace and the second can neither claim nor use the first one's subject`() {
        val harness = BusinessMetadataContractHarness(SharedE2e.scratchDatabase("namespace_two_github_1337"))
        harness.provisionAndMigrate()
        harness.openReplica().use { replica ->
            RegistryContractReplica(replica, harness.digests, RegistryContractReplica.newKeyBase64()).use { registry ->
                val operator = RegistryContractFixtures.seedSuperAdmin(harness)
                val github = definitions().single { it.registration == GITHUB }
                listOf(github, github.copy(registration = GITHUB_TEAM)).forEach {
                    registry.systemService
                        .createProvider(operator, created(it))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                }
                val ids = providerIds(harness.migrator)
                val first = namespaceRow(harness.migrator, ids.getValue(GITHUB), 1L).split("|").take(3)
                namespaceRow(harness.migrator, ids.getValue(GITHUB_TEAM), 1L).split("|").take(3) shouldBe first
                first shouldBe listOf("VERIFIED", "oauth2_provider", "github")

                val directory =
                    SharedLoginDirectoryCoordinator(
                        SharedLoginDirectoryRepository(replica.jdbc, jacksonObjectMapper()),
                        replica.transactionManager,
                    )
                val viaFirst = VerifiedCredentialInput(ids.getValue(GITHUB), 1L, NamespaceKind.OAUTH2_PROVIDER, "github", "4242")
                claim(directory, "hub@example.test", viaFirst).shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
                val before = bindings(harness.migrator) + people(harness.migrator)

                val viaSecond = viaFirst.copy(providerId = ids.getValue(GITHUB_TEAM))
                // A first claim through the second registration under a fresh address is not a new credential.
                claim(directory, "someone-else@example.test", viaSecond).reasonOf() shouldBe
                    SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
                // A returning sign-in through the second registration is refused too, and re-pins nothing.
                returning(directory, viaSecond).reasonOf() shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
                bindings(harness.migrator) + people(harness.migrator) shouldBe before
                // The registration that bound the subject still signs it in.
                returning(directory, viaFirst).shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
            }
        }
    }

    /**
     * #1337 r11 D1: a revision write re-resolves the namespace, so a registration that moves into or out of a reviewed
     * contract while it holds subjects is refused and leaves every row alone. A switchable test adapter stands in for the
     * contract change (the update command cannot edit endpoints).
     */
    @Test
    fun `a revision that moves a registration holding subjects into or out of the GitHub contract is refused`() {
        val harness = BusinessMetadataContractHarness(SharedE2e.scratchDatabase("namespace_contract_move_1337"))
        harness.provisionAndMigrate()
        var answer: ProviderNamespaceAdapterEvidence = ReviewedProviderContracts.GITHUB
        val switchable = ProviderNamespaceAdapter { _, _ -> answer }
        val key = RegistryContractReplica.newKeyBase64()
        harness.openReplica().use { replica ->
            RegistryContractReplica(replica, harness.digests, key, namespaceAdapter = switchable).use { registry ->
                val operator = RegistryContractFixtures.seedSuperAdmin(harness)
                registry.systemService
                    .createProvider(operator, created(definitions().single { it.registration == GITHUB }))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                val github = providerIds(harness.migrator).getValue(GITHUB)
                val directory =
                    SharedLoginDirectoryCoordinator(
                        SharedLoginDirectoryRepository(replica.jdbc, jacksonObjectMapper()),
                        replica.transactionManager,
                    )
                val bound = VerifiedCredentialInput(github, 1L, NamespaceKind.OAUTH2_PROVIDER, "github", "4242")
                claim(directory, "hub@example.test", bound).shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()

                // A client change is the trust edit an OAuth2 row admits (its endpoints are fixed at creation); a rename alone
                // keeps the stored mapping by design and resolves nothing.
                val refused = { evidence: ProviderNamespaceAdapterEvidence, reason: String ->
                    answer = evidence
                    val before = trustState(harness.migrator, github)
                    registry.systemService
                        .updateProvider(operator, github, ProviderUpdateCommand(1L, clientId = "client-github-2"))
                        .shouldBeRefused(HTTP_CONFLICT, reason)
                    trustState(harness.migrator, github) shouldBe before
                }
                // Out of the contract: the row no longer matches it.
                refused(ProviderNamespaceAdapterEvidence.Unclassified, "unclassified_provider")
                // Into another contract's space: the subjects would move to another identity service.
                refused(ReviewedProviderContracts.GITHUB.copy(providerAdapterId = "another-service"), NAMESPACE_SPLIT)
                // Back in the same contract the edit commits and keeps the space.
                answer = ReviewedProviderContracts.GITHUB
                registry.systemService
                    .updateProvider(operator, github, ProviderUpdateCommand(1L, clientId = "client-github-2"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                namespaceRow(harness.migrator, github, 2L) shouldStartWith "VERIFIED|oauth2_provider|github|"
            }
        }
    }

    private fun DirectoryReservationOutcome<Unit>.reasonOf(): String =
        when (this) {
            is DirectoryReservationOutcome.Denied -> reasonCode
            is DirectoryReservationOutcome.Conflict -> reasonCode
            else -> "owned"
        }

    private fun returning(
        directory: SharedLoginDirectoryCoordinator,
        credential: VerifiedCredentialInput,
    ) = directory.execute(
        DirectoryReservationCommand<Unit>(
            intentKind = ReservationIntentKind.SYSTEM_FEDERATED_RETURNING,
            actorSide = "system",
            actorId = "test",
            side = LoginSide.SYSTEM,
            localAccountId = UUID.randomUUID(),
            credential = credential,
        ) {},
    )

    private fun people(jdbc: JdbcTemplate): List<String> =
        jdbc
            .queryForList(
                "SELECT to_jsonb(i)::text FROM public.auth_identities i UNION ALL SELECT id::text FROM public.users ORDER BY 1",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    /** Everything a refused trust change must leave alone: the provider row, its versions, its mappings and every reservation. */
    private fun trustState(
        jdbc: JdbcTemplate,
        provider: UUID,
    ): List<String> =
        jdbc
            .queryForList(
                "SELECT to_jsonb(p)::text FROM public.auth_providers p WHERE id = ? " +
                    "UNION ALL SELECT to_jsonb(v)::text FROM public.auth_provider_versions v WHERE provider_id = ? " +
                    "UNION ALL SELECT to_jsonb(n)::text FROM public.auth_provider_namespaces n WHERE provider_id = ? ORDER BY 1",
                String::class.java,
                provider,
                provider,
                provider,
            ).map { checkNotNull(it) { "the query selects only non-null values" } } + bindings(jdbc)

    private fun bindings(jdbc: JdbcTemplate): List<String> =
        jdbc.queryForList("SELECT to_jsonb(b)::text FROM public.auth_identity_bindings b ORDER BY id", String::class.java).map {
            checkNotNull(it) { "the query selects only non-null values" }
        }

    // ---- the five providers and what each path must store ----------------------------------------------------------

    private data class Definition(
        val registration: String,
        val protocol: String,
        val authorizationUri: String? = null,
        val tokenUri: String? = null,
        val userInfoUri: String? = null,
        val subjectAttribute: String? = null,
        val expected: String,
    )

    private fun definitions(): List<Definition> =
        listOf(
            Definition(STD, AuthProviderRow.PROTOCOL_OIDC, expected = "VERIFIED|oidc_issuer|$issuer|oidc:oidc:sub:v1:metadata:v1:"),
            Definition(
                GITHUB,
                AuthProviderRow.PROTOCOL_OAUTH2,
                ReviewedProviderContracts.GITHUB_AUTHORIZATION_URI,
                ReviewedProviderContracts.GITHUB_TOKEN_URI,
                ReviewedProviderContracts.GITHUB_USER_INFO_URI,
                ReviewedProviderContracts.GITHUB_SUBJECT_ATTRIBUTE,
                expected = "VERIFIED|oauth2_provider|github|oauth2:github:oauth2:github:v1:rev:",
            ),
            Definition(
                ALIAS,
                AuthProviderRow.PROTOCOL_OAUTH2,
                "$issuer/auth",
                "$issuer/token",
                "$issuer/userinfo",
                "sub",
                "VERIFIED|oidc_issuer|$issuer|alias:corp-alias:",
            ),
            Definition(
                GENERIC,
                AuthProviderRow.PROTOCOL_OAUTH2,
                "https://sso.example.test/authorize",
                "https://sso.example.test/token",
                "https://sso.example.test/userinfo",
                "sub",
                "QUARANTINED|unclassified||unclassified:rev:",
            ),
            Definition(
                LOOSE,
                AuthProviderRow.PROTOCOL_OAUTH2,
                "$issuer/auth",
                "$issuer/token",
                "$issuer/userinfo",
                "sub",
                "QUARANTINED|unclassified||unclassified:rev:",
            ),
        )

    private fun aliasContract() =
        ProviderNamespaceAdapterEvidence.VerifiedOidcAliasContract(
            adapterId = ALIAS,
            contractVersion = "v1",
            canonicalIssuerUri = issuer,
            expectedAuthorizationUri = "$issuer/auth",
            expectedTokenUri = "$issuer/token",
            expectedUserInfoUri = "$issuer/userinfo",
            expectedUserNameAttribute = "sub",
            allowedClientIds = setOf("client-$ALIAS"),
            trustPinDigest = "a".repeat(64),
        )

    private fun expectClassified(
        jdbc: JdbcTemplate,
        ids: Map<String, UUID>,
    ) = definitions().forEach { definition ->
        val id = ids.getValue(definition.registration)
        withClue(definition.registration) {
            val expected = definition.expected.replace("<id>", "$id")
            namespaceRow(jdbc, id, 1L) shouldStartWith expected
        }
    }

    private fun namespaceRow(
        jdbc: JdbcTemplate,
        provider: UUID,
        revision: Long,
    ): String =
        jdbc.queryForObject(
            "SELECT concat_ws('|', state, namespace_kind, namespace_value, evidence_revision) FROM public.auth_provider_namespaces " +
                "WHERE provider_id = ? AND provider_revision = ?",
            String::class.java,
            provider,
            revision,
        ) ?: "missing"

    private fun registryState(
        jdbc: JdbcTemplate,
        provider: UUID,
    ): List<String> =
        jdbc
            .queryForList(
                "SELECT 'provider:' || revision || ':' || client_id FROM public.auth_providers WHERE id = ? " +
                    "UNION ALL SELECT 'namespace:' || provider_revision || ':' || state || ':' || evidence_revision " +
                    "FROM public.auth_provider_namespaces WHERE provider_id = ? " +
                    "UNION ALL SELECT 'binding:' || id || ':' || state || ':' || revision FROM public.auth_identity_bindings ORDER BY 1",
                String::class.java,
                provider,
                provider,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    private fun providerIds(jdbc: JdbcTemplate): Map<String, UUID> =
        jdbc.queryForList("SELECT registration_id, id FROM public.auth_providers").associate {
            it["registration_id"] as String to it["id"] as UUID
        }

    private fun configured(definition: Definition): AuthProperties.Provider =
        if (definition.protocol == AuthProviderRow.PROTOCOL_OIDC) {
            AuthProperties.Provider(
                name = definition.registration,
                clientId = "client-${definition.registration}",
                clientSecret = "s",
                issuerUri = issuer,
            )
        } else {
            AuthProperties.Provider(
                name = definition.registration,
                clientId = "client-${definition.registration}",
                clientSecret = "s",
                protocol = AuthProviderRow.PROTOCOL_OAUTH2,
                authorizationUri = requireNotNull(definition.authorizationUri),
                tokenUri = requireNotNull(definition.tokenUri),
                userInfoUri = requireNotNull(definition.userInfoUri),
                userNameAttribute = requireNotNull(definition.subjectAttribute),
                scopes = listOf("read:user"),
            )
        }

    private fun created(definition: Definition): ProviderCreateCommand =
        if (definition.protocol == AuthProviderRow.PROTOCOL_OIDC) {
            ProviderCreateCommand(
                registrationId = definition.registration,
                displayName = definition.registration,
                issuerUri = issuer,
                clientId = "client-${definition.registration}",
                clientSecret = "s",
            )
        } else {
            ProviderCreateCommand(
                registrationId = definition.registration,
                protocol = AuthProviderRow.PROTOCOL_OAUTH2,
                displayName = definition.registration,
                authorizationUri = definition.authorizationUri,
                tokenUri = definition.tokenUri,
                userInfoUri = definition.userInfoUri,
                userNameAttribute = definition.subjectAttribute,
                scopes = listOf("read:user"),
                clientId = "client-${definition.registration}",
                clientSecret = "s",
            )
        }

    /** A provider row as a V77 installation holds it, with the version row its import wrote. */
    private fun insertLegacyProvider(
        jdbc: JdbcTemplate,
        definition: Definition,
    ): UUID {
        val id = UUID.randomUUID()
        val oidc = definition.protocol == AuthProviderRow.PROTOCOL_OIDC
        jdbc.update(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                authorization_uri, token_uri, user_info_uri, user_name_attribute, scopes_json,
                callback_uri, client_id, credential_ref, owner_id
            ) VALUES (?, ?, ?, TRUE, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, 'http://localhost/callback', ?, 'ref', 'system:config_import')
            """.trimIndent(),
            id,
            definition.registration,
            definition.protocol,
            definition.registration,
            issuer.takeIf { oidc },
            "$issuer/.well-known/openid-configuration".takeIf { oidc },
            "$issuer/jwks".takeIf { oidc },
            if (oidc) "$issuer/auth" else definition.authorizationUri,
            if (oidc) "$issuer/token" else definition.tokenUri,
            if (oidc) "$issuer/userinfo" else definition.userInfoUri,
            if (oidc) "sub" else definition.subjectAttribute,
            if (oidc) "[\"openid\"]" else "[\"read:user\"]",
            "client-${definition.registration}",
        )
        val metadata = if (oidc) "{\"issuer\":\"$issuer\"}" else "{\"protocol\":\"oauth2\"}"
        jdbc.update(
            "INSERT INTO public.auth_provider_versions (provider_id, revision, metadata_digest, metadata_json) VALUES (?, 1, ?, ?::jsonb)",
            id,
            "d".repeat(DIGEST_LENGTH),
            metadata,
        )
        return id
    }

    private fun legacyPerson(
        jdbc: JdbcTemplate,
        email: String,
        provider: String,
        subject: String,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'Legacy', ?, ?, TRUE, FALSE)",
            id,
            email,
            provider,
            subject,
        )
        return id
    }

    private fun disposition(
        jdbc: JdbcTemplate,
        user: UUID,
    ): String? =
        jdbc.queryForObject(
            "SELECT disposition FROM public.auth_directory_inventory WHERE source_kind = 'system_user' AND source_id = ?",
            String::class.java,
            user,
        )

    private fun backfill(
        db: SharedE2e.SharedPostgresRef,
        migrator: JdbcTemplate,
        historical: Boolean = false,
    ): Int {
        val source = DriverManagerDataSource(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password)
        val mapper = ObjectMapper()
        val repository = AuthProviderRepository(migrator, mapper)
        val history = if (historical) V78ProviderNamespaceHistory(migrator, mapper) else repository
        return ProviderNamespaceBackfill(repository, DataSourceTransactionManager(source), adapter, history = history).run()
    }

    private fun claim(
        directory: SharedLoginDirectoryCoordinator,
        email: String,
        credential: VerifiedCredentialInput,
    ) = directory.execute(
        DirectoryReservationCommand<Unit>(
            intentKind = ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
            actorSide = "system",
            actorId = "test",
            side = LoginSide.SYSTEM,
            localAccountId = UUID.randomUUID(),
            rawEmail = email,
            credential = credential,
        ) {},
    )

    /** Flyway reaches this module at run time only, so it is configured by name. */
    private fun migrate(
        db: SharedE2e.SharedPostgresRef,
        target: String,
    ) {
        val flywayType = Class.forName("org.flywaydb.core.Flyway")
        val config = flywayType.getMethod("configure").invoke(null)
        config.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(config, db.jdbcUrl, MetadataLogins.MIGRATOR, db.password)
        config.javaClass.getMethod("locations", Array<String>::class.java).invoke(config, arrayOf("filesystem:${resource("db/migration")}"))
        config.javaClass.getMethod("target", String::class.java).invoke(config, target)
        config.javaClass.getMethod("placeholders", Map::class.java).invoke(config, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        flywayType.getMethod("migrate").invoke(config.javaClass.getMethod("load").invoke(config))
    }

    private fun resource(relative: String): File {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        return File(root, "modules/app/src/main/resources/$relative")
    }

    private companion object {
        const val STD = "std-oidc"
        const val GITHUB = "github"
        const val GITHUB_TEAM = "github-team"
        const val NAMESPACE_SPLIT = "namespace_split_forbidden"
        const val ALIAS = "corp-alias"
        const val GENERIC = "generic-oauth"
        const val LOOSE = "loose-alias"
        const val HTTP_CONFLICT = 409
        const val DIGEST_LENGTH = 64
    }
}
