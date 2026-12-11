package io.github.lengsukq.opaldesk.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.cast.PeerAv1Capabilities
import io.github.lengsukq.opaldesk.prefs.CastAndCompanionPrefs

@Composable
internal fun PeerAv1Setting() {
    val ctx = LocalContext.current
    val supported = remember { PeerAv1Capabilities.available() }
    val enabled by CastAndCompanionPrefs.peerAv1Flow.collectAsState()
    if (supported) {
        OpalSwitchRow(
            title = stringResource(R.string.peer_av1_beta),
            subtitle = stringResource(R.string.peer_av1_beta_desc),
            checked = enabled,
            onCheckedChange = { CastAndCompanionPrefs.setPeerAv1(ctx, it) },
        )
    }
}
