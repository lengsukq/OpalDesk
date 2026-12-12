package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import static org.junit.Assert.*;

public class CompanionDeviceStatusTest {
    @Test public void validatesUnavailableAndInvalidValues() {
        CompanionDeviceStatus status = new CompanionDeviceStatus(105, 9, "unknown", 100, 90);
        assertEquals(-1, status.batteryPct);
        assertEquals(-1, status.charging);
        assertEquals(-1, status.storageFreeBytes);
        assertEquals(-1, status.storageTotalBytes);
        CompanionDeviceStatus valid = new CompanionDeviceStatus(45, 1, "wifi", 10, 100);
        assertEquals(45, valid.batteryPct);
        assertEquals(1, valid.charging);
        assertEquals("wifi", valid.networkType);
        assertEquals(10, valid.storageFreeBytes);
        assertEquals(100, valid.storageTotalBytes);
    }
}
