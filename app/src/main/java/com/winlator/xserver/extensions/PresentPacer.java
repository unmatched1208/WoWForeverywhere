package com.winlator.xserver.extensions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decides when the X server hands a presented pixmap back to the game (PresentIdleNotify), which is how the
 * frame-rate cap works: the game renders in mailbox mode and only slows down when it runs out of free images.
 *
 * Pixmaps are only released on display vsyncs, so the game starts each frame at the same point of the refresh
 * cycle and its frames reach the screen at an even cadence. A cap that divides the refresh rate (60 on a 120 Hz
 * panel) is locked to the vsync grid, so a panel running slightly off its nominal rate (119.88 Hz) can't make the
 * cadence drift. Any other cap is spread over vsyncs as evenly as the panel allows (50 on 120 Hz alternates two and
 * three refreshes). At most one pixmap per window is released per vsync.
 *
 * Not thread-safe: the owner calls it from a single thread.
 */
public final class PresentPacer<T> {
    /** How close a cap must be to refresh rate ÷ n to be locked to every n-th vsync. */
    static final double GRID_TOLERANCE = 0.02;

    private static final double DEFAULT_PERIOD_NS = 1_000_000_000.0 / 60.0;

    /** Vsync calls per window for measuring the real refresh period. */
    private static final int PERIOD_WINDOW = 16;

    private static final class WindowState<T> {
        final ArrayDeque<T> pending = new ArrayDeque<>();
        /** When the next pixmap may go back to the game; NaN before the first release. */
        double nextDueNs = Double.NaN;
    }

    private final Map<Integer, WindowState<T>> windows = new LinkedHashMap<>();

    // The shortest gap between consecutive vsync calls is the real refresh period.
    private long lastVsyncNs = Long.MIN_VALUE;
    private long windowMinGapNs = Long.MAX_VALUE;
    private int windowSamples = 0;
    private long observedPeriodNs = 0;

    /** Holds a pixmap the game just presented until a later {@link #onVsync} releases it. */
    public void enqueue(int windowId, T item) {
        WindowState<T> window = windows.get(windowId);
        if (window == null) {
            window = new WindowState<>();
            windows.put(windowId, window);
        }
        window.pending.addLast(item);
    }

    public boolean hasPending() {
        for (WindowState<T> window : windows.values()) {
            if (!window.pending.isEmpty()) return true;
        }
        return false;
    }

    /** Takes every pixmap held for one window, oldest first, without touching its pacing. */
    public List<T> releaseWindow(int windowId) {
        List<T> released = new ArrayList<>();
        WindowState<T> window = windows.get(windowId);
        if (window != null) {
            released.addAll(window.pending);
            window.pending.clear();
        }
        return released;
    }

    /** Takes every held pixmap, oldest first per window, for when the cap is switched off. */
    public List<T> drainAll() {
        List<T> released = new ArrayList<>();
        for (WindowState<T> window : windows.values()) {
            released.addAll(window.pending);
            window.pending.clear();
        }
        windows.clear();
        return released;
    }

    /**
     * Returns the pixmaps to release at the vsync at {@code vsyncNs} for a cap of {@code targetFps} on a display
     * refreshing every {@code vsyncPeriodNs}. A cap of 0 releases everything.
     */
    public List<T> onVsync(long vsyncNs, int targetFps, long vsyncPeriodNs) {
        if (targetFps <= 0) return drainAll();

        final double period = vsyncPeriod(vsyncNs, vsyncPeriodNs);
        double interval = 1_000_000_000.0 / targetFps;
        final long refreshes = Math.round(interval / period);
        final boolean lockedToGrid = refreshes >= 1 && Math.abs(refreshes * period - interval) <= interval * GRID_TOLERANCE;
        if (lockedToGrid) interval = refreshes * period;

        List<T> released = new ArrayList<>();
        for (Iterator<WindowState<T>> it = windows.values().iterator(); it.hasNext(); ) {
            WindowState<T> window = it.next();
            if (window.pending.isEmpty()) {
                // Idle for more than a frame: nothing to keep, the next pixmap starts a fresh cadence.
                if (Double.isNaN(window.nextDueNs) || window.nextDueNs < vsyncNs - interval) it.remove();
                continue;
            }
            // First pixmap, or the game was idle or slower than the cap: release at this vsync.
            if (Double.isNaN(window.nextDueNs) || window.nextDueNs < vsyncNs - interval) window.nextDueNs = vsyncNs;
            // The vsync nearest to the due time is the one that releases.
            if (vsyncNs >= window.nextDueNs - period / 2) {
                released.add(window.pending.pollFirst());
                window.nextDueNs = lockedToGrid
                    ? vsyncNs + interval
                    // Keep the ideal timeline so the average rate is exact, but never let a late vsync bunch up the next release.
                    : Math.max(window.nextDueNs + interval, vsyncNs + interval - period / 2);
            }
        }
        return released;
    }

    /**
     * The given period, unless vsyncs plainly arrive faster: a stale refresh rate that is too low would make every
     * vsync count as due and let the game run at the panel rate.
     */
    private double vsyncPeriod(long vsyncNs, long configuredPeriodNs) {
        if (lastVsyncNs != Long.MIN_VALUE && vsyncNs > lastVsyncNs) {
            windowMinGapNs = Math.min(windowMinGapNs, vsyncNs - lastVsyncNs);
            if (++windowSamples >= PERIOD_WINDOW) {
                observedPeriodNs = windowMinGapNs;
                windowMinGapNs = Long.MAX_VALUE;
                windowSamples = 0;
            }
        }
        lastVsyncNs = vsyncNs;
        final double configured = configuredPeriodNs > 0 ? configuredPeriodNs : DEFAULT_PERIOD_NS;
        return observedPeriodNs > 0 && observedPeriodNs < configured * 0.8 ? observedPeriodNs : configured;
    }
}
