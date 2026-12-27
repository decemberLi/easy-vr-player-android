#pragma once

namespace vrp::shaders {

// VR180 hemisphere shader pair. Uses OVR_multiview2 so a single draw renders
// both eyes; the SBS UV split is done in the fragment shader using
// gl_ViewID_OVR.
inline constexpr const char* kVideoVert = R"glsl(#version 320 es
#extension GL_OVR_multiview2 : require
layout(num_views = 2) in;

layout(location = 0) in vec3 a_position;
layout(location = 1) in vec2 a_uv;

uniform mat4 u_view[2];
uniform mat4 u_proj[2];
uniform mat4 u_model;

out vec2 v_uv;

void main() {
    gl_Position = u_proj[gl_ViewID_OVR] * u_view[gl_ViewID_OVR] * u_model * vec4(a_position, 1.0);
    v_uv = a_uv;
}
)glsl";

// Stereo modes match Kotlin NativeBridge.StereoMode:
//   0 = mono (sample full frame)
//   1 = SBS left-right (left eye = left half, right eye = right half)
inline constexpr const char* kVideoFrag = R"glsl(#version 320 es
#extension GL_OVR_multiview2 : require
#extension GL_OES_EGL_image_external_essl3 : require

precision highp float;
in highp vec2 v_uv;

uniform samplerExternalOES u_videoTex;
uniform int u_stereoMode;
uniform highp mat4 u_texTransform;

out vec4 fragColor;

void main() {
    vec2 uv = v_uv;
    if (u_stereoMode == 1) {
        // SBS layout: left half = left eye, right half = right eye.
        uv.x = uv.x * 0.5 + (gl_ViewID_OVR == 0u ? 0.0 : 0.5);
    }
    highp vec2 videoUv = (u_texTransform * vec4(uv, 0.0, 1.0)).xy;
    fragColor = texture(u_videoTex, videoUv);
}
)glsl";

// Control panel and transient HUD share a textured multiview quad.
inline constexpr const char* kPanelVert = R"glsl(#version 320 es
#extension GL_OVR_multiview2 : require
layout(num_views = 2) in;

layout(location = 0) in vec3 a_position;
layout(location = 1) in vec2 a_uv;

uniform mat4 u_view[2];
uniform mat4 u_proj[2];
uniform mat4 u_model;

out vec2 v_uv;

void main() {
    gl_Position = u_proj[gl_ViewID_OVR] * u_view[gl_ViewID_OVR] * u_model * vec4(a_position, 1.0);
    v_uv = vec2(a_uv.x, 1.0 - a_uv.y);
}
)glsl";

inline constexpr const char* kPanelFrag = R"glsl(#version 320 es
#extension GL_OVR_multiview2 : require
precision highp float;
in vec2 v_uv;
uniform sampler2D u_texture;
uniform float u_opacity;
uniform vec3 u_pointer;
out vec4 fragColor;

void main() {
    vec4 color = texture(u_texture, v_uv);
    if (u_pointer.x >= 0.0) {
        float d = length((v_uv - u_pointer.xy) * vec2(textureSize(u_texture, 0)));
        float r = u_pointer.z;
        color = mix(color, vec4(0.015, 0.035, 0.06, 1.0), 1.0 - smoothstep(r + 1.0, r + 3.0, d));
        color = mix(color, vec4(1.0), 1.0 - smoothstep(r - 1.0, r + 0.5, d));
        color = mix(color, vec4(0.14, 0.6, 0.94, 1.0), 1.0 - smoothstep(3.5, 5.0, d));
    }
    fragColor = color * u_opacity;
}
)glsl";

inline constexpr const char* kPointerVert = R"glsl(#version 320 es
#extension GL_OVR_multiview2 : require
layout(num_views = 2) in;

layout(location = 0) in vec3 a_position;

uniform mat4 u_view[2];
uniform mat4 u_proj[2];

void main() {
    gl_Position = u_proj[gl_ViewID_OVR] * u_view[gl_ViewID_OVR] * vec4(a_position, 1.0);
}
)glsl";

inline constexpr const char* kPointerFrag = R"glsl(#version 320 es
#extension GL_OVR_multiview2 : require

precision mediump float;

uniform vec4 u_color;

out vec4 fragColor;

void main() {
    fragColor = u_color;
}
)glsl";

}  // namespace vrp::shaders
