package core.util;

import java.util.Arrays;

public class FrameTimeProfiler {
    private final float[] frameTimes;
    private final float[] scratch;
    private int head = 0;
    private int count = 0;
    private final int maxSamples;

    public FrameTimeProfiler(int maxSamples) {
        if (maxSamples <= 0) {
            throw new IllegalArgumentException("maxSamples must be positive: " + maxSamples);
        }
        this.maxSamples = maxSamples;
        this.frameTimes = new float[maxSamples];
        this.scratch = new float[maxSamples];
    }

    public void addFrameTime(float dtSecs) {
        frameTimes[head] = dtSecs * 1000f;
        head = (head + 1) % maxSamples;
        if (count < maxSamples) {
            count++;
        }
    }

    public int maxSamples() { return maxSamples; }

    public int sampleCount() { return count; }

    public float getSample(int index) {
        return frameTimes[(head + index) % maxSamples];
    }

    /**
     * Nearest-rank percentile over collected samples ({@code p} in [0, 1]), in milliseconds.
     * Returns 0 when no samples have been recorded yet.
     */
    public float percentileMs(float p) {
        int n = count;
        if (n == 0) {
            return 0f;
        }
        System.arraycopy(frameTimes, 0, scratch, 0, n);
        Arrays.sort(scratch, 0, n);
        float clamped = Math.clamp(p, 0f, 1f);
        int rank = (int) Math.ceil(clamped * n) - 1;
        if (rank < 0) {
            rank = 0;
        } else if (rank >= n) {
            rank = n - 1;
        }
        return scratch[rank];
    }

    public float p99Ms() {
        return percentileMs(0.99f);
    }
}
