package core.World;

import core.content.blocks.Block;
import core.math.MathUtil;
import core.util.BatchScope;
import core.util.FixedBitset;
import core.util.ScopeProfiler;

import static core.Global.*;
import static core.World.TemperatureMap.*;
import static core.math.MathUtil.fma;

/**
 * CPU-хост симуляции TemperatureMap: шаг распространения тепла/давления/ветра
 * на CPU.
 */
public final class TherMapCpu {
    private float[] tempsNext;
    private float[] vxNext;
    private float[] vyNext;

    TherMapCpu() {
    }

    void ensureFallbackBuffers() {
        ensureCpuMirrorBuffers();
        // Back-буферы инициализируем копией фронта: чанки, которые ни разу не
        // участвовали в тике, иначе чередовали бы валидный снимок с нулями.
        if (tempsNext == null) {
            tempsNext = TemperatureMap.temps.clone();
        }
        if (vxNext == null) {
            vxNext = TemperatureMap.vx.clone();
        }
        if (vyNext == null) {
            vyNext = TemperatureMap.vy.clone();
        }
    }

    boolean hasBackBuffers() {
        return tempsNext != null && vxNext != null && vyNext != null;
    }

    void addTempBack(int idx, float temp) {
        if (tempsNext != null) {
            tempsNext[idx] += temp;
        }
    }

    void addTempBackRange(int startIdx, int count, float delta) {
        float[] back = tempsNext;
        if (back == null) {
            return;
        }
        for (int i = startIdx; i < startIdx + count; i++) {
            back[i] += delta;
        }
    }

    void setTempBack(int idx, float temp) {
        if (tempsNext != null) {
            tempsNext[idx] = temp;
        }
    }

    void update(BatchScope scope, boolean simplifyThisFrame, int currentParity, boolean fallback) {
        ensureFallbackBuffers();

        // CPU solve: either the fallback after a failed GPU tick or the whole tick in CPU
        // mode. No try/finally: an exception aborts the tick anyway (runTick catches it)
        // and only this sample is lost; cpu.tickTotal still records the attempt.
        String simulateScope = fallback ? "cpu.simulateFallback" : "cpu.simulate";
        long profSimulate = ScopeProfiler.begin();

        int shift = chunkShift;
        int mask = (1 << shift) - 1;
        float grav = USE_GRAVITY ? GRAVITY_STRENGTH : 0f;
        boolean simpleVAdvection = USE_SIMPLE_VELOCITY_ADVECTION;
        boolean noVelDiffusion = DISABLE_VELOCITY_DIFFUSION;

        recomputeSunFactors();

        boolean simplifyThermal = simplifyThisFrame && SIMPLIFY_THERMAL;
        int thermalParity = simplifyThermal ? currentParity : -1;
        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(0, cy << shift);
                int endY = Math.min(WORLD_HEIGHT, (cy + 1) << shift);

                for (int y = startY; y < endY; y++) {
                    int yRow = y * WORLD_WIDTH;
                    int yRowD = (y - 1) * WORLD_WIDTH;
                    int yRowU = (y + 1) * WORLD_WIDTH;
                    for (int x = startX; x < endX; x++) {
                        int wx = wrapX(x);
                        int idx = yRow + wx;

                        int leftX = wrapX(x - 1);
                        int rightX = wrapX(x + 1);
                        int idxL = yRow + leftX;
                        int idxR = yRow + rightX;

                        boolean cellThermalSimplified = simplifyThermal && ((x + y) & 1) == thermalParity;

                        boolean isSolidA = FixedBitset.isSet(blockSolid, idx);
                        float capA = capProp[idx] * CAPACITY_SCALE;
                        float condA = condRawProp[idx];
                        float tempA = temps[idx];
                        float totalFlux = 0f;

                        if (!cellThermalSimplified) {
                            totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxL], capProp[idxL] * CAPACITY_SCALE) * (temps[idxL] - tempA);
                            totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxR], capProp[idxR] * CAPACITY_SCALE) * (temps[idxR] - tempA);

                            if (y >= 1) {
                                int idxD = (y - 1) * WORLD_WIDTH + wx;
                                totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxD], capProp[idxD] * CAPACITY_SCALE) * (temps[idxD] - tempA);
                            } else {
                                totalFlux -= COND_GROUND * tempA;
                            }
                            if (y + 1 < WORLD_HEIGHT) {
                                int idxU = (y + 1) * WORLD_WIDTH + wx;
                                totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxU], capProp[idxU] * CAPACITY_SCALE) * (temps[idxU] - tempA);
                            } else {
                                totalFlux -= COND_SKY * tempA;
                            }

                            if (USE_COOLING) {
                                float heightFraction = (float) y / (WORLD_HEIGHT - 1);
                                totalFlux -= COOLING_SLOPE * heightFraction * tempA;
                            }
                        }

                        float currentT = cellThermalSimplified ? tempA : fma(totalFlux * DT, 1f / capA, tempA);
                        if (y == WORLD_HEIGHT - 1) {
                            currentT = 0f;
                        }

                        if (USE_ATMOSPHERIC_COOLING && !isSolidA && y >= world.surfaces[wx]) {
                            float heightFraction = (float) y / (WORLD_HEIGHT - 1);
                            float heightFactor = heightFraction * heightFraction;
                            float coolingRate = ATMOSPHERIC_COOLING_RATE / (WORLD_HEIGHT / 1000.0f);
                            float cooling = coolingRate * heightFactor * (currentT - SPACE_TEMP) * DT;
                            currentT = Math.max(currentT - cooling, SPACE_TEMP);
                        }

                        if (isSolidA && y == world.surfaces[wx] - 1) {
                            Block block = resolveBlock(wx, y);
                            if (block == null) {
                                block = Block.AIR;
                            }

                            if (USE_RADIATIVE_COOLING) {
                                float emissivity = fromPercentByte(emisProp[idx]);
                                float T_kelvin = Math.max(currentT + 270.0f, 1.0f);
                                float T2 = T_kelvin * T_kelvin;
                                float T4 = T2 * T2;
                                float T_ref4 = RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF;
                                float normalized = T4 / T_ref4;
                                float cooling = RADIATIVE_COOLING_RATE * emissivity * normalized * DT;
                                currentT = Math.max(currentT - cooling, SPACE_TEMP);
                            }

                            if (USE_SOLAR_HEATING) {
                                float albedo = fromPercentByte(albedoProp[idx]);
                                float sunFactor = fromNormalizedByte(sunFactorW[x]);
                                float heatGain = SOLAR_FLUX * (1.0f - albedo) * sunFactor * DT;
                                float heatCapacity = Math.max((float)block.thermalCapacity * 1000.0f, 1.0f);
                                currentT += heatGain / heatCapacity;
                            }
                        }
                        tempsNext[idx] = currentT;

                        if (FixedBitset.isSet(boundaryMask, idx)) {
                            vxNext[idx] = 0;
                            vyNext[idx] = 0;
                            if (Math.abs(currentT) > SLEEP_TEMP_THRESHOLD) {
                                int currCx = x >> shift;
                                int currCy = y >> shift;
                                markChunkActive(currCx, currCy);
                                if (Math.abs(currentT) > CHUNK_SPREAD_TEMP_THRESHOLD) {
                                    int prevCx = (currCx - 1 + chunksX) % chunksX;
                                    int nextCx = (currCx + 1) % chunksX;
                                    if ((x & mask) == 0) {
                                        markChunkActive(prevCx, currCy);
                                    }
                                    if ((x & mask) == mask) {
                                        markChunkActive(nextCx, currCy);
                                    }
                                    if ((y & mask) == 0) {
                                        markChunkActive(currCx, currCy - 1);
                                    }
                                    if ((y & mask) == mask) {
                                        markChunkActive(currCx, currCy + 1);
                                    }
                                }
                            }
                            continue;
                        }

                        float nextVx;
                        float nextVy;
                        if (noVelDiffusion) {
                            nextVx = vx[idx] * DAMPING;
                            nextVy = fma(currentT, BUOYANCY_K, vy[idx]) * DAMPING;
                        } else {
                            float vxSum = vx[idx];
                            float vySum = vy[idx];
                            float vCount = 1f;
                            if (!FixedBitset.isSet(boundaryMask, idxL)) {
                                vxSum += vx[idxL] * VELOCITY_DIFFUSION;
                                vySum += vy[idxL] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (!FixedBitset.isSet(boundaryMask, idxR)) {
                                vxSum += vx[idxR] * VELOCITY_DIFFUSION;
                                vySum += vy[idxR] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (y > 0 && !FixedBitset.isSet(boundaryMask, yRowD + wx)) {
                                vxSum += vx[yRowD + wx] * VELOCITY_DIFFUSION;
                                vySum += vy[yRowD + wx] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (y < WORLD_HEIGHT - 1 && !FixedBitset.isSet(boundaryMask, yRowU + wx)) {
                                vxSum += vx[yRowU + wx] * VELOCITY_DIFFUSION;
                                vySum += vy[yRowU + wx] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            float invVCount = 1.0f / vCount;
                            nextVx = (vxSum * invVCount) * DAMPING;
                            nextVy = fma(currentT, BUOYANCY_K, vySum * invVCount) * DAMPING;
                        }
                        if (USE_GRAVITY) {
                            nextVy += grav;
                        }
                        if (y > 0 && FixedBitset.isSet(blockSolid, yRowD + wx) && nextVy < 0f) {
                            float fallSpeed = Math.abs(nextVy);
                            nextVy = 0f;
                            if (Math.abs(nextVx) >= VELOCITY_CUTOFF) {
                                float splashBoost = fallSpeed * 1.8f;
                                nextVx += Math.copySign(splashBoost, nextVx);
                            }
                        }

                        vxNext[idx] = nextVx;
                        vyNext[idx] = nextVy;

                        boolean isActive = Math.abs(currentT) > SLEEP_TEMP_THRESHOLD
                                || Math.abs(nextVx) > SLEEP_VELOCITY_THRESHOLD
                                || Math.abs(nextVy) > SLEEP_VELOCITY_THRESHOLD
                                || Math.abs(density[idx]) > SLEEP_PRESSURE_THRESHOLD;
                        if (isActive) {
                            int currCx = x >> shift;
                            int currCy = y >> shift;
                            markChunkActive(currCx, currCy);
                            float predTh = SLEEP_VELOCITY_THRESHOLD * PREDICT_VELOCITY_MULT;
                            int prevCx = (currCx - 1 + chunksX) % chunksX;
                            int nextCx = (currCx + 1) % chunksX;
                            if ((x & mask) == 0 && nextVx < -predTh) {
                                markChunkActive(prevCx, currCy);
                            }
                            if ((x & mask) == mask && nextVx > predTh) {
                                markChunkActive(nextCx, currCy);
                            }
                            if ((y & mask) == 0 && nextVy < -predTh) {
                                markChunkActive(currCx, currCy - 1);
                            }
                            if ((y & mask) == mask && nextVy > predTh) {
                                markChunkActive(currCx, currCy + 1);
                            }
                            if (Math.abs(currentT) > CHUNK_SPREAD_TEMP_THRESHOLD) {
                                if ((x & mask) == 0) {
                                    markChunkActive(prevCx, currCy);
                                }
                                if ((x & mask) == mask) {
                                    markChunkActive(nextCx, currCy);
                                }
                                if ((y & mask) == 0) {
                                    markChunkActive(currCx, currCy - 1);
                                }
                                if ((y & mask) == mask) {
                                    markChunkActive(currCx, currCy + 1);
                                }
                            }
                        }
                    }
                }
            }
        });

        swapTemps();
        swapVx();
        swapVy();

        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(0, cy << shift);
                int endY = Math.min(WORLD_HEIGHT, (cy + 1) << shift);

                int prevCx = (cx - 1 + chunksX) % chunksX;
                int nextCx = (cx + 1) % chunksX;

                for (int y = startY; y < endY; y++) {
                    int idx = y * WORLD_WIDTH + wrapX(startX);
                    if (!FixedBitset.isSet(boundaryMask, idx) &&
                            (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                    Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                    Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                        markChunkActive(prevCx, cy);
                        break;
                    }
                }
                int rightX = endX - 1;
                for (int y = startY; y < endY; y++) {
                    int idx = y * WORLD_WIDTH + wrapX(rightX);
                    if (!FixedBitset.isSet(boundaryMask, idx) &&
                            (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                    Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                    Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                        markChunkActive(nextCx, cy);
                        break;
                    }
                }
                if (startY > 0) {
                    for (int x = startX; x < endX; x++) {
                        int idx = startY * WORLD_WIDTH + wrapX(x);
                        if (!FixedBitset.isSet(boundaryMask, idx) &&
                                (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                        Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                        Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                            markChunkActive(cx, cy - 1);
                            break;
                        }
                    }
                }
                if (endY < WORLD_HEIGHT) {
                    int upY = endY - 1;
                    for (int x = startX; x < endX; x++) {
                        int idx = upY * WORLD_WIDTH + wrapX(x);
                        if (!FixedBitset.isSet(boundaryMask, idx) &&
                                (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                        Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                        Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                            markChunkActive(cx, cy + 1);
                            break;
                        }
                    }
                }
            }
        });

        int minCx = chunksX, maxCx = -1, minCy = chunksY, maxCy = -1;
        for (int i = 0; i < activeChunkCount; i++) {
            int packed = activeChunkIndices[i];
            int cx = packed >> 16;
            int cy = packed & 0xFFFF;
            minCx = Math.min(minCx, cx);
            maxCx = Math.max(maxCx, cx);
            minCy = Math.min(minCy, cy);
            maxCy = Math.max(maxCy, cy);
        }

        if (maxCx != -1) {
            int activeDiameter = Math.max((maxCx - minCx + 1) << shift, (maxCy - minCy + 1) << shift);
            int iterations = adaptiveIterations(activeDiameter);

            if (simplifyThisFrame && SIMPLIFY_SOR) {
                iterations = Math.max(SOR_MIN_ITERATIONS, iterations >> 1);
            }

            float divergenceScale = -0.5f * PRESSURE_K / DT;
            scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
                for (int i = startChunkIdx; i < endChunkIdx; i++) {
                    int packed = activeChunkIndices[i];
                    int cx = packed >> 16;
                    int cy = packed & 0xFFFF;
                    int startX = cx << shift;
                    int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                    int startY = Math.max(1, cy << shift);
                    int endY = Math.min(WORLD_HEIGHT - 1, (cy + 1) << shift);

                    for (int y = startY; y < endY; y++) {
                        int yRow = y * WORLD_WIDTH;

                        for (int x = startX; x < endX; x++) {
                            int wx = wrapX(x);
                            int idx = yRow + wx;
                            if (FixedBitset.isSet(boundaryMask, idx)) {
                                density[idx] = 0;
                                divergence[idx] = 0;
                                continue;
                            }
                            int stepH = 1;
                            int leftX = wrapX(x - stepH);
                            int rightX = wrapX(x + stepH);
                            int idxL = yRow + leftX;
                            int idxR = yRow + rightX;
                            int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                            int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                            float dVx, dVy;

                            //чем гуще лес иф елс иф елс иф елс..
                            if (USE_FIXED_BOUNDARY_DIV) {
                                float vxL = FixedBitset.isSet(boundaryMask, idxL) ? 0f : vx[idxL];
                                float vxR = FixedBitset.isSet(boundaryMask, idxR) ? 0f : vx[idxR];
                                dVx = vxR - vxL;
                                float vyD = FixedBitset.isSet(boundaryMask, idxD) ? 0f : vy[idxD];
                                float vyU = (y + stepH >= WORLD_HEIGHT || FixedBitset.isSet(boundaryMask, idxU)) ? 0f : vy[idxU];
                                dVy = vyU - vyD;
                            } else {
                                if (FixedBitset.isSet(boundaryMask, idxR)) {
                                    dVx = FixedBitset.isSet(boundaryMask, idxL) ? 0f : (vx[idx] - vx[idxL]);
                                } else if (FixedBitset.isSet(boundaryMask, idxL)) {
                                    dVx = vx[idxR] - vx[idx];
                                } else {
                                    dVx = vx[idxR] - vx[idxL];
                                }
                                if (y + stepH >= WORLD_HEIGHT || FixedBitset.isSet(boundaryMask, idxU)) {
                                    dVy = FixedBitset.isSet(boundaryMask, idxD) ? 0f : vy[idx] - vy[idxD];
                                } else if (FixedBitset.isSet(boundaryMask, idxD)) {
                                    dVy = vy[idxU] - vy[idx];
                                } else {
                                    dVy = vy[idxU] - vy[idxD];
                                }
                            }

                            float divVal = (divergenceScale * stepH) * (dVx + dVy);
                            if (THERMAL_EXPANSION != 0f) {
                                int surfaceY = wx < world.surfaces.length ? world.surfaces[wx] : WORLD_HEIGHT;
                                if (y < surfaceY) {
                                    float delta = (temps[idx] - REF_TEMP) / Math.max(TEMP_SCALE, 1f);
                                    divVal += (stepH * THERMAL_EXPANSION) * TEMP_SCALE * (float) Math.tanh(delta);
                                }
                            }
                            divergence[idx] = divVal;
                            density[idx] *= PRESSURE_DECAY;
                            if (Math.abs(density[idx]) < SLEEP_PRESSURE_THRESHOLD) {
                                density[idx] = 0f;
                            }
                        }
                    }
                }
            });

            for (int iter = 0; iter < iterations; iter++) {
                float omega = (iter == 0) ? FIRST_SOR_OMEGA : SOR_OMEGA;
                sorPass(scope, 0, omega);
                sorPass(scope, 1, omega);
            }

            scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
                for (int i = startChunkIdx; i < endChunkIdx; i++) {
                    int packed = activeChunkIndices[i];
                    int cx = packed >> 16;
                    int cy = packed & 0xFFFF;
                    int startX = cx << shift;
                    int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                    int startY = Math.max(1, cy << shift);
                    int endY = Math.min(WORLD_HEIGHT - 1, (cy + 1) << shift);

                    for (int y = startY; y < endY; y++) {
                        int yRow = y * WORLD_WIDTH;

                        for (int x = startX; x < endX; x++) {
                            int wx = wrapX(x);
                            int idx = yRow + wx;
                            if (FixedBitset.isSet(boundaryMask, idx)) {
                                continue;
                            }

                            int stepH = 1;
                            int leftX = wrapX(x - stepH);
                            int rightX = wrapX(x + stepH);
                            int idxL = yRow + leftX;
                            int idxR = yRow + rightX;
                            int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                            int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                            float pL = FixedBitset.isSet(boundaryMask, idxL) ? density[idx] : density[idxL];
                            float pR = FixedBitset.isSet(boundaryMask, idxR) ? density[idx] : density[idxR];
                            float pD = FixedBitset.isSet(boundaryMask, idxD) ? density[idx] : density[idxD];
                            float pU = (y + stepH >= WORLD_HEIGHT) ? 0f : (FixedBitset.isSet(boundaryMask, idxU) ? density[idx] : density[idxU]);

                            float gradP = PRESSURE_GRAD;
                            vx[idx] = fma(-gradP, pR - pL, vx[idx]);
                            vy[idx] = fma(-gradP, pU - pD, vy[idx]);

                            if (!Float.isFinite(density[idx])) {
                                density[idx] = 0f;
                            }

                        }
                    }
                }
            });
        }

        boolean simplifyAdvection = simplifyThisFrame && (SIMPLIFY_TEMPERATURE_ADVECTION || SIMPLIFY_VELOCITY_ADVECTION);
        int advectionParity = simplifyAdvection ? currentParity : -1;
        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(0, cy << shift);
                int endY = Math.min(WORLD_HEIGHT, (cy + 1) << shift);

                for (int y = startY; y < endY; y++) {
                    int yRow = y * WORLD_WIDTH;
                    for (int x = startX; x < endX; x++) {
                        int wx = wrapX(x);
                        int idx = yRow + wx;

                        if (FixedBitset.isSet(blockSolid, idx) || FixedBitset.isSet(boundaryMask, idx)) {
                            tempsNext[idx] = (y == WORLD_HEIGHT - 1) ? 0f : temps[idx];
                            vxNext[idx] = 0;
                            vyNext[idx] = 0;
                            continue;
                        }

                        float vxHere = vx[idx];
                        float vyHere = vy[idx];
                        if (!Float.isFinite(vxHere) || !Float.isFinite(vyHere)) {
                            vxHere = 0f;
                            vyHere = 0f;
                        }

                        boolean cellAdvectionSimplified = simplifyAdvection && ((x + y) & 1) == advectionParity;

                        float rawRayY = y - vyHere * DT;
                        float rayY = Math.clamp(rawRayY, 0.5f, WORLD_HEIGHT - 1.5f);

                        double rayX = (x - (double) vxHere * DT) % WORLD_WIDTH;
                        if (rayX < 0) {
                            rayX += WORLD_WIDTH;
                        }

                        if (!cellAdvectionSimplified) {
                            tempsNext[idx] = sampleWithCorrection(temps, idx, x, y, rayX, rayY, true, temps[idx]);

                            if (simpleVAdvection) {
                                int srcX = Math.floorMod((int)(rayX + 0.5), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(rayY + 0.5f), 1, WORLD_HEIGHT - 2);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                if (FixedBitset.isSet(blockSolid, srcIdx)) {
                                    vxNext[idx] = 0;
                                    vyNext[idx] = 0;
                                } else {
                                    vxNext[idx] = vx[srcIdx] * DAMPING;
                                    vyNext[idx] = vy[srcIdx] * DAMPING;
                                }
                            } else {
                                vxNext[idx] = sampleWithCorrection(vx, idx, x, y, rayX, rayY, false, 0f);
                                vyNext[idx] = sampleWithCorrection(vy, idx, x, y, rayX, rayY, false, 0f);
                            }
                        } else {
                            if (SIMPLIFY_TEMPERATURE_ADVECTION) {
                                int srcX = Math.floorMod((int)(rayX + 0.5), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(rayY + 0.5f), 0, WORLD_HEIGHT - 1);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                tempsNext[idx] = FixedBitset.isSet(blockSolid, srcIdx) ? temps[idx] : temps[srcIdx];
                            } else {
                                tempsNext[idx] = sampleWithCorrection(temps, idx, x, y, rayX, rayY, true, temps[idx]);
                            }

                            if (SIMPLIFY_VELOCITY_ADVECTION) {
                                int srcX = Math.floorMod((int)(x - vxHere * DT + 0.5f), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(y - vyHere * DT + 0.5f), 1, WORLD_HEIGHT - 2);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                if (FixedBitset.isSet(blockSolid, srcIdx)) {
                                    vxNext[idx] = 0;
                                    vyNext[idx] = 0;
                                } else {
                                    vxNext[idx] = vx[srcIdx] * DAMPING;
                                    vyNext[idx] = vy[srcIdx] * DAMPING;
                                }
                            } else {
                                vxNext[idx] = sampleWithCorrection(vx, idx, x, y, rayX, rayY, false, 0f);
                                vyNext[idx] = sampleWithCorrection(vy, idx, x, y, rayX, rayY, false, 0f);
                            }
                        }
                    }
                }
            }
        });

        swapTemps();
        swapVx();
        swapVy();
        ScopeProfiler.end(simulateScope, profSimulate);
    }

    /** Копирует чанк из текущего буфера в back-буфер, чтобы swap не чередовал старые снимки. */
    void mirrorChunkToBack(int packedChunk) {
        int cx = packedChunk >> 16;
        int cy = packedChunk & 0xFFFF;
        int startX = cx << chunkShift;
        int endX = Math.min(WORLD_WIDTH, (cx + 1) << chunkShift);
        int width = endX - startX;
        if (width <= 0) {
            return;
        }
        int startY = cy << chunkShift;
        int endY = Math.min(WORLD_HEIGHT, (cy + 1) << chunkShift);
        for (int y = startY; y < endY; y++) {
            int row = y * WORLD_WIDTH + startX;
            System.arraycopy(temps, row, tempsNext, row, width);
            System.arraycopy(vx, row, vxNext, row, width);
            System.arraycopy(vy, row, vyNext, row, width);
        }
    }

    static float blockCapacityOf(float thermalCapacity) {
        return thermalCapacity > 0f ? Math.max(thermalCapacity * CAPACITY_SCALE, MIN_CAPACITY) : 1f;
    }

    static Block resolveBlock(int x, int y) {
        if (useHeadlessBlockCache && headlessBlockById != null) {
            int id = Short.toUnsignedInt(world.tiles[world.pos2index(x, y)]);
            Block cached = headlessBlockById.get(id);
            if (cached != null) {
                return cached;
            }
        }
        return world.getBlock(x, y);
    }

    static float faceConductanceRaw(float kA, float capA, float kB, float capB) {
        if (kA <= 0f || kB <= 0f) {
            return 0f;
        }
        float rawK = CONDUCTIVITY_SCALE * (kA + kB) * 0.5f;
        float maxK = 0.25f * Math.min(capA, capB) / DT;
        return Math.min(rawK, maxK);
    }

    static float faceConductance(float condA, float capA, float condB, float capB) {
        if (condA <= 0f || condB <= 0f) {
            return 0f;
        }
        float rawK = (condA + condB) * 0.5f;
        float maxK = 0.25f * Math.min(capA, capB) / DT;
        return Math.min(rawK, maxK);
    }

    static float blockCapacity(Block block) {
        float cap = block.thermalCapacity;
        return cap > 0f ? Math.max(cap * CAPACITY_SCALE, MIN_CAPACITY) : 1f;
    }

    static float getFaceConductance(Block blockA, Block blockB) {
        if (blockA.thermalConductivity <= 0f || blockB.thermalConductivity <= 0f) {
            return 0f;
        }
        float rawK = CONDUCTIVITY_SCALE * (blockA.thermalConductivity + blockB.thermalConductivity) * 0.5f;
        float maxK = 0.25f * Math.min(blockCapacity(blockA), blockCapacity(blockB)) / DT;
        return Math.min(rawK, maxK);
    }

    private static float sampleWithCorrection(float[] field, int idx, int x, int y, double rayX, float rayY, boolean useSolidFallback, float fallback) {
        int sampleX = Math.floorMod((int) rayX, WORLD_WIDTH);
        int sampleY = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 1);

        if (FixedBitset.isSet(blockSolid, y * WORLD_WIDTH + wrapX(sampleX))) {
            rayX = x;
        }
        if (FixedBitset.isSet(blockSolid, sampleY * WORLD_WIDTH + x)) {
            rayY = y;
        }

        int finalSampleX = Math.floorMod((int) rayX, WORLD_WIDTH);
        int finalSampleY = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 1);
        if (FixedBitset.isSet(blockSolid, finalSampleY * WORLD_WIDTH + wrapX(finalSampleX))) {
            rayX = x;
            rayY = y;
        }

        int xi = (int) rayX;
        int x0 = Math.floorMod(xi, WORLD_WIDTH);
        int x1 = wrapX(x0 + 1);
        int y0 = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 2);
        int y1 = y0 + 1;
        float s1 = (float) (rayX - xi);
        float s0 = 1 - s1;
        float t1 = rayY - y0;
        float t0 = 1 - t1;

        int i00 = y0 * WORLD_WIDTH + wrapX(x0);
        int i01 = y1 * WORLD_WIDTH + wrapX(x0);
        int i10 = y0 * WORLD_WIDTH + x1;
        int i11 = y1 * WORLD_WIDTH + x1;

        float v00 = (useSolidFallback && FixedBitset.isSet(blockSolid, i00)) ? fallback : field[i00];
        float v01 = (useSolidFallback && FixedBitset.isSet(blockSolid, i01)) ? fallback : field[i01];
        float v10 = (useSolidFallback && FixedBitset.isSet(blockSolid, i10)) ? fallback : field[i10];
        float v11 = (useSolidFallback && FixedBitset.isSet(blockSolid, i11)) ? fallback : field[i11];

        //теоретически фма помогает..
        float inner0 = fma(t0, v00, t1 * v01);
        float inner1 = fma(t0, v10, t1 * v11);
        return fma(s0, inner0, s1 * inner1);
    }

    private static void sorPass(BatchScope scope, int parity, float omega) {
        float oneMinusOmega = 1.0f - omega;
        int shift = chunkShift;

        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(1, cy << shift);
                int endY = Math.min(WORLD_HEIGHT - 1, (cy + 1) << shift);

                for (int y = startY; y < endY; y++) {
                    int yRow = y * WORLD_WIDTH;

                    for (int x = startX; x < endX; x++) {
                        int wx = wrapX(x);
                        int idx = yRow + wx;
                        if (FixedBitset.isSet(boundaryMask, idx)) {
                            continue;
                        }

                        int stepH = 1;
                        if (((x + y + parity) & 1) != 0) {
                            continue;
                        }

                        int leftX = wrapX(x - stepH);
                        int rightX = wrapX(x + stepH);
                        int idxL = yRow + leftX;
                        int idxR = yRow + rightX;
                        int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                        int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                        float pL = FixedBitset.isSet(boundaryMask, idxL) ? density[idx] : density[idxL];
                        float pR = FixedBitset.isSet(boundaryMask, idxR) ? density[idx] : density[idxR];
                        float pD = FixedBitset.isSet(boundaryMask, idxD) ? density[idx] : density[idxD];
                        float pU = (y + stepH >= WORLD_HEIGHT) ? 0f : (FixedBitset.isSet(boundaryMask, idxU) ? density[idx] : density[idxU]);

                        float oldP = density[idx];
                        float divTerm = divergence[idx];
                        float newP = (divTerm + pL + pR + pD + pU) * 0.25f;
                        density[idx] = fma(oneMinusOmega, oldP, omega * newP);
                    }
                }
            }
        });
    }

    private void swapTemps() {
        publishTempSnapshot();
        float[] t = TemperatureMap.temps;
        TemperatureMap.temps = tempsNext;
        tempsNext = t;
    }

    private void swapVx() {
        float[] t = TemperatureMap.vx;
        TemperatureMap.vx = vxNext;
        vxNext = t;
    }

    private void swapVy() {
        float[] t = TemperatureMap.vy;
        TemperatureMap.vy = vyNext;
        vyNext = t;
    }
}
