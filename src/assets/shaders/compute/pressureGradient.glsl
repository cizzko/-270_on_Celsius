#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer Mask { uint maskBits[]; };
layout(std430, binding = 1) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 2) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 3) buffer P { float p[]; };
layout(std430, binding = 4) buffer VxOut { float vxOut[]; };
layout(std430, binding = 5) buffer VyOut { float vyOut[]; };

uniform float u_gradP;
uniform int u_worldWidth, u_worldHeight;

bool maskAt(int idx) {
    return ((maskBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}

void main() {
    uint x = gl_GlobalInvocationID.x, y = gl_GlobalInvocationID.y;
    if (x >= u_worldWidth || y >= u_worldHeight) {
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

    precise float pL = maskAt(idxL) ? p[idx] : p[idxL];
    precise float pR = maskAt(idxR) ? p[idx] : p[idxR];
    precise float pD = (yy - 1 < 0) ? p[idx] : (maskAt(idxD) ? p[idx] : p[idxD]);
    precise float pU = (yy + 1 >= h) ? 0.0 : (maskAt(idxU) ? p[idx] : p[idxU]);

    precise float nvx = fma(-u_gradP, pR - pL, vxIn[idx]);
    precise float nvy = fma(-u_gradP, pU - pD, vyIn[idx]);
    vxOut[idx] = nvx;
    vyOut[idx] = nvy;

    if (isnan(p[idx]) || isinf(p[idx])) {
        p[idx] = 0.0;
    }
}
