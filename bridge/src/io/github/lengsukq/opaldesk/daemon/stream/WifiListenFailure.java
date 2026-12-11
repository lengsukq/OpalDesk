package io.github.lengsukq.opaldesk.daemon.stream;

import java.net.BindException;
import java.util.Locale;

/** Stable, non-sensitive error codes for the host UI. Never forwards raw exception text. */
final class WifiListenFailure {
    private WifiListenFailure() {}

    static String classify(Throwable failure) {
        boolean bindFailure = false;
        for (Throwable cause = failure; cause != null; ) {
            String message = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT);
            if (cause instanceof SecurityException || message.contains("eacces")
                    || message.contains("eperm") || message.contains("permission denied")
                    || message.contains("operation not permitted")) return "permission_denied";
            if (message.contains("eaddrinuse") || message.contains("address already in use")) {
                return "port_in_use";
            }
            bindFailure |= cause instanceof BindException;
            Throwable next = cause.getCause();
            if (next == cause) break;
            cause = next;
        }
        return bindFailure ? "bind_failed" : "listener_failed";
    }
}
