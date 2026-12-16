#version 300 es
precision highp float;
precision highp int;

layout(std140) uniform UBO
{
    highp mat4 MVP;
    highp vec4 FinalViewportSize;
    highp vec4 p0Size;
    highp vec4 p0FeedbackSize;
    uint FrameTimeDelta;
    highp float PARAM_A;
} global;

struct Push
{
    highp vec4 SourceSize;
    highp vec4 OriginalSize;
    highp vec4 OutputSize;
    uint FrameCount;
    highp float PARAM_B;
};

uniform Push params;

uniform highp sampler2D Source;
uniform highp sampler2D p0;
uniform highp sampler2D lut1;

in highp vec2 RARCH_VARYING_0;
layout(location = 0) out highp vec4 FragColor;

void main()
{
    highp vec2 uv = RARCH_VARYING_0;
    highp vec4 a = texture(Source, uv);
    highp vec4 b = texture(p0, uv + (global.p0Size.zw * 0.5));
    highp vec4 l = texture(lut1, uv);
    highp float odd = float(params.FrameCount & 1u);
    highp vec2 px = uv * global.FinalViewportSize.xy;
    highp float band = mod(floor(px.y * 0.125), 2.0);
    highp vec3 c = mix(a.rgb, b.rgb / vec3(3.0), vec3(0.25)) * params.PARAM_B;
    c += vec3(0.0, 0.0, 0.100000001490116119384765625 * b.a);
    c *= (1.0 - ((0.1500000059604644775390625 * band) * odd));
    c += (l.rgb + vec3(l.a));
    FragColor = vec4(clamp(c, vec3(0.0), vec3(1.0)), 1.0);
}

