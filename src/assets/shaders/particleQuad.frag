flat in vec4 v_color;
in vec2 v_uv;
in float v_alpha;

out vec4 fragColor;

void main() {
    float r = length(v_uv - 0.5);
    float disc = 1.0 - smoothstep(0.44, 0.5, r);
    fragColor = v_color;
    fragColor.a = v_alpha * disc;
}