package co.datapipelines.pages

import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.pages.internal.StructuredDecoder

/** The V78 codecs and their wire requirements, independent of the capabilities resource. */
object DesignFormat {
    val catalog = (ComponentTemplate.entries.map { it.wire } + LayoutTemplate.entries.map { it.wire }).sorted()
    val formats = mapOf("page" to 1..2, "shape" to 1..1)

    fun of(design: CompiledDesign): Int = if (design.pageSummary?.hasDemo == true) 2 else 1

    /** Inspect historical bytes without resolving live references, querying sources or applying current request limits. */
    fun retained(
        kind: DesignKind,
        format: Int,
        bytes: ByteArray,
    ): Set<String> {
        val body = requireNotNull(StructuredDecoder.decode(bytes, bytes.size.toLong())) { "Invalid retained design" }
        val sample = kind == DesignKind.PAGE && body["demo"] != null
        require(format == if (sample) 2 else 1) { "Inconsistent retained design format" }
        if (kind == DesignKind.SHAPE) return emptySet()
        val ids = mutableSetOf(requireNotNull(body["layout"] as? String))
        val slots = requireNotNull(body["slots"] as? Map<*, *>)
        for (instances in slots.values) {
            for (instance in requireNotNull(instances as? List<*>)) {
                ids += requireNotNull((instance as? Map<*, *>)?.get("component") as? String)
            }
        }
        return ids
    }
}
