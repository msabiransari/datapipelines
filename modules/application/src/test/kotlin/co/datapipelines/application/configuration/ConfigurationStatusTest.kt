package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.SettingReading.Result
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ConfigurationStatusTest {
    private val rows = CommandMemory()
    private val fixture = CommandFixture(rows)
    private val build = fixture.build().start()
    private var found: List<ConfigurationInstance> = emptyList()
    private val serving = UUID.fromString("00000000-0000-4000-9000-000000000001")

    init {
        build.save(fixture.head(), edit(7)).payload()
    }

    @Test
    fun `the answer has the fields of the contract and no other`() {
        val inputs =
            mapOf(
                DAYS to StartupInput(StartupInput.State.OBSERVED, ConfigurationInputKind.ENVIRONMENT, "TEST_WINDOW_DAYS", num(30)),
                NOTE to StartupInput(StartupInput.State.INVALID_IGNORED, ConfigurationInputKind.ENVIRONMENT),
            )
        val note = SettingReading(Result.NO_SAMPLE)
        found =
            listOf(
                instance(serving, startup = inputs, readings = mapOf(DAYS to SettingReading(Result.READ, num(7)), NOTE to note)),
                instance(
                    UUID.fromString("00000000-0000-4000-9000-000000000002"),
                    label = "instance-b",
                    applied = 1,
                    attempted = 2,
                    failure = "bind_failed",
                    readings = mapOf(DAYS to SettingReading(Result.READ, num(14)), NOTE to note),
                ),
                instance(
                    UUID.fromString("00000000-0000-4000-9000-000000000003"),
                    label = "instance-c",
                    applied = null,
                    attempted = null,
                    sampledAt = null,
                    startup = mapOf(DAYS to StartupInput(StartupInput.State.ABSENT)),
                ),
            )
        val provenance = mapOf(DAYS to ManagedValueProvenance("save", "set", null, hasAudit = true))
        status(RunningValuesTestFixtures.daysApprovedRegistry(), provenance).read().wire() shouldBe statusGolden("instances")
    }

    @Test
    fun `an installation where nobody reports is an empty list, and a broken one is not`() {
        val payload = status().read()
        payload["instances"].size() shouldBe 0
        payload["revision"].longValue() shouldBe 2
        val broken = ConfigurationStatus({ ConfigurationInstances.Reading(null, emptyList()) }, POLL) { null }
        shouldThrow<ConfigurationUnavailableException> { broken.read() }.reason shouldBe ConfigurationReason.INVALID_STATE
        val failing = ConfigurationStatus({ error(CANARY) }, POLL) { null }
        shouldThrow<IllegalStateException> { failing.read() }
    }

    @Test
    fun `the first matching decision gives the status`() {
        val read = SettingReading(Result.READ, num(7))
        val old = SettingReading(Result.READ, num(14))
        val cases =
            listOf(
                Triple("current", sampled(readings = read), "applied" to null),
                Triple("behind", sampled(applied = 1, attempted = 1, readings = old), "pending" to "awaiting_revision"),
                Triple("tried and failed", failed(2, "bind_failed", old), "failed" to "bind_failed"),
                Triple("refused target", failed(2, "validation_failed", old), "failed" to "validation_failed"),
                Triple("failed for an earlier head", failed(1, "bind_failed", old), "pending" to "awaiting_revision"),
                Triple("another value", sampled(readings = SettingReading(Result.MISMATCH, num(9))), "failed" to "readback_mismatch"),
                Triple("a reading that is not the target", sampled(readings = old), "failed" to "readback_mismatch"),
                Triple("silent", sampled(expired = true, readings = read), "unknown" to "expired"),
                Triple("silent after a failure", failed(2, "bind_failed", old, expired = true), "unknown" to "expired"),
                Triple("silent and inactive", sampled(expired = true, readings = SettingReading(Result.INACTIVE)), "unknown" to "expired"),
                Triple("never sampled", instance(sampledAt = null, applied = null, attempted = null), "unknown" to "no_sample"),
                Triple("never sampled and expired", instance(sampledAt = null, expired = true), "unknown" to "no_sample"),
                Triple("inactive", sampled(readings = SettingReading(Result.INACTIVE)), "unknown" to "inactive"),
                Triple("no consumer", sampled(readings = SettingReading(Result.NO_SAMPLE)), "unknown" to "no_sample"),
                Triple("unknown key", sampled(readings = SettingReading(Result.UNSUPPORTED)), "unknown" to "unsupported_key"),
            )
        cases.forEach { (name, instance, expected) ->
            withClue(name) {
                found = listOf(instance)
                val setting = days()
                (setting["status"].textValue() to setting["reason_code"].textValue()) shouldBe expected
            }
        }
    }

    @Test
    fun `only a consumer that uses the acknowledged value has the database as its source`() {
        found = listOf(sampled(readings = SettingReading(Result.READ, num(7))))
        days()["source"].textValue() shouldBe "database"
        found = listOf(sampled(readings = SettingReading(Result.MISMATCH, num(9))))
        days().let { it["source"].textValue() to it["actual"] } shouldBe ("unknown" to num(9))
    }

    @Test
    fun `what a failed attempt read is shown only while it is fresh and the head is still the one it tried`() {
        val good = SettingReading(Result.READ, num(14))
        val other = SettingReading(Result.MISMATCH, num(99))

        fun shown(
            attempted: Long,
            expired: Boolean,
        ): List<Any?> {
            found = listOf(failed(attempted, "readback_mismatch", good, expired, mapOf(DAYS to other)))
            return days().let { listOf(it["status"].textValue(), it["reason_code"].textValue(), it["actual"], it["source"].textValue()) }
        }
        shown(2, expired = false) shouldBe listOf("failed", "readback_mismatch", num(99), "unknown")
        shown(2, expired = true) shouldBe listOf("unknown", "expired", num(14), "database")
        shown(1, expired = false) shouldBe listOf("pending", "awaiting_revision", num(14), "database")
    }

    @Test
    fun `an expired sample still shows what was read and when`() {
        found = listOf(sampled(expired = true, readings = SettingReading(Result.READ, num(14))))
        days()["actual"] shouldBe num(14)
        status().read()["instances"][0]["observed_at"].textValue() shouldBe "2026-01-01T00:00:00Z"
    }

    @Test
    fun `a startup input is kept only as far as its definition allows`() {
        val definition = checkNotNull(build.engine.shippedCatalog.find(DAYS)).definition

        fun of(
            alias: String?,
            value: JsonNode?,
        ) = StartupInput
            .of(
                definition,
                ConfigurationInputReading.Resolved(ResolvedConfigurationInput(value, ConfigurationInputKind.ENVIRONMENT, alias)),
            ).let { listOf(it.state, it.inputKind, it.alias, it.value) }

        val environment = ConfigurationInputKind.ENVIRONMENT
        of("TEST_WINDOW_DAYS", num(30)) shouldBe listOf(StartupInput.State.OBSERVED, environment, "TEST_WINDOW_DAYS", num(30))
        of("TEST_WINDOW_DAYS", num(0)) shouldBe listOf(StartupInput.State.INVALID_IGNORED, environment, "TEST_WINDOW_DAYS", null)
        of("TEST_WINDOW_DAYS", json.textNode(CANARY)) shouldBe
            listOf(StartupInput.State.INVALID_IGNORED, environment, "TEST_WINDOW_DAYS", null)
        of(CANARY, num(30)) shouldBe listOf(StartupInput.State.OBSERVED, environment, null, num(30))
        StartupInput.of(definition, ConfigurationInputReading.Absent).state shouldBe StartupInput.State.ABSENT
        shouldThrow<IllegalArgumentException> { StartupInput(StartupInput.State.INVALID_IGNORED, value = num(1)) }
    }

    @Test
    fun `running values emits one closed state per installed key and masks unapproved descriptors`() {
        val marker = "synthetic-cred-probe-91f2"
        val catalog = RunningValuesTestFixtures.disclosureCatalog()
        val head = revisionFor(catalog)
        var forbiddenReads = 0
        val forbiddenReader =
            RunningValueReader {
                forbiddenReads++
                RunningValueReading.Value(json.textNode("jdbc:postgresql://u:$marker@db.invalid/app"), RunningValueOrigin.EXPLICIT)
            }
        val servingRow = instance(serving, applied = 1, attempted = 1)
        val payload = statusFor(head, listOf(servingRow), RunningValuesTestFixtures.disclosureRegistry(forbiddenReader)).read().wire()
        val running = payload["running_values"]
        running.fieldNames().asSequence().toSet() shouldBe catalog.settings.map { it.definition.key }.toSet()
        running[RunningValuesTestFixtures.LIVE_NUM].let {
            it.fieldNames().asSequence().toSet() shouldBe setOf("state", "value", "origin")
            it["state"].textValue() shouldBe "value"
            it["value"].intValue() shouldBe 42
            it["origin"].textValue() shouldBe "default"
        }
        val maskedKeys =
            listOf(
                RunningValuesTestFixtures.INNOCUOUS_KEY,
                RunningValuesTestFixtures.CHANGED_ID,
                RunningValuesTestFixtures.LIST_PATTERN_KEY,
                RunningValuesTestFixtures.MAP_PATTERN_KEY,
                RunningValuesTestFixtures.DB_URL,
                RunningValuesTestFixtures.ROTATED_KEY,
            )
        for (maskedKey in maskedKeys) {
            withClue(maskedKey) {
                running[maskedKey].fieldNames().asSequence().toSet() shouldBe setOf("state")
                running[maskedKey]["state"].textValue() shouldBe "masked"
            }
        }
        forbiddenReads shouldBe 0
        payload.toString().contains(marker) shouldBe false

        // Removing the approval immediately stops disclosure without touching readers.
        val removed = statusFor(head, listOf(servingRow), RunningValueRegistry.EMPTY).read().wire()["running_values"]
        removed[RunningValuesTestFixtures.LIVE_NUM].fieldNames().asSequence().toSet() shouldBe setOf("state")
        removed[RunningValuesTestFixtures.LIVE_NUM]["state"].textValue() shouldBe "masked"
    }

    @Test
    fun `duplicate running value registrations are rejected and newly introduced descriptors stay masked`() {
        val approval = RunningValuesTestFixtures.liveNumberApproval(RunningValuesTestFixtures.LIVE_NUM, 7)
        shouldThrow<IllegalArgumentException> { RunningValueRegistry(listOf(approval, approval)) }

        val extended = RunningValuesTestFixtures.disclosureCatalog(includeNewKey = true)
        val registry = RunningValueRegistry(listOf(approval))
        val running =
            statusFor(revisionFor(extended), listOf(instance(serving, applied = 1, attempted = 1)), registry)
                .read()
                .wire()["running_values"]
        running[RunningValuesTestFixtures.NEW_INTRODUCED_KEY].fieldNames().asSequence().toSet() shouldBe setOf("state")
        running[RunningValuesTestFixtures.NEW_INTRODUCED_KEY]["state"].textValue() shouldBe "masked"
        running[RunningValuesTestFixtures.LIVE_NUM]["state"].textValue() shouldBe "value"
    }

    @Test
    fun `serving evidence rules gate approved readers and isolate reader failures`() {
        val head = revisionFor(RunningValuesTestFixtures.disclosureCatalog())
        var calls = 0
        val marker = "thrown-reader-probe-7a9b"
        val registry =
            RunningValueRegistry(
                listOf(
                    RunningValueApproval(
                        RunningValuesTestFixtures.LIVE_NUM,
                        ReviewedSettingIdentity(1, SettingType.INTEGER, "seconds", SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
                        RunningValueDecision.VALUE,
                        "Live number",
                        OriginProof.STARTUP_BINDING,
                    ) {
                        calls++
                        RunningValueReading.Value(num(0), RunningValueOrigin.EXPLICIT)
                    },
                    RunningValueApproval(
                        RunningValuesTestFixtures.INNOCUOUS_KEY,
                        ReviewedSettingIdentity(1, SettingType.STRING, null, SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
                        RunningValueDecision.VALUE,
                        "Thrown reader isolation test",
                        OriginProof.STARTUP_BINDING,
                    ) { throw IllegalStateException("failure with $marker") },
                ),
            )
        for ((name, pair) in unavailableServingCases()) {
            withClue(name) {
                calls = 0
                var bootReads = 0
                val payload =
                    statusFor(head, pair.second, registry) {
                        bootReads++
                        pair.first
                    }.read().wire()
                bootReads shouldBe 1
                calls shouldBe 0
                payload["running_values"][RunningValuesTestFixtures.LIVE_NUM].let {
                    it.fieldNames().asSequence().toSet() shouldBe setOf("state")
                    it["state"].textValue() shouldBe "unknown"
                }
                payload["running_values"][RunningValuesTestFixtures.DB_URL]["state"].textValue() shouldBe "masked"
            }
        }
        calls = 0
        val fresh = statusFor(head, listOf(instance(serving, applied = 1, attempted = 1)), registry).read().wire()
        calls shouldBe 1
        fresh["running_values"][RunningValuesTestFixtures.LIVE_NUM]["value"].intValue() shouldBe 0
        fresh["running_values"][RunningValuesTestFixtures.INNOCUOUS_KEY]["state"].textValue() shouldBe "unknown"
        fresh.toString().contains(marker) shouldBe false
    }

    @Test
    fun `presence states and scalar edge values serialize with exact wire fields`() {
        val catalog = RunningValuesTestFixtures.presenceAndScalarCatalog()
        val head = revisionFor(catalog)
        var present = true
        val registry =
            RunningValueRegistry(
                listOf(
                    RunningValueApproval(
                        "test.flag",
                        ReviewedSettingIdentity(1, SettingType.BOOLEAN, null, SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
                        RunningValueDecision.VALUE,
                        "Boolean false test",
                        OriginProof.STARTUP_BINDING,
                    ) { RunningValueReading.Value(json.booleanNode(false), RunningValueOrigin.DEFAULT) },
                    RunningValueApproval(
                        "test.empty",
                        ReviewedSettingIdentity(1, SettingType.STRING, null, SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
                        RunningValueDecision.VALUE,
                        "Empty string test",
                        OriginProof.STARTUP_BINDING,
                    ) { RunningValueReading.Value(json.textNode(""), RunningValueOrigin.UNKNOWN) },
                    RunningValueApproval(
                        "test.presence-bit",
                        ReviewedSettingIdentity(1, SettingType.STRING, null, SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
                        RunningValueDecision.PRESENCE,
                        "Test-approved safe presence bit",
                        OriginProof.NONE,
                    ) { if (present) RunningValueReading.Set else RunningValueReading.NotSet },
                ),
            )
        val servingRow = instance(serving, applied = 1, attempted = 1)
        val first = statusFor(head, listOf(servingRow), registry).read().wire()["running_values"]
        first["test.flag"].let {
            it.fieldNames().asSequence().toSet() shouldBe setOf("state", "value", "origin")
            it["value"].booleanValue() shouldBe false
            it["origin"].textValue() shouldBe "default"
        }
        first["test.empty"].let {
            it["value"].textValue() shouldBe ""
            it["origin"].textValue() shouldBe "unknown"
        }
        first["test.presence-bit"].let {
            it.fieldNames().asSequence().toSet() shouldBe setOf("state")
            it["state"].textValue() shouldBe "set"
        }
        present = false
        val second = statusFor(head, listOf(servingRow), registry).read().wire()["running_values"]
        second["test.presence-bit"].let {
            it.fieldNames().asSequence().toSet() shouldBe setOf("state")
            it["state"].textValue() shouldBe "not_set"
        }
    }

    @Test
    fun `managed running values keep valid earlier applied readings and withhold disagreements or contradictions`() {
        val old = SettingReading(Result.READ, num(14))
        val rev1Origin = mapOf(DAYS to ManagedValueProvenance("import", "both", ConfigurationInputKind.PACKAGED_DEFAULT, true))
        val rev2Origin = mapOf(DAYS to ManagedValueProvenance("save", "set", null, true))

        // Pending at revision 1 while head is revision 2 retains valid actual 14 and revision 1's origin.
        val approved = RunningValuesTestFixtures.daysApprovedRegistry()
        found = listOf(sampled(readings = old, applied = 1, attempted = 1))
        val pending = status(approved, rev1Origin).read().wire()["running_values"][DAYS]
        pending["state"].textValue() shouldBe "value"
        pending["value"].intValue() shouldBe 14
        pending["origin"].textValue() shouldBe "default"

        // Failed bind_failed at revision 2 still running applied revision 1 retains valid actual 14.
        found = listOf(failed(2, "bind_failed", old))
        val bindFailed = status(approved, rev1Origin).read().wire()["running_values"][DAYS]
        bindFailed["state"].textValue() shouldBe "value"
        bindFailed["value"].intValue() shouldBe 14

        // Disagreement with unknown source must never supply a current Value.
        found = listOf(failed(2, "readback_mismatch", old, disagreement = mapOf(DAYS to SettingReading(Result.MISMATCH, num(99)))))
        status(approved, rev2Origin).read().wire()["running_values"][DAYS]["state"].textValue() shouldBe "unknown"

        // Contradictory reading claiming head revision 2 with wrong value 14 != target 7 yields unknown.
        found = listOf(sampled(readings = old, applied = 2, attempted = 2))
        status(approved, rev2Origin).read().wire()["running_values"][DAYS]["state"].textValue() shouldBe "unknown"

        // Inactive, no_sample and unsupported yield unknown.
        for (result in listOf(Result.INACTIVE, Result.NO_SAMPLE, Result.UNSUPPORTED)) {
            found = listOf(sampled(readings = SettingReading(result), applied = 2, attempted = 2))
            status(approved, rev2Origin).read().wire()["running_values"][DAYS]["state"].textValue() shouldBe "unknown"
        }
    }

    private fun unavailableServingCases(): List<Pair<String, Pair<UUID?, List<ConfigurationInstance>>>> {
        val otherBoot = UUID.fromString("00000000-0000-4000-9000-000000000099")
        val expiredServing = instance(serving, label = "instance-a", applied = 1, attempted = 1, expired = true)
        val freshPeerSameLabel = instance(otherBoot, label = "instance-a", applied = 1, attempted = 1, expired = false)
        val noSampleServing = instance(serving, sampledAt = null, applied = null, attempted = null)
        val dupServing = instance(serving, label = "instance-a-dup", applied = 1, attempted = 1)
        val wrongGen = ConfigurationInstance(SECOND, serving, "instance-a", NOW, 1, 1, null, false, emptyMap(), emptyMap())
        return listOf(
            "null boot" to (null to listOf(freshPeerSameLabel)),
            "zero matching rows (peer same label)" to (serving to listOf(freshPeerSameLabel)),
            "wrong generation" to (serving to listOf(wrongGen)),
            "multiple matching rows" to (serving to listOf(instance(serving, applied = 1, attempted = 1), dupServing)),
            "expired answering boot beside fresh peer" to (serving to listOf(expiredServing, freshPeerSameLabel)),
            "unsampled answering boot" to (serving to listOf(noSampleServing)),
        )
    }

    private fun status(
        registry: RunningValueRegistry = RunningValueRegistry.EMPTY,
        provenance: Map<String, ManagedValueProvenance> = emptyMap(),
    ): ConfigurationStatus {
        val source =
            object : ConfigurationInstances {
                override fun read(): ConfigurationInstances.Reading =
                    ConfigurationInstances.Reading(rows.startupStore().withLockedState { it.readState() }, found, provenance)
            }
        return ConfigurationStatus(source, POLL, registry) { serving }
    }

    private fun statusFor(
        head: ConfigurationRevision,
        list: List<ConfigurationInstance>,
        registry: RunningValueRegistry,
        boot: () -> UUID? = { serving },
    ): ConfigurationStatus {
        val state = ConfigurationState(false, head.id.generation, head.id.revision, NOW, true, head)
        return ConfigurationStatus({ ConfigurationInstances.Reading(state, list) }, POLL, registry, boot)
    }

    private fun revisionFor(catalog: SettingsCatalog): ConfigurationRevision =
        ConfigurationRevision(ConfigurationHead(FIRST, 1), NOW, catalog, emptyMap(), emptyMap(), 1)

    private fun days(): JsonNode = status().read()["instances"][0]["settings"][DAYS]

    private fun failed(
        attempted: Long,
        reason: String,
        reading: SettingReading,
        expired: Boolean = false,
        disagreement: Map<String, SettingReading> = emptyMap(),
    ) = instance(
        serving,
        applied = 1,
        attempted = attempted,
        failure = reason,
        expired = expired,
        readings = mapOf(DAYS to reading),
        disagreement = disagreement,
    )

    private fun sampled(
        readings: SettingReading,
        applied: Long? = 2,
        attempted: Long? = applied,
        failure: String? = null,
        expired: Boolean = false,
    ) = instance(
        serving,
        applied = applied,
        attempted = attempted,
        failure = failure,
        expired = expired,
        readings = mapOf(DAYS to readings),
    )

    private fun instance(
        boot: UUID = serving,
        label: String = "instance-a",
        sampledAt: Instant? = NOW,
        applied: Long? = 2,
        attempted: Long? = applied,
        failure: String? = null,
        expired: Boolean = false,
        startup: Map<String, StartupInput> = emptyMap(),
        readings: Map<String, SettingReading> = emptyMap(),
        disagreement: Map<String, SettingReading> = emptyMap(),
    ) = ConfigurationInstance(
        generation = FIRST,
        boot = boot,
        label = label,
        sampledAt = sampledAt,
        applied = applied,
        attempted = attempted,
        failure = failure,
        expired = expired,
        startup = startup,
        readings = readings,
        disagreement = disagreement,
    )

    private companion object {
        const val POLL = 5
    }
}

/** The status answers that both this test and the surface of the status compare with. */
internal fun statusGolden(name: String): JsonNode =
    checkNotNull(ConfigurationStatusTest::class.java.getResourceAsStream("/configuration/status/$name.json"))
        .use(CommandDocuments.JSON::readTree)
