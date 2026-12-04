package io.github.lengsukq.opaldesk.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs

@Composable
internal fun StylusCompatibilitySetting() {
    val ctx = LocalContext.current
    val enabled by AppPrefs.stylusCompatibilityFlow.collectAsState()
    OpalSwitchRow(
        title = stringResource(R.string.stylus_compat_title),
        subtitle = stringResource(R.string.stylus_compat_hint),
        checked = enabled,
        onCheckedChange = { AppPrefs.setStylusCompatibility(ctx, it) },
    )
}
