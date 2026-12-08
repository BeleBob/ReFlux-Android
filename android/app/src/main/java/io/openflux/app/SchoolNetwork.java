package io.openflux.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.openflux.bridge.mobile.Mobile;

/**
 * The school (filtered) network profile: a proxy and extra root certificates
 * for a network that terminates TLS and hands out its own root, such as a
 * school's with a Rostelecom certificate.
 *
 * <p>The profile is applied when a connection starts (ConnectionStarter and
 * MainActivity), before the core's carriers are built: the carriers then go
 * through the proxy and trust the roots. The certificate default is every
 * certificate the owner installed in the system's user store (the school's
 * install page puts it there); a file can be added on top. The proxy default
 * is the one the phone's Wi-Fi settings report, and no location permission is
 * needed for it.
 */
final class SchoolNetwork {
    static final String PREF_ENABLED = "school_enabled";
    static final String PREF_ONLY_LISTED = "school_only_listed";
    static final String PREF_SSIDS = "school_ssids";
    static final String PREF_SYSTEM_PROXY = "school_system_proxy";
    // SecureSettings: a proxy may carry a password.
    static final String SECRET_PROXY = "school_proxy";
    static final String SECRET_CA = "school_ca";

    private SchoolNetwork() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(MainActivity.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) {
        return prefs(context).getBoolean(PREF_ENABLED, false);
    }

    static boolean onlyListed(Context context) {
        return prefs(context).getBoolean(PREF_ONLY_LISTED, true);
    }

    static boolean systemProxy(Context context) {
        return prefs(context).getBoolean(PREF_SYSTEM_PROXY, true);
    }

    static String manualProxy(Context context) {
        return new SecureSettings(context).getString(SECRET_PROXY, "");
    }

    static String importedCA(Context context) {
        return new SecureSettings(context).getString(SECRET_CA, "");
    }

    /** The Wi-Fi names the profile is limited to, comma-separated. */
    static String ssidList(Context context) {
        return prefs(context).getString(PREF_SSIDS, "");
    }

    static void setEnabled(Context context, boolean value) {
        prefs(context).edit().putBoolean(PREF_ENABLED, value).apply();
    }

    static void setOnlyListed(Context context, boolean value) {
        prefs(context).edit().putBoolean(PREF_ONLY_LISTED, value).apply();
    }

    static void setSystemProxy(Context context, boolean value) {
        prefs(context).edit().putBoolean(PREF_SYSTEM_PROXY, value).apply();
    }

    static void setSsidList(Context context, String value) {
        prefs(context).edit().putString(PREF_SSIDS, value.trim()).apply();
    }

    static void setManualProxy(Context context, String value) {
        new SecureSettings(context).putString(SECRET_PROXY, value.trim());
    }

    static void setImportedCA(Context context, String value) {
        new SecureSettings(context).putString(SECRET_CA, value);
    }

    /** The name of the Wi-Fi network now, or "" when it cannot be read. */
    static String currentSSID(Context context) {
        try {
            WifiManager wifi = context.getSystemService(WifiManager.class);
            if (wifi == null) return "";
            WifiInfo info = wifi.getConnectionInfo();
            if (info == null) return "";
            String ssid = info.getSSID();
            if (ssid == null) return "";
            if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                ssid = ssid.substring(1, ssid.length() - 1);
            }
            if (ssid.equals("<unknown ssid>") || ssid.equals("0x")) return "";
            return ssid;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** The HTTP proxy the phone's Wi-Fi settings report, or "". */
    static String systemProxyAddress(Context context) {
        try {
            ProxySelector selector = ProxySelector.getDefault();
            if (selector == null) return "";
            List<Proxy> proxies = selector.select(new URI("https://cloud.mail.ru/"));
            for (Proxy proxy : proxies) {
                if (proxy.type() != Proxy.Type.HTTP) continue;
                java.net.SocketAddress address = proxy.address();
                if (address instanceof java.net.InetSocketAddress) {
                    java.net.InetSocketAddress inet = (java.net.InetSocketAddress) address;
                    if (inet.getPort() <= 0) continue;
                    return "http://" + inet.getHostString() + ":" + inet.getPort();
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * The school's own root, bundled with the app (the ESPD certificate page's
     * ca-root.crt). It is handed to the core only for the carriers: the
     * profile never applies it to anything else.
     */
    static String presetCA(Context context) {
        try (InputStream in = context.getAssets().open("school-ca.pem")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Parses the certificates in a PEM file; empty when there are none. */
    static List<Certificate> parsePEM(byte[] data) {
        List<Certificate> out = new ArrayList<>();
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            java.util.Collection<? extends Certificate> certificates =
                    factory.generateCertificates(new ByteArrayInputStream(data));
            out.addAll(certificates);
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** The proxy the profile uses now, or "" for a direct connection. */
    static String proxyAddress(Context context) {
        if (systemProxy(context)) {
            String system = systemProxyAddress(context);
            if (!system.isEmpty()) return system;
        }
        return manualProxy(context);
    }

    /**
     * The roots the profile adds: the bundled school root plus a file the
     * owner imported. They reach the carriers only (the core's outbound
     * profile), never the app's own traffic.
     */
    static String caBundle(Context context) {
        return presetCA(context) + importedCA(context);
    }

    static boolean listedSSID(Context context) {
        if (!onlyListed(context)) return true;
        String list = ssidList(context);
        if (list.trim().isEmpty()) return true;
        String ssid = currentSSID(context);
        if (ssid.isEmpty()) return false;
        for (String item : list.split(",")) {
            String name = item.trim();
            if (!name.isEmpty() && name.equalsIgnoreCase(ssid)) return true;
        }
        return false;
    }

    /** Whether the profile should apply on the network the phone is on now. */
    static boolean appliesNow(Context context) {
        if (!enabled(context) || !listedSSID(context)) return false;
        return !proxyAddress(context).isEmpty() || !caBundle(context).isEmpty();
    }

    /**
     * Installs or clears the profile in the core. Returns "" or what the core
     * refused; call before the core's Start*.
     */
    static String apply(Context context) {
        if (!enabled(context) || !listedSSID(context)) {
            Mobile.clearOutboundProxy();
            return "";
        }
        return Mobile.setOutboundProxy(proxyAddress(context), caBundle(context));
    }

    /** A one-line state for the settings row and the screen. */
    static String summary(Context context) {
        if (!enabled(context)) return context.getString(R.string.school_summary_off);
        StringBuilder out = new StringBuilder(context.getString(R.string.school_summary_on));
        if (onlyListed(context) && !ssidList(context).trim().isEmpty()) {
            out.append(" · ").append(context.getString(R.string.school_summary_wifi,
                    ssidList(context).split(",").length));
        }
        String proxy = proxyAddress(context);
        out.append(proxy.isEmpty()
                ? " · " + context.getString(R.string.school_summary_no_proxy)
                : " · " + context.getString(R.string.school_summary_proxy, displayHost(proxy)));
        return out.toString();
    }

    /** proxy host:port without the scheme and the credentials, for display. */
    static String displayHost(String proxy) {
        String value = proxy;
        int scheme = value.indexOf("://");
        if (scheme >= 0) value = value.substring(scheme + 3);
        int at = value.lastIndexOf('@');
        if (at >= 0) value = value.substring(at + 1);
        int slash = value.indexOf('/');
        if (slash >= 0) value = value.substring(0, slash);
        return value.toLowerCase(Locale.ROOT);
    }
}
