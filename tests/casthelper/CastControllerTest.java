package casthelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import casthelper.cast.CastController;
import casthelper.cast.KsControl;
import casthelper.cast.Player;
import casthelper.lounge.LoungeMessage;

public final class CastControllerTest {
    static final class Rec {
        final List<String> calls = new ArrayList<>();
        final List<String> sent = new ArrayList<>();
        final List<Map<String, Object>> sentArgs = new ArrayList<>();
        int volume = 60;
        boolean music = true, camera;
        int ended;
        long now = 1_000_000;
        boolean called(String c) { return calls.contains(c); }
        long count(String c) { return calls.stream().filter(c::equals).count(); }
        Map<String, Object> last(String name) {
            for (int i = sent.size() - 1; i >= 0; i--) if (sent.get(i).equals(name)) return sentArgs.get(i);
            return null;
        }
    }

    static CastController make(final Rec r, boolean pauseForVoice) { return make(r, pauseForVoice, true); }

    static CastController make(final Rec r, boolean pauseForVoice, boolean screensaverOverMusic) {
        Player p = new Player() {
            List<String> queue = new ArrayList<>();
            public void open() { r.calls.add("open"); }
            // "load X N" keeps the older tests readable: X is what now plays, from N seconds.
            public void loadQueue(List<String> ids, int index, double start) {
                queue = new ArrayList<>(ids);
                r.calls.add("queue " + String.join(",", ids) + " " + index + " " + (int) start);
                r.calls.add("load " + ids.get(index) + " " + (int) start);
            }
            public void playAt(int index) { r.calls.add("playAt " + index); r.calls.add("load " + queue.get(index) + " 0"); }
            public void play() { r.calls.add("play"); }
            public void pause() { r.calls.add("pause"); }
            public void seek(double s) { r.calls.add("seek " + (int) s); }
            public void close() { r.calls.add("close"); }
            public void setCaptions(String code) { r.calls.add("captions " + code); }
        };
        KsControl ks = new KsControl() {
            public void screenOn() { r.calls.add("screenOn"); }
            public void stopScreensaver() { r.calls.add("stopScreensaver"); }
            public void postponeScreensaver() { r.calls.add("postpone"); }
            public int getVolume() { return r.volume; }
            public void setVolume(int percent) { r.calls.add("setVolume " + percent); r.volume = percent; }
            public boolean musicPlaying() { return r.music; }
            public void pauseMusic() { r.calls.add("pauseMusic"); r.music = false; }
            public boolean cameraViewActive() { return r.camera; }
        };
        return new CastController(p, ks, (name, args) -> { r.sent.add(name); r.sentArgs.add(args); },
            () -> r.now, new CastController.Settings(pauseForVoice, 10, screensaverOverMusic), () -> r.ended++);
    }

    static LoungeMessage msg(String name, Object... kv) {
        Map<String, Object> a = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) a.put((String) kv[i], kv[i + 1]);
        return new LoungeMessage(10, name, a);
    }

    static CastController playing(Rec r) {
        CastController c = make(r, true);
        c.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa,bbbbbbbbbbb",
            "currentIndex", "0", "currentTime", "5", "listId", "L1"));
        c.onPlayerState(1, 5, 100);
        return c;
    }

    public static void main(String[] args) {
        startsASession();
        senderControls();
        nextAndPrevious();
        errorsSkip();
        endedLastVideoEnds();
        volume();
        stopVideoRestores();
        voice();
        covered();
        keepsScreensaverAway();
        idleEnd();
        senders();
        shutdownAndUserClose();
        captions();
        screenControls();
        knowsWhichApp();
        playersOwnPlaylist();
        musicAndTheScreensaver();
        badIdsAreDropped();
        System.out.println("CastControllerTest ok");
    }

    static void startsASession() {
        Rec r = new Rec();
        CastController c = make(r, true);
        assert !c.active();
        c.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa,bbbbbbbbbbb",
            "currentIndex", "0", "currentTime", "5"));
        assert c.active();
        assert r.calls.indexOf("screenOn") < r.calls.indexOf("open") && r.called("stopScreensaver") : r.calls;
        assert r.called("pauseMusic") && r.called("load aaaaaaaaaaa 5") : r.calls;
        assert "aaaaaaaaaaa".equals(r.last("nowPlaying").get("videoId")) : r.sentArgs;
        Map<String, Object> nav = r.last("onHasPreviousNextChanged");
        assert Boolean.TRUE.equals(nav.get("hasNext")) && Boolean.FALSE.equals(nav.get("hasPrevious")) : nav;

        Rec quiet = new Rec();
        quiet.music = false;
        make(quiet, true).onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa"));
        assert !quiet.called("pauseMusic");
    }

    static void senderControls() {
        Rec r = new Rec();
        CastController c = playing(r);
        assert "1".equals(String.valueOf(r.last("onStateChange").get("state"))) : r.sentArgs;
        c.onLoungeMessage(msg("pause"));
        c.onLoungeMessage(msg("play"));
        c.onLoungeMessage(msg("seekTo", "newTime", "30"));
        assert r.calls.containsAll(java.util.Arrays.asList("pause", "play", "seek 30")) : r.calls;
    }

    static void nextAndPrevious() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onLoungeMessage(msg("next"));
        assert r.called("load bbbbbbbbbbb 0") : r.calls;
        c.onLoungeMessage(msg("previous"));
        assert r.count("load aaaaaaaaaaa 0") == 1 : r.calls;
        c.onLoungeMessage(msg("next"));
        int loads = (int) r.calls.stream().filter(s -> s.startsWith("load")).count();
        c.onLoungeMessage(msg("next"));
        assert r.calls.stream().filter(s -> s.startsWith("load")).count() == loads : "next at the end loaded something";
    }

    static void errorsSkip() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onPlayerError(150);
        assert r.sent.contains("onError") && r.called("load bbbbbbbbbbb 0") : r.sent + " " + r.calls;
        c.onPlayerError(150);
        assert !c.active() && r.called("close") && r.called("setVolume 60") && r.ended == 1 : r.calls;
        assert r.last("nowPlaying").get("videoId") == null;
    }

    static void endedLastVideoEnds() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onPlayerState(0, 100, 100);
        assert c.active() && r.called("load bbbbbbbbbbb 0") : "ended should advance";
        c.onPlayerState(0, 100, 100);
        assert !c.active() && r.ended == 1;
    }

    static void volume() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onLoungeMessage(msg("setVolume", "volume", "40", "muted", "false"));
        assert r.called("setVolume 40") && "40".equals(String.valueOf(r.last("onVolumeChanged").get("volume"))) : r.sentArgs;
        r.now += 300;
        c.onVolumeChanged(); // ours
        c.onLoungeMessage(msg("stopVideo"));
        assert r.called("setVolume 60") : "volume not restored: " + r.calls;

        Rec p = new Rec();
        CastController d = playing(p);
        d.onLoungeMessage(msg("setVolume", "volume", "40"));
        p.now += 5000;
        p.volume = 25;
        d.onVolumeChanged(); // the person pressed a button
        d.onLoungeMessage(msg("stopVideo"));
        assert !p.called("setVolume 60") : "restored over the person's choice: " + p.calls;
    }

    static void stopVideoRestores() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onLoungeMessage(msg("stopVideo"));
        assert !c.active() && r.called("close") && r.ended == 1;
    }

    static void voice() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onVoiceState("listening");
        assert r.count("pause") == 1;
        c.onPlayerState(2, 6, 100);
        c.onVoiceState("idle");
        assert r.count("play") == 1 : r.calls;

        Rec s = new Rec();
        CastController d = playing(s);
        d.onLoungeMessage(msg("pause"));
        d.onPlayerState(2, 6, 100);
        d.onVoiceState("listening");
        d.onVoiceState("idle");
        assert s.count("play") == 0 : "resumed a video the sender paused";

        Rec off = new Rec();
        CastController e = make(off, false);
        e.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa"));
        e.onPlayerState(1, 0, 100);
        e.onVoiceState("listening");
        assert off.count("pause") == 0;
    }

    static void covered() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onScreensaver(true);
        assert r.count("pause") == 1;
        c.onScreensaver(false);
        assert r.count("play") == 1;
        r.camera = true;
        c.tick();
        assert r.count("pause") == 2;
        r.camera = false;
        c.tick();
        assert r.count("play") == 2;
        c.onWindowVisible(false);
        assert r.count("pause") == 3;
        c.onWindowVisible(true);
        assert r.count("play") == 3;
        // Two holds: resumes only when both are gone.
        c.onScreensaver(true);
        c.onVoiceState("listening");
        c.onScreensaver(false);
        assert r.count("play") == 3;
        c.onVoiceState("idle");
        assert r.count("play") == 4;
    }

    static void keepsScreensaverAway() {
        Rec r = new Rec();
        CastController c = playing(r);
        long before = r.count("postpone");
        for (int i = 0; i < 30; i++) { r.now += 2000; c.tick(); } // 60 s
        long n = r.count("postpone") - before;
        assert n >= 2 : "postponed " + n + " times in 60 s";
        // Kiosk Satellite allows short idle timeouts (10 s here): the gap between resets must stay well under one.
        long last = r.now, seen = r.count("postpone"), widest = 0;
        for (int i = 0; i < 30; i++) {
            r.now += 2000;
            c.tick();
            if (r.count("postpone") > seen) { seen = r.count("postpone"); widest = Math.max(widest, r.now - last); last = r.now; }
        }
        widest = Math.max(widest, r.now - last);
        assert widest <= 5000 : "the screensaver could start: " + widest + " ms between resets";
    }

    static void idleEnd() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onLoungeMessage(msg("pause"));
        c.onPlayerState(2, 6, 100);
        r.now += 9 * 60_000;
        c.tick();
        assert c.active();
        r.now += 61_000;
        c.tick();
        assert !c.active() && r.ended == 1;
    }

    static String devices(String... ids) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < ids.length; i++) {
            if (i > 0) b.append(',');
            b.append("{\"type\":\"REMOTE_CONTROL\",\"id\":\"").append(ids[i]).append("\",\"name\":\"Phone ").append(ids[i]).append("\"}");
        }
        b.append(ids.length > 0 ? "," : "").append("{\"type\":\"LOUNGE_SCREEN\",\"id\":\"screen\"}]");
        return b.toString();
    }

    static void senders() {
        Rec r = new Rec();
        CastController c = make(r, true);
        c.onLoungeMessage(msg("loungeStatus", "devices", devices("A")));
        c.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa"));
        c.onLoungeMessage(msg("loungeStatus", "devices", devices("A", "B")));
        c.onLoungeMessage(msg("loungeStatus", "devices", devices("B")));
        assert c.active() : "ended while a phone was still connected";
        c.onLoungeMessage(msg("loungeStatus", "devices", devices()));
        c.onLoungeMessage(msg("remoteDisconnected", "id", "B"));
        assert c.active() && r.ended == 0 : "stopped when the last phone or browser tab left";
    }

    static void captions() {
        Rec r = new Rec();
        CastController c = playing(r);
        assert r.called("captions ") : "captions not off by default: " + r.calls;
        c.onLoungeMessage(msg("setSubtitlesTrack", "videoId", "aaaaaaaaaaa", "languageCode", "en"));
        assert r.called("captions en") : r.calls;
        Map<String, Object> changed = r.last("onSubtitlesTrackChanged");
        assert changed != null && "en".equals(changed.get("languageCode")) && "aaaaaaaaaaa".equals(changed.get("videoId")) : r.sentArgs;
        c.onLoungeMessage(msg("next"));
        assert r.calls.lastIndexOf("captions en") > r.calls.indexOf("load bbbbbbbbbbb 0") : "choice not kept for the next video: " + r.calls;
        c.onLoungeMessage(msg("setSubtitlesTrack", "videoId", "bbbbbbbbbbb", "languageCode", ""));
        assert r.calls.get(r.calls.size() - 1).equals("captions ") : r.calls;
        assert "".equals(r.last("onSubtitlesTrackChanged").get("languageCode"));
    }

    static void screenControls() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onLoungeMessage(msg("getSubtitlesTrack"));
        assert r.last("onSubtitlesTrackChanged") != null && "".equals(r.last("onSubtitlesTrackChanged").get("languageCode")) : r.sentArgs;

        c.onScreenControl("playpause");
        assert r.count("pause") == 1 : r.calls;
        c.onScreenControl("playpause");
        assert r.count("play") == 1 : r.calls;
        c.onScreenControl("next");
        assert r.called("load bbbbbbbbbbb 0") : r.calls;
        c.onScreenControl("previous");
        assert r.called("load aaaaaaaaaaa 0") : r.calls;

        c.onScreenControl("captions");
        assert r.calls.get(r.calls.size() - 1).equals("captions auto") : r.calls;
        c.onCaptionsShown("en");
        assert "en".equals(r.last("onSubtitlesTrackChanged").get("languageCode")) : r.sentArgs;
        c.onScreenControl("captions");
        assert r.calls.get(r.calls.size() - 1).equals("captions ") : r.calls;
        assert "".equals(r.last("onSubtitlesTrackChanged").get("languageCode"));

        c.onScreenControl("stop");
        assert !c.active() && r.ended == 1;
    }

    static void knowsWhichApp() {
        Rec r = new Rec();
        CastController c = make(r, true);
        c.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa"), true);
        assert c.active() && c.music();
        c.onLoungeMessage(msg("setPlaylist", "videoId", "bbbbbbbbbbb", "videoIds", "bbbbbbbbbbb"), false);
        assert c.active() && !c.music() : "a cast from the other app should take over";
    }

    static void playersOwnPlaylist() {
        Rec r = new Rec();
        CastController c = playing(r);
        assert r.called("queue aaaaaaaaaaa,bbbbbbbbbbb 0 5") : r.calls;
        c.onLoungeMessage(msg("next"));
        assert r.called("playAt 1") : r.calls;
        // The player's own ⏮: the queue follows, the player isn't driven again.
        int before = r.calls.size();
        c.onPlayerIndex(0);
        assert r.calls.size() == before : "drove the player: " + r.calls.subList(before, r.calls.size());
        Map<String, Object> np = r.last("nowPlaying");
        assert "aaaaaaaaaaa".equals(np.get("videoId")) : np;
        assert Boolean.TRUE.equals(r.last("onHasPreviousNextChanged").get("hasNext"));
        c.onPlayerIndex(7); // out of range: ignored
        assert "aaaaaaaaaaa".equals(r.last("nowPlaying").get("videoId"));
    }

    static void musicAndTheScreensaver() {
        Rec r = new Rec();
        CastController c = make(r, true, true);
        c.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa"), true);
        c.onPlayerState(1, 0, 100);
        for (int i = 0; i < 30; i++) { r.now += 2000; c.tick(); }
        assert r.count("postpone") == 0 : "held the screensaver off during music";
        c.onScreensaver(true);
        c.onWindowVisible(false);
        r.camera = true;
        c.tick();
        assert r.count("pause") == 0 : "covered music paused: " + r.calls;
        c.onVoiceState("listening");
        assert r.count("pause") == 1 : "voice should pause music";

        Rec v = new Rec();
        CastController d = make(v, true, false);
        d.onLoungeMessage(msg("setPlaylist", "videoId", "aaaaaaaaaaa", "videoIds", "aaaaaaaaaaa"), true);
        d.onPlayerState(1, 0, 100);
        for (int i = 0; i < 30; i++) { v.now += 2000; d.tick(); }
        assert v.count("postpone") >= 2 : "setting off: music should hold it off like video";
        d.onScreensaver(true);
        assert v.count("pause") == 1;
    }

    static void badIdsAreDropped() {
        Rec r = new Rec();
        CastController c = make(r, true);
        c.onLoungeMessage(msg("setPlaylist", "videoId", "bbbbbbbbbbb", "videoIds", "x'</script>,bbbbbbbbbbb", "currentIndex", "1"));
        assert r.called("queue bbbbbbbbbbb 0 0") : r.calls;
    }

    static void shutdownAndUserClose() {
        Rec r = new Rec();
        CastController c = playing(r);
        c.onLoungeMessage(msg("setVolume", "volume", "30"));
        c.shutdown();
        assert !c.active() && r.called("close") && r.called("setVolume 60") : r.calls;

        Rec u = new Rec();
        CastController d = playing(u);
        d.onUserClose();
        assert !d.active() && u.called("close") && u.ended == 1;
        assert u.last("nowPlaying").get("videoId") == null;
        Collections.emptyList();
    }
}
