package co.datapipelines.application.admission

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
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
}
