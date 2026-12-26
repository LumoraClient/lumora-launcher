package dev.lumora.social.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.lumora.social.Js;
import dev.lumora.social.Rules;
import dev.lumora.social.model.Role;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything the server keeps except message texts (those live in {@code messages/*.jsonl}, see {@link Persistence}).
 * Players are stored by UUID; names come from the last verified login. Not thread-safe: {@link Hub} holds its lock.
 */
final class State {
    static final class User {
        final String uuid;
        String name;
        long firstSeen;
        long lastSeen;

        User(String uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }
    }

    static final class GroupRec {
        final String id;
        String name;
        String description;
        String icon;
        int color;
        String owner;
        long created;
        final LinkedHashMap<String, Role> roles = new LinkedHashMap<>();
        /** uuid -> member */
        final LinkedHashMap<String, MemberRec> members = new LinkedHashMap<>();

        GroupRec(String id) {
            this.id = id;
        }
    }

    /** Privacy and status settings of a player. */
    static final class Settings {
        /** who may send friend requests: everyone, friends_of_friends, nobody */
        String requestPolicy = "everyone";
        /** chosen status: online, busy, away, invisible */
        String presenceMode = "online";
        /** whether other Lumora players see the Lumora badge at this player's name */
        boolean showBadge = true;
        long updated;
    }

    static final class MemberRec {
        String role;
        final long joined;

        MemberRec(String role, long joined) {
            this.role = role;
            this.joined = joined;
        }
    }

    /** What is written together: the parts of an account, a group with its roles and members. */
    enum Part { USER, RELATIONS, READS, SETTINGS, GROUP }

    /** @param id uuid of the account or id of the group */
    record Key(Part part, String id) {
    }

    /**
     * What changed since the store took it last. Everything here that changes an entry notes it; whoever changes a
     * {@link User} or {@link GroupRec} directly calls {@link #touch}.
     */
    private Set<Key> changed = new HashSet<>();
    /** Counts the changes: tells whether a request made one and whether there is something to write. */
    long changes;

    void touch(Part part, String id) {
        changed.add(new Key(part, id));
        changes++;
    }

    void touch(GroupRec g) {
        touch(Part.GROUP, g.id);
    }

    /** The changes noted so far, which are the caller's to write now. */
    Set<Key> takeChanged() {
        Set<Key> c = changed;
        changed = new HashSet<>();
        return c;
    }

    final Map<String, User> users = new HashMap<>();
    /** uuid -> (friend uuid -> since); always stored in both directions */
    final Map<String, Map<String, Long>> friends = new HashMap<>();
    /** requester uuid -> (target uuid -> at) */
    final Map<String, Map<String, Long>> requests = new HashMap<>();
    final Map<String, GroupRec> groups = new LinkedHashMap<>();
    /** uuid -> (conv -> last read message id) */
    final Map<String, Map<String, Long>> reads = new HashMap<>();
    /** uuid -> muted conversations */
    final Map<String, Set<String>> muted = new HashMap<>();
    /** blocker uuid -> (blocked uuid -> at) */
    final Map<String, Map<String, Long>> blocks = new HashMap<>();
    /** uuid -> privacy and status settings (absent = defaults) */
    final Map<String, Settings> settings = new HashMap<>();
    long nextMessageId = 1;
    /**
     * uuid -> conversation and nonce of the messages sent last -> message id: a message sent again is recognised. The same
     * nonce in another conversation is another message.
     */
    final Map<String, LinkedHashMap<String, Long>> nonces = new HashMap<>();

    /** The message the player sent to this conversation with this nonce, or null. */
    Long byNonce(String uuid, String conv, String nonce) {
        LinkedHashMap<String, Long> m = nonces.get(uuid);
        return m == null ? null : m.get(conv + " " + nonce);
    }

    void forgetNonce(String uuid, String conv, String nonce) {
        LinkedHashMap<String, Long> m = nonces.get(uuid);
        if (m != null) {
            m.remove(conv + " " + nonce);
        }
    }

    /** Remembers the newest nonces of a player. */
    void nonce(String uuid, String conv, String nonce, long id) {
        LinkedHashMap<String, Long> m = nonces.computeIfAbsent(uuid, k -> new LinkedHashMap<>());
        m.put(conv + " " + nonce, id);
        if (m.size() > 200) {
            Iterator<String> it = m.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    /** conv -> newest messages, at most Rules.HISTORY_KEPT; only stored ones, see {@link ConversationService} */
    final Map<String, ArrayDeque<dev.lumora.social.model.ChatMessage>> messages = new HashMap<>();

    JsonObject json() {
        JsonObject o = new JsonObject();
        o.addProperty("format", 1);
        o.addProperty("nextMessageId", nextMessageId);
        JsonArray us = new JsonArray();
        for (User u : users.values()) {
            us.add(Js.obj().put("uuid", u.uuid).put("name", u.name).put("firstSeen", u.firstSeen).put("lastSeen", u.lastSeen).json());
        }
        o.add("users", us);
        o.add("friends", pairs(friends));
        o.add("requests", pairs(requests));
        JsonArray gs = new JsonArray();
        for (GroupRec g : groups.values()) {
            JsonArray roles = new JsonArray();
            for (Role r : g.roles.values()) {
                roles.add(r.json());
            }
            JsonArray members = new JsonArray();
            for (Map.Entry<String, MemberRec> m : g.members.entrySet()) {
                members.add(Js.obj().put("uuid", m.getKey()).put("role", m.getValue().role).put("joined", m.getValue().joined).json());
            }
            gs.add(Js.obj().put("id", g.id).put("name", g.name).put("description", g.description).put("icon", g.icon)
                    .put("color", g.color).put("owner", g.owner).put("created", g.created).put("roles", roles)
                    .put("members", members).json());
        }
        o.add("groups", gs);
        o.add("reads", pairs(reads));
        o.add("blocks", pairs(blocks));
        JsonObject st = new JsonObject();
        for (Map.Entry<String, Settings> e : settings.entrySet()) {
            st.add(e.getKey(), Js.obj().put("requestPolicy", e.getValue().requestPolicy).put("presenceMode", e.getValue().presenceMode)
                    .put("showBadge", e.getValue().showBadge).put("updated", e.getValue().updated).json());
        }
        o.add("settings", st);
        JsonObject mu = new JsonObject();
        for (Map.Entry<String, Set<String>> e : muted.entrySet()) {
            JsonArray a = new JsonArray();
            for (String c : e.getValue()) {
                a.add(Js.prim(c));
            }
            mu.add(e.getKey(), a);
        }
        o.add("muted", mu);
        return o;
    }

    // ------------------------------------------------------------------ changes

    void befriend(String a, String b, long at) {
        friends.computeIfAbsent(a, k -> new HashMap<>()).put(b, at);
        friends.computeIfAbsent(b, k -> new HashMap<>()).put(a, at);
        touch(Part.RELATIONS, a);
        touch(Part.RELATIONS, b);
    }

    /** False if they were no friends. */
    boolean unfriend(String a, String b) {
        boolean were = remove(friends, a, b);
        were |= remove(friends, b, a);
        if (were) {
            touch(Part.RELATIONS, a);
            touch(Part.RELATIONS, b);
        }
        return were;
    }

    void request(String from, String to, long at) {
        requests.computeIfAbsent(from, k -> new HashMap<>()).put(to, at);
        touch(Part.RELATIONS, from);
    }

    boolean dropRequest(String from, String to) {
        boolean was = remove(requests, from, to);
        if (was) {
            touch(Part.RELATIONS, from);
        }
        return was;
    }

    void block(String blocker, String blocked, long at) {
        blocks.computeIfAbsent(blocker, k -> new HashMap<>()).putIfAbsent(blocked, at);
        touch(Part.RELATIONS, blocker);
    }

    boolean unblock(String blocker, String blocked) {
        boolean was = remove(blocks, blocker, blocked);
        if (was) {
            touch(Part.RELATIONS, blocker);
        }
        return was;
    }

    private static boolean remove(Map<String, Map<String, Long>> m, String a, String b) {
        Map<String, Long> inner = m.get(a);
        return inner != null && inner.remove(b) != null;
    }

    void read(String uuid, String conv, long id) {
        reads.computeIfAbsent(uuid, k -> new HashMap<>()).put(conv, id);
        touch(Part.READS, uuid);
    }

    void mute(String uuid, String conv, boolean on) {
        Set<String> set = muted.computeIfAbsent(uuid, k -> new HashSet<>());
        if (on) {
            set.add(conv);
        } else {
            set.remove(conv);
        }
        touch(Part.READS, uuid);
    }

    /** Read position and mute of somebody who is not in the conversation any more. */
    void leave(String uuid, String conv) {
        boolean was = remove(reads, uuid, conv);
        Set<String> m = muted.get(uuid);
        was |= m != null && m.remove(conv);
        if (was) {
            touch(Part.READS, uuid);
        }
    }

    /** A conversation is gone with everything kept about it. */
    void forget(String conv) {
        messages.remove(conv);
        Set<String> with = new HashSet<>(reads.keySet());
        with.addAll(muted.keySet());
        for (String uuid : with) {
            leave(uuid, conv);
        }
    }

    /** An account is gone; nothing refers to it any more ({@link DeletionService}). */
    void remove(String uuid) {
        for (Map<String, ?> m : List.of(users, friends, requests, blocks, settings, reads, muted, nonces)) {
            m.remove(uuid);
        }
        for (Part p : Part.values()) {
            if (p != Part.GROUP) {
                touch(p, uuid);
            }
        }
    }

    // ------------------------------------------------------------------ settings

    Settings settingsOf(String uuid) {
        Settings s = settings.get(uuid);
        return s != null ? s : DEFAULT_SETTINGS;
    }

    /** The settings of a player to change, created with defaults the first time. */
    Settings editSettings(String uuid) {
        touch(Part.SETTINGS, uuid);
        return settings.computeIfAbsent(uuid, k -> new Settings());
    }

    private static final Settings DEFAULT_SETTINGS = new Settings();

    static final Set<String> REQUEST_POLICIES = Set.of("everyone", "friends_of_friends", "nobody");
    static final Set<String> PRESENCE_MODES = Set.of("online", "busy", "away", "invisible");

    /** A stored value this version does not know counts as the strictest one, never as the most open. */
    static String requestPolicy(String v) {
        return REQUEST_POLICIES.contains(v) ? v : "nobody";
    }

    static String presenceMode(String v) {
        return PRESENCE_MODES.contains(v) ? v : "invisible";
    }

    boolean blocked(String a, String b) {
        Map<String, Long> x = blocks.get(a);
        Map<String, Long> y = blocks.get(b);
        return (x != null && x.containsKey(b)) || (y != null && y.containsKey(a));
    }

    private static JsonObject pairs(Map<String, Map<String, Long>> m) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Map<String, Long>> e : m.entrySet()) {
            JsonObject inner = new JsonObject();
            for (Map.Entry<String, Long> x : e.getValue().entrySet()) {
                inner.addProperty(x.getKey(), x.getValue());
            }
            o.add(e.getKey(), inner);
        }
        return o;
    }

    private static void readPairs(JsonObject src, Map<String, Map<String, Long>> into) {
        if (src == null) {
            return;
        }
        for (Map.Entry<String, JsonElement> e : src.entrySet()) {
            if (!e.getValue().isJsonObject()) {
                continue;
            }
            Map<String, Long> inner = new HashMap<>();
            for (Map.Entry<String, JsonElement> x : e.getValue().getAsJsonObject().entrySet()) {
                if (x.getValue().isJsonPrimitive()) {
                    try {
                        inner.put(x.getKey(), x.getValue().getAsLong());
                    } catch (NumberFormatException ignored) {
                        // skip broken entry
                    }
                }
            }
            into.put(e.getKey(), inner);
        }
    }

    static State read(JsonObject o) {
        State s = new State();
        s.nextMessageId = Math.max(1, Js.num(o, "nextMessageId", 1));
        for (JsonObject u : Js.list(o, "users", x -> x)) {
            String uuid = Rules.uuid(Js.str(u, "uuid", null));
            String name = Js.str(u, "name", null);
            if (uuid != null && Rules.validName(name)) {
                User user = new User(uuid, name);
                user.firstSeen = Js.num(u, "firstSeen", 0);
                user.lastSeen = Js.num(u, "lastSeen", 0);
                s.users.put(uuid, user);
            }
        }
        readPairs(Js.obj(o, "friends"), s.friends);
        readPairs(Js.obj(o, "requests"), s.requests);
        readPairs(Js.obj(o, "reads"), s.reads);
        readPairs(Js.obj(o, "blocks"), s.blocks);
        JsonObject st = Js.obj(o, "settings");
        if (st != null) {
            for (Map.Entry<String, JsonElement> e : st.entrySet()) {
                if (e.getValue().isJsonObject() && Rules.uuid(e.getKey()) != null) {
                    JsonObject v = e.getValue().getAsJsonObject();
                    Settings x = new Settings();
                    x.requestPolicy = requestPolicy(Js.str(v, "requestPolicy", "everyone"));
                    x.presenceMode = presenceMode(Js.str(v, "presenceMode", "online"));
                    x.showBadge = Js.bool(v, "showBadge", true);
                    x.updated = Js.num(v, "updated", 0);
                    s.settings.put(e.getKey(), x);
                }
            }
        }
        for (JsonObject g : Js.list(o, "groups", x -> x)) {
            String id = Js.str(g, "id", null);
            String owner = Rules.uuid(Js.str(g, "owner", null));
            if (id == null || owner == null) {
                continue;
            }
            GroupRec rec = new GroupRec(id);
            rec.name = Rules.clean(Js.str(g, "name", "?"), Rules.GROUP_NAME_MAX, false);
            rec.description = Rules.clean(Js.str(g, "description", ""), Rules.GROUP_DESCRIPTION_MAX, true);
            rec.icon = Rules.icon(Js.str(g, "icon", "circle"));
            rec.color = Rules.color(Js.num(g, "color", 0));
            rec.owner = owner;
            rec.created = Js.num(g, "created", 0);
            for (Role r : Js.list(g, "roles", Role::read)) {
                rec.roles.put(r.id, r);
            }
            for (JsonObject m : Js.list(g, "members", x -> x)) {
                String uuid = Rules.uuid(Js.str(m, "uuid", null));
                if (uuid != null) {
                    rec.members.put(uuid, new MemberRec(Js.str(m, "role", Role.MEMBER), Js.num(m, "joined", 0)));
                }
            }
            if (!rec.members.isEmpty()) {
                s.groups.put(id, rec);
            }
        }
        JsonObject mu = Js.obj(o, "muted");
        if (mu != null) {
            for (Map.Entry<String, JsonElement> e : mu.entrySet()) {
                Set<String> set = new HashSet<>();
                if (e.getValue().isJsonArray()) {
                    for (JsonElement c : e.getValue().getAsJsonArray()) {
                        if (c.isJsonPrimitive()) {
                            set.add(c.getAsString());
                        }
                    }
                }
                s.muted.put(e.getKey(), set);
            }
        }
        return s;
    }
}
