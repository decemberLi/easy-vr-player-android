#pragma once

#include "gl_helpers.h"
#include <openxr/openxr.h>
#include <chrono>

namespace vrp {

// Render-thread only. Optional extensions never gate playback.
class FrameTiming {
public:
    void Init(XrInstance instance, XrSession session, bool match, bool stats);
    void ResetWindow();
    void Tick(float videoFps, XrDuration period);
    void BeginGpu();
    void EndGpu();
    void Destroy();
    float displayHz = 0, renderFps = 0, gpuMs = 0;

private:
    XrSession session_ = XR_NULL_HANDLE;
    PFN_xrGetDisplayRefreshRateFB get_ = nullptr;
    PFN_xrRequestDisplayRefreshRateFB request_ = nullptr;
    std::vector<float> rates_;
    float sourceFps_ = 0;
    float requested_ = 0;
    int slowWindows_ = 0;
    std::chrono::steady_clock::time_point start_{};
    int count_ = 0;
    GLuint timer_ = 0;
    bool pending_ = false;
    bool measuring_ = false;
    bool disjoint_ = false;
    void Request(float hz);
};

} // namespace vrp
