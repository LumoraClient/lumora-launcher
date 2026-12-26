package dev.lumora.social.server;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/** All limits of the server: how many of something there may be, and how often an account may do something. */
final class LimitService {
    private static final long MINUTE = 60_000;

    enum Limit {
        FRIENDS("friends.max", 300, 1, 2000),
        FRIEND_REQUESTS("friends.requests.max", 50, 1, 500),
        GROUPS("groups.max", 30, 1, 200),
        GROUP_MEMBERS("groups.members.max", 100, 2, 500),
        GROUP_ROLES("groups.roles.max", 12, 2, 50),
        PARTY("party.max", 8, 2, 50),
        CONNECTIONS("connections.max", 6, 2, 16),

        RATE_MESSAGES("rate.messages", 12, 1, 1000, 10_000, "rate.messages"),
        RATE_MESSAGE_CHANGES("rate.messages.changes", 20, 1, 600, MINUTE, "rate.changes"),
        RATE_HISTORY("rate.messages.history", 240, 10, 2400, MINUTE, "rate.queries"),
        RATE_SEARCH("rate.messages.search", 30, 1, 600, MINUTE, "rate.queries"),
        RATE_FRIEND_REQUESTS("rate.friends.requests", 10, 1, 600, MINUTE, "rate.friend_requests"),
        RATE_CHANGES("rate.friends.changes", 60, 1, 600, MINUTE, "rate.changes"),
        RATE_BLOCKS("rate.friends.blocks", 30, 1, 600, MINUTE, "rate.changes"),
        RATE_CARDS("rate.friends.cards", 60, 1, 600, MINUTE, "rate.queries"),
        RATE_GROUPS("rate.groups.new", 5, 1, 200, 10 * MINUTE, "rate.groups"),
        RATE_GROUP_CHANGES("rate.groups.changes", 60, 1, 600, MINUTE, "rate.changes"),
        RATE_PARTY("rate.party.invites", 20, 1, 600, MINUTE, "rate.party"),
        RATE_SETTINGS("rate.settings", 30, 1, 600, MINUTE, "rate.changes"),
        RATE_STATUS("rate.status.changes", 30, 1, 600, MINUTE, "rate.changes"),
        RATE_STATUS_QUERIES("rate.status.queries", 120, 10, 1200, MINUTE, "rate.queries"),
        RATE_COSMETICS("rate.cosmetics.changes", 30, 1, 600, MINUTE, "rate.changes"),
        RATE_COSMETICS_QUERIES("rate.cosmetics.queries", 60, 10, 600, MINUTE, "rate.queries"),
        RATE_BADGE_QUERIES("rate.badge.queries", 20, 10, 600, MINUTE, "rate.queries"),
        RATE_EMOTES("rate.emotes", 40, 1, 600, MINUTE, "rate.emotes");

        final String key;
        private final long standard;
        final long min;
        final long max;
        /** Rates: the time the number is for. 0: an amount. */
        final long windowMs;
        /** Rates: the refusal. */
        final String code;

        Limit(String key, long standard, long min, long max) {
            this(key, standard, min, max, 0, null);
        }

        Limit(String key, long standard, long min, long max, long windowMs, String code) {
            this.key = key;
            this.standard = standard;
            this.min = min;
            this.max = max;
            this.windowMs = windowMs;
            this.code = code;
        }

        long standard() {
            return this == RATE_MESSAGES ? Hub.messageBurst : standard;
        }
    }

    /** uuid to the times of what the account did last; counts over all its connections. */
    private final Map<String, Map<Limit, ArrayDeque<Long>>> used = new HashMap<>();

    long get(Limit l) {
        return l.standard();
    }

    /** The limit as an argument of a refusal. */
    String text(Limit l) {
        return String.valueOf(get(l));
    }

    /** Counts one use of a rate; refused if the account did it too often. */
    void take(String uuid, Limit l) {
        long now = System.currentTimeMillis();
        long max = get(l);
        ArrayDeque<Long> q = used.computeIfAbsent(uuid, k -> new EnumMap<>(Limit.class)).computeIfAbsent(l, k -> new ArrayDeque<>());
        while (!q.isEmpty() && now - q.peekFirst() > l.windowMs) {
            q.removeFirst();
        }
        if (q.size() >= max) {
            throw new Hub.Refusal(l.code, l == Limit.RATE_MESSAGES ? new String[]{text(l)} : new String[0]);
        }
        q.addLast(now);
    }

    /** Drops what is older than its window. */
    void prune() {
        long now = System.currentTimeMillis();
        used.values().removeIf(rates -> {
            rates.entrySet().removeIf(e -> e.getValue().isEmpty() || now - e.getValue().peekLast() > e.getKey().windowMs);
            return rates.isEmpty();
        });
    }
}
