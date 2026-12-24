package core.util;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Lightweight named-scope profiler collecting min/avg/max/calls statistics.
 *
 * <p>Disabled by default: {@link #begin()} returns {@link #DISABLED} and
 * {@link #end(String, long)} does nothing, so an instrumented scope costs a single
 * volatile read while the profiler is off. Enabled from the debug overlay (F3+D);
 * enabling clears previous stats.
 *
 * <p>CPU scopes and GPU timer-query results ({@link core.g2d.GpuTimer}) feed the same
 * entries, so a dump shows them side by side. Names are free-form; a prefix such as
 * {@code cpu.} / {@code gpu.} keeps them grouped.
 */
public final class ScopeProfiler {
    /** Token returned by {@link #begin()} when profiling is off. */
    public static final long DISABLED = Long.MIN_VALUE;

    // A begin() token packs the current epoch into the high byte and nanoTime into the
    // low 56 bits. reset() bumps the epoch, so a scope straddling a reset is discarded
    // instead of polluting fresh stats. 56 bits of ns is ~2.2 years, far beyond a scope.
    private static final int TIME_BITS = 56;
    private static final long TIME_MASK = (1L << TIME_BITS) - 1;
    private static final int EPOCH_MASK = 0xFF;

    /** Immutable view of one entry, ready for display. */
    public record Entry(String name, long calls, long minNs, long avgNs, long maxNs) {
    }

    private static final class Stat {
        final String name;
        long calls;
        long totalNs;
        long minNs = Long.MAX_VALUE;
        long maxNs;

        Stat(String name) {
            this.name = name;
        }

        void record(long ns) {
            calls++;
            totalNs += ns;
            if (ns < minNs) {
                minNs = ns;
            }
            if (ns > maxNs) {
                maxNs = ns;
            }
        }

        Entry snapshot() {
            long min = calls == 0 ? 0 : minNs;
            long avg = calls == 0 ? 0 : totalNs / calls;
            return new Entry(name, calls, min, avg, maxNs);
        }
    }

    private static final Object LOCK = new Object();
    private static final Object2ObjectOpenHashMap<String, Stat> STATS = new Object2ObjectOpenHashMap<>();
    private static volatile boolean enabled;
    private static volatile int epoch;

    private ScopeProfiler() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean on) {
        if (on && !enabled) {
            reset();
        }
        enabled = on;
    }

    public static void toggle() {
        setEnabled(!enabled);
    }

    /** Current stats epoch; results from queries issued in an older epoch are stale. */
    public static int epoch() {
        return epoch & EPOCH_MASK;
    }

    public static void reset() {
        // The epoch bump and the clear must be atomic for record(): otherwise a scope
        // that started in the new epoch could record before the clear and be wiped.
        synchronized (LOCK) {
            epoch++;
            STATS.clear();
        }
    }

    /** Starts a CPU scope. Pair with {@link #end(String, long)} in a finally block. */
    public static long begin() {
        if (!enabled) {
            return DISABLED;
        }
        return ((long) (epoch & EPOCH_MASK) << TIME_BITS) | (System.nanoTime() & TIME_MASK);
    }

    public static void end(String name, long token) {
        if (token == DISABLED) {
            return;
        }
        long elapsed = (System.nanoTime() - token) & TIME_MASK;
        record(name, elapsed, (int) (token >>> TIME_BITS));
    }

    /** Records one sample (CPU elapsed or GPU timer-query result). */
    public static void record(String name, long ns) {
        record(name, ns, epoch & EPOCH_MASK);
    }

    /**
     * Records one sample only if {@code expectedEpoch} is still current. The epoch is
     * checked under the same lock that reset() clears the stats with, so a sample that
     * straddles a reset can never land in the fresh stats.
     */
    public static void record(String name, long ns, int expectedEpoch) {
        if (!enabled || ns < 0) {
            return;
        }
        synchronized (LOCK) {
            if (expectedEpoch != (epoch & EPOCH_MASK)) {
                return;
            }
            STATS.computeIfAbsent(name, Stat::new).record(ns);
        }
    }

    /** Snapshot of all entries, slowest max first. */
    public static List<Entry> snapshot() {
        synchronized (LOCK) {
            List<Entry> out = new ArrayList<>(STATS.size());
            for (Stat stat : STATS.values()) {
                out.add(stat.snapshot());
            }
            out.sort(Comparator.comparingLong(Entry::maxNs).reversed().thenComparing(Entry::name));
            return out;
        }
    }

    /**
     * Like {@link #snapshot()} but keeps entries sharing the name suffix after the first
     * dot together (e.g. {@code cpu.sor} and {@code gpu.sor}). Groups are ordered by
     * their slowest member, members alphabetically, so paired CPU/GPU rows are adjacent.
     */
    public static List<Entry> groupedSnapshot() {
        List<Entry> rows = snapshot();
        Object2ObjectOpenHashMap<String, List<Entry>> groups = new Object2ObjectOpenHashMap<>();
        for (Entry row : rows) {
            groups.computeIfAbsent(groupKey(row.name()), key -> new ArrayList<>()).add(row);
        }
        List<List<Entry>> ordered = new ArrayList<>(groups.values());
        ordered.sort(Comparator
                .comparingLong((List<Entry> group) -> group.stream().mapToLong(Entry::maxNs).max().orElse(0L))
                .reversed()
                .thenComparing(group -> groupKey(group.get(0).name())));
        List<Entry> out = new ArrayList<>(rows.size());
        for (List<Entry> group : ordered) {
            group.sort(Comparator.comparing(Entry::name));
            out.addAll(group);
        }
        return out;
    }

    /** Group key of a scope name: everything after the first dot ({@code cpu.sor -> sor}). */
    public static String groupKey(String name) {
        int dot = name.indexOf('.');
        return dot >= 0 ? name.substring(dot + 1) : name;
    }

    /**
     * Text table matching the F3+D overlay: NAME | MIN(ns) | AVG(ns) | MAX(ns) | CALLS,
     * grouped and ordered like {@link #groupedSnapshot()}. Unlike the overlay, never
     * truncates rows or names to fit the viewport.
     */
    public static String formatDump(long droppedGpuQueries) {
        List<Entry> rows = groupedSnapshot();
        String[] header = {"NAME", "MIN(ns)", "AVG(ns)", "MAX(ns)", "CALLS"};
        int columnCount = header.length;
        int[] widths = new int[columnCount];
        for (int i = 0; i < columnCount; i++) {
            widths[i] = header[i].length();
        }
        String[][] cells = new String[rows.size()][];
        for (int r = 0; r < rows.size(); r++) {
            Entry row = rows.get(r);
            String[] line = {
                    row.name(),
                    Long.toString(row.minNs()),
                    Long.toString(row.avgNs()),
                    Long.toString(row.maxNs()),
                    Long.toString(row.calls())
            };
            cells[r] = line;
            for (int i = 0; i < columnCount; i++) {
                widths[i] = Math.max(widths[i], line[i].length());
            }
        }

        StringBuilder out = new StringBuilder();
        appendDumpRow(out, header, widths);
        if (droppedGpuQueries > 0) {
            out.append("dropped GPU queries: ").append(droppedGpuQueries).append('\n');
        }
        for (String[] line : cells) {
            appendDumpRow(out, line, widths);
        }
        return out.toString();
    }

    private static void appendDumpRow(StringBuilder out, String[] cells, int[] widths) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.append("  ");
            }
            String cell = cells[i];
            int pad = widths[i] - cell.length();
            if (i == 0) {
                out.append(cell).append(" ".repeat(pad));
            } else {
                out.append(" ".repeat(pad)).append(cell);
            }
        }
        out.append('\n');
    }
}
