package core.World;

import java.util.Arrays;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import core.Global;
import core.content.blocks.Block;
import core.util.BatchScope;

import static org.junit.jupiter.api.Assertions.*;

/// Проверки герметичности TemperatureMap для формы «+» без центрального блока.
///
/// Стены строятся только из блоков с ThermalConductivity == 0 (simpleHeatInsulator),
/// чтобы исключить обычную теплопроводность через стены и проверять именно перенос
/// давлением/ветром/адвекцией. Внутри (в центре «+») стартуют 0°C, нулевое давление и
/// нулевой ветер; снаружи — агрессивное поле 200°C, давление 100 и ветер (4, 3).
@Execution(ExecutionMode.SAME_THREAD) // TemperatureMap хранит состояние в статических полях
final class TemperatureMapLeakTests {
    private static final int SIZE = 96;
    private static final int CX = SIZE / 2;
    private static final int CY = SIZE / 2;

    private static final float OUTSIDE_TEMP = 200f;
    private static final float OUTSIDE_PRESSURE = 100f;
    private static final float OUTSIDE_VX = 4f;
    private static final float OUTSIDE_VY = 3f;
    private static final float INSIDE_TEMP = 0f;

    private static final int TICKS = 60;

    private static Block insulator;

    @BeforeAll
    static void setUp() {
        TemperatureMapDebug.initHeadless();
        insulator = Global.content.blockById("simpleHeatInsulator");
        assertEquals(Block.Type.SOLID, insulator.type);
        assertEquals(0f, insulator.thermalConductivity, 0f, "insulator must have zero thermal conductivity");
    }

    private record Result(float maxTempDeviation, float maxPressure, float maxWind,
                          float finalProbeTemp, float finalProbePressure, float finalProbeWind) {}

    private static Result runScenario(World w, int probeX, int probeY, int... walls) {
        // walls: flat list x0,y0,x1,y1...
        for (int i = 0; i < walls.length; i += 2) {
            w.set(walls[i], walls[i + 1], insulator, false);
        }
        assertNotEquals(Block.Type.SOLID, w.getBlock(CX, CY).type, "center must stay air (no block in '+' center)");

        TemperatureMapDebug.initHeadlessTemperatureMap();

        float[] temps = TemperatureMap.getTemps();
        float[] density = TemperatureMap.getDensity();
        float[] vx = TemperatureMap.getVx();
        float[] vy = TemperatureMap.getVy();

        Arrays.fill(temps, OUTSIDE_TEMP);
        Arrays.fill(density, OUTSIDE_PRESSURE);
        Arrays.fill(vx, OUTSIDE_VX);
        Arrays.fill(vy, OUTSIDE_VY);

        // Стены и всё твёрдое — холодные, без начального ветра/давления.
        for (int y = 0; y < w.sizeY; y++) {
            for (int x = 0; x < w.sizeX; x++) {
                if (w.getBlock(x, y).type == Block.Type.SOLID) {
                    int idx = TemperatureMap.pos2index(x, y);
                    temps[idx] = INSIDE_TEMP;
                    density[idx] = 0f;
                    vx[idx] = 0f;
                    vy[idx] = 0f;
                }
            }
        }

        int center = TemperatureMap.pos2index(CX, CY);
        temps[center] = INSIDE_TEMP;
        density[center] = 0f;
        vx[center] = 0f;
        vy[center] = 0f;

        float maxTempDev = 0f;
        float maxPressure = 0f;
        float maxWind = 0f;

        try (BatchScope scope = new BatchScope(w.genPool)) {
            for (int tick = 0; tick < TICKS; tick++) {
                TemperatureMap.update(scope);
                scope.awaitAll();

                // swapTemps/swapVx/swapVy меняют массивы местами, поэтому берём актуальные ссылки.
                float[] curTemps = TemperatureMap.getTemps();
                float[] curDensity = TemperatureMap.getDensity();
                float[] curVx = TemperatureMap.getVx();
                float[] curVy = TemperatureMap.getVy();

                maxTempDev = Math.max(maxTempDev, Math.abs(curTemps[center] - INSIDE_TEMP));
                maxPressure = Math.max(maxPressure, Math.abs(curDensity[center]));
                maxWind = Math.max(maxWind, (float) Math.hypot(curVx[center], curVy[center]));
            }
        }

        int probe = TemperatureMap.pos2index(probeX, probeY);
        float[] finalTemps = TemperatureMap.getTemps();
        float[] finalDensity = TemperatureMap.getDensity();
        float[] finalVx = TemperatureMap.getVx();
        float[] finalVy = TemperatureMap.getVy();
        float probeWind = (float) Math.hypot(finalVx[probe], finalVy[probe]);
        return new Result(maxTempDev, maxPressure, maxWind,
                finalTemps[probe], finalDensity[probe], probeWind);
    }

    private static void assertNoLeak(Result r) {
        float tempNoise = TemperatureMap.SLEEP_TEMP_THRESHOLD;
        float pressureNoise = TemperatureMap.SLEEP_PRESSURE_THRESHOLD;
        float windNoise = TemperatureMap.SLEEP_VELOCITY_THRESHOLD;

        assertTrue(r.maxTempDeviation() <= tempNoise,
                () -> "temperature leaked into '+' cavity: max deviation=" + r.maxTempDeviation()
                        + " > noise=" + tempNoise);
        assertTrue(r.maxPressure() <= pressureNoise,
                () -> "pressure leaked into '+' cavity: max=" + r.maxPressure()
                        + " > noise=" + pressureNoise);
        assertTrue(r.maxWind() <= windNoise,
                () -> "wind leaked into '+' cavity: max=" + r.maxWind()
                        + " > noise=" + windNoise);

        // Контроль осмысленности теста: снаружи сигнал обязан быть выше шума.
        assertTrue(Math.abs(r.finalProbeTemp() - INSIDE_TEMP) > tempNoise,
                () -> "outside temperature probe is too weak: " + r.finalProbeTemp());
        assertTrue(Math.abs(r.finalProbePressure()) > pressureNoise,
                () -> "outside pressure probe is too weak: " + r.finalProbePressure());
        assertTrue(r.finalProbeWind() > windNoise,
                () -> "outside wind probe is too weak: " + r.finalProbeWind());
    }

    @Test
    void plusWithoutCenterBlocksPressureWindAndHeat() {
        World w = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 1);
        Result r = runScenario(w, CX + 12, CY,
                CX, CY + 1,   // north
                CX, CY - 1,   // south
                CX - 1, CY,   // west
                CX + 1, CY);  // east
        assertNoLeak(r);
    }

    @Test
    void largePlusWithoutCenterBlocksPressureWindAndHeat() {
        World w = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 2);
        int arm = 4;
        int[] walls = new int[4 * arm * 2];
        int k = 0;
        for (int d = 1; d <= arm; d++) {
            walls[k++] = CX;     walls[k++] = CY + d;
            walls[k++] = CX;     walls[k++] = CY - d;
            walls[k++] = CX - d; walls[k++] = CY;
            walls[k++] = CX + d; walls[k++] = CY;
        }
        Result r = runScenario(w, CX + 14, CY, walls);
        assertNoLeak(r);
    }

    @Test
    void boxRingWithoutCenterBlocksPressureWindAndHeat() {
        World w = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 3);
        Result r = runScenario(w, CX + 12, CY,
                CX - 1, CY - 1, CX, CY - 1, CX + 1, CY - 1,
                CX - 1, CY,                 CX + 1, CY,
                CX - 1, CY + 1, CX, CY + 1, CX + 1, CY + 1);
        assertNoLeak(r);
    }

    @Test
    void openPlusMissingNorthArmLeaksIntoCavity() {
        // Негативный контроль: убираем одну стенку — сигналы обязаны пройти внутрь,
        // иначе тест выше мог бы проходить тривиально.
        World w = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 4);
        Result r = runScenario(w, CX + 12, CY,
                CX, CY - 1,   // south
                CX - 1, CY,   // west
                CX + 1, CY);  // east (north missing)

        float tempNoise = TemperatureMap.SLEEP_TEMP_THRESHOLD;
        float pressureNoise = TemperatureMap.SLEEP_PRESSURE_THRESHOLD;
        float windNoise = TemperatureMap.SLEEP_VELOCITY_THRESHOLD;

        assertTrue(r.maxTempDeviation() > tempNoise,
                () -> "expected temperature leak through open side, got " + r.maxTempDeviation());
        assertTrue(r.maxPressure() > pressureNoise,
                () -> "expected pressure leak through open side, got " + r.maxPressure());
        assertTrue(r.maxWind() > windNoise,
                () -> "expected wind leak through open side, got " + r.maxWind());
    }

    @Test
    void straightWallDoesNotSealCavity() {
        // Негативный контроль формы: прямая стенка не является замкнутой, утечка обязана быть.
        World w = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 5);
        Result r = runScenario(w, CX + 12, CY,
                CX, CY + 1, CX, CY + 2, CX, CY + 3);
        assertTrue(r.maxTempDeviation() > TemperatureMap.SLEEP_TEMP_THRESHOLD);
        assertTrue(r.maxPressure() > TemperatureMap.SLEEP_PRESSURE_THRESHOLD);
        assertTrue(r.maxWind() > TemperatureMap.SLEEP_VELOCITY_THRESHOLD);
    }

    @Test
    void explosionPressureSpikeDoesNotLeakIntoPlusCavity() {
        // "Взрыв": в спокойном мире снаружи мгновенно поднимаем давление и температуру
        // в компактной области. Ударная волна обязана быть видна снаружи, но не внутри «+».
        World w = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 6);
        w.set(CX, CY + 1, insulator, false);
        w.set(CX, CY - 1, insulator, false);
        w.set(CX - 1, CY, insulator, false);
        w.set(CX + 1, CY, insulator, false);

        TemperatureMapDebug.initHeadlessTemperatureMap();

        float[] temps = TemperatureMap.getTemps();
        float[] density = TemperatureMap.getDensity();
        float[] vx = TemperatureMap.getVx();
        float[] vy = TemperatureMap.getVy();

        Arrays.fill(temps, 0f);
        Arrays.fill(density, 0f);
        Arrays.fill(vx, 0f);
        Arrays.fill(vy, 0f);

        int ex = CX + 7;
        int ey = CY + 7;
        int radius = 2;
        for (int y = ey - radius; y <= ey + radius; y++) {
            for (int x = ex - radius; x <= ex + radius; x++) {
                if (!w.inBounds(x, y) || w.getBlock(x, y).type == Block.Type.SOLID) {
                    continue;
                }
                int idx = TemperatureMap.pos2index(x, y);
                temps[idx] = 300f;
                density[idx] = 500f;
            }
        }
        TemperatureMap.markAreaActive(ex, ey, radius + 2);

        int center = TemperatureMap.pos2index(CX, CY);
        assertNotEquals(Block.Type.SOLID, w.getBlock(CX, CY).type);
        assertEquals(0f, temps[center], 0f);
        assertEquals(0f, density[center], 0f);

        float tempNoise = TemperatureMap.SLEEP_TEMP_THRESHOLD;
        float pressureNoise = TemperatureMap.SLEEP_PRESSURE_THRESHOLD;
        float windNoise = TemperatureMap.SLEEP_VELOCITY_THRESHOLD;

        float maxInsideTemp = 0f;
        float maxInsidePressure = 0f;
        float maxInsideWind = 0f;
        float maxProbePressure = 0f;
        float maxProbeWind = 0f;
        int probe = TemperatureMap.pos2index(ex + 1, ey);

        try (BatchScope scope = new BatchScope(w.genPool)) {
            for (int tick = 0; tick < TICKS; tick++) {
                TemperatureMap.update(scope);
                scope.awaitAll();

                // swapTemps/swapVx/swapVy меняют массивы местами — перечитываем актуальные.
                float[] curTemps = TemperatureMap.getTemps();
                float[] curDensity = TemperatureMap.getDensity();
                float[] curVx = TemperatureMap.getVx();
                float[] curVy = TemperatureMap.getVy();

                maxInsideTemp = Math.max(maxInsideTemp, Math.abs(curTemps[center]));
                maxInsidePressure = Math.max(maxInsidePressure, Math.abs(curDensity[center]));
                maxInsideWind = Math.max(maxInsideWind, (float) Math.hypot(curVx[center], curVy[center]));

                maxProbePressure = Math.max(maxProbePressure, Math.abs(curDensity[probe]));
                maxProbeWind = Math.max(maxProbeWind, (float) Math.hypot(curVx[probe], curVy[probe]));
            }
        }

        assertTrue(maxInsideTemp <= tempNoise,
                "explosion temperature leaked into '+' cavity: " + maxInsideTemp + " > " + tempNoise);
        assertTrue(maxInsidePressure <= pressureNoise,
                "explosion pressure leaked into '+' cavity: " + maxInsidePressure + " > " + pressureNoise);
        assertTrue(maxInsideWind <= windNoise,
                "explosion wind leaked into '+' cavity: " + maxInsideWind + " > " + windNoise);

        // Взрыв должен быть реальным: снаружи волна давления/ветра выше шума.
        assertTrue(maxProbePressure > pressureNoise,
                "explosion pressure probe too weak: " + maxProbePressure);
        assertTrue(maxProbeWind > windNoise,
                "explosion wind probe too weak: " + maxProbeWind);
    }
}
