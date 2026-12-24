package core.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ScopeProfilerTests {
    @AfterEach
    void cleanup() {
        ScopeProfiler.setEnabled(false);
        ScopeProfiler.reset();
    }

    @Test
    void recordsMinAvgMaxAndCalls() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("a", 10);
        ScopeProfiler.record("a", 30);
        ScopeProfiler.record("a", 20);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.snapshot();
        assertEquals(1, entries.size());
        ScopeProfiler.Entry entry = entries.get(0);
        assertEquals("a", entry.name());
        assertEquals(3, entry.calls());
        assertEquals(10, entry.minNs());
        assertEquals(20, entry.avgNs());
        assertEquals(30, entry.maxNs());
    }

    @Test
    void disabledProfilerIgnoresSamples() {
        ScopeProfiler.setEnabled(false);
        long token = ScopeProfiler.begin();
        assertEquals(ScopeProfiler.DISABLED, token);
        ScopeProfiler.end("a", token);
        ScopeProfiler.record("a", 10);

        assertFalse(ScopeProfiler.isEnabled());
        assertTrue(ScopeProfiler.snapshot().isEmpty());
    }

    @Test
    void beginEndRecordsOneCall() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.end("scope", ScopeProfiler.begin());

        List<ScopeProfiler.Entry> entries = ScopeProfiler.snapshot();
        assertEquals(1, entries.size());
        assertEquals(1, entries.get(0).calls());
    }

    @Test
    void enablingResetsStats() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("a", 10);
        ScopeProfiler.setEnabled(false);
        ScopeProfiler.setEnabled(true);

        assertTrue(ScopeProfiler.snapshot().isEmpty());
    }

    @Test
    void snapshotSortedByMaxDescending() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("fast", 5);
        ScopeProfiler.record("slow", 50);
        ScopeProfiler.record("medium", 25);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.snapshot();
        assertEquals("slow", entries.get(0).name());
        assertEquals("medium", entries.get(1).name());
        assertEquals("fast", entries.get(2).name());
    }

    @Test
    void equalMaxSortedByName() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("b", 10);
        ScopeProfiler.record("a", 10);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.snapshot();
        assertEquals("a", entries.get(0).name());
        assertEquals("b", entries.get(1).name());
    }

    @Test
    void negativeSampleIsIgnoredWithoutCreatingEntry() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("bad", -1);

        assertTrue(ScopeProfiler.snapshot().isEmpty());
    }

    @Test
    void enablingWhenAlreadyEnabledKeepsStats() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("a", 10);
        ScopeProfiler.setEnabled(true);

        assertEquals(1, ScopeProfiler.snapshot().size());
    }

    @Test
    void resetWhileScopeRunningDropsSample() {
        ScopeProfiler.setEnabled(true);
        long token = ScopeProfiler.begin();
        ScopeProfiler.reset();
        ScopeProfiler.end("stale", token);

        assertTrue(ScopeProfiler.snapshot().isEmpty());
    }

    @Test
    void disablingMidScopeDropsSample() {
        ScopeProfiler.setEnabled(true);
        long token = ScopeProfiler.begin();
        ScopeProfiler.setEnabled(false);
        ScopeProfiler.end("a", token);

        assertTrue(ScopeProfiler.snapshot().isEmpty());
    }

    @Test
    void resetClearsEntries() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("a", 10);
        ScopeProfiler.reset();

        assertTrue(ScopeProfiler.snapshot().isEmpty());
    }

    @Test
    void averageTruncates() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("a", 1);
        ScopeProfiler.record("a", 2);

        assertEquals(1, ScopeProfiler.snapshot().get(0).avgNs());
    }

    @Test
    void snapshotReturnsIndependentList() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("a", 1);
        List<ScopeProfiler.Entry> first = ScopeProfiler.snapshot();
        first.clear();

        assertEquals(1, ScopeProfiler.snapshot().size());
    }

    @Test
    void groupedSnapshotKeepsPairedScopesAdjacent() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("gpu.sor", 100);
        ScopeProfiler.record("cpu.sor", 5);
        ScopeProfiler.record("gpu.thermal", 50);
        ScopeProfiler.record("cpu.thermal", 3);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.groupedSnapshot();
        assertEquals("cpu.sor", entries.get(0).name());
        assertEquals("gpu.sor", entries.get(1).name());
        assertEquals("cpu.thermal", entries.get(2).name());
        assertEquals("gpu.thermal", entries.get(3).name());
    }

    @Test
    void groupedSnapshotOrdersGroupsBySlowestMember() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("cpu.tickTotal", 10);
        ScopeProfiler.record("gpu.thermal", 50);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.groupedSnapshot();
        assertEquals("gpu.thermal", entries.get(0).name());
        assertEquals("cpu.tickTotal", entries.get(1).name());
    }

    @Test
    void groupedSnapshotTiesOrderedByGroupKey() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("gpu.b", 10);
        ScopeProfiler.record("cpu.b", 10);
        ScopeProfiler.record("gpu.a", 10);
        ScopeProfiler.record("cpu.a", 10);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.groupedSnapshot();
        assertEquals(List.of("cpu.a", "gpu.a", "cpu.b", "gpu.b"),
                entries.stream().map(ScopeProfiler.Entry::name).toList());
    }

    @Test
    void groupedSnapshotOfEmptyStatsIsEmpty() {
        ScopeProfiler.setEnabled(true);

        assertTrue(ScopeProfiler.groupedSnapshot().isEmpty());
    }

    @Test
    void formatDumpMatchesGroupedOverlayTable() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("gpu.thermal", 50);
        ScopeProfiler.record("cpu.thermal", 3);
        ScopeProfiler.record("cpu.tickTotal", 10);

        String expected = """
                NAME           MIN(ns)  AVG(ns)  MAX(ns)  CALLS
                cpu.thermal          3        3        3      1
                gpu.thermal         50       50       50      1
                cpu.tickTotal       10       10       10      1
                """;
        assertEquals(expected, ScopeProfiler.formatDump(0));
    }

    @Test
    void formatDumpIncludesDroppedGpuQueries() {
        ScopeProfiler.setEnabled(true);
        ScopeProfiler.record("cpu.a", 1);

        String dump = ScopeProfiler.formatDump(7);
        assertTrue(dump.startsWith("NAME   MIN(ns)  AVG(ns)  MAX(ns)  CALLS\ndropped GPU queries: 7\n"));
    }

    @Test
    void profilerDumpPathUsesDayMonthYear() {
        Path path = Debug.profilerDumpPath(Path.of("/work"), LocalDate.of(2026, 12, 24));
        assertEquals(Path.of("/work/tmp/dumps/profile_24_12_2026.txt"), path);
    }

    @Test
    void scopeStartedAfterResetIsRecorded() {
        ScopeProfiler.setEnabled(true);
        long stale = ScopeProfiler.begin();
        ScopeProfiler.reset();
        long fresh = ScopeProfiler.begin();
        ScopeProfiler.end("fresh", fresh);
        ScopeProfiler.end("stale", stale);

        List<ScopeProfiler.Entry> entries = ScopeProfiler.snapshot();
        assertEquals(1, entries.size());
        assertEquals("fresh", entries.get(0).name());
    }
}
