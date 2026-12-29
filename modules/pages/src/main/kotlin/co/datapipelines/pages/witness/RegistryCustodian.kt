package co.datapipelines.pages.witness

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat

/** Authoritative generation and exact bytes are both pinned outside participant backups. */
data class RegistryPin(
    val generation: Long,
    val digest: String,
) {
    init {
        require(generation > 0 && DIGEST.matches(digest))
    }
}

/** Read-only admission cannot open a deployment writer. */
object RegistryReader {
    /** Pin the exact proposed publication before contacting the witness. */
    fun pin(record: EnrollmentRecord): RegistryPin = RegistryPin(record.generation, digestOf(RegistryCodec.encode(record)))

    /** The caller still verifies the independently durable enrollment marker and actual witness. */
    fun verified(
        file: Path,
        expected: RegistryPin,
    ): EnrollmentRecord {
        val bytes = readRegistry(file)
        val record = RegistryCodec.decode(bytes)
        check(record.generation == expected.generation && digestOf(bytes) == expected.digest)
        return record
    }

    /** The pinned format-1 registry at [file], or null when it is already a current record. */
    fun legacy(
        file: Path,
        expected: RegistryPin,
    ): LegacyRegistry? {
        val bytes = readRegistry(file)
        val registry = RegistryCodec.legacy(bytes) ?: return null
        check(registry.generation == expected.generation && digestOf(bytes) == expected.digest)
        return registry
    }
}

/** Operator-only atomic publication. The host must retain its installation-wide lock through peer verification. */
class RegistryCustodian(
    private val file: Path,
) {
    init {
        require(file.isAbsolute && file.parent != null && file.normalize() == file)
        require(file.parent.toRealPath() == file.parent)
    }

    /** Caller has proved virgin deployment history and pinned identity under exclusive custody. */
    fun first(record: EnrollmentRecord): RegistryPin {
        check(record.phase == EnrollmentPhase.ENROLLING && record.generation == 1L)
        check(record.bindings.isEmpty() && record.history.isEmpty() && !record.mixedRouting)
        return replace(null, record)
    }

    /** Compare the expected generation and exact predecessor immediately before replacement. */
    fun update(
        expected: RegistryPin,
        change: (EnrollmentRecord) -> EnrollmentRecord,
    ): RegistryPin {
        val before = RegistryReader.verified(file, expected)
        val replacement = change(before)
        before.requireSuccessor(replacement)
        return replace(expected, replacement)
    }

    /** Only under the deployment fence, after reconciling custody evidence for every non-retired target. */
    fun upgrade(
        expected: RegistryPin,
        evidence: Map<BindingTuple, SettlementPackage>,
    ): RegistryPin {
        val original = readRegistry(file)
        val upgraded = converted(original, expected, evidence)
        val bytes = RegistryCodec.encode(upgraded)
        val next = RegistryReader.pin(upgraded)
        CustodyFile.publish(file, bytes) { check(readRegistry(file).contentEquals(original)) }
        RegistryReader.verified(file, next)
        return next
    }

    /** The successor [upgrade] would publish, for review before anything is replaced. */
    fun prepareUpgrade(
        expected: RegistryPin,
        evidence: Map<BindingTuple, SettlementPackage>,
    ): EnrollmentRecord = converted(readRegistry(file), expected, evidence)

    private fun converted(
        original: ByteArray,
        expected: RegistryPin,
        evidence: Map<BindingTuple, SettlementPackage>,
    ): EnrollmentRecord {
        check(digestOf(original) == expected.digest)
        return RegistryCodec.upgrade(original, evidence).also { check(it.generation == Math.incrementExact(expected.generation)) }
    }

    private fun replace(
        expected: RegistryPin?,
        replacement: EnrollmentRecord,
    ): RegistryPin {
        val bytes = RegistryCodec.encode(replacement)
        val decoded = RegistryCodec.decode(bytes)
        check(RegistryCodec.encode(decoded).contentEquals(bytes))
        val next = RegistryPin(replacement.generation, digestOf(bytes))
        CustodyFile.publish(file, bytes) { compare(expected) }
        RegistryReader.verified(file, next)
        return next
    }

    private fun compare(expected: RegistryPin?) {
        if (expected == null) {
            check(Files.notExists(file, NOFOLLOW_LINKS))
        } else {
            RegistryReader.verified(file, expected)
        }
    }
}

private fun digestOf(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private const val REGISTRY_LIMIT = 1_048_576

internal fun readRegistry(file: Path): ByteArray {
    require(file.isAbsolute && file.toRealPath() == file)
    require(Files.isRegularFile(file, NOFOLLOW_LINKS))
    return Files.newInputStream(file, READ, NOFOLLOW_LINKS).use {
        it.readNBytes(REGISTRY_LIMIT + 1).also { raw -> require(raw.size in 1..REGISTRY_LIMIT) }
    }
}

/** Publish operator records under the deployment lock, with a last predecessor check before rename. */
object CustodyFile {
    fun publish(
        file: Path,
        bytes: ByteArray,
        verifyPrevious: () -> Unit,
    ) {
        require(file.isAbsolute && file.normalize() == file && file.parent.toRealPath() == file.parent)
        require(bytes.size in 1..REGISTRY_LIMIT)
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val pending = Files.createTempFile(file.parent, ".registry-", ".tmp", mode)
        try {
            FileChannel.open(pending, WRITE, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) check(channel.write(buffer) > 0)
                channel.force(true)
            }
            verifyPrevious()
            Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(file.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
            check(readRegistry(file).contentEquals(bytes))
        } finally {
            Files.deleteIfExists(pending)
        }
    }
}
