#version 460 core
layout(local_size_x = 256) in;

layout(std430, binding = 0) buffer Temps { float t[]; };
layout(std430, binding = 1) readonly buffer Surfaces { int surf[]; };
layout(std430, binding = 2) readonly buffer Solid { uint solidBits[]; };
layout(std430, binding = 3) readonly buffer Albedo { uint albedoBytes[]; };
layout(std430, binding = 4) readonly buffer Capacity { uint capWords[]; };

uniform float u_solarFlux;
uniform float u_globalTime;
uniform float u_effectiveWidth;
uniform float u_dt;
uniform int u_worldWidth, u_worldHeight;

float round5(float v) { return floor(v * 100000.0 + 0.5) / 100000.0; }

bool isSolid(int idx) {
    return ((solidBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}
float albedoAt(int idx) {
    return float((albedoBytes[idx >> 2] >> uint((idx & 3) << 3)) & 0xFFu) / 100.0;
}
int capAt(int idx) {
    return int((capWords[idx >> 1] >> uint((idx & 1) << 4)) & 0xFFFFu);
}

void main() {
    uint x = gl_GlobalInvocationID.x;
    if (x >= u_worldWidth) {
        return;
    }
    int surfY = surf[x];
    float valid = step(1.0, float(surfY)) * step(float(surfY), float(u_worldHeight - 1));
    int blockY = surfY - 1;
    int idx = blockY * u_worldWidth + int(x);
    if (!isSolid(idx)) {
        return;
    }
    float deltaX = u_globalTime - float(x);
    float angle = (deltaX / u_effectiveWidth) * 6.283185307179586;
    float cosAngle = cos(angle);
    float angleFactor = acos(cosAngle) / 3.141592653589793;
    float sunFactor = 1.0 - angleFactor;
    float albedo = albedoAt(idx);
    float heatGain = u_solarFlux * (1.0 - albedo) * sunFactor * u_dt * valid;
    float heatCapacity = max(float(capAt(idx)) * 1000.0, 1.0);
    t[idx] = round5(t[idx] + heatGain / heatCapacity);
}
