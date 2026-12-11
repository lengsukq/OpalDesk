package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import java.net.BindException;
import java.net.SocketException;
import static org.junit.Assert.assertEquals;

public class WifiListenFailureTest {
    @Test public void detectsNetworkPermissionFailure() {
        assertEquals("permission_denied", WifiListenFailure.classify(
                new SocketException("socket failed: EACCES (Permission denied)")));
        assertEquals("permission_denied", WifiListenFailure.classify(
                new IllegalStateException(new SecurityException("restricted"))));
    }

    @Test public void distinguishesPortConflictAndOtherErrors() {
        assertEquals("port_in_use", WifiListenFailure.classify(new BindException("Address already in use")));
        assertEquals("bind_failed", WifiListenFailure.classify(new BindException("Cannot assign requested address")));
        assertEquals("listener_failed", WifiListenFailure.classify(new IllegalStateException("TLS unavailable")));
    }
}
