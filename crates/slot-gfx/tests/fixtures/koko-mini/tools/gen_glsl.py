import os, sys
D = sys.argv[1]
VHEAD = """#version 300 es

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

"""
FHEAD = """#version 300 es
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

"""
ACCUM = FHEAD + """uniform highp sampler2D Source;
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

"""
UP2 = FHEAD + """uniform highp sampler2D Source;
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

"""
FINAL = FHEAD + """uniform highp sampler2D Source;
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

"""
for p, frag in (("accum", ACCUM), ("up2", UP2), ("final", FINAL)):
    open(os.path.join(D, p + ".vert.glsl"), "w").write(VHEAD)
    open(os.path.join(D, p + ".frag.glsl"), "w").write(frag)
