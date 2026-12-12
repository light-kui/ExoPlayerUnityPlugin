#include <cassert>
#include <cmath>
#include <vector>
#include <mutex>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <jni.h>
#include <string>
#include <list>
#include <map>

#include "RenderingPlugin.h"
#include "Unity/IUnityGraphics.h"

static JavaVM *gJvm = nullptr;

static IUnityInterfaces *s_UnityInterfaces = nullptr;
static IUnityGraphics *s_Graphics = nullptr;

struct PlayerSurface {
    GLuint textureId;
    jobject surfaceTexture;
};

static std::map<int, PlayerSurface> g_surfaceTextureMap;
static std::mutex g_mapMutex;

static std::vector<GLuint> g_pendingDeleteTextures;
static std::mutex g_pendingDeleteMutex;

static jclass g_surfaceTextureClass = nullptr;
static jmethodID g_surfaceTextureCtor = nullptr;
static jmethodID g_updateTexImageMethodID = nullptr;
static jmethodID g_surfaceTextureReleaseMethodID = nullptr;

static jclass g_exoPlayerClass = nullptr;
static jmethodID g_createSurfaceMethodID = nullptr;

static jclass g_surfaceClass = nullptr;
static jmethodID g_surfaceCtor = nullptr;

static JNIEnv *g_renderThreadEnv = nullptr;

JNIEnv *getEnv() {
    if (gJvm == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    int status = gJvm->GetEnv((void **) &env, JNI_VERSION_1_6);
    if (status < 0) {
        status = gJvm->AttachCurrentThread(&env, nullptr);
        if (status < 0) {
            return nullptr;
        }
    }
    return env;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *pjvm, void *reserved) {
    gJvm = pjvm;
    auto env = getEnv();
    if (env == nullptr) return JNI_ERR;

    jclass clazz = env->FindClass("com/light/exoplayer/unity/UnityExoPlayer");
    g_exoPlayerClass = static_cast<jclass>(env->NewGlobalRef(clazz));
    g_createSurfaceMethodID = env->GetStaticMethodID(clazz, "CreateSurface", "(ILandroid/view/Surface;I)V");
    env->DeleteLocalRef(clazz);

    clazz = env->FindClass("android/view/Surface");
    g_surfaceClass = static_cast<jclass>(env->NewGlobalRef(clazz));
    g_surfaceCtor = env->GetMethodID(clazz, "<init>", "(Landroid/graphics/SurfaceTexture;)V");
    env->DeleteLocalRef(clazz);

    clazz = env->FindClass("android/graphics/SurfaceTexture");
    g_surfaceTextureClass = static_cast<jclass>(env->NewGlobalRef(clazz));
    g_surfaceTextureCtor = env->GetMethodID(clazz, "<init>", "(I)V");
    g_updateTexImageMethodID = env->GetMethodID(clazz, "updateTexImage", "()V");
    g_surfaceTextureReleaseMethodID = env->GetMethodID(clazz, "release", "()V");
    env->DeleteLocalRef(clazz);

    return JNI_VERSION_1_6;
}

static void CreateSurfaceTexture(int playerId) {
    GLuint textureID = 0;
    glGenTextures(1, &textureID);
    LOGD("CreateSurfaceTexture playerId=" + std::to_string(playerId) + " textureID=" + std::to_string((int) textureID));

    glBindTexture(GL_TEXTURE_EXTERNAL_OES, textureID);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

    auto env = getEnv();
    if (env == nullptr) return;

    jobject surfaceTextureObject = env->NewObject(g_surfaceTextureClass, g_surfaceTextureCtor, (int) textureID);
    jobject jniSurfaceTexture = env->NewGlobalRef(surfaceTextureObject);
    {
        std::lock_guard<std::mutex> lock(g_mapMutex);
        auto it = g_surfaceTextureMap.find(playerId);
        if (it != g_surfaceTextureMap.end()) {
            {
                std::lock_guard<std::mutex> lock2(g_pendingDeleteMutex);
                g_pendingDeleteTextures.push_back(it->second.textureId);
            }
            if (g_surfaceTextureReleaseMethodID != nullptr) {
                env->CallVoidMethod(it->second.surfaceTexture, g_surfaceTextureReleaseMethodID);
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            env->DeleteGlobalRef(it->second.surfaceTexture);
            it->second = PlayerSurface{textureID, jniSurfaceTexture};
        } else {
            g_surfaceTextureMap[playerId] = PlayerSurface{textureID, jniSurfaceTexture};
        }
    }

    env->DeleteLocalRef(surfaceTextureObject);

    jobject surfaceObject = env->NewObject(g_surfaceClass, g_surfaceCtor, jniSurfaceTexture);
    env->CallStaticVoidMethod(g_exoPlayerClass, g_createSurfaceMethodID, playerId, surfaceObject, (int) textureID);
    env->DeleteLocalRef(surfaceObject);
}

extern "C" void DeleteSurfaceForPlayer(int playerId) {
    std::lock_guard<std::mutex> lock(g_mapMutex);
    auto it = g_surfaceTextureMap.find(playerId);
    if (it != g_surfaceTextureMap.end()) {
        GLuint texId = it->second.textureId;
        JNIEnv *env = getEnv();
        if (env != nullptr) {
            if (g_surfaceTextureReleaseMethodID != nullptr) {
                env->CallVoidMethod(it->second.surfaceTexture, g_surfaceTextureReleaseMethodID);
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            env->DeleteGlobalRef(it->second.surfaceTexture);
        }
        g_surfaceTextureMap.erase(it);
        {
            std::lock_guard<std::mutex> lock2(g_pendingDeleteMutex);
            g_pendingDeleteTextures.push_back(texId);
        }
        LOGD("native releaseSurface playerId=%d texId=%u", playerId, texId);
    }
}

static void UpdateAndroidSurface(int playerId) {
    JNIEnv *env = g_renderThreadEnv;
    if (env == nullptr) {
        env = getEnv();
        if (env == nullptr) return;
        g_renderThreadEnv = env;
    }

    if (g_updateTexImageMethodID == nullptr) {
        g_updateTexImageMethodID = env->GetMethodID(g_surfaceTextureClass, "updateTexImage", "()V");
        if (g_updateTexImageMethodID == nullptr) return;
    }

    jobject localRef = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_mapMutex);
        auto it = g_surfaceTextureMap.find(playerId);
        if (it == g_surfaceTextureMap.end()) return;
        localRef = env->NewLocalRef(it->second.surfaceTexture);
    }
    if (localRef == nullptr) return;

    env->CallVoidMethod(localRef, g_updateTexImageMethodID);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    env->DeleteLocalRef(localRef);
}

static std::vector<GLuint> g_toDeleteBuffer;

static void DrainPendingTextureDeletes() {
    g_toDeleteBuffer.clear();
    {
        std::lock_guard<std::mutex> lock(g_pendingDeleteMutex);
        g_toDeleteBuffer.swap(g_pendingDeleteTextures);
    }
    for (GLuint id : g_toDeleteBuffer) {
        glDeleteTextures(1, &id);
    }
}

static void UNITY_INTERFACE_API OnRenderEvent(int eventID) {
    DrainPendingTextureDeletes();

    int playerId = eventID;
    bool needCreate = false;
    {
        std::lock_guard<std::mutex> lock(g_mapMutex);
        needCreate = (g_surfaceTextureMap.find(playerId) == g_surfaceTextureMap.end());
    }

    if (needCreate) {
        CreateSurfaceTexture(playerId);
    } else {
        UpdateAndroidSurface(playerId);
    }
}

extern "C" UnityRenderingEvent UNITY_INTERFACE_EXPORT UNITY_INTERFACE_API GetRenderEventFunc() {
    return OnRenderEvent;
}

extern "C" void UNITY_INTERFACE_EXPORT UNITY_INTERFACE_API UnityPluginLoad(IUnityInterfaces *unityInterfaces) {
    s_UnityInterfaces = unityInterfaces;
    s_Graphics = s_UnityInterfaces->Get<IUnityGraphics>();
}

extern "C" void UNITY_INTERFACE_EXPORT UNITY_INTERFACE_API UnityPluginUnload() {
    s_Graphics = nullptr;
    s_UnityInterfaces = nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_light_exoplayer_unity_UnityExoPlayer_releaseNativeSurface(JNIEnv *env, jclass clazz, jint playerId) {
    DeleteSurfaceForPlayer((int) playerId);
}
