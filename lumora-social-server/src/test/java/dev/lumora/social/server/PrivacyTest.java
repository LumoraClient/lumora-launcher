package dev.lumora.social.server;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who may see and do what, for every combination of friendship, blocks, invisibility and settings. */
class PrivacyTest {
    private static final String A = SocialServerTest.MAX.uuid;
    private static final String B = SocialServerTest.TOBY.uuid;
    private static final String C = SocialServerTest.SARAH.uuid;
    private static final List<Boolean> BOTH = List.of(false, true);

    /** {@code A} looks at {@code B}. */
    private record Case(boolean friends, boolean aBlocks, boolean bBlocks, boolean aHides, boolean bHides, boolean bBadge) {
        boolean blocked() {
            return aBlocks || bBlocks;
        }

        State state() {
            State s = new State();
            for (String u : List.of(A, B, C)) {
                s.users.put(u, new State.User(u, "P" + u.charAt(0)));
            }
            if (friends) {
                s.befriend(A, B, 1);
            }
            if (aBlocks) {
                s.block(A, B, 1);
            }
            if (bBlocks) {
                s.block(B, A, 1);
            }
            s.editSettings(A).presenceMode = aHides ? "invisible" : "online";
            s.editSettings(B).presenceMode = bHides ? "invisible" : "busy";
            s.editSettings(B).showBadge = bBadge;
            return s;
        }
    }

    private static List<Case> cases() {
        List<Case> l = new ArrayList<>();
        for (boolean friends : BOTH) {
            for (boolean aBlocks : BOTH) {
                for (boolean bBlocks : BOTH) {
                    for (boolean aHides : BOTH) {
                        for (boolean bHides : BOTH) {
                            for (boolean bBadge : BOTH) {
                                l.add(new Case(friends, aBlocks, bBlocks, aHides, bHides, bBadge));
                            }
                        }
                    }
                }
            }
        }
        return l;
    }

    @Test
    void whatIsSeenOfAnotherPlayer() {
        for (Case c : cases()) {
            PrivacyService p = new PrivacyService(c.state());
            String what = c.toString();
            boolean reachable = !c.blocked() && !c.bHides;
            assertEquals(reachable, p.seesShared(A, B, "all"), what);
            assertEquals(reachable && c.friends, p.seesShared(A, B, "friends"), what);
            assertFalse(p.seesShared(A, B, "none"), what);
            assertFalse(p.seesShared(A, B, "something new"), what);
            assertEquals(reachable && c.bBadge, p.seesBadge(A, B), what);
            assertEquals(c.friends || c.bBadge && !c.blocked(), p.seesRank(A, B), what);
            assertEquals(c.friends, p.seesPresence(A, B), what);
            assertEquals(!reachable, p.hidden(A, B), what);
            // whether the viewer hides makes no difference to what the viewer sees
            assertEquals(c.aHides, p.invisible(A), what);
        }
    }

    @Test
    void whatIsAllowedWithAnotherPlayer() {
        for (Case c : cases()) {
            PrivacyService p = new PrivacyService(c.state());
            String what = c.toString();
            assertEquals(c.friends, p.mayMessage(A, B), what);
            assertEquals(c.friends, p.mayAddToGroup(A, B), what);
            assertEquals(!c.blocked() && !c.bHides, p.mayInviteToParty(A, B), what);
        }
    }

    @Test
    void thePlayerItselfSeesEverythingOfItself() {
        for (Case c : cases()) {
            PrivacyService p = new PrivacyService(c.state());
            assertFalse(p.hidden(B, B));
            for (String scope : List.of("all", "friends", "none")) {
                assertTrue(p.seesShared(B, B, scope));
            }
            assertFalse(p.seesBadge(B, B), "the own badge is up to the own client");
            assertFalse(p.mayInviteToParty(B, B));
        }
    }

    @Test
    void whoMayAskForAFriendship() {
        for (Case c : cases()) {
            for (String policy : List.of("everyone", "friends_of_friends", "nobody")) {
                for (boolean common : BOTH) {
                    for (boolean askedFirst : BOTH) {
                        State s = c.state();
                        s.editSettings(B).requestPolicy = policy;
                        if (common) {
                            s.befriend(A, C, 1);
                            s.befriend(B, C, 1);
                        }
                        if (askedFirst) {
                            s.request(B, A, 1);
                        }
                        String expected;
                        if (c.aBlocks) {
                            expected = "friend.blocked_by_you";
                        } else if (askedFirst) {
                            expected = null;
                        } else if (c.bBlocks || policy.equals("nobody")) {
                            expected = "friend.not_accepting"; // the same answer: a block stays private
                        } else if (policy.equals("friends_of_friends") && !common) {
                            expected = "friend.only_friends_of_friends";
                        } else {
                            expected = null;
                        }
                        assertEquals(expected, new PrivacyService(s).requestRefusal(A, B),
                                c + " " + policy + " " + common + " " + askedFirst);
                    }
                }
            }
        }
    }

    @Test
    void nothingIsKnownAboutUnknownPlayers() {
        PrivacyService p = new PrivacyService(new State());
        assertFalse(p.friends(A, B));
        assertFalse(p.mayMessage(A, B));
        assertFalse(p.mayAddToGroup(A, B));
        assertFalse(p.seesPresence(A, B));
        assertFalse(p.seesShared(A, B, "friends"));
        assertNull(p.requestRefusal(A, B), "the standard settings");
    }
}
