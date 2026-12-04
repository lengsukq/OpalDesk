package io.github.lengsukq.opaldesk.ui

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs

@Composable
internal fun HostAudioPreferenceSelector() {
    val ctx = LocalContext.current
    val enabled by AppPrefs.forcePhoneSpeakerFlow.collectAsState()
    val preferLocal by AppPrefs.preferLocalAudioFlow.collectAsState()
    OpalText(text = stringResource(R.string.host_audio_policy_title),
        fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
    OpalSegmentedRow(
        options = listOf(
            stringResource(R.string.host_audio_policy_system),
            stringResource(R.string.host_audio_policy_speaker),
            stringResource(R.string.host_audio_policy_headsets),
        ),
        selectedIndex = if (!enabled) 0 else if (preferLocal) 2 else 1,
        onSelect = { mode ->
            if (mode != 0) AppPrefs.setPreferLocalAudio(ctx, mode == 2)
            BridgeClient.setForcePhoneSpeakerAsync(ctx, mode != 0) { ok ->
                if (!ok) Toast.makeText(ctx, R.string.settings_force_phone_speaker_toast_failed, Toast.LENGTH_SHORT).show()
            }
        },
    )
    OpalText(text = stringResource(R.string.host_audio_policy_hint),
        fontSize = 11.sp, color = OpalPalette.TextSecondary)
}
