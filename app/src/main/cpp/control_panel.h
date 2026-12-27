#pragma once

#include "gl_helpers.h"
#include <limits>

namespace vrp {

// The same rigid transform drives both rendering and controller hit testing.
class ControlPanel {
public:
    struct HitResult {
        float u = std::numeric_limits<float>::quiet_NaN();
        float v = std::numeric_limits<float>::quiet_NaN();
        float rayDistance = 0;
        bool Inside() const { return u >= 0 && u <= 1 && v >= 0 && v <= 1; }
    };

    void Create(GLuint program);
    void Destroy();
    void Place(const gl::Mat4& head);
    HitResult HitTestRay(const float origin[3], const float direction[3]) const;

    GLuint PanelTexture() const { return textures_[0]; }
    GLuint HudTexture() const { return textures_[1]; }

    GLuint StatsTexture() const { return textures_[2]; }

    void Draw(GLuint program, const gl::Mat4 views[2], const gl::Mat4 projections[2],
              const gl::Mat4& head, const HitResult& hit, bool interactive,
              bool showPanel, bool showHud, bool showStats, float elapsed);

private:
    static constexpr float width_ = 1.42f;
    static constexpr float height_ = width_ * 384.f / 1280.f;
    gl::Mat4 pose_ = gl::MakeIdentity();
    GLuint vao_ = 0;
    GLuint vbo_ = 0;
    GLuint ebo_ = 0;
    GLuint textures_[3] = {};
    struct { GLint view, proj, texture, model, opacity, pointer; } loc_{};
    float opacity_ = 0;
    float hudOpacity_ = 0;
};

}  // namespace vrp
