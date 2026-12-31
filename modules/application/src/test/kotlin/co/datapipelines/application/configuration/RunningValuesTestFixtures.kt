package co.datapipelines.application.configuration

/** Reusable catalog and approval fixtures for [ConfigurationStatusTest] running-values checks. */
internal object RunningValuesTestFixtures {
    const val LIVE_NUM = "test.approved-timer"
    const val INNOCUOUS_KEY = "test.innocuous-text"
    const val CHANGED_ID = "test.changed-type"
    const val LIST_PATTERN_KEY = "test.items[].name"
    const val MAP_PATTERN_KEY = "test.limits.<name>"
    const val DB_URL = "spring.datasource.url"
    const val ROTATED_KEY = "test.signing-key-material"
    const val NEW_INTRODUCED_KEY = "test.newly-introduced"

    fun daysApprovedRegistry(): RunningValueRegistry =
        RunningValueRegistry(
            listOf(
                RunningValueApproval(
                    DAYS,
                    ReviewedSettingIdentity(1, SettingType.INTEGER, "days", SettingOwner.DATABASE, ChangeVia.CONFIGURATION),
                    RunningValueDecision.VALUE,
                    "Test managed window",
                    OriginProof.MANAGED_PROVENANCE,
                ),
            ),
        )

    fun liveNumberApproval(
        key: String,
        value: Int,
    ): RunningValueApproval =
        RunningValueApproval(
            key,
            ReviewedSettingIdentity(1, SettingType.INTEGER, "seconds", SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
            RunningValueDecision.VALUE,
            "Approved live number",
            OriginProof.STARTUP_BINDING,
        ) { RunningValueReading.Value(num(value), RunningValueOrigin.DEFAULT) }

    fun disclosureRegistry(forbiddenReader: RunningValueReader): RunningValueRegistry =
        RunningValueRegistry(
            listOf(
                liveNumberApproval(LIVE_NUM, 42),
                approval(CHANGED_ID, SettingType.INTEGER, ChangeVia.DEPLOYMENT, RunningValueDecision.VALUE, forbiddenReader),
                approval(DB_URL, SettingType.STRING, ChangeVia.FIXED, RunningValueDecision.MASKED, forbiddenReader),
                approval(ROTATED_KEY, SettingType.STRING, ChangeVia.ROTATION, RunningValueDecision.VALUE, forbiddenReader),
                approval(LIST_PATTERN_KEY, SettingType.LIST_PATTERN, ChangeVia.DEPLOYMENT, RunningValueDecision.VALUE, forbiddenReader),
                approval(MAP_PATTERN_KEY, SettingType.MAP_PATTERN, ChangeVia.DEPLOYMENT, RunningValueDecision.VALUE, forbiddenReader),
            ),
        )

    private fun approval(
        key: String,
        type: SettingType,
        via: ChangeVia,
        decision: RunningValueDecision,
        reader: RunningValueReader,
    ): RunningValueApproval =
        RunningValueApproval(
            key,
            ReviewedSettingIdentity(1, type, null, SettingOwner.DEPLOYMENT, via),
            decision,
            "Fixture policy entry",
            if (decision == RunningValueDecision.MASKED) OriginProof.NONE else OriginProof.STARTUP_BINDING,
            reader,
        )

    fun disclosureCatalog(includeNewKey: Boolean = false): SettingsCatalog {
        val entries =
            listOf(
                entry(LIVE_NUM, "integer", "10", "{kind: literal, value: 10}", unit = "seconds", constraints = "{min: 1, max: 600}"),
                entry(INNOCUOUS_KEY, "string", "plain", "{kind: literal, value: plain}"),
                entry(CHANGED_ID, "string", "text", "{kind: literal, value: text}"),
                entry(LIST_PATTERN_KEY, "list_pattern", "item", "{kind: absent}"),
                entry(MAP_PATTERN_KEY, "map_pattern", "\"180\"", "{kind: absent}"),
                entry(DB_URL, "string", "jdbc:postgresql://db.example/dp", "{kind: required}", via = "fixed", apply = "fixed"),
                entry(ROTATED_KEY, "string", "<rotate>", "{kind: required}", via = "rotation", apply = "procedure"),
            ) + if (includeNewKey) listOf(entry(NEW_INTRODUCED_KEY, "string", "hello", "{kind: literal, value: hello}")) else emptyList()
        return SettingsCatalogLoader.loadReference(("settings:\n" + entries.joinToString("\n")).toByteArray())
    }

    fun presenceAndScalarCatalog(): SettingsCatalog {
        val entries =
            listOf(
                entry("test.flag", "boolean", "false", "{kind: literal, value: false}"),
                entry("test.empty", "string", "sample", "{kind: literal, value: \"\"}"),
                entry("test.presence-bit", "string", "configured", "{kind: absent}"),
            )
        return SettingsCatalogLoader.loadReference(("settings:\n" + entries.joinToString("\n")).toByteArray())
    }

    @Suppress("LongParameterList")
    private fun entry(
        key: String,
        type: String,
        example: String,
        default: String,
        unit: String? = null,
        constraints: String = "{}",
        via: String = "deployment",
        apply: String = "restart",
    ): String {
        val safeText = key.replace("<", "").replace(">", "")
        return listOfNotNull(
            "  - key: $key",
            "    version: 1",
            "    policy: DEFINITION_ONLY",
            "    category: Test",
            "    label: $safeText",
            "    description: Fixture setting for $safeText.",
            "    example: $example",
            "    example_help: Example for $safeText.",
            "    default: $default",
            "    minimum_reader_version: 1",
            "    aliases: []",
            "    type: $type",
            unit?.let { "    unit: $it" },
            "    constraints: $constraints",
            "    scope: instance",
            "    owner: deployment",
            "    change_via: $via",
            "    apply_mode: $apply",
            "    instructions: Managed outside the editor.",
        ).joinToString("\n")
    }
}
