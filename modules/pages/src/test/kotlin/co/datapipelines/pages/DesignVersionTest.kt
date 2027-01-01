package co.datapipelines.pages

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

class DesignVersionTest {
    @Test
    fun `a repository snapshot keeps its canonical bytes and pins when its caller reuses the buffers`() {
        val address = DesignAddress(UUID.randomUUID(), DesignKind.PAGE, UUID.randomUUID())
        val compiled =
            Pages.compiler().compile(PagesFixtures.bytes(PagesFixtures.DIRECTORY), PagesFixtures.context()) as CompileResult.Compiled
        val bytes = compiled.design.canonical
        val pins = compiled.pins.toMutableList()
        val requirements = compiled.requirements.toMutableList()
        val snapshot =
            DesignVersion(
                DesignHead(address, compiled.design.name, 1, null),
                1,
                DesignStatus.DRAFT,
                1,
                compiled.design.digest,
                bytes,
                pins,
                requirements,
            )
        pins.isNotEmpty() shouldBe true
        pins.clear()
        requirements.clear()
        bytes.fill(0)
        snapshot.canonical.fill(0)
        snapshot.canonical.contentEquals(compiled.design.canonical) shouldBe true
        snapshot.pins shouldBe compiled.pins
        snapshot.requirements shouldBe compiled.requirements
    }
}
