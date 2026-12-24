#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer Mask { uint maskBits[]; };
layout(std430, binding = 1) buffer Density { float p[]; };
layout(std430, binding = 2) readonly buffer Div { float div[]; };

uniform float u_omega;
uniform int u_offset;
uniform int u_worldWidth, u_worldHeight;
uniform int u_regionX, u_regionY, u_regionWidth, u_regionHeight;
shared float pLocal[18][19];
shared int maskLocal[18][19];

int maskAt(int idx) {
    return int((maskBits[idx >> 5] >> uint(idx & 31)) & 1u);
}

void main() {
    uint gx = gl_GlobalInvocationID.x + uint(u_regionX), gy = gl_GlobalInvocationID.y + uint(u_regionY);
    uint lx = gl_LocalInvocationID.x, ly = gl_LocalInvocationID.y;
    if (gx < u_worldWidth && gy < u_worldHeight) {
        int idx = int(gy * u_worldWidth + gx);
        pLocal[lx+1][ly+1] = p[idx];
        maskLocal[lx+1][ly+1] = maskAt(idx);
    } else {
        pLocal[lx+1][ly+1] = 0.0;
        maskLocal[lx+1][ly+1] = 1;
    }
    if (lx == 0) {
        uint nx = (gx == 0) ? u_worldWidth - 1 : gx - 1;
        uint ny = gy;
        if (ny < u_worldHeight) {
            int idx = int(ny * u_worldWidth + nx);
            pLocal[0][ly+1] = p[idx];
            maskLocal[0][ly+1] = maskAt(idx);
        } else {
            pLocal[0][ly+1] = 0.0;
            maskLocal[0][ly+1] = 1;
        }
    }
    if (lx == 15) {
        uint nx = (gx == u_worldWidth - 1) ? 0 : gx + 1;
        uint ny = gy;
        if (ny < u_worldHeight) {
            int idx = int(ny * u_worldWidth + nx);
            pLocal[17][ly+1] = p[idx];
            maskLocal[17][ly+1] = maskAt(idx);
        } else {
            pLocal[17][ly+1] = 0.0;
            maskLocal[17][ly+1] = 1;
        }
    }
    if (ly == 0) {
        uint nx = gx;
        if (nx < u_worldWidth && gy > 0) {
            uint ny = gy - 1;
            int idx = int(ny * u_worldWidth + nx);
            pLocal[lx+1][0] = p[idx];
            maskLocal[lx+1][0] = maskAt(idx);
        } else {
            pLocal[lx+1][0] = 0.0;
            maskLocal[lx+1][0] = 1;
        }
    }
    if (ly == 15) {
        uint nx = gx;
        uint ny = gy + 1;
        if (nx < u_worldWidth && ny < u_worldHeight) {
            int idx = int(ny * u_worldWidth + nx);
            pLocal[lx+1][17] = p[idx];
            maskLocal[lx+1][17] = maskAt(idx);
        } else {
            pLocal[lx+1][17] = 0.0;
            maskLocal[lx+1][17] = 1;
        }
    }
    groupMemoryBarrier();
    barrier();
    if (gx >= u_worldWidth || gy >= u_worldHeight) {
        return;
    }
    // Воркгруппа у края региона могла загрузить тайл с клетками за регионом —
    // они нужны как соседи, но сами не обновляются в этом диспатче.
    if (int(gx) >= u_regionX + u_regionWidth || int(gy) >= u_regionY + u_regionHeight) {
        return;
    }
    if (gy == 0u || gy == uint(u_worldHeight - 1)) {
        return;
    }
    int idx = int(gy * u_worldWidth + gx);
    if (maskLocal[lx+1][ly+1] != 0) {
        return;
    }
    if (((int(gx) + int(gy) + u_offset) & 1) != 0) {
        return;
    }

    float pL = maskLocal[lx][ly+1] != 0 ? p[idx] : pLocal[lx][ly+1];
    float pR = maskLocal[lx+2][ly+1] != 0 ? p[idx] : pLocal[lx+2][ly+1];
    float pD = maskLocal[lx+1][ly] != 0 ? p[idx] : pLocal[lx+1][ly];
    float pU = (int(gy) + 1 >= u_worldHeight) ? 0.0 : (maskLocal[lx+1][ly+2] != 0 ? p[idx] : pLocal[lx+1][ly+2]);

    float old = p[idx];
    float newP = (div[idx] + pL + pR + pD + pU) * 0.25;
    p[idx] = fma(1.0 - u_omega, old, u_omega * newP);
}
