package io.openflux.app;

import android.content.Context;

import org.json.JSONObject;

import java.util.List;

import io.openflux.bridge.mobile.Mobile;

// Reading the channel's board: the server leaves its config there, so the app
// can learn that the documents moved, the key rotated or the access ended
// without a Session (docs/reflux/BULLETIN.md).
//
// One place does it, for both callers: the tunnel service, while it cannot
// connect, and the "My channel" row, when the person asks now.
final class BoardSync {

    static final class Result {
        // applied: a newer record was taken into the profile.
        final boolean applied;
        // text: what to show the person, already in their language.
        final String text;

        Result(boolean applied, String text) {
            this.applied = applied;
            this.text = text;
        }
    }

    static Result sync(Context context) {
        ProfileStore store = new ProfileStore(new SecureSettings(context));
        List<Profile> profiles = store.load();
        long selected = store.getSelectedId();
        Profile profile = null;
        for (Profile p : profiles) if (p.id == selected) profile = p;
        if (profile == null) return new Result(false, context.getString(R.string.channel_no_profile));
        if (!profile.hasBoard()) return new Result(false, context.getString(R.string.channel_no_board));
        if (profile.encryptionSecret.isEmpty()) return new Result(false, context.getString(R.string.channel_no_key));
        try {
            String record = Mobile.checkBoard(profile.board, profile.channelID, profile.serverKey,
                    new org.json.JSONArray().put(profile.encryptionSecret).toString(),
                    profile.configEpoch, profile.configSeq, 20);
            if (record == null || record.isEmpty()) {
                return new Result(false, context.getString(R.string.channel_no_record));
            }
            JSONObject r = new JSONObject(record);
            long epoch = r.optLong("epoch", 0);
            long seq = r.optLong("seq", 0);
            if (epoch < profile.configEpoch || (epoch == profile.configEpoch && seq <= profile.configSeq)) {
                return new Result(false, context.getString(R.string.channel_actual, profile.configEpoch, profile.configSeq));
            }
            Profile recorded = Profile.fromBoard(r.getJSONObject("payload"));
            profile.takeBoard(recorded, epoch, seq);
            store.save(profiles);
            ProfileStore.markChanged(context);
            return new Result(true, context.getString(R.string.channel_applied, epoch, seq));
        } catch (Exception e) {
            return new Result(false, context.getString(R.string.channel_failed, String.valueOf(e.getMessage())));
        }
    }
}
