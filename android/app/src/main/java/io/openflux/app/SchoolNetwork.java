package io.openflux.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.openflux.bridge.mobile.Mobile;

/**
 * The filtered network profile: a proxy and extra root certificates for a
 * network that terminates TLS and hands out its own root (a school with an
 * ESPD/Rostelecom certificate).
 *
 * <p>The certificate is the app's bundled ESPD root plus a file the owner
 * imports, and the core uses it for the carriers only. The proxy is the one
 * the phone's Wi-Fi settings carry or one typed in.
 *
 * <p>A network is identified without the SSID and without any location
 * permission: Android 13+ redacts the SSID unless the app holds the precise
 * location permission and location is switched on, which the owner does not
 * want. Instead the profile remembers a network by its Wi-Fi gateway and
 * prefix (10.0.69.1/24), read from LinkProperties, and applies there.
 */
final class SchoolNetwork {
    static final String PREF_ENABLED = "school_enabled";
    static final String PREF_ONLY_LISTED = "school_only_listed";
    static final String PREF_NETWORKS = "school_networks";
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

    static void setEnabled(Context context, boolean value) {
        prefs(context).edit().putBoolean(PREF_ENABLED, value).apply();
    }

    static void setOnlyListed(Context context, boolean value) {
        prefs(context).edit().putBoolean(PREF_ONLY_LISTED, value).apply();
    }

    static void setSystemProxy(Context context, boolean value) {
        prefs(context).edit().putBoolean(PREF_SYSTEM_PROXY, value).apply();
    }

    static void setManualProxy(Context context, String value) {
        new SecureSettings(context).putString(SECRET_PROXY, value.trim());
    }

    static void setImportedCA(Context context, String value) {
        new SecureSettings(context).putString(SECRET_CA, value);
    }

    /**
     * The current Wi-Fi network's signature: its gateway (or address) with the
     * prefix, e.g. "gw=10.0.69.1/24". Read from LinkProperties, so no location
     * permission and no SSID are involved. "" when the active network is not
     * Wi-Fi.
     */
    static String currentNetworkKey(Context context) {
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            if (manager == null) return "";
            Network wifi = null;
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
                if (capabilities == null) continue;
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                wifi = network;
                break;
            }
            if (wifi == null) return "";
            LinkProperties properties = manager.getLinkProperties(wifi);
            if (properties == null) return "";
            String gateway = "";
            int prefix = -1;
            for (RouteInfo route : properties.getRoutes()) {
                if (!route.isDefaultRoute()) continue;
                InetAddress next = route.getGateway();
                if (next != null && !next.isAnyLocalAddress()) gateway = next.getHostAddress();
                if (route.getDestination() != null) prefix = route.getDestination().getPrefixLength();
                break;
            }
            String address = "";
            for (LinkAddress link : properties.getLinkAddresses()) {
                InetAddress inet = link.getAddress();
                if (!(inet instanceof Inet4Address)) continue;
                address = inet.getHostAddress();
                prefix = link.getPrefixLength();
                break;
            }
            if (gateway.isEmpty() && address.isEmpty()) return "";
            StringBuilder key = new StringBuilder(gateway.isEmpty() ? "ip=" : "gw=");
            key.append(gateway.isEmpty() ? address : gateway);
            if (prefix >= 0) key.append('/').append(prefix);
            return key.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** The signatures of the networks the owner remembered, one per line. */
    static String rememberedNetworks(Context context) {
        return prefs(context).getString(PREF_NETWORKS, "");
    }

    static List<String> rememberedList(Context context) {
        List<String> out = new ArrayList<>();
        for (String line : rememberedNetworks(context).split("\n")) {
            String key = line.trim();
            if (!key.isEmpty()) out.add(key);
        }
        return out;
    }

    static void rememberCurrentNetwork(Context context) {
        String key = currentNetworkKey(context);
        if (key.isEmpty()) return;
        List<String> keys = rememberedList(context);
        if (!keys.contains(key)) keys.add(key);
        prefs(context).edit().putString(PREF_NETWORKS, String.join("\n", keys)).apply();
    }

    static void forgetNetworks(Context context) {
        prefs(context).edit().putString(PREF_NETWORKS, "").apply();
    }

    /** Whether the current Wi-Fi network carries a proxy in the phone's settings. */
    static boolean networkHasProxy(Context context) {
        return !systemProxyAddress(context).isEmpty();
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

    /** Whether the current network is one the profile may apply on. */
    static boolean listedNetwork(Context context) {
        if (!onlyListed(context)) return true;
        if (networkHasProxy(context)) return true;
        String key = currentNetworkKey(context);
        return !key.isEmpty() && rememberedList(context).contains(key);
    }

    /** Whether the profile should apply on the network the phone is on now. */
    static boolean appliesNow(Context context) {
        if (!enabled(context) || !listedNetwork(context)) return false;
        return !proxyAddress(context).isEmpty() || !caBundle(context).isEmpty();
    }

    /**
     * Installs or clears the profile in the core. Returns "" or what the core
     * refused; call before the core's Start*.
     */
    static String apply(Context context) {
        if (!enabled(context) || !listedNetwork(context)) {
            Mobile.clearOutboundProxy();
            return "";
        }
        return Mobile.setOutboundProxy(proxyAddress(context), caBundle(context));
    }

    /** A one-line state for the settings row and the screen. */
    static String summary(Context context) {
        if (!enabled(context)) return context.getString(R.string.school_summary_off);
        StringBuilder out = new StringBuilder(context.getString(R.string.school_summary_on));
        if (onlyListed(context)) {
            out.append(" · ").append(context.getString(R.string.school_summary_networks,
                    rememberedList(context).size()));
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
