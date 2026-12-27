#include "openxr_app.h"
#include "shaders.h"

#include <EGL/eglext.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>

#define XR_OK(call)                                                            \
    do {                                                                       \
        XrResult _r = (call);                                                  \
        if (XR_FAILED(_r)) {                                                   \
            char _s[XR_MAX_RESULT_STRING_SIZE] = {0};                          \
            if (instance_ != XR_NULL_HANDLE) xrResultToString(instance_, _r, _s); \
            LOGE("OpenXR call failed (%s): %s", #call, _s[0] ? _s : "?");      \
            return false;                                                      \
        }                                                                      \
    } while (0)

#define XR_TRY(call)                                                           \
    do {                                                                       \
        XrResult _r = (call);                                                  \
        if (XR_FAILED(_r)) {                                                   \
            char _s[XR_MAX_RESULT_STRING_SIZE] = {0};                          \
            if (instance_ != XR_NULL_HANDLE) xrResultToString(instance_, _r, _s); \
            LOGW("OpenXR call failed (%s): %s", #call, _s[0] ? _s : "?");      \
        }                                                                      \
    } while (0)

namespace vrp {

namespace {

int ScaleSwapchainDimension(uint32_t recommended, uint32_t maxValue, float scale) {
    int scaled = std::max(1, int(std::lround(float(recommended) * scale)));
    if (maxValue > 0) scaled = std::min(scaled, int(maxValue));
    return scaled;
}

int ChooseFramebufferSamples(int target) {
    GLint maxSamples = 1;
    glGetIntegerv(GL_MAX_SAMPLES, &maxSamples);
    if (maxSamples < 2) return 1;
    return std::min(target, int(maxSamples));
}

bool InitializeLoader(JavaVM* jvm, jobject appContext) {
    PFN_xrInitializeLoaderKHR pfnXrInitializeLoaderKHR = nullptr;
    XrResult r = xrGetInstanceProcAddr(
        XR_NULL_HANDLE, "xrInitializeLoaderKHR",
        reinterpret_cast<PFN_xrVoidFunction*>(&pfnXrInitializeLoaderKHR));
    if (XR_FAILED(r) || !pfnXrInitializeLoaderKHR) {
        LOGE("xrInitializeLoaderKHR proc not found");
        return false;
    }
    XrLoaderInitInfoAndroidKHR init = { XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR };
    init.applicationVM = jvm;
    init.applicationContext = appContext;
    XrResult r2 = pfnXrInitializeLoaderKHR(reinterpret_cast<XrLoaderInitInfoBaseHeaderKHR*>(&init));
    if (XR_FAILED(r2)) {
        LOGE("xrInitializeLoaderKHR failed: %d", r2);
        return false;
    }
    return true;
}

JNIEnv* AttachThread(JavaVM* jvm) {
    JNIEnv* env = nullptr;
    if (jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args{ JNI_VERSION_1_6, "vrp-render", nullptr };
    if (jvm->AttachCurrentThread(&env, &args) != JNI_OK) return nullptr;
    return env;
}

bool IsInstanceExtensionAvailable(const char* name) {
    uint32_t count = 0;
    XrResult countResult = xrEnumerateInstanceExtensionProperties(nullptr, 0, &count, nullptr);
    if (XR_FAILED(countResult) || count == 0) return false;

    std::vector<XrExtensionProperties> extensions(count, { XR_TYPE_EXTENSION_PROPERTIES });
    XrResult enumResult = xrEnumerateInstanceExtensionProperties(nullptr, count, &count, extensions.data());
    if (XR_FAILED(enumResult)) return false;

    for (const auto& extension : extensions) {
        if (std::strcmp(extension.extensionName, name) == 0) return true;
    }
    return false;
}

bool Normalize3(float& x, float& y, float& z) {
    float len = std::sqrt(x * x + y * y + z * z);
    if (len <= 1e-5f) return false;
    x /= len;
    y /= len;
    z /= len;
    return true;
}

void RotateVectorByQuat(const XrQuaternionf& q,
                        float vx, float vy, float vz,
                        float& ox, float& oy, float& oz) {
    float uvx = q.y * vz - q.z * vy;
    float uvy = q.z * vx - q.x * vz;
    float uvz = q.x * vy - q.y * vx;

    float uuvx = q.y * uvz - q.z * uvy;
    float uuvy = q.z * uvx - q.x * uvz;
    float uuvz = q.x * uvy - q.y * uvx;

    ox = vx + 2.0f * (q.w * uvx + uuvx);
    oy = vy + 2.0f * (q.w * uvy + uuvy);
    oz = vz + 2.0f * (q.w * uvz + uuvz);
}

}  // namespace

OpenXRApp& OpenXRApp::Get() {
    static OpenXRApp inst;
    return inst;
}

bool OpenXRApp::EnsureLoaderInitialized(JNIEnv* env, jobject activity) {
    if (appContextGlobal_) return true;

    // The Android loader reuses this exact JNI handle on subsequent extension
    // queries. Keep the Application (never an Activity) for the process lifetime.
    jclass cls = env->GetObjectClass(activity);
    jmethodID getContext = env->GetMethodID(cls, "getApplicationContext", "()Landroid/content/Context;");
    env->DeleteLocalRef(cls);
    if (!getContext) return false;
    jobject context = env->CallObjectMethod(activity, getContext);
    if (env->ExceptionCheck() || !context) return false;
    jobject global = env->NewGlobalRef(context);
    env->DeleteLocalRef(context);
    if (!global) return false;

    if (!InitializeLoader(jvm_, global)) {
        env->DeleteGlobalRef(global);
        return false;
    }
    appContextGlobal_ = global;
    return true;
}

void OpenXRApp::Create(JNIEnv* env, JavaVM* jvm, jobject activity,
                       float scale, int samples, bool match, bool stats) {
    if (running_.load()) return;
    jvm_ = jvm;
    scale_ = scale;
    samples_ = samples;
    matchRate_ = match;
    showStats_ = stats;
    videoFps_ = 0;
    sessionActive_ = false;
    textureReady_ = false;
    initFailed_ = false;

    if (!EnsureLoaderInitialized(env, activity)) {
        LOGE("Create: failed to initialize Android OpenXR loader");
        initFailed_ = true;
        return;
    }
    activityGlobal_ = env->NewGlobalRef(activity);
    jclass activityClass = env->GetObjectClass(activity);
    midVrFrame_ = env->GetMethodID(activityClass, "onVrFrame", "(IIIIFFFFFFFFFFF)I");
    env->DeleteLocalRef(activityClass);
    if (!activityGlobal_ || !midVrFrame_ || !CreateXrInstance()) {
        if (activityGlobal_) env->DeleteGlobalRef(activityGlobal_);
        activityGlobal_ = nullptr;
        initFailed_ = true;
        return;
    }

    running_ = true;
    renderThread_ = std::thread(&OpenXRApp::RenderThreadMain, this);
}

void OpenXRApp::Destroy() {
    running_ = false;
    resumed_ = false;
    if (renderThread_.joinable()) renderThread_.join();
    JNIEnv* env = AttachThread(jvm_);
    if (env) {
        std::lock_guard<std::mutex> g(pendingMutex_);
        if (pendingSurfaceTexture_) {
            env->DeleteGlobalRef(pendingSurfaceTexture_);
            pendingSurfaceTexture_ = nullptr;
        }
        needsAttach_ = false;
        if (activityGlobal_) { env->DeleteGlobalRef(activityGlobal_); activityGlobal_ = nullptr; }
    }
    midVrFrame_ = nullptr;
    textureReady_ = false;
    initFailed_ = false;
}

void OpenXRApp::Resume() { resumed_ = true; }
void OpenXRApp::Pause()  { resumed_ = false; }

GLuint OpenXRApp::AcquireVideoTextureId() {
    while (running_.load() &&
           !initFailed_.load(std::memory_order_acquire) &&
           !textureReady_.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    if (!textureReady_.load(std::memory_order_acquire)) {
        LOGE("AcquireVideoTextureId: renderer did not create a video texture");
        return 0;
    }
    return videoTex_.TextureId();
}

void OpenXRApp::BindVideoSurfaceTexture(JNIEnv* env, jobject surfaceTexture) {
    std::lock_guard<std::mutex> g(pendingMutex_);
    if (pendingSurfaceTexture_) {
        env->DeleteGlobalRef(pendingSurfaceTexture_);
        pendingSurfaceTexture_ = nullptr;
    }
    pendingSurfaceTexture_ = surfaceTexture ? env->NewGlobalRef(surfaceTexture) : nullptr;
    needsAttach_ = (pendingSurfaceTexture_ != nullptr);
}

// =============================================================================
// Render thread

void OpenXRApp::RenderThreadMain() {
    LOGI("render thread starting");
    JNIEnv* env = AttachThread(jvm_);
    if (!env) {
        LOGE("render thread JNIEnv attach failed");
        initFailed_ = true;
        running_ = false;
        return;
    }

    if (!InitXr(env)) {
        LOGE("InitXr failed; render thread exiting");
        initFailed_ = true;
        running_ = false;
        DestroyXr();
        if (jvm_) jvm_->DetachCurrentThread();
        return;
    }
    if (!InitEgl()) {
        LOGE("InitEgl failed");
        initFailed_ = true;
        running_ = false;
        DestroyXr();
        if (jvm_) jvm_->DetachCurrentThread();
        return;
    }
    if (!InitGlResources()) {
        LOGE("InitGlResources failed");
        initFailed_ = true;
        running_ = false;
        DestroyGlResources();
        DestroyEgl();
        DestroyXr();
        if (jvm_) jvm_->DetachCurrentThread();
        return;
    }

    while (running_.load()) {
        HandleEvents();

        // Apply pending SurfaceTexture binding on the GL thread.
        {
            std::lock_guard<std::mutex> g(pendingMutex_);
            if (needsAttach_) {
                videoTex_.SetSurfaceTexture(env, pendingSurfaceTexture_);
                if (pendingSurfaceTexture_) {
                    env->DeleteGlobalRef(pendingSurfaceTexture_);
                    pendingSurfaceTexture_ = nullptr;
                }
                videoTex_.AttachToGl(env);
                needsAttach_ = false;
            }
        }

        if (sessionActive_.load()) {
            RenderFrame(env);
        } else {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
    }

    DestroyGlResources();
    // HandleEvents ends the session on STOPPING. On forced teardown
    // DestroyXr destroys the session directly, even if it never began.
    DestroyEgl();
    DestroyXr();
    if (jvm_) jvm_->DetachCurrentThread();
    LOGI("render thread exited");
}

// =============================================================================
// XR

bool OpenXRApp::CreateXrInstance() {
    std::vector<const char*> extensions = {
        XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME,
        XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
    };
    matchRate_ = matchRate_ && IsInstanceExtensionAvailable(XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    if (matchRate_) extensions.push_back(XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    if (IsInstanceExtensionAvailable(XR_META_TOUCH_CONTROLLER_PLUS_EXTENSION_NAME)) {
        extensions.push_back(XR_META_TOUCH_CONTROLLER_PLUS_EXTENSION_NAME);
        LOGI("enabled optional extension %s", XR_META_TOUCH_CONTROLLER_PLUS_EXTENSION_NAME);
    }

    XrInstanceCreateInfoAndroidKHR androidInfo{ XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR };
    androidInfo.applicationVM = jvm_;
    androidInfo.applicationActivity = activityGlobal_;

    XrApplicationInfo appInfo{};
    std::strncpy(appInfo.applicationName, "vr-player", XR_MAX_APPLICATION_NAME_SIZE - 1);
    appInfo.applicationVersion = 1;
    std::strncpy(appInfo.engineName, "custom", XR_MAX_ENGINE_NAME_SIZE - 1);
    appInfo.engineVersion = 1;
    appInfo.apiVersion = XR_CURRENT_API_VERSION;

    XrInstanceCreateInfo ci{ XR_TYPE_INSTANCE_CREATE_INFO };
    ci.next = &androidInfo;
    ci.applicationInfo = appInfo;
    ci.enabledExtensionCount = uint32_t(extensions.size());
    ci.enabledExtensionNames = extensions.data();

    XR_OK(xrCreateInstance(&ci, &instance_));
    LOGI("xrCreateInstance ok instance=%p", instance_);
    return true;
}

bool OpenXRApp::InitXr(JNIEnv* env) {
    if (instance_ == XR_NULL_HANDLE) {
        LOGE("InitXr: OpenXR instance was not created");
        return false;
    }

    XrSystemGetInfo sysInfo{ XR_TYPE_SYSTEM_GET_INFO };
    sysInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    XR_OK(xrGetSystem(instance_, &sysInfo, &systemId_));
    LOGI("system id=%llu", (unsigned long long)systemId_);

    uint32_t viewCount = 0;
    XR_OK(xrEnumerateViewConfigurationViews(
        instance_, systemId_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &viewCount, nullptr));
    if (viewCount != 2) { LOGE("expected 2 views, got %u", viewCount); return false; }
    for (auto& v : viewConfigs_) v = { XR_TYPE_VIEW_CONFIGURATION_VIEW };
    XR_OK(xrEnumerateViewConfigurationViews(
        instance_, systemId_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 2, &viewCount, viewConfigs_));
    LOGI("eye recommended=%dx%d max=%dx%d samples recommended=%u max=%u",
         viewConfigs_[0].recommendedImageRectWidth,
         viewConfigs_[0].recommendedImageRectHeight,
         viewConfigs_[0].maxImageRectWidth,
         viewConfigs_[0].maxImageRectHeight,
         viewConfigs_[0].recommendedSwapchainSampleCount,
         viewConfigs_[0].maxSwapchainSampleCount);

    return true;
}

void OpenXRApp::DestroyXr() {
    if (aimSpace_[0]) { xrDestroySpace(aimSpace_[0]); aimSpace_[0] = XR_NULL_HANDLE; }
    if (aimSpace_[1]) { xrDestroySpace(aimSpace_[1]); aimSpace_[1] = XR_NULL_HANDLE; }
    if (actionSet_)   { xrDestroyActionSet(actionSet_); actionSet_ = XR_NULL_HANDLE; }
    if (swapchain_)   { xrDestroySwapchain(swapchain_); swapchain_ = XR_NULL_HANDLE; }
    if (localSpace_)  { xrDestroySpace(localSpace_); localSpace_ = XR_NULL_HANDLE; }
    if (session_)     { xrDestroySession(session_); session_ = XR_NULL_HANDLE; }
    if (instance_)    { xrDestroyInstance(instance_); instance_ = XR_NULL_HANDLE; }
}

bool OpenXRApp::InitEgl() {
    eglDisplay_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (eglDisplay_ == EGL_NO_DISPLAY) { LOGE("eglGetDisplay failed"); return false; }
    EGLint major = 0, minor = 0;
    if (!eglInitialize(eglDisplay_, &major, &minor)) { LOGE("eglInitialize failed"); return false; }
    LOGI("EGL initialised %d.%d", major, minor);

    const EGLint configAttribs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_BLUE_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_RED_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 0,
        EGL_STENCIL_SIZE, 0,
        EGL_SAMPLES, 0,
        EGL_NONE,
    };
    EGLint numConfigs = 0;
    if (!eglChooseConfig(eglDisplay_, configAttribs, &eglConfig_, 1, &numConfigs) || numConfigs == 0) {
        LOGE("eglChooseConfig failed");
        return false;
    }

    const EGLint contextAttribs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    eglContext_ = eglCreateContext(eglDisplay_, eglConfig_, EGL_NO_CONTEXT, contextAttribs);
    if (eglContext_ == EGL_NO_CONTEXT) { LOGE("eglCreateContext failed"); return false; }

    const EGLint pbufAttribs[] = { EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE };
    eglPbuffer_ = eglCreatePbufferSurface(eglDisplay_, eglConfig_, pbufAttribs);
    if (eglPbuffer_ == EGL_NO_SURFACE) { LOGE("eglCreatePbufferSurface failed"); return false; }

    if (!eglMakeCurrent(eglDisplay_, eglPbuffer_, eglPbuffer_, eglContext_)) {
        LOGE("eglMakeCurrent failed");
        return false;
    }
    LOGI("EGL context current");
    return true;
}

void OpenXRApp::DestroyEgl() {
    if (eglDisplay_ != EGL_NO_DISPLAY) {
        eglMakeCurrent(eglDisplay_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (eglPbuffer_ != EGL_NO_SURFACE) eglDestroySurface(eglDisplay_, eglPbuffer_);
        if (eglContext_ != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay_, eglContext_);
        eglTerminate(eglDisplay_);
    }
    eglDisplay_ = EGL_NO_DISPLAY;
    eglContext_ = EGL_NO_CONTEXT;
    eglPbuffer_ = EGL_NO_SURFACE;
    eglConfig_  = nullptr;
}

bool OpenXRApp::InitGlResources() {
    // OpenGL ES requirements check (must be called after instance, before session).
    PFN_xrVoidFunction reqFn = nullptr;
    XR_OK(xrGetInstanceProcAddr(instance_, "xrGetOpenGLESGraphicsRequirementsKHR", &reqFn));
    auto pfnReq = reinterpret_cast<PFN_xrGetOpenGLESGraphicsRequirementsKHR>(reqFn);
    XrGraphicsRequirementsOpenGLESKHR req{ XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR };
    XR_OK(pfnReq(instance_, systemId_, &req));
    LOGI("OpenGL ES required min=0x%llx max=0x%llx",
         (unsigned long long)req.minApiVersionSupported,
         (unsigned long long)req.maxApiVersionSupported);

    // Session.
    XrGraphicsBindingOpenGLESAndroidKHR binding{ XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR };
    binding.display = eglDisplay_;
    binding.config  = eglConfig_;
    binding.context = eglContext_;

    XrSessionCreateInfo sci{ XR_TYPE_SESSION_CREATE_INFO };
    sci.next = &binding;
    sci.systemId = systemId_;
    XR_OK(xrCreateSession(instance_, &sci, &session_));
    LOGI("xrCreateSession ok");

    XrReferenceSpaceCreateInfo rsci{ XR_TYPE_REFERENCE_SPACE_CREATE_INFO };
    rsci.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    rsci.poseInReferenceSpace.orientation = { 0, 0, 0, 1 };
    rsci.poseInReferenceSpace.position = { 0, 0, 0 };
    XR_OK(xrCreateReferenceSpace(session_, &rsci, &localSpace_));

    // Swapchain — single multiview swapchain with 2 array layers. The OpenXR
    // swapchain remains single-sample; MSAA is resolved into it by the FBO when
    // GL_OVR_multiview_multisampled_render_to_texture is available.
    swapchainWidth_  = ScaleSwapchainDimension(viewConfigs_[0].recommendedImageRectWidth,
                                               viewConfigs_[0].maxImageRectWidth, scale_);
    swapchainHeight_ = ScaleSwapchainDimension(viewConfigs_[0].recommendedImageRectHeight,
                                               viewConfigs_[0].maxImageRectHeight, scale_);

    XrSwapchainCreateInfo scci{ XR_TYPE_SWAPCHAIN_CREATE_INFO };
    scci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
    scci.format = GL_SRGB8_ALPHA8;
    scci.sampleCount = 1;
    scci.width  = uint32_t(swapchainWidth_);
    scci.height = uint32_t(swapchainHeight_);
    scci.faceCount = 1;
    scci.arraySize = 2;
    scci.mipCount = 1;
    XR_OK(xrCreateSwapchain(session_, &scci, &swapchain_));

    uint32_t imgCount = 0;
    XR_OK(xrEnumerateSwapchainImages(swapchain_, 0, &imgCount, nullptr));
    swapchainImages_.assign(imgCount, { XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR });
    XR_OK(xrEnumerateSwapchainImages(
        swapchain_, imgCount, &imgCount,
        reinterpret_cast<XrSwapchainImageBaseHeader*>(swapchainImages_.data())));
    LOGI("swapchain %dx%d images=%u renderScale=%.2f",
         swapchainWidth_, swapchainHeight_, imgCount, scale_);

    // Actions: trigger (float) + aim pose, on left/right hand.
    XrActionSetCreateInfo asci{ XR_TYPE_ACTION_SET_CREATE_INFO };
    std::strcpy(asci.actionSetName, "vrp_panel");
    std::strcpy(asci.localizedActionSetName, "VR Player Panel");
    asci.priority = 0;
    XR_OK(xrCreateActionSet(instance_, &asci, &actionSet_));

    XR_OK(xrStringToPath(instance_, "/user/hand/left",  &subactionPaths_[0]));
    XR_OK(xrStringToPath(instance_, "/user/hand/right", &subactionPaths_[1]));

    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "trigger");
        std::strcpy(aci.localizedActionName, "Select");
        aci.actionType = XR_ACTION_TYPE_FLOAT_INPUT;
        aci.countSubactionPaths = 2;
        aci.subactionPaths = subactionPaths_;
        XR_OK(xrCreateAction(actionSet_, &aci, &triggerAction_));
    }
    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "aim");
        std::strcpy(aci.localizedActionName, "Aim Pose");
        aci.actionType = XR_ACTION_TYPE_POSE_INPUT;
        aci.countSubactionPaths = 2;
        aci.subactionPaths = subactionPaths_;
        XR_OK(xrCreateAction(actionSet_, &aci, &aimPoseAction_));
    }
    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "button_a");
        std::strcpy(aci.localizedActionName, "A");
        aci.actionType = XR_ACTION_TYPE_BOOLEAN_INPUT;
        aci.countSubactionPaths = 1;
        aci.subactionPaths = &subactionPaths_[1];
        XR_OK(xrCreateAction(actionSet_, &aci, &buttonAAction_));
    }
    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "button_b");
        std::strcpy(aci.localizedActionName, "B");
        aci.actionType = XR_ACTION_TYPE_BOOLEAN_INPUT;
        aci.countSubactionPaths = 1;
        aci.subactionPaths = &subactionPaths_[1];
        XR_OK(xrCreateAction(actionSet_, &aci, &buttonBAction_));
    }
    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "thumbstick_x");
        std::strcpy(aci.localizedActionName, "Thumbstick X");
        aci.actionType = XR_ACTION_TYPE_FLOAT_INPUT;
        aci.countSubactionPaths = 2;
        aci.subactionPaths = subactionPaths_;
        XR_OK(xrCreateAction(actionSet_, &aci, &thumbstickXAction_));
    }
    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "thumbstick_y");
        std::strcpy(aci.localizedActionName, "Thumbstick Y");
        aci.actionType = XR_ACTION_TYPE_FLOAT_INPUT;
        aci.countSubactionPaths = 2;
        aci.subactionPaths = subactionPaths_;
        XR_OK(xrCreateAction(actionSet_, &aci, &thumbstickYAction_));
    }
    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "thumbstick_click");
        std::strcpy(aci.localizedActionName, "Thumbstick Click");
        aci.actionType = XR_ACTION_TYPE_BOOLEAN_INPUT;
        aci.countSubactionPaths = 2;
        aci.subactionPaths = subactionPaths_;
        XR_OK(xrCreateAction(actionSet_, &aci, &thumbstickClickAction_));
    }

    {
        XrActionCreateInfo aci{ XR_TYPE_ACTION_CREATE_INFO };
        std::strcpy(aci.actionName, "feedback");
        std::strcpy(aci.localizedActionName, "Button feedback");
        aci.actionType = XR_ACTION_TYPE_VIBRATION_OUTPUT;
        aci.countSubactionPaths = 2;
        aci.subactionPaths = subactionPaths_;
        XR_OK(xrCreateAction(actionSet_, &aci, &hapticAction_));
    }
    XrPath leftHaptic, rightHaptic;
    XR_OK(xrStringToPath(instance_, "/user/hand/left/output/haptic", &leftHaptic));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/output/haptic", &rightHaptic));
    XrPath leftTrig, rightTrig, leftAim, rightAim;
    XrPath rightA, rightB;
    XrPath leftThumbX, rightThumbX, leftThumbY, rightThumbY;
    XrPath leftThumbClick, rightThumbClick;
    XR_OK(xrStringToPath(instance_, "/user/hand/left/input/trigger/value", &leftTrig));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/trigger/value", &rightTrig));
    XR_OK(xrStringToPath(instance_, "/user/hand/left/input/aim/pose", &leftAim));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/aim/pose", &rightAim));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/a/click", &rightA));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/b/click", &rightB));
    XR_OK(xrStringToPath(instance_, "/user/hand/left/input/thumbstick/x", &leftThumbX));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/thumbstick/x", &rightThumbX));
    XR_OK(xrStringToPath(instance_, "/user/hand/left/input/thumbstick/y", &leftThumbY));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/thumbstick/y", &rightThumbY));
    XR_OK(xrStringToPath(instance_, "/user/hand/left/input/thumbstick/click", &leftThumbClick));
    XR_OK(xrStringToPath(instance_, "/user/hand/right/input/thumbstick/click", &rightThumbClick));

    std::array<XrActionSuggestedBinding, 14> suggested = {{
        { hapticAction_, leftHaptic },
        { hapticAction_, rightHaptic },
        { triggerAction_, leftTrig },
        { triggerAction_, rightTrig },
        { aimPoseAction_, leftAim },
        { aimPoseAction_, rightAim },
        { buttonAAction_, rightA },
        { buttonBAction_, rightB },
        { thumbstickXAction_, leftThumbX },
        { thumbstickXAction_, rightThumbX },
        { thumbstickYAction_, leftThumbY },
        { thumbstickYAction_, rightThumbY },
        { thumbstickClickAction_, leftThumbClick },
        { thumbstickClickAction_, rightThumbClick },
    }};
    auto suggestBindings = [&](const char* profilePath) -> bool {
        XrPath profile = XR_NULL_PATH;
        XrResult pathResult = xrStringToPath(instance_, profilePath, &profile);
        if (XR_FAILED(pathResult)) {
            LOGW("controller profile path unsupported: %s result=%d", profilePath, pathResult);
            return false;
        }
        XrInteractionProfileSuggestedBinding ipsb{ XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING };
        ipsb.interactionProfile = profile;
        ipsb.countSuggestedBindings = uint32_t(suggested.size());
        ipsb.suggestedBindings = suggested.data();
        XrResult suggestResult = xrSuggestInteractionProfileBindings(instance_, &ipsb);
        if (XR_FAILED(suggestResult)) {
            LOGW("controller binding suggestion failed: %s result=%d", profilePath, suggestResult);
            return false;
        }
        LOGI("controller bindings suggested for %s", profilePath);
        return true;
    };

    bool suggestedAny = false;
    suggestedAny |= suggestBindings("/interaction_profiles/meta/touch_plus_controller");
    suggestedAny |= suggestBindings("/interaction_profiles/oculus/touch_controller");
    if (!suggestedAny) {
        LOGE("failed to suggest bindings for any Touch controller profile");
        return false;
    }

    {
        XrSessionActionSetsAttachInfo ai{ XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO };
        ai.countActionSets = 1;
        ai.actionSets = &actionSet_;
        XR_OK(xrAttachSessionActionSets(session_, &ai));
    }

    for (int i = 0; i < 2; ++i) {
        XrActionSpaceCreateInfo asci{ XR_TYPE_ACTION_SPACE_CREATE_INFO };
        asci.action = aimPoseAction_;
        asci.subactionPath = subactionPaths_[i];
        asci.poseInActionSpace.orientation = { 0, 0, 0, 1 };
        XR_OK(xrCreateActionSpace(session_, &asci, &aimSpace_[i]));
    }

    // GL resources.
    videoProgram_ = gl::LinkProgram(shaders::kVideoVert, shaders::kVideoFrag);
    panelProgram_ = gl::LinkProgram(shaders::kPanelVert, shaders::kPanelFrag);
    pointerProgram_ = gl::LinkProgram(shaders::kPointerVert, shaders::kPointerFrag);
    if (!videoProgram_ || !panelProgram_ || !pointerProgram_) return false;

    videoLoc_ = {
        glGetUniformLocation(videoProgram_, "u_view"),
        glGetUniformLocation(videoProgram_, "u_proj"),
        glGetUniformLocation(videoProgram_, "u_model"),
        glGetUniformLocation(videoProgram_, "u_videoTex"),
        glGetUniformLocation(videoProgram_, "u_stereoMode"),
        glGetUniformLocation(videoProgram_, "u_texTransform"),
    };
    pointerLoc_ = {
        glGetUniformLocation(pointerProgram_, "u_view"),
        glGetUniformLocation(pointerProgram_, "u_proj"),
        glGetUniformLocation(pointerProgram_, "u_color"),
    };
    timing_.Init(instance_, session_, matchRate_, showStats_);
    glDisable(GL_DEPTH_TEST);
    mesh_.Create(2.0f, 180.0f, 180.0f);
    panel_.Create(panelProgram_);
    if (!CreatePointerResources()) return false;
    placementPending_ = true;
    triggerHeld_[0] = triggerHeld_[1] = false;
    lastFrame_ = std::chrono::steady_clock::now();
    videoTex_.CreateTexture();
    fbo_.Create(swapchainWidth_, swapchainHeight_, ChooseFramebufferSamples(samples_));
    textureReady_ = true;

    return true;
}

void OpenXRApp::DestroyGlResources() {
    JNIEnv* env = AttachThread(jvm_);
    if (env) videoTex_.ClearSurfaceTexture(env);
    timing_.Destroy();
    fbo_.Destroy();
    videoTex_.Destroy();
    DestroyPointerResources();
    panel_.Destroy();
    mesh_.Destroy();
    if (pointerProgram_) { glDeleteProgram(pointerProgram_); pointerProgram_ = 0; }
    if (panelProgram_) { glDeleteProgram(panelProgram_); panelProgram_ = 0; }
    if (videoProgram_) { glDeleteProgram(videoProgram_); videoProgram_ = 0; }
}

bool OpenXRApp::CreatePointerResources() {
    glGenVertexArrays(1, &pointerVao_);
    glBindVertexArray(pointerVao_);

    glGenBuffers(1, &pointerVbo_);
    glBindBuffer(GL_ARRAY_BUFFER, pointerVbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(float) * 6, nullptr, GL_DYNAMIC_DRAW);

    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, sizeof(float) * 3, nullptr);

    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    return pointerVao_ != 0 && pointerVbo_ != 0;
}

void OpenXRApp::DestroyPointerResources() {
    if (pointerVbo_) { glDeleteBuffers(1, &pointerVbo_); pointerVbo_ = 0; }
    if (pointerVao_) { glDeleteVertexArrays(1, &pointerVao_); pointerVao_ = 0; }
}

bool OpenXRApp::LocateControllerRay(int hand, XrTime displayTime, ControllerRay& ray) {
    ray = {};
    if (hand < 0 || hand >= 2 || aimSpace_[hand] == XR_NULL_HANDLE) return false;

    XrSpaceLocation location{ XR_TYPE_SPACE_LOCATION };
    XrResult result = xrLocateSpace(aimSpace_[hand], localSpace_, displayTime, &location);
    if (XR_FAILED(result)) return false;

    constexpr XrSpaceLocationFlags kRequiredFlags =
        XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
    if ((location.locationFlags & kRequiredFlags) != kRequiredFlags) return false;

    const XrPosef& pose = location.pose;
    ray.origin[0] = pose.position.x;
    ray.origin[1] = pose.position.y;
    ray.origin[2] = pose.position.z;

    RotateVectorByQuat(pose.orientation, 0.0f, 0.0f, -1.0f,
                       ray.direction[0], ray.direction[1], ray.direction[2]);
    if (!Normalize3(ray.direction[0], ray.direction[1], ray.direction[2])) return false;

    ray.hover = panel_.HitTestRay(ray.origin, ray.direction);
    ray.valid = true;
    return true;
}

void OpenXRApp::DrawControllerRay(const ControllerRay& ray,
                                  const gl::Mat4& view0, const gl::Mat4& view1,
                                  const gl::Mat4& proj0, const gl::Mat4& proj1,
                                  const float color[4]) {
    if (!ray.valid || !pointerProgram_ || !pointerVao_ || !pointerVbo_) return;

    constexpr float kDefaultRayMeters = 2.5f;
    bool hitPanel = ray.hover.Inside();
    float length = hitPanel ? ray.hover.rayDistance : kDefaultRayMeters;
    float verts[6] = {
        ray.origin[0],
        ray.origin[1],
        ray.origin[2],
        ray.origin[0] + ray.direction[0] * length,
        ray.origin[1] + ray.direction[1] * length,
        ray.origin[2] + ray.direction[2] * length,
    };

    glUseProgram(pointerProgram_);

    float views[32];
    std::memcpy(views,      view0.m, sizeof(view0.m));
    std::memcpy(views + 16, view1.m, sizeof(view1.m));
    glUniformMatrix4fv(pointerLoc_.view, 2, GL_FALSE, views);

    float projs[32];
    std::memcpy(projs,      proj0.m, sizeof(proj0.m));
    std::memcpy(projs + 16, proj1.m, sizeof(proj1.m));
    glUniformMatrix4fv(pointerLoc_.proj, 2, GL_FALSE, projs);
    glUniform4fv(pointerLoc_.color, 1, color);

    glBindVertexArray(pointerVao_);
    glBindBuffer(GL_ARRAY_BUFFER, pointerVbo_);
    glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(verts), verts);

    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glLineWidth(1.5f);
    glDrawArrays(GL_LINES, 0, 2);
    glDisable(GL_BLEND);

    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glBindVertexArray(0);
}

void OpenXRApp::HandleEvents() {
    while (true) {
        XrEventDataBuffer ev{ XR_TYPE_EVENT_DATA_BUFFER };
        XrResult r = xrPollEvent(instance_, &ev);
        if (r == XR_EVENT_UNAVAILABLE) break;
        if (XR_FAILED(r)) break;

        switch (ev.type) {
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                auto* e = reinterpret_cast<XrEventDataSessionStateChanged*>(&ev);
                sessionState_ = e->state;
                LOGI("session state -> %d", e->state);
                if (e->state == XR_SESSION_STATE_READY) {
                    XrSessionBeginInfo bi{ XR_TYPE_SESSION_BEGIN_INFO };
                    bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    XR_TRY(xrBeginSession(session_, &bi));
                    timing_.ResetWindow();
                    sessionActive_ = true;
                } else if (e->state == XR_SESSION_STATE_STOPPING) {
                    XR_TRY(xrEndSession(session_));
                    sessionActive_ = false;
                } else if (e->state == XR_SESSION_STATE_EXITING || e->state == XR_SESSION_STATE_LOSS_PENDING) {
                    sessionActive_ = false;
                    running_ = false;
                }
                break;
            }
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING: {
                LOGW("instance loss pending");
                running_ = false;
                break;
            }
            default: break;
        }
    }
}

void OpenXRApp::RenderFrame(JNIEnv* env) {
    XrFrameWaitInfo waitInfo{ XR_TYPE_FRAME_WAIT_INFO };
    XrFrameState frameState{ XR_TYPE_FRAME_STATE };
    XR_TRY(xrWaitFrame(session_, &waitInfo, &frameState));

    XrFrameBeginInfo beginInfo{ XR_TYPE_FRAME_BEGIN_INFO };
    XR_TRY(xrBeginFrame(session_, &beginInfo));

    XrCompositionLayerProjectionView projViews[2]{};
    XrCompositionLayerProjection projLayer{ XR_TYPE_COMPOSITION_LAYER_PROJECTION };
    const XrCompositionLayerBaseHeader* layer = nullptr;

    if (frameState.shouldRender) {
        // Sync actions.
        XrActiveActionSet active{ actionSet_, XR_NULL_PATH };
        XrActionsSyncInfo syncInfo{ XR_TYPE_ACTIONS_SYNC_INFO };
        syncInfo.countActiveActionSets = 1;
        syncInfo.activeActionSets = &active;
        XR_TRY(xrSyncActions(session_, &syncInfo));

        // Locate views.
        XrViewLocateInfo vli{ XR_TYPE_VIEW_LOCATE_INFO };
        vli.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
        vli.displayTime = frameState.predictedDisplayTime;
        vli.space = localSpace_;
        XrViewState vs{ XR_TYPE_VIEW_STATE };
        XrView views[2] = { { XR_TYPE_VIEW }, { XR_TYPE_VIEW } };
        uint32_t viewCount = 0;
        XR_TRY(xrLocateViews(session_, &vli, &vs, 2, &viewCount, views));
        if (viewCount != 2) {
            XrFrameEndInfo endInfo{ XR_TYPE_FRAME_END_INFO };
            endInfo.displayTime = frameState.predictedDisplayTime;
            endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
            XR_TRY(xrEndFrame(session_, &endInfo));
            return;
        }

        // Build per-eye matrices.
        gl::Mat4 viewMat[2]{}, projMat[2]{};
        for (int i = 0; i < 2; ++i) {
            const auto& p = views[i].pose;
            const auto& f = views[i].fov;
            viewMat[i] = gl::ViewFromPose(p.orientation.x, p.orientation.y, p.orientation.z, p.orientation.w,
                                          p.position.x, p.position.y, p.position.z);
            projMat[i] = gl::ProjectionFromXrFov(f.angleLeft, f.angleRight, f.angleUp, f.angleDown, 0.1f, 100.0f);
        }

        // Pull next video frame, if any.
        videoTex_.UpdateIfNeeded(env);

        // Derive a world-space head pose from the eye midpoint and inverse view rotation.
        gl::Mat4 head = gl::MakeIdentity();
        for (int i = 0; i < 3; ++i) {
            for (int j = 0; j < 3; ++j) head.m[4*i+j] = viewMat[0].m[4*j+i];
        }
        const auto& left = views[0].pose.position;
        const auto& right = views[1].pose.position;
        head.m[12] = (left.x + right.x) * .5f;
        head.m[13] = (left.y + right.y) * .5f;
        head.m[14] = (left.z + right.z) * .5f;
        if (placementPending_) {
            panel_.Place(head);
            placementPending_ = false;
        }

        const auto now = std::chrono::steady_clock::now();
        const float elapsed = std::clamp(std::chrono::duration<float>(now - lastFrame_).count(), 0.f, .05f);
        lastFrame_ = now;

        auto axis = [&](XrAction action, int hand) {
            XrActionStateGetInfo info{ XR_TYPE_ACTION_STATE_GET_INFO };
            info.action = action;
            info.subactionPath = subactionPaths_[hand];
            XrActionStateFloat state{ XR_TYPE_ACTION_STATE_FLOAT };
            return XR_SUCCEEDED(xrGetActionStateFloat(session_, &info, &state)) && state.isActive
                ? state.currentState : 0.f;
        };
        auto button = [&](XrAction action, int hand) {
            XrActionStateGetInfo info{ XR_TYPE_ACTION_STATE_GET_INFO };
            info.action = action;
            info.subactionPath = subactionPaths_[hand];
            XrActionStateBoolean state{ XR_TYPE_ACTION_STATE_BOOLEAN };
            return XR_SUCCEEDED(xrGetActionStateBoolean(session_, &info, &state))
                && state.isActive && state.currentState;
        };
        // Bits 0..1 triggers, 2..3 stick clicks, 4 A, 5 B, 6 input focus.
        const bool focused = sessionState_ == XR_SESSION_STATE_FOCUSED && resumed_.load();
        int buttons = focused ? 64 : 0;
        ControllerRay rays[2];
        float stickX[2] = {}, stickY[2] = {};
        if (focused) {
            if (button(buttonAAction_, 1)) buttons |= 16;
            if (button(buttonBAction_, 1)) buttons |= 32;
            for (int hand = 0; hand < 2; ++hand) {
                LocateControllerRay(hand, frameState.predictedDisplayTime, rays[hand]);
                triggerHeld_[hand] = axis(triggerAction_, hand) > (triggerHeld_[hand] ? .35f : .60f);
                if (triggerHeld_[hand]) buttons |= 1 << hand;
                if (button(thumbstickClickAction_, hand)) buttons |= 4 << hand;
                stickX[hand] = axis(thumbstickXAction_, hand);
                stickY[hand] = axis(thumbstickYAction_, hand);
            }
        }

        if (focused) timing_.Tick(videoFps_.load(), frameState.predictedDisplayPeriod);
        else timing_.ResetWindow();
        glActiveTexture(GL_TEXTURE0);
        int flags = env->CallIntMethod(activityGlobal_, midVrFrame_,
            jint(panel_.PanelTexture()), jint(panel_.HudTexture()), jint(panel_.StatsTexture()), jint(buttons),
            timing_.displayHz, timing_.renderFps, timing_.gpuMs,
            stickX[0], stickY[0], rays[0].hover.u, rays[0].hover.v,
            stickX[1], stickY[1], rays[1].hover.u, rays[1].hover.v);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            flags = 0;
        }
        const int activeHand = flags & 1;
        const bool showPanel = flags & 2;
        const bool showHud = flags & 4;
        const bool highlight = flags & 32;
        auto& pointer = rays[activeHand];
        if (flags & 8) {
            panel_.Place(head);
            if (pointer.valid) pointer.hover = panel_.HitTestRay(pointer.origin, pointer.direction);
        }
        if ((flags & 16) && focused) {
            XrHapticActionInfo info{ XR_TYPE_HAPTIC_ACTION_INFO };
            info.action = hapticAction_;
            info.subactionPath = subactionPaths_[activeHand];
            XrHapticVibration pulse{ XR_TYPE_HAPTIC_VIBRATION };
            pulse.duration = 22000000; // 22 ms
            pulse.frequency = XR_FREQUENCY_UNSPECIFIED;
            pulse.amplitude = .22f;
            xrApplyHapticFeedback(session_, &info, reinterpret_cast<XrHapticBaseHeader*>(&pulse));
        }

        // Acquire swapchain image.
        uint32_t imageIndex = 0;
        XrSwapchainImageAcquireInfo aci{ XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO };
        XR_TRY(xrAcquireSwapchainImage(swapchain_, &aci, &imageIndex));
        XrSwapchainImageWaitInfo swi{ XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO };
        swi.timeout = XR_INFINITE_DURATION;
        XR_TRY(xrWaitSwapchainImage(swapchain_, &swi));

        GLuint colorTex = swapchainImages_[imageIndex].image;
        if (!fbo_.Bind(colorTex)) {
            LOGW("FBO bind failed");
        } else {
            timing_.BeginGpu();
            glClearColor(0.f, 0.f, 0.f, 1.f);
            glClear(GL_COLOR_BUFFER_BIT);

            // Video sphere — sampled OES texture, no depth write so it's a backdrop.
            glDisable(GL_CULL_FACE);
            glUseProgram(videoProgram_);
            float matsView[32], matsProj[32];
            std::memcpy(matsView,      viewMat[0].m, sizeof(viewMat[0].m));
            std::memcpy(matsView + 16, viewMat[1].m, sizeof(viewMat[1].m));
            std::memcpy(matsProj,      projMat[0].m, sizeof(projMat[0].m));
            std::memcpy(matsProj + 16, projMat[1].m, sizeof(projMat[1].m));
            glUniformMatrix4fv(videoLoc_.view, 2, GL_FALSE, matsView);
            glUniformMatrix4fv(videoLoc_.proj, 2, GL_FALSE, matsProj);
            gl::Mat4 model = mesh_.ModelTransform();
            glUniformMatrix4fv(videoLoc_.model, 1, GL_FALSE, model.m);
            glUniform1i(videoLoc_.stereo, stereoMode_.load());
            glUniformMatrix4fv(videoLoc_.transform, 1, GL_FALSE, videoTex_.TransformMatrix());

            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, videoTex_.TextureId());
            glUniform1i(videoLoc_.tex, 0);

            mesh_.Draw();

            panel_.Draw(panelProgram_, viewMat, projMat, head, pointer.hover, highlight,
                        showPanel, showHud, showStats_ && (flags & 64), elapsed);
            if (showPanel && pointer.valid) {
                const float color[4] = { .94f, .97f, 1.f, pointer.hover.Inside() ? .68f : .24f };
                DrawControllerRay(pointer, viewMat[0], viewMat[1], projMat[0], projMat[1], color);
            }
            timing_.EndGpu();
        }

        XrSwapchainImageReleaseInfo rli{ XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO };
        XR_TRY(xrReleaseSwapchainImage(swapchain_, &rli));

        for (int i = 0; i < 2; ++i) {
            projViews[i] = { XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW };
            projViews[i].pose = views[i].pose;
            projViews[i].fov = views[i].fov;
            projViews[i].subImage.swapchain = swapchain_;
            projViews[i].subImage.imageRect = {
                {0, 0}, { swapchainWidth_, swapchainHeight_ }
            };
            projViews[i].subImage.imageArrayIndex = uint32_t(i);
        }
        projLayer.space = localSpace_;
        projLayer.viewCount = 2;
        projLayer.views = projViews;
        layer = reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projLayer);
    }

    XrFrameEndInfo endInfo{ XR_TYPE_FRAME_END_INFO };
    endInfo.displayTime = frameState.predictedDisplayTime;
    endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    endInfo.layerCount = layer ? 1 : 0;
    endInfo.layers = layer ? &layer : nullptr;
    XR_TRY(xrEndFrame(session_, &endInfo));
}

}  // namespace vrp
