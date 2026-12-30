package co.datapipelines.browser

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Witness provisioning, CLI launcher, and file-permission helpers for [PagesDeliveryBrowserFixture] (#1353).
 */
internal object PagesDeliveryBrowserWitnessSupport {
    fun runPrepareMixedCli(
        fixtureDir: Path,
        args: List<String>,
    ) {
        val distDir = Path.of(requireNotNull(System.getProperty("dp.prepareMixed.dist")) { "Missing dp.prepareMixed.dist" })
        val jvmTmp = Files.createTempDirectory(fixtureDir, "pm-brw-jvm-")
        val javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath =
            Files.list(distDir.resolve("lib")).use { stream ->
                stream
                    .filter { it.fileName.toString().endsWith(".jar") }
                    .map { it.toAbsolutePath().toString() }
                    .toList()
                    .joinToString(File.pathSeparator)
            }
        val command =
            listOf(
                javaExe,
                "-Djava.io.tmpdir=${jvmTmp.toAbsolutePath()}",
                "-cp",
                classpath,
                "co.datapipelines.pages.operator.PrepareMixedMain",
            ) + args
        val proc = ProcessBuilder(command).redirectErrorStream(true).start()
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        val finished = proc.waitFor(30, TimeUnit.SECONDS)
        if (!finished || proc.exitValue() != 0) {
            error("prepare-mixed failed (exit=${if (finished) proc.exitValue() else -1}): ${out.toString(Charsets.UTF_8)}")
        }
    }

    fun writeFleetCapabilities(target: Path): String {
        val bytes =
            requireNotNull(javaClass.getResourceAsStream("/co/datapipelines/pages/build-capabilities.json")) {
                "Missing build-capabilities.json on runtime classpath"
            }.use { it.readBytes() }
        Files.write(target, bytes)
        return PagesDeliveryBrowserFixture.sha256Hex(bytes)
    }

    fun provisionEnrolledWitness(
        installationId: UUID,
        witnessPath: Path,
        registryPath: Path,
    ): AutoCloseable {
        Files.createFile(witnessPath.resolve("writer.lock"))
        val identityClass = Class.forName("co.datapipelines.pages.witness.WitnessIdentity")
        val witnessId = UUID.randomUUID()
        val identity = identityClass.getDeclaredConstructor(UUID::class.java, UUID::class.java).newInstance(installationId, witnessId)
        val dirLocClass = Class.forName("co.datapipelines.pages.witness.WitnessLocation\$Directory")
        val location = dirLocClass.getDeclaredConstructor(Path::class.java).newInstance(witnessPath)
        val (pin1, pin2) = writeRegistryGenerations(installationId, registryPath, location)
        provisionDirectoryWitness(installationId, witnessId, witnessPath, registryPath, identity, location, pin1, pin2)
        return startWitnessWriterDaemon(dirLocClass, identityClass, witnessPath, location, identity)
    }

    private fun writeRegistryGenerations(
        installationId: UUID,
        registryPath: Path,
        location: Any,
    ): Pair<Any, Any> {
        val locBase = Class.forName("co.datapipelines.pages.witness.WitnessLocation")
        val phaseClass = Class.forName("co.datapipelines.pages.witness.EnrollmentPhase")
        val enrolling = phaseClass.enumConstants.first { it.toString() == "ENROLLING" }
        val active = phaseClass.enumConstants.first { it.toString() == "ACTIVE" }
        val recClass = Class.forName("co.datapipelines.pages.witness.EnrollmentRecord")
        val recCtor =
            recClass.getDeclaredConstructor(
                Long::class.javaPrimitiveType,
                UUID::class.java,
                phaseClass,
                Boolean::class.javaPrimitiveType,
                locBase,
                Map::class.java,
                List::class.java,
            )
        val custodianClass = Class.forName("co.datapipelines.pages.witness.RegistryCustodian")
        val custodian = custodianClass.getDeclaredConstructor(Path::class.java).newInstance(registryPath)
        val r1 = recCtor.newInstance(1L, installationId, enrolling, false, location, emptyMap<Any, Any>(), emptyList<Any>())
        val r2 = recCtor.newInstance(2L, installationId, active, true, location, emptyMap<Any, Any>(), emptyList<Any>())
        val pin1 = custodianClass.getMethod("first", recClass).invoke(custodian, r1)
        val pinClass = Class.forName("co.datapipelines.pages.witness.RegistryPin")
        val fn1: (Any) -> Any = { r2 }
        val pin2 = custodianClass.getMethod("update", pinClass, Function1::class.java).invoke(custodian, pin1, fn1)
        return pin1 to pin2
    }

    @Suppress("LongParameterList")
    private fun provisionDirectoryWitness(
        installationId: UUID,
        witnessId: UUID,
        witnessPath: Path,
        registryPath: Path,
        identity: Any,
        location: Any,
        pin1: Any,
        pin2: Any,
    ) {
        val identityClass = Class.forName("co.datapipelines.pages.witness.WitnessIdentity")
        val locBase = Class.forName("co.datapipelines.pages.witness.WitnessLocation")
        val pinClass = Class.forName("co.datapipelines.pages.witness.RegistryPin")
        val dwClass = Class.forName("co.datapipelines.pages.witness.DirectoryWitness")
        val dw = dwClass.getDeclaredConstructor(Path::class.java, identityClass).newInstance(witnessPath, identity)
        val coordsClass = Class.forName("co.datapipelines.pages.witness.WitnessCoordinates")
        val coordsObj = coordsClass.getField("INSTANCE").get(null)
        val encodeMethod = coordsClass.getMethod("encode", Map::class.java)
        val fieldsMethod = coordsClass.getMethod("fields", locBase)
        val beforeGen = pinClass.getMethod("getGeneration").invoke(pin1) as Long
        val beforeDig = pinClass.getMethod("getDigest").invoke(pin1) as String
        val afterGen = pinClass.getMethod("getGeneration").invoke(pin2) as Long
        val afterDig = pinClass.getMethod("getDigest").invoke(pin2) as String
        val attempt =
            mapOf(
                "format" to 1L,
                "installation_id" to installationId.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val reqs =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        val seedMap =
            attempt +
                mapOf(
                    "witness_id" to witnessId.toString(),
                    "predecessor_sequence" to null,
                    "predecessor_fence" to null,
                    "epoch" to 1L,
                    "admission_generation" to 1L,
                    "before_generation" to beforeGen,
                    "before_digest" to beforeDig,
                    "after_generation" to afterGen,
                    "after_digest" to afterDig,
                    "seed" to (attempt + reqs),
                )
        val seedBytes = encodeMethod.invoke(coordsObj, seedMap) as ByteArray
        dwClass.getMethod("provision", Long::class.javaPrimitiveType, ByteArray::class.java).invoke(dw, 1L, seedBytes)
        val receiptMap =
            mapOf(
                "format" to 1L,
                "installation_id" to installationId.toString(),
                "witness_id" to witnessId.toString(),
                "witness_target" to fieldsMethod.invoke(coordsObj, location),
                "epoch" to 1L,
                "admission" to 1L,
                "generation" to afterGen,
                "digest" to afterDig,
            )
        val receiptBytes = encodeMethod.invoke(coordsObj, receiptMap) as ByteArray
        Files.write(registryPath.resolveSibling("${registryPath.fileName}.admission"), receiptBytes)
    }

    private fun startWitnessWriterDaemon(
        dirLocClass: Class<*>,
        identityClass: Class<*>,
        witnessPath: Path,
        location: Any,
        identity: Any,
    ): AutoCloseable {
        setPosixMode(witnessPath, "rwxr-xr-x")
        val writerClass = Class.forName("co.datapipelines.pages.witness.DirectoryTransitionWriter")
        val writer =
            writerClass
                .getDeclaredConstructor(dirLocClass, identityClass, String::class.java)
                .newInstance(location, identity, System.getProperty("user.name")) as AutoCloseable
        val serveOne = writerClass.getMethod("serveOne")
        Thread(
            {
                while (true) {
                    val ok = runCatching { serveOne.invoke(writer) }.isSuccess
                    if (!ok) break
                }
            },
            "dp-browser-witness-writer",
        ).apply {
            isDaemon = true
            start()
        }
        return writer
    }

    fun buildRedisAcl(
        handoffPassword: String,
        recoveryPassword: String,
    ): String {
        val handoffHash = PagesDeliveryBrowserFixture.sha256Hex(handoffPassword.toByteArray(Charsets.UTF_8))
        val recoveryHash = PagesDeliveryBrowserFixture.sha256Hex(recoveryPassword.toByteArray(Charsets.UTF_8))
        return buildString {
            appendLine("user default on nopass ~* &* +@all")
            append("user pages-handoff on #$handoffHash ")
            append("%R~dp:pages:pv:gen:* %RW~dp:pages:pv:tok:* %RW~dp:pages:pv:ck:* ")
            appendLine("-@all +evalsha +get +set +del +pexpire +pttl +exists +ping +role +info")
            append("user pages-recovery on #$recoveryHash ")
            append("~dp:pages:pv:* ")
            appendLine("-@all +script|load +scan +del +get +set +ping +role +info")
        }
    }

    fun setPosixMode(
        path: Path,
        mode: String,
    ) {
        runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode)) }
    }
}
