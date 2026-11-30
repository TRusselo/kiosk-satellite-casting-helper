// SPDX-License-Identifier: MIT
package casthelper.player;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import java.util.ArrayList;
import java.util.List;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;
import casthelper.cast.Player;

/**
 * The player: one full-screen overlay with a WebView running the official embedded player and its
 * own controls. A ✕ in the top-left corner shows for a few seconds after a touch and stops the
 * cast. Links out of the player are refused. Callbacks arrive on the main thread or the
 * WebView's JS thread; the plugin moves them to its own thread.
 */
public final class WebPlayer implements Player {
    public interface Callbacks {
        void onPlayerState(int state, double time, double duration);
        void onPlayerError(int code);
        void onPlayerIndex(int index);
        void onUserClose();
        void onWindowVisible(boolean visible);
        void onCaptionsShown(String languageCode);
    }

    public static final String KEY = "player";
    private static final long CLOSE_MS = 4000;

    private final PluginHost host;
    private final Callbacks cb;
    private final Object lock = new Object();
    private final List<String> pending = new ArrayList<>();
    private WebView web;          // guarded by lock
    private boolean pageReady;    // guarded by lock

    private final int maxHeight;  // the player's largest height in pixels, 0 for full screen

    public WebPlayer(PluginHost host, Callbacks cb, int maxHeight) { this.host = host; this.cb = cb; this.maxHeight = maxHeight; }

    /**
     * The player remembers a quality picked in its own menu (in its web storage, which outlives the
     * plugin) and that choice beats the size cap. Forget it, so the cap holds. Both origins: the
     * embed's storage may be kept under the player's site or under the page that embeds it.
     */
    private static void forgetChosenQuality() {
        try {
            android.webkit.WebStorage ws = android.webkit.WebStorage.getInstance();
            ws.deleteOrigin(PlayerPage.PLAYER_ORIGIN);
            ws.deleteOrigin(PlayerPage.BASE_URL.substring(0, PlayerPage.BASE_URL.length() - 1));
        } catch (RuntimeException ignored) {
            // the cap still applies to the player's automatic choice
        }
    }

    @Override public void open() {
        synchronized (lock) { pending.clear(); pageReady = false; }
        OverlaySpec spec = OverlaySpec.fullScreen().closeOnBack(true);
        try { spec = spec.layer(OverlaySpec.LAYER_DASHBOARD); } catch (LinkageError older) { /* default layer */ }
        host.showOverlay(KEY, spec, new OverlayFactory() {
            @Override public View create(Context context, KsTheme theme) { return build(context, theme); }
            @Override public void onDestroy(View view) {
                synchronized (lock) {
                    if (web != null) {
                        try { web.destroy(); } catch (RuntimeException ignored) {}
                        web = null;
                    }
                    pageReady = false;
                }
            }
        });
    }

    @Override public void loadQueue(List<String> videoIds, int index, double startSeconds) {
        for (String id : videoIds) {
            if (!PlayerPage.validVideoId(id)) { cb.onPlayerError(2); return; }
        }
        run(PlayerPage.call("ytLoadList", videoIds, index, startSeconds));
    }

    @Override public void playAt(int index) { run(PlayerPage.call("ytPlayAt", index)); }
    @Override public void play() { run(PlayerPage.call("ytPlay")); }
    @Override public void pause() { run(PlayerPage.call("ytPause")); }
    @Override public void seek(double seconds) { run(PlayerPage.call("ytSeek", seconds)); }
    @Override public void setCaptions(String languageCode) {
        run(PlayerPage.call("ytCaptions", languageCode == null ? "" : languageCode));
    }

    @Override public void close() {
        synchronized (lock) { pending.clear(); }
        host.hideOverlay(KEY);
    }

    private void run(final String js) {
        final WebView w;
        synchronized (lock) {
            if (!pageReady || web == null) { pending.add(js); return; }
            w = web;
        }
        w.post(() -> {
            try { w.evaluateJavascript(js, null); } catch (RuntimeException ignored) {}
        });
    }

    private View build(Context context, KsTheme theme) {
        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(0xff000000);

        WebView w = new WebView(context) {
            @Override protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(visibility);
                try { cb.onWindowVisible(visibility == View.VISIBLE); } catch (RuntimeException ignored) {}
            }
        };
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // target=_blank links ask for a new window, which onCreateWindow refuses.
        s.setSupportMultipleWindows(true);
        w.setBackgroundColor(0xff000000);
        w.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return request.isForMainFrame() && blocked(request.getUrl().toString());
            }
            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return blocked(url); }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean userGesture, android.os.Message resultMsg) {
                return false; // the player's logo and "watch on the site" links go nowhere
            }
        });
        w.addJavascriptInterface(new Bridge(), "CastBridge");
        root.addView(w, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // The exit button: top-left, shown for a few seconds after any touch, like the player's controls.
        final ImageView close = new ImageView(context);
        try {
            Drawable d = theme.icon("mdi:close", "onSurface");
            if (d != null) close.setImageDrawable(d);
        } catch (RuntimeException | LinkageError ignored) {
            // older KS without icons: the button is blank but works
        }
        try { close.setBackground(theme.card()); } catch (RuntimeException | LinkageError e) { close.setBackgroundColor(0xcc202020); }
        int pad = theme.px(12);
        close.setPadding(pad, pad, pad, pad);
        close.setContentDescription("Stop casting");
        close.setVisibility(View.GONE);
        final Runnable hide = () -> close.setVisibility(View.GONE);
        close.setOnClickListener(v -> {
            try { cb.onUserClose(); } catch (RuntimeException ignored) {}
        });
        w.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                close.setVisibility(View.VISIBLE);
                close.removeCallbacks(hide);
                close.postDelayed(hide, CLOSE_MS);
            }
            return false; // the touch still reaches the player
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(theme.px(48), theme.px(48), Gravity.TOP | Gravity.START);
        lp.topMargin = theme.px(16);
        lp.leftMargin = theme.px(16);
        root.addView(close, lp);

        synchronized (lock) { web = w; pageReady = false; }
        if (maxHeight > 0) forgetChosenQuality();
        w.loadDataWithBaseURL(PlayerPage.BASE_URL, PlayerPage.html(maxHeight), "text/html", "UTF-8", null);
        return root;
    }

    /** Only the player page itself may load in the main frame. */
    static boolean blocked(String url) {
        return url == null || !url.startsWith(PlayerPage.BASE_URL);
    }

    /** Called from the page on the WebView's JS thread. */
    private final class Bridge {
        @JavascriptInterface public void ready() {
            final List<String> queued;
            final WebView w;
            synchronized (lock) {
                pageReady = true;
                queued = new ArrayList<>(pending);
                pending.clear();
                w = web;
            }
            if (w == null) return;
            w.post(() -> {
                for (String js : queued) {
                    try { w.evaluateJavascript(js, null); } catch (RuntimeException ignored) {}
                }
            });
        }

        @JavascriptInterface public void state(int state, double time, double duration) {
            try { cb.onPlayerState(state, time, duration); } catch (RuntimeException ignored) {}
        }

        @JavascriptInterface public void index(int i) {
            try { cb.onPlayerIndex(i); } catch (RuntimeException ignored) {}
        }

        @JavascriptInterface public void error(int code) {
            try { cb.onPlayerError(code); } catch (RuntimeException ignored) {}
        }

        @JavascriptInterface public void log(String message) {
            try { host.log("player: " + message); } catch (RuntimeException ignored) {}
        }

        @JavascriptInterface public void captions(String languageCode) {
            try { cb.onCaptionsShown(languageCode == null ? "" : languageCode); } catch (RuntimeException ignored) {}
        }
    }
}
