/* SPDX-License-Identifier: GPL-2.0-only */
package io.github.switchframetap.tv;

/** Bounded presentation scheduling; never sleeps or retains codec buffers. */
final class FramePacer {
    private long last;
    void reset() { last = 0; }
    long next(long now, double intervalMs, int profile) {
        if (profile != 2 || Double.isNaN(intervalMs) || intervalMs < 12 || intervalMs > 42) {
            reset(); return now;
        }
        long period = (long)(intervalMs * 1_000_000);
        long limit = Math.min(period, 20_000_000L);
        // Schedule at most one frame ahead. Re-anchor after a stall.
        if (last == 0 || now - last > period * 2) last = now;
        else last = Math.max(now, Math.min(now + limit, last + period));
        return last;
    }
}
