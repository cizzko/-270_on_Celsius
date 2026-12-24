#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer TIn { float tIn[]; };
layout(std430, binding = 1) buffer Haze { uint haze[]; };
layout(std430, binding = 2) buffer HazeHold { uint hold[]; };

uniform int u_worldWidth, u_worldHeight;
uniform int u_regionX, u_regionY, u_regionWidth, u_regionHeight;
uniform float u_alpha, u_clampVar, u_holdSigma;
uniform int u_holdTicks;

void main() {
    int lx = int(gl_GlobalInvocationID.x), ly = int(gl_GlobalInvocationID.y);
    if (lx >= u_regionWidth || ly >= u_regionHeight) {
        return;
    }
    int x = (u_regionX + lx) % u_worldWidth;
    if (x < 0) {
        x += u_worldWidth;
    }
    int y = u_regionY + ly;
    if (y < 0 || y >= u_worldHeight) {
        return;
    }
    int idx = y * u_worldWidth + x;
    float t = tIn[idx];
    uint hazeBits = haze[idx];
    if (hazeBits == 0u) {
        haze[idx] = packHalf2x16(vec2(t, 0.0));
        hold[idx] = 0u;
        return;
    }
    vec2 mv = unpackHalf2x16(hazeBits);
    float mean = clamp(mv.x, -1000.0, 5000.0);
    float var = clamp(mv.y, 0.0, u_clampVar);
    float d = t - mean;
    mean = clamp(mean + u_alpha * d, -1000.0, 5000.0);
    var = clamp(var + u_alpha * (d * d - var), 0.0, u_clampVar);
    haze[idx] = packHalf2x16(vec2(mean, var));

    float sigma = sqrt(max(var, 0.0));
    uint holdBits = hold[idx];
    uint age = holdBits & 0xFFFFu;
    float heldSigma = unpackHalf2x16(holdBits).y;
    uint holdTicks = uint(u_holdTicks);
    if (sigma >= u_holdSigma) {
        heldSigma = sigma;
        age = min(age + 1u, holdTicks);
    } else if (age > 0u && age < holdTicks) {
        age += 1u;
    } else {
        heldSigma = 0.0;
        age = 0u;
    }
    hold[idx] = packHalf2x16(vec2(0.0, heldSigma)) | age;
}
