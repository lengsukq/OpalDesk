package io.github.lengsukq.opalcast.diagnostics

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.lengsukq.opalcast.BuildConfig
import io.github.lengsukq.opaldesk.diagnostics.FeedbackQuotaStorage
import io.github.lengsukq.opaldesk.diagnostics.FeedbackRateLimiter
import io.github.lengsukq.opaldesk.diagnostics.FeedbackTextSanitizer
import io.github.lengsukq.opaldesk.diagnostics.ManualReportPayload
import io.github.lengsukq.opaldesk.diagnostics.ManualUploadResult
import io.github.lengsukq.opaldesk.diagnostics.SentryEnvelopeTransport
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Only this process's explicitly allowed receiver tags can enter a diagnostic attachment. */
internal object ReceiverDiagnosticLogs {
    private val tags = setOf("OpalCastClient", "OpalCastFloat", "OpalCastUdpRx",
        "OpalCastMediaDecoder", "OpalCastNsd", "OpalCastCam", "OpalCastMic")
    private val linePattern = Regex("""^\s*\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+(\d+)\s+\d+\s+[VDIWEAF]\s+([^:]+):\s?(.*)$""")
    private val ip4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val ip6 = Regex("""(?i)(?<![a-z0-9])(?:[0-9a-f]{0,4}:){2,}[0-9a-f:%.]*""")
    private val additionalSecrets = Regex("""(?i)\b(session_?id|sid|pair_?code|trust_?token|pin|device_?id|host|remote|peer)(\s*[:=]\s*)([^\s,;]+)""")
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    internal fun normalizeCode(raw: String): String? =
        raw.trim().removePrefix("#").uppercase(Locale.ROOT).takeIf { it.matches(Regex("[0-9A-F]{8}")) }

    internal fun sanitizeLine(line: String, pid: Int): String? {
        val match = linePattern.matchEntire(line) ?: return null
        if (match.groupValues[1].toIntOrNull() != pid || match.groupValues[2].trim() !in tags) return null
        val clean = additionalSecrets.replace(
            ip6.replace(ip4.replace(FeedbackTextSanitizer.sanitizeText(match.groupValues[3]), "<ip>"), "<ip>"),
        ) { "${it.groupValues[1]}${it.groupValues[2]}<redacted>" }
        return "${match.groupValues[2].trim()}: ${line.trimStart().take(18)} ${clean.take(512)}"
    }

    fun collect(): List<String> {
        val pid = android.os.Process.myPid()
        val process = runCatching {
            val command = mutableListOf("logcat", "-d", "-t", "800", "-v", "threadtime")
            if (Build.VERSION.SDK_INT >= 24) command += "--pid=$pid"
            ProcessBuilder(command).redirectErrorStream(true).start()
        }.getOrNull() ?: return emptyList()
        val deadline = watchdog.schedule({ process.destroy() }, 3, TimeUnit.SECONDS)
        val lines = ArrayDeque<String>()
        try {
            process.inputStream.bufferedReader().use { reader ->
                reader.lineSequence().take(1600).forEach { raw ->
                    sanitizeLine(raw, pid)?.let {
                        if (lines.size == 200) lines.removeFirst()
                        lines.addLast(it)
                    }
                }
            }
        } catch (_: Exception) {
            // A restricted or unavailable logcat must not block manual feedback.
        } finally {
            deadline.cancel(false)
            process.destroy()
        }
        return lines.toList()
    }
}

internal object ReceiverFeedback {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun prefs(context: Context) = context.getSharedPreferences("opalcast_feedback", Context.MODE_PRIVATE)

    private fun limiter(context: Context): FeedbackRateLimiter {
        val p = prefs(context)
        return FeedbackRateLimiter(object : FeedbackQuotaStorage {
            override fun getOrCreateInstallationId(): String =
                p.getString("installation_id", null) ?: UUID.randomUUID().toString().also {
                    p.edit().putString("installation_id", it).apply()
                }
            override fun getLastReportDate() = p.getString("quota_date", "").orEmpty()
            override fun getDailyReportCount() = p.getInt("quota_count", 0)
            override fun saveDailyReportState(dateYyyyMmDd: String, count: Int) {
                p.edit().putString("quota_date", dateYyyyMmDd).putInt("quota_count", count).commit()
            }
        })
    }

    fun configured() = SentryEnvelopeTransport.parseDsn(BuildConfig.SENTRY_DSN) != null
    fun remaining(context: Context) = limiter(context).currentQuota().remaining
    fun lastCode(context: Context) = prefs(context).getString("last_code", "").orEmpty()
    fun lastName(context: Context) = prefs(context).getString("reporter", "").orEmpty()

    fun submit(context: Context, name: String, description: String, code: String, includeLogs: Boolean,
               onComplete: (ManualUploadResult) -> Unit) {
        val ctx = context.applicationContext
        executor.execute {
            val result = runCatching {
                val quota = limiter(ctx)
                if (!quota.canUpload()) return@runCatching ManualUploadResult.Failure("quota")
                if (!configured()) return@runCatching ManualUploadResult.Failure("configuration")
                val related = if (code.isBlank()) "" else ReceiverDiagnosticLogs.normalizeCode(code)
                    ?: return@runCatching ManualUploadResult.Failure("invalid_code")
                if (name.isBlank() || description.isBlank()) return@runCatching ManualUploadResult.Failure("invalid_input")
                val lines = if (includeLogs) ReceiverDiagnosticLogs.collect() else emptyList()
                val bytes = if (includeLogs) FeedbackTextSanitizer.gzipCompress(buildString {
                    appendLine("OpalCast Android ${BuildConfig.VERSION_NAME} (${BuildConfig.OPAL_BUILD_BATCH})")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE}")
                    appendLine("Related host feedback code: $related")
                    appendLine("Receiver diagnostics (${lines.size} entries)")
                    lines.forEach { appendLine(it) }
                }) else ByteArray(0)
                val payload = ManualReportPayload(
                    installationId = quota.installationId(),
                    reporterName = name.trim().take(64),
                    problemDescription = description.trim().take(2000),
                    appVersion = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE,
                    environment = if (BuildConfig.DEBUG) "debug" else "production",
                    deviceManufacturer = Build.MANUFACTURER.orEmpty(),
                    deviceModel = Build.MODEL.orEmpty(),
                    androidVersion = Build.VERSION.RELEASE.orEmpty(),
                    androidApiLevel = Build.VERSION.SDK_INT,
                    daemonConnected = false,
                    helperLogCount = lines.size,
                    daemonLogCount = 0,
                    attachmentFilename = "opalcast_android_diag.log.gz",
                    compressedLogBytes = bytes,
                    includeLogs = includeLogs,
                    buildBatch = BuildConfig.OPAL_BUILD_BATCH,
                    clientPlatform = "android",
                    relatedFeedbackCode = related,
                    releaseName = "io.github.lengsukq.opalcast",
                )
                SentryEnvelopeTransport.sendEnvelope(BuildConfig.SENTRY_DSN, BuildConfig.SENTRY_TUNNEL_URL, payload).also {
                    if (it is ManualUploadResult.Success) {
                        quota.recordConfirmedUpload()
                        prefs(ctx).edit().putString("last_code", it.shortCode)
                            .putString("reporter", name.trim().take(64)).apply()
                    }
                }
            }.getOrElse { ManualUploadResult.Failure("upload_failed") }
            main.post { onComplete(result) }
        }
    }
}
