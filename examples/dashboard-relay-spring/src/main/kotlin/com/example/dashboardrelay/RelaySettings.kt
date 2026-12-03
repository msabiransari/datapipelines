package com.example.dashboardrelay

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.Ordered
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * The relay's settings, bound once at start from `application.yml`, where each one reads the environment variable of
 * the same name as the Node example (`DP_BASE_URL`, `DASHBOARD_KEY`, `RELAY_SIGN_IN` …). Every value arrives as text and
 * is checked here: a missing or invalid setting ends the start with [RelaySettingException], whose message names the
 * setting and never its value (R6). The key is never part of [toString].
 */
@ConfigurationProperties("relay")
class RelayProperties(
    val dpBaseUrl: String,
    private val dashboardKey: String,
    val signIn: String,
    val allowedDashboards: String,
    val basePath: String,
    val allowedOrigin: String,
    val clientFiles: String,
    val maxStreams: String,
    val maxBodyBytes: String,
    val connectMs: String,
    val headersMs: String,
    val answerMs: String,
    val silenceMs: String,
    val upstreamCaFile: String,
    /** The relay filter's order among the host's filters; empty = first of all. Not in application.yml: a host sets it. */
    val filterOrder: String = "",
) {
    /** The checked settings; computed once, at the first read, which the configuration below makes the start. */
    val settings: RelaySettings by lazy { validate() }

    override fun toString(): String = "RelayProperties(dpBaseUrl=$dpBaseUrl, signIn=$signIn, basePath=$basePath)"

    private fun validate(): RelaySettings {
        val origin = origin(dpBaseUrl, "DP_BASE_URL") ?: throw RelaySettingException("DP_BASE_URL")
        if (dashboardKey.isEmpty()) throw RelaySettingException("DASHBOARD_KEY")
        val mode = SignIn.entries.firstOrNull { it.setting == signIn } ?: throw RelaySettingException("RELAY_SIGN_IN")
        return RelaySettings(
            dpOrigin = origin,
            key = DashboardKey(dashboardKey),
            signIn = mode,
            allowedDashboards = dashboards(),
            basePath = basePath(),
            allowedOrigin = if (allowedOrigin.isEmpty()) null else origin(allowedOrigin, "RELAY_ALLOWED_ORIGIN"),
            clientFiles = onOff(clientFiles, "RELAY_CLIENT_FILES"),
            maxStreams = number(maxStreams, "RELAY_MAX_STREAMS", 1, Int.MAX_VALUE.toLong()).toInt(),
            maxBodyBytes = number(maxBodyBytes, "RELAY_MAX_BODY_BYTES", 1, RelayContract.MAX_BODY_BYTES.toLong()).toInt(),
            connectMs = number(connectMs, "RELAY_CONNECT_MS", 1, MAX_MS),
            headersMs = number(headersMs, "RELAY_HEADERS_MS", 1, MAX_MS),
            answerMs = number(answerMs, "RELAY_ANSWER_MS", 1, MAX_MS),
            silenceMs = number(silenceMs, "RELAY_SILENCE_MS", 1, MAX_MS),
            upstreamCaFile = caFile(),
            filterOrder = filterOrder(),
        )
    }

    /** Empty for the default, first among the host's filters; else a whole number (negative ones included). */
    private fun filterOrder(): Int {
        if (filterOrder.isEmpty()) return Ordered.HIGHEST_PRECEDENCE
        return filterOrder.takeIf { ORDER.matches(it) }?.toIntOrNull() ?: throw RelaySettingException("relay.filter-order")
    }

    /** `*` for every dashboard the key covers, or a comma-separated list of UUIDs. */
    private fun dashboards(): Set<String>? {
        if (allowedDashboards == "*") return null
        val ids = allowedDashboards.split(",").map { it.trim() }
        if (allowedDashboards.isEmpty() || ids.any { !UUID_ANY_CASE.matches(it) }) {
            throw RelaySettingException("RELAY_ALLOWED_DASHBOARDS")
        }
        return ids.toSet()
    }

    /** Empty, or a normalized absolute mount path: no trailing slash, no empty segment, no `.` or `..` segment. */
    private fun basePath(): String {
        if (basePath.isEmpty()) return ""
        val segments = basePath.split("/").drop(1)
        if (!BASE_PATH.matches(basePath) || segments.any { it == "." || it == ".." }) {
            throw RelaySettingException("RELAY_BASE_PATH")
        }
        return basePath
    }

    private fun caFile(): Path? {
        if (upstreamCaFile.isEmpty()) return null
        val path = Path.of(upstreamCaFile)
        if (!Files.isReadable(path)) throw RelaySettingException("RELAY_UPSTREAM_CA_FILE")
        return path
    }

    private companion object {
        const val MAX_MS = 2_147_483_647L
        val UUID_ANY_CASE = Regex(RelayContract.UUID, RegexOption.IGNORE_CASE)
        val ORDER = Regex("^-?[0-9]{1,10}$")
        val BASE_PATH = Regex("^/[a-zA-Z0-9._~-]+(/[a-zA-Z0-9._~-]+)*$")

        /** An `http` or `https` origin with no user, path, query or fragment, or null. */
        fun origin(
            raw: String,
            setting: String,
        ): String? {
            val uri = runCatching { URI(raw) }.getOrNull() ?: throw RelaySettingException(setting)
            val ok =
                (uri.scheme == "http" || uri.scheme == "https") && uri.host != null && uri.rawUserInfo == null &&
                    uri.rawQuery == null && uri.rawFragment == null && (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
            if (!ok) throw RelaySettingException(setting)
            val port = if (uri.port == -1) "" else ":${uri.port}"
            return "${uri.scheme}://${uri.host}$port"
        }

        fun onOff(
            raw: String,
            setting: String,
        ): Boolean =
            when (raw) {
                "on" -> true
                "off" -> false
                else -> throw RelaySettingException(setting)
            }

        fun number(
            raw: String,
            setting: String,
            min: Long,
            max: Long,
        ): Long {
            val n = if (raw.matches(Regex("^[0-9]{1,10}$"))) raw.toLong() else null
            if (n == null || n < min || n > max) throw RelaySettingException(setting)
            return n
        }
    }
}

/** How the example reads who is calling (D4): `none` admits everyone, `header` reads `X-Example-User`. */
enum class SignIn(
    val setting: String,
) {
    NONE("none"),
    HEADER("header"),
}

/** The dashboard key. Its text is reachable only through [value]; it never prints (R6). */
class DashboardKey(
    val value: String,
) {
    override fun toString(): String = "DashboardKey(****)"
}

/** The checked settings the relay runs on. */
data class RelaySettings(
    val dpOrigin: String,
    val key: DashboardKey,
    val signIn: SignIn,
    /** Null means every dashboard the key covers (`*`). */
    val allowedDashboards: Set<String>?,
    val basePath: String,
    val allowedOrigin: String?,
    val clientFiles: Boolean,
    val maxStreams: Int,
    val maxBodyBytes: Int,
    val connectMs: Long,
    val headersMs: Long,
    val answerMs: Long,
    val silenceMs: Long,
    val upstreamCaFile: Path?,
    /** The relay filter's order (`relay.filter-order`): first of all unless a host orders its own filters before it. */
    val filterOrder: Int = Ordered.HIGHEST_PRECEDENCE,
)

/** A setting that is missing or invalid. The message names the setting only. */
class RelaySettingException(
    val setting: String,
) : RuntimeException("$setting is missing or invalid (see the README)")
