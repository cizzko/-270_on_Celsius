uniform vec2 u_logical_ratio;
uniform vec2 u_camera_pos;
uniform float u_time;

layout(location = 0) in vec2 a_quad;
layout(location = 1) in vec2 a_pos;
layout(location = 2) in float a_size;
layout(location = 3) in float a_alpha;
layout(location = 4) in float a_angle;
layout(location = 5) in float a_pulse;
layout(location = 6) in float a_texIndex;
layout(location = 7) in float a_color;

out vec2 v_uv;
out float v_alpha;
out float v_pulse;
flat out vec4 v_color;

void main() {
    float c = cos(a_angle);
    float s = sin(a_angle);
    vec2 corner = (a_quad - 0.5) * a_size;
    vec2 rotated = vec2(corner.x * c - corner.y * s,
                        corner.x * s + corner.y * c);
    vec2 world = a_pos - u_camera_pos + rotated;
    v_uv = a_quad;
    v_alpha = a_alpha;
    v_pulse = a_pulse;
    int bits = floatBitsToInt(a_color);
    v_color = vec4(
            float((bits >> 24) & 0xFF) / 255.0,
            float((bits >> 16) & 0xFF) / 255.0,
            float((bits >> 8) & 0xFF) / 255.0,
            1.0);
    gl_Position = vec4(world * u_logical_ratio, 0, 1);
}
