#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer Mask { uint maskBits[]; };
layout(std430, binding = 1) buffer Vx { float vx[]; };
layout(std430, binding = 2) buffer Vy { float vy[]; };
layout(std430, binding = 3) buffer P { float p[]; };

uniform float u_gradP;
uniform int u_worldWidth, u_worldHeight;
uniform int u_regionX, u_regionY, u_regionWidth, u_regionHeight;

bool maskAt(int idx) {
    return ((maskBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}

void main() {
    uint x = gl_GlobalInvocationID.x + uint(u_regionX), y = gl_GlobalInvocationID.y + uint(u_regionY);
    if (x >= u_worldWidth || y >= u_worldHeight) {
        return;
    }
    if (int(x) >= u_regionX + u_regionWidth || int(y) >= u_regionY + u_regionHeight) {
        return;
    }
    if (y < 1u || y > uint(u_worldHeight - 2)) {
        return;
    }
    int w = u_worldWidth, h = u_worldHeight;
    int wx = int(x), yy = int(y);
    int idx = yy * w + wx;
    if (maskAt(idx)) {
        return;
    }

    int idxL = yy * w + (wx == 0 ? w - 1 : wx - 1);
    int idxR = yy * w + (wx == w - 1 ? 0 : wx + 1);
    int idxD = (yy - 1) * w + wx;
    int idxU = (yy + 1) * w + wx;

    float pL = maskAt(idxL) ? p[idx] : p[idxL];
    float pR = maskAt(idxR) ? p[idx] : p[idxR];
    float pD = (yy - 1 < 0) ? p[idx] : (maskAt(idxD) ? p[idx] : p[idxD]);
    float pU = (yy + 1 >= h) ? 0.0 : (maskAt(idxU) ? p[idx] : p[idxU]);

    float nvx = fma(-u_gradP, pR - pL, vx[idx]);
    float nvy = fma(-u_gradP, pU - pD, vy[idx]);
    vx[idx] = nvx;
    vy[idx] = nvy;

    if (isnan(p[idx]) || isinf(p[idx])) {
        p[idx] = 0.0;
    }
}
