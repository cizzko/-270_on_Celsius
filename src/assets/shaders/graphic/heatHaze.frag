uniform sampler2D u_scene;
uniform sampler2D u_tempRate;
uniform vec2  u_camera_size;
uniform vec2  u_mask_origin;
uniform vec2  u_mask_cells;
uniform vec2  u_region_cells;
uniform float u_time;
uniform float u_visCut;
uniform float u_zoom;
uniform float u_flat;
uniform float u_maskOverlay;
uniform float u_useGpuHaze;
uniform int   u_hazeMode;
uniform int   u_ageMax;
uniform float u_sigmaLow;
uniform float u_sigmaHigh;
uniform float u_deltaLow;
uniform float u_deltaHigh;
uniform float u_holdMin;
uniform float u_prevOffset;
uniform float u_prevScale;
uniform float u_effectScale;
uniform int   u_worldWidth;
uniform int   u_worldHeight;

layout(std430, binding = 0) readonly buffer Solid { uint solidBits[]; };
layout(std430, binding = 1) readonly buffer TIn { float tIn[]; };
layout(std430, binding = 2) readonly buffer Haze { uint haze[]; };
layout(std430, binding = 3) readonly buffer HazeHold { uint hazeHold[]; };

in vec2 v_uv;
in vec2 v_world;
in float v_intensity;

out vec4 fragColor;

bool isSolid(int idx) {
    return ((solidBits[idx >> 5] >> uint(idx & 31)) & 1u) != 0u;
}

float hash(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float noise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    float a = hash(i);
    float b = hash(i + vec2(1.0, 0.0));
    float c = hash(i + vec2(0.0, 1.0));
    float d = hash(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(vec2 p) {
    float value = 0.0;
    float amp = 0.5;
    for (int i = 0; i < 4; i++) {
        value += amp * noise(p);
        p *= 2.0;
        amp *= 0.5;
    }
    return value;
}

vec2 flow(vec2 q) {
    const float e = 0.5;
    float dX = fbm(q + vec2(e, 0.0)) - fbm(q - vec2(e, 0.0));
    float dY = fbm(q + vec2(0.0, e)) - fbm(q - vec2(0.0, e));
    return vec2(-dY, dX);
}

void main() {
    float intensity = 0.0;
    vec2 worldPos;

    if (u_useGpuHaze > 0.5) {
        worldPos = v_world;
        int bx = int(floor(worldPos.x));
        int by = int(floor(worldPos.y));
        if (by >= 0 && by < u_worldHeight) {
            int wx = int(mod(mod(float(bx), float(u_worldWidth)) + float(u_worldWidth), float(u_worldWidth)));
            int idx = by * u_worldWidth + wx;
            if (!isSolid(idx)) {
                float cellTemp = tIn[idx];
                const float HEMPM_FLOOR_TEMP = 600.0;
                const float HEMPM_TEMP_RAMP = 600.0;
                float byTemp = cellTemp <= HEMPM_FLOOR_TEMP ? 0.0 : min((cellTemp - HEMPM_FLOOR_TEMP) / HEMPM_TEMP_RAMP, 1.0);
                float byActivity;
                if (u_hazeMode == 2) {
                    int pairsX = (u_worldWidth + 1) / 2;
                    uint pack = haze[by * pairsX + (wx >> 1)];
                    uint word = (wx & 1) == 0 ? (pack & 0xFFFFu) : (pack >> 16);
                    if (word == 0u) {
                        byActivity = 0.0;
                    } else {
                        float prevT = float(word & 0xFFFu) / u_prevScale - u_prevOffset;
                        float delta = abs(cellTemp - prevT);
                        byActivity = delta <= u_deltaLow ? 0.0 : min((delta - u_deltaLow) / (u_deltaHigh - u_deltaLow), 1.0);
                        uint age = (word >> 12) & 0xFu;
                        if (age > 0u && age < uint(u_ageMax)) {
                            byActivity = max(byActivity, u_holdMin);
                        }
                    }
                } else {
                    uint hazeBits = haze[idx];
                    float sigma = hazeBits == 0u ? 0.0 : sqrt(max(unpackHalf2x16(hazeBits).y, 0.0));
                    sigma = max(sigma, unpackHalf2x16(hazeHold[idx]).y);
                    byActivity = sigma <= u_sigmaLow ? 0.0 : min((sigma - u_sigmaLow) / (u_sigmaHigh - u_sigmaLow), 1.0);
                }
                intensity = max(byActivity, byTemp);
            }
        }
        if (intensity <= u_visCut) {
            fragColor = texture(u_scene, v_uv);
            return;
        }
    } else {
        if (u_flat > 0.5) {
            fragColor = texture(u_scene, v_uv);
            return;
        }

        intensity = v_intensity;

        if (u_maskOverlay > 0.5) {
            float overlayIntensity = v_intensity;
            fragColor = vec4(vec3(overlayIntensity), overlayIntensity);
            return;
        }
        worldPos = v_world;
    }

    float freq = 4.32;
    float ampWorld = 0.07 * u_effectScale;

    intensity = smoothstep(u_visCut, u_visCut * 2.0, intensity);

    vec2 q = v_world * freq;
    vec2 t = vec2(u_time * 0.24, u_time * 0.18) * (freq / 0.09);
    float breathe = 0.8 + 0.2 * cos(u_time * 78.0);

    vec2 flowv = flow(q + t);
    float el = length(flowv);
    vec2 dir = el > 1e-4 ? flowv / el : vec2(1.0, 0.0);
    vec2 per = vec2(-dir.y, dir.x);
    float base = noise(q * 1.7 + vec2(13.7, 7.1)) - 0.5;

    vec2 offWorld = (flowv * 1.5 + per * (base * 0.3)) * ampWorld * breathe * intensity;
    vec2 offUv = (offWorld * u_zoom) / u_camera_size;
    vec4 color = texture(u_scene, v_uv + offUv);

    fragColor = color;
}
