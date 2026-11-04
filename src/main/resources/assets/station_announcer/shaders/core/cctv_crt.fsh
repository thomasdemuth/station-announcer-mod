#version 150

// A CCTV monitor's picture. Each camera tile passes its position on the
// glass (0..1 across the whole screen) in the vertex colour RG, so the
// scanlines and the vignette belong to the tube, not to each tile.
uniform sampler2D Sampler0;
uniform vec4 ColorModulator;
// x: 1 = black & white   y: scanline/tube strength (0 = flat panel)
// z: time in seconds     w: 1 = picture, 0 = static (no signal)
uniform vec4 CctvParams;

in vec2 texCoord0;
in vec4 vertexColor;

out vec4 fragColor;

float hash(vec2 p) {
    return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
}

void main() {
    vec2 glass = vertexColor.rg;
    float t = CctvParams.z;
    float grain = hash(floor(glass * vec2(320.0, 240.0)) + floor(t * 30.0) * vec2(3.17, 7.73));
    vec3 col;
    if (CctvParams.w < 0.5) {
        float band = 0.85 + 0.15 * sin(glass.y * 40.0 + t * 9.0);
        col = vec3(grain * 0.75 + 0.08) * band;
    } else {
        col = texture(Sampler0, texCoord0).rgb;
        if (CctvParams.x > 0.5) {
            float l = dot(col, vec3(0.299, 0.587, 0.114));
            l = clamp((l - 0.5) * 1.18 + 0.52, 0.0, 1.0);
            col = vec3(l) * vec3(0.93, 1.0, 1.04);
        }
        col += (grain - 0.5) * (0.03 + 0.05 * CctvParams.y);
    }
    float tube = CctvParams.y;
    // Scanlines: 240 lines down the whole glass, plus a slow rolling bright band.
    float lines = 0.5 + 0.5 * cos(glass.y * 240.0 * 6.2831853);
    col *= 1.0 - tube * 0.28 * lines;
    col *= 1.0 + tube * 0.06 * smoothstep(0.0, 0.08, abs(fract(glass.y * 0.5 - t * 0.07) - 0.5) - 0.42);
    // Vignette: a CRT is dimmer at its corners.
    vec2 d = glass - 0.5;
    col *= 1.0 - tube * dot(d, d) * 1.1;
    fragColor = vec4(col, 1.0) * ColorModulator;
}
