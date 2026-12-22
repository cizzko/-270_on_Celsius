package core.g2d;

import core.util.ScopeProfiler;

import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opengl.GL46.*;

/**
 * Non-blocking {@code GL_TIME_ELAPSED} query ring for measuring GPU passes.
 *
 * <p>CPU-side nanoTime around a dispatch only measures command submission; the actual
 * work happens asynchronously on the GPU. A query is issued around a pass and its result
 * is harvested a few frames later by {@link #poll()}, then recorded into
 * {@link ScopeProfiler} under the same name.
 *
 * <p>Values are GPU-timeline time between the begin/end markers: they include any GPU
 * idle gaps while the CPU submits commands inside the scope, not just pure shader cost.
 *
 * <p>Must be used from the thread owning the GL context (the render thread). Calls are
 * ignored when profiling is disabled. Nested begin/end pairs are collapsed into the
 * outermost query (the outer pass includes the inner one); nested passes are NOT
 * reported separately, so derive per-pass totals outside GpuTimer. If the ring is full
 * of in-flight queries the sample is dropped instead of stalling the pipeline, and
 * {@link #droppedSamples()} counts it.
 */
public final class GpuTimer {
    // >= (GPU scopes per tick) * (ticks a query may stay in flight).
    private static final int RING = 256;

    /** Slot bookkeeping for the query ring; GL-free so it can be unit-tested. */
    static final class Ring {
        final boolean[] used = new boolean[RING];
        int next;
        int oldest;
        int pending;

        /** Claims the next slot, or returns -1 when the oldest query is still in flight. */
        int acquire() {
            int slot = next;
            if (used[slot]) {
                return -1;
            }
            used[slot] = true;
            pending++;
            next = (next + 1) % RING;
            return slot;
        }

        /** Frees the oldest in-flight slot. */
        void release() {
            used[oldest] = false;
            pending--;
            oldest = (oldest + 1) % RING;
        }

        void clear() {
            java.util.Arrays.fill(used, false);
            pending = 0;
            oldest = 0;
            next = 0;
        }
    }

    private static final Ring RING_STATE = new Ring();

    private static int[] queries;
    private static String[] names;
    private static int[] epochs;
    private static int active = -1;
    private static int depth;
    // Incremented on the render thread, reset from the input thread (F3+R/F3+D).
    private static final AtomicLong DROPPED = new AtomicLong();

    private GpuTimer() {
    }

    /** Number of samples dropped because the query ring was exhausted. */
    public static long droppedSamples() {
        return DROPPED.get();
    }

    /** Clears the drop counter (called when the profiler stats are reset). */
    public static void resetDropped() {
        DROPPED.set(0);
    }

    private static void ensureQueries() {
        if (queries != null) {
            return;
        }
        queries = new int[RING];
        names = new String[RING];
        epochs = new int[RING];
        for (int i = 0; i < RING; i++) {
            queries[i] = glGenQueries();
        }
    }

    /**
     * Allocates the query objects up front (no-op when already allocated or profiling is
     * off), so the first measured pass does not pay the one-off glGenQueries cost.
     */
    public static void prepare() {
        if (ScopeProfiler.isEnabled()) {
            ensureQueries();
        }
    }

    /** Opens a GPU timer around a pass. Pair with {@link #end()} in a finally block. */
    public static void begin(String name) {
        // Depth is tracked even while disabled, so a F3+D toggle between a nested
        // begin/end pair cannot make the inner end() close the outer query.
        depth++;
        if (depth > 1) {
            // Nested pass: the outer query already covers it.
            return;
        }
        if (!ScopeProfiler.isEnabled()) {
            return;
        }
        poll();
        ensureQueries();
        int slot = RING_STATE.acquire();
        if (slot < 0) {
            // Ring exhausted (oldest result still not ready): drop this sample.
            DROPPED.incrementAndGet();
            return;
        }
        glBeginQuery(GL_TIME_ELAPSED, queries[slot]);
        names[slot] = name;
        epochs[slot] = ScopeProfiler.epoch();
        active = slot;
    }

    public static void end() {
        if (depth == 0) {
            return;
        }
        depth--;
        if (depth > 0 || active == -1) {
            return;
        }
        glEndQuery(GL_TIME_ELAPSED);
        active = -1;
    }

    /** Harvests finished queries without ever blocking. Call once per GPU tick. */
    public static void poll() {
        if (queries == null || RING_STATE.pending == 0) {
            return;
        }
        while (RING_STATE.pending > 0) {
            int slot = RING_STATE.oldest;
            if (glGetQueryObjecti(queries[slot], GL_QUERY_RESULT_AVAILABLE) == GL_FALSE) {
                return;
            }
            long ns = glGetQueryObjectui64(queries[slot], GL_QUERY_RESULT);
            ScopeProfiler.record(names[slot], ns, epochs[slot]);
            names[slot] = null;
            RING_STATE.release();
        }
    }

    /**
     * Drops pending samples and in-flight queries, e.g. when the GPU host is disposed.
     * Query objects stay allocated and are reused; their abandoned results are discarded.
     * Call from the render thread when no pass is running.
     */
    public static void reset() {
        if (queries == null) {
            return;
        }
        if (active != -1) {
            glEndQuery(GL_TIME_ELAPSED);
        }
        active = -1;
        depth = 0;
        DROPPED.set(0);
        RING_STATE.clear();
        java.util.Arrays.fill(names, null);
    }
}
