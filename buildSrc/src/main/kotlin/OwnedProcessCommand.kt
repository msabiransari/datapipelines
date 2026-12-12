import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Starts a supervisor that stays the parent of orphaned commands on Linux, including double forks. */
object OwnedProcessCommand {
    private val python by lazy { findUsableInterpreter() }
    val usesLinuxSubreaper: Boolean get() = python?.canExecute() == true && File(CHILDREN).canRead()

    private fun findUsableInterpreter(): File? {
        if (!System.getProperty("os.name").equals("Linux", ignoreCase = true) || !File(CHILDREN).canRead()) return null
        return System
            .getenv("PATH")
            .orEmpty()
            .split(File.pathSeparator)
            .map { File(it, "python3") }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.takeIf(::canAdoptChildren)
    }

    private fun canAdoptChildren(interpreter: File): Boolean =
        try {
            val probe =
                ProcessBuilder(interpreter.absolutePath, "-I", "-c", SETUP)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            try {
                probe.waitFor(PROBE_SECONDS, TimeUnit.SECONDS) && probe.exitValue() == 0
            } finally {
                if (probe.isAlive) probe.destroyForcibly()
            }
        } catch (_: IOException) {
            false
        }

    fun wrap(command: List<String>): List<String> =
        if (usesLinuxSubreaper) listOf(checkNotNull(python).absolutePath, "-I", "-c", SUPERVISOR) + command else command

    private const val PROBE_SECONDS = 2L
    private const val CHILDREN = "/proc/thread-self/children"
    private const val SETUP = """
import ctypes
if ctypes.CDLL(None, use_errno=True).prctl(36, 1, 0, 0, 0) != 0:
    raise OSError(ctypes.get_errno(), "PR_SET_CHILD_SUBREAPER")
with open("$CHILDREN") as listing:
    listing.read()
"""

    private const val SUPERVISOR = """
$SETUP
import os, signal, subprocess, sys, time

stopping = False
def stop(signum, frame):
    global stopping
    stopping = True

signal.signal(signal.SIGCHLD, signal.SIG_DFL)
for sig in (signal.SIGTERM, signal.SIGINT):
    signal.signal(sig, stop)

def run_linux():
    # Only this single-threaded supervisor waits on its children. A child listed by
    # the kernel cannot have its pid reused until our next waitpid call.
    child = subprocess.Popen(sys.argv[1:])
    while True:
        try:
            pid, status = os.waitpid(-1, os.WNOHANG)
        except ChildProcessError:
            break
        if pid:
            if child.returncode is None and pid == child.pid:
                child.returncode = -os.WTERMSIG(status) if os.WIFSIGNALED(status) else os.WEXITSTATUS(status)
            continue
        if not stopping and child.returncode is None:
            time.sleep(0.05)
            continue
        with open("$CHILDREN") as f:
            direct = f.read().split()
        for pid in direct:
            try:
                os.kill(int(pid), signal.SIGKILL)
            except ProcessLookupError:
                pass
        time.sleep(0.01)
    return 143 if stopping else child.returncode

status = run_linux()
sys.exit(status if status >= 0 else 128 - status)
"""
}
