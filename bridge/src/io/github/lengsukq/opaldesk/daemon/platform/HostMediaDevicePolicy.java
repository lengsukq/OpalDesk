package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;

/** Excludes only HDMI media outputs; Android retains headset selection and noisy-route handling. */
final class HostMediaDevicePolicy {
    static final class Device {
        final int type;
        final String address;
        Device(int type, String address) {
            this.type = type;
            this.address = address == null ? "" : address;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Device)) return false;
            Device d = (Device) other;
            return type == d.type && address.equals(d.address);
        }
        @Override public int hashCode() { return 31 * type + address.hashCode(); }
    }

    interface Backend {
        Set<Device> displayOutputs() throws Exception;
        Set<Device> nonDefaultOutputs() throws Exception;
        boolean exclude(Device device) throws Exception;
        boolean restore(Device device) throws Exception;
    }

    // AudioDeviceInfo public device types: HDMI, HDMI_ARC, HDMI_EARC.
    static boolean isDisplayOutput(int type) { return type == 9 || type == 10 || type == 29; }

    private final Backend backend;
    private final Set<Device> owned = new LinkedHashSet<>();
    private File journal;
    private boolean requested;
    private boolean journalReadable = true;

    HostMediaDevicePolicy(Backend backend) { this.backend = backend; }
    synchronized void setJournal(File file) {
        journal = file;
        if (file == null || !file.exists()) return;
        try {
            Set<Device> loaded = new LinkedHashSet<>();
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                if (line.isEmpty()) continue;
                String[] fields = line.split(":", 2);
                int type = Integer.parseInt(fields[0]);
                if (!isDisplayOutput(type)) throw new IllegalArgumentException("invalid device type");
                loaded.add(new Device(type, new String(Base64.getDecoder().decode(fields[1]),
                        StandardCharsets.UTF_8)));
            }
            owned.addAll(loaded);
        } catch (Exception e) {
            journalReadable = false;
            System.err.println("OPALDESK_HDMI_AUDIO_JOURNAL_READ_FAILED");
        }
    }

    synchronized boolean setEnabled(boolean enabled) {
        requested = enabled;
        if (!journalReadable) return false;
        try {
            boolean ok = enabled ? apply() : restore();
            System.out.println("OPALDESK_HDMI_AUDIO_POLICY enabled=" + enabled
                    + " owned=" + owned.size() + " ok=" + ok);
            return ok;
        } catch (Exception | LinkageError e) {
            System.err.println("OPALDESK_HDMI_AUDIO_POLICY_UNAVAILABLE " + e.getClass().getSimpleName());
            return false;
        }
    }

    synchronized boolean reapplyIfEnabled() { return requested && setEnabled(true); }
    synchronized boolean isRequested() { return requested; }
    synchronized boolean recover() { return owned.isEmpty() ? journalReadable : setEnabled(false); }

    private boolean apply() throws Exception {
        Set<Device> outputs = backend.displayOutputs();
        if (outputs.isEmpty()) return true;
        Set<Device> excluded = backend.nonDefaultOutputs();
        boolean ok = true;
        for (Device device : outputs) {
            if (!isDisplayOutput(device.type) || excluded.contains(device)) continue;
            // Persist intent before changing the global route, so daemon death is recoverable.
            if (owned.add(device)) {
                try { persist(); } catch (Exception e) { owned.remove(device); throw e; }
            }
            if (!backend.exclude(device)) ok = false;
        }
        // No FORCE_SPEAKER fallback: an unsupported ROM must keep its normal audio policy.
        return ok;
    }

    private boolean restore() throws Exception {
        if (owned.isEmpty()) return true;
        Set<Device> excluded = backend.nonDefaultOutputs();
        boolean ok = true;
        for (Device device : new LinkedHashSet<>(owned)) {
            if (!excluded.contains(device) || backend.restore(device)) {
                owned.remove(device);
                try { persist(); } catch (Exception e) { owned.add(device); throw e; }
            } else {
                ok = false;
            }
        }
        return ok;
    }

    private void persist() throws Exception {
        if (journal == null) throw new IllegalStateException("audio journal unavailable");
        StringBuilder content = new StringBuilder();
        for (Device device : owned) {
            content.append(device.type).append(':')
                    .append(Base64.getEncoder().encodeToString(device.address.getBytes(StandardCharsets.UTF_8)))
                    .append('\n');
        }
        AtomicFiles.writeAtomicUtf8(journal, content.toString());
    }
}
