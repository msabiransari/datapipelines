package co.datapipelines.mcp.docs

/** Acquires one published manual for an authorized call. */
fun interface DocSetSource {
    fun capture(): DocSet
}
