package co.datapipelines.auth

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor

/**
 * A registry update answers "unchanged" when the planned row equals the stored one (#1293 round 2), so every column of
 * [AuthProviderRow] must take part in its equality: a column left out is an edit answered 200 and never written.
 */
class AuthProviderRowEqualityTest {
    private val constructor = requireNotNull(AuthProviderRow::class.primaryConstructor)

    @Test
    fun `a row differing in any one column is not equal`() {
        val base = row(changed = null)
        val blind = constructor.parameters.filter { row(changed = it.name) == base }.map { it.name }
        blind.shouldBeEmpty()
        constructor.parameters.size shouldBe COLUMN_COUNT
    }

    @Test
    fun `the sealed secret is compared by content and never by reference`() {
        val one = row(changed = null)
        val other = one.copy(clientSecretSealed = one.clientSecretSealed?.copyOf())
        other shouldBe one
        other.hashCode() shouldBe one.hashCode()
        one.copy(clientSecretSealed = null) shouldNotBe one
    }

    @Test
    fun `trust revision takes part in the row hash`() {
        val one = row(changed = null)
        val next = one.copy(trustRevision = one.trustRevision + 1)
        next.hashCode() shouldNotBe one.hashCode()
        next.copy().hashCode() shouldBe next.hashCode()
    }

    private fun row(changed: String?): AuthProviderRow =
        constructor.callBy(constructor.parameters.associateWith { valueOf(it, if (it.name == changed) 1 else 0) })

    private fun valueOf(
        parameter: KParameter,
        variant: Int,
    ): Any =
        when (parameter.type.classifier as KClass<*>) {
            String::class -> "${parameter.name}-$variant"
            UUID::class -> UUID.nameUUIDFromBytes("uuid-$variant".toByteArray())
            Boolean::class -> variant == 1
            Int::class -> 1 + variant
            Long::class -> 1L + variant
            Instant::class -> Instant.parse("2026-12-01T00:00:00Z").plusSeconds(variant.toLong())
            List::class -> listOf("item-$variant")
            ByteArray::class -> byteArrayOf(variant.toByte())
            else -> error("No sample value for ${parameter.name}")
        }

    private companion object {
        /** Every column of `public.auth_providers` the row carries; a new one moves this number and joins the equality. */
        const val COLUMN_COUNT = 33
    }
}
