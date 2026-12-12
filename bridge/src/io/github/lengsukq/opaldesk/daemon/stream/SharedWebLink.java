package io.github.lengsukq.opaldesk.daemon.stream;

import java.net.URI;
import java.util.Locale;

/** Only ordinary, absolute HTTP(S) links; never intent/file/custom schemes. */
final class SharedWebLink {
    static String validated(String raw) {
        if (raw == null || raw.length() > 2048 || !raw.equals(raw.trim()) || raw.indexOf('\\') >= 0) return null;
        for (int i = 0; i < raw.length(); i++) if (Character.isISOControl(raw.charAt(i)) || Character.isWhitespace(raw.charAt(i))) return null;
        try {
            URI uri = new URI(raw);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.toLowerCase(Locale.ROOT).equals("http") || scheme.toLowerCase(Locale.ROOT).equals("https"))
                    || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() > 65535) return null;
            return uri.toASCIIString().length() <= 2048 ? uri.toASCIIString() : null;
        } catch (Exception ignored) { return null; }
    }
}
