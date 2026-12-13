#include <stdlib.h>
#include <stdio.h>
#include <linux/time.h>
#include <unistd.h>
#include <string.h>
#include <algorithm>
#include <deque>
#include <map>
#include <android/asset_manager_jni.h>
#include <android/native_window_jni.h>
#include <android/native_window.h>
#include <android/log.h>
#include <jni.h>
#include <string>
#include <vector>
#include <platform.h>

// ★ 清掉 platform.h 的 LOG 宏，避免后面 include utilbase.h 时
//   'LOGV/LOGD/LOGI/LOGW/LOGE/LOGF' macro redefined 警告
#undef LOGV
#undef LOGD
#undef LOGI
#undef LOGW
#undef LOGE
#undef LOGF

#include <time.h>
#include <opencv2/opencv.hpp>
#include <opencv2/imgproc/imgproc.hpp>

#include <pthread.h>
#include <atomic>
#include <thread>
#include "yolo.h"
#include <omp.h>

#include <ft2build.h>
#include FT_FREETYPE_H
#include FT_MULTIPLE_MASTERS_H

#if 1
#ifndef LOG_NDEBUG
#define	LOG_NDEBUG
#endif
#undef USE_LOGALL
#else
#define USE_LOGALL
	#undef LOG_NDEBUG
#endif

#include "utilbase.h"
#include "UVCPreview.h"
#include "libuvc_internal.h"

#define	LOCAL_DEBUG 0
#define MAX_FRAME 4
#define PREVIEW_PIXEL_BYTES 4
#define FRAME_POOL_SZ MAX_FRAME + 2

struct timespec ts;
struct timeval tv;

// ================================================================
// YOLO 检测
// ================================================================
static AAssetManager* g_asset_mgr = nullptr;
static std::vector<Object> g_last_detections;
// ★ 保护 g_yolo 指针的访问（避免 initYolo 与检测线程并发）
static pthread_mutex_t g_yolo_access_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_det_mutex = PTHREAD_MUTEX_INITIALIZER;

static cv::Mat g_pending_frame;
static bool g_pending_ready = false;
static pthread_mutex_t g_pending_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_pending_cond  = PTHREAD_COND_INITIALIZER;

static pthread_t g_detect_thread;
static std::atomic<bool> g_detect_running(false);
static std::atomic<bool> g_detect_started(false);

static std::atomic<bool> g_recognize_enabled(false);
static std::atomic<float> g_recognize_confidence(0.4f);
static const int64_t DETECT_INTERVAL_MS = 300;
static const int64_t DETECT_INTERVAL_IDLE_MS = 800;
static int64_t g_last_submit_ms = 0;

// ★ 修改点 1：手机摄像头路径的提交时间戳提升为全局，切换模型时可被重置
static std::atomic<int64_t> g_phone_last_submit_ms(0);

// ================================================================
// ★ 类别列表（每个模型独立，从 assets/{model}.txt 读）
// ================================================================
static std::vector<std::string> g_class_names;
static pthread_mutex_t g_class_names_mutex = PTHREAD_MUTEX_INITIALIZER;

// ================================================================
// ★ 当前模型名 / 输入尺寸
//   模型位于 assets 根目录：{model}.param / {model}.bin / {model}.txt
//   默认 yolov26n_320
//   输入尺寸支持 320 / 640（对应两组独立的 .param/.bin 文件）
// ================================================================
static const char* DEFAULT_MODEL_NAME = "yolov26n_320";
static std::string g_current_model = DEFAULT_MODEL_NAME;
static pthread_mutex_t g_model_mutex = PTHREAD_MUTEX_INITIALIZER;

// ★★★ 新增：当前模型输入尺寸（320 / 640）★★★
static std::atomic<int> g_input_size(320);
// ★★★ 新增：记录上次加载使用的尺寸，用于缓存判断 ★★★
static int g_loaded_input_size = -1;

// COCO 80 兜底（没有 {model}.txt 时用）
static const char* COCO_80_DEFAULT[80] = {
        "人", "自行车", "汽车", "摩托车", "飞机", "公交车", "火车", "卡车",
        "船", "红绿灯", "消防栓", "停止标志", "停车计时器", "长椅", "鸟", "猫",
        "狗", "马", "羊", "牛", "大象", "熊", "斑马", "长颈鹿",
        "背包", "雨伞", "手提包", "领带", "行李箱", "飞盘", "滑雪板", "单板滑雪",
        "球", "风筝", "棒球棒", "棒球手套", "滑板", "冲浪板", "网球拍", "瓶子",
        "酒杯", "杯子", "叉子", "刀", "勺子", "碗", "香蕉", "苹果",
        "三明治", "橙子", "西兰花", "胡萝卜", "热狗", "披萨", "甜甜圈", "蛋糕",
        "椅子", "沙发", "盆栽", "床", "餐桌", "马桶", "电视", "笔记本电脑",
        "鼠标", "遥控器", "键盘", "手机", "微波炉", "烤箱", "烤面包机", "水槽",
        "冰箱", "书", "时钟", "花瓶", "剪刀", "泰迪熊", "吹风机", "牙刷"
};

/**
 * 从 assets/{model}.txt 加载类别列表
 *   model：assets 根目录下的文件名前缀（如 yolov12n 或 fish_v1）
 *   找不到时 fallback 到 COCO 80
 */
static void load_class_names_for_model(const std::string& model) {
    pthread_mutex_lock(&g_class_names_mutex);
    g_class_names.clear();

    if (g_asset_mgr && !model.empty()) {
        std::string txt_path = model + ".txt";
        AAsset* asset = AAssetManager_open(g_asset_mgr, txt_path.c_str(), AASSET_MODE_BUFFER);
        if (asset) {
            off_t len = AAsset_getLength(asset);
            std::string buf;
            buf.resize(len);
            AAsset_read(asset, &buf[0], len);
            AAsset_close(asset);

            std::string line;
            for (char c : buf) {
                if (c == '\n' || c == '\r') {
                    if (!line.empty()) { g_class_names.push_back(line); line.clear(); }
                } else {
                    line.push_back(c);
                }
            }
            if (!line.empty()) g_class_names.push_back(line);
            LOGI("Loaded %zu classes from assets/%s", g_class_names.size(), txt_path.c_str());
        } else {
            LOGW("assets/%s not found, fallback to COCO 80", txt_path.c_str());
        }
    }

    if (g_class_names.empty()) {
        for (int i = 0; i < 80; i++) g_class_names.push_back(COCO_80_DEFAULT[i]);
        LOGI("Using built-in COCO 80 (%zu classes)", g_class_names.size());
    }
    pthread_mutex_unlock(&g_class_names_mutex);
}

static std::string get_class_name(int label) {
    pthread_mutex_lock(&g_class_names_mutex);
    std::string name = "目标";
    if (label >= 0 && label < (int)g_class_names.size()) name = g_class_names[label];
    pthread_mutex_unlock(&g_class_names_mutex);
    return name;
}

// ================================================================
// FreeType
// ================================================================
static FT_Library g_ft_lib = nullptr;
static FT_Face    g_ft_face = nullptr;
static std::vector<char> g_font_data;
static int        g_ft_last_size = -1;

// ================================================================
// 运动
// ================================================================
static pthread_mutex_t g_motion_mutex = PTHREAD_MUTEX_INITIALIZER;
static std::deque<cv::Mat> g_gray_history;
static const int GRAY_HISTORY_SIZE = 3;
static std::atomic<float> g_motion_level(0.0f);
static std::atomic<float> g_motion_threshold(0.05f);
static std::atomic<bool>  g_motion_enabled(false);

// ================================================================
// 水深
// ================================================================
static pthread_mutex_t g_depth_mutex = PTHREAD_MUTEX_INITIALIZER;
static float g_depth_cm = 0.0f;
static float g_depth_max_cm = 500.0f;
static bool  g_depth_enabled = false;
static std::deque<float> g_depth_history;
static const int DEPTH_SMOOTH_SIZE = 40;
static std::atomic<bool>  g_is_water(false);
static std::atomic<float> g_water_confidence(0.0f);
static std::atomic<float> g_water_turbidity(0.0f);

// ================================================================
// 变焦 / 增强
// ================================================================
static std::atomic<float> g_zoom_scale(1.0f);
static std::atomic<int>  g_enhance_level(0);
static std::atomic<bool> g_enhance_enabled(false);
static cv::Ptr<cv::CLAHE> g_clahe_cache;

static int64_t now_ms() {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

// ================================================================
// 增强（参考鸿蒙 yuv_pipeline.cpp ApplyFrameEnhance 的单趟并行思路）
//   ① 自适应对比度 LUT（保持原语义，开销低）
//   ② level>=2：L 通道 CLAHE
//   ③ unsharp：3x3 盒滤波（cv::blur，NEON HAL + 多线程）+ 单趟 parallel_for_ 合成，
//      替代原 GaussianBlur + addWeighted 两趟全帧遍历，全帧访存减半
// ================================================================
static void enhanceImage(cv::Mat& rgba, int level) {
    if (level <= 0 || rgba.empty() || rgba.type() != CV_8UC4) return;
    {
        cv::Mat gray;
        cv::cvtColor(rgba, gray, cv::COLOR_RGBA2GRAY);
        double minVal, maxVal;
        cv::minMaxLoc(gray, &minVal, &maxVal);
        double range = maxVal - minVal;
        if (range > 5.0 && range < 230.0) {
            double targetRange = 235.0;
            double alpha = targetRange / range;
            float strength = (level >= 2) ? 1.0f : 0.5f;
            alpha = 1.0f + (alpha - 1.0f) * strength;
            double beta = -minVal * (alpha - 1.0f) * strength;
            uchar lut[256];
            for (int i = 0; i < 256; i++) {
                int v = (int)(alpha * i + beta);
                lut[i] = (uchar)(v < 0 ? 0 : (v > 255 ? 255 : v));
            }
            cv::Mat lutMat(1, 256, CV_8UC1, lut);
            cv::LUT(rgba, lutMat, rgba);
        }
    }
    if (level >= 2) {
        cv::Mat bgr;
        cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
        cv::Mat lab;
        cv::cvtColor(bgr, lab, cv::COLOR_BGR2Lab);
        std::vector<cv::Mat> ch;
        cv::split(lab, ch);
        if (!g_clahe_cache) {
            g_clahe_cache = cv::createCLAHE();
            g_clahe_cache->setClipLimit(2.5);
            g_clahe_cache->setTilesGridSize(cv::Size(8, 8));
        }
        g_clahe_cache->apply(ch[0], ch[0]);
        cv::merge(ch, lab);
        cv::cvtColor(lab, bgr, cv::COLOR_Lab2BGR);
        cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);
    }
    {
        // ★ 3x3 盒滤波 unsharp：out = v + (v - blur) * k，k 量化到 1/256
        //   thread_local：preview / capture 两线程各自复用，避免每帧分配
        static thread_local cv::Mat blurBuf;
        cv::blur(rgba, blurBuf, cv::Size(3, 3), cv::Point(-1, -1), cv::BORDER_REPLICATE);
        const int kq = (level >= 2) ? 179 : 102;   // k*256：0.7 / 0.4
        const int W = rgba.cols, H = rgba.rows;
        uint8_t* dp = rgba.ptr<uint8_t>();
        const uint8_t* bp = blurBuf.ptr<uint8_t>();
        cv::parallel_for_(cv::Range(0, H), [&](const cv::Range& r) {
            for (int y = r.start; y < r.end; ++y) {
                uint8_t* d = dp + (size_t)y * W * 4;
                const uint8_t* b = bp + (size_t)y * W * 4;
                for (int x = 0; x < W * 4; ++x) {
                    int v = d[x];
                    int o = v + (((v - (int)b[x]) * kq) >> 8);
                    d[x] = (uint8_t)(o < 0 ? 0 : (o > 255 ? 255 : o));
                }
            }
        }, 64);
    }
}

// ================================================================
// 运动检测（滞后优化版）
// ================================================================
static void update_motion_level(const cv::Mat& rgba) {
    if (!g_motion_enabled.load()) {
        g_motion_level.store(0.0f);
        pthread_mutex_lock(&g_motion_mutex);
        g_gray_history.clear();
        pthread_mutex_unlock(&g_motion_mutex);
        return;
    }
    cv::Mat small;
    cv::resize(rgba, small, cv::Size(480, 360), 0, 0, cv::INTER_AREA);
    cv::Mat gray;
    cv::cvtColor(small, gray, cv::COLOR_RGBA2GRAY);
    cv::GaussianBlur(gray, gray, cv::Size(3, 3), 0);
    cv::Mat lap;
    cv::Laplacian(gray, lap, CV_64F);
    cv::Scalar lm, ls;
    cv::meanStdDev(lap, lm, ls);
    float noise_sigma = (float)(ls[0] / 3.0);
    float thr = 3.0f + noise_sigma * 1.2f;
    thr = std::max(3.0f, std::min(thr, 12.0f));
    float level = 0.0f;
    pthread_mutex_lock(&g_motion_mutex);
    if ((int)g_gray_history.size() >= 2) {
        const cv::Mat& ref = g_gray_history.front();
        if (ref.size() == gray.size()) {
            cv::Mat diff;
            cv::absdiff(gray, ref, diff);
            cv::Mat thresh;
            cv::threshold(diff, thresh, thr, 255, cv::THRESH_BINARY);
            cv::Mat kernel = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(3, 3));
            cv::morphologyEx(thresh, thresh, cv::MORPH_OPEN, kernel);
            cv::dilate(thresh, thresh, kernel);
            int changed = cv::countNonZero(thresh);
            int total = thresh.rows * thresh.cols;
            level = (float)changed / (float)total;
        }
    }
    g_gray_history.push_back(gray.clone());
    while ((int)g_gray_history.size() > GRAY_HISTORY_SIZE) g_gray_history.pop_front();
    pthread_mutex_unlock(&g_motion_mutex);
    float old = g_motion_level.load();
    float newLevel = (level > old) ? (old * 0.40f + level * 0.60f)
                                   : (old * 0.70f + level * 0.30f);
    g_motion_level.store(newLevel);
}

// ================================================================
// 水深
// ================================================================
static void update_depth_cm(const cv::Mat& rgba) {
    if (!g_depth_enabled) {
        g_depth_cm = 0.0f;
        g_is_water.store(false);
        g_water_confidence.store(0.0f);
        g_water_turbidity.store(0.0f);
        pthread_mutex_lock(&g_depth_mutex);
        g_depth_history.clear();
        pthread_mutex_unlock(&g_depth_mutex);
        return;
    }
    cv::Mat small;
    cv::resize(rgba, small, cv::Size(320, 240), 0, 0, cv::INTER_AREA);
    cv::Mat gray, bgr;
    cv::cvtColor(small, gray, cv::COLOR_RGBA2GRAY);
    cv::cvtColor(small, bgr, cv::COLOR_RGBA2BGR);
    cv::Scalar mean = cv::mean(bgr);
    float B = (float)mean[0], G = (float)mean[1], R = (float)mean[2];
    float blueGreenAdv = (B + 0.5f * G) / (R + 0.5f * G + 1.0f);
    float brightness = (B + G + R) / 3.0f;
    cv::Mat lap;
    cv::Laplacian(gray, lap, CV_64F);
    cv::Scalar lapMean, lapStd;
    cv::meanStdDev(lap, lapMean, lapStd);
    float sharpness = (float)(lapStd[0] * lapStd[0]);
    float sharpNorm = std::min(1.0f, sharpness / 500.0f);
    cv::Mat brightMask;
    cv::threshold(gray, brightMask, 240, 255, cv::THRESH_BINARY);
    float highlightRatio = (float)cv::countNonZero(brightMask) / (float)(gray.rows * gray.cols);
    float highlightScore = std::min(1.0f, highlightRatio * 15.0f);
    float rippleScore = 0.0f;
    {
        pthread_mutex_lock(&g_motion_mutex);
        if ((int)g_gray_history.size() >= 2) {
            const cv::Mat& prev = g_gray_history[g_gray_history.size() - 2];
            if (!prev.empty() && prev.size() == gray.size()) {
                cv::Mat diff;
                cv::absdiff(gray, prev, diff);
                cv::Mat thresh;
                cv::threshold(diff, thresh, 8, 255, cv::THRESH_BINARY);
                cv::Mat kernel = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(3, 3));
                cv::morphologyEx(thresh, thresh, cv::MORPH_OPEN, kernel);
                float rippleRatio = (float)cv::countNonZero(thresh) / (float)(thresh.rows * thresh.cols);
                rippleScore = std::min(1.0f, rippleRatio * 30.0f);
            }
        }
        pthread_mutex_unlock(&g_motion_mutex);
    }
    float colorScore = 0.0f;
    if (blueGreenAdv > 1.0f) colorScore = std::min(1.0f, (blueGreenAdv - 1.0f) * 3.0f);
    float blurScore = 1.0f - sharpNorm;
    float waterScore = colorScore * 0.35f + blurScore * 0.25f + highlightScore * 0.20f + rippleScore * 0.20f;
    bool isWater = waterScore > 0.35f;
    g_is_water.store(isWater);
    g_water_confidence.store(waterScore);
    float depthRaw = 0.0f, turbidity = 0.0f;
    if (isWater) {
        float rbRatio = R / (B + 1.0f);
        float colorDepth01 = 1.0f - std::min(1.0f, std::max(0.0f, (rbRatio - 0.4f) / 1.1f));
        float brightDepth01 = 1.0f - std::min(1.0f, std::max(0.0f, (brightness - 40.0f) / 160.0f));
        turbidity = 1.0f - sharpNorm;
        float colorW = 0.7f * (1.0f - turbidity * 0.7f);
        float brightW = 1.0f - colorW;
        float depth01 = colorDepth01 * colorW + brightDepth01 * brightW;
        depthRaw = g_depth_max_cm * depth01;
        if (brightness > 220.0f) depthRaw = std::min(depthRaw, 30.0f);
    }
    pthread_mutex_lock(&g_depth_mutex);
    if (isWater) {
        g_depth_history.push_back(depthRaw);
        while ((int)g_depth_history.size() > DEPTH_SMOOTH_SIZE) g_depth_history.pop_front();
        if (!g_depth_history.empty()) {
            std::vector<float> tmp(g_depth_history.begin(), g_depth_history.end());
            std::sort(tmp.begin(), tmp.end());
            float median = tmp[tmp.size() / 2];
            float sum = 0.0f;
            int cnt = 0;
            for (float v : tmp) {
                if (std::abs(v - median) < median * 0.8f + 50.0f) { sum += v; cnt++; }
            }
            g_depth_cm = (cnt > 0) ? (sum / (float)cnt) : median;
        }
    } else {
        g_depth_cm = 0.0f;
        g_depth_history.clear();
    }
    pthread_mutex_unlock(&g_depth_mutex);
    g_water_turbidity.store(turbidity);
}
// ================================================================
// YOLO 检测线程
// ================================================================
static void* yolo_detect_thread_func(void*) {
    LOGI("YOLO detect thread started");
    cv::setNumThreads(1);
#pragma omp parallel
    { omp_set_num_threads(1); }

    while (g_detect_running.load()) {
        cv::Mat frame;
        {
            pthread_mutex_lock(&g_pending_mutex);
            while (!g_pending_ready && g_detect_running.load()) {
                pthread_cond_wait(&g_pending_cond, &g_pending_mutex);
            }
            if (!g_detect_running.load()) {
                pthread_mutex_unlock(&g_pending_mutex);
                break;
            }
            frame = g_pending_frame;
            g_pending_ready = false;
            pthread_mutex_unlock(&g_pending_mutex);
        }

        // ★★★ 用 g_yolo_access_mutex 保护访问，避免 initYolo 并发 delete ★★★
        if (!frame.empty() && g_recognize_enabled.load()) {
            std::vector<Object> objs;
            pthread_mutex_lock(&g_yolo_access_mutex);
            if (g_yolo) {
                int ret = -1;
                try {
                    ret = g_yolo->detect(frame, objs, g_recognize_confidence.load(), 0.5f);
                } catch (const cv::Exception& e) {
                    LOGE("YOLO detect cv::Exception: %s", e.what());
                    objs.clear();
                } catch (const std::exception& e) {
                    LOGE("YOLO detect std::exception: %s", e.what());
                    objs.clear();
                } catch (...) {
                    LOGE("YOLO detect unknown exception");
                    objs.clear();
                }
                if (ret != 0) objs.clear();
            }
            pthread_mutex_unlock(&g_yolo_access_mutex);

            pthread_mutex_lock(&g_det_mutex);
            g_last_detections = objs;
            pthread_mutex_unlock(&g_det_mutex);
        }
    }

    LOGI("YOLO detect thread exited");
    return nullptr;
}

static void yolo_detect_start() {
    bool expected = false;
    if (g_detect_started.compare_exchange_strong(expected, true)) {
        g_detect_running.store(true);
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setstacksize(&attr, 16 * 1024 * 1024);
        int ret = pthread_create(&g_detect_thread, &attr, yolo_detect_thread_func, nullptr);
        pthread_attr_destroy(&attr);
        if (ret != 0) {
            LOGE("failed to create YOLO thread ret=%d", ret);
            g_detect_running.store(false);
            g_detect_started.store(false);
        }
    }
}

static void yolo_detect_stop() {
    if (g_detect_started.load()) {
        g_detect_running.store(false);
        pthread_mutex_lock(&g_pending_mutex);
        pthread_cond_signal(&g_pending_cond);
        pthread_mutex_unlock(&g_pending_mutex);
        pthread_join(g_detect_thread, nullptr);
        g_detect_started.store(false);
    }
}

static void yolo_submit_frame(const cv::Mat& rgb_frame) {
    pthread_mutex_lock(&g_pending_mutex);
    if (g_pending_ready) g_pending_frame.release();
    g_pending_frame = rgb_frame.clone();
    g_pending_ready = true;
    pthread_cond_signal(&g_pending_cond);
    pthread_mutex_unlock(&g_pending_mutex);
}

// ================================================================
// 绘制
// ================================================================
static void fillRectAlpha(cv::Mat& rgba, const cv::Rect& rect,
                          const cv::Scalar& colorRGBA, double alpha) {
    cv::Rect roi = rect & cv::Rect(0, 0, rgba.cols, rgba.rows);
    if (roi.width <= 0 || roi.height <= 0) return;
    cv::Mat sub = rgba(roi);
    cv::Mat overlay(sub.size(), sub.type(), colorRGBA);
    cv::addWeighted(overlay, alpha, sub, 1.0 - alpha, 0.0, sub);
}

static const char* FONT_ASSET_NAME = "NotoSerifCJKsc-VF.ttf";

static bool init_freetype(AAssetManager* mgr) {
    if (g_ft_face) return true;
    if (!mgr) return false;
    AAsset* asset = AAssetManager_open(mgr, FONT_ASSET_NAME, AASSET_MODE_BUFFER);
    if (!asset) { LOGE("font not found: %s", FONT_ASSET_NAME); return false; }
    off_t len = AAsset_getLength(asset);
    g_font_data.resize(len);
    AAsset_read(asset, g_font_data.data(), len);
    AAsset_close(asset);
    if (FT_Init_FreeType(&g_ft_lib)) return false;
    if (FT_New_Memory_Face(g_ft_lib, (const FT_Byte*)g_font_data.data(),
                           (FT_Long)g_font_data.size(), 0, &g_ft_face)) return false;
    if (FT_HAS_MULTIPLE_MASTERS(g_ft_face)) {
        FT_MM_Var* mm_var = nullptr;
        if (FT_Get_MM_Var(g_ft_face, &mm_var) == 0 && mm_var) {
            if (mm_var->num_namedstyles > 0) {
                std::vector<FT_Fixed> coords(mm_var->num_axis);
                for (FT_UInt a = 0; a < mm_var->num_axis; a++) {
                    coords[a] = mm_var->namedstyle[0].coords[a];
                }
                FT_Set_Var_Design_Coordinates(g_ft_face, mm_var->num_axis, coords.data());
            }
            FT_Done_MM_Var(g_ft_lib, mm_var);
        }
    }
    LOGI("freetype initialized");
    return true;
}

static void putTextCN(cv::Mat& img, const std::string& text,
                      cv::Point org, int fontHeight, cv::Scalar color) {
    if (!g_ft_face || img.empty() || img.type() != CV_8UC4) return;
    if (fontHeight != g_ft_last_size) {
        FT_Set_Pixel_Sizes(g_ft_face, 0, fontHeight);
        g_ft_last_size = fontHeight;
    }
    int pen_x = org.x, pen_y = org.y;
    const unsigned char* p = (const unsigned char*)text.c_str();
    const unsigned char* end = p + text.size();
    while (p < end) {
        FT_ULong code = 0;
        if (*p < 0x80) { code = *p++; }
        else if ((*p & 0xE0) == 0xC0) { code = ((*p & 0x1F) << 6) | (p[1] & 0x3F); p += 2; }
        else if ((*p & 0xF0) == 0xE0) { code = ((*p & 0x0F) << 12) | ((p[1] & 0x3F) << 6) | (p[2] & 0x3F); p += 3; }
        else if ((*p & 0xF8) == 0xF0) { code = ((*p & 0x07) << 18) | ((p[1] & 0x3F) << 12) | ((p[2] & 0x3F) << 6) | (p[3] & 0x3F); p += 4; }
        else { p++; continue; }
        if (FT_Load_Char(g_ft_face, code, FT_LOAD_RENDER)) continue;
        FT_GlyphSlot slot = g_ft_face->glyph;
        FT_Bitmap& bmp = slot->bitmap;
        int x0 = pen_x + slot->bitmap_left;
        int y0 = pen_y - slot->bitmap_top;
        for (int row = 0; row < (int)bmp.rows; row++) {
            int py = y0 + row;
            if (py < 0 || py >= img.rows) continue;
            const unsigned char* src = bmp.buffer + row * bmp.pitch;
            for (int col = 0; col < (int)bmp.width; col++) {
                int px = x0 + col;
                if (px < 0 || px >= img.cols) continue;
                unsigned char alpha = src[col];
                if (alpha == 0) continue;
                cv::Vec4b& dst = img.at<cv::Vec4b>(py, px);
                float a = alpha / 255.0f;
                dst[0] = (unsigned char)(dst[0] * (1 - a) + color[0] * a);
                dst[1] = (unsigned char)(dst[1] * (1 - a) + color[1] * a);
                dst[2] = (unsigned char)(dst[2] * (1 - a) + color[2] * a);
                dst[3] = 255;
            }
        }
        pen_x += slot->advance.x >> 6;
    }
}

static cv::Size getTextSizeCN(const std::string& text, int fontHeight) {
    cv::Size sz(0, fontHeight);
    if (!g_ft_face) return sz;
    if (fontHeight != g_ft_last_size) {
        FT_Set_Pixel_Sizes(g_ft_face, 0, fontHeight);
        g_ft_last_size = fontHeight;
    }
    const unsigned char* p = (const unsigned char*)text.c_str();
    const unsigned char* end = p + text.size();
    while (p < end) {
        FT_ULong code = 0;
        if (*p < 0x80) { code = *p++; }
        else if ((*p & 0xE0) == 0xC0) { code = ((*p & 0x1F) << 6) | (p[1] & 0x3F); p += 2; }
        else if ((*p & 0xF0) == 0xE0) { code = ((*p & 0x0F) << 12) | ((p[1] & 0x3F) << 6) | (p[2] & 0x3F); p += 3; }
        else if ((*p & 0xF8) == 0xF0) { code = ((*p & 0x07) << 18) | ((p[1] & 0x3F) << 12) | ((p[2] & 0x3F) << 6) | (p[3] & 0x3F); p += 4; }
        else { p++; continue; }
        if (FT_Load_Char(g_ft_face, code, FT_LOAD_DEFAULT)) continue;
        sz.width += g_ft_face->glyph->advance.x >> 6;
    }
    return sz;
}

static void draw_time(cv::Mat& rgba) {
    static time_t s_last_sec = 0;
    static std::string s_last_line;
    static int s_last_boxW = 0, s_last_boxH = 0;
    const int margin = 12, padX = 10, padY = 8;
    time_t now = time(nullptr);
    if (now != s_last_sec) {
        s_last_sec = now;
        struct tm* t = localtime(&now);
        static const char* kWeekCn[] = {"周日","周一","周二","周三","周四","周五","周六"};
        char line[128] = {0};
        snprintf(line, sizeof(line), "%04d年%02d月%02d日 %s %02d:%02d:%02d",
                 t->tm_year + 1900, t->tm_mon + 1, t->tm_mday,
                 kWeekCn[t->tm_wday], t->tm_hour, t->tm_min, t->tm_sec);
        s_last_line = line;
        if (g_ft_face) {
            cv::Size sz = getTextSizeCN(s_last_line, 32);
            s_last_boxW = sz.width + padX * 2;
            s_last_boxH = 32 + padY * 2;
        }
    }
    if (s_last_line.empty()) return;
    int boxRight = rgba.cols - margin / 2;
    int boxLeft = boxRight - s_last_boxW;
    int boxTop = margin;
    if (g_ft_face) {
        int baselineY = boxTop + padY + (int)(32 * 0.82f);
        putTextCN(rgba, s_last_line, cv::Point(boxLeft + padX, baselineY),
                  32, cv::Scalar(0, 255, 0, 255));
    }
}

static void draw_detections(cv::Mat& rgba) {
    std::vector<Object> objs;
    pthread_mutex_lock(&g_det_mutex);
    objs = g_last_detections;
    pthread_mutex_unlock(&g_det_mutex);
    if (objs.empty()) return;
    const int lineType = cv::LINE_AA;
    const int boxThickness = 5;
    const int fontSize = 36;
    for (const auto& obj : objs) {
        cv::Rect box((int)obj.rect.x, (int)obj.rect.y, (int)obj.rect.width, (int)obj.rect.height);
        if (box.width <= 0 || box.height <= 0) continue;
        const unsigned char* color = colors[obj.label % 19];
        cv::Scalar cc(color[0], color[1], color[2], 255);
        cv::rectangle(rgba, box, cc, boxThickness, lineType);
        std::string name = get_class_name(obj.label);
        char text[256];
        snprintf(text, sizeof(text), "%s %.1f%%", name.c_str(), obj.prob * 100);
        if (g_ft_face) {
            cv::Size ts = getTextSizeCN(text, fontSize);
            int labelTop = box.y - ts.height - 10;
            int labelBot = box.y;
            if (labelTop < 0) { labelTop = box.y + 4; labelBot = box.y + ts.height + 10; }
            cv::rectangle(rgba, cv::Rect(box.x, labelTop, ts.width + 12, ts.height + 12),
                          cc, cv::FILLED, lineType);
            cv::Scalar textcc = (color[0] + color[1] + color[2] >= 381)
                                ? cv::Scalar(0, 0, 0, 255) : cv::Scalar(255, 255, 255, 255);
            putTextCN(rgba, text, cv::Point(box.x + 6, labelBot - 6), fontSize, textcc);
        }
    }
}

// ================================================================
// UVCPreview 实现
// ================================================================
UVCPreview::UVCPreview(uvc_device_handle_t *devh)
        :	mPreviewWindow(NULL), mCaptureWindow(NULL), mDeviceHandle(devh),
             requestWidth(DEFAULT_PREVIEW_WIDTH), requestHeight(DEFAULT_PREVIEW_HEIGHT),
             requestMinFps(DEFAULT_PREVIEW_FPS_MIN), requestMaxFps(DEFAULT_PREVIEW_FPS_MAX),
             requestMode(DEFAULT_PREVIEW_MODE), requestBandwidth(DEFAULT_BANDWIDTH),
             frameWidth(DEFAULT_PREVIEW_WIDTH), frameHeight(DEFAULT_PREVIEW_HEIGHT),
             frameBytes(DEFAULT_PREVIEW_WIDTH * DEFAULT_PREVIEW_HEIGHT * 2),
             frameMode(0),
             previewBytes(DEFAULT_PREVIEW_WIDTH * DEFAULT_PREVIEW_HEIGHT * PREVIEW_PIXEL_BYTES),
             previewFormat(WINDOW_FORMAT_RGBA_8888), mIsRunning(false), mIsCapturing(false),
             captureQueu(NULL), mFrameCallbackObj(NULL), mFrameCallbackFunc(NULL),
             callbackPixelBytes(2) {
    ENTER();
    pthread_cond_init(&preview_sync, NULL);
    pthread_mutex_init(&preview_mutex, NULL);
    pthread_cond_init(&capture_sync, NULL);
    pthread_mutex_init(&capture_mutex, NULL);
    pthread_mutex_init(&pool_mutex, NULL);
    EXIT();
}

UVCPreview::~UVCPreview() {
    ENTER();
    if (mPreviewWindow) ANativeWindow_release(mPreviewWindow);
    mPreviewWindow = NULL;
    if (mCaptureWindow) ANativeWindow_release(mCaptureWindow);
    mCaptureWindow = NULL;
    clearPreviewFrame();
    clearCaptureFrame();
    clear_pool();
    pthread_mutex_lock(&preview_mutex);
    pthread_mutex_destroy(&preview_mutex);
    pthread_cond_destroy(&preview_sync);
    pthread_mutex_lock(&capture_mutex);
    pthread_mutex_destroy(&capture_mutex);
    pthread_cond_destroy(&capture_sync);
    pthread_mutex_destroy(&pool_mutex);
    EXIT();
}

uvc_frame_t *UVCPreview::get_frame(size_t data_bytes) {
    uvc_frame_t *frame = NULL;
    pthread_mutex_lock(&pool_mutex);
    if (!mFramePool.isEmpty()) frame = mFramePool.last();
    pthread_mutex_unlock(&pool_mutex);
    if UNLIKELY(!frame) frame = uvc_allocate_frame(data_bytes);
    return frame;
}

void UVCPreview::recycle_frame(uvc_frame_t *frame) {
    pthread_mutex_lock(&pool_mutex);
    if (LIKELY(mFramePool.size() < FRAME_POOL_SZ)) {
        mFramePool.put(frame);
        frame = NULL;
    }
    pthread_mutex_unlock(&pool_mutex);
    if (UNLIKELY(frame)) uvc_free_frame(frame);
}

void UVCPreview::init_pool(size_t data_bytes) {
    ENTER();
    clear_pool();
    pthread_mutex_lock(&pool_mutex);
    for (int i = 0; i < FRAME_POOL_SZ; i++) mFramePool.put(uvc_allocate_frame(data_bytes));
    pthread_mutex_unlock(&pool_mutex);
    EXIT();
}

void UVCPreview::clear_pool() {
    ENTER();
    pthread_mutex_lock(&pool_mutex);
    const int n = mFramePool.size();
    for (int i = 0; i < n; i++) uvc_free_frame(mFramePool[i]);
    mFramePool.clear();
    pthread_mutex_unlock(&pool_mutex);
    EXIT();
}

inline const bool UVCPreview::isRunning() const { return mIsRunning; }

int UVCPreview::setPreviewSize(int width, int height, int min_fps, int max_fps, int mode, float bandwidth) {
    ENTER();
    int result = 0;
    if ((requestWidth != width) || (requestHeight != height) || (requestMode != mode)) {
        requestWidth = width; requestHeight = height;
        requestMinFps = min_fps; requestMaxFps = max_fps;
        requestMode = mode; requestBandwidth = bandwidth;
        uvc_stream_ctrl_t ctrl;
        result = uvc_get_stream_ctrl_format_size_fps(mDeviceHandle, &ctrl,
                                                     !requestMode ? UVC_FRAME_FORMAT_YUYV : UVC_FRAME_FORMAT_MJPEG,
                                                     requestWidth, requestHeight, requestMinFps, requestMaxFps);
    }
    RETURN(result, int);
}

int UVCPreview::setPreviewDisplay(ANativeWindow *preview_window) {
    ENTER();
    pthread_mutex_lock(&preview_mutex);
    if (mPreviewWindow != preview_window) {
        if (mPreviewWindow) ANativeWindow_release(mPreviewWindow);
        mPreviewWindow = preview_window;
        if (LIKELY(mPreviewWindow)) {
            ANativeWindow_setBuffersGeometry(mPreviewWindow, frameWidth, frameHeight, previewFormat);
        }
    }
    pthread_mutex_unlock(&preview_mutex);
    RETURN(0, int);
}

int UVCPreview::setFrameCallback(JNIEnv *env, jobject frame_callback_obj, int pixel_format) {
    ENTER();
    pthread_mutex_lock(&capture_mutex);
    if (isRunning() && isCapturing()) {
        mIsCapturing = false;
        if (mFrameCallbackObj) {
            pthread_cond_signal(&capture_sync);
            pthread_cond_wait(&capture_sync, &capture_mutex);
        }
    }
    if (!env->IsSameObject(mFrameCallbackObj, frame_callback_obj)) {
        iframecallback_fields.onFrame = NULL;
        if (mFrameCallbackObj) env->DeleteGlobalRef(mFrameCallbackObj);
        mFrameCallbackObj = frame_callback_obj;
        if (frame_callback_obj) {
            jclass clazz = env->GetObjectClass(frame_callback_obj);
            if (LIKELY(clazz)) {
                iframecallback_fields.onFrame = env->GetMethodID(clazz, "onFrame", "(Ljava/nio/ByteBuffer;)V");
            }
            env->ExceptionClear();
            if (!iframecallback_fields.onFrame) {
                env->DeleteGlobalRef(frame_callback_obj);
                mFrameCallbackObj = frame_callback_obj = NULL;
            }
        }
    }
    if (frame_callback_obj) {
        mPixelFormat = pixel_format;
        callbackPixelFormatChanged();
    }
    pthread_mutex_unlock(&capture_mutex);
    RETURN(0, int);
}

void UVCPreview::callbackPixelFormatChanged() {
    mFrameCallbackFunc = NULL;
    const size_t sz = requestWidth * requestHeight;
    switch (mPixelFormat) {
        case PIXEL_FORMAT_RAW:       callbackPixelBytes = sz * 2; break;
        case PIXEL_FORMAT_YUV:       callbackPixelBytes = sz * 2; break;
        case PIXEL_FORMAT_RGB565:    mFrameCallbackFunc = uvc_any2rgb565; callbackPixelBytes = sz * 2; break;
        case PIXEL_FORMAT_RGBX:      mFrameCallbackFunc = uvc_any2rgbx;   callbackPixelBytes = sz * 4; break;
        case PIXEL_FORMAT_YUV20SP:   mFrameCallbackFunc = uvc_yuyv2iyuv420SP; callbackPixelBytes = (sz * 3) / 2; break;
        case PIXEL_FORMAT_NV21:      mFrameCallbackFunc = uvc_yuyv2yuv420SP;  callbackPixelBytes = (sz * 3) / 2; break;
    }
}

void UVCPreview::clearDisplay() {
    ENTER();
    ANativeWindow_Buffer buffer;
    pthread_mutex_lock(&capture_mutex);
    if (LIKELY(mCaptureWindow)) {
        if (LIKELY(ANativeWindow_lock(mCaptureWindow, &buffer, NULL) == 0)) {
            uint8_t *dest = (uint8_t *)buffer.bits;
            const size_t bytes = buffer.width * PREVIEW_PIXEL_BYTES;
            const int stride = buffer.stride * PREVIEW_PIXEL_BYTES;
            for (int i = 0; i < buffer.height; i++) { memset(dest, 0, bytes); dest += stride; }
            ANativeWindow_unlockAndPost(mCaptureWindow);
        }
    }
    pthread_mutex_unlock(&capture_mutex);
    pthread_mutex_lock(&preview_mutex);
    if (LIKELY(mPreviewWindow)) {
        if (LIKELY(ANativeWindow_lock(mPreviewWindow, &buffer, NULL) == 0)) {
            uint8_t *dest = (uint8_t *)buffer.bits;
            const size_t bytes = buffer.width * PREVIEW_PIXEL_BYTES;
            const int stride = buffer.stride * PREVIEW_PIXEL_BYTES;
            for (int i = 0; i < buffer.height; i++) { memset(dest, 0, bytes); dest += stride; }
            ANativeWindow_unlockAndPost(mPreviewWindow);
        }
    }
    pthread_mutex_unlock(&preview_mutex);
    EXIT();
}

int UVCPreview::startPreview() {
    ENTER();
    int result = EXIT_FAILURE;
    if (!isRunning()) {
        mIsRunning = true;
        pthread_mutex_lock(&preview_mutex);
        if (LIKELY(mPreviewWindow)) {
            result = pthread_create(&preview_thread, NULL, preview_thread_func, (void *)this);
        }
        pthread_mutex_unlock(&preview_mutex);
        if (UNLIKELY(result != EXIT_SUCCESS)) {
            mIsRunning = false;
            pthread_mutex_lock(&preview_mutex);
            pthread_cond_signal(&preview_sync);
            pthread_mutex_unlock(&preview_mutex);
        }
    }
    RETURN(result, int);
}

int UVCPreview::stopPreview() {
    ENTER();
    bool b = isRunning();
    if (LIKELY(b)) {
        mIsRunning = false;
        pthread_cond_signal(&preview_sync);
        if (mHasCapturing) {
            pthread_cond_signal(&capture_sync);
            if (capture_thread && pthread_join(capture_thread, NULL) != EXIT_SUCCESS) {}
        }
        if (preview_thread && pthread_join(preview_thread, NULL) != EXIT_SUCCESS) {}
        clearDisplay();
    }
    mHasCapturing = false;
    clearPreviewFrame();
    clearCaptureFrame();
    if (pthread_mutex_lock(&preview_mutex) == 0) {
        if (mPreviewWindow) { ANativeWindow_release(mPreviewWindow); mPreviewWindow = NULL; }
        pthread_mutex_unlock(&preview_mutex);
    }
    if (pthread_mutex_lock(&capture_mutex) == 0) {
        if (mCaptureWindow) { ANativeWindow_release(mCaptureWindow); mCaptureWindow = NULL; }
        pthread_mutex_unlock(&capture_mutex);
    }
    RETURN(0, int);
}

void UVCPreview::uvc_preview_frame_callback(uvc_frame_t *frame, void *vptr_args) {
    UVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);
    if UNLIKELY(!preview->isRunning() || !frame || !frame->frame_format || !frame->data || !frame->data_bytes) return;
    if (UNLIKELY(((frame->frame_format != UVC_FRAME_FORMAT_MJPEG) && (frame->actual_bytes < preview->frameBytes))
                 || (frame->width != preview->frameWidth) || (frame->height != preview->frameHeight))) return;
    if (LIKELY(preview->isRunning())) {
        uvc_frame_t *copy = preview->get_frame(frame->data_bytes);
        if (UNLIKELY(!copy)) return;
        uvc_error_t ret = uvc_duplicate_frame(frame, copy);
        if (UNLIKELY(ret)) { preview->recycle_frame(copy); return; }
        preview->addPreviewFrame(copy);
    }
}

void UVCPreview::addPreviewFrame(uvc_frame_t *frame) {
    pthread_mutex_lock(&preview_mutex);
    if (isRunning() && (previewFrames.size() < MAX_FRAME)) {
        previewFrames.put(frame);
        frame = NULL;
        pthread_cond_signal(&preview_sync);
    }
    pthread_mutex_unlock(&preview_mutex);
    if (frame) recycle_frame(frame);
}

uvc_frame_t *UVCPreview::waitPreviewFrame() {
    uvc_frame_t *frame = NULL;
    pthread_mutex_lock(&preview_mutex);
    if (!previewFrames.size()) pthread_cond_wait(&preview_sync, &preview_mutex);
    if (LIKELY(isRunning() && previewFrames.size() > 0)) frame = previewFrames.remove(0);
    pthread_mutex_unlock(&preview_mutex);
    return frame;
}

void UVCPreview::clearPreviewFrame() {
    pthread_mutex_lock(&preview_mutex);
    for (int i = 0; i < previewFrames.size(); i++) recycle_frame(previewFrames[i]);
    previewFrames.clear();
    pthread_mutex_unlock(&preview_mutex);
}

void *UVCPreview::preview_thread_func(void *vptr_args) {
    int result;
    ENTER();
    UVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);
    if (LIKELY(preview)) {
        uvc_stream_ctrl_t ctrl;
        result = preview->prepare_preview(&ctrl);
        if (LIKELY(!result)) preview->do_preview(&ctrl);
    }
    PRE_EXIT();
    pthread_exit(NULL);
}

int UVCPreview::prepare_preview(uvc_stream_ctrl_t *ctrl) {
    uvc_error_t result;
    ENTER();
    result = uvc_get_stream_ctrl_format_size_fps(mDeviceHandle, ctrl,
                                                 !requestMode ? UVC_FRAME_FORMAT_YUYV : UVC_FRAME_FORMAT_MJPEG,
                                                 requestWidth, requestHeight, requestMinFps, requestMaxFps);
    if (LIKELY(!result)) {
        uvc_frame_desc_t *frame_desc;
        result = uvc_get_frame_desc(mDeviceHandle, ctrl, &frame_desc);
        if (LIKELY(!result)) {
            frameWidth = frame_desc->wWidth;
            frameHeight = frame_desc->wHeight;
            pthread_mutex_lock(&preview_mutex);
            if (LIKELY(mPreviewWindow)) {
                ANativeWindow_setBuffersGeometry(mPreviewWindow, frameWidth, frameHeight, previewFormat);
            }
            pthread_mutex_unlock(&preview_mutex);
        } else { frameWidth = requestWidth; frameHeight = requestHeight; }
        frameMode = requestMode;
        frameBytes = frameWidth * frameHeight * (!requestMode ? 2 : 4);
        previewBytes = frameWidth * frameHeight * PREVIEW_PIXEL_BYTES;
    }
    RETURN(result, int);
}

void UVCPreview::do_preview(uvc_stream_ctrl_t *ctrl) {
    ENTER();
    uvc_frame_t *frame = NULL;
    uvc_frame_t *frame_mjpeg = NULL;
    uvc_error_t result = uvc_start_streaming_bandwidth(
            mDeviceHandle, ctrl, uvc_preview_frame_callback, (void *)this, requestBandwidth, 0);
    mHasCapturing = false;
    if (LIKELY(!result)) {
        clearPreviewFrame();
        if (pthread_create(&capture_thread, NULL, capture_thread_func, (void *)this) == 0) {
            mHasCapturing = true;
        }
        if (frameMode) {
            for ( ; LIKELY(isRunning()) ; ) {
                frame_mjpeg = waitPreviewFrame();
                if (LIKELY(frame_mjpeg)) {
                    frame = get_frame(frame_mjpeg->width * frame_mjpeg->height * 2);
                    result = uvc_mjpeg2yuyv(frame_mjpeg, frame);
                    recycle_frame(frame_mjpeg);
                    if (LIKELY(!result)) {
                        frame = draw_preview_one(frame, &mPreviewWindow, uvc_any2rgbx, 4);
                        addCaptureFrame(frame);
                    } else recycle_frame(frame);
                }
            }
        } else {
            for ( ; LIKELY(isRunning()) ; ) {
                frame = waitPreviewFrame();
                if (LIKELY(frame)) {
                    frame = draw_preview_one(frame, &mPreviewWindow, uvc_any2rgbx, 4);
                    addCaptureFrame(frame);
                }
            }
        }
        pthread_cond_signal(&capture_sync);
        uvc_stop_streaming(mDeviceHandle);
    }
    EXIT();
}

static void copyFrame(const uint8_t *src, uint8_t *dest, const int width, int height,
                      const int stride_src, const int stride_dest) {
    const int h8 = height % 8;
    for (int i = 0; i < h8; i++) { memcpy(dest, src, width); dest += stride_dest; src += stride_src; }
    for (int i = 0; i < height; i += 8) {
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
        memcpy(dest, src, width); dest += stride_dest; src += stride_src;
    }
}
int copyToSurface(uvc_frame_t *frame, ANativeWindow **window) {
    int result = 0;
    // ★ 参考鸿蒙管线：预览/增强使用 (核数-1) 的 OpenCV 线程池；
    //   原先每帧 cv::setNumThreads(1) 把增强/绘制锁死在单线程。
    //   仅当全局设置被推理线程改动过才重建一次线程池。
    static const int kCvThreads = std::max(1, (int)std::thread::hardware_concurrency() - 1);
    if (cv::getNumThreads() != kCvThreads) cv::setNumThreads(kCvThreads);
    cv::Mat rgba(frame->height, frame->width, CV_8UC4, frame->data);
    bool noDetect = !g_recognize_enabled.load()
                    && !g_motion_enabled.load() && !g_depth_enabled
                    && g_zoom_scale.load() < 1.001f && !g_enhance_enabled.load();
    if (noDetect) {
        draw_time(rgba);
    } else {
        float zoom = g_zoom_scale.load();
        if (zoom > 1.001f) {
            int W = frame->width, H = frame->height;
            int cropW = std::max(16, std::min(W, (int)(W / zoom)));
            int cropH = std::max(16, std::min(H, (int)(H / zoom)));
            int x = (W - cropW) / 2, y = (H - cropH) / 2;
            cv::Rect roi(x, y, cropW, cropH);
            // ★ 参考鸿蒙 ProcessExternalRgba 变焦逻辑：省掉 clone 的整帧分配+拷贝，
            //   复用 thread_local 缓冲直接 resize 回原尺寸
            static thread_local cv::Mat zoomBuf;
            cv::resize(rgba(roi), zoomBuf, cv::Size(W, H), 0, 0, cv::INTER_LINEAR);
            zoomBuf.copyTo(rgba);
        }
        if (g_enhance_enabled.load()) enhanceImage(rgba, g_enhance_level.load());
        draw_time(rgba);
        static int s_motion_tick = 0;
        if ((++s_motion_tick & 1) == 0) update_motion_level(rgba);
        static int64_t s_last_depth_ms = 0;
        int64_t t_depth = now_ms();
        if (t_depth - s_last_depth_ms >= 500) {
            s_last_depth_ms = t_depth;
            update_depth_cm(rgba);
        }
        if (g_yolo && g_recognize_enabled.load()) {
            yolo_detect_start();
            int64_t interval = DETECT_INTERVAL_MS;
            {
                pthread_mutex_lock(&g_det_mutex);
                bool hasTarget = !g_last_detections.empty();
                pthread_mutex_unlock(&g_det_mutex);
                if (!hasTarget) interval = DETECT_INTERVAL_IDLE_MS;
            }
            int64_t t = now_ms();
            if (t - g_last_submit_ms >= interval) {
                g_last_submit_ms = t;
                cv::Mat rgb;
                cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
                yolo_submit_frame(rgb);
            }
            draw_detections(rgba);
        } else {
            pthread_mutex_lock(&g_det_mutex);
            g_last_detections.clear();
            pthread_mutex_unlock(&g_det_mutex);
        }
    }

    // 拷贝到 surface（原有逻辑，未改动）
    if (LIKELY(*window)) {
        ANativeWindow_Buffer buffer;
        if (LIKELY(ANativeWindow_lock(*window, &buffer, NULL) == 0)) {
            const uint8_t *src = (uint8_t *)frame->data;
            const int src_w = frame->width * PREVIEW_PIXEL_BYTES;
            const int src_step = frame->width * PREVIEW_PIXEL_BYTES;
            uint8_t *dest = (uint8_t *)buffer.bits;
            const int dest_w = buffer.width * PREVIEW_PIXEL_BYTES;
            const int dest_step = buffer.stride * PREVIEW_PIXEL_BYTES;
            const int w = src_w < dest_w ? src_w : dest_w;
            const int h = frame->height < buffer.height ? frame->height : buffer.height;
            copyFrame(src, dest, w, h, src_step, dest_step);
            ANativeWindow_unlockAndPost(*window);
        } else result = -1;
    } else result = -1;
    return result;
}

uvc_frame_t *UVCPreview::draw_preview_one(uvc_frame_t *frame, ANativeWindow **window,
                                          convFunc_t convert_func, int pixcelBytes) {
    int b = 0;
    pthread_mutex_lock(&preview_mutex);
    b = *window != NULL;
    pthread_mutex_unlock(&preview_mutex);
    if (LIKELY(b)) {
        uvc_frame_t *converted;
        if (convert_func) {
            converted = get_frame(frame->width * frame->height * pixcelBytes);
            if LIKELY(converted) {
                b = convert_func(frame, converted);
                if (!b) {
                    pthread_mutex_lock(&preview_mutex);
                    copyToSurface(converted, window);
                    pthread_mutex_unlock(&preview_mutex);
                }
                recycle_frame(converted);
            }
        } else {
            pthread_mutex_lock(&preview_mutex);
            copyToSurface(frame, window);
            pthread_mutex_unlock(&preview_mutex);
        }
    }
    return frame;
}

inline const bool UVCPreview::isCapturing() const { return mIsCapturing; }

int UVCPreview::setCaptureDisplay(ANativeWindow *capture_window) {
    ENTER();
    pthread_mutex_lock(&capture_mutex);
    if (isRunning() && isCapturing()) {
        mIsCapturing = false;
        if (mCaptureWindow) {
            pthread_cond_signal(&capture_sync);
            pthread_cond_wait(&capture_sync, &capture_mutex);
        }
    }
    if (mCaptureWindow != capture_window) {
        if (UNLIKELY(mCaptureWindow)) ANativeWindow_release(mCaptureWindow);
        mCaptureWindow = capture_window;
        if (mCaptureWindow) {
            int32_t window_format = ANativeWindow_getFormat(mCaptureWindow);
            if ((window_format != WINDOW_FORMAT_RGB_565) && (previewFormat == WINDOW_FORMAT_RGB_565)) {
                ANativeWindow_release(mCaptureWindow);
                mCaptureWindow = NULL;
            }
        }
    }
    pthread_mutex_unlock(&capture_mutex);
    RETURN(0, int);
}

void UVCPreview::addCaptureFrame(uvc_frame_t *frame) {
    pthread_mutex_lock(&capture_mutex);
    if (LIKELY(isRunning())) {
        if (captureQueu) recycle_frame(captureQueu);
        captureQueu = frame;
        pthread_cond_broadcast(&capture_sync);
    } else recycle_frame(frame);
    pthread_mutex_unlock(&capture_mutex);
}

uvc_frame_t *UVCPreview::waitCaptureFrame() {
    uvc_frame_t *frame = NULL;
    pthread_mutex_lock(&capture_mutex);
    if (!captureQueu) {
        ts.tv_sec = 0; ts.tv_nsec = 0;
#if _POSIX_TIMERS > 0
        clock_gettime(CLOCK_REALTIME, &ts);
#else
        gettimeofday(&tv, NULL);
        ts.tv_sec = tv.tv_sec; ts.tv_nsec = tv.tv_usec * 1000;
#endif
        ts.tv_sec += 1; ts.tv_nsec += 0;
        pthread_cond_timedwait(&capture_sync, &capture_mutex, &ts);
    }
    if (LIKELY(isRunning() && captureQueu)) { frame = captureQueu; captureQueu = NULL; }
    pthread_mutex_unlock(&capture_mutex);
    return frame;
}

void UVCPreview::clearCaptureFrame() {
    pthread_mutex_lock(&capture_mutex);
    if (captureQueu) recycle_frame(captureQueu);
    captureQueu = NULL;
    pthread_mutex_unlock(&capture_mutex);
}

void *UVCPreview::capture_thread_func(void *vptr_args) {
    ENTER();
    UVCPreview *preview = reinterpret_cast<UVCPreview *>(vptr_args);
    if (LIKELY(preview)) {
        JavaVM *vm = getVM();
        JNIEnv *env;
        vm->AttachCurrentThread(&env, NULL);
        preview->do_capture(env);
        vm->DetachCurrentThread();
    }
    PRE_EXIT();
    pthread_exit(NULL);
}

void UVCPreview::do_capture(JNIEnv *env) {
    ENTER();
    clearCaptureFrame();
    callbackPixelFormatChanged();
    for (; isRunning() ;) {
        mIsCapturing = true;
        if (mCaptureWindow) do_capture_surface(env);
        else do_capture_idle_loop(env);
        pthread_cond_broadcast(&capture_sync);
    }
    EXIT();
}

void UVCPreview::do_capture_idle_loop(JNIEnv *env) {
    ENTER();
    for (; isRunning() && isCapturing() ;) do_capture_callback(env, waitCaptureFrame());
    EXIT();
}

void UVCPreview::do_capture_surface(JNIEnv *env) {
    ENTER();
    uvc_frame_t *frame = NULL;
    uvc_frame_t *converted = NULL;
    char *local_picture_path;
    for (; isRunning() && isCapturing() ;) {
        frame = waitCaptureFrame();
        if (LIKELY(frame)) {
            if LIKELY(isCapturing()) {
                if (UNLIKELY(!converted)) converted = get_frame(previewBytes);
                if (LIKELY(converted)) {
                    int b = uvc_any2rgbx(frame, converted);
                    if (!b) { if (LIKELY(mCaptureWindow)) copyToSurface(converted, &mCaptureWindow); }
                }
            }
            do_capture_callback(env, frame);
        }
    }
    if (converted) recycle_frame(converted);
    if (mCaptureWindow) { ANativeWindow_release(mCaptureWindow); mCaptureWindow = NULL; }
    EXIT();
}

void UVCPreview::do_capture_callback(JNIEnv *env, uvc_frame_t *frame) {
    ENTER();
    if (LIKELY(frame)) {
        uvc_frame_t *callback_frame = frame;
        if (mFrameCallbackObj) {
            if (mFrameCallbackFunc) {
                callback_frame = get_frame(callbackPixelBytes);
                if (LIKELY(callback_frame)) {
                    int b = mFrameCallbackFunc(frame, callback_frame);
                    recycle_frame(frame);
                    if (UNLIKELY(b)) goto SKIP;
                } else { callback_frame = frame; goto SKIP; }
            }
            jobject buf = env->NewDirectByteBuffer(callback_frame->data, callbackPixelBytes);
            if (iframecallback_fields.onFrame) {
                env->CallVoidMethod(mFrameCallbackObj, iframecallback_fields.onFrame, buf);
            }
            env->ExceptionClear();
            env->DeleteLocalRef(buf);
        }
        SKIP:
        recycle_frame(callback_frame);
    }
    EXIT();
}

// ================================================================
// JNI
// ================================================================
extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetAssetManager(JNIEnv* env, jclass clazz, jobject assetManager) {
g_asset_mgr = AAssetManager_fromJava(env, assetManager);
LOGI("AssetManager set: %p", g_asset_mgr);
}

static pthread_mutex_t g_yolo_init_mutex = PTHREAD_MUTEX_INITIALIZER;

/**
 * 加载模型：assets/{name}.param / {name}.bin / {name}.txt
 *   name 传空则使用 g_current_model（默认 yolov12n）
 */
extern "C" JNIEXPORT jboolean JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeInitYolo(JNIEnv* env, jclass clazz, jstring modelName) {
pthread_mutex_lock(&g_yolo_init_mutex);

std::string target_model;
if (modelName != nullptr) {
const char* chars = env->GetStringUTFChars(modelName, nullptr);
if (chars) { target_model = chars; env->ReleaseStringUTFChars(modelName, chars); }
}
pthread_mutex_lock(&g_model_mutex);
if (target_model.empty()) target_model = g_current_model;
pthread_mutex_unlock(&g_model_mutex);
if (target_model.empty()) target_model = DEFAULT_MODEL_NAME;

// ★ 若当前模型名一致【且输入尺寸也一致】且已经加载过，直接返回
if (g_yolo) {
pthread_mutex_lock(&g_model_mutex);
bool same = (g_current_model == target_model);
pthread_mutex_unlock(&g_model_mutex);
int want_size = g_input_size.load();
if (same && g_loaded_input_size == want_size) {
if (!g_ft_face && g_asset_mgr) init_freetype(g_asset_mgr);
// 类别名也确保已加载
if (g_class_names.empty()) load_class_names_for_model(target_model);
pthread_mutex_unlock(&g_yolo_init_mutex);
return JNI_TRUE;
}
}
if (!g_asset_mgr) {
LOGE("initYolo: asset manager is null");
pthread_mutex_unlock(&g_yolo_init_mutex);
return JNI_FALSE;
}

std::string param_path = target_model + ".param";
std::string bin_path   = target_model + ".bin";

AAsset* paramAsset = AAssetManager_open(g_asset_mgr, param_path.c_str(), AASSET_MODE_BUFFER);
AAsset* binAsset   = AAssetManager_open(g_asset_mgr, bin_path.c_str(),   AASSET_MODE_BUFFER);
if (!paramAsset || !binAsset) {
LOGE("initYolo: model files not found: %s / %s", param_path.c_str(), bin_path.c_str());
if (paramAsset) AAsset_close(paramAsset);
if (binAsset)   AAsset_close(binAsset);
pthread_mutex_unlock(&g_yolo_init_mutex);
return JNI_FALSE;
}
AAsset_close(paramAsset);
AAsset_close(binAsset);

cv::setNumThreads(1);
#pragma omp parallel
{ omp_set_num_threads(1); }

// ★★★ 关键：先把旧的 g_yolo 停掉、销毁，且把指针置空，
//        用临时对象完成所有加载和 self-test，最后再赋给 g_yolo ★★★
yolo_detect_stop();

// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
// ★ 修改点 2a：清空旧模型的检测结果
//   否则渲染线程会用【新】g_class_names 去查【旧】g_last_detections 的 label，
//   表现为"多个模型同时在跑"（旧框 + 新名字 / 类别错乱）
// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
{
pthread_mutex_lock(&g_det_mutex);
g_last_detections.clear();
pthread_mutex_unlock(&g_det_mutex);
}

// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
// ★ 修改点 2b：清空待处理帧队列
//   避免旧模型残留帧进入新模型的推理流水线
// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
{
pthread_mutex_lock(&g_pending_mutex);
g_pending_frame.release();
g_pending_ready = false;
pthread_mutex_unlock(&g_pending_mutex);
}

// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
// ★ 修改点 2c：丢弃旧的手机摄像头提交时间戳
//   否则切换模型后手机路径可能还要等 300~800ms 才提交第一帧，
//   视觉上像"新模型没接管"
// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
g_phone_last_submit_ms.store(0);

{
pthread_mutex_lock(&g_yolo_access_mutex);
if (g_yolo) { delete g_yolo; g_yolo = nullptr; }
pthread_mutex_unlock(&g_yolo_access_mutex);
}

Yolo* newYolo = new Yolo();
static const float kMeanVals[3] = {0.f, 0.f, 0.f};
static const float kNormVals[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
std::string model_prefix = target_model;
int cur_size = g_input_size.load();   // ★ 从全局读取当前尺寸
LOGI("initYolo: loading model=%s, input_size=%d", target_model.c_str(), cur_size);
int ret = newYolo->load(g_asset_mgr, model_prefix.c_str(), cur_size, kMeanVals, kNormVals, false);
if (ret != 0) {
LOGE("initYolo: load failed ret=%d model=%s", ret, target_model.c_str());
delete newYolo;
pthread_mutex_unlock(&g_yolo_init_mutex);
return JNI_FALSE;
}

// 加载类别名（先加载，供 self-test 用，也方便失败时恢复）
load_class_names_for_model(target_model);

// ★★★ 热推理自检 ★★★
{
bool self_ok = false;
try {
cv::Mat dummy(cur_size, cur_size, CV_8UC3);   // ★ 跟随当前尺寸
cv::randu(dummy, cv::Scalar(0, 0, 0), cv::Scalar(255, 255, 255));
std::vector<Object> t;
int self_ret = newYolo->detect(dummy, t, 0.5f, 0.5f);
if (self_ret == 0) {
self_ok = true;
LOGI("initYolo self-test OK (model=%s, detect=%zu)", target_model.c_str(), t.size());
} else {
LOGE("initYolo self-test FAILED ret=%d model=%s", self_ret, target_model.c_str());
}
} catch (const cv::Exception& e) {
LOGE("initYolo self-test cv::Exception: %s", e.what());
} catch (const std::exception& e) {
LOGE("initYolo self-test std::exception: %s", e.what());
} catch (...) {
LOGE("initYolo self-test unknown exception");
}
if (!self_ok) {
delete newYolo;
pthread_mutex_unlock(&g_yolo_init_mutex);
return JNI_FALSE;
}
}

if (!init_freetype(g_asset_mgr)) LOGW("initYolo: freetype init failed");

// ★★★ 全部完成，再把新对象发布出去 ★★★
{
pthread_mutex_lock(&g_yolo_access_mutex);
g_yolo = newYolo;
pthread_mutex_unlock(&g_yolo_access_mutex);
}
pthread_mutex_lock(&g_model_mutex);
g_current_model = target_model;
pthread_mutex_unlock(&g_model_mutex);

// ★★★ 新增：记录本次加载尺寸，供缓存判断用 ★★★
g_loaded_input_size = cur_size;
LOGI("initYolo: published model=%s, input_size=%d", target_model.c_str(), cur_size);

// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
// ★ 修改点 2d：发布后再次清空检测（双保险）
//   防止 self-test / load_class_names 期间有新帧被错误推理并写入
// ★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★★
{
pthread_mutex_lock(&g_det_mutex);
g_last_detections.clear();
pthread_mutex_unlock(&g_det_mutex);
}

LOGI("initYolo: success, model=%s, classes=%zu",
target_model.c_str(), g_class_names.size());
pthread_mutex_unlock(&g_yolo_init_mutex);
return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeReleaseYolo(JNIEnv* env, jclass clazz) {
pthread_mutex_lock(&g_yolo_init_mutex);
yolo_detect_stop();
if (g_yolo) { delete g_yolo; g_yolo = nullptr; }
// ★ 新增 3 行：清空模型名，避免 Kotlin 侧 ensureYoloLoaded 误判"已加载"
pthread_mutex_lock(&g_model_mutex);
g_current_model = "";
pthread_mutex_unlock(&g_model_mutex);
if (g_ft_face) { FT_Done_Face(g_ft_face); g_ft_face = nullptr; }
if (g_ft_lib) { FT_Done_FreeType(g_ft_lib); g_ft_lib = nullptr; }
g_font_data.clear(); g_font_data.shrink_to_fit(); g_ft_last_size = -1;
g_clahe_cache = nullptr;
pthread_mutex_unlock(&g_yolo_init_mutex);
}

extern "C" JNIEXPORT jstring JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetCurrentModel(JNIEnv* env, jclass clazz) {
pthread_mutex_lock(&g_model_mutex);
std::string m = g_current_model;
pthread_mutex_unlock(&g_model_mutex);
return env->NewStringUTF(m.c_str());
}
// ★ 扫描 assets 根目录下所有 .param，返回模型名（不含扩展名）
extern "C" JNIEXPORT jobjectArray JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeListModels(JNIEnv* env, jclass clazz) {
std::vector<std::string> models;
if (g_asset_mgr) {
AAssetDir* dir = AAssetManager_openDir(g_asset_mgr, "");
if (dir) {
const char* filename;
while ((filename = AAssetDir_getNextFileName(dir)) != nullptr) {
std::string fn(filename);
const std::string suffix = ".param";
if (fn.size() > suffix.size() &&
fn.compare(fn.size() - suffix.size(), suffix.size(), suffix) == 0) {
models.push_back(fn.substr(0, fn.size() - suffix.size()));
}
}
AAssetDir_close(dir);
}
}
std::sort(models.begin(), models.end());
models.erase(std::unique(models.begin(), models.end()), models.end());

// 默认模型（yolov12n）排首位
auto it = std::find(models.begin(), models.end(), std::string(DEFAULT_MODEL_NAME));
if (it != models.end()) std::rotate(models.begin(), it, it + 1);

jclass strCls = env->FindClass("java/lang/String");
jobjectArray result = env->NewObjectArray((jsize)models.size(), strCls, nullptr);
for (size_t i = 0; i < models.size(); i++) {
jstring s = env->NewStringUTF(models[i].c_str());
env->SetObjectArrayElement(result, (jsize)i, s);
env->DeleteLocalRef(s);
}
return result;
}

// ★ 获取当前模型的类别列表
extern "C" JNIEXPORT jobjectArray JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetClassNames(JNIEnv* env, jclass clazz) {
pthread_mutex_lock(&g_class_names_mutex);
std::vector<std::string> names = g_class_names;
pthread_mutex_unlock(&g_class_names_mutex);
//LOGI("nativeGetClassNames: returning %zu names", names.size());
jclass strCls = env->FindClass("java/lang/String");
jobjectArray result = env->NewObjectArray((jsize)names.size(), strCls, nullptr);
for (size_t i = 0; i < names.size(); i++) {
jstring s = env->NewStringUTF(names[i].c_str());
env->SetObjectArrayElement(result, (jsize)i, s);
env->DeleteLocalRef(s);
}
return result;
}


extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetRecognizeEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
g_recognize_enabled.store(enabled == JNI_TRUE);
if (!enabled) {
pthread_mutex_lock(&g_det_mutex);
g_last_detections.clear();
pthread_mutex_unlock(&g_det_mutex);
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetRecognizeConfidence(JNIEnv* env, jclass clazz, jfloat confidence) {
if (confidence < 0.01f) confidence = 0.01f;
if (confidence > 0.99f) confidence = 0.99f;
g_recognize_confidence.store(confidence);
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetRecognizeConfidence(JNIEnv* env, jclass clazz) {
return g_recognize_confidence.load();
}

extern "C" JNIEXPORT jboolean JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeIsRecognizeEnabled(JNIEnv* env, jclass clazz) {
return g_recognize_enabled.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetZoomScale(JNIEnv* env, jclass clazz, jfloat scale) {
if (scale < 1.0f) scale = 1.0f;
if (scale > 5.0f) scale = 5.0f;
g_zoom_scale.store(scale);
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetZoomScale(JNIEnv* env, jclass clazz) {
return g_zoom_scale.load();
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetEnhanceEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
g_enhance_enabled.store(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT jboolean JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeIsEnhanceEnabled(JNIEnv* env, jclass clazz) {
return g_enhance_enabled.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetEnhanceLevel(JNIEnv* env, jclass clazz, jint level) {
if (level < 0) level = 0;
if (level > 2) level = 2;
g_enhance_level.store(level);
}

extern "C" JNIEXPORT jint JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetEnhanceLevel(JNIEnv* env, jclass clazz) {
return g_enhance_level.load();
}

extern "C" JNIEXPORT jboolean JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeIsWater(JNIEnv* env, jclass clazz) {
return g_is_water.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetWaterConfidence(JNIEnv* env, jclass clazz) {
return g_water_confidence.load();
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetWaterTurbidity(JNIEnv* env, jclass clazz) {
return g_water_turbidity.load();
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetMotionLevel(JNIEnv* env, jclass clazz) {
return g_motion_level.load();
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetMotionThreshold(JNIEnv* env, jclass clazz, jfloat threshold) {
g_motion_threshold.store(threshold);
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetMotionThreshold(JNIEnv* env, jclass clazz) {
return g_motion_threshold.load();
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetMotionEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
g_motion_enabled.store(enabled == JNI_TRUE);
if (!enabled) {
g_motion_level.store(0.0f);
pthread_mutex_lock(&g_motion_mutex);
g_gray_history.clear();
pthread_mutex_unlock(&g_motion_mutex);
}
}

extern "C" JNIEXPORT jboolean JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeIsMotionEnabled(JNIEnv* env, jclass clazz) {
return g_motion_enabled.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetDepthCm(JNIEnv* env, jclass clazz) {
pthread_mutex_lock(&g_depth_mutex);
float d = g_depth_cm;
pthread_mutex_unlock(&g_depth_mutex);
return d;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetDepthEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
g_depth_enabled = (enabled == JNI_TRUE);
if (!enabled) {
pthread_mutex_lock(&g_depth_mutex);
g_depth_cm = 0.0f;
g_depth_history.clear();
pthread_mutex_unlock(&g_depth_mutex);
g_is_water.store(false);
g_water_confidence.store(0.0f);
g_water_turbidity.store(0.0f);
}
}

extern "C" JNIEXPORT jboolean JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeIsDepthEnabled(JNIEnv* env, jclass clazz) {
return g_depth_enabled ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetDepthMaxCm(JNIEnv* env, jclass clazz, jfloat maxCm) {
pthread_mutex_lock(&g_depth_mutex);
g_depth_max_cm = maxCm;
pthread_mutex_unlock(&g_depth_mutex);
}

extern "C" JNIEXPORT jfloat JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetDepthMaxCm(JNIEnv* env, jclass clazz) {
return g_depth_max_cm;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeClearDetections(JNIEnv* env, jclass clazz) {
pthread_mutex_lock(&g_det_mutex);
g_last_detections.clear();
pthread_mutex_unlock(&g_det_mutex);
g_motion_level.store(0.0f);
pthread_mutex_lock(&g_motion_mutex);
g_gray_history.clear();
pthread_mutex_unlock(&g_motion_mutex);
pthread_mutex_lock(&g_depth_mutex);
g_depth_cm = 0.0f;
g_depth_history.clear();
pthread_mutex_unlock(&g_depth_mutex);
g_is_water.store(false);
g_water_confidence.store(0.0f);
g_water_turbidity.store(0.0f);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeProcessRGBAFrame(
        JNIEnv* env, jclass clazz, jobject rgbaBuffer, jint width, jint height) {
if (!rgbaBuffer || width <= 0 || height <= 0) return;
void* data = env->GetDirectBufferAddress(rgbaBuffer);
if (!data) return;
cv::Mat rgba(height, width, CV_8UC4, data);
static int64_t s_phone_last_motion_ms = 0;
if (g_motion_enabled.load()) {
int64_t t = now_ms();
if (t - s_phone_last_motion_ms >= 250) {
s_phone_last_motion_ms = t;
update_motion_level(rgba);
}
}
static int64_t s_phone_last_depth_ms = 0;
if (g_depth_enabled) {
int64_t t = now_ms();
if (t - s_phone_last_depth_ms >= 500) {
s_phone_last_depth_ms = t;
update_depth_cm(rgba);
}
}
if (g_yolo && g_recognize_enabled.load()) {
yolo_detect_start();
int64_t interval = DETECT_INTERVAL_MS;
{
pthread_mutex_lock(&g_det_mutex);
bool hasTarget = !g_last_detections.empty();
pthread_mutex_unlock(&g_det_mutex);
if (!hasTarget) interval = DETECT_INTERVAL_IDLE_MS;
}
// ★ 修改点 3：改用全局 g_phone_last_submit_ms（切换模型时会被重置）
int64_t t = now_ms();
int64_t last = g_phone_last_submit_ms.load();
if (t - last >= interval) {
g_phone_last_submit_ms.store(t);
cv::Mat rgb;
cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
yolo_submit_frame(rgb);
}
}
}
extern "C" JNIEXPORT jfloatArray JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetDetectionsDetailed(JNIEnv* env, jclass clazz) {
std::vector<Object> objs;
pthread_mutex_lock(&g_det_mutex);
objs = g_last_detections;
pthread_mutex_unlock(&g_det_mutex);

// 每个目标 6 个 float：[label, prob, x, y, w, h]
const int stride = 6;
jfloatArray arr = env->NewFloatArray((jsize)objs.size() * stride);
if (arr == nullptr || objs.empty()) return arr;

std::vector<float> flat;
flat.reserve(objs.size() * stride);
for (const auto& o : objs) {
flat.push_back((float)o.label);
flat.push_back(o.prob);
flat.push_back(o.rect.x);
flat.push_back(o.rect.y);
flat.push_back(o.rect.width);
flat.push_back(o.rect.height);
}
env->SetFloatArrayRegion(arr, 0, (jsize)flat.size(), flat.data());
return arr;
}


extern "C" JNIEXPORT jstring JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetDetections(JNIEnv* env, jclass clazz) {
std::vector<Object> objs;
pthread_mutex_lock(&g_det_mutex);
objs = g_last_detections;
pthread_mutex_unlock(&g_det_mutex);
if (objs.empty()) return env->NewStringUTF("");

struct Stat { int count; float prob_sum; float max_prob; };
std::map<int, Stat> stats;
for (const auto& obj : objs) {
auto it = stats.find(obj.label);
if (it == stats.end()) {
stats[obj.label] = {1, obj.prob, obj.prob};
} else {
it->second.count++;
it->second.prob_sum += obj.prob;
if (obj.prob > it->second.max_prob) it->second.max_prob = obj.prob;
}
}

std::vector<std::pair<int, Stat>> sorted(stats.begin(), stats.end());
std::sort(sorted.begin(), sorted.end(),
[](const std::pair<int, Stat>& a, const std::pair<int, Stat>& b) {
if (a.second.count != b.second.count)
return a.second.count > b.second.count;
float aa = a.second.prob_sum / a.second.count;
float bb = b.second.prob_sum / b.second.count;
return aa > bb;
});

std::string result;
for (size_t i = 0; i < sorted.size(); i++) {
int label = sorted[i].first;
int cnt   = sorted[i].second.count;
float avg = sorted[i].second.prob_sum / cnt;
std::string name = get_class_name(label);
if (i > 0) result += "\n";
char buf[256];
snprintf(buf, sizeof(buf), "%s x%d 平均 %.0f%%",
name.c_str(), cnt, avg * 100.0f);
result += buf;
}
return env->NewStringUTF(result.c_str());
}
extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetInputSize(JNIEnv* env, jclass clazz, jint size) {
if (size != 320 && size != 640) {
LOGE("nativeSetInputSize: invalid size=%d (only 320/640 supported)", size);
return;
}
g_input_size.store(size);
LOGI("nativeSetInputSize: %d", size);
}

extern "C" JNIEXPORT jint JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetInputSize(JNIEnv* env, jclass clazz) {
return g_input_size.load();
}