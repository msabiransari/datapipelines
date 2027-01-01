package co.datapipelines.pages.store

import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessTarget
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.nio.file.Files
import java.nio.file.Path

/** The production startup of one serving peer over its own registry copy, with the credentials its deployment mounts. */
internal fun OperatorMatrixFixture.servingStartup(registry: Path): EnrolledStartup {
    if (backend == MatrixWitnessBackend.DIRECTORY) return EnrolledStartup(installation, WitnessTarget(location, null), registry)
    val mount = Files.createDirectories(registry.resolveSibling("witness"))
    Files.write(mount.resolve("runtime"), WitnessCoordinates.encode(mapOf("username" to pgRuntime, "password" to pgSecret)))
    Files.copy(MatrixWitnessDb.caCert, mount.resolve("root.crt"))
    return EnrolledStartup(installation, WitnessTarget(location, "runtime"), registry, mount)
}

/** The serving login on the address whose primary a restore replaces. */
internal fun PagesStoreRig.servingMetadata() =
    DriverManagerDataSource(
        "jdbc:postgresql://${SwitchableEndpoint.HOST}:${metadataEndpoint.port}/${MatrixMetadataDb.container.databaseName}",
        MatrixMetadataDb.RUNTIME,
        "dp",
    )
