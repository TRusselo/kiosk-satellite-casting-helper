package casthelper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import casthelper.lounge.ChunkParser;
import casthelper.lounge.LoungeMessage;

public final class ChunkParserTest {
    public static void main(String[] args) throws Exception {
        String fixture = new String(Files.readAllBytes(Paths.get("tests/casthelper/fixtures/bind-initial.txt")), StandardCharsets.UTF_8);

        List<LoungeMessage> all = new ChunkParser().feed(fixture);
        assert all.size() == 5 : all.size();
        assert "c".equals(all.get(0).name) && "SID0000000000001".equals(all.get(0).args.get("sid")) : all.get(0).args;
        assert "S".equals(all.get(1).name) && "GSESSION000000000000000000001".equals(all.get(1).args.get("gsessionid"));
        assert "loungeStatus".equals(all.get(2).name) && all.get(2).args.containsKey("devices");
        assert "getNowPlaying".equals(all.get(3).name) && all.get(3).args.isEmpty();
        for (int k = 0; k < all.size(); k++) assert all.get(k).id == k : all.get(k).id;

        // A chunk split across two reads comes out once, after the second.
        ChunkParser p = new ChunkParser();
        int cut = fixture.length() / 2;
        assert p.feed(fixture.substring(0, cut)).isEmpty();
        List<LoungeMessage> rest = p.feed(fixture.substring(cut));
        assert rest.size() == 5 : rest.size();

        // Two chunks in one read, and a later chunk with a JSON object payload.
        String body = "[[7,[\"setPlaylist\",{\"videoId\":\"dQw4w9WgXcQ\",\"currentTime\":\"5\",\"videoIds\":\"dQw4w9WgXcQ,aaaaaaaaaaa\"}]]\n]\n";
        String noop = "[[8,[\"noop\"]]\n]\n";
        List<LoungeMessage> two = new ChunkParser().feed(body.length() + "\n" + body + noop.length() + "\n" + noop);
        assert two.size() == 2 && "setPlaylist".equals(two.get(0).name) && two.get(0).id == 7;
        assert "dQw4w9WgXcQ".equals(two.get(0).args.get("videoId"));
        assert "noop".equals(two.get(1).name);
        // Garbage never throws (review: a negative length crashed the poll thread).
        ChunkParser g = new ChunkParser();
        assert g.feed("-5\nabcdef").isEmpty();
        assert g.feed("10\n[[null,[\"x\"]]]\n").isEmpty();
        assert g.feed("3\n[[[").isEmpty();
        System.out.println("ChunkParserTest ok");
    }
}
