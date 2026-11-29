/* SPDX-License-Identifier: GPL-2.0-only */
package io.github.switchframetap.tv;

import java.util.ArrayDeque;

/** Never discard a P frame then decode its dependants. Recover at an IDR. */
final class VideoQueue {
    private final ArrayDeque<SftProtocol.Packet> queue = new ArrayDeque<>();
    private boolean waitingKey = true, closed;
    private int bytes;
    private long lastSequence = -1;
    private int width, height;
    private long resets, dropped;
    private final boolean network;
    private long networkLimitNs = 140_000_000L;
    private int networkCapacity = 10;
    private int profile = 1;
    synchronized void networkProfile(int value) {
        if (!network) return;
        int next = Math.max(0,Math.min(2,value));
        if (next == profile) return;
        profile = next;
        networkLimitNs = (profile == 0 ? 85 : profile == 2 ? 180 : 140) * 1_000_000L;
        networkCapacity = profile == 0 ? 6 : profile == 2 ? 12 : 10;
    }
    synchronized void tuneNetwork(double jitterMs, double intervalMs) {
        if (!network || !Double.isFinite(jitterMs) || !Double.isFinite(intervalMs) || intervalMs <= 0) return;
        // Bound burst tolerance, not an artificial playout delay. Consume immediately.
        int min = profile == 0 ? 65 : profile == 2 ? 140 : 100;
        int max = profile == 0 ? 105 : profile == 2 ? 240 : 180;
        long target = (long)(Math.max(min, Math.min(max, min + 4 * jitterMs)) * 1_000_000);
        networkLimitNs += (target - networkLimitNs) / 8;
        networkCapacity = Math.max(profile == 0 ? 4 : 6, Math.min(profile == 0 ? 8 : profile == 2 ? 16 : 12, (int)Math.ceil(networkLimitNs / 1_000_000.0 / Math.max(8, intervalMs)) + 2));
    }
    synchronized long toleranceMs() { return (network ? networkLimitNs : 100_000_000L) / 1_000_000L; }
    synchronized int capacity() { return network ? networkCapacity : 6; }
    VideoQueue() { this(false); }
    VideoQueue(boolean network) { this.network = network; }
    // v0.7.15 (#27, #32): a reset asks the console for a keyframe at once
    private boolean wantKey = true;   // and once at connect, as the PC viewer does
    synchronized void offer(SftProtocol.Packet p) {
        if (closed) return;
        boolean changed = width != p.width || height != p.height;
        // Gaps, session restarts and changed SPS/resolution all invalidate references.
        boolean gap = lastSequence >= 0 && p.sequence != ((lastSequence + 1) & 0xffffffffL);
        lastSequence = p.sequence; width = p.width; height = p.height;
        boolean late = !queue.isEmpty() && p.receivedNs - queue.peekFirst().receivedNs > (network ? networkLimitNs : 100_000_000L);
        if (gap || changed || late || queue.size() >= capacity() || bytes + p.data.length > 16 * 1024 * 1024) {
            dropped += queue.size(); queue.clear(); bytes = 0; waitingKey = true; resets++; wantKey = true;
        }
        if (waitingKey) {
            if (!p.key()) { dropped++; return; }
            p.discontinuity = true; waitingKey = false;
        }
        queue.addLast(p); bytes += p.data.length; notifyAll();
    }
    synchronized SftProtocol.Packet poll(long timeoutMs) throws InterruptedException {
        if (queue.isEmpty() && !closed) wait(timeoutMs);
        SftProtocol.Packet p = queue.pollFirst();
        if (p != null) bytes -= p.data.length;
        return p;
    }
    synchronized void recover() {
        dropped += queue.size(); queue.clear(); bytes = 0; waitingKey = true; resets++; wantKey = true;
    }
    /** True once after a reset: the receiver then asks the console for a keyframe. */
    synchronized boolean takeKeyRequest() { boolean w = wantKey; wantKey = false; return w; }
    synchronized void close() { closed = true; queue.clear(); bytes = 0; notifyAll(); }
    synchronized boolean needsKeyframe() { return waitingKey; }
    synchronized int depth() { return queue.size(); }
    synchronized long resets() { return resets; }
    synchronized long dropped() { return dropped; }
}
