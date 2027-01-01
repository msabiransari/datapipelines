package co.datapipelines.pages.store

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ObserverPagesStoreP4CommandsPostgresTest {
    @Test
    fun `A2 uncertain observer reply returns the committed charge`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).uncertainReply() }
    }

    @Test
    fun `A2 partial backup reservation rolls back before reporting busy`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).rollback() }
    }

    @Test
    fun `A2 SIGTERM joins an in-flight observer before process exit`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).terminate() }
    }

    @Test
    fun `A2 receiver restart proves orphan sessions drained even at full allowance`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).restart() }
    }
}
