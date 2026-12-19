// SPDX-License-Identifier: MIT
package casthelper;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.view.View;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;
import casthelper.cast.CastController;
import casthelper.cast.KsControl;
import casthelper.dial.Dial;
import casthelper.dial.Ssdp;
import casthelper.lounge.LoungeHttp;
import casthelper.lounge.LoungeMessage;
import casthelper.lounge.LoungeSession;
import casthelper.net.MiniHttpServer;
import casthelper.player.WebPlayer;

/**
 * Kiosk Satellite plugin: answers a sender app's cast button (DIAL + the sender's TV-remote session) and plays
 * the cast video in a full-screen overlay. All cast state lives on one thread, "casthelper-main".
 */
public final class CastingHelperPlugin implements KioskPlugin {
    private static final long TICK_MS = 2000;
    private static final String CONTEXT_KEY = "ctx";

    private final LoungeHttp loungeHttp;
    private volatile PluginHost host;
    private volatile boolean stopping;
    private final Map<String, Object> settings = new ConcurrentHashMap<>();
    private volatile String uuid = "";
    private volatile String name = "Kiosk Satellite";
    private volatile String ip = "";
    private volatile boolean deviceKnown;   // KS answered getDeviceInfo
    /** Re-read the device's name and address every this many ticks (2 s each). */
    int deviceRefreshTicks = 15;
    private int ticks;

    private ScheduledExecutorService main;
    private MiniHttpServer http;
    private int httpPort;
    private Ssdp ssdp;                 // casthelper-main only
    private volatile int discoveryRestarts;

    int discoveryRestarts() { return discoveryRestarts; }
    /** One session per sender app: "cl" the video app, "m" the music app. */
    private static final String[] THEMES = {"cl", "m"};
    private final Map<String, LoungeSession> lounges = new ConcurrentHashMap<>();
    private final Map<String, String> loungeNames = new ConcurrentHashMap<>(); // the name each screen told phones
    private final Map<String, String> pendingPairingCodes = new ConcurrentHashMap<>();
    private final java.util.List<Thread> loungeStarters = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile String activeTheme = "cl";   // the app whose cast is on screen
    /** Bumped by every start and stop: a connection set up for an older one is dropped. */
    private final java.util.concurrent.atomic.AtomicInteger generation = new java.util.concurrent.atomic.AtomicInteger();
    private volatile String replyTheme = "cl";    // the app whose message is being handled
    private CastController controller;     // main thread only
    private volatile boolean castActive;
    private volatile Object multicastLock;  // WifiManager.MulticastLock, held while running
    /**
     * Sets the device's media volume (KS's master volume) through Android itself, for when host
     * calls are no longer allowed: KS revokes them before stop(). Set once a Context arrives.
     */
    volatile java.util.function.IntConsumer directVolume;

    public CastingHelperPlugin() { this(new LoungeHttp.UrlLoungeHttp()); }

    CastingHelperPlugin(LoungeHttp loungeHttp) { this.loungeHttp = loungeHttp; }

    int httpPort() { return httpPort; }

    String uuid() { return uuid; }

    String deviceName() { return name; }

    /** The address to give phones: what KS reported, else the Wi-Fi address Android has. */
    String ipAddress() {
        String a = ip;
        return a.isEmpty() ? localIpv4() : a;
    }

    static String localIpv4() {
        String fallback = "";
        try {
            for (java.net.NetworkInterface n : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (java.net.InetAddress a : java.util.Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress()) continue;
                    if (n.getName().startsWith("wlan")) return a.getHostAddress();
                    if (fallback.isEmpty() && a.isSiteLocalAddress()) fallback = a.getHostAddress();
                }
            }
        } catch (java.net.SocketException | RuntimeException ignored) {
            // no address yet
        }
        return fallback;
    }

    // --- lifecycle -------------------------------------------------------------------------

    @Override public void start(PluginHost host, Map<String, Object> initial) throws Exception {
        this.host = host;
        generation.incrementAndGet();
        stopping = false;
        settings.clear();
        for (Map.Entry<String, Object> e : initial.entrySet()) if (e.getValue() != null) settings.put(e.getKey(), e.getValue());
        uuid = str(settings.get("uuid"));
        java.io.File owner = ownerFile(host);
        if (owner == null) log("No place to record this kiosk's display ID: Fleet copies won't be detected.");
        String madeHere = readOwner(owner);
        // Fleet Management copies a leader's settings, IDs included: IDs this kiosk didn't make
        // would make several displays look like one to phones, so this one makes its own.
        boolean copied = !uuid.isEmpty() && owner != null && !uuid.equals(madeHere);
        if (uuid.isEmpty() || copied) {
            if (copied) log("These IDs were made on another kiosk (copied by Fleet?): making new ones.");
            uuid = UUID.randomUUID().toString();
            settings.put("uuid", uuid);
            settings.put("screenId", "");
            settings.put("screenIdSecret", "");
            settings.put("screenIdMusic", "");
            settings.put("screenIdMusicSecret", "");
            settings.put("deviceId", "");
            host.saveSettings(new HashMap<>(settings));
        }
        writeOwner(owner, uuid);

        main = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "casthelper-main");
            t.setDaemon(true);
            return t;
        });
        controller = newController();

        http = new MiniHttpServer(0, r -> Dial.route(r, currentIp(r.headers.get("host")), httpPort, name, uuid, launcher));
        httpPort = http.start();

        host.subscribe("voice.state");
        host.subscribe("screensaver.state");
        host.subscribe("device.volume");
        host.subscribe("device.network");

        main.execute(this::setUp);
        main.scheduleWithFixedDelay(() -> guard(() -> {
            // Not known yet after a restart, and now and then in case the Wi-Fi address changed.
            if (!deviceKnown || ++ticks % Math.max(1, deviceRefreshTicks) == 0) refreshDevice();
            if (castActive) controller.tick();
            else renameScreens();
        }), TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
        host.status("Waiting for a cast", false);
    }

    /** On casthelper-main: name, address, discovery and the lounge. */
    private void setUp() {
        refreshDevice();
        startDiscovery();
        takeMulticastLock();
        final int gen = generation.get();
        for (final String theme : THEMES) {
            Thread t = new Thread(() -> startLounge(theme, gen), "casthelper-lounge-start-" + theme);
            t.setDaemon(true);
            loungeStarters.add(t);
            t.start();
        }
    }

    @Override public void configure(Map<String, Object> next) {
        for (Map.Entry<String, Object> e : next.entrySet()) if (e.getValue() != null) settings.put(e.getKey(), e.getValue());
        ScheduledExecutorService m = main;
        if (m != null) m.execute(() -> guard(() -> {
            refreshDevice();
            if (!controller.active()) { controller = newController(); renameScreens(); }
        }));
    }

    @Override public void execute(String command, Map<String, Object> arguments) {
        throw new IllegalArgumentException("Casting Helper has no actions");
    }

    @Override public void onEvent(String event, final Map<String, Object> payload) {
        ScheduledExecutorService m = main;
        if (m == null || stopping) return;
        switch (event) {
            case "ks.voice.state": m.execute(() -> guard(() -> controller.onVoiceState(str(payload.get("state"))))); break;
            case "ks.screensaver.state": m.execute(() -> guard(() -> controller.onScreensaver(Boolean.TRUE.equals(payload.get("active"))))); break;
            case "ks.device.volume": m.execute(() -> guard(() -> controller.onVolumeChanged())); break;
            // A reconnect can drop the discovery socket's group membership: join again.
            case "ks.device.network": m.execute(() -> guard(() -> { refreshDevice(); restartDiscovery(); })); break;
            case "overlay.closed":
                if (WebPlayer.KEY.equals(payload.get("key"))) m.execute(() -> guard(() -> { controller.onUserClose(); castActive = controller.active(); }));
                break;
            default: break;
        }
    }

    @Override public void stop() throws Exception {
        stopping = true;
        generation.incrementAndGet();
        ScheduledExecutorService m = main;
        if (m != null) {
            try {
                Future<?> f = m.submit(() -> guard(() -> { controller.shutdown(); castActive = false; }));
                f.get(800, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // carry on stopping
            }
        }
        java.util.List<LoungeSession> open;
        synchronized (lounges) { open = new java.util.ArrayList<>(lounges.values()); lounges.clear(); }
        for (LoungeSession l : open) l.flush(200);
        for (LoungeSession l : open) l.stop();
        for (Thread starter : loungeStarters) { starter.interrupt(); starter.join(100); }
        loungeStarters.clear();
        if (ssdp != null) ssdp.stop();
        if (http != null) http.stop();
        if (m != null) {
            m.shutdownNow();
            m.awaitTermination(200, TimeUnit.MILLISECONDS);
        }
        releaseMulticastLock();
        main = null;
    }

    // --- pieces ------------------------------------------------------------------------------

    /**
     * A file in Kiosk Satellite's own storage on this device that records the display ID made
     * here. Fleet copies settings, never this file. Null when the package path isn't known.
     */
    static java.io.File ownerFile(PluginHost host) {
        java.io.File dir = null;
        try {
            java.io.File f = new java.io.File(host.packagePath()).getAbsoluteFile();
            for (java.io.File d = f.getParentFile(); d != null; d = d.getParentFile()) {
                if ("files".equals(d.getName())) { dir = d; break; } // stable across plugin updates
            }
        } catch (RuntimeException | LinkageError e) {
            // packagePath isn't offered by every KS release
        }
        if (dir == null) {
            // In an Android app, java.io.tmpdir is the app's cache folder: "files" sits beside it.
            String tmp = System.getProperty("java.io.tmpdir");
            java.io.File cache = tmp == null ? null : new java.io.File(tmp);
            if (cache != null && "cache".equals(cache.getName()) && cache.getParentFile() != null) {
                dir = new java.io.File(cache.getParentFile(), "files");
            }
        }
        return dir == null ? null : new java.io.File(dir, "casting-helper-owner");
    }

    private static String readOwner(java.io.File f) {
        if (f == null || !f.isFile()) return "";
        try {
            try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int n;
                while ((n = in.read(buf)) > 0 && b.size() < 4096) b.write(buf, 0, n);
                return new String(b.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
            }
        } catch (java.io.IOException | RuntimeException e) {
            return "";
        }
    }

    private void writeOwner(java.io.File f, String id) {
        if (f == null || id.equals(readOwner(f))) return;
        try {
            java.io.File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            // java.nio.file is Android 8+; the manifest allows Android 7.
            try (java.io.OutputStream o = new java.io.FileOutputStream(f)) {
                o.write(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (java.io.IOException | RuntimeException e) {
            log("Couldn't record this kiosk's display ID: " + e.getMessage());
        }
    }

    private CastController newController() {
        boolean voice = !Boolean.FALSE.equals(settings.get("pauseForVoice"));
        int idle = (int) Math.max(1, num(settings.get("idleMinutes"), 10));
        boolean overMusic = !Boolean.FALSE.equals(settings.get("screensaverOverMusic"));
        int maxHeight = casthelper.player.PlayerPage.maxHeight(str(settings.getOrDefault("maxQuality", "480p")));
        WebPlayer player = new WebPlayer(host, new WebPlayer.Callbacks() {
            public void onPlayerState(int s, double t, double d) { post(() -> controller.onPlayerState(s, t, d)); }
            public void onPlayerError(int code) { post(() -> controller.onPlayerError(code)); }
            public void onUserClose() { post(() -> controller.onUserClose()); }
            public void onWindowVisible(boolean visible) { post(() -> controller.onWindowVisible(visible)); }
            public void onPlayerIndex(int i) { post(() -> controller.onPlayerIndex(i)); }
            public void onCaptionsShown(String code) { post(() -> controller.onCaptionsShown(code)); }
        }, maxHeight);
        return new CastController(player, new HostKsControl(), (n, a) -> {
            LoungeSession l = lounges.get(controller != null && controller.active() ? activeTheme : replyTheme);
            if (l != null) l.send(n, a);
        }, System::currentTimeMillis, new CastController.Settings(voice, idle, overMusic), () -> {
            castActive = false;
            status("Waiting for a cast");
        });
    }

    private void post(Runnable r) {
        ScheduledExecutorService m = main;
        if (m == null || stopping) return;
        try {
            m.execute(() -> guard(() -> { r.run(); castActive = controller.active(); }));
        } catch (RuntimeException rejected) {
            // stopping
        }
    }

    private final Dial.Launcher launcher = new Dial.Launcher() {
        @Override public void launch(Map<String, String> params) {
            String code = params.get("pairingCode");
            String theme = "m".equals(params.get("theme")) || "music".equals(params.get("topic")) ? "m" : "cl";
            LoungeSession l = lounges.get(theme);
            if (l == null) { if (code != null) pendingPairingCodes.put(theme, code); return; }
            try {
                l.pair(code);
            } catch (IOException e) {
                log("Pairing failed: " + e.getMessage());
            }
        }
        @Override public void stop() { post(() -> controller.onUserClose()); }
        @Override public boolean running() { return castActive; }
    };

    /**
     * On casthelper-main, between casts. Phones learn the name when a screen connects, so a name
     * learned late (KS slow to answer at boot) or changed in settings needs the screen to connect again.
     */
    private void renameScreens() {
        if (stopping || !deviceKnown) return;
        final int gen = generation.get();
        for (final String theme : THEMES) {
            String told = loungeNames.get(theme);
            if (told == null || told.equals(name)) continue;
            final LoungeSession old;
            synchronized (lounges) { old = lounges.remove(theme); loungeNames.remove(theme); }
            if (old == null) continue;
            log("Telling phones the new name: " + name);
            Thread t = new Thread(() -> { old.stop(); startLounge(theme, gen); }, "casthelper-lounge-rename-" + theme);
            t.setDaemon(true);
            loungeStarters.add(t);
            t.start();
        }
    }

    /** Background thread: connect to the lounge, retrying with backoff until it works or we stop. */
    private void startLounge(final String theme, final int gen) {
        final boolean music = "m".equals(theme);
        // The lounge shows our name to phones: wait briefly for KS to tell us the real one.
        for (int i = 0; i < 50 && !deviceKnown && !stopping; i++) {
            try { Thread.sleep(200); } catch (InterruptedException e) { return; }
        }
        long backoff = 2000;
        while (!stopping && gen == generation.get()) {
            final LoungeSession l = new LoungeSession(loungeHttp, settingsStore, new LoungeSession.Listener() {
                public void onMessage(LoungeMessage m) {
                    log((music ? "Music app: " : "Video app: ") + m.name + (m.name.contains("Subtitles") ? " " + m.args : ""));
                    post(() -> {
                        boolean was = controller.active();
                        // While one app's cast is on screen, the other app only gets in with a new cast.
                        if (was && !theme.equals(activeTheme) && !"setPlaylist".equals(m.name)) return;
                        if ("setPlaylist".equals(m.name)) {
                            if (was && !theme.equals(activeTheme)) {
                                // The other app took the screen: tell its phone nothing plays here now.
                                LoungeSession old = lounges.get(activeTheme);
                                if (old != null) {
                                    old.send("nowPlaying", new HashMap<String, Object>());
                                    Map<String, Object> nav = new HashMap<>();
                                    nav.put("hasPrevious", false);
                                    nav.put("hasNext", false);
                                    old.send("onHasPreviousNextChanged", nav);
                                }
                            }
                            activeTheme = theme;
                        }
                        replyTheme = theme;
                        controller.onLoungeMessage(m, music);
                        if (!was && controller.active()) status(music ? "Casting music" : "Casting");
                    });
                }
                public void onConnectionLost() { log("Lost the sender service, reconnecting"); }
                public void onConnected() { log("Sender service reconnected"); }
            }, theme);
            try {
                l.start(name, Collections.<String, String>emptyMap());
                synchronized (lounges) {
                    if (stopping || gen != generation.get()) { l.stop(); return; }
                    lounges.put(theme, l);
                    loungeNames.put(theme, l.name());
                }
                String code = pendingPairingCodes.remove(theme);
                if (code != null) l.pair(code);
                return;
            } catch (IOException | RuntimeException e) {
                l.stop();
                log("Sender service connection failed, retrying: " + e.getMessage());
                try { Thread.sleep(backoff); } catch (InterruptedException i) { return; }
                backoff = Math.min(backoff * 2, 60_000);
            }
        }
    }

    private final LoungeSession.Store settingsStore = new LoungeSession.Store() {
        @Override public String get(String key) { return str(settings.get(key)); }
        @Override public void put(String key, String value) {
            settings.put(key, value);
            PluginHost h = host;
            if (h != null && !stopping) h.saveSettings(new HashMap<>(settings));
        }
    };

    private void refreshDevice() {
        Object info = call("getDeviceInfo", Collections.<String, Object>emptyMap());
        if (info instanceof Map) {
            Map<?, ?> d = (Map<?, ?>) info;
            String before = ip;
            ip = str(d.get("ip")); // empty: use Android's own Wi-Fi address
            // A new address means Wi-Fi reconnected (a static IP, a new lease): rejoin discovery.
            if (!before.isEmpty() && !before.equals(ip) && ssdp != null) restartDiscovery();
            String n = str(settings.get("name")).trim();
            name = !n.isEmpty() ? n : !str(d.get("name")).isEmpty() ? str(d.get("name")) : "Kiosk Satellite";
            deviceKnown = true;
        }
    }

    /** On casthelper-main. */
    private void startDiscovery() {
        try {
            Ssdp s = new Ssdp(this::ipAddress, httpPort, uuid);
            s.start();
            ssdp = s;
        } catch (IOException | RuntimeException e) {
            log("Discovery didn't start: " + e.getMessage());
        }
    }

    /** On casthelper-main: a fresh socket, so the group membership is current. */
    private void restartDiscovery() {
        if (stopping) return;
        Ssdp old = ssdp;
        ssdp = null;
        if (old != null) old.stop();
        startDiscovery();
        discoveryRestarts++;
        log("Discovery restarted after a network change");
    }

    /** The address phones reached us on, else the Wi-Fi address KS reports. */
    private String currentIp(String hostHeader) {
        if (hostHeader != null && !hostHeader.isEmpty()) {
            int colon = hostHeader.lastIndexOf(':');
            return colon > 0 ? hostHeader.substring(0, colon) : hostHeader;
        }
        return ipAddress();
    }

    /**
     * SDK 1 gives plugins no Context, and SSDP needs a multicast lock on Android Wi-Fi. A 1x1
     * overlay that touches nothing hands us one, then goes away.
     */
    private void takeMulticastLock() {
        final PluginHost h = host;
        try {
            h.showOverlay(CONTEXT_KEY, OverlaySpec.at(OverlaySpec.TOP_LEFT).size(1, 1).touchable(false), new OverlayFactory() {
                @Override public View create(Context context, KsTheme theme) {
                    try {
                        final android.media.AudioManager audio = (android.media.AudioManager)
                            context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
                        if (audio != null && directVolume == null) {
                            directVolume = percent -> {
                                int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                                audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(percent * max / 100f), 0);
                            };
                        }
                    } catch (RuntimeException e) {
                        log("No direct volume: " + e.getMessage());
                    }
                    try {
                        if (multicastLock == null && !stopping) {
                            WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                            WifiManager.MulticastLock lock = wifi.createMulticastLock("casting-helper");
                            lock.setReferenceCounted(false);
                            lock.acquire();
                            multicastLock = lock;
                        }
                    } catch (RuntimeException e) {
                        log("No multicast lock: " + e.getMessage());
                    }
                    View v = new View(context);
                    v.post(() -> { try { h.hideOverlay(CONTEXT_KEY); } catch (RuntimeException ignored) {} });
                    return v;
                }
            });
        } catch (RuntimeException | LinkageError e) {
            log("No multicast lock: " + e.getMessage());
        }
    }

    private void releaseMulticastLock() {
        Object l = multicastLock;
        multicastLock = null;
        if (l != null) {
            try { ((WifiManager.MulticastLock) l).release(); } catch (RuntimeException ignored) {}
        }
    }

    /** A host command that answers nothing: true when KS ran it. Waits up to 1 s. */
    private boolean command(String command, Map<String, Object> args) {
        PluginHost h = host;
        if (h == null) return false;
        final CountDownLatch done = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean ok = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            h.executeCommand(command, args, (good, data, error) -> {
                ok.set(good);
                done.countDown();
            });
            return done.await(1, TimeUnit.SECONDS) && ok.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** A host command, waited for up to 1 s. Never call it on a host callback thread. */
    private Object call(String command, Map<String, Object> args) {
        PluginHost h = host;
        if (h == null || stopping && !"setVolume".equals(command)) return null;
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Object> result = new AtomicReference<>();
        try {
            h.executeCommand(command, args, (ok, data, error) -> {
                if (ok) result.set(data);
                done.countDown();
            });
            done.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log(command + " failed: " + e.getMessage());
        }
        return result.get();
    }

    /** Kiosk Satellite, as the controller needs it. */
    private final class HostKsControl implements KsControl {
        @Override public void screenOn() { call("screenOn", Collections.<String, Object>emptyMap()); }
        @Override public void stopScreensaver() { call("stopScreensaver", Collections.<String, Object>emptyMap()); }
        @Override public void postponeScreensaver() { call("postponeScreensaver", Collections.<String, Object>emptyMap()); }
        @Override public int getVolume() {
            return (int) Math.round(num(call("getVolume", Collections.<String, Object>emptyMap()), 50));
        }
        @Override public void setVolume(int percent) {
            boolean done = !stopping && command("setVolume", Collections.<String, Object>singletonMap("percent", Integer.toString(percent)));
            if (done) return;
            // Turned off mid-cast: KS no longer takes our calls, so set it through Android.
            java.util.function.IntConsumer d = directVolume;
            if (d != null) {
                try { d.accept(percent); } catch (RuntimeException e) { log("Volume not restored: " + e.getMessage()); }
            }
        }
        @Override public boolean musicPlaying() {
            Object s = call("getSendspinPlayer", Collections.<String, Object>emptyMap());
            return s instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) s).get("playing"));
        }
        @Override public void pauseMusic() {
            call("sendspinControl", Collections.<String, Object>singletonMap("command", "pause"));
            call("hideNowPlaying", Collections.<String, Object>emptyMap());
        }
        @Override public boolean cameraViewActive() {
            Object s = call("getCameraViewState", Collections.<String, Object>emptyMap());
            return s instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) s).get("active"));
        }
    }

    private void guard(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log("Error: " + e);
        }
    }

    private void status(String text) {
        PluginHost h = host;
        if (h == null || stopping) return;
        try { h.status(text, false); } catch (RuntimeException ignored) {}
    }

    private void log(String text) {
        PluginHost h = host;
        if (h == null) return;
        try { h.log(text); } catch (RuntimeException ignored) {}
    }

    private static String str(Object v) { return v == null ? "" : String.valueOf(v); }

    private static double num(Object v, double fallback) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return v == null ? fallback : Double.parseDouble(String.valueOf(v)); } catch (NumberFormatException e) { return fallback; }
    }
}
