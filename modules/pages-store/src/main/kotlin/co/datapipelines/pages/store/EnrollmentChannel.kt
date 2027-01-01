package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One socket per attempt. Closing the channel interrupts connect, a blocked write and a missing EOF. */
internal class EnrollmentChannel(
    private val socket: Path,
) {
    init {
        require(socket.isAbsolute && socket.fileName.toString() == "enroll.sock")
        require(socket.parent.toRealPath() == socket.parent && socket.toRealPath() == socket)
        require(Files.getPosixFilePermissions(socket.parent) == PosixFilePermissions.fromString("rwx------"))
        require(Files.getOwner(socket, NOFOLLOW_LINKS) == Files.getOwner(socket.parent))
        require(Files.getOwner(socket.parent).name == System.getProperty("user.name"))
        require(!Files.isSymbolicLink(socket))
    }

    fun derive(
        exchange: EnrollmentExchange,
        fleet: PagesCapabilities,
        remaining: Duration,
    ): ByteArray = receive(exchange.request(), remaining).use { exchange.verify(it, fleet) }

    fun receive(
        request: ByteArray,
        remaining: Duration,
    ): java.io.InputStream {
        val nanos = remaining.toNanos()
        require(nanos > 0)
        val deadline = System.nanoTime() + nanos
        SocketChannel.open(UNIX).use { channel ->
            val timer = Executors.newSingleThreadScheduledExecutor()
            try {
                timer.schedule({ channel.close() }, deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                channel.connect(UnixDomainSocketAddress.of(socket))
                Channels.newOutputStream(channel).write(request)
                channel.shutdownOutput()
                val result = Channels.newInputStream(channel).readNBytes(MAX_FRAME + 1)
                require(result.size <= MAX_FRAME)
                if (deadline - System.nanoTime() <= 0) throw TimeoutException()
                return result.inputStream()
            } finally {
                timer.shutdownNow()
            }
        }
    }

    private companion object {
        const val MAX_FRAME = 1_048_576 + 66
    }
}
