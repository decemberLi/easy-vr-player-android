#include "control_panel.h"

#include <cmath>
#include <algorithm>

namespace vrp {

namespace {
struct V { float x, y, z, u, v; };

// Quad in panel-local space, centred at origin, facing -Z, axis-aligned.
constexpr V kQuad[4] = {
    { -0.5f, -0.5f, 0.0f, 0.0f, 0.0f },
    {  0.5f, -0.5f, 0.0f, 1.0f, 0.0f },
    {  0.5f,  0.5f, 0.0f, 1.0f, 1.0f },
    { -0.5f,  0.5f, 0.0f, 0.0f, 1.0f },
};
constexpr uint32_t kQuadIdx[6] = { 0, 1, 2, 0, 2, 3 };
}  // namespace

void ControlPanel::Create(GLuint program) {
    Destroy();
    loc_ = {
        glGetUniformLocation(program, "u_view"),
        glGetUniformLocation(program, "u_proj"),
        glGetUniformLocation(program, "u_texture"),
        glGetUniformLocation(program, "u_model"),
        glGetUniformLocation(program, "u_opacity"),
        glGetUniformLocation(program, "u_pointer"),
    };
    glGenVertexArrays(1, &vao_);
    glBindVertexArray(vao_);

    glGenBuffers(1, &vbo_);
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kQuad), kQuad, GL_STATIC_DRAW);

    glGenBuffers(1, &ebo_);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo_);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(kQuadIdx), kQuadIdx, GL_STATIC_DRAW);

    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, sizeof(V), reinterpret_cast<void*>(offsetof(V, x)));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, sizeof(V), reinterpret_cast<void*>(offsetof(V, u)));

    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);

    glGenTextures(3, textures_);
    glActiveTexture(GL_TEXTURE0);
    for (GLuint texture : textures_) {
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    LOGI("ControlPanel created");
}

void ControlPanel::Destroy() {
    glDeleteTextures(3, textures_);
    textures_[0] = textures_[1] = textures_[2] = 0;
    if (ebo_) { glDeleteBuffers(1, &ebo_); ebo_ = 0; }
    if (vbo_) { glDeleteBuffers(1, &vbo_); vbo_ = 0; }
    if (vao_) { glDeleteVertexArrays(1, &vao_); vao_ = 0; }
    opacity_ = hudOpacity_ = 0;
}

void ControlPanel::Place(const gl::Mat4& head) {
    // Tilt toward the eye midpoint so the near and far edges are equally legible.
    constexpr float pitch = -0.28f;
    auto tilt = gl::MakeIdentity();
    tilt.m[5] = tilt.m[10] = std::cos(pitch);
    tilt.m[6] = std::sin(pitch);
    tilt.m[9] = -tilt.m[6];
    pose_ = gl::Multiply(gl::Multiply(head, tilt), gl::MakeTranslation(0, 0, -1.55f));
}

ControlPanel::HitResult ControlPanel::HitTestRay(const float origin[3], const float direction[3]) const {
    const float* m = pose_.m;
    auto dot = [&](const float* v, int axis) {
        return v[0] * m[axis] + v[1] * m[axis+1] + v[2] * m[axis+2];
    };
    const float dz = dot(direction, 8);
    if (dz >= -0.0001f) return {};
    float offset[3];
    for (int i = 0; i < 3; ++i) offset[i] = origin[i] - m[12+i];
    const float t = -dot(offset, 8) / dz;
    if (t <= 0) return {};
    // Keep out-of-bounds coordinates during a captured drag, even past either endpoint.
    return {0.5f + (dot(offset, 0) + t * dot(direction, 0)) / width_,
            0.5f - (dot(offset, 4) + t * dot(direction, 4)) / height_, t};
}

void ControlPanel::Draw(GLuint program, const gl::Mat4 views[2], const gl::Mat4 projections[2],
                        const gl::Mat4& head, const HitResult& hit, bool interactive,
                        bool showPanel, bool showHud, bool showStats, float elapsed) {
    opacity_ = std::clamp(opacity_ + (showPanel ? elapsed : -elapsed) / .18f, 0.f, 1.f);
    hudOpacity_ = std::clamp(hudOpacity_ + (showHud ? elapsed : -elapsed) / .12f, 0.f, 1.f);
    if (!program || !vao_ || (!showStats && opacity_ == 0 && hudOpacity_ == 0)) return;

    glUseProgram(program);
    glUniformMatrix4fv(loc_.view, 2, GL_FALSE, views[0].m);
    glUniformMatrix4fv(loc_.proj, 2, GL_FALSE, projections[0].m);
    glActiveTexture(GL_TEXTURE0);
    glUniform1i(loc_.texture, 0);
    glEnable(GL_BLEND);
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA); // Android bitmap pixels are premultiplied.
    glBindVertexArray(vao_);
    auto draw = [&](GLuint tex, const gl::Mat4& model, float alpha, bool pointer) {
        glBindTexture(GL_TEXTURE_2D, tex);
        glUniformMatrix4fv(loc_.model, 1, GL_FALSE, model.m);
        glUniform1f(loc_.opacity, alpha * alpha * (3 - 2 * alpha));
        glUniform3f(loc_.pointer,
                    pointer ? hit.u : -1, pointer ? hit.v : -1, interactive ? 14.f : 10.f);
        glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_INT, nullptr);
    };
    if (opacity_ > 0) {
        draw(textures_[0], gl::Multiply(pose_, gl::MakeScale(width_, height_, 1)), opacity_,
             showPanel && hit.Inside());
    }
    if (showStats) {
        const auto stats = gl::Multiply(head, gl::MakeTranslation(-.54f, .48f, -1.5f));
        draw(textures_[2], gl::Multiply(stats, gl::MakeScale(.86f, .3225f, 1)), 1, false);
    }
    if (hudOpacity_ > 0) {
        const auto hud = gl::Multiply(head, gl::MakeTranslation(0, 0, -1.5f));
        draw(textures_[1], gl::Multiply(hud, gl::MakeScale(.56f, .1225f, 1)), hudOpacity_, false);
    }
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glDisable(GL_BLEND);
}

}  // namespace vrp
