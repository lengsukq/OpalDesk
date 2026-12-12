package io.github.lengsukq.opaldesk.diagnostics

import java.util.Locale

enum class FeedbackKind(val wireValue: String, val label: String) {
    BUG("bug", "问题反馈"),
    FEATURE("feature", "功能建议"),
    ;

    companion object {
        fun fromWireValue(raw: String?): FeedbackKind {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.wireValue == clean } ?: BUG
        }
    }
}
