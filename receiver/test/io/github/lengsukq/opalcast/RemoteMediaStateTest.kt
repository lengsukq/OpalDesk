package io.github.lengsukq.opalcast

import io.github.lengsukq.opalcast.net.RemoteMediaState
import org.junit.Assert.*
import org.junit.Test

class RemoteMediaStateTest {
    @Test fun acceptsOnlySupportedPlaybackActions() {
        for (action in listOf("play", "pause", "toggle", "previous", "next")) assertTrue(RemoteMediaState.validAction(action))
        for (action in listOf("", "seek", "stop", "PLAY", "launch", "sync")) assertFalse(RemoteMediaState.validAction(action))
    }
}
