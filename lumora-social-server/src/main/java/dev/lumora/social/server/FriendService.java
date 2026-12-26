package dev.lumora.social.server;

import com.google.gson.JsonArray;
import dev.lumora.social.Conv;
import dev.lumora.social.Js;
import dev.lumora.social.Rules;
import dev.lumora.social.model.Friend;
import dev.lumora.social.model.FriendRequest;
import dev.lumora.social.model.Profile;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Friends, requests, blocks and the player card. */
final class FriendService {
    private final Hub hub;
    private final State state;

    FriendService(Hub hub) {
        this.hub = hub;
        this.state = hub.state;
        hub.onUnlessMuted("friend.request", LimitService.Limit.RATE_FRIEND_REQUESTS, this::request);
        hub.on("friend.accept", LimitService.Limit.RATE_CHANGES, this::accept);
        hub.on("friend.decline", LimitService.Limit.RATE_CHANGES, this::decline);
        hub.on("friend.remove", LimitService.Limit.RATE_CHANGES, this::remove);
        hub.on("block", LimitService.Limit.RATE_BLOCKS, this::block);
        hub.on("unblock", LimitService.Limit.RATE_CHANGES, this::unblock);
        hub.on("player.card", LimitService.Limit.RATE_CARDS, this::card);
    }

    Set<String> of(String uuid) {
        return state.friends.getOrDefault(uuid, Map.of()).keySet();
    }

    private Js.Obj request(Hub.Request r) {
        String me = r.me();
        String name = Js.str(r.body(), "name", "");
        State.User target = null;
        for (State.User u : state.users.values()) {
            if (u.name.equalsIgnoreCase(name) && (target == null || u.lastSeen > target.lastSeen)) {
                target = u;
            }
        }
        if (target == null) {
            throw new Hub.Refusal("friend.unknown_player", Rules.clean(name, 32, false));
        }
        if (target.uuid.equals(me)) {
            throw new Hub.Refusal("friend.self");
        }
        if (hub.privacy.friends(me, target.uuid)) {
            throw new Hub.Refusal("friend.already", target.name);
        }
        String refusal = hub.privacy.requestRefusal(me, target.uuid);
        if (refusal != null) {
            throw new Hub.Refusal(refusal, target.name);
        }
        if (state.requests.getOrDefault(target.uuid, Map.of()).containsKey(me)) {
            befriend(me, target.uuid); // they asked first: accept
            return null;
        }
        if (of(me).size() >= hub.limits.get(LimitService.Limit.FRIENDS)) {
            throw new Hub.Refusal("friend.list_full", hub.limits.text(LimitService.Limit.FRIENDS));
        }
        Map<String, Long> out = state.requests.getOrDefault(me, Map.of());
        if (out.size() >= hub.limits.get(LimitService.Limit.FRIEND_REQUESTS) && !out.containsKey(target.uuid)) {
            throw new Hub.Refusal("friend.too_many_requests");
        }
        state.request(me, target.uuid, System.currentTimeMillis());
        sendRequests(me);
        sendRequests(target.uuid);
        return null;
    }

    private Js.Obj accept(Hub.Request r) {
        String other = Hub.uuidArg(r.body());
        if (!state.requests.getOrDefault(other, Map.of()).containsKey(r.me())) {
            throw new Hub.Refusal("friend.no_request");
        }
        befriend(r.me(), other);
        return null;
    }

    /** {@code a} accepts the request of {@code b}. */
    private void befriend(String a, String b) {
        long max = hub.limits.get(LimitService.Limit.FRIENDS);
        if (of(a).size() >= max) {
            throw new Hub.Refusal("friend.list_full", String.valueOf(max));
        }
        if (of(b).size() >= max) {
            throw new Hub.Refusal("friend.their_list_full", hub.accounts.profile(b).name);
        }
        state.dropRequest(a, b);
        state.dropRequest(b, a);
        state.befriend(a, b, System.currentTimeMillis());
        for (String x : List.of(a, b)) {
            sendFriends(x);
            sendRequests(x);
            hub.conversations.send(x, Conv.dm(a, b));
        }
    }

    /** Declines a request or takes the own one back. */
    private Js.Obj decline(Hub.Request r) {
        String other = Hub.uuidArg(r.body());
        if (dropRequests(r.me(), other)) {
            sendRequests(r.me());
            sendRequests(other);
        }
        return null;
    }

    private boolean dropRequests(String a, String b) {
        boolean any = state.dropRequest(a, b);
        return state.dropRequest(b, a) || any;
    }

    private Js.Obj remove(Hub.Request r) {
        String other = Hub.uuidArg(r.body());
        if (!state.unfriend(r.me(), other)) {
            throw new Hub.Refusal("friend.not_friend");
        }
        sendFriends(r.me());
        sendFriends(other);
        return null;
    }

    /** Ends the friendship, every open request and what the two share in parties. */
    private Js.Obj block(Hub.Request r) {
        String me = r.me();
        String other = Hub.uuidArg(r.body());
        if (!state.users.containsKey(other)) {
            throw new Hub.Refusal("player.unknown");
        }
        if (other.equals(me)) {
            throw new Hub.Refusal("block.self");
        }
        state.block(me, other, System.currentTimeMillis());
        boolean wereFriends = state.unfriend(me, other);
        boolean requests = dropRequests(me, other);
        hub.parties.separate(me, other);
        hub.audit(me, "block", other, null);
        if (wereFriends) {
            sendFriends(me);
            sendFriends(other);
        }
        if (requests) {
            sendRequests(me);
            sendRequests(other);
        }
        blockChanged(me, other);
        return null;
    }

    private Js.Obj unblock(Hub.Request r) {
        String other = Hub.uuidArg(r.body());
        if (!state.unblock(r.me(), other)) {
            throw new Hub.Refusal("block.not_blocked");
        }
        hub.audit(r.me(), "unblock", other, null);
        blockChanged(r.me(), other);
        return null;
    }

    private void blockChanged(String me, String other) {
        hub.accounts.sendSettings(me);
        hub.cosmetics.changed(me);
        hub.cosmetics.changed(other);
        hub.cosmetics.badgeChanged(me);
        hub.cosmetics.badgeChanged(other);
    }

    private Js.Obj card(Hub.Request r) {
        String me = r.me();
        String other = Hub.uuidArg(r.body());
        State.User u = state.users.get(other);
        Js.Obj card = Js.obj().put("uuid", other).put("lumora", u != null);
        if (u != null) {
            card.put("name", u.name);
        }
        Long since = state.friends.getOrDefault(me, Map.of()).get(other);
        card.put("friend", since != null).put("friendSince", since == null ? 0 : since);
        if (hub.privacy.seesRank(me, other)) {
            card.put("rank", hub.accounts.rankId(other));
        }
        card.put("request", state.requests.getOrDefault(other, Map.of()).containsKey(me) ? "in"
                : state.requests.getOrDefault(me, Map.of()).containsKey(other) ? "out" : "");
        if (hub.privacy.seesPresence(me, other)) {
            card.put("presence", hub.presence.shown(other).json());
        }
        card.put("groups", hub.groups.shared(me, other));
        card.put("blocked", state.blocks.getOrDefault(me, Map.of()).containsKey(other));
        hub.parties.card(me, other, card);
        return r.ok().put("card", card.json());
    }

    /** An account is deleted: to its friends it looks as if it had removed them. */
    void forgetAccount(String uuid) {
        for (String f : List.copyOf(of(uuid))) {
            state.unfriend(uuid, f);
            sendFriends(f);
        }
        for (String other : requestPeers(uuid)) {
            dropRequests(uuid, other);
            sendRequests(other);
        }
        for (String other : List.copyOf(state.blocks.getOrDefault(uuid, Map.of()).keySet())) {
            state.unblock(uuid, other);
        }
        for (String other : List.copyOf(state.blocks.keySet())) {
            if (state.unblock(other, uuid)) {
                hub.accounts.sendSettings(other);
            }
        }
    }

    // ------------------------------------------------------------------ views

    JsonArray json(String uuid) {
        List<Friend> l = new ArrayList<>();
        for (Map.Entry<String, Long> e : state.friends.getOrDefault(uuid, Map.of()).entrySet()) {
            l.add(new Friend(hub.accounts.ranked(e.getKey()), hub.presence.shown(e.getKey()), e.getValue()));
        }
        return Js.array(l, Friend::json);
    }

    JsonArray requestsJson(String uuid) {
        List<FriendRequest> l = new ArrayList<>();
        for (Map.Entry<String, Long> e : state.requests.getOrDefault(uuid, Map.of()).entrySet()) {
            l.add(new FriendRequest(hub.accounts.profile(e.getKey()), false, e.getValue()));
        }
        for (Map.Entry<String, Map<String, Long>> e : state.requests.entrySet()) {
            Long at = e.getValue().get(uuid);
            if (at != null) {
                l.add(new FriendRequest(hub.accounts.profile(e.getKey()), true, at));
            }
        }
        l.sort(Comparator.comparingLong(r -> -r.at));
        return Js.array(l, FriendRequest::json);
    }

    JsonArray blockedJson(String uuid) {
        List<Profile> l = new ArrayList<>();
        for (String b : state.blocks.getOrDefault(uuid, Map.of()).keySet()) {
            l.add(hub.accounts.profile(b));
        }
        l.sort(Comparator.comparing(p -> p.name.toLowerCase(Locale.ROOT)));
        return Js.array(l, Profile::json);
    }

    /** Who has a request from or to the player. */
    Set<String> requestPeers(String uuid) {
        Set<String> s = new HashSet<>(state.requests.getOrDefault(uuid, Map.of()).keySet());
        for (Map.Entry<String, Map<String, Long>> e : state.requests.entrySet()) {
            if (e.getValue().containsKey(uuid)) {
                s.add(e.getKey());
            }
        }
        return s;
    }

    void sendFriends(String uuid) {
        hub.sendTo(uuid, Js.op("friends").put("friends", json(uuid)).toString());
    }

    void sendRequests(String uuid) {
        hub.sendTo(uuid, Js.op("requests").put("requests", requestsJson(uuid)).toString());
    }
}
