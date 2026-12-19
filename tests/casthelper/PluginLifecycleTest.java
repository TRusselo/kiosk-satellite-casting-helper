package casthelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;
import casthelper.lounge.LoungeHttp;

public final class PluginLifecycleTest {
    static String fixture;

    static final class Host implements PluginHost {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        volatile Map<String, Object> saved;
        volatile int deviceInfoFailures; // KS not ready yet: getDeviceInfo goes unanswered
        volatile String ip = "127.0.0.1";
        volatile boolean revoked; // KS revokes host calls before stop()
        volatile String packagePath;  // where KS keeps the plugin package on this device
        public String packagePath() {
            if (packagePath == null) throw new UnsupportedOperationException("SDK 1 required");
            return packagePath;
        }
        public void showWindow(String t, String m, String b) {}
        public void hideWindow() {}
        public void log(String message) {}
        public void status(String message, boolean error) {}
        public void subscribe(String event) { calls.add("subscribe " + event); }
        public void unsubscribe(String event) {}
        public void saveSettings(Map<String, Object> values) { saved = new HashMap<>(values); calls.add("saveSettings"); }
        public void showOverlay(String key, OverlaySpec spec, OverlayFactory f) { calls.add("showOverlay " + key); }
        public void hideOverlay(String key) { calls.add("hideOverlay " + key); }
        public void executeCommand(String command, Map<String, Object> args, CommandCallback cb) {
            if (revoked) throw new IllegalStateException("host access revoked");
            calls.add(command + (args.isEmpty() ? "" : " " + args));
            Object answer = null;
            if (command.equals("getDeviceInfo") && deviceInfoFailures > 0) {
                deviceInfoFailures--;
                return; // no answer at all, as while KS is still starting
            }
            if (command.equals("getDeviceInfo")) {
                Map<String, Object> d = new HashMap<>();
                d.put("name", "Kitchen");
                d.put("ip", ip);
                answer = d;
            } else if (command.equals("getVolume")) {
                answer = 55L;
            } else if (command.equals("getSendspinPlayer")) {
                answer = Collections.singletonMap("playing", Boolean.FALSE);
            } else if (command.equals("getCameraViewState")) {
                answer = Collections.singletonMap("active", Boolean.FALSE);
            }
            final Object a = answer;
            new Thread(() -> cb.onResult(true, a, null)).start(); // answers arrive on another thread
        }
        boolean has(String prefix) {
            synchronized (calls) { for (String c : calls) if (c.startsWith(prefix)) return true; }
            return false;
        }
        void waitFor(String prefix) throws InterruptedException {
            for (int i = 0; i < 100 && !has(prefix); i++) Thread.sleep(50);
            assert has(prefix) : "never saw " + prefix + " in " + calls;
        }
    }

    /** The sender service, offline: one setPlaylist when castVideo is true. */
    static class FakeLounge implements LoungeHttp {
        final boolean castVideo;
        final LinkedBlockingDeque<String> polls = new LinkedBlockingDeque<>();
        final LinkedBlockingDeque<String> musicPolls = new LinkedBlockingDeque<>();
        final java.util.concurrent.atomic.AtomicInteger openStreams = new java.util.concurrent.atomic.AtomicInteger();
        final List<String> sent = Collections.synchronizedList(new ArrayList<String>());
        volatile CountDownLatch tokenGate;          // when set, token requests wait for it
        final java.util.concurrent.atomic.AtomicInteger gatedTokens = new java.util.concurrent.atomic.AtomicInteger();
        FakeLounge(boolean castVideo) {
            this.castVideo = castVideo;
            if (castVideo) {
                String body = "[[20,[\"setPlaylist\",{\"videoId\":\"dQw4w9WgXcQ\",\"videoIds\":\"dQw4w9WgXcQ\",\"currentIndex\":\"0\",\"currentTime\":\"0\"}]]\n]\n";
                polls.add(body.length() + "\n" + body);
            }
        }
        final java.util.concurrent.atomic.AtomicInteger screens = new java.util.concurrent.atomic.AtomicInteger();
        final List<String> binds = Collections.synchronizedList(new ArrayList<String>());
        final List<Map<String, String>> pairings = Collections.synchronizedList(new ArrayList<Map<String, String>>());
        public Response get(String url) {
            int n = screens.incrementAndGet();
            return new Response(200, "{\"screenId\":\"SCREEN" + n + "\",\"screenIdSecret\":\"SECRET+" + n + "=\"}");
        }
        public Response post(String url, Map<String, String> form) {
            if (url.contains("get_lounge_token_batch")) {
                CountDownLatch gate = tokenGate;
                if (gate != null && gatedTokens.getAndDecrement() > 0) {
                    // Like a real socket read: an interrupt doesn't end the wait.
                    boolean interrupted = false;
                    while (true) {
                        try { gate.await(20, TimeUnit.SECONDS); break; } catch (InterruptedException e) { interrupted = true; }
                    }
                    if (interrupted) Thread.currentThread().interrupt();
                }
                return new Response(200, "{\"screens\":[{\"loungeToken\":\"TOKEN\"}]}");
            }
            if (form.containsKey("req0__sc")) sent.add((url.contains("theme=m") ? "m " : "cl ") + form.get("req0__sc") + (form.containsKey("req0_videoId") ? " " + form.get("req0_videoId") : ""));
            if (url.contains("bc/bind") && "0".equals(form.get("count"))) { binds.add(url); return new Response(200, fixture); }
            if (url.contains("register_pairing_code")) pairings.add(new HashMap<>(form));
            return new Response(200, "");
        }
        public Stream open(String url) {
            final LinkedBlockingDeque<String> q = url.contains("theme=m") ? musicPolls : polls;
            final CountDownLatch closed = new CountDownLatch(1);
            openStreams.incrementAndGet();
            return new Stream() {
                boolean done;
                public String nextChunk() throws IOException {
                    try {
                        while (closed.getCount() > 0) {
                            String c = q.poll(100, TimeUnit.MILLISECONDS);
                            if (c != null) return c;
                        }
                    } catch (InterruptedException e) { throw new IOException("interrupted"); }
                    return null;
                }
                public void close() {
                    if (!done) { done = true; openStreams.decrementAndGet(); }
                    closed.countDown();
                }
            };
        }
    }

    static Map<String, Object> settings() {
        Map<String, Object> s = new HashMap<>();
        s.put("name", "");
        s.put("pauseForVoice", Boolean.TRUE);
        s.put("idleMinutes", 10L);
        s.put("uuid", "");
        s.put("screenId", "");
        s.put("screenIdSecret", "");
        s.put("deviceId", "");
        s.put("screenIdMusic", "");
        s.put("screenIdMusicSecret", "");
        return s;
    }

    public static void main(String[] args) throws Exception {
        fixture = new String(Files.readAllBytes(Paths.get("tests/casthelper/fixtures/bind-initial.txt")), StandardCharsets.UTF_8);
        startStopIsQuickAndClean();
        stopDuringACastRestores();
        idIsKept();
        stopIsQuickWhenTheConnectionHangs();
        learnsNameAndAddressLate();
        musicLaunchPairsTheMusicScreen();
        aLateStarterDoesNotLeaveASessionBehind();
        followsANewAddress();
        phonesSeeANameChange();
        theOtherAppTakingOverIsToldToTheFirst();
        volumeComesBackWhenTurnedOffMidCast();
        idsCopiedFromAnotherKioskAreRenewed();
        markerFallsBackToTheAppFolder();
        System.out.println("PluginLifecycleTest ok");
    }

    static void startStopIsQuickAndClean() throws Exception {
        Host host = new Host();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false));
        p.start(host, settings());
        assert p.httpPort() > 0;
        host.waitFor("subscribe voice.state");
        Thread.sleep(300);
        long t0 = System.nanoTime();
        p.stop();
        assert System.nanoTime() - t0 < 3_000_000_000L : "stop took over 3 s";
        Thread.sleep(500);
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            assert !(t.isAlive() && t.getName().startsWith("casthelper-")) : "thread left running: " + t.getName();
        }
    }

    /** On the display, closing the long-poll hung for 24 s and KS refused to update the plugin. */
    static void stopIsQuickWhenTheConnectionHangs() throws Exception {
        Host host = new Host();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false) {
            @Override public Stream open(String url) {
                return new Stream() {
                    public String nextChunk() throws IOException {
                        try { Thread.sleep(60_000); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                        return null;
                    }
                    public void close() {
                        try { Thread.sleep(10_000); } catch (InterruptedException ignored) {}
                    }
                };
            }
        });
        p.start(host, settings());
        host.waitFor("subscribe voice.state");
        Thread.sleep(500);
        long t0 = System.nanoTime();
        p.stop();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assert ms < 2500 : "stop() took " + ms + " ms";
    }

    /** After a restart KS didn't answer at first: the plugin stayed nameless and silent until changed. */
    static void learnsNameAndAddressLate() throws Exception {
        Host host = new Host();
        host.deviceInfoFailures = 2;
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false));
        p.start(host, settings());
        assert !p.ipAddress().isEmpty() : "no address while KS isn't answering";
        for (int i = 0; i < 80 && !"Kitchen".equals(p.deviceName()); i++) Thread.sleep(100);
        assert "Kitchen".equals(p.deviceName()) : "name never learned: " + p.deviceName();
        assert "127.0.0.1".equals(p.ipAddress()) : p.ipAddress();
        p.stop();
    }

    /** A name learned or changed after the screens connected reaches phones: they connect again with it. */
    static void phonesSeeANameChange() throws Exception {
        Host host = new Host();
        FakeLounge lounge = new FakeLounge(false);
        CastingHelperPlugin p = new CastingHelperPlugin(lounge);
        p.start(host, settings());
        for (int i = 0; i < 100 && lounge.binds.size() < 2; i++) Thread.sleep(50);
        assert lounge.binds.size() == 2 && lounge.binds.get(0).contains("name=Kitchen") : lounge.binds;
        Map<String, Object> renamed = settings();
        renamed.put("name", "Den");
        p.configure(renamed);
        for (int i = 0; i < 100 && lounge.binds.size() < 4; i++) Thread.sleep(50);
        assert lounge.binds.size() >= 4 && lounge.binds.get(lounge.binds.size() - 1).contains("name=Den") : "phones still see the old name: " + lounge.binds;
        p.stop();
    }

    /** A DIAL launch from the music app (theme=m or topic=music) pairs with the music screen, not the video one. */
    static void musicLaunchPairsTheMusicScreen() throws Exception {
        Host host = new Host();
        FakeLounge lounge = new FakeLounge(false);
        CastingHelperPlugin p = new CastingHelperPlugin(lounge);
        p.start(host, settings());
        for (int i = 0; i < 100 && (host.saved == null || str(host.saved.get("screenId")).isEmpty() || str(host.saved.get("screenIdMusic")).isEmpty()); i++) Thread.sleep(50);
        assert !str(host.saved.get("screenIdMusic")).isEmpty() : "no music screen: " + host.saved;
        assert !str(host.saved.get("screenIdMusicSecret")).isEmpty() : "no music screen secret: " + host.saved;
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:" + p.httpPort() + casthelper.dial.Dial.APP_PATH).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.getOutputStream().write("pairingCode=P1&theme=m".getBytes("UTF-8"));
        assert c.getResponseCode() == 201;
        java.net.HttpURLConnection c2 = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:" + p.httpPort() + casthelper.dial.Dial.APP_PATH).openConnection();
        c2.setRequestMethod("POST");
        c2.setDoOutput(true);
        c2.getOutputStream().write("pairingCode=P2&theme=cl&topic=music".getBytes("UTF-8"));
        assert c2.getResponseCode() == 201;
        for (int i = 0; i < 40 && lounge.pairings.size() < 2; i++) Thread.sleep(50);
        assert lounge.pairings.size() == 2 : lounge.pairings;
        assert host.saved.get("screenIdMusic").equals(lounge.pairings.get(0).get("screen_id")) : lounge.pairings + " vs " + host.saved;
        assert host.saved.get("screenIdMusic").equals(lounge.pairings.get(1).get("screen_id")) : lounge.pairings + " vs " + host.saved;
        assert host.saved.get("screenIdMusicSecret").equals(lounge.pairings.get(1).get("screenIdSecret")) : lounge.pairings + " vs " + host.saved;
        p.stop();
    }

    static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    /** KS 2026.11.25 offers no packagePath: the marker goes beside the app's cache folder. */
    static void markerFallsBackToTheAppFolder() throws Exception {
        java.nio.file.Path app = java.nio.file.Files.createTempDirectory("app");
        java.nio.file.Files.createDirectories(app.resolve("cache"));
        String old = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", app.resolve("cache").toString());
        try {
            Host host = new Host(); // no packagePath
            CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false));
            p.start(host, settings());
            java.nio.file.Path marker = app.resolve("files/casting-helper-owner");
            assert java.nio.file.Files.isRegularFile(marker) : "no marker at " + marker;
            assert p.uuid().equals(new String(java.nio.file.Files.readAllBytes(marker), "UTF-8").trim());
            p.stop();
        } finally {
            System.setProperty("java.io.tmpdir", old);
        }
    }

    /** Fleet Management copies a leader's plugin settings, IDs included: a follower makes its own. */
    static void idsCopiedFromAnotherKioskAreRenewed() throws Exception {
        java.nio.file.Path leaderFiles = java.nio.file.Files.createTempDirectory("leader").resolve("files");
        java.nio.file.Path followerFiles = java.nio.file.Files.createTempDirectory("follower").resolve("files");

        // The leader makes its IDs.
        Host leader = new Host();
        leader.packagePath = leaderFiles.resolve("plugins-v1/abc/plugin.zip").toString();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false));
        p.start(leader, settings());
        leader.waitFor("saveSettings");
        for (int i = 0; i < 60 && str(leader.saved.get("screenId")).isEmpty(); i++) Thread.sleep(50);
        Map<String, Object> leaderSettings = new HashMap<>(leader.saved);
        String leaderUuid = str(leaderSettings.get("uuid"));
        p.stop();

        // The leader restarting keeps them (a new package folder, as after an update).
        Host again = new Host();
        again.packagePath = leaderFiles.resolve("plugins-v1/def/plugin.zip").toString();
        CastingHelperPlugin q = new CastingHelperPlugin(new FakeLounge(false));
        q.start(again, leaderSettings);
        Thread.sleep(300);
        assert leaderUuid.equals(q.uuid()) : "the leader's own IDs changed";
        q.stop();

        // A follower given the leader's settings makes new ones, and drops the screen IDs.
        Host follower = new Host();
        follower.packagePath = followerFiles.resolve("plugins-v1/abc/plugin.zip").toString();
        CastingHelperPlugin f = new CastingHelperPlugin(new FakeLounge(false));
        f.start(follower, leaderSettings);
        follower.waitFor("saveSettings");
        assert !leaderUuid.equals(f.uuid()) : "the follower kept the leader's display ID";
        for (int i = 0; i < 60 && str(follower.saved.get("screenId")).equals(str(leaderSettings.get("screenId"))); i++) Thread.sleep(50);
        assert !str(follower.saved.get("screenId")).equals(str(leaderSettings.get("screenId"))) : "the follower kept the leader's screen ID";
        assert !str(follower.saved.get("screenIdSecret")).equals(str(leaderSettings.get("screenIdSecret"))) : "the follower kept the leader's screen secret";
        f.stop();
    }

    /** KS revokes host calls before stop(): the volume goes back through Android directly. */
    static void volumeComesBackWhenTurnedOffMidCast() throws Exception {
        Host host = new Host();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(true));
        final List<Integer> direct = Collections.synchronizedList(new ArrayList<Integer>());
        p.directVolume = direct::add;
        p.start(host, settings());
        host.waitFor("showOverlay player");
        host.waitFor("getVolume");
        Thread.sleep(200);
        host.revoked = true;
        p.stop();
        assert direct.contains(55) : "volume not restored: " + direct;
    }

    /** stop() while a connection is still being set up, then start(): the old one must not survive. */
    static void aLateStarterDoesNotLeaveASessionBehind() throws Exception {
        FakeLounge lounge = new FakeLounge(false);
        lounge.tokenGate = new CountDownLatch(1);
        lounge.gatedTokens.set(2); // both of the first start's connections wait
        CastingHelperPlugin p = new CastingHelperPlugin(lounge);
        p.start(new Host(), settings());
        Thread.sleep(800);
        p.stop();
        p.start(new Host(), settings());
        for (int i = 0; i < 60 && lounge.openStreams.get() < 2; i++) Thread.sleep(50);
        lounge.tokenGate.countDown(); // the old start finishes connecting now
        Thread.sleep(1500);
        int open = lounge.openStreams.get();
        p.stop();
        assert open == 2 : open + " connections open, expected 2";
    }

    /** A new Wi-Fi address must reach discovery without another network event. */
    static void followsANewAddress() throws Exception {
        Host host = new Host();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false));
        p.deviceRefreshTicks = 1;
        p.start(host, settings());
        for (int i = 0; i < 60 && !"127.0.0.1".equals(p.ipAddress()); i++) Thread.sleep(50);
        host.ip = "10.9.8.7";
        for (int i = 0; i < 80 && !"10.9.8.7".equals(p.ipAddress()); i++) Thread.sleep(100);
        // A new address means a Wi-Fi reconnect: discovery joins the group again.
        for (int i = 0; i < 40 && p.discoveryRestarts() == 0; i++) Thread.sleep(100);
        int restarts = p.discoveryRestarts();
        // So does KS reporting a network change.
        java.util.Map<String, Object> up = new java.util.HashMap<>();
        up.put("up", Boolean.TRUE);
        p.onEvent("ks.device.network", up);
        for (int i = 0; i < 40 && p.discoveryRestarts() == restarts; i++) Thread.sleep(100);
        int afterEvent = p.discoveryRestarts();
        p.stop();
        assert "10.9.8.7".equals(p.ipAddress()) : p.ipAddress();
        assert restarts >= 1 : "discovery wasn't restarted after the address changed";
        assert afterEvent > restarts : "discovery wasn't restarted after a network event";
    }

    /** The music app takes over from the video app: the video phone is told nothing plays here now. */
    static void theOtherAppTakingOverIsToldToTheFirst() throws Exception {
        Host host = new Host();
        FakeLounge lounge = new FakeLounge(true);
        CastingHelperPlugin p = new CastingHelperPlugin(lounge);
        p.start(host, settings());
        host.waitFor("showOverlay player");
        String body = "[[21,[\"setPlaylist\",{\"videoId\":\"aaaaaaaaaaa\",\"videoIds\":\"aaaaaaaaaaa\",\"currentIndex\":\"0\"}]]\n]\n";
        Thread.sleep(300);
        final int before = lounge.sent.size(); // only what's sent after Music takes over counts
        lounge.musicPolls.add(body.length() + "\n" + body);
        boolean told = false;
        for (int i = 0; i < 60 && !told; i++) {
            Thread.sleep(50);
            synchronized (lounge.sent) { told = lounge.sent.subList(before, lounge.sent.size()).contains("cl nowPlaying"); }
        }
        p.stop();
        assert told : "the video phone wasn't told: " + lounge.sent;
    }

    static void stopDuringACastRestores() throws Exception {
        Host host = new Host();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(true));
        final List<Integer> direct = Collections.synchronizedList(new ArrayList<Integer>());
        p.directVolume = direct::add;
        p.start(host, settings());
        host.waitFor("showOverlay player");
        host.waitFor("getVolume");
        p.stop();
        assert host.has("setVolume {percent=55}") || direct.contains(55) : host.calls + " " + direct;
        assert host.has("hideOverlay player") : host.calls;
    }

    static void idIsKept() throws Exception {
        Host host = new Host();
        CastingHelperPlugin p = new CastingHelperPlugin(new FakeLounge(false));
        p.start(host, settings());
        host.waitFor("saveSettings");
        String uuid = (String) host.saved.get("uuid");
        assert uuid != null && uuid.length() >= 32 : host.saved;
        p.stop();
        Host again = new Host();
        CastingHelperPlugin q = new CastingHelperPlugin(new FakeLounge(false));
        q.start(again, host.saved);
        Thread.sleep(500);
        assert uuid.equals(q.uuid()) : q.uuid();
        assert again.saved == null || uuid.equals(again.saved.get("uuid")) : again.saved;
        q.stop();
    }
}
