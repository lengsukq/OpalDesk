package io.github.lengsukq.opaldesk.daemon.stream;

import java.io.InputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.BooleanSupplier;

/** Verify the original invitation's immutable staged prefix before sending the suffix. */
final class HostShareResume {
    static long verify(InputStream input, String descriptor, long total, BooleanSupplier cancelled) throws IOException {
        String[] fields = descriptor == null ? new String[0] : descriptor.split(":", -1);
        if (fields.length != 3 || !fields[2].matches("[0-9a-f]{64}")) throw new IOException("Invalid checkpoint");
        try {
            long offset = Long.parseLong(fields[0]);
            if (offset <= 0 || offset > total || Long.parseLong(fields[1]) != total) throw new IOException("Invalid checkpoint size");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long remaining = offset;
            while (remaining > 0) {
                if (cancelled.getAsBoolean()) throw new IOException("Invitation expired");
                int n = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (n <= 0) throw new IOException("Shared file changed");
                digest.update(buffer, 0, n); remaining -= n;
            }
            byte[] hash = digest.digest();
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash) { hex.append(Character.forDigit((b >>> 4) & 15, 16)); hex.append(Character.forDigit(b & 15, 16)); }
            if (!fields[2].contentEquals(hex)) throw new IOException("Checkpoint prefix mismatch");
            return offset;
        } catch (NumberFormatException | NoSuchAlgorithmException e) { throw new IOException("Invalid checkpoint", e); }
    }
}
