package io.github.lengsukq.opaldesk.net;

import android.content.Context;
import android.content.SharedPreferences;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Locale;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

/** Prevents sending bearer credentials to an unpinned public IPv6 TLS endpoint. */
public final class Ipv6TlsPinStore {
    private Ipv6TlsPinStore() {}
    private static Ipv6PairingLink staged;
    private static long expiresAt;
    private static final java.util.Map<String, Handover> handovers = new java.util.HashMap<>();
    private static final class Handover {
        final String token;
        final long expiresAt;
        Handover(String token, long expiresAt) { this.token = token; this.expiresAt = expiresAt; }
    }

    public static synchronized void stageInvite(Ipv6PairingLink link) {
        staged = link;
        expiresAt = android.os.SystemClock.elapsedRealtime() + 300_000L;
    }

    private static synchronized Ipv6PairingLink inviteFor(String host, int port) {
        if (staged != null && android.os.SystemClock.elapsedRealtime() >= expiresAt) staged = null;
        return staged != null && staged.host.equals(Ipv6PairingLink.normalizeHost(host)) && staged.port == port ? staged : null;
    }

    public static String invitationFor(String host, SSLSocket socket, String fingerprint) {
        Ipv6PairingLink link = inviteFor(host, socket.getPort());
        return link != null && link.fingerprint.equals(normalize(fingerprint)) ? link.invitation : "";
    }

    private static String hostKey(String host) { return "host:" + Ipv6PairingLink.normalizeHost(host); }

    private static SharedPreferences prefs(Context context) {
        return context == null ? null : context.getApplicationContext()
                .getSharedPreferences("opalcast_ipv6_tls_pins", Context.MODE_PRIVATE);
    }

    private static String domainKey(String host) { return "ipv6-domain:" + Ipv6PairingLink.normalizeHost(host); }

    private static boolean requiresGlobalIpv6(Context context, String host, int port) {
        Ipv6PairingLink invite = inviteFor(host, port);
        SharedPreferences store = prefs(context);
        return (invite != null && invite.isDomain()) || (store != null && store.getBoolean(domainKey(host), false));
    }

    /** Resolve only QR-enrolled DDNS names to GUA IPv6, without changing legacy host resolution. */
    public static java.net.InetSocketAddress resolveEnrolledDomainEndpoint(Context context, String host, int port) throws java.net.UnknownHostException {
        if (!requiresGlobalIpv6(context, host, port)) return null;
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (!isGlobal(address)) continue;
            try {
                if (java.net.NetworkInterface.getByInetAddress(address) == null) {
                    return new java.net.InetSocketAddress(address, port);
                }
            } catch (java.net.SocketException ignored) { }
        }
        throw new java.net.UnknownHostException("No non-local public IPv6 address for enrolled DDNS host");
    }

    private static boolean isGlobal(InetAddress address) {
        return address instanceof Inet6Address && (address.getAddress()[0] & 0xe0) == 0x20;
    }

    private static boolean onLink(SSLSocket socket) {
        InetAddress local = socket.getLocalAddress(), peer = socket.getInetAddress();
        if (!(local instanceof Inet6Address) || !(peer instanceof Inet6Address)) return false;
        try {
            NetworkInterface nic = NetworkInterface.getByInetAddress(local);
            if (nic == null) return false;
            for (InterfaceAddress address : nic.getInterfaceAddresses()) {
                if (!local.equals(address.getAddress())) continue;
                int bits = address.getNetworkPrefixLength();
                if (bits <= 0 || bits > 128) continue;
                byte[] a = local.getAddress(), b = peer.getAddress();
                boolean match = true;
                for (int i = 0; i < bits; i++) {
                    if (((a[i / 8] ^ b[i / 8]) & (0x80 >>> (i % 8))) != 0) {
                        match = false;
                        break;
                    }
                }
                if (match) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String normalize(String fingerprint) {
        return fingerprint == null ? "" : fingerprint.replace(":", "").trim().toLowerCase(Locale.ROOT);
    }

    /** A single permanent credential per verified certificate, independent of route. */
    public static synchronized String permanentToken(Context context, String fingerprint) {
        String fp = normalize(fingerprint);
        SharedPreferences store = prefs(context);
        if (store == null || !fp.matches("[0-9a-f]{64}")) return "";
        String key = "device-token:" + fp;
        if (store.contains(key)) return store.getString(key, "");
        String lan = store.getString("lan-token:" + fp, "");
        String publicToken = store.getString("token:" + fp, "");
        // Conflicting legacy credentials have no reliable ordering. Require approval.
        String token = !lan.isEmpty() && !publicToken.isEmpty() && !lan.equals(publicToken)
                ? "" : (lan.isEmpty() ? publicToken : lan);
        if (!lan.isEmpty() || !publicToken.isEmpty()) {
            store.edit().putString(key, token).remove("lan-token:" + fp).remove("token:" + fp).apply();
        }
        return token;
    }

    public static synchronized void migrateBoundCredential(Context context, String fingerprint, String token) {
        String fp = normalize(fingerprint);
        SharedPreferences store = prefs(context);
        if (store == null || !fp.matches("[0-9a-f]{64}") || token == null || token.isEmpty()) return;
        permanentToken(context, fp);
        String key = "device-token:" + fp;
        if (!store.contains(key)) store.edit().putString(key, token).apply();
    }

    /** Accepts only a credential looked up by the actual full TLS fingerprint. */
    public static String selectLanToken(String actual, String known) {
        if (actual == null || !actual.matches("[0-9a-f]{64}")) return "";
        return known == null ? "" : known;
    }

    private static synchronized String consumeHandover(String actual, String token) {
        long now = android.os.SystemClock.elapsedRealtime();
        pruneHandovers(now);
        Handover pending = handovers.get(actual);
        if (pending == null || token == null || !pending.token.equals(token)) return "";
        handovers.remove(actual);
        return token;
    }

    private static void pruneHandovers(long now) {
        java.util.Iterator<java.util.Map.Entry<String, Handover>> iterator = handovers.entrySet().iterator();
        while (iterator.hasNext()) if (iterator.next().getValue().expiresAt <= now) iterator.remove();
    }

    public static String validateBeforeAuth(Context context, String host, SSLSocket socket,
                                            String fingerprint, String token) throws SSLHandshakeException {
        SharedPreferences store = prefs(context);
        String actual = normalize(fingerprint);
        Ipv6PairingLink invite = inviteFor(host, socket.getPort());
        boolean enrolledDomain = requiresGlobalIpv6(context, host, socket.getPort());
        String pinned = store == null || !enrolledDomain ? "" : store.getString(hostKey(host), store.getString(host.trim(), ""));
        if (enrolledDomain && !isGlobal(socket.getInetAddress())) {
            throw new SSLHandshakeException("DDNS pairing requires a public IPv6 address");
        }
        if (invite == null && pinned.isEmpty() && !isGlobal(socket.getInetAddress())) {
            if (store == null || !actual.matches("[0-9a-f]{64}")) return "";
            // Reuse an approved identity even when its LAN address changes.
            String known = permanentToken(context, actual);
            String handover = consumeHandover(actual, token);
            return handover.isEmpty() ? selectLanToken(actual, known) : handover;
        }
        if (store == null || !actual.matches("[0-9a-f]{64}")) {
            throw new SSLHandshakeException("Public IPv6 requires certificate verification");
        }
        String expected = invite == null ? pinned : invite.fingerprint;
        if (expected.isEmpty()) {
            String handover = consumeHandover(actual, token);
            if (!handover.isEmpty()) return handover;
            String knownPublic = permanentToken(context, actual);
            if (!knownPublic.isEmpty()) return knownPublic;
            if (!onLink(socket)) throw new SSLHandshakeException("Scan the host IPv6 pairing QR code first");
            // Never send old credentials to a first-use, unverified endpoint. Host must approve again.
            return "";
        }
        if (!expected.equals(actual)) throw new SSLHandshakeException("IPv6 certificate mismatch. Scan the host QR code again.");
        String known = permanentToken(context, actual);
        String handover = consumeHandover(actual, token);
        if (!handover.isEmpty()) return handover;
        return selectLanToken(actual, known);
    }

    public static synchronized void rememberAfterApproval(Context context, String host, SSLSocket socket,
            String fingerprint, String token, boolean permanent) {
        Ipv6PairingLink invite = inviteFor(host, socket.getPort());
        SharedPreferences store = prefs(context);
        String actual = normalize(fingerprint);
        if (!permanent && actual.matches("[0-9a-f]{64}") && token != null && !token.isEmpty()) {
            long now = android.os.SystemClock.elapsedRealtime();
            pruneHandovers(now);
            handovers.put(actual, new Handover(token, now + 90_000L));
        }
        if (store != null && permanent && actual.matches("[0-9a-f]{64}")) {
            SharedPreferences.Editor editor = store.edit();
            if (invite != null && invite.isDomain() || requiresGlobalIpv6(context, host, socket.getPort()))
                editor.putString(hostKey(host), actual);
            else editor.putString("lan-" + hostKey(host), actual);
            if (invite != null && invite.isDomain()) editor.putBoolean(domainKey(host), true);
            if (token != null && !token.isEmpty()) editor.putString("device-token:" + actual, token)
                    .remove("lan-token:" + actual).remove("token:" + actual);
            editor.apply();
        }
        if (invite != null) staged = null;
    }

    public static synchronized void forgetFingerprint(Context context, String fingerprint) {
        SharedPreferences store = prefs(context);
        String fp = normalize(fingerprint);
        if (store != null && fp.matches("[0-9a-f]{64}")) {
            SharedPreferences.Editor editor = store.edit().putString("device-token:" + fp, "")
                    .remove("token:" + fp).remove("lan-token:" + fp);
            for (java.util.Map.Entry<String, ?> item : store.getAll().entrySet()) {
                String key = item.getKey();
                if ((key.startsWith("host:") || key.startsWith("lan-host:")) && fp.equals(item.getValue())) {
                    editor.remove(key);
                    if (key.startsWith("host:")) editor.remove(domainKey(key.substring(5)));
                }
            }
            editor.apply();
            handovers.remove(fp);
        }
    }

    public static synchronized void forgetAll(Context context) {
        SharedPreferences store = prefs(context);
        if (store != null) store.edit().clear().apply();
        staged = null;
        handovers.clear();
    }

    public static synchronized int permanentCredentialCount(Context context) {
        SharedPreferences store = prefs(context);
        if (store == null) return 0;
        java.util.Set<String> fingerprints = new java.util.HashSet<>();
        for (String key : store.getAll().keySet()) {
            String prefix = key.startsWith("device-token:") ? "device-token:"
                    : key.startsWith("lan-token:") ? "lan-token:" : key.startsWith("token:") ? "token:" : "";
            if (!prefix.isEmpty()) {
                String fp = key.substring(prefix.length());
                if (!permanentToken(context, fp).isEmpty()) fingerprints.add(fp);
            }
        }
        return fingerprints.size();
    }
}
