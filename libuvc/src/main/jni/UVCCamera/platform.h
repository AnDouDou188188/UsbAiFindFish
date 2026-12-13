#ifndef UVCCAMERA_PLATFORM_H
#define UVCCAMERA_PLATFORM_H

#include <android/log.h>

#ifndef LOG_TAG
#define LOG_TAG "UVCCamera"
#endif

#ifndef LOG_NDEBUG
#ifndef LOGV
#define LOGV(...) __android_log_print(ANDROID_LOG_VERBOSE, LOG_TAG, __VA_ARGS__)
#endif
#ifndef LOGD
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#endif
#else
#ifndef LOGV
#define LOGV(...) do {} while(0)
#endif
#ifndef LOGD
#define LOGD(...) do {} while(0)
#endif
#endif

#ifndef LOGI
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#endif
#ifndef LOGW
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#endif
#ifndef LOGE
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#endif
#ifndef LOGF
#define LOGF(...) __android_log_print(ANDROID_LOG_FATAL, LOG_TAG, __VA_ARGS__)
#endif

#endif // UVCCAMERA_PLATFORM_H