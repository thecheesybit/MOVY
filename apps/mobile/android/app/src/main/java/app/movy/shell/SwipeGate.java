package app.movy.shell;

import android.os.SystemClock;

/**
 * Lets the page's player controls (playerhud.js) switch off the native brightness / volume swipes while the viewer works
 * in a panel or in the site's own menu: a scroll through a subtitle list must not change the brightness. A block lapses
 * on its own after {@link #LEASE_MS} unless the page renews it, so a frame that went away can never leave swipes dead.
 */
public final class SwipeGate {
    static final long LEASE_MS = 15_000;
    private static volatile long blockedUntil;

    private SwipeGate() {}

    /** Called from a WebView binder thread. */
    public static void block(boolean on) {
        blockedUntil = on ? SystemClock.uptimeMillis() + LEASE_MS : 0;
    }

    static boolean allows() {
        return allows(SystemClock.uptimeMillis(), blockedUntil);
    }

    /** Pure rule (unit tested): swipes are allowed once the lease is over. */
    static boolean allows(long now, long until) {
        return now >= until;
    }
}
