package com.example.dashboardrelay

/**
 * The observation seam: the moments of one relayed answer, as the checking tool's observation records name them
 * (examples/dashboard-relay-check/README.md, "The observation interchange"). The relay calls these at the moment each
 * happens, from the request's coroutine on its own event loop; by default nothing listens. The example's own tests install a recorder
 * that writes the tool's records, which is how the tool sees what a browser cannot: the dial, the handshake, the
 * paused writer and the release.
 */
interface RelayTaps {
    /** A tap for one relayed answer (a runtime route or a client file). */
    fun open(answer: TappedAnswer): RelayTap

    companion object {
        val NONE: RelayTaps =
            object : RelayTaps {
                override fun open(answer: TappedAnswer): RelayTap = RelayTap.NONE
            }
    }
}

/** What a tap may know about the answer it watches. [body] is the request body the relay already read (R8). */
class TappedAnswer(
    val method: String,
    val relPath: String,
    val route: String,
    val dashboard: String?,
    val stream: Boolean,
    val correlation: String,
    val ifNoneMatch: String?,
    val body: ByteArray?,
    val relayBase: String,
    val relayPort: Int,
)

/** The moments of one answer. Every method has an empty default: a tap listens only to what it needs. */
@Suppress("TooManyFunctions")
interface RelayTap {
    fun dialStart() {}

    fun connected(dialMs: Long) {}

    fun tlsVerified() {}

    fun tlsRefused(code: String) {}

    fun headers() {}

    fun readRequested() {}

    fun readCompleted(bytes: Int) {}

    fun readTerminal() {}

    fun writerPaused(retained: Long) {}

    /** While paused, a pending write completed and others are still pending; [retained] is what is still held. */
    fun writerProgress(retained: Long) {}

    fun writerResumed() {}

    fun completed(
        readBytes: Long,
        writtenBytes: Long,
    ) {}

    fun disconnected() {}

    /** The last moment: everything is closed and [retained] bytes are still held (0 for a correct relay). */
    fun released(retained: Long) {}

    companion object {
        val NONE: RelayTap = object : RelayTap {}
    }
}
