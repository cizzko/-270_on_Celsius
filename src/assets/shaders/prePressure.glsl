#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;
layout(std430, binding = 1) readonly buffer BoundaryMask { int bMask[]; };
layout(std430, binding = 3) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 4) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 5) buffer Pressure { float pressure[]; };
layout(std430, binding = 6) buffer Divergence { float divergence[]; };
layout(std430, binding = 14) readonly buffer Temps { float t[]; };
layout(std430, binding = 16) readonly buffer SurfacesY { int surfaceY[]; };
uniform float u_pressureDecay, u_pressureK, u_dt;
uniform float u_thermalExpansion, u_refTemp, u_tempScale;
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
    if (bMask[idx] == 1) {
        pressure[idx] = 0.0;
        divergence[idx] = 0.0;
        return;
    }

    int idxL = yy * w + (wx == 0 ? w - 1 : wx - 1);
    int idxR = yy * w + (wx == w - 1 ? 0 : wx + 1);
    int idxD = (yy - 1) * w + wx;
    int idxU = (yy + 1) * w + wx;

    precise float vxL = bMask[idxL] == 1 ? 0.0 : vxIn[idxL];
    precise float vxR = bMask[idxR] == 1 ? 0.0 : vxIn[idxR];
    precise float vyD = (yy - 1 < 0 || bMask[idxD] == 1) ? 0.0 : vyIn[idxD];
    precise float vyU = (yy + 1 >= h || bMask[idxU] == 1) ? 0.0 : vyIn[idxU];
    precise float dVx = vxR - vxL;
    precise float dVy = vyU - vyD;

    precise float divNumerator = -0.5 * u_pressureK;
    precise float divergenceScale = float(double(divNumerator) / double(u_dt));
    precise float divVal = (divergenceScale * 1.0) * (dVx + dVy);

    if (u_thermalExpansion != 0.0) {
        int sy = surfaceY[wx];
        if (yy < sy) {
            precise float delta = (t[idx] - u_refTemp) / max(u_tempScale, 1.0);
            divVal += (1.0 * u_thermalExpansion) * u_tempScale * tanh(delta);
        }
    }

    divergence[idx] = divVal;
    pressure[idx] *= u_pressureDecay;
    if (abs(pressure[idx]) < 1.0) {
        pressure[idx] = 0.0;
    }
}
