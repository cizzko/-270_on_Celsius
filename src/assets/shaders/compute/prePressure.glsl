#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer BoundaryMask { uint maskBits[]; };
layout(std430, binding = 1) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 2) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 3) buffer Pressure { float pressure[]; };
layout(std430, binding = 4) buffer Divergence { float divergence[]; };
layout(std430, binding = 5) readonly buffer Temps { float t[]; };
layout(std430, binding = 6) readonly buffer SurfacesY { uint surfaceYWords[]; };

uniform float u_pressureDecay, u_pressureK, u_dt;
uniform float u_thermalExpansion, u_refTemp, u_tempScale, u_densityK, u_pressureSleep;
uniform int u_worldWidth, u_worldHeight;
uniform int u_regionX, u_regionY, u_regionWidth, u_regionHeight;

bool maskAt(int idx) {
    return ((maskBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}
int surfaceYAt(int x) {
    uint word = surfaceYWords[x >> 1];
    return int((word >> uint((x & 1) << 4)) & 0xFFFFu);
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
        pressure[idx] = 0.0;
        divergence[idx] = 0.0;
        return;
    }

    int idxL = yy * w + (wx == 0 ? w - 1 : wx - 1);
    int idxR = yy * w + (wx == w - 1 ? 0 : wx + 1);
    int idxD = (yy - 1) * w + wx;
    int idxU = (yy + 1) * w + wx;

    float vxL = maskAt(idxL) ? 0.0 : vxIn[idxL];
    float vxR = maskAt(idxR) ? 0.0 : vxIn[idxR];
    float vyD = (yy - 1 < 0 || maskAt(idxD)) ? 0.0 : vyIn[idxD];
    float vyU = (yy + 1 >= h || maskAt(idxU)) ? 0.0 : vyIn[idxU];
    float dVx = vxR - vxL;
    float dVy = vyU - vyD;

    float divNumerator = -0.5 * u_pressureK;
    float divergenceScale = divNumerator / u_dt;
    float divVal = (divergenceScale * 1.0) * (dVx + dVy);

    if (u_thermalExpansion != 0.0) {
        int sy = surfaceYAt(wx);
        if (yy < sy) {
            float delta = (t[idx] - u_refTemp) / max(u_tempScale, 1.0);
            divVal += (1.0 * u_thermalExpansion) * u_tempScale * tanh(delta);
        }
    }

    divergence[idx] = divVal;
    pressure[idx] *= u_pressureDecay;
    if (abs(pressure[idx]) < 1.0) {
        pressure[idx] = 0.0;
    }
}
