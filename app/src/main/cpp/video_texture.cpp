#include "video_texture.h"

namespace vrp {

void VideoTexture::CreateTexture() {
    if (texId_) return;
    glGenTextures(1, &texId_);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId_);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    LOGI("VideoTexture created OES texId=%u", texId_);
}

void VideoTexture::Destroy() {
    if (texId_) {
        glDeleteTextures(1, &texId_);
        texId_ = 0;
    }
    attached_ = false;
    frameAvailable_.store(false, std::memory_order_release);
    // surfaceTextureGlobal_ is released by the JNI bridge.
}

void VideoTexture::CacheMethodIds(JNIEnv* env) {
    if (midAttach_ && midUpdate_ && midDetach_ && midTransform_) return;
    jclass cls = env->GetObjectClass(surfaceTextureGlobal_);
    midAttach_ = env->GetMethodID(cls, "attachToGLContext", "(I)V");
    midDetach_ = env->GetMethodID(cls, "detachFromGLContext", "()V");
    midUpdate_ = env->GetMethodID(cls, "updateTexImage", "()V");
    midTransform_ = env->GetMethodID(cls, "getTransformMatrix", "([F)V");
    env->DeleteLocalRef(cls);
    if (!midAttach_ || !midUpdate_ || !midTransform_) {
        LOGE("VideoTexture failed to look up SurfaceTexture method ids");
    }
}

void VideoTexture::SetSurfaceTexture(JNIEnv* env, jobject surfaceTexture) {
    if (surfaceTextureGlobal_) {
        // Best-effort detach before swapping.
        if (attached_ && midDetach_) {
            env->CallVoidMethod(surfaceTextureGlobal_, midDetach_);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        env->DeleteGlobalRef(surfaceTextureGlobal_);
    }
    surfaceTextureGlobal_ = surfaceTexture ? env->NewGlobalRef(surfaceTexture) : nullptr;
    midAttach_ = midDetach_ = midUpdate_ = midTransform_ = nullptr;
    attached_ = false;
    if (surfaceTextureGlobal_) CacheMethodIds(env);
}

void VideoTexture::ClearSurfaceTexture(JNIEnv* env) {
    if (matrix_) {
        env->DeleteGlobalRef(matrix_);
        matrix_ = nullptr;
    }
    if (!surfaceTextureGlobal_) return;
    if (attached_ && midDetach_) {
        env->CallVoidMethod(surfaceTextureGlobal_, midDetach_);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    env->DeleteGlobalRef(surfaceTextureGlobal_);
    surfaceTextureGlobal_ = nullptr;
    midAttach_ = midDetach_ = midUpdate_ = midTransform_ = nullptr;
    attached_ = false;
}

bool VideoTexture::AttachToGl(JNIEnv* env) {
    if (attached_) return true;
    if (!surfaceTextureGlobal_ || !midAttach_ || !texId_) return false;

    // SurfaceTexture(false) starts detached. Only detach after a successful attach.
    env->CallVoidMethod(surfaceTextureGlobal_, midAttach_, jint(texId_));
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
    }
    attached_ = true;
    LOGI("VideoTexture attached SurfaceTexture to texId=%u", texId_);
    return true;
}

bool VideoTexture::UpdateIfNeeded(JNIEnv* env) {
    if (!surfaceTextureGlobal_ || !midUpdate_) return false;
    if (!frameAvailable_.exchange(false, std::memory_order_acq_rel)) return false;
    env->CallVoidMethod(surfaceTextureGlobal_, midUpdate_);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
    }
    if (midTransform_) {
        if (!matrix_) {
            jfloatArray local = env->NewFloatArray(16);
            if (local) {
                matrix_ = static_cast<jfloatArray>(env->NewGlobalRef(local));
                env->DeleteLocalRef(local);
            }
        }
        if (!matrix_) {
            if (env->ExceptionCheck()) {
                env->ExceptionDescribe();
                env->ExceptionClear();
            }
            return true;
        }
        env->CallVoidMethod(surfaceTextureGlobal_, midTransform_, matrix_);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        } else {
            env->GetFloatArrayRegion(matrix_, 0, 16, transform_);
            if (env->ExceptionCheck()) {
                env->ExceptionDescribe();
                env->ExceptionClear();
            }
        }
    }
    return true;
}

}  // namespace vrp
