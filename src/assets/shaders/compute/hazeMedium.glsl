#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer TIn { float tIn[]; };
layout(std430, binding = 1) buffer HazePack { uint hazePack[]; };

uniform int u_worldWidth, u_worldHeight;
uniform int u_regionPairX, u_regionPairs, u_regionY, u_regionHeight;
uniform float u_deltaHold, u_prevOffset, u_prevScale;
uniform int u_ageMax, u_tickPhase;

uint encodeTemp(float t) {
    return uint(clamp(floor((t + u_prevOffset) * u_prevScale + 0.5), 0.0, 4095.0));
}

uint updateCell(uint word, float t) {
    uint code = encodeTemp(t);
    if (word == 0u) {
        return code;
    }
    float prevT = float(word & 0xFFFu) / u_prevScale - u_prevOffset;
    float delta = abs(t - prevT);
    uint age = (word >> 12) & 0xFu;
    uint ageMax = uint(u_ageMax);
    if (u_tickPhase == 0) {
        if (delta >= u_deltaHold) {
            age = min(age + 1u, ageMax);
        } else if (age > 0u && age < ageMax) {
            age += 1u;
        } else {
            age = 0u;
        }
    }
    return code | (age << 12);
}

void main() {
    int lx = int(gl_GlobalInvocationID.x);
    int ly = int(gl_GlobalInvocationID.y);
    if (lx >= u_regionPairs || ly >= u_regionHeight) {
        return;
    }
    int pairsX = (u_worldWidth + 1) / 2;
    int pairX = (u_regionPairX + lx) % pairsX;
    if (pairX < 0) {
        pairX += pairsX;
    }
    int y = u_regionY + ly;
    if (y < 0 || y >= u_worldHeight) {
        return;
    }
    int x0 = pairX * 2;
    int x1 = x0 + 1;
    int row = y * u_worldWidth;
    int pairIdx = y * pairsX + pairX;
    uint pack = hazePack[pairIdx];
    uint low = updateCell(pack & 0xFFFFu, tIn[row + x0]);
    uint high = x1 < u_worldWidth ? updateCell(pack >> 16, tIn[row + x1]) : 0u;
    hazePack[pairIdx] = low | (high << 16);
}
