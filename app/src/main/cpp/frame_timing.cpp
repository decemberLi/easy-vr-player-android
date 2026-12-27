#include "frame_timing.h"
#include <EGL/egl.h>
#include <GLES2/gl2ext.h>
#include <algorithm>
#include <cmath>
#include <cstring>

namespace vrp {

void FrameTiming::Init(XrInstance instance, XrSession session, bool match, bool stats) {
    session_ = session;
    if (match) {
        PFN_xrEnumerateDisplayRefreshRatesFB enumerate = nullptr;
        xrGetInstanceProcAddr(instance, "xrEnumerateDisplayRefreshRatesFB",
                              reinterpret_cast<PFN_xrVoidFunction*>(&enumerate));
        xrGetInstanceProcAddr(instance, "xrRequestDisplayRefreshRateFB",
                              reinterpret_cast<PFN_xrVoidFunction*>(&request_));
        xrGetInstanceProcAddr(instance, "xrGetDisplayRefreshRateFB",
                              reinterpret_cast<PFN_xrVoidFunction*>(&get_));
        uint32_t count = 0;
        if (enumerate && request_ && get_ &&
            XR_SUCCEEDED(enumerate(session_, 0, &count, nullptr)) && count) {
            rates_.resize(count);
            if (XR_FAILED(enumerate(session_, count, &count, rates_.data()))) rates_.clear();
            std::sort(rates_.begin(), rates_.end());
        }
    }
    if (stats) {
        GLint n = 0;
        glGetIntegerv(GL_NUM_EXTENSIONS, &n);
        for (int i = 0; i < n; ++i) {
            auto ext = reinterpret_cast<const char*>(glGetStringi(GL_EXTENSIONS, i));
            if (ext && !std::strcmp(ext, "GL_EXT_disjoint_timer_query")) {
                auto bits = reinterpret_cast<PFNGLGETQUERYIVEXTPROC>(eglGetProcAddress("glGetQueryivEXT"));
                GLint precision = 0;
                if (bits) bits(GL_TIME_ELAPSED_EXT, GL_QUERY_COUNTER_BITS_EXT, &precision);
                if (precision > 0) glGenQueries(1, &timer_);
                break;
            }
        }
    }
    ResetWindow();
}

void FrameTiming::ResetWindow() {
    start_ = std::chrono::steady_clock::now();
    slowWindows_ = count_ = 0;
    renderFps = 0;
}

void FrameTiming::Request(float hz) {
    if (XR_SUCCEEDED(request_(session_, hz))) {
        LOGI("requested refresh %.2f Hz for %.2f fps", hz, sourceFps_);
        requested_ = hz;
    } else {
        LOGW("refresh request declined, keeping runtime rate");
        requested_ = 0;
    }
    ResetWindow();
}

void FrameTiming::Tick(float videoFps, XrDuration period) {
    if (displayHz <= 0 && period > 0) displayHz = 1e9f / float(period);
    if (!rates_.empty() && videoFps > 0 && std::abs(videoFps - sourceFps_) > .25f) {
        sourceFps_ = videoFps;
        float target = 0;
        for (float hz : rates_) {
            // Lowest integer multiple, including fractional film rates (23.976, 29.97...).
            if (hz >= 71 && std::abs(hz - std::round(hz / videoFps) * videoFps) < .3f) {
                target = hz;
                break;
            }
        }
        if (target || requested_) Request(target); // 0 returns choice to runtime.
    }
    ++count_;
    const auto now = std::chrono::steady_clock::now();
    const float seconds = std::chrono::duration<float>(now - start_).count();
    if (seconds < 2.f) return;
    renderFps = count_ / seconds;
    start_ = now;
    count_ = 0;
    if (!get_ || XR_FAILED(get_(session_, &displayHz))) {
        if (period > 0) displayHz = 1e9f / float(period);
    }
    // Avoid oscillation. Only step down after two consecutive overloaded windows.
    if (requested_ > 0 && std::abs(displayHz - requested_) < .5f && renderFps < displayHz * .9f) {
        if (++slowWindows_ >= 2) {
            auto lower = std::find_if(rates_.rbegin(), rates_.rend(),
                [&](float hz) { return hz >= 71 && hz < requested_ - .5f; });
            if (lower != rates_.rend()) Request(*lower);
            else requested_ = 0;
        }
    } else slowWindows_ = 0;
}

void FrameTiming::BeginGpu() {
    if (!timer_) return;
    if (pending_) {
        GLint invalid = 0;
        glGetIntegerv(GL_GPU_DISJOINT_EXT, &invalid);
        disjoint_ |= invalid != 0;
        GLuint ready = 0;
        glGetQueryObjectuiv(timer_, GL_QUERY_RESULT_AVAILABLE, &ready);
        if (!ready) return;
        GLuint ns = 0;
        glGetQueryObjectuiv(timer_, GL_QUERY_RESULT, &ns);
        gpuMs = disjoint_ ? 0 : float(ns) / 1e6f;
        pending_ = false;
    }
    if (count_ % 12 == 1) {
        disjoint_ = false;
        glBeginQuery(GL_TIME_ELAPSED_EXT, timer_);
        measuring_ = true;
    }
}

void FrameTiming::EndGpu() {
    if (!measuring_) return;
    glEndQuery(GL_TIME_ELAPSED_EXT);
    measuring_ = false;
    pending_ = true;
}

void FrameTiming::Destroy() {
    if (timer_) glDeleteQueries(1, &timer_);
    *this = FrameTiming{};
}

} // namespace vrp
