package co.datapipelines.web.release

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor

/**
 * The dependency graph of a context that assembles no promotion registry: its [FamilyDescriptor] beans checked against the
 * System declarations, plus each extension that brings its declaration, its provider and its graph descriptor. A partial
 * extension is refused here as the full registry refuses it.
 */
internal object GraphSliceRegistry {
    fun assemble(
        descriptors: List<FamilyDescriptor<*>>,
        declarations: List<PromotableFamilyDescriptor>,
        providers: List<PromotableFamily<*>>,
    ): FamilyRegistry {
        refuse("duplicate family declaration", repeated(declarations.map { it.key }))
        refuse("duplicate family provider", repeated(providers.map { it.descriptor.key }))
        val builtIns = BuiltInPromotableFamilies.ALL.associateBy { it.key }
        refuse("built-in family declared otherwise", declarations.filter { it.key in builtIns && it != builtIns[it.key] }.map { it.key })
        val declared = declarations.map { it.key }.filter { it !in builtIns }
        val provided = providers.map { it.descriptor.key }.filter { it !in builtIns }
        refuse("declared family missing provider", declared - provided.toSet())
        refuse("undeclared family provider", provided - declared.toSet())
        refuse("declared family missing graph descriptor", declared - descriptors.mapTo(HashSet()) { it.key })
        val admitted = (builtIns.values + declarations).associate { it.key to it.capabilities }
        return FamilyRegistry.assemble(descriptors, admitted, if (declared.isEmpty()) "production" else "declared")
    }

    private fun repeated(keys: List<FamilyKey>): List<FamilyKey> =
        keys
            .groupBy { it }
            .filterValues { it.size > 1 }
            .keys
            .toList()

    private fun refuse(
        reason: String,
        keys: List<FamilyKey>,
    ) = require(keys.isEmpty()) { "$reason: ${keys.joinToString { it.wire }}" }
}
