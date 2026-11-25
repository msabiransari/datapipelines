package co.datapipelines.web.sse

import jakarta.servlet.http.HttpServletResponse

/**
 * The two headers every stream answer of the application carries, so a hop in front of it does not hold the frames
 * to compress them (design record 2026-11-23-dashboard-embedding-relay-and-client, decision D9).
 *
 * - `Cache-Control: no-store, no-transform` — `no-store` keeps a cache from holding a stream; `no-transform` asks a
 *   hop not to compress or otherwise rewrite it. A gzip window is the measured way a stream's frames are held: nginx
 *   with compression enabled for the stream type and no such header delivered no decoded bytes in 4 s.
 * - `X-Accel-Buffering: no` — nginx's own signal to flush each frame as it arrives; nginx consumes the header, so it
 *   never reaches the browser.
 *
 * The values are constants HERE and nowhere else in main code (D1). A handler calls [applyTo] on its servlet response
 * on the path that returns the emitter, AFTER the stream was admitted (D2): a refusal thrown before that point keeps
 * the framework's cache headers and gets neither of these. The behaviour is not configurable (D3): a stream a hop
 * holds is broken for every deployment, so a setting to turn the headers off could only break it.
 */
object StreamAnswerHeaders {
    /** The cache header's name. */
    const val CACHE_CONTROL_HEADER: String = "Cache-Control"

    /** D9's value: no shared or private cache may keep a stream, and no hop may compress or rewrite it. */
    const val CACHE_CONTROL_VALUE: String = "no-store, no-transform"

    /** The buffering header's name (nginx's own). */
    const val BUFFERING_HEADER: String = "X-Accel-Buffering"

    /** D9's value: flush each frame; never buffer a stream answer. */
    const val BUFFERING_VALUE: String = "no"

    /** Sets the two headers on [response]. Idempotent: `setHeader` replaces, so a second call leaves one value each. */
    fun applyTo(response: HttpServletResponse) {
        response.setHeader(CACHE_CONTROL_HEADER, CACHE_CONTROL_VALUE)
        response.setHeader(BUFFERING_HEADER, BUFFERING_VALUE)
    }
}
