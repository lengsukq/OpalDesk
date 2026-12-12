package io.github.lengsukq.opalcast

import io.github.lengsukq.opalcast.diagnostics.ReceiverDiagnosticLogs
import io.github.lengsukq.opaldesk.diagnostics.ManualReportPayload
import io.github.lengsukq.opaldesk.diagnostics.SentryEnvelopeTransport
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets

class ReceiverFeedbackTest {
    @Test
    fun normalizesOnlyValidHostCodes() {
        assertEquals("AB12CD34", ReceiverDiagnosticLogs.normalizeCode(" #ab12cd34 "))
        assertNull(ReceiverDiagnosticLogs.normalizeCode("notacode"))
        assertNull(ReceiverDiagnosticLogs.normalizeCode("AB12CD34FF"))
    }

    @Test
    fun filtersOtherProcessesAndTagsAndRedactsConnectionSecrets() {
        val prefix = "12-12 14:05:00.123  1234  1256 W "
        assertNull(ReceiverDiagnosticLogs.sanitizeLine(prefix + "OtherApp: private", 1234))
        assertNull(ReceiverDiagnosticLogs.sanitizeLine(prefix + "OpalCastClient: private", 9999))
        val line = ReceiverDiagnosticLogs.sanitizeLine(
            prefix + "OpalCastClient: remote=192.168.1.2 token=abcdef123456 sid=123456 host=2001:db8::1",
            1234,
        )
        assertNotNull(line)
        assertFalse(line!!.contains("192.168"))
        assertFalse(line.contains("abcdef123456"))
        assertFalse(line.contains("123456"))
        assertFalse(line.contains("2001:db8"))
        assertTrue(line.startsWith("OpalCastClient:"))
    }

    @Test
    fun receiverEnvelopeIncludesStructuredCorrelationAndSeparateRelease() {
        val payload = ManualReportPayload(
            installationId = "test-installation",
            reporterName = "test",
            problemDescription = "click does not respond",
            appVersion = "1.0.39",
            appVersionCode = 10039,
            environment = "debug",
            deviceManufacturer = "test",
            deviceModel = "test",
            androidVersion = "13",
            androidApiLevel = 33,
            daemonConnected = false,
            helperLogCount = 0,
            daemonLogCount = 0,
            attachmentFilename = "",
            compressedLogBytes = ByteArray(0),
            includeLogs = false,
            clientPlatform = "android",
            relatedFeedbackCode = "ab12cd34",
            releaseName = "io.github.lengsukq.opalcast",
        )
        val dsn = "https://key@example.invalid/42"
        val envelope = String(SentryEnvelopeTransport.buildEnvelopeBytes(dsn, payload), StandardCharsets.UTF_8)
        assertTrue(envelope.contains("\"client_platform\":\"android\""))
        assertTrue(envelope.contains("\"related_feedback_code\":\"AB12CD34\""))
        assertTrue(envelope.contains("io.github.lengsukq.opalcast@1.0.39+10039"))
        assertTrue(envelope.contains("\"logs_attached\":false"))
        assertFalse(envelope.contains("\"type\":\"attachment\""))
        val invalid = String(SentryEnvelopeTransport.buildEnvelopeBytes(dsn, payload.copy(relatedFeedbackCode = "invalid")), StandardCharsets.UTF_8)
        assertFalse(invalid.contains("related_feedback_code"))
    }
}
