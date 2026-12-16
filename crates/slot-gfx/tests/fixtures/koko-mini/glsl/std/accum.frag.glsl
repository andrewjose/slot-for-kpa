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
uniform highp sampler2D p0Feedback;

in highp vec2 RARCH_VARYING_0;
layout(location = 0) out highp vec4 FragColor;

void main()
{
    highp vec2 uv = RARCH_VARYING_0;
    highp vec4 s = texture(Source, uv);
    // p0FeedbackSize == SourceSize for this pass: the offset is 0 when both are filled right.
    highp vec4 f = texture(p0Feedback, uv + (global.p0FeedbackSize.zw - params.SourceSize.zw));
    // Feedback accumulates to 3x the input: values above 1 need a float target.
    FragColor = vec4(mix(s.rgb, f.rgb, vec3(0.5)) * 1.5, global.PARAM_A + float(global.FrameTimeDelta) * 9.9999999747524270787835121154785e-07);
}

