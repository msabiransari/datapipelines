package co.datapipelines.integration

import co.datapipelines.web.configuration.ActivitySetting

/** One way a primary can prove to a serving peer that it holds a history the peer must not go on with. */
internal enum class FleetDamage(
    val reason: String,
    /** The build of the peer. Only a gap needs a history of more than one version. */
    val build: FleetCatalog,
    private vararg val statements: String,
) {
    LOST_SINGLETON("missing_singleton", FleetCatalog.EDITABLE, "DELETE FROM public.system_config_state"),
    NEW_INSTALLATION(
        "unexpected_first_run",
        FleetCatalog.EDITABLE,
        FIRST_RUN,
        "DELETE FROM public.system_config_instances",
        "DELETE FROM public.system_config_audit",
        "DELETE FROM public.system_config_revisions WHERE revision = 2",
        "DELETE FROM public.system_config_revisions",
        "DELETE FROM public.system_config_settings",
    ),
    FIRST_RUN_WITH_HISTORY("invalid_state", FleetCatalog.EDITABLE, FIRST_RUN),
    OTHER_GENERATION_AT_EQUAL_REVISION(
        "generation_changed",
        FleetCatalog.EDITABLE,
        """
        INSERT INTO public.system_config_revisions
        SELECT (jsonb_populate_record(r, jsonb_build_object('generation', '$OTHER_GENERATION',
            'parent_generation', CASE WHEN r.revision > 1 THEN '$OTHER_GENERATION' END))).*
        FROM public.system_config_revisions r ORDER BY revision
        """.trimIndent(),
        "UPDATE public.system_config_state SET generation = '$OTHER_GENERATION'",
    ),
    EARLIER_REVISION("revision_regressed", FleetCatalog.EDITABLE, "UPDATE public.system_config_state SET head_revision = 1"),
    HIGHER_READER_FLOOR(
        "reader_floor_incompatible",
        FleetCatalog.EDITABLE,
        "UPDATE public.system_config_revisions SET minimum_reader_version = 99 WHERE revision = 2",
    ),
    LOST_BASELINE_AT_NEW_HEAD(
        "missing_managed_value",
        FleetCatalog.EDITABLE,
        NEXT_REVISION,
        "UPDATE public.system_config_revisions SET origins_json = " +
            "jsonb_set(origins_json, ARRAY['${ActivitySetting.KEY}', 'value'], 'null') WHERE revision = 3",
        "UPDATE public.system_config_state SET head_revision = 3",
    ),
    ALTERED_ENTRY("altered_entry", FleetCatalog.EDITABLE, RELABELLED),
    MIXED_HISTORY(
        "mixed_history",
        FleetCatalog.SUSPENDED,
        "DELETE FROM public.system_config_settings WHERE key = '${ActivitySetting.KEY}' AND version = 2",
        """
        INSERT INTO public.system_config_settings (key, version, policy, release_json, descriptor_json, exact_numbers_json)
        SELECT '${FleetCatalog.ADDED_KEY}', 1, policy, release_json || $ADDED_IDENTITY, descriptor_json || $ADDED_IDENTITY,
               exact_numbers_json
        FROM public.system_config_settings WHERE key = '${ActivitySetting.KEY}'
        """.trimIndent(),
        NEXT_REVISION,
        """
        UPDATE public.system_config_revisions SET
            versions_json = versions_json || '{"${ActivitySetting.KEY}": 1, "${FleetCatalog.ADDED_KEY}": 1}',
            values_json = values_json || '{"${FleetCatalog.ADDED_KEY}": 5}',
            origins_json = origins_json || jsonb_build_object('${FleetCatalog.ADDED_KEY}', origins_json -> '${ActivitySetting.KEY}')
        WHERE revision = (SELECT max(revision) FROM public.system_config_revisions)
        """.trimIndent(),
        "UPDATE public.system_config_state SET head_revision = head_revision + 1",
    ),
    VERSION_GAP(
        "version_gap",
        FleetCatalog.SUSPENDED,
        "DELETE FROM public.system_config_settings WHERE key = '${ActivitySetting.KEY}' AND version = 1",
    ),
    MALFORMED_DESCRIPTOR(
        "invalid_state",
        FleetCatalog.EDITABLE,
        "UPDATE public.system_config_settings SET descriptor_json = '{\"type\": 5}' WHERE key = '${ActivitySetting.KEY}'",
    ),
    ;

    /** Saves the whole installed configuration aside, then damages it. */
    fun inflict(site: FleetInstallation) {
        SAVED.forEach { site.execute("CREATE TABLE public.fleet_saved_$it AS SELECT * FROM public.system_config_$it") }
        inOneCommit(site, statements.toList())
    }

    /** Puts back what [inflict] found, except for the reports. */
    fun repair(site: FleetInstallation) =
        inOneCommit(
            site,
            listOf(
                "TRUNCATE public.system_config_state, public.system_config_audit, public.system_config_commands, " +
                    "public.system_config_instances, public.system_config_revisions, public.system_config_settings",
            ) + SAVED.reversed().map { "INSERT INTO public.system_config_$it SELECT * FROM public.fleet_saved_$it" },
        )

    /** A peer may read at any moment, and must see the damage whole. */
    private fun inOneCommit(
        site: FleetInstallation,
        work: List<String>,
    ) = site.execute(work.joinToString(";\n"))

    private companion object {
        val SAVED = listOf("state", "audit", "revisions", "settings")
    }
}

private const val OTHER_GENERATION = "00000000-0000-4000-8000-0000000000ff"
private const val FIRST_RUN =
    "UPDATE public.system_config_state SET first_run = TRUE, generation = NULL, head_revision = NULL, initialized_at = NULL"
private const val ADDED_IDENTITY = "'{\"key\": \"${FleetCatalog.ADDED_KEY}\", \"aliases\": [\"DP_FLEET_ADDED_DAYS\"]}'::jsonb"
private const val RELABELLED =
    "UPDATE public.system_config_settings SET release_json = jsonb_set(release_json, '{label}', '\"Another label\"'), " +
        "descriptor_json = jsonb_set(descriptor_json, '{label}', '\"Another label\"') WHERE key = '${ActivitySetting.KEY}'"
private const val NEXT_REVISION =
    """
    INSERT INTO public.system_config_revisions (generation, revision, versions_json, minimum_reader_version, values_json,
        origins_json, exact_numbers_json, parent_generation, parent_revision, actor, action)
    SELECT r.generation, r.revision + 1, versions_json, minimum_reader_version, values_json, origins_json, exact_numbers_json,
           r.generation, r.revision, 'fixture:operator', 'save'
    FROM public.system_config_revisions r JOIN public.system_config_state s
      ON r.generation = s.generation AND r.revision = s.head_revision
    """
