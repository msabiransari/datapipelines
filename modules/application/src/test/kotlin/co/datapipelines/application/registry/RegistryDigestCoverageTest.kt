package co.datapipelines.application.registry

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

/**
 * A3 b of #1293 round 2: every field of every registry command value, except the idempotency key and the correlation id,
 * changes the request digest. The fields are enumerated by reflection, so a field added later and left out of the
 * canonical form turns this test red.
 */
class RegistryDigestCoverageTest {
    private val digester = RegistryRequestDigester(ByteArray(KEY_BYTES) { (it + 3).toByte() })

    @Test
    fun `every field of every command changes its digest`() {
        val uncovered = mutableListOf<String>()
        var cases = 0
        COMMANDS.forEach { type ->
            val base = instance(type, variant = 0)
            val baseDigest = digester.digest(type.simpleName.orEmpty(), TARGET, base)
            fields(type).forEach { field ->
                cases++
                val changed = instance(type, variant = 0, changed = field.name)
                if (digester.digest(type.simpleName.orEmpty(), TARGET, changed) ==
                    baseDigest
                ) {
                    uncovered += "${type.simpleName}.${field.name}"
                }
            }
        }
        uncovered.shouldBeEmpty()
        cases shouldBe COMMANDS.sumOf { fields(it).size }
        cases shouldBe FIELD_COUNT
    }

    @Test
    fun `the idempotency key and the correlation id never change a digest`() {
        COMMANDS.forEach { type ->
            val base = digester.digest("k", TARGET, instance(type, variant = 0))
            requireNotNull(type.primaryConstructor).parameters.filter { it.name in RegistryRequestDigester.EXCLUDED }.forEach { field ->
                digester.digest("k", TARGET, instance(type, variant = 0, changed = field.name)) shouldBe base
            }
        }
    }

    private fun fields(type: KClass<*>): List<KParameter> =
        requireNotNull(type.primaryConstructor).parameters.filter { it.name !in RegistryRequestDigester.EXCLUDED }

    /** Builds [type] with every parameter set; [changed] gets a second, different value. */
    private fun instance(
        type: KClass<*>,
        variant: Int,
        changed: String? = null,
    ): Any {
        val constructor = requireNotNull(type.primaryConstructor)
        val args = constructor.parameters.associateWith { valueOf(it.type, if (it.name == changed) variant + 1 else variant) }
        return constructor.callBy(args)
    }

    private fun valueOf(
        type: KType,
        variant: Int,
    ): Any? {
        val classifier = type.classifier as KClass<*>
        return when (classifier) {
            String::class -> "value-$variant"
            Long::class -> 10L + variant
            Int::class -> 10 + variant
            Boolean::class -> variant % 2 == 1
            UUID::class -> UUID.nameUUIDFromBytes("uuid-$variant".toByteArray())
            Instant::class -> Instant.parse("2026-01-01T00:00:00Z").plusSeconds(variant.toLong())
            List::class -> listOf("item-$variant")
            else -> instance(classifier, variant)
        }
    }

    private companion object {
        const val KEY_BYTES = 32
        const val TARGET = "target"

        /** Every field the fourteen command values have today, minus the two excluded ones: a new field moves this number. */
        const val FIELD_COUNT = 75

        val COMMANDS: List<KClass<*>> =
            listOf(
                ProviderCreateCommand::class,
                ProviderUpdateCommand::class,
                ProviderRevokeCommand::class,
                ProviderBindingCreateCmd::class,
                ProviderBindingUpdateCmd::class,
                ClientCreateCmd::class,
                ClientUpdateCmd::class,
                ServiceCreateCmd::class,
                ServiceUpdateCmd::class,
                AdmissionCreateCmd::class,
                AdmissionUpdateCmd::class,
                TenantBindingCreateCmd::class,
                TenantBindingUpdateCmd::class,
                RevokeByRevisionCmd::class,
            )
    }
}
