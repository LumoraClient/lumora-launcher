package dev.lumora.social.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.lumora.social.Conv;
import dev.lumora.social.Js;
import dev.lumora.social.Rules;
import dev.lumora.social.model.Profile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Clients of version 0.4.6 keep working with this server: {@code client-0.4.6.json} holds what they send, word for word,
 * and every field they read. Whatever the server says is checked against that; what it does not list is new and those
 * clients skip it.
 */
@Timeout(120)
class Client046Test {
    private static final Map<String, Profile> PLAYERS = Map.of("max", SocialServerTest.MAX, "toby", SocialServerTest.TOBY,
            "sarah", SocialServerTest.SARAH);
    private static final Profile BANNED = new Profile("44444444444444444444444444444444", "Gesperrt");

    private static JsonObject spec;

    @TempDir
    Path data;
    private Main.Running server;
    private final Map<String, Peer> peers = new HashMap<>();
    /** What the steps remember: "$name" is the value, "${name}" its text inside another. */
    private final Map<String, JsonElement> values = new HashMap<>();
    private final Queue<String> problems = new ConcurrentLinkedQueue<>();
    private final Set<String> receivedOps = ConcurrentHashMap.newKeySet();

    /** A connection of a 0.4.6 client and everything it was told. */
    private record Peer(WireClient wire, List<JsonObject> told) {
    }

    @BeforeAll
    static void read() throws IOException {
        Log.quiet = true;
        try (InputStream in = Client046Test.class.getResourceAsStream("/client-0.4.6.json")) {
            spec = Js.object(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private void start(boolean dev) throws IOException {
        server = Main.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), data, null, dev);
    }

    @AfterEach
    void stop() {
        peers.values().forEach(p -> p.wire.close());
        if (server != null) {
            server.close();
        }
    }

    @Test
    void everyRequestIsAnsweredWithTheFieldsTheyRead() throws Exception {
        Files.writeString(data.resolve("ranks.json"), "{\"" + PLAYERS.get("max").uuid + "\": \"founder\"}");
        start(true);
        PLAYERS.forEach((name, p) -> values.put(name, new JsonPrimitive(p.uuid)));
        values.put("dm", new JsonPrimitive(Conv.dm(PLAYERS.get("max").uuid, PLAYERS.get("toby").uuid)));
        int n = 0;
        for (JsonObject step : Js.list(spec, "steps", s -> s)) {
            step("step " + ++n + " " + step, step);
        }

        Set<String> sent = new HashSet<>();
        for (JsonObject step : Js.list(spec, "steps", s -> s)) {
            sent.add(Js.str(Js.obj(step, "send"), "op", "login"));
        }
        for (JsonElement op : spec.getAsJsonArray("sends")) {
            assertTrue(sent.contains(op.getAsString()), "never sent: " + op);
        }
        Set<String> expected = new HashSet<>(Js.obj(spec, "received").keySet());
        // "rejected" has its own test; "self" only comes when the administrator changes a rank, see SocialServerTest
        expected.removeAll(Set.of("rejected", "self"));
        expected.removeAll(receivedOps);
        assertEquals(Set.of(), expected, "never received");
    }

    @Test
    void theLoginIdSuitsThemAndMojang() throws Exception {
        for (boolean dev : new boolean[]{true, false}) {
            start(dev);
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < 8; i++) {
                try (WireClient c = WireClient.open(server.port(), o -> { })) {
                    c.send(hello("game", PLAYERS.get("max")).toString());
                    JsonObject o = c.expect("challenge");
                    String id = Js.str(o, "serverId", "");
                    assertTrue(id.matches("[0-9a-f]{16,64}"), "clients 0.4.6 do not answer to " + id);
                    assertTrue(id.length() <= 40, "Mojang does not take " + id);
                    assertEquals(dev, Js.bool(o, "dev", !dev), "whether to join at Mojang");
                    ids.add(id);
                }
            }
            assertEquals(8, ids.size(), "never the same twice");
            server.close();
            server = null;
        }
    }

    @Test
    void aRejectedLoginHasAReasonToShow() throws Exception {
        Files.writeString(data.resolve("banned.json"), "{\"" + BANNED.uuid + "\": \"\"}");
        start(true);
        try (WireClient c = WireClient.open(server.port(), o -> { })) {
            c.send(hello("launcher", BANNED).toString());
            c.expect("challenge");
            c.send(Js.obj(spec, "login").toString());
            check("rejected", c.expect("rejected"), Js.obj(Js.obj(spec, "received"), "rejected"));
            c.awaitClosed();
        }
        assertEquals(List.of(), List.copyOf(problems));
    }

    // ------------------------------------------------------------------ the steps

    private JsonObject hello(String kind, Profile p) {
        Map<String, JsonElement> own = Map.of("uuid", new JsonPrimitive(p.uuid), "name", new JsonPrimitive(p.name));
        return fill(Js.obj(Js.obj(spec, "hello"), kind), own).getAsJsonObject();
    }

    private void step(String what, JsonObject step) throws IOException {
        Map<String, Integer> before = new HashMap<>();
        peers.forEach((name, p) -> before.put(name, p.told.size()));
        String as = Js.str(step, "as", "");
        JsonElement expected = step.get("answer");
        JsonObject answer = null;
        String kind = Js.str(step, "login", null);
        if (kind != null) {
            answer = login(Js.str(step, "peer", as), kind, PLAYERS.get(as));
        } else {
            JsonObject send = fill(step.get("send"), values).getAsJsonObject();
            WireClient wire = peers.get(as).wire;
            if (expected != null) {
                answer = wire.ok(send);
                String op = Js.str(send, "op", "");
                JsonObject read = Js.obj(Js.obj(spec, "answers"), op);
                if (read != null) {
                    check("answer to " + op, answer, read);
                }
            } else if (Js.bool(step, "refused", false)) {
                JsonObject r = wire.call(send);
                assertEquals("error", Js.str(r, "op", ""), what + ": " + r);
            } else {
                wire.send(send.toString()); // they wait for no answer, so there must be none either: not even an error
                wire.sync();
            }
        }
        if (expected != null) {
            assertTrue(matches(fill(expected, values), answer), what + "\nwas answered " + answer);
            save(step, answer);
        }
        for (JsonObject then : Js.list(step, "then", t -> t)) {
            String who = Js.str(then, "who", "");
            Peer peer = peers.get(who);
            String op = Js.str(then, "op", "");
            JsonElement is = fill(then.get("is"), values);
            JsonObject[] found = new JsonObject[1];
            SocialServerTest.await(() -> {
                for (int i = before.get(who); i < peer.told.size(); i++) {
                    JsonObject o = peer.told.get(i);
                    if (op.equals(Js.str(o, "op", "")) && matches(is, o)) {
                        found[0] = o;
                        return true;
                    }
                }
                return false;
            }, what + "\n" + who + " to be told " + then);
            save(then, found[0]);
        }
        assertEquals(List.of(), List.copyOf(problems), what);
        peers.forEach((name, p) -> assertFalse(p.wire.isClosed(),
                () -> name + " lost the connection at " + what + ": " + p.wire.awaitClosed()));
    }

    private JsonObject login(String peer, String kind, Profile p) throws IOException {
        List<JsonObject> told = new CopyOnWriteArrayList<>();
        WireClient wire = WireClient.open(server.port(), o -> {
            told.add(o);
            told(peer, o);
        });
        peers.put(peer, new Peer(wire, told));
        wire.send(hello(kind, p).toString());
        wire.expect("challenge");
        wire.send(Js.obj(spec, "login").toString());
        return wire.expect("welcome");
    }

    /** Checks a message as the client would read it. Messages it does not know it skips. */
    private void told(String peer, JsonObject o) {
        JsonElement op = o.get("op");
        if (op == null || !op.isJsonPrimitive() || !op.getAsJsonPrimitive().isString()) {
            problems.add(peer + " was told something without op: " + o);
            return;
        }
        JsonObject read = Js.obj(Js.obj(spec, "received"), op.getAsString());
        if (read != null) {
            receivedOps.add(op.getAsString());
            check(peer + " " + op.getAsString(), o, read);
        }
        if (op.getAsString().equals("error") && Js.num(o, "rid", -1) < 0) {
            problems.add(peer + " would show an error nobody asked for: " + o);
        }
    }

    private void save(JsonObject step, JsonObject from) {
        JsonObject save = Js.obj(step, "save");
        if (save == null) {
            return;
        }
        for (Map.Entry<String, JsonElement> e : save.entrySet()) {
            JsonElement v = from;
            for (String part : e.getValue().getAsString().split("\\.")) {
                v = v == null ? null : v.isJsonArray() ? v.getAsJsonArray().get(Integer.parseInt(part)) : v.getAsJsonObject().get(part);
            }
            assertTrue(v != null && v.isJsonPrimitive(), e.getValue() + " is missing in " + from);
            values.put(e.getKey(), v);
        }
    }

    private static JsonElement fill(JsonElement e, Map<String, JsonElement> values) {
        if (e.isJsonObject()) {
            JsonObject o = new JsonObject();
            e.getAsJsonObject().entrySet()
                    .forEach(x -> o.add(fill(new JsonPrimitive(x.getKey()), values).getAsString(), fill(x.getValue(), values)));
            return o;
        }
        if (e.isJsonArray()) {
            JsonArray a = new JsonArray();
            e.getAsJsonArray().forEach(x -> a.add(fill(x, values)));
            return a;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString() || !e.getAsString().contains("$")) {
            return e;
        }
        String s = e.getAsString();
        if (s.startsWith("$") && values.containsKey(s.substring(1))) {
            return values.get(s.substring(1));
        }
        for (Map.Entry<String, JsonElement> v : values.entrySet()) {
            s = s.replace("${" + v.getKey() + "}", v.getValue().getAsString());
        }
        assertFalse(s.contains("$"), "no value for " + s);
        return new JsonPrimitive(s);
    }

    /**
     * Whether {@code actual} holds at least what is expected: null means the field is missing, an array has these elements
     * among others, an empty one has to be empty.
     */
    private static boolean matches(JsonElement expected, JsonElement actual) {
        if (expected.isJsonNull() || actual == null || actual.isJsonNull()) {
            return expected.isJsonNull() && (actual == null || actual.isJsonNull());
        }
        if (expected.isJsonObject()) {
            return actual.isJsonObject() && expected.getAsJsonObject().entrySet().stream()
                    .allMatch(e -> matches(e.getValue(), actual.getAsJsonObject().get(e.getKey())));
        }
        if (expected.isJsonArray()) {
            if (!actual.isJsonArray() || expected.getAsJsonArray().isEmpty()) {
                return actual.isJsonArray() && actual.getAsJsonArray().isEmpty();
            }
            for (JsonElement e : expected.getAsJsonArray()) {
                boolean found = false;
                for (JsonElement a : actual.getAsJsonArray()) {
                    found |= matches(e, a);
                }
                if (!found) {
                    return false;
                }
            }
            return true;
        }
        if (!actual.isJsonPrimitive()) {
            return false;
        }
        JsonPrimitive e = expected.getAsJsonPrimitive();
        JsonPrimitive a = actual.getAsJsonPrimitive();
        return e.isNumber() && a.isNumber() ? e.getAsBigDecimal().compareTo(a.getAsBigDecimal()) == 0
                : e.isNumber() == a.isNumber() && e.isBoolean() == a.isBoolean() && e.getAsString().equals(a.getAsString());
    }

    // ------------------------------------------------------------------ the fields

    private void check(String where, JsonObject o, JsonObject fields) {
        for (Map.Entry<String, JsonElement> f : fields.entrySet()) {
            check(where + "." + f.getKey(), o.get(f.getKey()), f.getValue().getAsString());
        }
    }

    private void check(String where, JsonElement v, String type) {
        boolean missing = v == null || v instanceof JsonNull;
        if (type.startsWith("?")) {
            if (!missing) {
                check(where, v, type.substring(1));
            }
            return;
        }
        if (missing) {
            problems.add(where + " is missing");
            return;
        }
        String inner = type.substring(1, type.length() - 1);
        if (type.startsWith("[")) {
            if (!v.isJsonArray()) {
                problems.add(where + " is no list: " + v);
                return;
            }
            int i = 0;
            for (JsonElement e : v.getAsJsonArray()) {
                check(where + "." + i++, e, inner);
            }
        } else if (type.startsWith("{")) {
            if (!v.isJsonObject()) {
                problems.add(where + " is no object: " + v);
                return;
            }
            for (Map.Entry<String, JsonElement> e : v.getAsJsonObject().entrySet()) {
                check(where + " (key)", new JsonPrimitive(e.getKey()), "uuid");
                check(where + "." + e.getKey(), e.getValue(), inner);
            }
        } else if (Js.obj(Js.obj(spec, "types"), type) != null) {
            if (!v.isJsonObject()) {
                problems.add(where + " is no " + type + ": " + v);
                return;
            }
            check(where, v.getAsJsonObject(), Js.obj(Js.obj(spec, "types"), type));
        } else if (!v.isJsonPrimitive() || !simple(v.getAsJsonPrimitive(), type)) {
            problems.add(where + " is no " + type + ": " + v);
        }
    }

    /** The checks of 0.4.6: an entry that fails them is left out there. */
    private static boolean simple(JsonPrimitive v, String type) {
        String s = v.getAsString();
        return switch (type) {
            case "bool" -> v.isBoolean();
            case "number" -> v.isNumber();
            case "int" -> v.isNumber() && s.matches("-?[0-9]{1,18}"); // the launcher takes no 1.0 or 1e3
            case "text" -> v.isString();
            case "words" -> v.isString() && !Rules.clean(s, 200, false).isEmpty();
            case "uuid" -> v.isString() && s.matches("[0-9a-f]{32}");
            case "name" -> v.isString() && s.matches("[A-Za-z0-9_]{1,16}");
            case "serverId" -> v.isString() && s.matches("[0-9a-f]{16,40}");
            case "groupId" -> v.isString() && s.matches("[a-z0-9]{1,24}");
            case "roleId" -> v.isString() && s.matches("[a-z0-9]{1,16}");
            case "conv" -> v.isString() && s.matches("dm:[0-9a-f]{32}:[0-9a-f]{32}|g:[a-z0-9]{1,24}");
            case "state" -> v.isString() && Set.of("OFFLINE", "LAUNCHER", "MENU", "SINGLEPLAYER", "MULTIPLAYER").contains(s);
            default -> throw new IllegalArgumentException("unknown type " + type);
        };
    }
}
