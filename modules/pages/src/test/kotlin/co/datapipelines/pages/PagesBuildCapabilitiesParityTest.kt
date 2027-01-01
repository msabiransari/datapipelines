package co.datapipelines.pages

import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.WitnessFrames
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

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
        assertEquals(
            expected +
                mapOf(
                    "site-metadata" to 1..1,
                    "source-certifications" to 1..1,
                    "witness-journal" to 1..2,
                    "content-store" to 1..1,
                ),
            build.schemas,
        )
        assertEquals(
            expected + mapOf("workspace-continuity" to 1..1, "content-session" to 1..1),
            build.writers,
        )
        for (decode in listOf(PagesCapabilities.Companion::decode, PagesCapabilities.Companion::verifyBuild)) {
            assertEquals(build.schemas, decode(resource).schemas)
            assertEquals(build.writers, decode(resource).writers)
        }
    }

    @Test
    fun operationalProtocols() {
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val migrations = root.resolve("modules/app/src/main/resources/db/migration")
        val migration = Files.list(migrations).use { paths -> paths.toList().single { it.fileName.toString().startsWith("V83__") } }
        val ddl = Files.readString(migration)
        val tables = Regex("CREATE TABLE public\\.([a-z_]+)").findAll(ddl).map { it.groupValues[1] }.toSet()
        assertEquals(11, tables.size)
        assertEquals(tables, OperationalInventory.tables.toSet())
        val sql = Files.readString(root.resolve("modules/pages-store/src/main/resources/witness/v1/bootstrap.sql"))
        val build = PagesCapabilities.verifyBuild(resource)
        val journalRange = build.schemas.getValue("witness-journal")
        assertEquals(WitnessFrames.FORMAT..WitnessFrames.MAX_FORMAT, journalRange)
        assertEquals(true, "CHECK (protocol = ${WitnessFrames.FORMAT})" in sql && "AND protocol = ${WitnessFrames.FORMAT}" in sql)
        assertEquals(WorkspaceJournal.WRITER, build.writers.getValue("workspace-continuity").single())
        assertEquals(ContentStoreContract.SCHEMA, build.schemas.getValue("content-store").single())
        assertEquals(RecordService.WRITER_PROTOCOL_VERSION, build.writers.getValue("content-session").single())
        val contentSql = Files.readString(root.resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql"))
        for (table in ContentStoreContract.tables) {
            assertEquals(true, "CREATE TABLE \"\${contentSchema}\".$table" in contentSql)
        }
        for (view in ContentStoreContract.views) {
            assertEquals(true, "CREATE VIEW \"\${contentSchema}\".$view" in contentSql)
        }
    }

    @Test
    fun editorialRecordWriterProtocolParity() {
        val writer = RecordService()
        assertEquals(1, RecordService.WRITER_PROTOCOL_VERSION)
        assertEquals("pages.editorial.record-writer", RecordService.WRITER_ADAPTER_ID)
        assertEquals(0L, writer.counters.writes.get())
        val decoded = PagesCapabilities.decode(resource)
        val expected = RecordService.WRITER_PROTOCOL_VERSION..RecordService.WRITER_PROTOCOL_VERSION
        val actual = decoded.writers["content-session"]
        assertEquals(
            expected,
            actual,
            "Packaged writers.content-session range $actual disagrees with ${RecordService.WRITER_ADAPTER_ID} ($expected)",
        )
        val verified = PagesCapabilities.verifyBuild(resource)
        assertEquals(expected, verified.writers.getValue("content-session"))
    }

    @Test
    fun levelOneAndLevelTwoWitnessFrames() {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val genesisBytes = WitnessFrames.encode(identity, null, 1L, WitnessKind.ENROLL, "{}".toByteArray())
        val genesis = WitnessFrames.decode(genesisBytes, identity)
        assertEquals(1, genesis.format)
        val pin =
            RegisteredMigrationPin(
                installationId = identity.installation,
                workspaceId = UUID.randomUUID(),
                bindingId = UUID.randomUUID(),
                bindingGeneration = 1L,
                operationId = UUID.randomUUID(),
                installedAt = "2026-12-28T00:00:00Z",
                writerContractVersion = 1,
                dedicatedLogin = "writer_runtime",
            )
        val pinBytes =
            WitnessFrames.encode(
                identity,
                genesis.head,
                1L,
                WitnessKind.MEMBERSHIP,
                pin.encode(),
                format = WitnessFrames.MAX_FORMAT,
            )
        val decoded = WitnessFrames.decode(pinBytes, identity)
        assertEquals(2, decoded.format)
        assertEquals(pin, RegisteredMigrationPin.decode(decoded))
    }

    @Test
    fun sourceCertificationRegisterParity() {
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val migrations = root.resolve("modules/app/src/main/resources/db/migration")
        val matching =
            Files.list(migrations).use { paths ->
                paths
                    .toList()
                    .filter { it.fileName.toString().endsWith(".sql") }
                    .filter { Files.readString(it).contains("CREATE TABLE public.pages_source_certifications") }
            }
        assertEquals(1, matching.size, "Expected exactly one migration creating public.pages_source_certifications")
        val ddl = Files.readString(matching.single())
        val normalized = ddl.replace(Regex("\\s+"), " ")
        val hasIncarnation = Regex("incarnation_id\\s+UUID\\s+NOT\\s+NULL", RegexOption.IGNORE_CASE).containsMatchIn(normalized)
        val hasGeneration = Regex("generation\\s+BIGINT\\s+NOT\\s+NULL", RegexOption.IGNORE_CASE).containsMatchIn(normalized)
        val hasPrimaryKey =
            Regex("PRIMARY\\s+KEY\\s*\\(\\s*incarnation_id\\s*,\\s*generation\\s*\\)", RegexOption.IGNORE_CASE)
                .containsMatchIn(normalized)
        val hasCheck = "chk_pages_source_certifications_evidence_ref_bytes" in ddl
        assertEquals(true, hasIncarnation && hasGeneration && hasPrimaryKey && hasCheck)
        val derivedVersion = if (hasIncarnation && hasGeneration && hasPrimaryKey) 1..1 else 0..0
        val build = PagesCapabilities.verifyBuild(resource)
        assertEquals(derivedVersion, build.schemas.getValue("source-certifications"))
        assertEquals(PagesCapabilities.SOURCE_CERTIFICATIONS_SCHEMA..PagesCapabilities.SOURCE_CERTIFICATIONS_SCHEMA, derivedVersion)
        val preP6Json = json.replace(""", "source-certifications": [1, 1]""", "")
        val preP6 = PagesCapabilities.decode(preP6Json.toByteArray())
        val intersectedKeys = build.schemas.keys intersect preP6.schemas.keys
        assertEquals(false, "source-certifications" in intersectedKeys)
    }

    @TestFactory
    fun incompleteOrOverstatedBuild() =
        listOf(
            "omitted component" to json.replace("\"heading@1\", ", ""),
            "replaced component" to json.replace("heading@1", "ghost@1"),
            "invented layout" to json.replace("\"table@1\"", "\"supplement@1\", \"table@1\""),
            "understated schema" to json.replaceFirst("[1, 2]", "[1, 1]"),
            "overstated schema" to json.replaceFirst("[1, 2]", "[1, 3]"),
            "understated writer" to json.replaceAfter("\"writers\":", json.substringAfter("\"writers\":").replace("[1, 2]", "[1, 1]")),
            "overstated writer" to json.replaceAfter("\"writers\":", json.substringAfter("\"writers\":").replace("[1, 2]", "[1, 3]")),
            "omitted metadata schema" to json.replace(""", "site-metadata": [1, 1]""", ""),
            "omitted source-certifications schema" to json.replace(""", "source-certifications": [1, 1]""", ""),
            "overstated source-certifications schema" to
                json.replace(""""source-certifications": [1, 1]""", """"source-certifications": [1, 2]"""),
            "omitted content schema" to json.replace(""""content-store": [1, 1], """, ""),
            "invented witness schema" to json.replace("witness-journal", "unknown-journal"),
            "overstated witness schema" to json.replace(""""witness-journal": [1, 2]""", """"witness-journal": [1, 3]"""),
            "overstated continuity writer" to json.replace(""""workspace-continuity": [1, 1]""", """"workspace-continuity": [1, 2]"""),
            "overstated content writer" to json.replace(""""content-session": [1, 1]""", """"content-session": [1, 2]"""),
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
