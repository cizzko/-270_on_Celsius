#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer Solid { uint solidBits[]; };
layout(std430, binding = 1) readonly buffer Mask { uint maskBits[]; };
layout(std430, binding = 2) readonly buffer TIn { float tIn[]; };
layout(std430, binding = 3) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 4) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 5) buffer TOut { float tOut[]; };
layout(std430, binding = 6) buffer VxOut { float vxOut[]; };
layout(std430, binding = 7) buffer VyOut { float vyOut[]; };
layout(std430, binding = 8) readonly buffer Conductivity { uint condWords[]; };
layout(std430, binding = 9) readonly buffer Capacity { uint capWords[]; };
layout(std430, binding = 11) readonly buffer SurfacesY { uint surfaceYWords[]; };
layout(std430, binding = 12) readonly buffer Emis { uint emisBytes[]; };
layout(std430, binding = 13) readonly buffer Albedo { uint albedoBytes[]; };
layout(std430, binding = 14) readonly buffer SunFactor { uint sunFactorBytes[]; };

uniform float u_dt, u_buoyancyK, u_gravityStrength, u_damping;
uniform float u_velocityDiffusion, u_velocityCutoff;
uniform float u_condSky, u_condGround, u_coreTemp, u_spaceTemp, u_coolingSlope;
uniform float u_condScale, u_capacityScale;
uniform float u_atmosRate, u_radRate, u_radTRef4, u_solarFlux;
uniform bool u_useCooling, u_useAtmos, u_useRad, u_useSolar, u_noVelDiffusion;
uniform int u_worldWidth, u_worldHeight;

bool isSolid(int idx) {
    return ((solidBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}
bool isMasked(int idx) {
    return ((maskBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}
int surfaceYAt(int x) {
    uint word = surfaceYWords[x >> 1];
    return int((word >> uint((x & 1) << 4)) & 0xFFFFu);
}
float emissivityAt(int idx) {
    return float((emisBytes[idx >> 2] >> uint((idx & 3) << 3)) & 0xFFu) / 100.0;
}
float albedoAt(int idx) {
    return float((albedoBytes[idx >> 2] >> uint((idx & 3) << 3)) & 0xFFu) / 100.0;
}
int condAt(int idx) {
    uint bits = (condWords[idx >> 1] >> uint((idx & 1) << 4)) & 0xFFFFu;
    return bits >= 0x8000u ? int(bits) - 0x10000 : int(bits);
}
int capAt(int idx) {
    return int((capWords[idx >> 1] >> uint((idx & 1) << 4)) & 0xFFFFu);
}
float capOf(int rawCap) {
    precise float result = rawCap > 0 ? max(float(rawCap) * u_capacityScale, 0.05) : 1.0;
    return result;
}

float faceK(float kA, float kB, float capA, float capB) {
    if (kA <= 0.0 || kB <= 0.0) {
        return 0.0;
    }
    precise float rawK = u_condScale * (kA + kB) * 0.5;
    precise float maxNumerator = 0.25 * min(capA, capB);
    precise float maxK = float(double(maxNumerator) / double(u_dt));
    precise float result = min(rawK, maxK);
    return result;
}

void main() {
    uint x = gl_GlobalInvocationID.x, y = gl_GlobalInvocationID.y;
    if (x >= u_worldWidth || y >= u_worldHeight) {
        return;
    }
    int w = u_worldWidth, h = u_worldHeight;
    int wx = int(x), yy = int(y);
    int idx = yy * w + wx;
    int leftX = wx == 0 ? w - 1 : wx - 1;
    int rightX = wx == w - 1 ? 0 : wx + 1;
    int idxL = yy * w + leftX;
    int idxR = yy * w + rightX;
    int localSurfaceY = surfaceYAt(wx);

    precise float capA = capOf(capAt(idx));
    precise float condA = float(condAt(idx));
    precise float tempA = tIn[idx];
    precise float totalFlux = 0.0;

    totalFlux += faceK(condA, float(condAt(idxL)), capA, capOf(capAt(idxL))) * (tIn[idxL] - tempA);
    totalFlux += faceK(condA, float(condAt(idxR)), capA, capOf(capAt(idxR))) * (tIn[idxR] - tempA);

    if (yy >= 1) {
        int idxD = (yy - 1) * w + wx;
        totalFlux += faceK(condA, float(condAt(idxD)), capA, capOf(capAt(idxD))) * (tIn[idxD] - tempA);
    } else {
        totalFlux -= u_condGround * tempA;
    }
    if (yy + 1 < h) {
        int idxU = (yy + 1) * w + wx;
        totalFlux += faceK(condA, float(condAt(idxU)), capA, capOf(capAt(idxU))) * (tIn[idxU] - tempA);
    } else {
        totalFlux -= u_condSky * tempA;
    }

    precise float heightFraction = float(double(y) / double(h - 1));
    precise float coolingFlux = u_coolingSlope * heightFraction * tempA;
    if (u_useCooling) {
        totalFlux -= coolingFlux;
    }

    precise float invCapA = float(1.0 / double(capA));
    precise float currentT = fma(totalFlux * u_dt, invCapA, tempA);
    if (yy == h - 1) {
        currentT = 0.0;
    }

    if (u_useAtmos && !isSolid(idx) && yy >= localSurfaceY) {
        precise float atmosHeightFraction = float(double(y) / double(h - 1));
        precise float heightFactor = atmosHeightFraction * atmosHeightFraction;
        precise float cooling = u_atmosRate * heightFactor * (currentT - u_spaceTemp) * u_dt;
        currentT = max(currentT - cooling, u_spaceTemp);
    }

    if (yy == localSurfaceY - 1 && isSolid(idx)) {
        if (u_useRad) {
            precise float tKelvin = max(currentT + 270.0, 1.0);
            precise float t2 = tKelvin * tKelvin;
            precise float t4 = t2 * t2;
            precise float normalized = float(double(t4) / double(u_radTRef4));
            precise float cooling = u_radRate * emissivityAt(idx) * normalized * u_dt;
            currentT = max(currentT - cooling, u_spaceTemp);
        }
        if (u_useSolar) {
            uint sunByte = (sunFactorBytes[wx >> 2] >> uint((wx & 3) << 3)) & 0xFFu;
            precise float sunFactor = float(sunByte) / 255.0;
            precise float heatGain = u_solarFlux * (1.0 - albedoAt(idx)) * sunFactor * u_dt;
            precise float heatCapacity = max(float(capAt(idx)) * 1000.0, 1.0);
            currentT += float(double(heatGain) / double(heatCapacity));
        }
    }
    tOut[idx] = currentT;

    if (isMasked(idx)) {
        vxOut[idx] = 0.0;
        vyOut[idx] = 0.0;
        return;
    }

    precise float nextVx, nextVy;
    if (u_noVelDiffusion) {
        nextVx = vxIn[idx] * u_damping;
        nextVy = fma(currentT, u_buoyancyK, vyIn[idx]) * u_damping;
    } else {
        precise float vxSum = vxIn[idx];
        precise float vySum = vyIn[idx];
        precise float vCount = 1.0;
        if (!isMasked(idxL)) {
            vxSum += vxIn[idxL] * u_velocityDiffusion;
            vySum += vyIn[idxL] * u_velocityDiffusion;
            vCount += u_velocityDiffusion;
        }
        if (!isMasked(idxR)) {
            vxSum += vxIn[idxR] * u_velocityDiffusion;
            vySum += vyIn[idxR] * u_velocityDiffusion;
            vCount += u_velocityDiffusion;
        }
        if (yy > 0) {
            int idxD = (yy - 1) * w + wx;
            if (!isMasked(idxD)) {
                vxSum += vxIn[idxD] * u_velocityDiffusion;
                vySum += vyIn[idxD] * u_velocityDiffusion;
                vCount += u_velocityDiffusion;
            }
        }
        if (yy + 1 < h) {
            int idxU = (yy + 1) * w + wx;
            if (!isMasked(idxU)) {
                vxSum += vxIn[idxU] * u_velocityDiffusion;
                vySum += vyIn[idxU] * u_velocityDiffusion;
                vCount += u_velocityDiffusion;
            }
        }
        precise float invVCount = float(1.0 / double(vCount));
        nextVx = (vxSum * invVCount) * u_damping;
        nextVy = fma(currentT, u_buoyancyK, vySum * invVCount) * u_damping;
    }

    nextVy += u_gravityStrength;

    if (yy > 0 && nextVy < 0.0 && isSolid((yy - 1) * w + wx)) {
        precise float fallSpeed = abs(nextVy);
        nextVy = 0.0;
        precise float splashBoost = fallSpeed * 1.8;
        if (abs(nextVx) >= u_velocityCutoff) {
            nextVx += (nextVx >= 0.0 ? splashBoost : -splashBoost);
        }
    }
    vxOut[idx] = nextVx;
    vyOut[idx] = nextVy;
}
