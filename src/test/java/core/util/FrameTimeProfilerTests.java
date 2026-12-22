package core.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class FrameTimeProfilerTests {
    @Test
    void emptyProfilerReturnsZero() {
        FrameTimeProfiler profiler = new FrameTimeProfiler(16);
        assertEquals(0f, profiler.p99Ms(), 0f);
        assertEquals(0, profiler.sampleCount());
    }

    @Test
    void p99UsesNearestRank() {
        FrameTimeProfiler profiler = new FrameTimeProfiler(100);
        for (int ms = 1; ms <= 100; ms++) {
            profiler.addFrameTime(ms / 1000f);
        }
        // ceil(0.99 * 100) - 1 = rank 98 -> 99 ms (sorted 1..100)
        assertEquals(99f, profiler.p99Ms(), 1e-3f);
        assertEquals(50f, profiler.percentileMs(0.5f), 1e-3f);
    }

    @Test
    void ringBufferKeepsLatestSamples() {
        FrameTimeProfiler profiler = new FrameTimeProfiler(3);
        profiler.addFrameTime(0.001f);
        profiler.addFrameTime(0.002f);
        profiler.addFrameTime(0.003f);
        profiler.addFrameTime(0.004f);
        // Window now {2, 3, 4} ms
        assertEquals(3, profiler.sampleCount());
        assertEquals(4f, profiler.p99Ms(), 1e-3f);
        assertEquals(3f, profiler.percentileMs(0.5f), 1e-3f);
    }
}
