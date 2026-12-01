package io.openflux.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import io.openflux.bridge.mobile.Mobile;

// The connection test on the home screen: the ping through the server
// first, then only what needs attention. Kept short on purpose: a healthy
// tunnel is one line, and every other line is a warning or an error.
// Runs on a worker thread (the site checks take up to seconds); the home
// screen shows the lines.
final class ConnectionTest {
    private ConnectionTest() { }

    static final int OK = 0;
    static final int WARN = 1;
    static final int FAIL = 2;

    static final class Line {
        final int state;
        final String text;

        Line(int state, String text) {
            this.state = state;
            this.text = text;
        }
    }

    // The sites asked through the server: a Russian one and a world one.
    private static final String[][] SITES = {
            {"ya.ru", "http://ya.ru/"},
            {"google.com", "http://connectivitycheck.gstatic.com/generate_204"},
    };

    static List<Line> run(Context c, Profile profile, boolean proxyMode) {
        List<Line> lines = new ArrayList<>();
        boolean connected = proxyMode ? Mobile.proxyIsConnected() : Mobile.isConnected();
        if (!connected) {
            lines.add(new Line(FAIL, c.getString(R.string.test_session_fail)));
            return lines;
        }
        sites(c, lines);     // the ping opens the report
        carriers(c, profile, lines);
        return lines;
    }

    // The worst state of the lines, for the verdict.
    static int worst(List<Line> lines) {
        int worst = OK;
        for (Line l : lines) worst = Math.max(worst, l.state);
        return worst;
    }

    // Only the carriers that need attention: one that carries traffic says
    // nothing the report has to repeat.
    private static void carriers(Context c, Profile profile, List<Line> lines) {
        try {
            JSONArray carriers = new JSONArray(Mobile.carrierStatus());
            for (int i = 0; i < carriers.length(); i++) {
                JSONObject t = carriers.getJSONObject(i);
                String name = Profile.carriersLabel(c, t.optString("name"), "");
                if (t.optBoolean("live")) {
                    continue;
                } else if (t.optBoolean("attached")) {
                    lines.add(new Line(WARN, c.getString(R.string.test_carrier_attached, name)));
                } else if ("mailru".equals(t.optString("type")) && !MailruLogin.signedIn()) {
                    lines.add(new Line(WARN, c.getString(R.string.test_carrier_login, name)));
                } else {
                    lines.add(new Line(FAIL, c.getString(R.string.test_carrier_down, name)));
                }
            }
        } catch (Exception e) {
            // No Session status: the lines above already say how it is.
        }
    }

    // The ping of the fastest site that answered, and a line of its own for
    // every site that did not: the report opens with the ping.
    private static void sites(Context c, List<Line> lines) {
        long best = Long.MAX_VALUE;
        List<Line> failed = new ArrayList<>();
        for (String[] site : SITES) {
            try {
                JSONObject r = new JSONObject(Mobile.probeTunnel(site[1], 10_000));
                if (r.optBoolean("unavailable")) {
                    lines.add(new Line(WARN, c.getString(R.string.test_site_unavailable)));
                    return;
                }
                if (r.optBoolean("ok")) {
                    best = Math.min(best, r.optLong("ms"));
                } else {
                    failed.add(new Line(FAIL, c.getString(R.string.test_site_fail, site[0], r.optString("error"))));
                }
            } catch (Exception e) {
                failed.add(new Line(FAIL, c.getString(R.string.test_site_fail, site[0], String.valueOf(e.getMessage()))));
            }
        }
        if (best != Long.MAX_VALUE) {
            lines.add(new Line(OK, c.getString(R.string.test_ping, best)));
        }
        lines.addAll(failed);
    }
}
