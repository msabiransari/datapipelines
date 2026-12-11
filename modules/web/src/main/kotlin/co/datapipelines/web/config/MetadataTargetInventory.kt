package co.datapipelines.web.config

import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.datasources.DatasourceRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton

/**
 * The upgrade inventory of #1236 (datasources.md §5.9): every saved datasource the metadata-target rule refuses,
 * logged once per start-up and opened never.
 *
 * It does not stop the boot. The refused rows are unusable until an operator repoints them, and the operator needs a
 * running application to do that in; every other datasource keeps working.
 *
 * Each row costs one WARN carrying an escaped, bounded name and a closed reason. The row's URL and login are what the
 * operator must look at, and they are in the datasource screen, not in the log.
 */
class MetadataTargetInventory(
    private val registry: DatasourceRegistry,
) : SmartInitializingSingleton {
    private val log = LoggerFactory.getLogger(MetadataTargetInventory::class.java)

    override fun afterSingletonsInstantiated() {
        val conflicts = registry.metadataTargetConflicts()
        conflicts.take(MAX_LOGGED).forEach { conflict ->
            log.warn(
                "event=datasource.metadata_target_conflict name={} reason={} code={}",
                conflict.name,
                conflict.reason.wire,
                DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN,
            )
        }
        if (conflicts.isNotEmpty()) {
            log.warn("event=datasource.metadata_target_conflicts total={} logged={}", conflicts.size, minOf(conflicts.size, MAX_LOGGED))
        }
    }

    private companion object {
        /** A bound on the log, not on the rule: the total is always reported and every conflict is refused. */
        const val MAX_LOGGED = 100
    }
}
