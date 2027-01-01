package co.datapipelines.pages.store

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Verify kernel ownership, including the exact inode, before consulting the deployment profile. */
internal object HostCustody {
    fun verify(environment: Map<String, String>) {
        require(environment["DP_PAGES_CUSTODY_INHERITED"] == "9")
        val lock = Path.of(environment.getValue("DP_PAGES_CUSTODY_LOCK_FILE"))
        require(lock.isAbsolute && lock.toRealPath() == lock && Files.isRegularFile(lock, NOFOLLOW_LINKS))
        check(Files.isSameFile(lock, Path.of("/proc/self/fd/9")))
        check(Files.readAllLines(Path.of("/proc/self/fdinfo/9")).any { it.startsWith("lock:") && EXCLUSIVE.containsMatchIn(it) })
    }

    private val EXCLUSIVE = Regex(" FLOCK +ADVISORY +WRITE ")
}
