package co.datapipelines.application.admission

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class WriteSettlementPackageTest {
    @Test
    fun `packaged v1 scripts match pinned SHA-256 digests and contain only pure SQL`() {
        WriterSettlementPackage.verifyPackageIntegrity().shouldBeTrue()
        val sums = WriterSettlementPackage.parseChecksums()
        sums["install.sql"] shouldBe WriterSettlementPackage.EXPECTED_INSTALL_SHA256
        sums["verify.sql"] shouldBe WriterSettlementPackage.EXPECTED_VERIFY_SHA256
        WriterSettlementPackage.sha256Hex(WriterSettlementPackage.installBytes()) shouldBe
            WriterSettlementPackage.EXPECTED_INSTALL_SHA256
        WriterSettlementPackage.sha256Hex(WriterSettlementPackage.verifyBytes()) shouldBe
            WriterSettlementPackage.EXPECTED_VERIFY_SHA256

        for (sql in listOf(WriterSettlementPackage.installSql(), WriterSettlementPackage.verifySql())) {
            sql shouldNotContain "\\set"
            sql shouldNotContain "\\echo"
            sql shouldNotContain "\\i "
        }
    }

    @Test
    fun `expected routine bodies cover all seven packaged settlement routines`() {
        val bodies = WriterSettlementPackage.expectedRoutineBodies()
        bodies shouldHaveSize 7
        bodies.keys shouldContainExactlyInAnyOrder
            listOf(
                "dp_settlement.cancel",
                "dp_settlement.claim",
                "dp_settlement.enforce_contract_immutability",
                "dp_settlement.enforce_immutability",
                "dp_settlement.finish",
                "dp_settlement.forbid_committed_claimed",
                "dp_settlement.lookup",
            )
    }

    @Test
    fun `verify sql pins the digest of every routine body install sql ships`() {
        val digests = WriterSettlementPackage.expectedRoutineBodyDigests()
        digests shouldHaveSize 7
        for (digest in digests) WriterSettlementPackage.verifySql() shouldContain "'$digest'"
    }

    @Test
    fun `verify sql and the JVM verifier compare the same catalog queries with the same expected rows`() {
        val verifySql = collapsed(WriterSettlementPackage.verifySql())
        val queries =
            with(WriterSettlementCatalog) {
                listOf(
                    RELATIONS_SQL,
                    EXTRA_OBJECTS_SQL,
                    COLUMNS_SQL,
                    CONSTRAINTS_SQL,
                    TRIGGERS_SQL,
                    ROUTINES_SQL,
                    ROUTINE_BODIES_SQL,
                    RUNTIME_RIGHTS_SQL,
                )
            }
        for (query in queries) verifySql shouldContain collapsed(query)

        val expected =
            with(WriterSettlementCatalog) {
                EXPECTED_RELATIONS + EXPECTED_COLUMNS + EXPECTED_CONSTRAINTS + EXPECTED_TRIGGERS + EXPECTED_ROUTINES
            } + WriterSettlementPackage.expectedRoutineBodyDigests()
        for (row in expected) verifySql shouldContain collapsed("'${row.replace("'", "''")}'")
        // Every array literal row in verify.sql is one of those, so neither side can expect more than the other
        Regex("IS DISTINCT FROM ARRAY\\[(.*?)\\n    ]", RegexOption.DOT_MATCHES_ALL)
            .findAll(WriterSettlementPackage.verifySql())
            .sumOf { array -> array.groupValues[1].lines().count { it.isNotBlank() } } shouldBe expected.size
    }

    private fun collapsed(sql: String): String = sql.replace(Regex("\\s+"), " ").trim()
}
