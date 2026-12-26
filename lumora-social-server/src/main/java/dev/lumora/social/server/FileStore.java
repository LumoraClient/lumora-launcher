package dev.lumora.social.server;

import com.google.gson.JsonObject;
import dev.lumora.social.Conv;
import dev.lumora.social.Js;
import dev.lumora.social.Rules;
import dev.lumora.social.model.ChatMessage;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Files of a server instance in the data directory:
 * <ul>
 *   <li>{@code state.json}: players, friendships, requests, groups, read positions (written atomically),</li>
 *   <li>{@code messages/<conversation>.jsonl}: one message per line, appended; on start the newest
 *       {@link Rules#HISTORY_KEPT} are loaded and longer files are shortened.</li>
 *   <li>{@code accounts.json}: changed limits, punishments, deletions asked for and the names players had,</li>
 *   <li>{@code audit.jsonl}: the protocol of security-relevant actions,</li>
 *   <li>{@code ranks.json} and {@code banned.json}, optional and only read: Lumora ranks for tests,
 *       {@code {"<uuid>": "founder"}}, and accounts that are locked out.</li>
 * </ul>
 * Message texts are stored as plain text: whoever runs the server can read them (documented in SOCIAL.md).
 */
final class FileStore implements Persistence {
    private final Path dir;
    private final Path messagesDir;
    // the content of accounts.json; this and the files of messages are guarded by "this"
    private final Map<String, Long> settings = new HashMap<>();
    private final List<Sanction> sanctions = new ArrayList<>();
    private final Map<String, Deletion> deletions = new HashMap<>();
    private final Map<String, Map<String, Long>> names = new HashMap<>();
    private long nextSanction = 1;
    /** Accounts to delete with the next write. */
    private final Set<String> deleted = new HashSet<>();

    FileStore(Path dir) throws IOException {
        this.dir = dir;
        this.messagesDir = dir.resolve("messages");
        Files.createDirectories(messagesDir);
        readAccounts();
    }

    // ------------------------------------------------------------------ accounts.json

    private void readAccounts() throws IOException {
        Path f = dir.resolve("accounts.json");
        if (!Files.isRegularFile(f)) {
            return;
        }
        JsonObject o = Js.object(Files.readString(f, StandardCharsets.UTF_8));
        longs(Js.obj(o, "settings"), settings);
        nextSanction = Js.num(o, "nextSanction", 1);
        sanctions.addAll(Js.list(o, "sanctions", s -> new Sanction(Js.num(s, "id", 0), Js.str(s, "uuid", ""), Js.str(s, "kind", ""),
                Js.str(s, "reason", ""), Js.str(s, "by", null), Js.num(s, "issued", 0), Js.num(s, "expires", 0),
                Js.num(s, "lifted", 0), Js.str(s, "liftedBy", null))));
        for (JsonObject x : Js.list(o, "deletions", x -> x)) {
            deletions.put(Js.str(x, "uuid", ""), new Deletion(Js.num(x, "requested", 0), Js.num(x, "due", 0)));
        }
        JsonObject n = Js.obj(o, "names");
        if (n != null) {
            n.keySet().forEach(uuid -> longs(Js.obj(n, uuid), names.computeIfAbsent(uuid, k -> new LinkedHashMap<>())));
        }
    }

    private static void longs(JsonObject from, Map<String, Long> into) {
        if (from != null) {
            from.keySet().forEach(k -> into.put(k, Js.num(from, k, 0)));
        }
    }

    private static JsonObject longs(Map<String, Long> m) {
        Js.Obj o = Js.obj();
        m.forEach((k, v) -> o.put(k, v.longValue()));
        return o.json();
    }

    private void writeAccounts() throws IOException {
        Js.Obj n = Js.obj();
        names.forEach((uuid, m) -> n.put(uuid, longs(m)));
        writeAtomically(dir.resolve("accounts.json"), Js.obj().put("settings", longs(settings)).put("nextSanction", nextSanction)
                .put("sanctions", Js.array(sanctions, s -> Js.obj().put("id", s.id()).put("uuid", s.uuid()).put("kind", s.kind())
                        .put("reason", s.reason()).put("by", s.by()).put("issued", s.issued()).put("expires", s.expires())
                        .put("lifted", s.lifted()).put("liftedBy", s.liftedBy()).json()))
                .put("deletions", Js.array(List.copyOf(deletions.entrySet()), e -> Js.obj().put("uuid", e.getKey())
                        .put("requested", e.getValue().requested()).put("due", e.getValue().due()).json()))
                .put("names", n.json()).toString());
    }

    @Override
    public synchronized Accounts accounts() throws IOException {
        long now = System.currentTimeMillis();
        return new Accounts(values("ranks.json"), values("banned.json").keySet(), sanctions.stream().filter(s -> s.inForce(now)).toList(),
                Map.copyOf(deletions), Map.copyOf(settings));
    }

    @Override
    public synchronized void saveSetting(String key, Long value, String by) throws IOException {
        if (value == null) {
            settings.remove(key);
        } else {
            settings.put(key, value);
        }
        writeAccounts();
    }

    @Override
    public synchronized Sanction addSanction(Sanction s) throws IOException {
        Sanction added = new Sanction(nextSanction++, s.uuid(), s.kind(), s.reason(), s.by(), s.issued(), s.expires(), 0, null);
        sanctions.add(added);
        writeAccounts();
        return added;
    }

    @Override
    public synchronized boolean liftSanction(long id, String by, long at) throws IOException {
        for (int i = 0; i < sanctions.size(); i++) {
            Sanction s = sanctions.get(i);
            if (s.id() == id && s.inForce(at)) {
                sanctions.set(i, new Sanction(id, s.uuid(), s.kind(), s.reason(), s.by(), s.issued(), s.expires(), at, by));
                writeAccounts();
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized List<Sanction> sanctions(String uuid) {
        return sanctions.stream().filter(s -> s.uuid().equals(uuid)).sorted(Comparator.comparingLong(Sanction::id).reversed()).toList();
    }

    @Override
    public synchronized void addDeletion(String uuid, Deletion d) throws IOException {
        deletions.putIfAbsent(uuid, d);
        writeAccounts();
    }

    @Override
    public synchronized void removeDeletion(String uuid) throws IOException {
        deletions.remove(uuid);
        writeAccounts();
    }

    @Override
    public synchronized void deleteAccount(String uuid) {
        deleted.add(uuid);
    }

    /** Every step can be repeated, and the job goes last: a crash in between starts it again. */
    private void delete(Set<String> uuids) throws IOException {
        if (uuids.isEmpty()) {
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(messagesDir, "*.jsonl")) {
            for (Path p : ds) {
                String conv = fileToConv(p.getFileName().toString());
                if (conv != null && uuids.stream().anyMatch(u -> Conv.involves(conv, u))) {
                    Files.delete(p);
                } else {
                    filter(p, o -> !uuids.contains(Js.str(o, "sender", "")));
                }
            }
        }
        filter(dir.resolve("audit.jsonl"), o -> {
            for (String who : List.of("actor", "target")) {
                if (uuids.contains(Js.str(o, who, ""))) {
                    o.remove(who);
                    if (who.equals("actor") && Js.str(o, "action", "").equals("login")) {
                        o.remove("detail"); // can be the name
                    }
                }
            }
            return true;
        });
        long now = System.currentTimeMillis();
        sanctions.removeIf(s -> uuids.contains(s.uuid()) && (s.kind().equals("warning") || !s.inForce(now)));
        sanctions.replaceAll(s -> new Sanction(s.id(), s.uuid(), s.kind(), s.reason(), uuids.contains(s.by()) ? null : s.by(), s.issued(),
                s.expires(), s.lifted(), uuids.contains(s.liftedBy()) ? null : s.liftedBy()));
        names.keySet().removeAll(uuids);
        deletions.keySet().removeAll(uuids);
        writeAccounts();
    }

    /** Rewrites a file of JSON lines with those {@code keep} wants, as it leaves them. */
    private static void filter(Path f, Predicate<JsonObject> keep) throws IOException {
        if (!Files.isRegularFile(f)) {
            return;
        }
        StringBuilder b = new StringBuilder();
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            try {
                JsonObject o = Js.object(line);
                if (keep.test(o)) {
                    b.append(o).append('\n');
                }
            } catch (RuntimeException ignored) {
                // a torn last line after a crash
            }
        }
        writeAtomically(f, b.toString());
    }

    @Override
    public synchronized Stored stored(String uuid) throws IOException {
        List<ChatMessage> messages = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(messagesDir, "*.jsonl")) {
            for (Path p : ds) {
                each(p, o -> {
                    ChatMessage m = ChatMessage.read(o);
                    if (m != null && m.sender.equals(uuid)) {
                        messages.add(m);
                    }
                });
            }
        }
        messages.sort(Comparator.comparingLong(m -> m.id));
        List<Audit> audits = new ArrayList<>();
        each(dir.resolve("audit.jsonl"), o -> {
            if (uuid.equals(Js.str(o, "actor", null))) {
                audits.add(new Audit(Js.num(o, "at", 0), Js.str(o, "action", ""), Js.str(o, "target", null), Js.str(o, "detail", null)));
            }
        });
        return new Stored(new LinkedHashMap<>(names.getOrDefault(uuid, Map.of())), messages, audits);
    }

    private static void each(Path f, Consumer<JsonObject> then) throws IOException {
        if (Files.isRegularFile(f)) {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                try {
                    then.accept(Js.object(line));
                } catch (RuntimeException ignored) {
                    // a torn last line after a crash
                }
            }
        }
    }

    @Override
    public synchronized void audit(String actor, String action, String target, String detail) {
        try {
            append(dir.resolve("audit.jsonl"), Js.obj().put("at", System.currentTimeMillis()).put("actor", actor).put("action", action)
                    .put("target", target).put("detail", detail).toString());
        } catch (IOException e) {
            Log.warn("Writing the protocol failed: " + e);
        }
    }

    // ------------------------------------------------------------------ state.json, messages/

    /** A flat JSON object with text values; empty if there is no such file. */
    private Map<String, String> values(String name) throws IOException {
        Path f = dir.resolve(name);
        Map<String, String> m = new HashMap<>();
        if (Files.isRegularFile(f)) {
            try {
                Js.object(Files.readString(f, StandardCharsets.UTF_8)).entrySet().forEach(e -> m.put(e.getKey(), e.getValue().getAsString()));
            } catch (RuntimeException e) {
                throw new IOException(name + ": " + e.getMessage(), e);
            }
        }
        return m;
    }

    @Override
    public State load() throws IOException {
        Path f = dir.resolve("state.json");
        State s = Files.isRegularFile(f) ? State.read(Js.object(Files.readString(f, StandardCharsets.UTF_8))) : new State();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(messagesDir, "*.jsonl")) {
            for (Path p : ds) {
                String conv = fileToConv(p.getFileName().toString());
                if (conv == null) {
                    continue;
                }
                List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                ArrayDeque<ChatMessage> q = new ArrayDeque<>();
                for (String line : lines) {
                    try {
                        ChatMessage m = ChatMessage.read(Js.object(line));
                        if (m != null && m.conv.equals(conv)) {
                            q.addLast(m);
                            s.nextMessageId = Math.max(s.nextMessageId, m.id + 1);
                            if (q.size() > Rules.HISTORY_KEPT) {
                                q.removeFirst();
                            }
                        }
                    } catch (RuntimeException ignored) {
                        // a torn last line after a crash
                    }
                }
                if (!q.isEmpty()) {
                    s.messages.put(conv, q);
                }
                if (lines.size() > Rules.HISTORY_KEPT + Rules.HISTORY_KEPT / 2) {
                    rewrite(conv, q);
                }
            }
        }
        return s;
    }

    @Override
    public synchronized Write prepare(State s) {
        s.takeChanged(); // always written as a whole
        String json = s.json().toString();
        boolean renamed = false;
        for (State.User u : s.users.values()) {
            renamed |= names.computeIfAbsent(u.uuid, k -> new LinkedHashMap<>()).putIfAbsent(u.name, System.currentTimeMillis()) == null;
        }
        boolean writeNames = renamed;
        Set<String> gone = new HashSet<>(deleted);
        return () -> {
            synchronized (this) {
                writeAtomically(dir.resolve("state.json"), json);
                delete(gone);
                deleted.removeAll(gone);
                if (writeNames) {
                    writeAccounts();
                }
            }
            return Set.of();
        };
    }

    /** Messages are written at once. */
    @Override
    public Write prepareMessages(long nextMessageId) {
        return Set::of;
    }

    @Override
    public synchronized void append(ChatMessage m, String nonce) throws IOException {
        append(file(m.conv), m.json().toString());
    }

    private static void append(Path f, String line) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(f, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND, StandardOpenOption.WRITE)) {
            w.write(line);
            w.write('\n');
        }
    }

    @Override
    public synchronized void update(ChatMessage m, java.util.Collection<ChatMessage> conversation) throws IOException {
        rewrite(m.conv, new ArrayDeque<>(conversation));
    }

    @Override
    public synchronized void deleteConversation(String conv) throws IOException {
        Files.deleteIfExists(file(conv));
    }

    private void rewrite(String conv, ArrayDeque<ChatMessage> q) throws IOException {
        StringBuilder b = new StringBuilder();
        for (ChatMessage m : q) {
            b.append(m.json()).append('\n');
        }
        writeAtomically(file(conv), b.toString());
    }

    private Path file(String conv) {
        return messagesDir.resolve(conv.replace(':', '_') + ".jsonl");
    }

    private static String fileToConv(String name) {
        String base = name.substring(0, name.length() - ".jsonl".length());
        if (base.startsWith("dm_") && base.length() == 3 + 32 + 1 + 32) {
            return "dm:" + base.substring(3, 35) + ":" + base.substring(36);
        }
        if (base.startsWith("g_") && base.substring(2).matches("[a-z0-9]{1,24}")) {
            return "g:" + base.substring(2);
        }
        return null;
    }

    private static void writeAtomically(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
