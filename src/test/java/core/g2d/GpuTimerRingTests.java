package core.g2d;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GpuTimerRingTests {
    @Test
    void acquiresInOrderThenReportsFull() {
        GpuTimer.Ring ring = new GpuTimer.Ring();
        int size = ring.used.length;
        for (int i = 0; i < size; i++) {
            assertEquals(i, ring.acquire());
        }
        assertEquals(-1, ring.acquire());
        assertEquals(size, ring.pending);
    }

    @Test
    void releaseFreesOldestSlotForReuse() {
        GpuTimer.Ring ring = new GpuTimer.Ring();
        int size = ring.used.length;
        for (int i = 0; i < size; i++) {
            ring.acquire();
        }
        ring.release();
        assertEquals(0, ring.acquire());
        assertEquals(size, ring.pending);
    }

    @Test
    void wrapsAroundKeepingInvariant() {
        GpuTimer.Ring ring = new GpuTimer.Ring();
        int size = ring.used.length;
        ring.acquire();
        ring.acquire();
        ring.acquire();
        ring.release();
        ring.release();

        assertEquals(3, ring.acquire());
        assertEquals(4, ring.acquire());
        assertEquals((ring.oldest + ring.pending) % size, ring.next);
    }

    @Test
    void clearRestoresEmptyState() {
        GpuTimer.Ring ring = new GpuTimer.Ring();
        ring.acquire();
        ring.acquire();
        ring.release();

        ring.clear();

        assertEquals(0, ring.pending);
        assertEquals(0, ring.oldest);
        assertEquals(0, ring.next);
        assertEquals(0, ring.acquire());
    }

    @Test
    void repeatedFillAndDrainStaysConsistent() {
        GpuTimer.Ring ring = new GpuTimer.Ring();
        int size = ring.used.length;
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < size; i++) {
                assertTrue(ring.acquire() >= 0);
            }
            assertEquals(-1, ring.acquire());
            for (int i = 0; i < size; i++) {
                ring.release();
            }
            assertEquals(0, ring.pending);
        }
    }
}
