// SPDX-License-Identifier: MIT
package casthelper.lounge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import casthelper.json.Json;

/**
 * Splits the lounge's long-poll text into messages. The text is a run of chunks, each
 * "<length>\n" then that many characters of a JSON array of [id, [name, payload...]].
 */
public final class ChunkParser {
    private final StringBuilder buf = new StringBuilder();

    public List<LoungeMessage> feed(String text) {
        buf.append(text);
        List<LoungeMessage> out = new ArrayList<>();
        while (true) {
            int nl = buf.indexOf("\n");
            if (nl < 0) break;
            String head = buf.substring(0, nl).trim();
            if (head.isEmpty()) { buf.delete(0, nl + 1); continue; }
            int length;
            try {
                length = Integer.parseInt(head);
            } catch (NumberFormatException e) {
                // Lost our place: drop up to the next line and look for a length again.
                buf.delete(0, nl + 1);
                continue;
            }
            if (length < 0) { buf.delete(0, nl + 1); continue; } // nonsense: skip the line
            if (buf.length() < nl + 1 + length) break;
            String body = buf.substring(nl + 1, nl + 1 + length);
            buf.delete(0, nl + 1 + length);
            try {
                parseChunk(body, out);
            } catch (RuntimeException | StackOverflowError bad) {
                // skip a chunk we can't read
            }
        }
        return out;
    }

    private static void parseChunk(String body, List<LoungeMessage> out) {
        Object v = Json.parse(body);
        if (!(v instanceof List)) return;
        for (Object item : (List<?>) v) {
            if (!(item instanceof List) || ((List<?>) item).size() < 2) continue;
            List<?> pair = (List<?>) item;
            if (!(pair.get(0) instanceof Number)) continue;
            long id = ((Number) pair.get(0)).longValue();
            if (!(pair.get(1) instanceof List)) continue;
            List<?> msg = (List<?>) pair.get(1);
            if (msg.isEmpty() || !(msg.get(0) instanceof String)) continue;
            String name = (String) msg.get(0);
            out.add(new LoungeMessage(id, name, args(name, msg.subList(1, msg.size()))));
        }
    }

    private static Map<String, Object> args(String name, List<?> payload) {
        Map<String, Object> a = new LinkedHashMap<>();
        if (payload.isEmpty()) return a;
        Object first = payload.get(0);
        if ("c".equals(name)) { a.put("sid", first); return a; }
        if ("S".equals(name)) { a.put("gsessionid", first); return a; }
        if (payload.size() == 1 && first instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) first).entrySet()) a.put(String.valueOf(e.getKey()), e.getValue());
            return a;
        }
        a.put("value", payload.size() == 1 ? first : Collections.unmodifiableList(new ArrayList<Object>(payload)));
        return a;
    }
}
