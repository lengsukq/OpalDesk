package io.github.lengsukq.opaldesk.diagnostics

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream

/** Common feedback-only text redaction and bounded compression. */
object FeedbackTextSanitizer {
    const val DEFAULT_MAX_GZIP_BYTES = 512 * 1024

    private val USER_HOME_PATH_REGEX = Regex("""(/(?:Users|home)/)([^/\s"'`]+)""")
    private val ANDROID_STORAGE_PATH_REGEX = Regex("""(/storage/emulated/)\d+""")
    private val ANDROID_DATA_USER_REGEX = Regex("""(/data/user/)\d+""")
    private val BEARER_TOKEN_REGEX = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._~+/=-]{6,}""")
    private val SENTRY_TOKEN_REGEX = Regex("""\bsntry[a-zA-Z0-9_-]{8,}\b""")
    private val GITHUB_TOKEN_REGEX = Regex("""\b(?:gh[pousr]_[A-Za-z0-9_]{10,}|github_pat_[A-Za-z0-9_]{10,})\b""")
    private val KEY_VALUE_SECRET_REGEX = Regex(
        """(?i)\b(token|auth_?token|access_?token|secret|password|passwd|api_?key|authorization|pairing_?code)\b(\s*[:=]\s*)([^\s,;"'&}\]]+)""",
    )
    private val ADB_PAIR_COMMAND_REGEX = Regex("""(?i)\b(adb\s+pair\s+\S+\s+)(\d{6})\b""")
    private val LAN_IP_192_REGEX = Regex("""\b(192\.168)\.\d{1,3}\.\d{1,3}\b""")
    private val LAN_IP_10_REGEX = Regex("""\b(10)\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""")
    private val LAN_IP_172_REGEX = Regex("""\b(172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}\b""")

    fun sanitizeText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        out = USER_HOME_PATH_REGEX.replace(out, "$1<redacted>")
        out = ANDROID_STORAGE_PATH_REGEX.replace(out, "$1<user>")
        out = ANDROID_DATA_USER_REGEX.replace(out, "$1<uid>")
        out = BEARER_TOKEN_REGEX.replace(out, "$1<redacted>")
        out = SENTRY_TOKEN_REGEX.replace(out, "<redacted_sentry_token>")
        out = GITHUB_TOKEN_REGEX.replace(out, "<redacted_gh_token>")
        out = ADB_PAIR_COMMAND_REGEX.replace(out, "$1<redacted_pin>")
        out = KEY_VALUE_SECRET_REGEX.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}<redacted>"
        }
        out = LAN_IP_192_REGEX.replace(out, "$1.*.*")
        out = LAN_IP_10_REGEX.replace(out, "$1.*.*.*")
        out = LAN_IP_172_REGEX.replace(out, "$1.*.*")
        return out
    }

    fun gzipCompress(
        text: String,
        maxCompressedBytes: Int = DEFAULT_MAX_GZIP_BYTES,
    ): ByteArray {
        val limit = maxCompressedBytes.coerceAtLeast(1024)
        var candidate = text
        var compressed = gzipRaw(candidate.toByteArray(StandardCharsets.UTF_8))
        var attempts = 0
        while (compressed.size > limit && candidate.length > 512 && attempts < 6) {
            val keepChars = (candidate.length * 0.65).toInt().coerceAtLeast(512)
            candidate = "[... truncated to fit upload size limit ...]\n" + candidate.takeLast(keepChars)
            compressed = gzipRaw(candidate.toByteArray(StandardCharsets.UTF_8))
            attempts++
        }
        return compressed
    }

    private fun gzipRaw(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream((bytes.size / 3).coerceAtLeast(256))
        GZIPOutputStream(out).use { gz ->
            gz.write(bytes)
        }
        return out.toByteArray()
    }
}
