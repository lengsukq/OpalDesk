package io.github.lengsukq.opalcast.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputFilter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.diagnostics.ReceiverDiagnosticLogs
import io.github.lengsukq.opalcast.diagnostics.ReceiverFeedback
import io.github.lengsukq.opaldesk.diagnostics.ManualUploadResult

internal fun showReceiverFeedback(activity: Activity) {
    if (!ReceiverFeedback.configured()) {
        Toast.makeText(activity, R.string.feedback_unconfigured, Toast.LENGTH_LONG).show()
        return
    }
    val form = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val padding = OpalCastTheme.dp(activity, 20)
        setPadding(padding, padding / 2, padding, padding / 2)
    }
    fun field(label: Int, max: Int, singleLine: Boolean = true): EditText {
        form.addView(TextView(activity).apply { setText(label) })
        return EditText(activity).apply {
            setSingleLine(singleLine)
            if (!singleLine) minLines = 3
            filters = arrayOf(InputFilter.LengthFilter(max))
            form.addView(this)
        }
    }
    val quota = TextView(activity).apply {
        text = activity.getString(R.string.feedback_quota, ReceiverFeedback.remaining(activity))
    }
    form.addView(quota)
    val previous = ReceiverFeedback.lastCode(activity)
    if (previous.isNotBlank()) form.addView(TextView(activity).apply {
        text = activity.getString(R.string.feedback_previous, previous)
        setOnClickListener { copyReceiverCode(activity, previous) }
    })
    val name = field(R.string.feedback_name, 64).apply { setText(ReceiverFeedback.lastName(activity)) }
    val desc = field(R.string.feedback_description, 2000, false)
    val code = field(R.string.feedback_host_code, 9)
    val logs = CheckBox(activity).apply { setText(R.string.feedback_include_logs); isChecked = true }
    form.addView(logs)
    form.addView(TextView(activity).apply { setText(R.string.feedback_privacy) })
    val dialog = AlertDialog.Builder(activity)
        .setTitle(R.string.feedback_title)
        .setView(ScrollView(activity).apply { addView(form) })
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.feedback_submit, null)
        .create()
    dialog.setOnShowListener {
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = ReceiverFeedback.remaining(activity) > 0
        button.setOnClickListener {
            val reporter = name.text.toString().trim()
            val description = desc.text.toString().trim()
            val rawCode = code.text.toString().trim()
            if (reporter.isBlank()) { name.error = activity.getString(R.string.feedback_required); return@setOnClickListener }
            if (description.isBlank()) { desc.error = activity.getString(R.string.feedback_required); return@setOnClickListener }
            if (rawCode.isNotEmpty() && ReceiverDiagnosticLogs.normalizeCode(rawCode) == null) {
                code.error = activity.getString(R.string.feedback_bad_code)
                return@setOnClickListener
            }
            val include = logs.isChecked
            button.isEnabled = false
            button.setText(R.string.feedback_uploading)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            listOf(name, desc, code, logs).forEach { it.isEnabled = false }
            ReceiverFeedback.submit(activity, reporter, description, rawCode, include) { result ->
                if (activity.isFinishing || (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed) || !dialog.isShowing) return@submit
                when (result) {
                    is ManualUploadResult.Success -> {
                        dialog.dismiss()
                        AlertDialog.Builder(activity)
                            .setTitle(R.string.feedback_success)
                            .setMessage(activity.getString(R.string.feedback_success_code, result.shortCode))
                            .setPositiveButton(R.string.feedback_copy) { _, _ -> copyReceiverCode(activity, result.shortCode) }
                            .setNegativeButton(android.R.string.ok, null).show()
                    }
                    is ManualUploadResult.Failure -> {
                        dialog.setCancelable(true)
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                        listOf(name, desc, code, logs).forEach { it.isEnabled = true }
                        val remaining = ReceiverFeedback.remaining(activity)
                        quota.text = activity.getString(R.string.feedback_quota, remaining)
                        button.isEnabled = remaining > 0
                        button.setText(R.string.feedback_submit)
                        Toast.makeText(activity, R.string.feedback_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    dialog.show()
}

private fun copyReceiverCode(activity: Activity, code: String) {
    (activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
        ?.setPrimaryClip(ClipData.newPlainText("Feedback code", code))
    Toast.makeText(activity, R.string.feedback_copied, Toast.LENGTH_SHORT).show()
}
