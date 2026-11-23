#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;
layout(std430, binding = 1) readonly buffer Mask { int m[]; };
layout(std430, binding = 3) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 4) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 5) buffer P { float p[]; };
layout(std430, binding = 8) buffer VxOut { float vxOut[]; };
layout(std430, binding = 9) buffer VyOut { float vyOut[]; };
uniform float u_gradP;
uniform int u_worldWidth, u_worldHeight;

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
    if (m[idx] == 1) {
        return;
    }

    int idxL = yy * w + (wx == 0 ? w - 1 : wx - 1);
    int idxR = yy * w + (wx == w - 1 ? 0 : wx + 1);
    int idxD = (yy - 1) * w + wx;
    int idxU = (yy + 1) * w + wx;

    precise float pL = m[idxL] == 1 ? p[idx] : p[idxL];
    precise float pR = m[idxR] == 1 ? p[idx] : p[idxR];
    precise float pD = (yy - 1 < 0) ? p[idx] : (m[idxD] == 1 ? p[idx] : p[idxD]);
    precise float pU = (yy + 1 >= h) ? 0.0 : (m[idxU] == 1 ? p[idx] : p[idxU]);

    precise float nvx = fma(-u_gradP, pR - pL, vxIn[idx]);
    precise float nvy = fma(-u_gradP, pU - pD, vyIn[idx]);
    vxOut[idx] = nvx;
    vyOut[idx] = nvy;

    if (isnan(p[idx]) || isinf(p[idx])) {
        p[idx] = 0.0;
    }
}
