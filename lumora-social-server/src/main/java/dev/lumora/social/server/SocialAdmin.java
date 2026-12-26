package dev.lumora.social.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.lumora.social.Conv;
import dev.lumora.social.Js;
import dev.lumora.social.Rules;
import dev.lumora.social.model.ChatMessage;
import dev.lumora.social.model.Role;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What the REST service asks of the social server. Changes are stored first and take effect after that, so a failure
 * means that nothing happened; {@link AccountService#admin} keeps them apart from each other and from reading the store.
 */
final class SocialAdmin implements SocialApi {
    private static final Set<String> KINDS = Set.of("warning", "mute", "ban");
    private static final int REASON_MAX = 500;

    private final Hub hub;
    private final State state;
    private final Object admin;

    SocialAdmin(Hub hub) {
        this.hub = hub;
        this.state = hub.state;
        this.admin = hub.accounts.admin;
    }

    // ------------------------------------------------------------------ the own account

    @Override
    public JsonObject me(String uuid) {
        synchronized (hub) {
            State.User u = state.users.get(uuid);
            if (u == null) {
                return null;
            }
            return Js.obj().put("uuid", uuid).put("name", u.name).put("rank", hub.accounts.rank(uuid).id).put("firstSeen", u.firstSeen)
                    .put("deletion", hub.deletions.json(uuid)).put("sanctions", inForce(uuid)).json();
        }
    }

    private JsonArray inForce(String uuid) {
        JsonArray a = Js.array(hub.accounts.inForce(uuid), s -> own(s).json());
        if (hub.accounts.lockedOut(uuid)) {
            a.add(Js.obj().put("kind", "ban").put("reason", "").put("issued", 0).put("expires", 0).json());
        }
        return a;
    }

    /** A punishment as the punished account sees it: without the moderator. */
    private static Js.Obj own(Persistence.Sanction s) {
        return Js.obj().put("kind", s.kind()).put("reason", s.reason()).put("issued", s.issued()).put("expires", s.expires());
    }

    @Override
    public JsonObject export(String uuid) throws IOException {
        if (me(uuid) == null) {
            return null;
        }
        hub.flush(); // what was just written is part of it
        Persistence.Stored stored = hub.store.stored(uuid);
        List<Persistence.Sanction> sanctions = hub.store.sanctions(uuid);
        Js.Obj o = Js.obj().put("format", 1).put("created", System.currentTimeMillis());
        synchronized (hub) {
            if (!state.users.containsKey(uuid)) {
                return null; // deleted meanwhile
            }
            exportAccount(o, uuid, stored);
            exportRelations(o, uuid);
            exportGroups(o, uuid);
            exportConversations(o, uuid, stored);
        }
        // off the lock: this can be a lot
        return o.put("messages", Js.array(stored.messages(), m -> Js.obj().put("id", m.id).put("conversation", m.conv)
                        .put("text", m.text).put("at", m.at).put("editedAt", m.editedAt).put("deleted", m.deleted).json()))
                .put("sanctions", Js.array(sanctions, s -> own(s).put("lifted", s.lifted()).json()))
                .put("log", Js.array(stored.audits(), SocialAdmin::audit)).json();
    }

    /** Whom a moderator punished says something about them and not about the moderator. */
    private static JsonObject audit(Persistence.Audit a) {
        Js.Obj o = Js.obj().put("at", a.at()).put("action", a.action());
        return (a.action().startsWith("sanction") ? o : o.put("target", a.target()).put("detail", a.detail())).json();
    }

    private void exportAccount(Js.Obj o, String uuid, Persistence.Stored stored) {
        State.User u = state.users.get(uuid);
        JsonArray names = new JsonArray();
        stored.names().forEach((name, since) -> names.add(Js.obj().put("name", name).put("since", since).json()));
        o.put("account", Js.obj().put("uuid", uuid).put("name", u.name).put("rank", hub.accounts.rank(uuid).id)
                .put("firstSeen", u.firstSeen).put("lastSeen", u.lastSeen).put("names", names)
                .put("deletion", hub.deletions.json(uuid)).json());
        o.put("settings", hub.accounts.settingsJson(uuid));
    }

    private void exportRelations(Js.Obj o, String uuid) {
        o.put("friends", people(state.friends.getOrDefault(uuid, Map.of())));
        o.put("requests", hub.friends.requestsJson(uuid));
        o.put("blocked", people(state.blocks.getOrDefault(uuid, Map.of())));
    }

    private JsonArray people(Map<String, Long> since) {
        JsonArray a = new JsonArray();
        since.forEach((u, at) -> a.add(Js.obj().put("uuid", u).put("name", hub.accounts.profile(u).name).put("since", at).json()));
        return a;
    }

    private void exportGroups(Js.Obj o, String uuid) {
        o.put("groups", Js.array(hub.groups.of(uuid), g -> {
            State.MemberRec m = g.members.get(uuid);
            Role r = g.roles.get(m.role);
            return Js.obj().put("id", g.id).put("name", g.name).put("role", r == null ? m.role : r.name)
                    .put("owner", uuid.equals(g.owner)).put("joined", m.joined).json();
        }));
    }

    /** The conversations of the account and those it wrote in: with whom or in which group, how far it read, if it is muted. */
    private void exportConversations(Js.Obj o, String uuid, Persistence.Stored stored) {
        Map<String, Long> reads = state.reads.getOrDefault(uuid, Map.of());
        Set<String> muted = state.muted.getOrDefault(uuid, Set.of());
        Set<String> convs = new TreeSet<>(reads.keySet());
        convs.addAll(muted);
        stored.messages().forEach(m -> convs.add(m.conv));
        o.put("conversations", Js.array(new ArrayList<>(convs), conv -> {
            Js.Obj c = Js.obj().put("id", conv).put("read", reads.getOrDefault(conv, 0L)).put("muted", muted.contains(conv));
            String other = Conv.isDm(conv) ? Conv.other(conv, uuid) : null;
            if (other != null) {
                c.put("with", hub.accounts.profile(other).json());
            }
            State.GroupRec g = Conv.isGroup(conv) ? state.groups.get(Conv.groupId(conv)) : null;
            // a group may have a new name since the account left it, which is not its business
            return (g != null && g.members.containsKey(uuid) ? c.put("group", g.name) : c).json();
        }));
    }

    @Override
    public long requestDeletion(String uuid) throws IOException {
        hub.flush(); // the job refers to the stored account
        synchronized (admin) {
            Persistence.Deletion d;
            synchronized (hub) {
                if (!state.users.containsKey(uuid)) {
                    throw new Hub.Refusal("player.unknown");
                }
                d = hub.deletions.of(uuid);
            }
            if (d != null) {
                return d.due();
            }
            long now = System.currentTimeMillis();
            d = new Persistence.Deletion(now, now + DeletionService.graceMs);
            hub.store.addDeletion(uuid, d);
            synchronized (hub) {
                hub.deletions.add(uuid, d);
                hub.audit(uuid, "deletion_requested", null, null);
            }
            return d.due();
        }
    }

    @Override
    public boolean cancelDeletion(String uuid) throws IOException {
        synchronized (admin) {
            Persistence.Deletion d;
            synchronized (hub) {
                d = hub.deletions.remove(uuid); // first, or it could start while the store is asked
            }
            if (d == null) {
                return false;
            }
            try {
                hub.store.removeDeletion(uuid);
            } catch (IOException | RuntimeException e) {
                synchronized (hub) {
                    hub.deletions.add(uuid, d);
                }
                throw e;
            }
            synchronized (hub) {
                hub.accounts.send(uuid);
                hub.audit(uuid, "deletion_cancelled", null, null);
            }
            return true;
        }
    }

    // ------------------------------------------------------------------ punishments

    @Override
    public JsonObject sanctions(String uuid) throws IOException {
        return Js.obj().put("sanctions", Js.array(hub.store.sanctions(uuid), SocialAdmin::entry)).json();
    }

    private static JsonObject entry(Persistence.Sanction s) {
        return Js.obj().put("id", s.id()).put("kind", s.kind()).put("reason", s.reason()).put("by", orNull(s.by()))
                .put("issued", s.issued()).put("expires", s.expires())
                .put("lifted", s.lifted() == 0 ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(s.lifted()))
                .put("liftedBy", orNull(s.liftedBy())).json();
    }

    private static JsonElement orNull(String s) {
        return s == null ? JsonNull.INSTANCE : Js.prim(s);
    }

    @Override
    public JsonObject sanction(String by, String uuid, String kind, String reason, long expires) throws IOException {
        String why = Rules.clean(reason, REASON_MAX, false);
        long now = System.currentTimeMillis();
        if (!KINDS.contains(kind) || why.isEmpty() || expires != 0 && expires <= now) {
            throw new Hub.Refusal("sanction.invalid");
        }
        synchronized (admin) {
            hub.accounts.load(); // a rank may just have been taken away
            synchronized (hub) {
                if (!state.users.containsKey(uuid)) {
                    throw new Hub.Refusal("player.unknown");
                }
                checkRank(by, uuid);
            }
            Persistence.Sanction s = hub.store.addSanction(new Persistence.Sanction(0, uuid, kind, why, by, now, expires, 0, null));
            synchronized (hub) {
                hub.accounts.punish(s);
                // the reason stays with the punishment and goes with it
                hub.audit(by, "sanction", uuid, kind + (expires == 0 ? "" : " until " + expires));
            }
            return entry(s);
        }
    }

    @Override
    public boolean lift(String by, long id) throws IOException {
        synchronized (admin) {
            hub.accounts.load();
            Persistence.Sanction s;
            synchronized (hub) {
                s = hub.accounts.inForce(id);
                if (s == null) {
                    return false;
                }
                checkRank(by, s.uuid());
            }
            if (!hub.store.liftSanction(id, by, System.currentTimeMillis())) {
                return false; // ended just now
            }
            synchronized (hub) {
                hub.accounts.lifted(s);
                hub.audit(by, "sanction_lifted", s.uuid(), s.kind());
            }
            return true;
        }
    }

    /** Only against accounts of a lower rank, and never for or against oneself. */
    private void checkRank(String by, String target) {
        if (hub.accounts.banned(by)) {
            throw new Hub.Refusal("not_allowed");
        }
        if (by.equals(target)) {
            throw new Hub.Refusal("sanction.self");
        }
        if (hub.accounts.rank(by).compareTo(hub.accounts.rank(target)) <= 0) {
            throw new Hub.Refusal("sanction.rank");
        }
    }

    // ------------------------------------------------------------------ limits

    @Override
    public JsonObject settings() {
        synchronized (hub) {
            return hub.limits.json();
        }
    }

    @Override
    public void changeSetting(String by, String key, long value) throws IOException {
        LimitService.Limit l = LimitService.check(key, value);
        synchronized (admin) {
            synchronized (hub) {
                if (hub.accounts.banned(by)) {
                    throw new Hub.Refusal("not_allowed");
                }
            }
            hub.store.saveSetting(key, value == l.standard() ? null : value, by);
            synchronized (hub) {
                hub.limits.set(l, value);
                hub.audit(by, "limit", null, key + "=" + value);
            }
        }
    }
}
