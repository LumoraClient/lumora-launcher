package dev.lumora.social.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.lumora.social.Js;
import dev.lumora.social.Rules;
import dev.lumora.social.model.Presence;

/** What players do right now, and the status lines their addons share. Nothing of it is stored. */
final class PresenceService {
    private final Hub hub;

    PresenceService(Hub hub) {
        this.hub = hub;
        hub.on("presence", LimitService.Limit.RATE_PRESENCE, this::set);
        hub.on("status.set", LimitService.Limit.RATE_STATUS, this::setStatus);
        hub.on("status.get", LimitService.Limit.RATE_STATUS_QUERIES, this::statuses);
    }

    private Js.Obj set(Hub.Request r) {
        Presence before = shown(r.me());
        Presence p = Presence.read(Js.obj(r.body(), "presence"));
        r.client().presence = p.state == Presence.State.OFFLINE ? r.client().idle() : p;
        changed(r.me(), before);
        return Hub.ANSWERED;
    }

    /** Highest presence of all sessions of a player. */
    private Presence raw(String uuid) {
        Presence best = Presence.OFFLINE;
        for (Hub.Client c : hub.sessions(uuid)) {
            if (c.presence.state.rank() > best.state.rank()) {
                best = c.presence;
            }
        }
        return best;
    }

    /**
     * What others see of a player: the activity with the chosen status (busy, away), or OFFLINE while the player is
     * invisible. Invisibility is applied here on the server, so the real state never reaches anybody.
     */
    Presence shown(String uuid) {
        Presence raw = raw(uuid);
        if (!raw.online()) {
            return raw;
        }
        if (hub.privacy.invisible(uuid)) {
            return Presence.OFFLINE;
        }
        String mode = hub.state.settingsOf(uuid).presenceMode;
        return mode.equals("online") ? raw : raw.withMode(mode);
    }

    /** Tells the friends, if there is something new to see. */
    void changed(String uuid, Presence before) {
        Presence now = shown(uuid);
        if (now.equals(before)) {
            return;
        }
        String msg = Js.op("presence").put("uuid", uuid).put("presence", now.json()).toString();
        for (String f : hub.friends.of(uuid)) {
            hub.sendTo(f, msg);
        }
    }

    private static String keyArg(JsonObject o) {
        String k = Rules.statusKey(Js.str(o, "key", null));
        if (k == null) {
            throw new Hub.Refusal("status.invalid");
        }
        return k;
    }

    /** A short line an addon shows at the player's name (e.g. the song), only kept while connected. */
    private Js.Obj setStatus(Hub.Request r) {
        String key = keyArg(r.body());
        String text = Rules.clean(Js.str(r.body(), "text", ""), Rules.STATUS_MAX, false);
        String scope = Rules.statusScope(Js.str(r.body(), "scope", ""));
        if (text.isEmpty() || scope.equals("none")) {
            r.client().statuses.remove(key);
        } else {
            hub.accounts.checkMuted(r.me());
            if (!r.client().statuses.containsKey(key)
                    && r.client().statuses.size() >= hub.limits.get(LimitService.Limit.STATUS_KEYS)) {
                throw new Hub.Refusal("status.too_many", hub.limits.text(LimitService.Limit.STATUS_KEYS));
            }
            r.client().statuses.put(key, new String[]{text, scope});
        }
        return null;
    }

    /** The lines of players the asker sees in the game. */
    private Js.Obj statuses(Hub.Request r) {
        String key = keyArg(r.body());
        JsonObject found = new JsonObject();
        JsonElement asked = r.body().get("uuids");
        if (asked != null && asked.isJsonArray()) {
            int n = 0;
            for (JsonElement e : asked.getAsJsonArray()) {
                if (n++ >= Rules.STATUS_LOOKUP_MAX) {
                    break;
                }
                String other = e.isJsonPrimitive() ? Rules.uuid(e.getAsString()) : null;
                String text = other == null ? null : status(r.me(), other, key);
                if (text != null) {
                    found.addProperty(other, text);
                }
            }
        }
        return r.ok().put("statuses", found);
    }

    /** The status line {@code viewer} may see of {@code player} (any of the player's sessions), null if none. */
    private String status(String viewer, String player, String key) {
        for (Hub.Client s : hub.sessions(player)) {
            String[] st = s.statuses.get(key);
            if (st != null && hub.privacy.seesShared(viewer, player, st[1])) {
                return st[0];
            }
        }
        return null;
    }
}
