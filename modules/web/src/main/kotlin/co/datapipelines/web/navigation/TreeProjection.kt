package co.datapipelines.web.navigation

import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.NavigationRequest
import co.datapipelines.pipeline.NavigationRow
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.SearchNeedle
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Navigation payloads contain only these fields, never stored artifact bodies.
 *
 * [needsReview] is set on a TEMPLATE artifact only (#533, transform-nodes design §8.2): true when
 * its listed [version] cites a retired or superseded fact, false when it cites none; null on
 * folders and on every other family's nodes.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TreeNode(
    val key: String,
    val parentKey: String?,
    val kind: String,
    val name: String,
    val path: String,
    val hasChildren: Boolean,
    val match: Boolean,
    val resourceId: UUID? = null,
    val href: String? = null,
    val version: Int? = null,
    val draftVersion: Int? = null,
    val needsReview: Boolean? = null,
)

/** Continuation exhausts logical results; repeated ancestors do not consume the match bound. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TreePage(
    val family: String,
    val mode: String,
    val root: String,
    val parent: String,
    val query: String?,
    val workspaceId: UUID,
    val viewToken: String,
    val nodes: List<TreeNode>,
    val nextCursor: String?,
)

/** Shared input, continuation and projection discipline for the five session sources. */
class TreeProjection {
    private val mapper = jacksonObjectMapper()
    private val secret = ByteArray(SECRET_BYTES).also { SecureRandom().nextBytes(it) }

    /**
     * One bounded page. [needsReview], when given, is asked ONCE per page with the page's artifact
     * nodes and answers the keys whose listed version needs review (#533); every artifact then
     * carries the flag, true for those keys and false otherwise. It is not asked for a page
     * without artifacts. [load] stays the last parameter, so a trailing lambda binds to it.
     */
    @Suppress("LongParameterList") // explicit continuation identity fields plus repository-owned loader
    fun page(
        family: NavigationFamily,
        workspace: UUID,
        actor: UUID,
        lens: ReadLens,
        root: String,
        parent: String,
        query: String?,
        cursor: String?,
        needsReview: ((List<TreeNode>) -> Set<String>)? = null,
        load: (NavigationRequest) -> List<NavigationRow>,
    ): TreePage {
        validatePath(root)
        validatePath(parent)
        if (parent != root && !parent.startsWith(if (root.isEmpty()) "" else "$root/")) invalid()
        // The shared search-needle rule (#504b) gates the term first: blank/absent means no
        // search, and a trimmed term over the shared bound is refused with the catalogued
        // request.query_too_long — not the path-shaped 400 the length check below owns.
        val needle = SearchNeedle.of(query)
        val normalized = needle?.let(TreeSearchTerm::collapse)
        if (normalized != null) {
            if (normalized.length > MAX_PATH) invalid()
            if (normalized.any { it.isISOControl() }) invalid()
        }
        val membership =
            when (lens) {
                ReadLens.Everything -> "everything"
                is ReadLens.Only -> "only\n" + mapper.writeValueAsString(lens.names.sorted())
            }
        val view = digest("$workspace\n$actor\n$membership")
        val identity = digest("${family.route}\n$root\n$parent\n${normalized.orEmpty()}\n$view")
        val after = cursor?.let { decode(it, identity) }.orEmpty()
        val rows = load(NavigationRequest(workspace, lens, root, parent, normalized, after, NavigationRequest.PAGE_SIZE + 1))
        val delivered = rows.take(NavigationRequest.PAGE_SIZE)
        val (projected, accepted) = projectNodes(family, workspace, delivered, root, normalized != null, reviewed = needsReview != null)
        val nodes = if (needsReview == null) projected else marked(projected, needsReview)
        val next = if (rows.size > accepted) encode(identity, delivered[accepted - 1].orderKey) else null
        return TreePage(
            family.route,
            if (normalized ==
                null
            ) {
                "browse"
            } else {
                "search"
            },
            root,
            parent,
            normalized,
            workspace,
            view,
            nodes,
            next,
        )
    }

    /**
     * With [reviewed], every artifact is projected carrying `needs_review: false` — the flag's
     * longest serialized form — so the byte budget already counts the bytes [marked] can only
     * shorten.
     */
    private fun projectNodes(
        family: NavigationFamily,
        workspace: UUID,
        rows: List<NavigationRow>,
        root: String,
        searching: Boolean,
        reviewed: Boolean,
    ): Pair<List<TreeNode>, Int> {
        val nodes = linkedMapOf<String, TreeNode>()
        var bytes = ENVELOPE_RESERVE
        var accepted = 0
        for (row in rows) {
            val ancestors = if (searching) ancestors(row.path, root).map { folder(it, root) } else emptyList()
            val node = if (row.id == null) folder(row.path, root) else artifact(family, workspace, row, root, searching, reviewed)
            val additions = (ancestors + node).filter { it.key !in nodes }
            val cost = additions.sumOf { mapper.writeValueAsBytes(it).size + 1 }
            if (cost > MAX_RESPONSE_BYTES - bytes) {
                if (accepted ==
                    0
                ) {
                    throw DatapipelinesException(PipelineErrorCodes.Navigation.METADATA_TOO_LARGE, "Navigation metadata is too large")
                }
                break
            }
            additions.forEach { nodes[it.key] = it }
            bytes += cost
            accepted += 1
        }
        return nodes.values.toList() to accepted
    }

    private fun marked(
        nodes: List<TreeNode>,
        needsReview: (List<TreeNode>) -> Set<String>,
    ): List<TreeNode> {
        val artifacts = nodes.filter { it.kind == "artifact" }
        if (artifacts.isEmpty()) return nodes
        val flagged = needsReview(artifacts)
        return nodes.map { if (it.key in flagged) it.copy(needsReview = true) else it }
    }

    private fun folder(
        path: String,
        root: String,
    ): TreeNode =
        TreeNode("folder:$path", parentKey(path, root), "folder", path.substringAfterLast('/'), path, hasChildren = true, match = false)

    private fun artifact(
        family: NavigationFamily,
        workspace: UUID,
        row: NavigationRow,
        root: String,
        matched: Boolean,
        reviewed: Boolean,
    ): TreeNode {
        val target =
            if (family ==
                NavigationFamily.TEMPLATES
            ) {
                row.path.split('/').joinToString("/") { encodeSegment(it) }
            } else {
                row.id.toString()
            }
        return TreeNode(
            row.key,
            parentKey(row.path, root),
            "artifact",
            row.name,
            row.path,
            hasChildren = false,
            match = matched,
            resourceId = row.id,
            href = if (family == NavigationFamily.PAGES) "/pages-admin/$workspace/pages/$target" else "/${family.route}/$target",
            version = row.version,
            draftVersion = row.draftVersion,
            needsReview = if (reviewed) false else null,
        )
    }

    private fun parentKey(
        path: String,
        root: String,
    ): String? {
        val parent = path.substringBeforeLast('/', "")
        return if (parent == root) null else "folder:$parent"
    }

    private fun ancestors(
        path: String,
        root: String,
    ): List<String> =
        path
            .split('/')
            .dropLast(1)
            .runningReduce { prefix, segment -> "$prefix/$segment" }
            .filter { it != root && (root.isEmpty() || it.startsWith("$root/")) }

    private fun encode(
        identity: String,
        after: String,
    ): String {
        val payload = "$identity\n$after".toByteArray(StandardCharsets.UTF_8)
        return BASE64.encodeToString(payload) + "." + BASE64.encodeToString(sign(payload))
    }

    private fun decode(
        cursor: String,
        identity: String,
    ): String {
        if (cursor.length > MAX_CURSOR) invalid()
        val parts = cursor.split('.')
        if (parts.size != 2) invalid()
        val payload =
            try {
                DECODER.decode(parts[0])
            } catch (_: IllegalArgumentException) {
                invalid()
            }
        val signature =
            try {
                DECODER.decode(parts[1])
            } catch (_: IllegalArgumentException) {
                invalid()
            }
        if (!MessageDigest.isEqual(sign(payload), signature)) invalid()
        val text = String(payload, StandardCharsets.UTF_8)
        if (text.substringBefore('\n') != identity) invalid()
        val after = text.substringAfter('\n', "")
        if (after.isEmpty()) invalid()
        return after
    }

    private fun sign(payload: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(secret, "HmacSHA256"))
            doFinal(payload)
        }

    private fun digest(value: String): String =
        BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8)))

    private fun validatePath(path: String) {
        if (path.length > MAX_PATH || path.any { it.isISOControl() }) invalid()
        if (path.isEmpty()) return
        path.split('/').forEach { segment ->
            if (segment.isEmpty() || segment == "." || segment == "..") invalid()
        }
    }

    private fun encodeSegment(value: String): String =
        java.net.URLEncoder
            .encode(value, StandardCharsets.UTF_8)
            .replace("+", "%20")

    /** #464 §13.24 — every caller refusal of the tree; the message is static and echoes no input. */
    private fun invalid(): Nothing =
        throw DatapipelinesException(PipelineErrorCodes.Navigation.REQUEST_INVALID, "Invalid tree request or continuation")

    companion object {
        const val MAX_RESPONSE_BYTES = 1048576

        /** Held back from [MAX_RESPONSE_BYTES] for the envelope; the nodes share the rest. */
        internal const val ENVELOPE_RESERVE = 16384
        private const val MAX_PATH = 512
        private const val MAX_CURSOR = 4096
        private const val SECRET_BYTES = 32
        private val BASE64 = Base64.getUrlEncoder().withoutPadding()
        private val DECODER = Base64.getUrlDecoder()
    }
}
