package co.datapipelines.pipeline

import java.util.UUID

/**
 * What a template's pinned import closure reads that no pin fixes (#1288): the database's clock or a random or
 * sequence function in SQL, the clock in a script. Declared here, implemented above the template registry, which this
 * module cannot see.
 */
fun interface VolatileTemplateReads {
    /** The volatile names; empty when there are none, or when [ref] resolves to no stored version (§12.6 reports that). */
    fun inClosure(
        workspaceId: UUID,
        ref: TemplateRef,
    ): List<String>
}
