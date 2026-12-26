package co.datapipelines.pages

import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.LayoutTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class PagesBuildCapabilitiesParityTest {
    private val resource = requireNotNull(javaClass.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val json = resource.decodeToString()

    @Test
    fun exactPackagedInventory() {
        assertEquals(DesignFormat.catalog.toSet(), PagesCapabilities.verifyBuild(resource).catalogIds)
        val templates = ComponentTemplate.entries.map { it.wire } + LayoutTemplate.entries.map { it.wire }
        val expected = mapOf("page" to 1..2, "shape" to 1..1)
        val build = PagesCapabilities.verifyBuild(resource)
        assertEquals(templates.size, templates.toSet().size)
        assertEquals(templates.sorted(), build.catalogIds.sorted())
        assertEquals(expected, build.schemas)
        assertEquals(expected, build.writers)
        for (decode in listOf(PagesCapabilities.Companion::decode, PagesCapabilities.Companion::verifyBuild)) {
            assertEquals(build.schemas, decode(resource).schemas)
            assertEquals(build.writers, decode(resource).writers)
        }
    }

    @TestFactory
    fun incompleteOrOverstatedBuild() =
        listOf(
            "omitted component" to json.replace("\"heading@1\", ", ""),
            "replaced component" to json.replace("heading@1", "ghost@1"),
            "invented layout" to json.replace("\"table@1\"", "\"supplement@1\", \"table@1\""),
            "understated schema" to json.replaceFirst("[1, 2]", "[1, 1]"),
            "overstated schema" to json.replaceFirst("[1, 2]", "[1, 3]"),
            "understated writer" to json.replaceAfter("\"writers\":", """ {"page":[1,1],"shape":[1,1]}}"""),
            "overstated writer" to json.replaceAfter("\"writers\":", """ {"page":[1,3],"shape":[1,1]}}"""),
        ).map { (name, changed) ->
            dynamicTest(name) {
                assertNotEquals(json, changed)
                val bytes = changed.toByteArray()
                PagesCapabilities.decode(bytes)
                val failure = assertThrows(IllegalArgumentException::class.java) { PagesCapabilities.verifyBuild(bytes) }
                val section =
                    if (name.endsWith("writer")) {
                        "writer"
                    } else if (name.endsWith("schema")) {
                        "schema"
                    } else {
                        "catalog"
                    }
                assertEquals("Packaged Pages $section mismatch", failure.message)
            }
        }

    @TestFactory
    fun strictDocuments() =
        listOf(
            "unsorted" to json.replace("\"heading@1\", \"list@1\"", "\"list@1\", \"heading@1\""),
            "duplicate identifier" to json.replace("list@1", "heading@1"),
            "extra root member" to json.replaceFirst("{", """{"extra":false,"""),
            "duplicate root member" to json.replaceFirst("{", """{"schemas":{},"""),
            "duplicate family" to json.replaceFirst("\"shape\":", """"shape":[1,1],"shape":"""),
            "zero lower bound" to json.replaceFirst("[1, 2]", "[0, 2]"),
            "fractional upper bound" to json.replaceFirst("[1, 2]", "[1, 1.5]"),
            "reversed range" to json.replaceFirst("[1, 2]", "[2, 1]"),
        ).map { (name, changed) ->
            dynamicTest(name) {
                assertNotEquals(json, changed)
                val bytes = changed.toByteArray()
                assertThrows(IllegalArgumentException::class.java) { PagesCapabilities.decode(bytes) }
                assertThrows(IllegalArgumentException::class.java) { PagesCapabilities.verifyBuild(bytes) }
            }
        }
}
