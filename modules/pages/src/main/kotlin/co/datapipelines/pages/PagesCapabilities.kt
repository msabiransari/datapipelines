package co.datapipelines.pages

import co.datapipelines.pages.internal.StructuredDecoder
import co.datapipelines.pages.witness.WitnessFrames

/** The immutable supported intersection. Missing names grant no support. */
class PagesCapabilities private constructor(
    catalog: Collection<String>,
    schemas: Map<String, IntRange>,
    writers: Map<String, IntRange>,
) {
    val catalogIds: Set<String> = java.util.Set.copyOf(catalog)
    val schemas: Map<String, IntRange> = java.util.Map.copyOf(schemas)
    val writers: Map<String, IntRange> = java.util.Map.copyOf(writers)

    fun covers(other: PagesCapabilities): Boolean =
        catalogIds.containsAll(other.catalogIds) && includes(schemas, other.schemas) && includes(writers, other.writers)

    private fun includes(
        available: Map<String, IntRange>,
        required: Map<String, IntRange>,
    ): Boolean =
        required.all { (name, range) ->
            available[name]?.let { range.first in it && range.last in it } == true
        }

    companion object {
        const val RESOURCE = "/co/datapipelines/pages/build-capabilities.json"
        const val SOURCE_CERTIFICATIONS_SCHEMA = 1
        private val schemasInBuild =
            DesignFormat.formats +
                mapOf(
                    "site-metadata" to OperationalInventory.SCHEMA..OperationalInventory.SCHEMA,
                    "source-certifications" to SOURCE_CERTIFICATIONS_SCHEMA..SOURCE_CERTIFICATIONS_SCHEMA,
                    "witness-journal" to WitnessFrames.FORMAT..WitnessFrames.MAX_FORMAT,
                    "content-store" to ContentStoreContract.SCHEMA..ContentStoreContract.SCHEMA,
                )
        private val writersInBuild =
            DesignFormat.formats +
                mapOf(
                    "workspace-continuity" to WorkspaceJournal.WRITER..WorkspaceJournal.WRITER,
                    "content-session" to RecordService.WRITER_PROTOCOL_VERSION..RecordService.WRITER_PROTOCOL_VERSION,
                )
        private val fields = setOf("catalogIds", "schemas", "writers")
        private val identifier = Regex("[a-z][a-z0-9-]*@[1-9][0-9]*")
        private val protocol = Regex("[a-z][a-z0-9_.-]*")

        /** Extra or missing support in either direction is an invalid build. */
        fun verifyBuild(bytes: ByteArray): PagesCapabilities {
            val build = decode(bytes)
            require(build.catalogIds == DesignFormat.catalog.toSet()) { "Packaged Pages catalog mismatch" }
            require(build.schemas == schemasInBuild) { "Packaged Pages schema mismatch" }
            require(build.writers == writersInBuild) { "Packaged Pages writer mismatch" }
            return build
        }

        /** Use the same strict UTF-8 and duplicate-key handling as the Pages compiler. */
        fun decode(bytes: ByteArray): PagesCapabilities {
            val root = requireNotNull(StructuredDecoder.decode(bytes, bytes.size.toLong()))
            require(root.keys == fields)
            val ids = root.getValue("catalogIds")
            require(ids is List<*>)
            val catalog =
                ids.map {
                    require(it is String && identifier.matches(it))
                    it
                }
            require(catalog.zipWithNext().all { (left, right) -> left < right })
            return PagesCapabilities(catalog, ranges(root["schemas"]), ranges(root["writers"]))
        }

        private fun ranges(node: Any?): Map<String, IntRange> {
            require(node is Map<*, *>)
            return node.entries.associate { (name, pair) ->
                require(name is String && protocol.matches(name))
                require(pair is List<*> && pair.size == 2)
                val low = endpoint(pair.first())
                val high = endpoint(pair.last())
                require(low <= high)
                name to low..high
            }
        }

        private fun endpoint(value: Any?): Int {
            require(value is Long && value in 1..Int.MAX_VALUE.toLong())
            return value.toInt()
        }
    }
}
