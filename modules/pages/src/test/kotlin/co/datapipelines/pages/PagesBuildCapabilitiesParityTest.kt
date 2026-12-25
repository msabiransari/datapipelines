package co.datapipelines.pages

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PagesBuildCapabilitiesParityTest {
    private val resource = requireNotNull(javaClass.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }

    @Test
    fun exactPackagedInventory() {
        assertEquals(DesignFormat.catalog.toSet(), PagesCapabilities.verifyBuild(resource).catalogIds)
    }

    @Test
    fun incompleteOrOverstatedBuild() {
        val json = resource.decodeToString()
        val mutants =
            listOf(
                json.replace("\"heading@1\", ", ""),
                json.replace("heading@1", "ghost@1"),
                json.replaceFirst("[1, 2]", "[1, 3]"),
                json.replaceAfter("\"writers\":", """ {"page":[1,3],"shape":[1,1]}}"""),
            )
        for (body in mutants) {
            assertThrows(IllegalArgumentException::class.java) { PagesCapabilities.verifyBuild(body.toByteArray()) }
        }
    }
}
