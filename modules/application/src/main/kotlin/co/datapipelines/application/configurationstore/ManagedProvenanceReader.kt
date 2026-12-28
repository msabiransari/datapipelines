package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ManagedValueProvenance
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * Private read helper for managed running-value provenance inside [MetadataConfigurationStatus]'s existing
 * repeatable-read read-only transaction. Selects the latest effective value action (or missing audit / generation root)
 * for one key through the serving boot's applied revision, returning only action and input kind metadata.
 */
internal class ManagedProvenanceReader(
    private val jdbc: JdbcTemplate,
) {
    fun read(
        generation: UUID,
        key: String,
        appliedRevision: Long,
    ): ManagedValueProvenance? =
        jdbc
            .query(
                """
                SELECT r.action AS revision_action,
                       r.origins_json -> ? ->> 'input_kind' AS import_input_kind,
                       (
                           SELECT elem ->> 'action'
                           FROM jsonb_array_elements(a.changes_json) WITH ORDINALITY AS ch(elem, ord)
                           WHERE elem ->> 'key' = ?
                             AND elem ->> 'action' IN ('set', 'reset', 'restore', 'both')
                           ORDER BY ord DESC
                           LIMIT 1
                       ) AS change_action,
                       (a.event_id IS NOT NULL) AS has_audit
                FROM public.system_config_revisions r
                LEFT JOIN public.system_config_audit a
                  ON a.generation = r.generation AND a.revision = r.revision AND a.outcome = 'success'
                WHERE r.generation = ? AND r.revision <= ?
                  AND (
                      a.event_id IS NULL
                      OR r.action IN ('import', 'rotate')
                      OR EXISTS (
                          SELECT 1
                          FROM jsonb_array_elements(a.changes_json) AS elem
                          WHERE elem ->> 'key' = ?
                            AND elem ->> 'action' IN ('set', 'reset', 'restore', 'both')
                      )
                  )
                ORDER BY r.revision DESC
                LIMIT 1
                """.trimIndent(),
                { row, _ ->
                    ManagedValueProvenance(
                        revisionAction = row.getString("revision_action"),
                        changeAction = row.getString("change_action"),
                        importInputKind = inputKind(row.getString("import_input_kind")),
                        hasAudit = row.getBoolean("has_audit"),
                    )
                },
                key,
                key,
                generation,
                appliedRevision,
                key,
            ).singleOrNull()

    private fun inputKind(raw: String?): ConfigurationInputKind? =
        raw?.let { token -> ConfigurationInputKind.entries.firstOrNull { it.wire == token } }
}
