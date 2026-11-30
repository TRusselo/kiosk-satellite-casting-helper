// SPDX-License-Identifier: MIT
package casthelper.player;

import java.util.regex.Pattern;
import casthelper.json.Json;

/** The page the overlay's WebView loads: the official embedded player and a small bridge. */
public final class PlayerPage {
    /** A made-up https origin. The embed wants one; .invalid can never resolve. */
    public static final String BASE_URL = "https://casting-helper.ks.invalid/";
    /** The embedded player's script. */
    public static final String PLAYER_ORIGIN = "https://www.youtube.com";
    public static final String PLAYER_API = PLAYER_ORIGIN + "/iframe_api";
    private static final Pattern VIDEO_ID = Pattern.compile("^[A-Za-z0-9_-]{11}$");

    private PlayerPage() {}

    public static boolean validVideoId(String id) {
        return id != null && VIDEO_ID.matcher(id).matches();
    }

    /** A JavaScript call with JSON-encoded arguments, safe to evaluate in the page. */
    public static String call(String fn, Object... args) {
        StringBuilder b = new StringBuilder(fn).append('(');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) b.append(',');
            b.append(Json.write(args[i]));
        }
        return b.append(')').toString();
    }

    /** Pixel height for a quality choice such as "480p"; 0 for Auto or anything unknown. */
    public static int maxHeight(String quality) {
        if (quality == null || !quality.matches("\\d{3,4}p")) return 0;
        return Integer.parseInt(quality.substring(0, quality.length() - 1));
    }

    public static String html() { return html(0); }

    /**
     * maxHeight: the most device pixels tall the player may be (0: full screen). The player picks
     * its stream to fit its own size, so a smaller player plays a lighter stream; it is then scaled
     * up to fill the screen.
     */
    public static String html(int maxHeight) {
        String origin = BASE_URL.substring(0, BASE_URL.length() - 1);
        return "<!doctype html><html><head><meta charset=utf-8>"
            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#p{width:100%;height:100%}</style>"
            + "</head><body><div id=p></div><script>"
            + "var pl=null,ready=false,last=-2,cc='',idx=-1;"
            + "var MAXH=" + Math.max(0, maxHeight) + ";"
            + "function fit(){var d=document.getElementById('p');if(!d)return;var w=innerWidth,h=innerHeight,r=window.devicePixelRatio||1;"
            + "var s=MAXH>0?Math.min(1,MAXH/(Math.min(w,h)*r)):1;"
            + "d.style.width=(w*s)+'px';d.style.height=(h*s)+'px';d.style.transformOrigin='0 0';"
            + "d.style.transform=s<1?'scale('+(1/s)+')':'';}"
            + "window.addEventListener('resize',fit);"
            // The embed has used both module names; try both, and log what it reports.
            + "var MODS=['captions','cc'];"
            + "function ccLoad(){MODS.forEach(function(m){try{pl.loadModule(m);}catch(e){}});}"
            + "function ccTrack(t){MODS.forEach(function(m){try{pl.setOption(m,'track',t);}catch(e){}});}"
            + "function ccList(){for(var i=0;i<MODS.length;i++){try{var l=pl.getOption(MODS[i],'tracklist');if(l&&l.length)return l;}catch(e){}}return [];}"
            + "function pickCc(tries){var l=ccList();"
            + "if(l.length){cc=l[0].languageCode;ccTrack({languageCode:cc});"
            + "CastBridge.log('captions: tracks '+l.map(function(t){return t.languageCode;}).join(','));CastBridge.captions(cc);}"
            + "else if(tries>0){setTimeout(function(){pickCc(tries-1);},300);}"
            // No list: ask for the display's language, as the full player does.
            + "else{var lang=(navigator.language||'en').slice(0,2);var o=[];try{o=pl.getOptions();}catch(e){}"
            + "CastBridge.log('captions: no track list, modules '+JSON.stringify(o)+', trying '+lang);"
            + "cc=lang;ccTrack({languageCode:lang});CastBridge.captions(lang);}}"
            + "function applyCc(){try{if(cc=='auto'){ccLoad();pickCc(10);}"
            + "else if(cc){ccLoad();ccTrack({languageCode:cc});}"
            + "else{ccTrack({});MODS.forEach(function(m){try{pl.unloadModule(m);}catch(e){}});}}"
            + "catch(e){CastBridge.log('captions: '+e);}}"
            + "function rep(){try{var s=pl.getPlayerState();CastBridge.state(s,pl.getCurrentTime()||0,pl.getDuration()||0);last=s;}catch(e){}}"
            + "function onYouTubeIframeAPIReady(){pl=new YT.Player('p',{width:'100%',height:'100%',"
            + "playerVars:{autoplay:1,playsinline:1,controls:1,cc_load_policy:0,rel:0,fs:0,iv_load_policy:3,modestbranding:1,origin:'" + origin + "'},"
            + "events:{onReady:function(){ready=true;CastBridge.ready();},"
            + "onStateChange:function(e){if(e.data==1)applyCc();"
            + "try{var i=pl.getPlaylistIndex();if(i>=0&&i!=idx){idx=i;CastBridge.index(i);}}catch(x){}"
            + "CastBridge.state(e.data,pl.getCurrentTime()||0,pl.getDuration()||0);},"
            + "onError:function(e){CastBridge.error(e.data);}}});fit();}"
            + "setInterval(function(){if(ready&&pl.getPlayerState()==1)rep();},1000);"
            + "function ytLoadList(ids,index,start){idx=index;pl.loadPlaylist({playlist:ids,index:index,startSeconds:start});}"
            + "function ytPlayAt(i){try{if(pl.getPlaylistIndex()!=i){idx=i;pl.playVideoAt(i);}}catch(e){}}"
            + "function ytPlay(){pl.playVideo();}"
            + "function ytPause(){pl.pauseVideo();}"
            + "function ytSeek(s){pl.seekTo(s,true);}"
            + "function ytCaptions(code){cc=code||'';applyCc();}"
            + "</script><script src='" + PLAYER_API + "'></script></body></html>";
    }
}
