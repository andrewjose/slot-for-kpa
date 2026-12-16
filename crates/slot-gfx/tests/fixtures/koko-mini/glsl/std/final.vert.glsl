#version 300 es

layout(std140) uniform UBO
{
    mat4 MVP;
    vec4 FinalViewportSize;
    vec4 p0Size;
    vec4 p0FeedbackSize;
    uint FrameTimeDelta;
    float PARAM_A;
} global;

struct Push
{
    vec4 SourceSize;
    vec4 OriginalSize;
    vec4 OutputSize;
    uint FrameCount;
    float PARAM_B;
};

uniform Push params;

layout(location = 0) in vec4 Position;
out vec2 RARCH_VARYING_0;
layout(location = 1) in vec2 TexCoord;

void main()
{
    gl_Position = global.MVP * Position;
    RARCH_VARYING_0 = TexCoord;
}

