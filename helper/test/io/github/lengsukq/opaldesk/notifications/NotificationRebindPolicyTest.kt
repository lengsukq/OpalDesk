package io.github.lengsukq.opaldesk.notifications

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRebindPolicyTest {
    @Test fun onlyRebindGrantedDisconnectedListener() {
        assertTrue(NotificationRebindPolicy.shouldRequest(true, false, null, 0L))
        assertFalse(NotificationRebindPolicy.shouldRequest(false, false, null, 0L))
        assertFalse(NotificationRebindPolicy.shouldRequest(true, true, null, 0L))
    }

    @Test fun retryIsRateLimited() {
        assertFalse(NotificationRebindPolicy.shouldRequest(true, false, 10L, 30_009L))
        assertTrue(NotificationRebindPolicy.shouldRequest(true, false, 10L, 30_010L))
    }
}
