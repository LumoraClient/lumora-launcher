package dev.lumora.social.server;

import com.google.gson.JsonObject;
import dev.lumora.social.Conv;
import dev.lumora.social.Js;
import dev.lumora.social.model.Profile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server is killed again and again while players write messages, change groups and make and end friendships. What it
 * confirmed has to be there afterwards; a message sent again with its nonce exists once; no message id stands for two
 * messages. Every player keeps to the limits (12 messages in 10 seconds, 60 group changes a minute).
 */
class CrashTest {
    private static final int PLAYERS = 8;
    private static final int KILLS = 6;
    private static final int MESSAGES = 10;
    /** No further kill after this time, so that a slow machine is done in about a minute as well. */
    private static final long ENOUGH_MS = 35_000;
    private static final String DATABASE = "lumora_crash";

    @TempDir
    Path data;

    private final Queue<String> problems = new ConcurrentLinkedQueue<>();
    private final AtomicInteger confirmations = new AtomicInteger();
    /** Every stored message anybody was shown, in both directions. */
    private final Map<Long, String> textOfId = new ConcurrentHashMap<>();
    private final Map<String, Long> idOfText = new ConcurrentHashMap<>();
    private final Map<String, String> keyOfGroup = new ConcurrentHashMap<>();
    private final List<Player> players = new ArrayList<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private TestPostgres postgres;
    private String url;
    private ServerProcess server;
    private int starts;

    private record Message(String nonce, String text) {
    }

    /**
     * What a thing may look like after a crash: as of the last confirmed change, or of one sent after it. The changes of
     * one thing are sent one after the other on one connection or each after the confirmation of the one before.
     */
    private final class Steps {
        private final String what;
        private final List<String> states = new ArrayList<>();
        private int confirmed;

        Steps(String what, String now) {
            this.what = what;
            states.add(now);
        }

        synchronized int next(String state) {
            states.add(state);
            return states.size() - 1;
        }

        synchronized void confirmed(int step) {
            confirmed = Math.max(confirmed, step);
        }

        synchronized String now() {
            return states.get(states.size() - 1);
        }

        synchronized void found(String actual) {
            List<String> possible = states.subList(confirmed, states.size());
            if (!possible.contains(actual)) {
                problems.add(what + " is \"" + actual + "\" after start " + starts + ", possible were " + possible);
            }
            states.clear();
            states.add(actual);
            confirmed = 0;
        }
    }

    private final class Player {
        final int n;
        final Profile self;
        /** An account only this player makes friends with and leaves again. */
        final Profile buddy;
        final Steps friendship;
        /** Groups that are made and deleted, by name: "there" or "gone". */
        final Map<String, Steps> others = new ConcurrentHashMap<>();
        final BlockingQueue<JsonObject> pages = new LinkedBlockingQueue<>();
        /** Not confirmed yet; sent again with the same nonce. */
        final Map<String, Message> open = new ConcurrentHashMap<>();
        final Set<String> confirmed = ConcurrentHashMap.newKeySet();
        Steps group;
        String groupId;
        Map<String, String> otherIds = Map.of();
        WireClient wire;
        WireClient buddyWire;
        int written;
        int version;

        Player(int n) {
            this.n = n;
            self = new Profile(String.format("%032x", 0xc0000 + n), "Crash" + n);
            buddy = new Profile(String.format("%032x", 0xb0000 + n), "Buddy" + n);
            friendship = new Steps("friendship of " + self + " and " + buddy, "none");
        }

        Player next() {
            return players.get((n + 1) % PLAYERS);
        }

        String conv() {
            return Conv.dm(self.uuid, next().self.uuid);
        }

        /** Logs in and compares what the server still knows with what it confirmed. */
        void connect(int port) throws IOException {
            wire = WireClient.open(port, this::told);
            JsonObject welcome = wire.login(self, "game");
            buddyWire = WireClient.login(port, buddy, o -> { });
            if (groupId == null) {
                return; // the first start
            }
            friendship.found(friendshipIn(welcome));
            Map<String, String> found = new HashMap<>();
            String mine = "missing";
            for (JsonObject g : Js.list(welcome, "groups", x -> x)) {
                String id = Js.str(g, "id", "");
                String name = Js.str(g, "name", "");
                if (!self.uuid.equals(Js.str(g, "owner", ""))) {
                    continue;
                }
                if (id.equals(groupId)) {
                    boolean shared = Js.list(g, "members", x -> x).stream()
                            .anyMatch(m -> next().self.uuid.equals(Js.str(Js.obj(m, "profile"), "uuid", "")));
                    mine = name + (shared ? " shared" : " alone");
                } else if (found.put(name, id) != null) {
                    problems.add("two groups " + name);
                } else {
                    group(id, name);
                }
            }
            group.found(mine);
            others.forEach((name, steps) -> steps.found(found.containsKey(name) ? "there" : "gone"));
            for (String name : found.keySet()) {
                if (!others.containsKey(name)) {
                    problems.add("a group nobody made: " + name);
                }
            }
            otherIds = found;
            readHistory();
        }

        private String friendshipIn(JsonObject welcome) {
            for (JsonObject f : Js.list(welcome, "friends", x -> x)) {
                if (buddy.uuid.equals(Js.str(Js.obj(f, "profile"), "uuid", ""))) {
                    return "friends";
                }
            }
            for (JsonObject r : Js.list(welcome, "requests", x -> x)) {
                if (buddy.uuid.equals(Js.str(Js.obj(r, "profile"), "uuid", ""))) {
                    return "asked";
                }
            }
            return "none";
        }

        private void readHistory() throws IOException {
            Set<String> texts = new HashSet<>();
            long before = 0;
            boolean complete = false;
            while (!complete) {
                pages.clear();
                wire.ok(Js.op("msg.history").put("conv", conv()).put("before", before).put("limit", 100));
                JsonObject page = pages.poll(); // told before the ok
                if (page == null) {
                    throw new IOException("no history");
                }
                List<JsonObject> messages = Js.list(page, "messages", x -> x);
                for (JsonObject m : messages) {
                    saw(m);
                    if (!texts.add(Js.str(m, "text", ""))) {
                        problems.add("twice in the conversation: " + m);
                    }
                }
                complete = Js.bool(page, "complete", true);
                before = messages.isEmpty() ? 0 : Js.num(messages.get(0), "id", 0);
            }
            for (String text : confirmed) {
                if (!texts.contains(text)) {
                    problems.add("confirmed and lost by start " + starts + ": " + text);
                }
            }
        }

        private void told(JsonObject o) {
            String op = Js.str(o, "op", "");
            if (op.equals("msg")) {
                saw(Js.obj(o, "message"));
            } else if (op.equals("history")) {
                pages.add(o);
            }
        }

        /** Counts a confirmation at once, on the reading thread; a refusal is a mistake, the end of the server is not. */
        private CompletableFuture<Void> confirm(CompletableFuture<JsonObject> f, String what, Consumer<JsonObject> then) {
            return f.thenAccept(r -> {
                if (Js.str(r, "op", "").equals("ok")) {
                    then.accept(r);
                    confirmations.incrementAndGet();
                } else {
                    problems.add(what + " of " + self + " refused: " + r);
                }
            }).exceptionally(e -> null);
        }

        private void sendMessages(Random random) {
            List<Message> now = new ArrayList<>(open.values());
            while (now.size() < MESSAGES) {
                String text = "m-" + n + "-" + ++written;
                Message m = new Message("n" + n + "-" + written, text);
                open.put(m.nonce, m);
                now.add(m);
            }
            List<CompletableFuture<Void>> answers = new ArrayList<>();
            for (Message m : now) {
                answers.add(send(m));
                LockSupport.parkNanos(random.nextInt(8_000_000));
            }
            finish(answers);
        }

        private CompletableFuture<Void> send(Message m) {
            Js.Obj send = Js.op("msg.send").put("conv", conv()).put("text", m.text).put("nonce", m.nonce);
            return confirm(wire.request(send.json()), "message", r -> {
                if (!idOfText.containsKey(m.text)) {
                    problems.add("confirmed without the message: " + m);
                }
                confirmed.add(m.text);
                open.remove(m.nonce);
            });
        }

        private void changeGroups(Random random, int round) {
            List<CompletableFuture<Void>> answers = new ArrayList<>();
            String made = "Other " + n + "-" + round;
            Steps other = new Steps("group " + made, "gone");
            others.put(made, other);
            int there = other.next("there");
            answers.add(confirm(wire.request(groupFields("group.create", made)), "group.create", r -> {
                group(Js.str(r, "id", ""), made);
                other.confirmed(there);
            }));
            for (Map.Entry<String, String> old : otherIds.entrySet()) {
                Steps steps = others.get(old.getKey());
                if (steps != null) {
                    int gone = steps.next("gone");
                    answers.add(confirm(wire.request(Js.op("group.delete").put("id", old.getValue()).json()), "group.delete",
                            r -> steps.confirmed(gone)));
                }
            }
            for (int i = 0; i < 3; i++) {
                boolean shared = group.now().endsWith(" shared");
                String name = "Group " + n + " v" + ++version;
                int renamed = group.next(name + (shared ? " shared" : " alone"));
                JsonObject update = groupFields("group.update", name);
                update.addProperty("id", groupId);
                answers.add(confirm(wire.request(update), "group.update", r -> group.confirmed(renamed)));
                LockSupport.parkNanos(random.nextInt(8_000_000));
                int member = group.next(name + (shared ? " alone" : " shared"));
                answers.add(confirm(wire.request(Js.op(shared ? "group.kick" : "group.add").put("id", groupId)
                        .put("uuid", next().self.uuid).json()), "group member", r -> group.confirmed(member)));
                LockSupport.parkNanos(random.nextInt(8_000_000));
            }
            finish(answers);
        }

        /** One round: asked, accepted, ended; each on its own confirmation, because two connections take part. */
        private void changeFriendship() {
            for (int i = 0; i < 3; i++) {
                String from = friendship.now();
                String to = from.equals("none") ? "asked" : from.equals("asked") ? "friends" : "none";
                int step = friendship.next(to);
                CompletableFuture<JsonObject> f = switch (from) {
                    case "none" -> wire.request(Js.op("friend.request").put("name", buddy.name).json());
                    case "asked" -> buddyWire.request(Js.op("friend.accept").put("uuid", self.uuid).json());
                    default -> wire.request(Js.op("friend.remove").put("uuid", buddy.uuid).json());
                };
                boolean[] done = new boolean[1];
                finish(List.of(confirm(f, "friendship to " + to, r -> {
                    friendship.confirmed(step);
                    done[0] = true;
                })));
                if (!done[0]) {
                    return;
                }
            }
        }

        void close() {
            if (wire != null) {
                wire.close();
            }
            if (buddyWire != null) {
                buddyWire.close();
            }
        }
    }

    private static JsonObject groupFields(String op, String name) {
        return Js.op(op).put("name", name).put("description", "").put("icon", "flag").put("color", 0x8B5CF6).json();
    }

    private void saw(JsonObject message) {
        long id = Js.num(message, "id", -1);
        String text = Js.str(message, "text", "");
        String other = textOfId.putIfAbsent(id, text);
        if (other != null && !other.equals(text)) {
            problems.add("id " + id + " was given to " + other + " and to " + text);
        }
        Long before = idOfText.putIfAbsent(text, id);
        if (before != null && before != id) {
            problems.add(text + " exists twice: " + before + " and " + id);
        }
    }

    private void group(String id, String key) {
        String other = keyOfGroup.putIfAbsent(id, key);
        if (other != null && !other.equals(key)) {
            problems.add("group id " + id + " was given to " + other + " and to " + key);
        }
    }

    private void finish(List<CompletableFuture<Void>> answers) {
        try {
            CompletableFuture.allOf(answers.toArray(CompletableFuture[]::new)).get(WireClient.ANSWER_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            problems.add("requests without an answer: " + e);
        }
    }

    private interface Work {
        void run(Player p) throws Exception;
    }

    private void each(Work work) throws Exception {
        List<Future<?>> all = new ArrayList<>();
        for (Player p : players) {
            all.add(threads.submit(() -> {
                work.run(p);
                return null;
            }));
        }
        for (Future<?> f : all) {
            f.get(60, TimeUnit.SECONDS);
        }
    }

    private void startServer() throws Exception {
        // the database may still be finishing what the killed server had sent
        SocialServerTest.await(() -> !postgres.inUse(DATABASE), "the end of the old connections");
        starts++;
        server = new ServerProcess(data.resolve("start" + starts), url);
        int port = server.port();
        each(p -> p.connect(port));
    }

    private void killServer() throws Exception {
        server.kill();
        problems.addAll(server.trouble);
        players.forEach(Player::close);
    }

    @Test
    @Timeout(180)
    void whatWasConfirmedSurvivesEveryCrash() throws Exception {
        long seed = Long.getLong("lumora.seed", System.nanoTime());
        System.out.println("CrashTest: seed " + seed + " (-Dlumora.seed=...)");
        Random random = new Random(seed);
        for (int i = 0; i < PLAYERS; i++) {
            players.add(new Player(i));
        }
        try {
            postgres = new TestPostgres();
            url = postgres.create(DATABASE);
            startServer();
            prepare();
            long begin = System.currentTimeMillis();
            int kills = 0;
            while (kills < KILLS && (kills < 2 || System.currentTimeMillis() - begin < ENOUGH_MS)) {
                int round = ++kills;
                List<Future<?>> work = new ArrayList<>();
                int target = confirmations.get() + 1 + random.nextInt(PLAYERS * 15);
                for (Player p : players) {
                    Random messages = new Random(random.nextLong());
                    Random groups = new Random(random.nextLong());
                    work.add(threads.submit(() -> p.sendMessages(messages)));
                    work.add(threads.submit(() -> p.changeGroups(groups, round)));
                    work.add(threads.submit(p::changeFriendship));
                }
                while (confirmations.get() < target && !work.stream().allMatch(Future::isDone)) {
                    LockSupport.parkNanos(200_000);
                }
                LockSupport.parkNanos(random.nextInt(8_000_000));
                killServer();
                for (Future<?> f : work) {
                    f.get(60, TimeUnit.SECONDS);
                }
                startServer();
                assertEquals(List.of(), problems.stream().limit(20).toList(), "seed " + seed + ", kill " + kills);
            }

            // everything still open is sent again, and the server is killed right after the last confirmation
            int again = players.stream().mapToInt(p -> p.open.size()).sum();
            each(p -> finish(p.open.values().stream().map(p::send).toList()));
            killServer();
            startServer();
            int written = players.stream().mapToInt(p -> p.written).sum();
            assertEquals(List.of(), problems.stream().limit(20).toList(), "seed " + seed);
            assertEquals(written, players.stream().mapToInt(p -> p.confirmed.size()).sum(), "every message is confirmed, seed " + seed);
            try (Connection c = DriverManager.getConnection(url, TestPostgres.USER, null); Statement st = c.createStatement()) {
                assertEquals(written, SocialServerPgTest.count(st, "SELECT COUNT(*) FROM messages"), "stored once each");
                assertEquals(written, SocialServerPgTest.count(st, "SELECT COUNT(*) FROM (SELECT DISTINCT sender, nonce FROM messages) x"));
            }
            assertTrue(confirmations.get() > written, "groups and friendships changed as well");
            System.out.println("CrashTest: " + kills + " kills under load, " + confirmations.get() + " confirmations, " + written
                    + " messages, " + again + " still open at the end");
        } finally {
            cleanUp();
        }
    }

    /** Everybody is friends with the next one and has a group. */
    private void prepare() throws Exception {
        each(p -> p.wire.ok(Js.op("friend.request").put("name", p.next().self.name)));
        each(p -> p.next().wire.ok(Js.op("friend.accept").put("uuid", p.self.uuid)));
        each(p -> {
            String name = "Group " + p.n + " v0";
            p.groupId = Js.str(p.wire.ok(groupFields("group.create", name)), "id", "");
            group(p.groupId, "Group " + p.n);
            p.group = new Steps("group of " + p.self, name + " alone");
        });
    }

    private void cleanUp() throws IOException {
        players.forEach(Player::close);
        threads.shutdownNow();
        if (server != null) {
            server.close();
        }
        if (postgres != null) {
            postgres.close();
        }
    }
}
