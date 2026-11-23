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
uniform float u_dt;
uniform int u_worldWidth, u_worldHeight;

int wrapX(int v) {
    int r = v % u_worldWidth;
    return r < 0 ? r + u_worldWidth : r;
}

precise float sampleField(int which, int idx, int x, int y,
                            inout double rayX, inout float rayY,
                            bool useSolidFallback, float fallback) {
    int w = u_worldWidth, h = u_worldHeight;
    int sampleX = wrapX(int(rayX));
    int sampleY = clamp(int(rayY), 0, h - 1);

    if (s[y * w + wrapX(sampleX)] == 1) {
        rayX = double(x);
    }
    if (s[sampleY * w + x] == 1) {
        rayY = float(y);
    }

    int finalSampleX = wrapX(int(rayX));
    int finalSampleY = clamp(int(rayY), 0, h - 1);
    if (s[finalSampleY * w + wrapX(finalSampleX)] == 1) {
        rayX = double(x);
        rayY = float(y);
    }

    int xi = int(rayX);
    int x0 = wrapX(xi);
    int x1 = wrapX(x0 + 1);
    int y0 = clamp(int(rayY), 0, h - 2);
    int y1 = y0 + 1;
    precise float s1 = float(rayX - double(xi));
    precise float s0 = 1.0 - s1;
    precise float t1 = rayY - float(y0);
    precise float t0 = 1.0 - t1;

    int i00 = y0 * w + wrapX(x0);
    int i01 = y1 * w + wrapX(x0);
    int i10 = y0 * w + x1;
    int i11 = y1 * w + x1;

    precise float v00 = (useSolidFallback && s[i00] == 1) ? fallback
            : (which == 0 ? tIn[i00] : (which == 1 ? vxIn[i00] : vyIn[i00]));
    precise float v01 = (useSolidFallback && s[i01] == 1) ? fallback
            : (which == 0 ? tIn[i01] : (which == 1 ? vxIn[i01] : vyIn[i01]));
    precise float v10 = (useSolidFallback && s[i10] == 1) ? fallback
            : (which == 0 ? tIn[i10] : (which == 1 ? vxIn[i10] : vyIn[i10]));
    precise float v11 = (useSolidFallback && s[i11] == 1) ? fallback
            : (which == 0 ? tIn[i11] : (which == 1 ? vxIn[i11] : vyIn[i11]));

    precise float inner0 = fma(t0, v00, t1 * v01);
    precise float inner1 = fma(t0, v10, t1 * v11);
    return fma(s0, inner0, s1 * inner1);
}

void main() {
    uint x = gl_GlobalInvocationID.x, y = gl_GlobalInvocationID.y;
    if (x >= u_worldWidth || y >= u_worldHeight) {
        return;
    }
    int w = u_worldWidth, h = u_worldHeight;
    int wx = int(x), yy = int(y);
    int idx = yy * w + wx;

    if (s[idx] != 0 || m[idx] != 0) {
        tOut[idx] = (yy == h - 1) ? 0.0 : tIn[idx];
        vxOut[idx] = 0.0;
        vyOut[idx] = 0.0;
        return;
    }

    precise float vxHere = vxIn[idx];
    precise float vyHere = vyIn[idx];
    if (isnan(vxHere) || isinf(vxHere) || isnan(vyHere) || isinf(vyHere)) {
        vxHere = 0.0;
        vyHere = 0.0;
    }

    precise float rayY = clamp(float(y) - vyHere * u_dt, 0.5, float(h) - 1.5);
    double rayX = double(double(x) - double(vxHere) * double(u_dt));
    rayX = mod(rayX, double(w));
    if (rayX < 0.0) {
        rayX += double(w);
    }

    double rxT = rayX;
    float ryT = rayY;
    tOut[idx] = sampleField(0, idx, wx, yy, rxT, ryT, true, tIn[idx]);

    double rxVx = rayX;
    float ryVx = rayY;
    vxOut[idx] = sampleField(1, idx, wx, yy, rxVx, ryVx, false, 0.0);

    double rxVy = rayX;
    float ryVy = rayY;
    vyOut[idx] = sampleField(2, idx, wx, yy, rxVy, ryVy, false, 0.0);
}
