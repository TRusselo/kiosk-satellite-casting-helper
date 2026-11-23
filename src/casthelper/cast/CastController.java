// SPDX-License-Identifier: MIT
package casthelper.cast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import casthelper.json.Json;
import casthelper.lounge.LoungeMessage;

/**
 * One cast session: the queue, what the senders asked for, and what Kiosk Satellite is
 * doing over the video. Not thread-safe: the plugin calls every method from one thread.
 */
public final class CastController {
    public interface Outbox { void send(String name, Map<String, Object> args); }

    public static final class Settings {
        public final boolean pauseForVoice;
        public final int idleMinutes;
        /** In a music cast, let the screensaver come on and don't pause for covers. */
        public final boolean screensaverOverMusic;
        public Settings(boolean pauseForVoice, int idleMinutes) { this(pauseForVoice, idleMinutes, true); }
        public Settings(boolean pauseForVoice, int idleMinutes, boolean screensaverOverMusic) {
            this.pauseForVoice = pauseForVoice; this.idleMinutes = Math.max(1, idleMinutes);
            this.screensaverOverMusic = screensaverOverMusic;
        }
    }

    /** Things that cover or interrupt the video. While any is present the video is paused. */
    enum Hold { VOICE, SCREENSAVER, CAMERA, HIDDEN }

    // Lounge player states.
    static final int LOADING = 3, PLAYING = 1, PAUSED = 2, IDLE = -1;
    private static final long POSTPONE_MS = 30_000;
    private static final long OWN_VOLUME_MS = 1_000;

    private final Player player;
    private final KsControl ks;
    private final Outbox out;
    private final LongSupplier clock;
    private final Settings settings;
    private final Runnable onEnded;

    private boolean active;
    private final List<String> queue = new ArrayList<>();
    private int index;
    private String listId;
    private String captions = "";        // the senders' caption choice, kept across the queue
    private boolean wantPlaying;          // what the senders asked for
    private boolean effectivePlaying;     // what we last told the player
    private final Set<Hold> holds = EnumSet.noneOf(Hold.class);
    private long pausedSince;
    private long lastPostpone;
    private int recordedVolume = -1;
    private boolean personChangedVolume;
    private long ownVolumeAt = Long.MIN_VALUE / 2;
    private double time, duration;
    private int state = IDLE;
    private Set<String> senders = new HashSet<>();

    public CastController(Player player, KsControl ks, Outbox out, LongSupplier clock, Settings settings, Runnable onEnded) {
        this.player = player; this.ks = ks; this.out = out; this.clock = clock; this.settings = settings; this.onEnded = onEnded;
    }

    public boolean active() { return active; }

    // --- lounge --------------------------------------------------------------------------

    private boolean music;     // the active cast came from the music app

    public boolean music() { return music; }

    public void onLoungeMessage(LoungeMessage m) { onLoungeMessage(m, music); }

    /** fromMusic: the message came from the music app's session. */
    public void onLoungeMessage(LoungeMessage m, boolean fromMusic) {
        if ("setPlaylist".equals(m.name)) {
            // Another app took over: its phones are the ones that count now.
            if (active && fromMusic != music) senders = new HashSet<>();
            music = fromMusic;
        }
        Map<String, Object> a = m.args;
        switch (m.name) {
            case "setPlaylist": setPlaylist(a); break;
            case "updatePlaylist": updatePlaylist(a); break;
            case "play": if (active) { wantPlaying = true; apply(); } break;
            case "pause": if (active) { wantPlaying = false; pausedSince = clock.getAsLong(); apply(); } break;
            case "seekTo": if (active) { time = num(a.get("newTime"), 0); player.seek(time); } break;
            case "next": if (active && index + 1 < queue.size()) loadIndex(index + 1, 0); break;
            case "previous": if (active && index > 0) loadIndex(index - 1, 0); break;
            case "stopVideo": end(); break;
            case "setVolume": setVolume(a); break;
            case "getVolume": sendVolume(); break;
            case "setSubtitlesTrack": setCaptions(a); break;
            case "getSubtitlesTrack": if (active) sendCaptions(); break;
            case "getNowPlaying": sendNowPlaying(); break;
            case "loungeStatus": loungeStatus(a); break;
            case "remoteConnected": {
                Object id = a.get("id");
                if (id != null) { Set<String> s = new HashSet<>(senders); s.add(String.valueOf(id)); senders = s; }
                break;
            }
            case "remoteDisconnected": {
                Object id = a.get("id");
                if (id != null) senderSet(withoutSender(String.valueOf(id)));
                break;
            }
            default: break;
        }
    }

    private void setPlaylist(Map<String, Object> a) {
        List<String> ids = ids(a.get("videoIds"));
        String current = str(a.get("videoId"));
        if (current != null && !current.matches("[A-Za-z0-9_-]{11}")) current = null;
        if (ids.isEmpty() && current != null) ids = Collections.singletonList(current);
        if (ids.isEmpty()) return;
        int i = (int) num(a.get("currentIndex"), -1);
        if (current != null && (i < 0 || i >= ids.size() || !ids.get(i).equals(current))) i = Math.max(0, ids.indexOf(current));
        if (i < 0 || i >= ids.size()) i = 0;
        listId = str(a.get("listId"));
        if (!active) begin();
        queue.clear();
        queue.addAll(ids);
        index = i;
        startPlaying(num(a.get("currentTime"), 0), true);
    }

    private void updatePlaylist(Map<String, Object> a) {
        if (!active) return;
        List<String> ids = ids(a.get("videoIds"));
        if (ids.isEmpty()) return;
        String current = queue.isEmpty() ? null : queue.get(index);
        queue.clear();
        queue.addAll(ids);
        int i = current == null ? -1 : queue.indexOf(current);
        index = i < 0 ? 0 : i;
        sendNav();
    }

    private void begin() {
        active = true;
        holds.clear();
        personChangedVolume = false;
        ks.screenOn();
        ks.stopScreensaver();
        lastPostpone = clock.getAsLong();
        recordedVolume = ks.getVolume();
        if (ks.musicPlaying()) ks.pauseMusic();
        player.open();
    }

    private void loadIndex(int i, double start) {
        index = i;
        startPlaying(start, false);
    }

    /** newQueue: hand the player the whole queue; otherwise move within the one it has. */
    private void startPlaying(double start, boolean newQueue) {
        time = start;
        duration = 0;
        state = LOADING;
        wantPlaying = true;
        effectivePlaying = true;
        if (newQueue) player.loadQueue(new ArrayList<>(queue), index, start);
        else player.playAt(index);
        player.setCaptions(captions);
        if (!holds.isEmpty()) apply();
        sendNowPlaying();
        sendNav();
    }

    private void setCaptions(Map<String, Object> a) {
        if (!active) return;
        String code = str(a.get("languageCode"));
        captions = code == null ? "" : code;
        player.setCaptions(captions);
        sendCaptions();
    }

    private void sendCaptions() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("videoId", queue.isEmpty() ? "" : queue.get(index));
        m.put("languageCode", captions);
        out.send("onSubtitlesTrackChanged", m);
    }

    /** A button on the display: playpause, next, previous, captions or stop. */
    public void onScreenControl(String action) {
        if (!active) return;
        switch (action) {
            case "playpause":
                if (wantPlaying) pausedSince = clock.getAsLong();
                wantPlaying = !wantPlaying;
                apply();
                break;
            case "next": if (index + 1 < queue.size()) loadIndex(index + 1, 0); break;
            case "previous": if (index > 0) loadIndex(index - 1, 0); break;
            case "captions":
                if (captions.isEmpty()) {
                    player.setCaptions("auto"); // the page picks the video's first track and reports it
                } else {
                    captions = "";
                    player.setCaptions("");
                    sendCaptions();
                }
                break;
            case "stop": end(); break;
            default: break;
        }
    }

    /** The page turned on captions in this language (after "auto"). */
    public void onCaptionsShown(String languageCode) {
        if (!active) return;
        captions = languageCode == null ? "" : languageCode;
        sendCaptions();
    }

    private void loungeStatus(Map<String, Object> a) {
        Set<String> now = new HashSet<>();
        try {
            Object parsed = Json.parse(String.valueOf(a.get("devices")));
            if (parsed instanceof List) {
                for (Object d : (List<?>) parsed) {
                    if (d instanceof Map && "REMOTE_CONTROL".equals(((Map<?, ?>) d).get("type"))) now.add(String.valueOf(((Map<?, ?>) d).get("id")));
                }
            }
        } catch (IllegalArgumentException ignored) {
            return;
        }
        senderSet(now);
        if (!active) { sendNav(); sendNowPlaying(); }
    }

    private Set<String> withoutSender(String id) {
        Set<String> s = new HashSet<>(senders);
        s.remove(id);
        return s;
    }

    private void senderSet(Set<String> now) {
        boolean hadSome = !senders.isEmpty();
        senders = now;
        if (active && hadSome && now.isEmpty()) end();
    }

    private void setVolume(Map<String, Object> a) {
        int v = (int) Math.round(num(a.get("volume"), -1));
        if (v < 0 || v > 100) return;
        ownVolumeAt = clock.getAsLong();
        ks.setVolume(v);
        sendVolume();
    }

    // --- player ----------------------------------------------------------------------------

    /** IFrame player states: -1 unstarted, 0 ended, 1 playing, 2 paused, 3 buffering, 5 cued. */
    public void onPlayerState(int iframeState, double t, double d) {
        if (!active) return;
        time = t;
        if (d > 0) duration = d;
        if (iframeState == 0) {
            if (index + 1 < queue.size()) loadIndex(index + 1, 0);
            else end();
            return;
        }
        int s = iframeState == 1 ? PLAYING : iframeState == 2 ? PAUSED : LOADING;
        if (s == state) return;
        state = s;
        Map<String, Object> m = playerState();
        out.send("onStateChange", m);
    }

    public void onPlayerError(int code) {
        if (!active) return;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("errorCode", code);
        out.send("onError", m);
        if (index + 1 < queue.size()) loadIndex(index + 1, 0);
        else end();
    }

    public void onUserClose() { end(); }

    /** The player's own ⏮ ⏭ moved within the playlist: follow it, without driving the player. */
    public void onPlayerIndex(int i) {
        if (!active || i < 0 || i >= queue.size() || i == index) return;
        index = i;
        time = 0;
        duration = 0;
        state = LOADING;
        sendNowPlaying();
        sendNav();
    }

    private boolean musicLoose() { return music && settings.screensaverOverMusic; }

    // --- Kiosk Satellite -------------------------------------------------------------------

    public void onVoiceState(String voiceState) {
        if (!settings.pauseForVoice) return;
        hold(Hold.VOICE, voiceState != null && !"idle".equals(voiceState));
    }

    public void onScreensaver(boolean on) { hold(Hold.SCREENSAVER, on); }

    public void onWindowVisible(boolean visible) { hold(Hold.HIDDEN, !visible); }

    public void onVolumeChanged() {
        if (!active) return;
        if (clock.getAsLong() - ownVolumeAt > OWN_VOLUME_MS) {
            personChangedVolume = true;
            sendVolume();
        }
    }

    /** Called every 2 s by the plugin. */
    public void tick() {
        if (!active) return;
        long now = clock.getAsLong();
        if (!musicLoose() && now - lastPostpone >= POSTPONE_MS) {
            lastPostpone = now;
            ks.postponeScreensaver();
        }
        hold(Hold.CAMERA, ks.cameraViewActive());
        if (!wantPlaying && now - pausedSince >= settings.idleMinutes * 60_000L) end();
    }

    public void shutdown() { end(); }

    // --- internals -------------------------------------------------------------------------

    private void hold(Hold h, boolean on) {
        if (!active) return;
        if (on && h != Hold.VOICE && musicLoose()) return; // music plays on under covers
        if (on ? holds.add(h) : holds.remove(h)) apply();
    }

    private void apply() {
        boolean should = wantPlaying && holds.isEmpty();
        if (should == effectivePlaying) return;
        effectivePlaying = should;
        if (should) player.play(); else player.pause();
    }

    private void end() {
        if (!active) return;
        active = false;
        player.close();
        if (recordedVolume >= 0 && !personChangedVolume) ks.setVolume(recordedVolume);
        recordedVolume = -1;
        queue.clear();
        holds.clear();
        captions = "";
        state = IDLE;
        out.send("nowPlaying", new LinkedHashMap<String, Object>());
        onEnded.run();
    }

    private Map<String, Object> playerState() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", state);
        m.put("currentTime", time);
        m.put("duration", duration);
        m.put("loadedTime", duration);
        m.put("seekableStartTime", 0);
        m.put("seekableEndTime", duration);
        m.put("cpn", "casthelper");
        return m;
    }

    private void sendNowPlaying() {
        if (!active || queue.isEmpty()) { out.send("nowPlaying", new LinkedHashMap<String, Object>()); return; }
        Map<String, Object> m = playerState();
        m.put("videoId", queue.get(index));
        m.put("currentIndex", index);
        if (listId != null) m.put("listId", listId);
        out.send("nowPlaying", m);
    }

    private void sendNav() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hasPrevious", active && index > 0);
        m.put("hasNext", active && index + 1 < queue.size());
        out.send("onHasPreviousNextChanged", m);
    }

    private void sendVolume() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("volume", ks.getVolume());
        m.put("muted", false);
        out.send("onVolumeChanged", m);
    }

    private static List<String> ids(Object v) {
        List<String> l = new ArrayList<>();
        if (v == null) return l;
        // Only real video IDs: anything else is never handed to the player page.
        for (String s : String.valueOf(v).split(",")) if (s.trim().matches("[A-Za-z0-9_-]{11}")) l.add(s.trim());
        return l;
    }

    private static String str(Object v) {
        return v == null || String.valueOf(v).isEmpty() ? null : String.valueOf(v);
    }

    private static double num(Object v, double fallback) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return v == null ? fallback : Double.parseDouble(String.valueOf(v)); } catch (NumberFormatException e) { return fallback; }
    }
}
