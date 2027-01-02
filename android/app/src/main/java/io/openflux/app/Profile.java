package io.openflux.app;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.openflux.bridge.mobile.Mobile;

// A saved connection configuration: which transport, which document/secret,
// a display name and an icon. Lets a user keep several exit nodes configured
// and switch between them without re-typing anything.
//
// In Session mode (the CLI's --negotiate / --transports) the main transport
// is joined by extra ones, all running at once with failover by priority.
//
// In stream mode (the CLI's --mode=stream) there is no server: the exit is a
// PHP node on ordinary hosting (deploy/phpbox), reached over one Cups.online
// room or Mail.ru document, with no key and no Session.
final class Profile {
    long id;
    String name = "";
    String icon = "ic_public";
    String transportType = "yandex";
    String documentUrl = "";
    String encryptionSecret = "";
    String codec = "batched";
    String maxToken = "";
    String maxUid = "";

    boolean session;
    boolean stream;
    int priority = 50;
    // Session encryption context (the exit's --url), set by an imported
    // openflux:// link; empty means the bridge derives it from the transports.
    String context = "";
    // The main carrier's JS transport (ScriptStore id) when transportType is
    // "script", and what it saved in the script's settings page.
    String scriptId = "";
    JSONObject settings = new JSONObject();
    final List<Transport> extraTransports = new ArrayList<>();
    // The version of the server's configuration (ConfigOffer) this profile
    // last took; 0 when it came from a link or was entered by hand.
    long configVersion;
    // The person's choice to leave the profile's mail.ru documents out (no
    // mail.ru account): the other carriers connect alone. Not part of the
    // connection, so a new configuration from the server keeps it.
    boolean noMailru;
    // Park the Telemost last lane after five minutes without data (the
    // core's park_last parameter); off by default. The core also wakes a
    // parked lane from Send (WakeOnData), so the first packet brings it
    // back. Needs an encryption key, which makes the carrier a Session.
    boolean parkLast;
    // Automatic failover: this profile's backup (another profile's id) and
    // whether to switch to it when the primary stays down. Both are the
    // person's choice; off by default and cleared when the backup is deleted.
    long backupId;
    boolean autoFailover;
    // The channel's board (an invite brought them): the server leaves the
    // config there, and the app reads it without a Session when the tunnel
    // will not come up. serverKey is the server's ed25519 public key.
    String board = "";
    String channelID = "";
    String serverKey = "";
    // boardUp is the second board the device writes its reports to: help
    // reaches the server without a Session.
    String boardUp = "";
    long configEpoch;
    long configSeq;
    // What the last board record said about the access: "active", "paused"
    // or "expired", and when it ends (unix seconds, 0 when it does not).
    String accessState = "";
    long accessExpiresAt;

    // Whether the profile can read its board.
    boolean hasBoard() {
        return !board.isEmpty() && !channelID.isEmpty() && !serverKey.isEmpty();
    }

    // Whether the profile can leave a report on its up board.
    boolean hasBoardUp() {
        return !boardUp.isEmpty() && !channelID.isEmpty() && !encryptionSecret.isEmpty();
    }

    static final int TELEMOST_PARK_LAST_SEC = 300;

    // The core's park_last parameter in seconds: 0 leaves it off, including
    // for a profile without a key (no Session to wake the lane from Send).
    int parkLastSeconds() {
        return parkLast && !encryptionSecret.isEmpty() ? TELEMOST_PARK_LAST_SEC : 0;
    }

    // Carrier params of a classic profile as a JSON object. Only Telemost
    // reads park_last; session profiles carry it in their transport specs.
    String transportParamsJson() {
        JSONObject params = new JSONObject();
        if ("telemost".equals(transportType)) {
            int seconds = parkLastSeconds();
            if (seconds > 0) {
                try {
                    params.put("park_last", String.valueOf(seconds));
                } catch (JSONException ignored) {
                    // A string value always fits.
                }
            }
        }
        return params.length() == 0 ? "" : params.toString();
    }

    // Whether a carrier of the profile is a mail.ru document, which needs
    // the person's mail.ru sign-in (MailruLogin).
    boolean hasMailru() {
        if ("mailru".equals(transportType)) return true;
        if (!session) return false;
        for (Transport t : extraTransports) {
            if ("mailru".equals(t.type)) return true;
        }
        return false;
    }

    // Whether a carrier that is not mail.ru connects the profile, so its
    // mail.ru documents can be left out.
    boolean canLeaveMailru() {
        if (!session || !hasMailru()) return false;
        if (!"mailru".equals(transportType)) return true;
        for (Transport t : extraTransports) {
            if (!"mailru".equals(t.type)) return true;
        }
        return false;
    }

    boolean mailruLeftOut() {
        return noMailru && canLeaveMailru();
    }

    // Whether the profile connects over mail.ru and so needs the sign-in.
    boolean usesMailru() {
        return hasMailru() && !mailruLeftOut();
    }

    // One extra carrier of a Session profile.
    static final class Transport {
        String type = "direct";
        // Document URL; host:port for direct; MAX Web token for oneme.
        String value = "";
        String uid = "";
        int priority = 100;
        String scriptId = "";
        JSONObject settings = new JSONObject();

        Transport copy() {
            Transport t = new Transport();
            t.type = type;
            t.value = value;
            t.uid = uid;
            t.priority = priority;
            t.scriptId = scriptId;
            t.settings = copyOf(settings);
            return t;
        }
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("icon", icon);
        o.put("transportType", transportType);
        o.put("documentUrl", documentUrl);
        o.put("encryptionSecret", encryptionSecret);
        o.put("codec", codec);
        o.put("maxToken", maxToken);
        o.put("maxUid", maxUid);
        o.put("session", session);
        o.put("stream", stream);
        o.put("priority", priority);
        o.put("context", context);
        o.put("scriptId", scriptId);
        o.put("settings", settings);
        o.put("configVersion", configVersion);
        o.put("noMailru", noMailru);
        o.put("parkLast", parkLast);
        o.put("backupId", backupId);
        o.put("autoFailover", autoFailover);
        if (!board.isEmpty()) {
            o.put("board", board);
            o.put("channelID", channelID);
            o.put("serverKey", serverKey);
            o.put("configEpoch", configEpoch);
            o.put("configSeq", configSeq);
            if (!boardUp.isEmpty()) o.put("boardUp", boardUp);
            o.put("accessState", accessState);
            o.put("accessExpiresAt", accessExpiresAt);
        }
        JSONArray extras = new JSONArray();
        for (Transport t : extraTransports) {
            extras.put(new JSONObject()
                    .put("type", t.type)
                    .put("value", t.value)
                    .put("uid", t.uid)
                    .put("priority", t.priority)
                    .put("scriptId", t.scriptId)
                    .put("settings", t.settings));
        }
        o.put("extraTransports", extras);
        return o;
    }

    static Profile fromJson(JSONObject o) {
        Profile p = new Profile();
        p.id = o.optLong("id");
        p.name = o.optString("name", "");
        p.icon = o.optString("icon", "ic_public");
        p.transportType = o.optString("transportType", "yandex");
        p.documentUrl = o.optString("documentUrl", "");
        p.encryptionSecret = o.optString("encryptionSecret", "");
        p.codec = o.optString("codec", "batched");
        p.maxToken = o.optString("maxToken", "");
        p.maxUid = o.optString("maxUid", "");
        p.session = o.optBoolean("session", false);
        p.stream = o.optBoolean("stream", false);
        p.priority = o.optInt("priority", 50);
        p.context = o.optString("context", "");
        p.scriptId = o.optString("scriptId", "");
        p.settings = copyOf(o.optJSONObject("settings"));
        p.configVersion = o.optLong("configVersion", 0);
        p.noMailru = o.optBoolean("noMailru", false);
        p.parkLast = o.optBoolean("parkLast", false);
        p.backupId = o.optLong("backupId", 0);
        p.autoFailover = o.optBoolean("autoFailover", false);
        p.board = o.optString("board", "");
        p.channelID = o.optString("channelID", "");
        p.serverKey = o.optString("serverKey", "");
        p.configEpoch = o.optLong("configEpoch", 0);
        p.configSeq = o.optLong("configSeq", 0);
        p.boardUp = o.optString("boardUp", "");
        p.accessState = o.optString("accessState", "");
        p.accessExpiresAt = o.optLong("accessExpiresAt", 0);
        JSONArray extras = o.optJSONArray("extraTransports");
        for (int i = 0; extras != null && i < extras.length(); i++) {
            JSONObject e = extras.optJSONObject(i);
            if (e == null) continue;
            Transport t = new Transport();
            t.type = e.optString("type", "direct");
            t.value = e.optString("value", "");
            t.uid = e.optString("uid", "");
            t.priority = e.optInt("priority", 100);
            t.scriptId = e.optString("scriptId", "");
            t.settings = copyOf(e.optJSONObject("settings"));
            p.extraTransports.add(t);
        }
        return p;
    }

    // Whether o connects the same way: the same documents, key and mode.
    boolean sameConnection(Profile o) {
        if (!transportType.equals(o.transportType) || !documentUrl.equals(o.documentUrl)
                || !encryptionSecret.equals(o.encryptionSecret) || !codec.equals(o.codec)
                || session != o.session || stream != o.stream || priority != o.priority
                || !context.equals(o.context) || extraTransports.size() != o.extraTransports.size()) {
            return false;
        }
        for (int i = 0; i < extraTransports.size(); i++) {
            Transport a = extraTransports.get(i), b = o.extraTransports.get(i);
            if (!a.type.equals(b.type) || !a.value.equals(b.value) || a.priority != b.priority) return false;
        }
        return true;
    }

    // Takes o's way of connecting (documents, key, mode), keeping what the
    // person chose: the name, the icon and the settings.
    void takeConnection(Profile o) {
        transportType = o.transportType;
        documentUrl = o.documentUrl;
        encryptionSecret = o.encryptionSecret;
        codec = o.codec;
        session = o.session;
        stream = o.stream;
        priority = o.priority;
        context = o.context;
        extraTransports.clear();
        extraTransports.addAll(o.extraTransports);
    }

    static String transportLabel(Context c, String type) {
        if ("direct".equals(type)) return c.getString(R.string.transport_direct);
        if ("vyandex".equals(type)) return "Yandex Docs (Volga)";
        if ("boards".equals(type)) return "Yandex Board";
        if ("mailru".equals(type)) return "Mail.ru Docs";
        if ("cupsonline".equals(type)) return "Cups.online";
        if ("avito".equals(type)) return "Avito Code";
        if ("telemost".equals(type)) return "Yandex Telemost";
        if ("vkteams".equals(type)) return "VK Teams";
        if ("jitsi".equals(type)) return "Jitsi";
        if ("oneme".equals(type)) return "MAX (OneMe)";
        if ("script".equals(type)) return c.getString(R.string.transport_script);
        return "Yandex Docs";
    }

    // The carriers traffic goes through right now (Mobile.currentTransports:
    // Session names like "boards" or "boards-2", or a classic type) in the
    // user's words. A stream connection names none, so it passes its type
    // as streamType.
    static String carriersLabel(Context c, String names, String streamType) {
        if (names.isEmpty()) names = streamType;
        StringBuilder out = new StringBuilder();
        for (String name : names.split(",")) {
            if (name.isEmpty()) continue;
            String type = name.replaceFirst("-\\d+$", "");
            boolean known = Arrays.asList("direct", "yandex", "vyandex", "boards", "mailru", "cupsonline", "avito", "telemost", "vkteams", "jitsi", "oneme", "script")
                    .contains(type);
            if (out.length() > 0) out.append(", ");
            out.append(known ? transportLabel(c, type) + name.substring(type.length()).replace('-', ' ') : name);
        }
        return out.toString();
    }

    // Puts what both connection services need to start this profile; they
    // read the same extra keys. scripts resolves JS carriers to their files.
    void putConnectionExtras(Intent intent, ScriptStore scripts) {
        intent.putExtra(OpenFluxTunnelService.EXTRA_DOCUMENT_URL, documentUrl);
        intent.putExtra(OpenFluxTunnelService.EXTRA_ENCRYPTION_SECRET, encryptionSecret);
        intent.putExtra(OpenFluxTunnelService.EXTRA_TRANSPORT_TYPE, transportType);
        intent.putExtra(OpenFluxTunnelService.EXTRA_CODEC, codec);
        intent.putExtra(OpenFluxTunnelService.EXTRA_MAX_TOKEN, maxToken);
        intent.putExtra(OpenFluxTunnelService.EXTRA_MAX_UID, maxUid);
        intent.putExtra(OpenFluxTunnelService.EXTRA_STREAM, stream);
        intent.putExtra(OpenFluxTunnelService.EXTRA_TRANSPORT_PARAMS, transportParamsJson());
        intent.putExtra(OpenFluxTunnelService.EXTRA_PROFILE_ID, id);
        String specs = "";
        if (session) {
            try {
                specs = sessionTransportsJson(scripts);
            } catch (JSONException ignored) {
                // Unreachable for string/int values; classic mode is the fallback.
            }
        }
        intent.putExtra(OpenFluxTunnelService.EXTRA_SESSION_TRANSPORTS, specs);
    }

    // The transport list Mobile.startSession takes: the main transport plus
    // the extra ones. Names follow the CLI, which names --transports entries
    // after their type (then type-2, type-3 for repeats), so they match the
    // exit's: cookie exchange is addressed by name.
    //
    // Without its mail.ru documents (mailruLeftOut) the list is shorter, but
    // the exit derives the encryption context from all of them; the full
    // list's context then goes along explicitly.
    String sessionTransportsJson(ScriptStore scripts) throws JSONException {
        JSONArray all = new JSONArray();
        Map<String, Integer> seen = new HashMap<>();
        String mainValue = "oneme".equals(transportType) ? maxToken : documentUrl;
        int parkLast = parkLastSeconds();
        all.put(spec(seen, transportType, mainValue, maxUid, priority, script(scripts, scriptId), settings, parkLast));
        for (Transport t : extraTransports) {
            all.put(spec(seen, t.type, t.value, t.uid, t.priority, script(scripts, t.scriptId), t.settings, parkLast));
        }
        JSONArray out = all;
        String ctx = context;
        if (mailruLeftOut()) {
            out = new JSONArray();
            for (int i = 0; i < all.length(); i++) {
                if (!"mailru".equals(all.getJSONObject(i).optString("type"))) out.put(all.getJSONObject(i));
            }
            if (ctx.isEmpty()) {
                try {
                    ctx = Mobile.sessionContext(all.toString());
                } catch (Exception e) {
                    throw new JSONException("encryption context: " + e.getMessage());
                }
            }
        }
        if (ctx.isEmpty()) return out.toString();
        return new JSONObject().put("context", ctx).put("transports", out).toString();
    }

    // Builds a profile from an openflux:// link's configuration (the JSON
    // Mobile.parseShareLink returns). The highest-priority non-direct
    // transport becomes the main one, the rest become Session extras.
    static Profile fromShare(JSONObject c) throws JSONException {
        JSONArray ts = c.getJSONArray("transports");
        List<JSONObject> sorted = new ArrayList<>();
        for (int i = 0; i < ts.length(); i++) sorted.add(ts.getJSONObject(i));
        sorted.sort((a, b) -> Integer.compare(b.optInt("priority"), a.optInt("priority")));
        JSONObject main = sorted.get(0);
        for (JSONObject t : sorted) {
            if (!"direct".equals(t.optString("type"))) { main = t; break; }
        }
        Profile p = new Profile();
        p.id = System.currentTimeMillis();
        p.name = c.optString("name", "");
        if (p.name.isEmpty()) p.name = "ReFlux";
        p.session = c.optBoolean("negotiate", false);
        p.stream = "stream".equals(c.optString("mode"));
        p.encryptionSecret = c.optString("secret", "");
        p.codec = "legacy".equals(c.optString("codec")) ? "legacy" : "batched";
        p.context = p.session ? c.optString("context", "") : "";
        p.transportType = main.getString("type");
        p.documentUrl = shareValue(main);
        p.priority = main.optInt("priority", 50);
        for (JSONObject t : sorted) {
            if (t == main) continue;
            Transport x = new Transport();
            x.type = t.getString("type");
            x.value = shareValue(t);
            x.priority = t.optInt("priority", 0);
            p.extraTransports.add(x);
        }
        return p;
    }

    // A profile from a board record's payload: the same fields a share.Config
    // carries, plus the key, which sits under "key" there.
    static Profile fromBoard(JSONObject payload) throws JSONException {
        JSONObject c = new JSONObject();
        c.put("name", payload.optString("name", ""));
        c.put("negotiate", true);
        c.put("context", payload.optString("context", ""));
        JSONObject key = payload.optJSONObject("key");
        c.put("secret", key == null ? "" : key.optString("secret", ""));
        c.put("transports", payload.optJSONArray("transports"));
        Profile p = fromShare(c);
        p.boardUp = payload.optString("board_up", "");
        JSONObject access = payload.optJSONObject("access");
        if (access != null) {
            p.accessState = access.optString("state", "");
            p.accessExpiresAt = access.optLong("expires_at", 0);
        }
        return p;
    }

    // Takes a board record into the profile: its transports and key, and the
    // version it came with.
    void takeBoard(Profile record, long epoch, long seq) {
        takeConnection(record);
        if (!record.boardUp.isEmpty()) boardUp = record.boardUp;
        accessState = record.accessState;
        accessExpiresAt = record.accessExpiresAt;
        configEpoch = epoch;
        configSeq = seq;
        configVersion = 0;
    }

    private static String shareValue(JSONObject t) {
        return "direct".equals(t.optString("type")) ? t.optString("dial") : t.optString("url");
    }

    // Why this profile cannot start with the installed scripts, or null:
    // a JS carrier needs Session and an enabled, installed script.
    String scriptProblem(Context c, ScriptStore scripts) {
        List<String> ids = new ArrayList<>();
        if ("script".equals(transportType)) ids.add(scriptId);
        if (session) for (Transport t : extraTransports) if ("script".equals(t.type)) ids.add(t.scriptId);
        if (ids.isEmpty()) return null;
        if (!session) return c.getString(R.string.script_needs_session);
        for (String id : ids) {
            if (id.isEmpty()) return c.getString(R.string.script_pick);
            if (script(scripts, id) == null) {
                return c.getString(R.string.script_missing, id);
            }
        }
        return null;
    }

    private static ScriptStore.Script script(ScriptStore scripts, String id) {
        if (scripts == null || id.isEmpty()) return null;
        for (ScriptStore.Script s : scripts.usable()) if (s.id.equals(id)) return s;
        return null;
    }

    static JSONObject copyOf(JSONObject o) {
        try {
            return o == null ? new JSONObject() : new JSONObject(o.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static JSONObject spec(Map<String, Integer> seen, String type, String value, String uid,
            int priority, ScriptStore.Script script, JSONObject saved, int parkLastSeconds) throws JSONException {
        int n = seen.containsKey(type) ? seen.get(type) + 1 : 1;
        seen.put(type, n);
        JSONObject params = new JSONObject();
        String url = "";
        if ("direct".equals(type)) {
            params.put("dial", value);
        } else if ("oneme".equals(type)) {
            params.put("token", value);
            params.put("uid", uid);
        } else if ("script".equals(type)) {
            url = value;
            if (script != null) {
                params.put("path", script.path);
                params.put("pubkey", script.pubkey);
                params.put("name", script.id);
                // The profile field's value rides along under its declared key
                // too, so a script reading cfg.params[key] sees it. Nested: the
                // core merges it without letting it shadow path/pubkey/name.
                JSONObject merged = copyOf(saved);
                if (!script.primaryKey().isEmpty()) merged.put(script.primaryKey(), value);
                if (merged.length() > 0) params.put("settings", merged);
            }
        } else {
            url = value;
        }
        if ("telemost".equals(type) && parkLastSeconds > 0) {
            params.put("park_last", String.valueOf(parkLastSeconds));
        }
        return new JSONObject()
                .put("name", n == 1 ? type : type + "-" + n)
                .put("type", type)
                .put("url", url)
                .put("priority", priority)
                .put("params", params);
    }
}
