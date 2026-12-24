#version 460 core
layout(local_size_x = 16, local_size_y = 16) in;

layout(std430, binding = 0) readonly buffer TIn { float tIn[]; };
layout(std430, binding = 1) buffer TOut { float tOut[]; };
layout(std430, binding = 2) readonly buffer VxIn { float vxIn[]; };
layout(std430, binding = 3) buffer VxOut { float vxOut[]; };
layout(std430, binding = 4) readonly buffer VyIn { float vyIn[]; };
layout(std430, binding = 5) buffer VyOut { float vyOut[]; };

uniform int u_worldWidth, u_worldHeight;
uniform int u_copyX, u_copyY, u_copyWidth, u_copyHeight;

void main() {
    int gx = int(gl_GlobalInvocationID.x) + u_copyX;
    int gy = int(gl_GlobalInvocationID.y) + u_copyY;
    if (gx >= u_worldWidth || gy >= u_worldHeight
            || gx >= u_copyX + u_copyWidth || gy >= u_copyY + u_copyHeight) {
        return;
    }
    int idx = gy * u_worldWidth + gx;
    tOut[idx] = tIn[idx];
    vxOut[idx] = vxIn[idx];
    vyOut[idx] = vyIn[idx];
}
