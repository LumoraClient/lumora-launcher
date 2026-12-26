package dev.lumora.social.server;

import java.util.Map;

/**
 * The only place that says who may see or do what with whom. It knows the rules and the stored state, not the
 * connections: "may see the badge" does not mean that there is one right now. What is unknown means no.
 */
final class PrivacyService {
    private final State state;

    PrivacyService(State state) {
        this.state = state;
    }

    boolean friends(String a, String b) {
        return state.friends.getOrDefault(a, Map.of()).containsKey(b);
    }

    /** Whether one of the two blocked the other. */
    boolean blocked(String a, String b) {
        return state.blocked(a, b);
    }

    /** Whether the player chose to be seen offline. Nothing may reach others then that tells of a connection. */
    boolean invisible(String uuid) {
        return state.settingsOf(uuid).presenceMode.equals("invisible");
    }

    /** Whether {@code player} looks offline to {@code viewer} whatever is really the case. */
    boolean hidden(String viewer, String player) {
        return !viewer.equals(player) && (blocked(viewer, player) || invisible(player));
    }

    /** Cosmetics, emotes and status lines shared with {@code scope}: "all", "friends", anything else is nobody. */
    boolean seesShared(String viewer, String player, String scope) {
        return viewer.equals(player)
                || !hidden(viewer, player) && (scope.equals("all") || scope.equals("friends") && friends(viewer, player));
    }

    /** The Lumora badge of a player who is in the game with Lumora. */
    boolean seesBadge(String viewer, String player) {
        return !viewer.equals(player) && state.settingsOf(player).showBadge && !hidden(viewer, player);
    }

    /** The Lumora rank on the player card, which says nothing about a connection. */
    boolean seesRank(String viewer, String player) {
        return friends(viewer, player) || state.settingsOf(player).showBadge && !blocked(viewer, player);
    }

    /** The online state is for friends only. What they see of it is up to {@link PresenceService#shown}. */
    boolean seesPresence(String viewer, String player) {
        return friends(viewer, player);
    }

    /** Direct messages, also a new text for an old one. */
    boolean mayMessage(String from, String to) {
        return friends(from, to);
    }

    boolean mayAddToGroup(String from, String to) {
        return friends(from, to);
    }

    boolean mayInviteToParty(String from, String to) {
        return !from.equals(to) && !hidden(from, to);
    }

    /**
     * Why {@code from} may not ask {@code to} for a friendship, as the code of the refusal; null if they may. Whoever was
     * asked first may always answer with a request.
     */
    String requestRefusal(String from, String to) {
        if (state.blocks.getOrDefault(from, Map.of()).containsKey(to)) {
            return "friend.blocked_by_you";
        }
        if (state.requests.getOrDefault(to, Map.of()).containsKey(from)) {
            return null;
        }
        // blocked by the other looks exactly like "accepts no requests" (the block stays private)
        if (blocked(from, to)) {
            return "friend.not_accepting";
        }
        return switch (state.settingsOf(to).requestPolicy) {
            case "everyone" -> null;
            case "friends_of_friends" -> commonFriend(from, to) ? null : "friend.only_friends_of_friends";
            default -> "friend.not_accepting";
        };
    }

    private boolean commonFriend(String a, String b) {
        Map<String, Long> fa = state.friends.getOrDefault(a, Map.of());
        for (String f : state.friends.getOrDefault(b, Map.of()).keySet()) {
            if (fa.containsKey(f)) {
                return true;
            }
        }
        return false;
    }
}
