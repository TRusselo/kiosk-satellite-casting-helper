package casthelper;

import casthelper.player.PlayerPage;

public final class PlayerPageTest {
    public static void main(String[] args) {
        assert PlayerPage.validVideoId("dQw4w9WgXcQ");
        assert PlayerPage.validVideoId("a-b_c-d_e-f");
        assert !PlayerPage.validVideoId("dQw4w9WgXc");
        assert !PlayerPage.validVideoId("dQw4w9WgXcQ'");
        assert !PlayerPage.validVideoId("a\"b<c>d/efg");
        assert !PlayerPage.validVideoId(null);
        assert PlayerPage.call("ytLoad", "dQw4w9WgXcQ", 5.0).equals("ytLoad(\"dQw4w9WgXcQ\",5.0)") : PlayerPage.call("ytLoad", "dQw4w9WgXcQ", 5.0);
        assert PlayerPage.call("ytPause").equals("ytPause()");
        assert PlayerPage.call("ytLoad", "x\"</script>", 0.0).equals("ytLoad(\"x\\\"<\\/script>\",0.0)") : PlayerPage.call("ytLoad", "x\"</script>", 0.0);
        String html = PlayerPage.html();
        assert html.contains("origin:'https://casting-helper.ks.invalid'") : "origin missing";
        assert html.contains("https://www.youtube.com/iframe_api");
        assert html.contains("CastBridge.state(") && html.contains("CastBridge.error(");
        assert html.contains("function ytLoadList(") && html.contains("function ytPlay(") && html.contains("function ytPause(") && html.contains("function ytSeek(");
        assert html.contains("cc_load_policy:0") && html.contains("function ytCaptions(") : "captions control missing";
        assert PlayerPage.call("ytCaptions", "").equals("ytCaptions(\"\")");
        assert html.contains("CastBridge.captions(") && html.contains("tracklist") : "page can't pick or report a caption track";
        assert html.contains("'cc'") : "only one caption module name tried";
        assert html.contains("navigator.language") : "no fallback language when the player lists no tracks";
        assert html.contains("CastBridge.log(") : "the page can't report what the player says";
        assert html.contains("controls:1") && !html.contains("controls:0") : "the player's controls should be on";
        assert html.contains("function ytLoadList(") && html.contains("loadPlaylist(") : "no playlist loading";
        assert html.contains("function ytPlayAt(") && html.contains("playVideoAt(") && html.contains("getPlaylistIndex()") : "no playAt";
        assert html.contains("CastBridge.index(") : "player index not reported";
        assert PlayerPage.call("ytLoadList", java.util.Arrays.asList("dQw4w9WgXcQ", "aaaaaaaaaaa"), 1, 0.0).equals("ytLoadList([\"dQw4w9WgXcQ\",\"aaaaaaaaaaa\"],1,0.0)");
        assert PlayerPage.BASE_URL.equals("https://casting-helper.ks.invalid/");
        System.out.println("PlayerPageTest ok");
    }
}
