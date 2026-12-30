package co.datapipelines.pages

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID

/** A deployment supplies the same opaque value it serves on fragment requests. */
fun interface PresentationFingerprint {
    fun fingerprint(presentation: PagesPresentation): String
}

/** An admitted renderer and its response budget can coexist with another build during drain. */
data class MeasurementDeployment(
    val rendererCatalogBuild: String,
    val maxResponseBytes: Long,
    val fingerprint: PresentationFingerprint,
) {
    init {
        require(rendererCatalogBuild.isNotBlank() && maxResponseBytes > 0)
    }
}

/** A verified zero-binding release captured after settlement. The exact version pins the default inputs. */
data class StaticSelection(
    val siteId: UUID,
    val pageId: UUID,
    val version: Int,
    val origin: String,
    val route: String,
    val definitionDigest: String,
    val assetHashes: Set<String>,
    val assets: RenderAssets,
    val presentation: PagesPresentation,
    val plan: RenderPlan,
) {
    init {
        require(plan.bindings.isEmpty() && version > 0)
    }

    private fun navigation() = PageNavigation(pageId.toString(), version, route, canonicalUrl = origin + route)

    /** Omit query, detail and position arguments. Do not materialize the customer document. */
    fun measure(
        renderer: PageRenderer,
        deployment: MeasurementDeployment,
    ): MeasureResult = renderer.measureCanonical(plan, assets, presentation, navigation(), deployment.maxResponseBytes)

    /** A length prefix distinguishes adjacent fields and an absent branding value from an empty one. */
    fun key(deployment: MeasurementDeployment): StaticSizeKey {
        val digest = MessageDigest.getInstance("SHA-256")

        fun field(value: ByteArray?) {
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value?.size ?: -1).array())
            if (value != null) digest.update(value)
        }
        val fingerprint = deployment.fingerprint.fingerprint(presentation)
        require(fingerprint.isNotBlank())
        listOf(
            "pages-size-v1",
            definitionDigest,
            origin,
            route,
            navigation().assetBase,
            assets.runtimeUrl,
            assets.brandingAlt,
            deployment.rendererCatalogBuild,
            fingerprint,
            deployment.maxResponseBytes.toString(),
        ).forEach { field(it?.toByteArray()) }
        field(assets.localBranding)
        assetHashes.sorted().forEach { field(it.toByteArray()) }
        return StaticSizeKey(siteId, pageId, version, HexFormat.of().formatHex(digest.digest()))
    }
}

/** Only the key and outcome are persisted. */
data class StaticSizeKey(
    val siteId: UUID,
    val pageId: UUID,
    val version: Int,
    val digest: String,
)

/** A current deployment re-resolves the inputs under the owning metadata lock, after rendering. */
fun interface LockedSelection {
    fun current(
        db: Connection,
        captured: StaticSizeKey,
    ): StaticSelection?
}

/** Pages owns the route index and conditional size publication in the supplied metadata transaction. */
class StaticSizes(
    private val db: Connection,
) {
    /** Both the captured selection and the deployment must still be eligible at publication. */
    fun publish(
        captured: StaticSizeKey,
        deployment: MeasurementDeployment,
        result: MeasureResult,
        selection: LockedSelection,
    ): Boolean {
        check(!db.autoCommit)
        if (!lockSite(captured.siteId)) return false
        val current = selection.current(db, captured)
        if (current == null || current.key(deployment) != captured) return false
        val bytes = (result as? MeasureResult.Fits)?.length
        require(bytes == null || bytes in 0..deployment.maxResponseBytes)
        val sql =
            """
            INSERT INTO site_static_sizes(site_id, page_id, exposed_version, input_digest, byte_count, overflow)
            SELECT site_id, page_id, exposed_version, ?, ?, ?
              FROM site_routes
             WHERE site_id = ? AND page_id = ? AND exposed_version = ? AND active AND route = ?
            ON CONFLICT DO NOTHING
            """.trimIndent()
        db.prepareStatement(sql).use { statement ->
            val args = listOf(captured.digest, bytes, bytes == null, captured.siteId, captured.pageId, captured.version, current.route)
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            if (statement.executeUpdate() == 1) return true
        }
        return lookup(listOf(captured))[captured] == result
    }

    /**
     * Reclaims obsolete static-size cache rows for [siteId] whose `(pageId, version, digest)` is not in [keepKeys]
     * (P3 handoff to P7: post-drain obsolete-key cleanup). Keeps both current and staged deployment keys while active.
     */
    fun reclaimObsolete(
        siteId: UUID,
        keepKeys: Set<StaticSizeKey>,
    ): Int {
        check(!db.autoCommit)
        if (!lockAnySite(siteId)) return 0
        val existing = listKeysForSite(siteId)
        val obsolete = existing.filter { it !in keepKeys }
        if (obsolete.isEmpty()) return 0
        val sql =
            """
            DELETE FROM site_static_sizes
             WHERE site_id = ? AND page_id = ? AND exposed_version = ? AND input_digest = ?
            """.trimIndent()
        var deleted = 0
        db.prepareStatement(sql).use { st ->
            for (key in obsolete) {
                var idx = 1
                st.setObject(idx++, key.siteId)
                st.setObject(idx++, key.pageId)
                st.setInt(idx++, key.version)
                st.setString(idx, key.digest)
                deleted += st.executeUpdate()
            }
        }
        return deleted
    }

    /** Lists all persisted static-size keys currently stored for [siteId]. */
    fun listKeysForSite(siteId: UUID): List<StaticSizeKey> =
        db
            .prepareStatement(
                "SELECT site_id, page_id, exposed_version, input_digest FROM site_static_sizes WHERE site_id = ?",
            ).use { st ->
                st.setObject(1, siteId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                StaticSizeKey(
                                    rs.getObject("site_id", UUID::class.java),
                                    rs.getObject("page_id", UUID::class.java),
                                    rs.getInt("exposed_version"),
                                    rs.getString("input_digest"),
                                ),
                            )
                        }
                    }
                }
            }

    private fun lockAnySite(siteId: UUID): Boolean =
        db.prepareStatement("SELECT id FROM sites WHERE id = ? FOR SHARE").use {
            it.setObject(1, siteId)
            it.executeQuery().use { rows -> rows.next() }
        }

    private fun lockSite(siteId: UUID): Boolean =
        db.prepareStatement("SELECT id FROM sites WHERE id = ? AND enabled FOR SHARE").use {
            it.setObject(1, siteId)
            it.executeQuery().use { rows -> rows.next() }
        }

    /** One indexed join per discovery batch. An absent key stays pending. */
    fun lookup(keys: Collection<StaticSizeKey>): Map<StaticSizeKey, MeasureResult> {
        if (keys.isEmpty()) return emptyMap()
        require(keys.size <= MAX_BATCH_SIZE)
        val tuples = keys.joinToString { "(?::uuid, ?::uuid, ?::integer, ?::text)" }
        val sql =
            """
            SELECT site_id, page_id, exposed_version, input_digest, byte_count, overflow
            FROM site_static_sizes
            JOIN (VALUES $tuples) AS requested(site_id, page_id, exposed_version, input_digest)
            USING (site_id, page_id, exposed_version, input_digest)
            """.trimIndent()
        return db.prepareStatement(sql).use { statement ->
            var position = 1
            keys.forEach { key ->
                statement.setObject(position++, key.siteId)
                statement.setObject(position++, key.pageId)
                statement.setInt(position++, key.version)
                statement.setString(position++, key.digest)
            }
            statement.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val key =
                            StaticSizeKey(
                                rows.getObject("site_id", UUID::class.java),
                                rows.getObject("page_id", UUID::class.java),
                                rows.getInt("exposed_version"),
                                rows.getString("input_digest"),
                            )
                        put(
                            key,
                            if (rows.getBoolean("overflow")) MeasureResult.Overflow else MeasureResult.Fits(rows.getLong("byte_count")),
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_BATCH_SIZE = 1_000
    }
}
