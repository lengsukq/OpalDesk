package io.github.lengsukq.opaldesk.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs

@Composable
internal fun WiredStabilityCompatibilitySetting() {
    val ctx = LocalContext.current
    val enabled by AppPrefs.wiredStabilityCompatibilityFlow.collectAsState()
    OpalSwitchRow(
        title = stringResource(R.string.wired_stability_compat_title),
        subtitle = stringResource(R.string.wired_stability_compat_hint),
        checked = enabled,
        onCheckedChange = { AppPrefs.setWiredStabilityCompatibility(ctx, it) },
    )
}
