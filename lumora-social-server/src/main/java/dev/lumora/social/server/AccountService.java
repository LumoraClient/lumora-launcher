package dev.lumora.social.server;

import com.google.gson.JsonObject;
import dev.lumora.social.Js;
import dev.lumora.social.model.Presence;
import dev.lumora.social.model.Profile;
import dev.lumora.social.model.Rank;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Accounts: names, settings, ranks and bans. */
final class AccountService {
    private final Hub hub;
    private final State state;
    /** Accounts locked out by the administrator; read from the store by {@link #refresh}. */
    private Set<String> banned = Set.of();
    /** uuid -> Lumora rank, only those above a normal user; read from the store by {@link #refresh}. */
    private Map<String, Rank> ranks = Map.of();
    private boolean refreshFailed;
    /** Invisible players who came with a new name; told to friends once they are visible. */
    private final Set<String> hiddenRenames = new HashSet<>();

    AccountService(Hub hub) {
        this.hub = hub;
        this.state = hub.state;
        hub.on("settings.set", LimitService.Limit.RATE_SETTINGS, this::set);
    }

    /**
     * Reads ranks and bans from the store, tells everybody who sees a changed rank and ends the connections of banned
     * accounts. A failure keeps what is known. Must not throw: the timer would never call it again.
     */
    void refresh() {
        Map<String, Rank> next = new HashMap<>();
        Set<String> nextBanned;
        try {
            Persistence.Accounts accounts = hub.store.accounts();
            nextBanned = Set.copyOf(accounts.banned());
            for (Map.Entry<String, String> e : accounts.ranks().entrySet()) {
                Rank r = Rank.of(e.getValue());
                if (r.shown()) {
                    next.put(e.getKey(), r);
                }
            }
            refreshFailed = false;
        } catch (IOException | RuntimeException e) {
            if (!refreshFailed) {
                Log.warn("Reading ranks and bans failed: " + e);
            }
            refreshFailed = true;
            return;
        }
        synchronized (hub) {
            banned = nextBanned;
            for (String u : nextBanned) {
                for (Hub.Client c : hub.sessions(u)) {
                    c.reject(false, "account.banned");
                }
            }
            Map<String, Rank> before = ranks;
            ranks = next;
            Set<String> changed = new HashSet<>(before.keySet());
            changed.addAll(next.keySet());
            changed.removeIf(u -> before.get(u) == next.get(u));
            for (String u : changed) {
                rankChanged(u);
            }
        }
    }

    private void rankChanged(String uuid) {
        if (!state.users.containsKey(uuid)) {
            return;
        }
        hub.sendTo(uuid, Js.op("self").put("self", ranked(uuid).json()).toString());
        for (String f : hub.friends.of(uuid)) {
            hub.friends.sendFriends(f);
        }
        for (State.GroupRec g : hub.groups.of(uuid)) {
            hub.groups.send(g);
        }
        hub.cosmetics.badgeChanged(uuid);
    }

    boolean banned(String uuid) {
        return banned.contains(uuid);
    }

    // ------------------------------------------------------------------ names

    /** A verified login; whether the player has a new name since the last one. */
    boolean seen(Profile p) {
        long now = System.currentTimeMillis();
        State.User u = state.users.get(p.uuid);
        boolean renamed = false;
        if (u == null) {
            u = new State.User(p.uuid, p.name);
            u.firstSeen = now;
            state.users.put(p.uuid, u);
            hub.writeStateNext();
        } else if (!u.name.equals(p.name)) {
            u.name = p.name;
            renamed = true;
        }
        u.lastSeen = now;
        state.touch(State.Part.USER, p.uuid);
        return renamed;
    }

    /** A connection of the player ended. */
    void left(String uuid) {
        State.User u = state.users.get(uuid);
        if (u != null) {
            u.lastSeen = System.currentTimeMillis();
            state.touch(State.Part.USER, uuid);
        }
    }

    /** Tells everybody who sees the name; those of invisible players only once they are visible. */
    void renamed(String uuid) {
        if (hub.privacy.invisible(uuid)) {
            hiddenRenames.add(uuid);
            return;
        }
        for (String f : hub.friends.of(uuid)) {
            hub.friends.sendFriends(f);
        }
        for (State.GroupRec g : hub.groups.of(uuid)) {
            hub.groups.send(g);
        }
        for (String other : hub.friends.requestPeers(uuid)) {
            hub.friends.sendRequests(other);
        }
    }

    Profile profile(String uuid) {
        State.User u = state.users.get(uuid);
        return new Profile(uuid, u == null ? "?" : u.name);
    }

    /** The profile with the Lumora rank, for the player, friends and members of a shared group. */
    Profile ranked(String uuid) {
        Profile p = profile(uuid);
        return new Profile(p.uuid, p.name, ranks.getOrDefault(uuid, Rank.USER));
    }

    /** The rank as sent, null for a normal user. */
    String rankId(String uuid) {
        Rank r = ranks.get(uuid);
        return r == null ? null : r.id;
    }

    // ------------------------------------------------------------------ settings

    private Js.Obj set(Hub.Request r) {
        String me = r.me();
        JsonObject o = r.body();
        String policy = Js.str(o, "requestPolicy", null);
        String mode = Js.str(o, "presenceMode", null);
        if (o.has("requestPolicy") && (policy == null || !State.REQUEST_POLICIES.contains(policy))
                || o.has("presenceMode") && (mode == null || !State.PRESENCE_MODES.contains(mode))) {
            throw new Hub.Refusal("settings.invalid"); // never guess a setting that protects somebody
        }
        Presence before = hub.presence.shown(me);
        boolean hiddenBefore = hub.privacy.invisible(me);
        State.Settings s = state.editSettings(me);
        if (policy != null) {
            s.requestPolicy = policy;
        }
        if (mode != null) {
            s.presenceMode = mode;
        }
        boolean badgeBefore = s.showBadge;
        if (o.has("showBadge")) {
            s.showBadge = Js.bool(o, "showBadge", true);
        }
        s.updated = System.currentTimeMillis();
        hub.audit(me, "settings", null, "requests=" + s.requestPolicy + " status=" + s.presenceMode + " badge=" + s.showBadge);
        hub.presence.changed(me, before);
        if (hiddenBefore != hub.privacy.invisible(me)) {
            visibilityChanged(me);
        } else if (badgeBefore != s.showBadge && !hub.privacy.invisible(me)) {
            hub.cosmetics.badgeChanged(me);
        }
        sendSettings(me);
        return null;
    }

    /** The player became invisible (others see what they would see if the player went offline) or visible again. */
    private void visibilityChanged(String uuid) {
        hub.cosmetics.badgeChanged(uuid);
        hub.cosmetics.changed(uuid);
        if (hub.privacy.invisible(uuid)) {
            hub.parties.dropInvites(uuid);
            hub.parties.sendInvites(uuid);
            return;
        }
        if (hiddenRenames.remove(uuid)) {
            renamed(uuid);
        }
        hub.conversations.showReads(uuid);
    }

    JsonObject settingsJson(String uuid) {
        State.Settings s = state.settingsOf(uuid);
        return Js.obj().put("requestPolicy", s.requestPolicy).put("presenceMode", s.presenceMode).put("showBadge", s.showBadge).json();
    }

    void sendSettings(String uuid) {
        hub.sendTo(uuid, Js.op("settings").put("settings", settingsJson(uuid)).put("blocked", hub.friends.blockedJson(uuid)).toString());
    }
}
