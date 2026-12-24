package core.graphic.effects;

import core.Time;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HeatHazeHoldRoundingTests {
    private static final float HOLD_TAU_SECONDS = 0.6f;

    @Test
    void quantizeRateClampsAndRounds() {
        assertEquals(0, HeatHazePost.quantizeRate(-1f));
        assertEquals(0, HeatHazePost.quantizeRate(Float.NaN));
        assertEquals(HeatHazePost.RATE_SCALE, HeatHazePost.quantizeRate(2f));
        assertEquals((short) Math.round(0.5f * HeatHazePost.RATE_SCALE), HeatHazePost.quantizeRate(0.5f));
    }

    @Test
    void holdDecayRoundingMatchesFloatReferenceAtCommonFrameRates() {
        // Time.delta измеряется в тиках 1/60 с: 60, 120, 240 и 1000 FPS.
        float[] frameTicks = {1f, 0.5f, 0.25f, 0.06f};
        for (float dtTicks : frameTicks) {
            float decay = (float) Math.exp(-(dtTicks / Time.ONE_SECOND) / HOLD_TAU_SECONDS);
            float reference = 1f;
            short quantized = HeatHazePost.quantizeRate(reference);
            float maxError = 0f;
            float quantizationBound = 0.5f / (HeatHazePost.RATE_SCALE * (1f - decay))
                    + 1f / HeatHazePost.RATE_SCALE;
            for (int frame = 0; frame < 6000; frame++) {
                reference *= decay;
                quantized = HeatHazePost.decayRate(quantized, decay);
                float decoded = quantized * HeatHazePost.INV_RATE_SCALE;
                maxError = Math.max(maxError, Math.abs(decoded - reference));
            }
            assertTrue(maxError <= quantizationBound,
                    "dtTicks=" + dtTicks + " maxError=" + maxError + " bound=" + quantizationBound);
            assertTrue(quantized <= HeatHazePost.VIS_CUT_Q,
                    "hold stuck above VIS_CUT: dtTicks=" + dtTicks + " q=" + quantized
                            + " cutQ=" + HeatHazePost.VIS_CUT_Q);
        }
    }

    @Test
    void repeatedInputIntensityStaysWithinQuantizationBound() {
        float dtTicks = 0.25f; // 240 FPS
        float decay = (float) Math.exp(-(dtTicks / Time.ONE_SECOND) / HOLD_TAU_SECONDS);
        float bound = 0.5f / (HeatHazePost.RATE_SCALE * (1f - decay)) + 1f / HeatHazePost.RATE_SCALE;
        float reference = 0f;
        short quantized = 0;
        float maxError = 0f;
        for (int frame = 0; frame < 4000; frame++) {
            float input = switch (frame % 113) {
                case 0 -> 0.9f;
                case 40 -> 0.35f;
                case 80 -> 0.15f;
                default -> 0f;
            };
            reference = Math.max(input, reference * decay);
            short next = HeatHazePost.quantizeRate(input);
            short held = HeatHazePost.decayRate(quantized, decay);
            quantized = (short) Math.max(next, held);
            float decoded = quantized * HeatHazePost.INV_RATE_SCALE;
            maxError = Math.max(maxError, Math.abs(decoded - reference));
        }
        assertTrue(maxError <= bound,
                "maxError=" + maxError + " bound=" + bound);
    }
}
