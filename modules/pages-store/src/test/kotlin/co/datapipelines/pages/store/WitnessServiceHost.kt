package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessIdentity
import com.github.dockerjava.api.model.AccessMode
import com.github.dockerjava.api.model.Bind
import com.github.dockerjava.api.model.Volume
import org.testcontainers.containers.Container
import org.testcontainers.containers.ExecConfig
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * A directory witness owned and served by another account than this process, which stays the serving application. The
 * service is the production writer on the operator image's own base, so ownership, group rights and the kernel's peer
 * credentials are all real. Closing gives the directory back.
 */
internal class WitnessServiceHost(
    private val directory: Path,
    private val identity: WitnessIdentity,
) : AutoCloseable {
    private val uid = Files.getAttribute(directory, "unix:uid")
    private val gid = Files.getAttribute(directory, "unix:gid")
    private val administrator = container("0:0", "tail", "-f", "/dev/null")
    private val service: GenericContainer<*>

    init {
        administrator.start()
        administer("chown -R $OWNER:$gid '$directory' && chmod -R u+rwX,g+rX,g-w,o-rwx '$directory'")
        // A container without an account entry for the serving user names it by its number.
        service = container("$OWNER:$gid", *java("serve"), "$uid").waitingFor(Wait.forLogMessage(".*${WitnessServiceMain.READY}.*", 1))
        service.start()
    }

    /** One read through the socket as the given account. The exit code says whether it was answered. */
    fun readAs(account: String): Container.ExecResult =
        service.execInContainer(
            ExecConfig
                .builder()
                .user(account)
                .command(java("read"))
                .build(),
        )

    val servingAccount: String get() = "$uid:$gid"
    val strangerInGroup: String get() = "$STRANGER:$gid"
    val stranger: String get() = "$STRANGER:$STRANGER"

    private fun java(command: String): Array<String> =
        arrayOf(
            "java",
            "-cp",
            CLASSPATH.joinToString(":"),
            WitnessServiceMain::class.java.name,
            command,
            "$directory",
            "${identity.installation}",
            "${identity.witness}",
        )

    private fun container(
        account: String,
        vararg command: String,
    ): GenericContainer<*> =
        GenericContainer(DockerImageName.parse(IMAGE))
            .withCreateContainerCmdModifier { create ->
                val binds = CLASSPATH.map { Bind(it, Volume(it), AccessMode.ro) } + Bind("$directory", Volume("$directory"), AccessMode.rw)
                create.withUser(account)
                checkNotNull(create.hostConfig).withBinds(binds)
            }.withCommand(*command)

    private fun administer(script: String) {
        val done = administrator.execInContainer("sh", "-c", script)
        check(done.exitCode == 0) { done.stderr }
    }

    override fun close() {
        try {
            service.stop()
            administer("rm -f '$directory/ordinary.sock' && chown -R $uid:$gid '$directory'")
        } finally {
            administrator.stop()
        }
    }

    private companion object {
        const val OWNER = "12345"
        const val STRANGER = "4242"

        /** The operator image's own base, read from its Dockerfile so that one place pins it. */
        val IMAGE: String by lazy {
            val dockerfile = MatrixMetadataDb.repoRoot.resolve("modules/pages-store/Dockerfile").readLines()
            val (tagged, digest) = dockerfile.first { it.startsWith("FROM ") }.removePrefix("FROM ").split("@")
            "${tagged.substringBefore(':')}@$digest"
        }
        val CLASSPATH: List<String> by lazy {
            System
                .getProperty("java.class.path")
                .split(File.pathSeparator)
                .filter { File(it).exists() }
                .distinct()
        }
    }
}
