package casthelper;

import java.util.List;
import java.util.Map;
import casthelper.json.Json;

public final class JsonTest {
    public static void main(String[] args) {
        String src = "{\"a\":[1,2.5,\"x\\\"y\",true,null],\"b\":{}}";
        Object v = Json.parse(src);
        Map<?, ?> m = (Map<?, ?>) v;
        List<?> a = (List<?>) m.get("a");
        assert a.get(0).equals(1L) : a.get(0);
        assert a.get(1).equals(2.5) : a.get(1);
        assert a.get(2).equals("x\"y");
        assert a.get(3).equals(Boolean.TRUE);
        assert a.get(4) == null;
        assert ((Map<?, ?>) m.get("b")).isEmpty();
        assert Json.write(v).equals(src) : Json.write(v);
        assert Json.parse("\"\\u00e9\"").equals("\u00e9");
        try { Json.parse("[1,"); assert false : "no throw"; } catch (IllegalArgumentException expected) {}
        assert Json.write("</script>").equals("\"<\\/script>\"") : Json.write("</script>");
        System.out.println("JsonTest ok");
    }
}
