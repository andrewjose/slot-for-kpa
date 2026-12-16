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

in highp vec2 RARCH_VARYING_0;
layout(location = 0) out highp vec4 FragColor;

void main()
{
    highp vec2 uv = RARCH_VARYING_0;
    highp vec2 d = params.SourceSize.zw * 0.5;
    highp vec4 a = (texture(Source, uv + d) + texture(Source, uv - d)) * 0.5;
    // Mip level 1 of the pass-0 output (needs glGenerateMipmap after pass 0).
    highp vec4 b = textureLod(p0, uv, 1.0);
    // Both ratios are 1 when OutputSize, SourceSize, OriginalSize and p0Size are filled right.
    highp float k = (params.OutputSize.x / (2.0 * params.SourceSize.x)) * (params.OriginalSize.y / global.p0Size.y);
    FragColor = vec4((mix(a.rgb, b.rgb, vec3(0.5)) * k) / vec3(3.0), 1.0);
}

