#/*
# * UVCCamera
# */

######################################################################
LOCAL_PATH := $(call my-dir)

UVCCAMERA_DIR := $(abspath $(LOCAL_PATH))
JNI_DIR       := $(abspath $(UVCCAMERA_DIR)/..)
NCNN_ROOT     := $(abspath $(UVCCAMERA_DIR)/../../ncnn-20260526-android-vulkan)
FREETYPE_DIR  := $(abspath $(UVCCAMERA_DIR)/../../freetype)

$(info >>> UVCCAMERA_DIR = $(UVCCAMERA_DIR))
$(info >>> JNI_DIR       = $(JNI_DIR))
$(info >>> FREETYPE_DIR  = $(FREETYPE_DIR))

# ---- ncnn prebuilt static library ----
include $(CLEAR_VARS)
LOCAL_MODULE := ncnn
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libncnn.a
LOCAL_EXPORT_C_INCLUDES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/include
include $(PREBUILT_STATIC_LIBRARY)

# ---- glslang / SPIRV (ncnn Vulkan deps) ----
include $(CLEAR_VARS)
LOCAL_MODULE := glslang
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libglslang.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := SPIRV
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libSPIRV.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := glslang-default-resource-limits
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libglslang-default-resource-limits.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := MachineIndependent
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libMachineIndependent.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := GenericCodeGen
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libGenericCodeGen.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := OGLCompiler
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libOGLCompiler.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := OSDependent
LOCAL_SRC_FILES := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libOSDependent.a
include $(PREBUILT_STATIC_LIBRARY)

######################################################################
# ★ freetype 静态库
######################################################################
include $(CLEAR_VARS)
LOCAL_PATH := $(UVCCAMERA_DIR)
LOCAL_MODULE := freetype

LOCAL_CFLAGS := -DFT2_BUILD_LIBRARY=1
LOCAL_CFLAGS += -DANDROID_NDK
LOCAL_CFLAGS += -std=gnu11
LOCAL_CFLAGS += -O2 -fPIC
LOCAL_CFLAGS += -Wno-unused-parameter -Wno-unused-function
LOCAL_CFLAGS += -Wno-implicit-fallthrough

LOCAL_C_INCLUDES := $(FREETYPE_DIR)/include
LOCAL_EXPORT_C_INCLUDES := $(FREETYPE_DIR)/include

LOCAL_SRC_FILES := \
    $(FREETYPE_DIR)/src/base/ftbase.c \
    $(FREETYPE_DIR)/src/base/ftsystem.c \
    $(FREETYPE_DIR)/src/base/ftinit.c \
    $(FREETYPE_DIR)/src/base/ftdebug.c \
    $(FREETYPE_DIR)/src/base/ftbbox.c \
    $(FREETYPE_DIR)/src/base/ftglyph.c \
    $(FREETYPE_DIR)/src/base/ftbitmap.c \
    $(FREETYPE_DIR)/src/base/ftmm.c \
    $(FREETYPE_DIR)/src/base/ftstroke.c \
    $(FREETYPE_DIR)/src/base/ftsynth.c \
    $(FREETYPE_DIR)/src/truetype/truetype.c \
    $(FREETYPE_DIR)/src/sfnt/sfnt.c \
    $(FREETYPE_DIR)/src/cff/cff.c \
    $(FREETYPE_DIR)/src/smooth/smooth.c \
    $(FREETYPE_DIR)/src/raster/raster.c \
    $(FREETYPE_DIR)/src/autofit/autofit.c \
    $(FREETYPE_DIR)/src/psnames/psnames.c \
    $(FREETYPE_DIR)/src/pshinter/pshinter.c \
    $(FREETYPE_DIR)/src/psaux/psaux.c \
    $(FREETYPE_DIR)/src/type1/type1.c \
    $(FREETYPE_DIR)/src/cid/type1cid.c \
    $(FREETYPE_DIR)/src/pfr/pfr.c \
    $(FREETYPE_DIR)/src/type42/type42.c \
    $(FREETYPE_DIR)/src/winfonts/winfnt.c \
    $(FREETYPE_DIR)/src/pcf/pcf.c \
    $(FREETYPE_DIR)/src/bdf/bdf.c \
    $(FREETYPE_DIR)/src/sdf/sdf.c \
    $(FREETYPE_DIR)/src/svg/svg.c \
    $(FREETYPE_DIR)/src/gzip/ftgzip.c \
    $(FREETYPE_DIR)/src/lzw/ftlzw.c

include $(BUILD_STATIC_LIBRARY)

######################################################################
# 主库 libUVCCamera.so
######################################################################
include $(CLEAR_VARS)
LOCAL_PATH := $(UVCCAMERA_DIR)

OPENCV_LIB_TYPE         := STATIC
OPENCV_INSTALL_MODULES  := on
include $(UVCCAMERA_DIR)/../../OpenCV-android-sdk/sdk/native/jni/OpenCV.mk

LOCAL_C_INCLUDES += \
        $(UVCCAMERA_DIR)/ \
        $(UVCCAMERA_DIR)/../ \
        $(JNI_DIR) \
        $(UVCCAMERA_DIR)/../rapidjson/include \
        $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/include \
        $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/include/ncnn \
        $(FREETYPE_DIR)/include

LOCAL_CFLAGS := $(LOCAL_C_INCLUDES:%=-I%)
LOCAL_CFLAGS += -DANDROID_NDK
LOCAL_CFLAGS += -DLOG_NDEBUG
LOCAL_CFLAGS += -DACCESS_RAW_DESCRIPTORS
LOCAL_CFLAGS += -O3 -fstrict-aliasing -fprefetch-loop-arrays
LOCAL_CFLAGS += -fexceptions -frtti
LOCAL_CFLAGS += -std=c++17

LOCAL_LDLIBS += -ldl -llog -landroid -ljnigraphics
LOCAL_LDFLAGS += -fopenmp

LOCAL_SHARED_LIBRARIES += usb100 uvc

LOCAL_STATIC_LIBRARIES += \
        freetype \
        ncnn \
        glslang SPIRV glslang-default-resource-limits \
        MachineIndependent GenericCodeGen OGLCompiler OSDependent

LOCAL_ARM_MODE := arm

LOCAL_SRC_FILES := \
        _onload.cpp \
        utilbase.cpp \
        UVCCamera.cpp \
        UVCPreview.cpp \
        UVCButtonCallback.cpp \
        UVCStatusCallback.cpp \
        Parameters.cpp \
        serenegiant_usb_UVCCamera.cpp \
        ../yolo.cpp

LOCAL_MODULE    := UVCCamera
include $(BUILD_SHARED_LIBRARY)