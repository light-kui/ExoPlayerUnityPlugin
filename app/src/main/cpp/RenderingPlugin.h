//
// Created by light-kui on 2026/12/7.
//

#ifndef EXOPLAYERUNITYPLUGIN_RENDERINGPLUGIN_H
#define EXOPLAYERUNITYPLUGIN_RENDERINGPLUGIN_H

#ifndef NDEBUG
#include <android/log.h>
#define LOG_TAG "RenderingPlugin"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#else
#define LOGD(...) ((void)0)
#endif

#endif //EXOPLAYERUNITYPLUGIN_RENDERINGPLUGIN_H
