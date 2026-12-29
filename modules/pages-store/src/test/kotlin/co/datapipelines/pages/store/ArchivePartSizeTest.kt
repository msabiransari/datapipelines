package co.datapipelines.pages.store

import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** An object store refuses the 10,001st part of an upload, which a large base would otherwise reach after hours. */
class ArchivePartSizeTest {
    @Test
    fun `a part grows only when the object would need more than ten thousand of them`() {
        S3ArchiveStore.partBytes(1L) shouldBe SMALLEST
        S3ArchiveStore.partBytes(SMALLEST * PARTS) shouldBe SMALLEST
        listOf(SMALLEST * PARTS + 1L, 100 * GIB, 5_000 * GIB).forEach { length ->
            Math.ceilDiv(length, S3ArchiveStore.partBytes(length).toLong()) shouldBeLessThanOrEqual PARTS
        }
        S3ArchiveStore.partBytes(100 * GIB) shouldBe 10_737_419
    }

    private companion object {
        const val SMALLEST = 5 * 1024 * 1024
        const val PARTS = 10_000L
        const val GIB = 1_073_741_824L
    }
}
