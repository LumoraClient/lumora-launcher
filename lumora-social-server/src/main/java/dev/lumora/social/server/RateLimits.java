package dev.lumora.social.server;

import java.util.HashMap;
import java.util.Map;

/**
 * Counts the requests of an account over all its sessions. A window begins with its first request. Windows that ended
 * are dropped, so there are never more than the accounts of the last hour times the limits.
 */
final class RateLimits {
    private static final long SWEEP_MS = 60_000;

    /** So many requests within so many milliseconds. */
    record Limit(String name, int requests, long ms) {
    }

    private record Key(String uuid, Limit limit) {
    }

    private static final class Window {
        final long end;
        int count;

        Window(long end) {
            this.end = end;
        }
    }

    private final Map<Key, Window> windows = new HashMap<>();
    private long swept;

    /**
     * @param now milliseconds of a clock that begins at 0 and never goes back
     * @return 0 if the request may go on, otherwise the seconds until the next one may
     */
    synchronized long take(String uuid, Limit limit, long now) {
        if (now - swept >= SWEEP_MS) {
            swept = now;
            windows.values().removeIf(w -> w.end <= now);
        }
        Window w = windows.compute(new Key(uuid, limit), (k, old) -> old == null || old.end <= now ? new Window(now + limit.ms) : old);
        if (w.count >= limit.requests) {
            return (w.end - now + 999) / 1000;
        }
        w.count++;
        return 0;
    }

    synchronized int size() {
        return windows.size();
    }
}
