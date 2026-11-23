#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;
layout(std430, binding = 0) readonly buffer Solid { int s[]; };
layout(std430, binding = 1) readonly buffer Mask { int m[]; };
layout(std430, binding = 2) readonly buffer TIn { float tIn[]; };
layout(std430, binding = 3) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 4) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 7) buffer TOut { float tOut[]; };
layout(std430, binding = 8) buffer VxOut { float vxOut[]; };
layout(std430, binding = 9) buffer VyOut { float vyOut[]; };
layout(std430, binding = 10) readonly buffer Conductivity { int cond[]; };
layout(std430, binding = 12) readonly buffer Capacity { int cap[]; };
layout(std430, binding = 13) readonly buffer Surf { int surf[]; };
layout(std430, binding = 16) readonly buffer SurfacesY { int surfaceY[]; };
layout(std430, binding = 17) readonly buffer Emis { float emis[]; };
layout(std430, binding = 18) readonly buffer Albedo { float albedo[]; };
layout(std430, binding = 19) readonly buffer SunFactor { float sunFactor[]; };

uniform float u_dt, u_buoyancyK, u_gravityStrength, u_damping;
uniform float u_velocityDiffusion, u_velocityCutoff;
uniform float u_condSky, u_condGround, u_spaceTemp, u_coolingSlope;
uniform float u_condScale, u_capacityScale;
uniform float u_atmosRate, u_radRate, u_radTRef4, u_solarFlux;
uniform int u_useCooling, u_useAtmos, u_useRad, u_useSolar, u_noVelDiffusion;
uniform int u_worldWidth, u_worldHeight;

precise float capOf(int rawCap) {
    return rawCap > 0 ? max(float(rawCap) * u_capacityScale, 0.05) : 1.0;
}

precise float faceK(float kA, float kB, float capA, float capB) {
    precise float rawK = u_condScale * (kA + kB) * 0.5;
    precise float maxNumerator = 0.25 * min(capA, capB);
    precise float maxK = float(double(maxNumerator) / double(u_dt));
    return min(rawK, maxK);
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

    precise float capA = capOf(cap[idx]);
    precise float condA = float(cond[idx]);
    precise float tempA = tIn[idx];
    precise float totalFlux = 0.0;

    totalFlux += faceK(condA, float(cond[idxL]), capA, capOf(cap[idxL])) * (tIn[idxL] - tempA);
    totalFlux += faceK(condA, float(cond[idxR]), capA, capOf(cap[idxR])) * (tIn[idxR] - tempA);

    if (yy >= 1) {
        int idxD = (yy - 1) * w + wx;
        totalFlux += faceK(condA, float(cond[idxD]), capA, capOf(cap[idxD])) * (tIn[idxD] - tempA);
    } else {
        totalFlux -= u_condGround * tempA;
    }
    if (yy + 1 < h) {
        int idxU = (yy + 1) * w + wx;
        totalFlux += faceK(condA, float(cond[idxU]), capA, capOf(cap[idxU])) * (tIn[idxU] - tempA);
    } else {
        totalFlux -= u_condSky * tempA;
    }

    precise float heightFraction = float(double(y) / double(h - 1));
    precise float coolingFlux = u_coolingSlope * heightFraction * tempA;
    if (u_useCooling != 0) {
        totalFlux -= coolingFlux;
    }

    precise float invCapA = float(1.0 / double(capA));
    precise float currentT = fma(totalFlux * u_dt, invCapA, tempA);
    if (yy == h - 1) {
        currentT = 0.0;
    }

    if (u_useAtmos != 0 && s[idx] != 1 && yy >= surfaceY[wx]) {
        precise float atmosHeightFraction = float(double(y) / double(h - 1));
        precise float heightFactor = atmosHeightFraction * atmosHeightFraction;
        precise float cooling = u_atmosRate * heightFactor * (currentT - u_spaceTemp) * u_dt;
        currentT = max(currentT - cooling, u_spaceTemp);
    }

    if (surf[idx] == 1) {
        if (u_useRad != 0) {
            precise float tKelvin = max(currentT + 270.0, 1.0);
            precise float t2 = tKelvin * tKelvin;
            precise float t4 = t2 * t2;
            precise float normalized = float(double(t4) / double(u_radTRef4));
            precise float cooling = u_radRate * emis[idx] * normalized * u_dt;
            currentT = max(currentT - cooling, u_spaceTemp);
        }
        if (u_useSolar != 0) {
            precise float heatGain = u_solarFlux * (1.0 - albedo[idx]) * sunFactor[wx] * u_dt;
            precise float heatCapacity = max(float(cap[idx]) * 1000.0, 1.0);
            currentT += float(double(heatGain) / double(heatCapacity));
        }
    }
    tOut[idx] = currentT;

    if (m[idx] == 1) {
        vxOut[idx] = 0.0;
        vyOut[idx] = 0.0;
        return;
    }

    precise float nextVx, nextVy;
    if (u_noVelDiffusion != 0) {
        nextVx = vxIn[idx] * u_damping;
        nextVy = fma(currentT, u_buoyancyK, vyIn[idx]) * u_damping;
    } else {
        precise float vxSum = vxIn[idx];
        precise float vySum = vyIn[idx];
        precise float vCount = 1.0;
        if (m[idxL] == 0) {
            vxSum += vxIn[idxL] * u_velocityDiffusion;
            vySum += vyIn[idxL] * u_velocityDiffusion;
            vCount += u_velocityDiffusion;
        }
        if (m[idxR] == 0) {
            vxSum += vxIn[idxR] * u_velocityDiffusion;
            vySum += vyIn[idxR] * u_velocityDiffusion;
            vCount += u_velocityDiffusion;
        }
        if (yy > 0) {
            int idxD = (yy - 1) * w + wx;
            if (m[idxD] == 0) {
                vxSum += vxIn[idxD] * u_velocityDiffusion;
                vySum += vyIn[idxD] * u_velocityDiffusion;
                vCount += u_velocityDiffusion;
            }
        }
        if (yy + 1 < h) {
            int idxU = (yy + 1) * w + wx;
            if (m[idxU] == 0) {
                vxSum += vxIn[idxU] * u_velocityDiffusion;
                vySum += vyIn[idxU] * u_velocityDiffusion;
                vCount += u_velocityDiffusion;
            }
        }
        precise float invVCount = float(1.0 / double(vCount));
        nextVx = (vxSum * invVCount) * u_damping;
        nextVy = fma(currentT, u_buoyancyK, vySum * invVCount) * u_damping;
    }

    if (u_gravityStrength != 0.0) {
        nextVy += u_gravityStrength;
    }
    if (yy > 0 && s[(yy - 1) * w + wx] == 1 && nextVy < 0.0) {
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
