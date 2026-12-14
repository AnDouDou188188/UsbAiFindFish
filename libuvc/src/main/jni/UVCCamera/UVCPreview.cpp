#include <stdlib.h>
#include <stdio.h>
#include <linux/time.h>
#include <unistd.h>
#include <string.h>
#include <algorithm>
#include <deque>
#include <map>
#include <unordered_map>
#include <cstdint>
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
#include <cmath>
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
//   默认 yolo26m_640：assets 中只有 fishm_640 / yolo26m_640 两套模型。
//   旧默认值 yolov26n_320 在 assets 中不存在，导致 CameraUVC 每次打开时的
//   无参 initYolo() 必然失败（日志 "model files not found"），随后
//   demo 层再用真实模型重加载一次，白白多耗约 1 秒。
// ================================================================
static const char* DEFAULT_MODEL_NAME = "yolo26m_640";
static std::string g_current_model = DEFAULT_MODEL_NAME;
static pthread_mutex_t g_model_mutex = PTHREAD_MUTEX_INITIALIZER;

// ★★★ 新增：当前模型输入尺寸（320 / 640），必须与 DEFAULT_MODEL_NAME 的后缀一致 ★★★
static std::atomic<int> g_input_size(640);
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

// ★ 字形位图缓存：同一字符+字号只光栅化一次，避免每帧重复 FreeType 渲染。
//   putTextCN/getTextSizeCN 只被预览线程调用，无需加锁。
struct CachedGlyph {
    int width = 0, height = 0;   // 位图尺寸
    int pitch = 0;               // 位图行跨距（字节）
    int left = 0, top = 0;       // 相对笔位的偏移
    int advance = 0;             // 水平步进
    std::vector<unsigned char> bitmap;
};
static std::unordered_map<uint64_t, CachedGlyph> g_glyph_cache;
static const int GLYPH_CACHE_MAX = 512;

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
// 水深（移植鸿蒙 yuv_pipeline.cpp 的"入水→触底"积分状态机）
//   1) 入水检测：降采样 160x120 统计"蓝显著高于红"的水体像素占比，
//      连续 5 帧 >=55% 确认入水（陆地暗光/蓝景晃动不会误判）；
//   2) 下沉积分：仅画面在变化（帧差 motion01>0.005）时按物理模型积分——
//      基础速度由摄像头重量/浑浊度修正，数据线随深度增长阻力增大 → 持续减速；
//   3) 触底判定：运动静止 + 亮度稳定双确认（连续 6 采样且已下沉 >=8 采样），
//      锁定深度；被拉出水面（连续离水 x4 或亮度较入水抬升 18）复位重新测量
// ================================================================
static pthread_mutex_t g_depth_mutex = PTHREAD_MUTEX_INITIALIZER;
static float g_depth_cm = 0.0f;
static float g_depth_max_cm = 500.0f;   // 旧接口兼容（积分模型固定上限 3000cm）
static bool  g_depth_enabled = false;
static std::atomic<bool>  g_is_water(false);
static std::atomic<float> g_water_confidence(0.0f);
static std::atomic<float> g_water_turbidity(0.0f);

// ★ 入水→触底积分模型参数：摄像头重量(g) + 水的浑浊度（0清澈/1微浑/2浑浊）
static std::atomic<float> g_depth_weight_g(30.0f);
static std::atomic<int>   g_depth_turbidity(1);

// 积分状态机：IDLE(未入水) → SINKING(下沉积分) → AT_BOTTOM(触底锁定)
static pthread_mutex_t g_depth_state_mutex = PTHREAD_MUTEX_INITIALIZER;
enum class DepthPhase { IDLE, SINKING, AT_BOTTOM };
static DepthPhase g_depth_phase = DepthPhase::IDLE;
static int64_t g_depth_last_ms = 0;          // 上一样本时间（下沉积分用）
static float g_depth_integrated_cm = 0.0f;   // 积分深度
static int g_depth_still_count = 0;          // 连续静止采样数（触底判定）
static int g_depth_sink_samples = 0;         // 已下沉采样数（防入水瞬间误判触底）
static int g_depth_out_water_count = 0;      // 连续离水采样数（被拉出水面复位）
static int g_depth_water_run_count = 0;      // 连续在水中采样数（入水确认）
static float g_depth_prev_brightness = -1.0f;
static std::vector<uint8_t> g_depth_prev_gray;
// ★ 入水时刻亮度基准：下沉中亮度只降不升，明显回升 = 被拉出/陆地蓝景，复位
static float g_depth_entry_brightness = -1.0f;
static int g_depth_bright_rise_count = 0;

// ================================================================
// 变焦 / 画面增强（对齐鸿蒙 PictureSheet 参数体系）
// ================================================================
static std::atomic<float> g_zoom_scale(1.0f);
static std::atomic<bool> g_enhance_enabled(false);   // 增强模式：false=关 / true=标准
static std::atomic<int>  g_pic_brightness(0);        // 亮度 -50~50
static std::atomic<int>  g_pic_contrast(0);          // 对比度 -50~50
static std::atomic<int>  g_pic_saturation(0);        // 饱和度 -50~50
static std::atomic<int>  g_pic_sharpness(0);         // 锐度 0~100
static std::atomic<bool> g_draw_boxes(true);         // 识别框显示（关闭不影响识别/录像）

static int64_t now_ms() {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

// ================================================================
// 画面增强（与鸿蒙 yuv_pipeline.cpp ApplyFrameEnhance 逐行同构）
//   ① cv::blur 3x3 盒滤波（NEON HAL 加速，BORDER_REPLICATE 防边缘黑边）
//   ② 单趟 parallel_for_ 并行合成：细锐 unsharp + 对比度 + 饱和度 + 亮度
//      全帧访存仅两遍（blur 一遍 + 合成一遍），替代多趟全帧遍历
//   ③ 定标与鸿蒙一致：a3=1843+sharp*1600/100（基础锐化 0.45 + 用户锐度），
//      对比度 cf=256*(100+contrast)/100，饱和度 sf=256*(100+saturation)/100
//   ④ 中间结果全程 int 精度，仅最后统一 clamp 一次
// ================================================================
static void enhanceImage(cv::Mat& rgba) {
    if (rgba.empty() || rgba.type() != CV_8UC4) return;
    const int bright     = g_pic_brightness.load();
    const int contrast   = g_pic_contrast.load();
    const int saturation = g_pic_saturation.load();
    const int sharp      = g_pic_sharpness.load();

    // thread_local：preview / capture 两线程各自复用，避免每帧分配
    static thread_local cv::Mat blurBuf;
    cv::blur(rgba, blurBuf, cv::Size(3, 3), cv::Point(-1, -1), cv::BORDER_REPLICATE);

    const int userSharp = sharp > 0 ? sharp * 1600 / 100 : 0;
    const int a3 = 1843 + userSharp;
    const int cf = 256 * (100 + contrast) / 100;
    const int sf = 256 * (100 + saturation) / 100;
    const bool doBcs = (bright != 0 || contrast != 0 || saturation != 0);
    const int W = rgba.cols, H = rgba.rows;
    uint8_t* dp = rgba.ptr<uint8_t>();
    const uint8_t* bp = blurBuf.ptr<uint8_t>();
    cv::parallel_for_(cv::Range(0, H), [&](const cv::Range& r) {
        for (int y = r.start; y < r.end; ++y) {
            uint8_t* d = dp + (size_t)y * W * 4;
            const uint8_t* b = bp + (size_t)y * W * 4;
            for (int x = 0; x < W; ++x, d += 4, b += 4) {
                int v0 = d[0], v1 = d[1], v2 = d[2];
                // 细锐（unsharp）：v + (v - blur) * a3 / 4096
                v0 += (((v0 - (int)b[0]) * a3) >> 12);
                v1 += (((v1 - (int)b[1]) * a3) >> 12);
                v2 += (((v2 - (int)b[2]) * a3) >> 12);
                if (doBcs) {
                    // 对比度（围绕 128 拉伸/压缩）
                    if (cf != 256) {
                        v0 = ((v0 - 128) * cf >> 8) + 128;
                        v1 = ((v1 - 128) * cf >> 8) + 128;
                        v2 = ((v2 - 128) * cf >> 8) + 128;
                    }
                    // 饱和度（向灰度混合 / 背离灰度增强）
                    if (sf != 256) {
                        const int gray = (v0 * 299 + v1 * 587 + v2 * 114) / 1000;
                        v0 = gray + ((v0 - gray) * sf >> 8);
                        v1 = gray + ((v1 - gray) * sf >> 8);
                        v2 = gray + ((v2 - gray) * sf >> 8);
                    }
                    // 亮度（最后叠加，统一 clamp）
                    v0 += bright; v1 += bright; v2 += bright;
                }
                d[0] = (uint8_t)(v0 < 0 ? 0 : (v0 > 255 ? 255 : v0));
                d[1] = (uint8_t)(v1 < 0 ? 0 : (v1 > 255 ? 255 : v1));
                d[2] = (uint8_t)(v2 < 0 ? 0 : (v2 > 255 ? 255 : v2));
            }
        }
    }, 64);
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
    // thread_local 复用中间缓冲：small/gray/lap 每帧复用，避免反复分配（lap 为 CV_64F 约 1.4MB）
    static thread_local cv::Mat small, gray, lap;
    cv::resize(rgba, small, cv::Size(480, 360), 0, 0, cv::INTER_AREA);
    cv::cvtColor(small, gray, cv::COLOR_RGBA2GRAY);
    cv::GaussianBlur(gray, gray, cv::Size(3, 3), 0);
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
// 水深（鸿蒙 yuv_pipeline.cpp 移植：入水→触底积分模型）
// ================================================================
/**
 * 帧分析：降采样 160x120，输出灰度缩略图、平均 B/G/R、水体特征像素数。
 * 水体特征 = 蓝显著高于红（水下红光被吸收蓝占优；陆地红蓝接近），
 * 并排除纯黑噪点/高亮反光，晃动镜头不会误判入水。
 */
static void analyze_frame_rgba(const cv::Mat& rgba, std::vector<uint8_t>& grayOut,
                               float& outB, float& outG, float& outR, int& outWaterPx) {
    const int targetW = 160, targetH = 120;
    grayOut.resize(targetW * targetH);
    const int stepX = std::max(1, rgba.cols / targetW);
    const int stepY = std::max(1, rgba.rows / targetH);
    long long sumB = 0, sumG = 0, sumR = 0;
    int waterPx = 0;
    const int count = targetW * targetH;
    for (int y = 0; y < targetH; ++y) {
        const uint8_t* row = rgba.ptr<uint8_t>(std::min(rgba.rows - 1, y * stepY));
        for (int x = 0; x < targetW; ++x) {
            const uint8_t* p = row + (size_t)std::min(rgba.cols - 1, x * stepX) * 4;
            const int pr = p[0], pg = p[1], pb = p[2];
            sumR += pr; sumG += pg; sumB += pb;
            if (pb > pr + 8 && pb >= 40 && pb <= 200) waterPx++;
            grayOut[y * targetW + x] = (uint8_t)((pr * 299 + pg * 587 + pb * 114) / 1000);
        }
    }
    outR = (float)sumR / count;
    outG = (float)sumG / count;
    outB = (float)sumB / count;
    outWaterPx = waterPx;
}

// ★ 复位积分状态机（开关切换/清除检测共用，调用方需持 g_depth_state_mutex）
static void reset_depth_state_locked() {
    g_depth_phase = DepthPhase::IDLE;
    g_depth_integrated_cm = 0.0f;
    g_depth_still_count = 0;
    g_depth_sink_samples = 0;
    g_depth_out_water_count = 0;
    g_depth_water_run_count = 0;
    g_depth_prev_brightness = -1.0f;
    g_depth_entry_brightness = -1.0f;
    g_depth_bright_rise_count = 0;
    g_depth_prev_gray.clear();
}

static void update_depth_cm(const cv::Mat& rgba) {
    if (!g_depth_enabled) {
        pthread_mutex_lock(&g_depth_state_mutex);
        reset_depth_state_locked();
        pthread_mutex_unlock(&g_depth_state_mutex);
        pthread_mutex_lock(&g_depth_mutex);
        g_depth_cm = 0.0f;
        pthread_mutex_unlock(&g_depth_mutex);
        g_is_water.store(false);
        g_water_confidence.store(0.0f);
        g_water_turbidity.store(0.0f);
        return;
    }

    std::vector<uint8_t> gray;
    float r, g, b;
    int waterPx = 0;
    analyze_frame_rgba(rgba, gray, b, g, r, waterPx);
    const float brightness = (r + g + b) / 3.0f;
    // ★ 水体判定 v2：采样像素"蓝显著高于红"占比过半才算水中
    const float waterRatio = (float)waterPx / (float)gray.size();
    const bool isWater = waterRatio >= 0.55f;
    g_is_water.store(isWater);
    // ★ 语义保留：confidence=水体像素占比（HUD 水深行显示水质）；
    //   turbidity=用户设置的浑浊度档位归一化 0/0.5/1
    g_water_confidence.store(waterRatio);
    g_water_turbidity.store((float)g_depth_turbidity.load() * 0.5f);

    // 帧间运动比例：下沉中画面持续流动，触底后静止
    float motion01 = 0.0f;
    pthread_mutex_lock(&g_depth_state_mutex);
    if (!g_depth_prev_gray.empty() && g_depth_prev_gray.size() == gray.size()) {
        int changed = 0;
        for (size_t i = 0; i < gray.size(); ++i) {
            if (std::abs((int)gray[i] - (int)g_depth_prev_gray[i]) > 15) changed++;
        }
        motion01 = (float)changed / (float)gray.size();
    }
    g_depth_prev_gray = gray;
    const int64_t now = now_ms();

    switch (g_depth_phase) {
        case DepthPhase::IDLE:
            g_depth_integrated_cm = 0.0f;
            g_depth_still_count = 0;
            g_depth_sink_samples = 0;
            g_depth_out_water_count = 0;
            g_depth_bright_rise_count = 0;
            if (isWater) {
                // ★ 入水确认：连续 5 次采样都呈水体特征才入水（250ms/次 ≈1.25s）
                if (++g_depth_water_run_count >= 5) {
                    g_depth_phase = DepthPhase::SINKING;
                    g_depth_last_ms = now;
                    g_depth_prev_brightness = brightness;
                    g_depth_entry_brightness = brightness;
                    g_depth_water_run_count = 0;
                    LOGI("[depth] WATER-IN confirmed: wr=%.2f br=%.1f", waterRatio, brightness);
                }
            } else {
                g_depth_water_run_count = 0;
            }
            break;
        case DepthPhase::SINKING: {
            if (!isWater) {
                // 短暂离水（跃出/反光误判）容忍，连续离水才复位
                if (++g_depth_out_water_count >= 4) {
                    LOGI("[depth] SINKING reset: out-of-water x4, cm=%.1f", g_depth_integrated_cm);
                    g_depth_phase = DepthPhase::IDLE;
                    g_depth_integrated_cm = 0.0f;
                    g_depth_out_water_count = 0;
                    g_depth_water_run_count = 0;
                }
                break;
            }
            g_depth_out_water_count = 0;
            // ★ 亮度回升复位：下沉中光衰减亮度只降不升；比入水时明显回升
            //   （连续 3 次 > 入水时 +18）说明被拉出水面或对着蓝天/蓝色景物晃动
            if (g_depth_entry_brightness >= 0.0f &&
                brightness > g_depth_entry_brightness + 18.0f) {
                if (++g_depth_bright_rise_count >= 3) {
                    LOGI("[depth] SINKING reset: brightness rise (entry=%.1f now=%.1f)",
                         g_depth_entry_brightness, brightness);
                    g_depth_phase = DepthPhase::IDLE;
                    g_depth_integrated_cm = 0.0f;
                    g_depth_bright_rise_count = 0;
                    g_depth_water_run_count = 0;
                    break;
                }
            } else {
                g_depth_bright_rise_count = 0;
            }
            g_depth_sink_samples++;
            float dt = (float)(now - g_depth_last_ms) / 1000.0f;
            g_depth_last_ms = now;
            if (dt < 0.0f) dt = 0.0f;
            if (dt > 1.0f) dt = 1.0f;
            // ★ 积分仅当画面在变化：下沉中画面持续流动；静止/悬浮不累计深度
            if (motion01 > 0.005f) {
                // 基础下沉速度：越重越快；浑浊度越大（悬浮物多、粘滞阻力大）越慢
                static const float TURB_FACTOR[3] = { 1.0f, 0.8f, 0.6f };
                const float weight = g_depth_weight_g.load();
                int turb = g_depth_turbidity.load();
                if (turb < 0) turb = 0;
                if (turb > 2) turb = 2;
                const float v0 = 55.0f * std::sqrt(std::max(1.0f, weight) / 30.0f) * TURB_FACTOR[turb];
                // 数据线一起抛入：入水线随深度增长、阻力增大 → 下沉持续减速
                const float depthM = g_depth_integrated_cm / 100.0f;
                const float v = v0 / (1.0f + 0.10f * depthM);
                g_depth_integrated_cm += v * dt;
                if (g_depth_integrated_cm > 3000.0f) g_depth_integrated_cm = 3000.0f;  // 上限 30m
            }
            // ★ 触底判定：运动基本停止 且 亮度稳定（|Δbright|<2.5）双确认，
            //   连续 6 帧且已下沉 >=8 采样，防止浑水无纹理噪声早锁
            const bool motionStill = motion01 < 0.02f;
            const bool brightStable = (g_depth_prev_brightness >= 0.0f &&
                                       std::fabs(brightness - g_depth_prev_brightness) < 2.5f);
            g_depth_prev_brightness = brightness;
            if (motionStill && brightStable) g_depth_still_count++;
            else g_depth_still_count = 0;
            if (g_depth_still_count >= 6 && g_depth_sink_samples >= 8) {
                g_depth_phase = DepthPhase::AT_BOTTOM;
                LOGI("[depth] BOTTOM locked: cm=%.1f samples=%d br=%.1f",
                     g_depth_integrated_cm, g_depth_sink_samples, brightness);
            }
            break;
        }
        case DepthPhase::AT_BOTTOM:
            // 触底锁定深度，不再积分；离开水面后复位重新测量
            if (!isWater) {
                if (++g_depth_out_water_count >= 4) {
                    LOGI("[depth] BOTTOM reset: out-of-water x4, cm=%.1f", g_depth_integrated_cm);
                    g_depth_phase = DepthPhase::IDLE;
                    g_depth_integrated_cm = 0.0f;
                    g_depth_out_water_count = 0;
                }
            } else {
                g_depth_out_water_count = 0;
            }
            break;
    }
    const float cm = g_depth_integrated_cm;
    pthread_mutex_unlock(&g_depth_state_mutex);
    pthread_mutex_lock(&g_depth_mutex);
    g_depth_cm = cm;
    pthread_mutex_unlock(&g_depth_mutex);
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

/**
 * 获取（必要时光栅化）字形缓存。key = 字符码(21bit) + 字号。
 * 仅预览线程调用，无锁安全；缓存超上限时整体清空重建，避免内存无限增长。
 */
static const CachedGlyph* get_glyph_cached(FT_ULong code, int fontHeight) {
    const uint64_t key = ((uint64_t)code << 8) | (uint64_t)(fontHeight & 0xFF);
    auto it = g_glyph_cache.find(key);
    if (it != g_glyph_cache.end()) return &it->second;
    if (FT_Load_Char(g_ft_face, code, FT_LOAD_RENDER)) return nullptr;
    FT_GlyphSlot slot = g_ft_face->glyph;
    FT_Bitmap& bmp = slot->bitmap;
    CachedGlyph g;
    g.width = (int)bmp.width;
    g.height = (int)bmp.rows;
    g.pitch = bmp.pitch;
    g.left = slot->bitmap_left;
    g.top = slot->bitmap_top;
    g.advance = slot->advance.x >> 6;
    if (bmp.buffer && bmp.rows > 0 && bmp.pitch > 0) {
        g.bitmap.assign(bmp.buffer, bmp.buffer + (size_t)bmp.pitch * bmp.rows);
    } else {
        g.width = 0;
        g.height = 0;
    }
    if ((int)g_glyph_cache.size() >= GLYPH_CACHE_MAX) g_glyph_cache.clear();
    return &g_glyph_cache.emplace(key, std::move(g)).first->second;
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
        const CachedGlyph* g = get_glyph_cached(code, fontHeight);
        if (!g) continue;
        int x0 = pen_x + g->left;
        int y0 = pen_y - g->top;
        for (int row = 0; row < g->height; row++) {
            int py = y0 + row;
            if (py < 0 || py >= img.rows) continue;
            const unsigned char* src = g->bitmap.data() + (size_t)row * g->pitch;
            for (int col = 0; col < g->width; col++) {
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
        pen_x += g->advance;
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
        const CachedGlyph* g = get_glyph_cached(code, fontHeight);
        if (g) sz.width += g->advance;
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
    } else {
        // ★ 启动取流失败时必须明确上报并幂等回收：uvc_start_streaming 内部可能已
        //   claim streaming 接口后再失败，若不再 stop 一次，下一次拔插/重连会因
        //   接口仍被占用而 uvc_open 返回 -99(EBUSY)，表现为“必须反复插拔才能用”。
        LOGE("uvc_start_streaming failed:err=%d", result);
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
        if (g_enhance_enabled.load()) enhanceImage(rgba);
        draw_time(rgba);
        static int s_motion_tick = 0;
        if ((++s_motion_tick & 1) == 0) update_motion_level(rgba);
        static int64_t s_last_depth_ms = 0;
        int64_t t_depth = now_ms();
        // ★ 250ms 采样节奏对齐鸿蒙 yuv_pipeline：入水确认/触底判定的帧数阈值才有意义
        if (t_depth - s_last_depth_ms >= 250) {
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
                // ★ thread_local 复用 RGB 中转缓冲：yolo_submit_frame 内部会 clone
                //   到待处理槽，此处无需每帧 malloc/free（640x480x3 约 0.9MB）
                static thread_local cv::Mat rgbBuf;
                cv::cvtColor(rgba, rgbBuf, cv::COLOR_RGBA2RGB);
                yolo_submit_frame(rgbBuf);
            }
            // ★ 识别框显示开关（对齐鸿蒙 drawBoxesOn）：关闭只隐藏画面框，识别/录像不受影响
            if (g_draw_boxes.load()) draw_detections(rgba);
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
            // ★ 快速路径：源行宽与目标 stride 一致时整块连续 memcpy，
            //   避免逐行拷贝的函数调用开销（大块 memcpy 内部走 SIMD 最快）
            if (src_step == dest_step && w == src_step) {
                memcpy(dest, src, (size_t)w * (size_t)h);
            } else {
                copyFrame(src, dest, w, h, src_step, dest_step);
            }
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

// ★ 对齐鸿蒙管线级变焦：录像/预览数据回调帧(YUYV)在转换前应用中心裁剪+缩放。
//   原实现变焦只作用在 copyToSurface 的预览帧上，回调帧(do_capture_callback → Java
//   onFrame(NV21) → H264 编码)仍是广角画面，导致“预览变焦了、成片没变焦”。
static void apply_zoom_yuyv(uvc_frame_t *frame) {
    float zoom = g_zoom_scale.load();
    if (zoom <= 1.001f || !frame || !frame->data) return;
    int W = frame->width, H = frame->height;
    if (W < 32 || H < 16) return;
    // YUYV 宏像素(2 字节一组)：裁剪宽与水平起点必须偶数对齐，否则 UV 错位串色
    int cropW = std::max(16, std::min(W, (int) (W / zoom))) & ~1;
    int cropH = std::max(8, std::min(H, (int) (H / zoom)));
    int x = ((W - cropW) / 2) & ~1, y = (H - cropH) / 2;
    static thread_local cv::Mat zoomYuyv;
    cv::Mat yuyv(H, W, CV_8UC2, frame->data);
    cv::resize(yuyv(cv::Rect(x, y, cropW, cropH)), zoomYuyv, cv::Size(W, H), 0, 0, cv::INTER_LINEAR);
    memcpy(frame->data, zoomYuyv.data, (size_t) W * H * 2);
}

void UVCPreview::do_capture_callback(JNIEnv *env, uvc_frame_t *frame) {
    ENTER();
    if (LIKELY(frame)) {
        // ★ 先应用变焦再转 NV21/RGBX：编码帧（录像成片）与预览画面保持一致
        apply_zoom_yuyv(frame);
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
// ★ 失败回滚类别列表：上面 load_class_names_for_model(target_model) 已把全局类别换成新模型的，
//   但 g_current_model 仍指向旧模型；不恢复会让旧检测结果按新模型类名解读（类别错乱）
std::string old_model;
pthread_mutex_lock(&g_model_mutex);
old_model = g_current_model;
pthread_mutex_unlock(&g_model_mutex);
if (!old_model.empty()) load_class_names_for_model(old_model);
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
g_glyph_cache.clear();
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
// ★ 修订「类名默认不勾选/类别显示错误」：进程刚启动、相机尚未打开时 g_class_names 还是空的，
//   旧逻辑直接返回空数组，Kotlin 侧只能回退到 4 个 COCO 兜底类（飞盘/风筝/雨伞/鸟），
//   与当前模型（默认 yolo26m_640 共 80 类）完全不符。这里按当前模型名即时从 assets 读取。
extern "C" JNIEXPORT jobjectArray JNICALL
        Java_com_ayf_uvc_UVCCamera_nativeGetClassNames(JNIEnv* env, jclass clazz) {
{
pthread_mutex_lock(&g_class_names_mutex);
bool empty = g_class_names.empty();
pthread_mutex_unlock(&g_class_names_mutex);
if (empty) {
pthread_mutex_lock(&g_model_mutex);
std::string cur = g_current_model;
pthread_mutex_unlock(&g_model_mutex);
if (cur.empty()) cur = DEFAULT_MODEL_NAME;
load_class_names_for_model(cur);
}
}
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
Java_com_ayf_uvc_UVCCamera_nativeSetPictureParams(JNIEnv* env, jclass clazz,
jint brightness, jint contrast, jint saturation, jint sharpness) {
if (brightness < -50) brightness = -50;
if (brightness > 50) brightness = 50;
if (contrast < -50) contrast = -50;
if (contrast > 50) contrast = 50;
if (saturation < -50) saturation = -50;
if (saturation > 50) saturation = 50;
if (sharpness < 0) sharpness = 0;
if (sharpness > 100) sharpness = 100;
g_pic_brightness.store(brightness);
g_pic_contrast.store(contrast);
g_pic_saturation.store(saturation);
g_pic_sharpness.store(sharpness);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetDrawBoxes(JNIEnv* env, jclass clazz, jboolean enabled) {
g_draw_boxes.store(enabled == JNI_TRUE);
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
// ★ 开关切换时复位积分状态机，重新测量（对齐鸿蒙 SetDepthEnabled）
pthread_mutex_lock(&g_depth_state_mutex);
reset_depth_state_locked();
pthread_mutex_unlock(&g_depth_state_mutex);
pthread_mutex_lock(&g_depth_mutex);
g_depth_cm = 0.0f;
pthread_mutex_unlock(&g_depth_mutex);
if (!enabled) {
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

// ★ 水深模型参数：摄像头重量(g) + 浑浊度（0清澈/1微浑/2浑浊），影响下沉积分速度
extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetDepthParams(JNIEnv* env, jclass clazz,
jfloat weightG, jint turbidity) {
if (weightG >= 1.0f && weightG <= 2000.0f) g_depth_weight_g.store(weightG);
if (turbidity >= 0 && turbidity <= 2) g_depth_turbidity.store((int)turbidity);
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
// ★ 同步复位水深积分状态机
pthread_mutex_lock(&g_depth_state_mutex);
reset_depth_state_locked();
pthread_mutex_unlock(&g_depth_state_mutex);
pthread_mutex_lock(&g_depth_mutex);
g_depth_cm = 0.0f;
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
// ★ 250ms 采样节奏对齐鸿蒙 yuv_pipeline
if (t - s_phone_last_depth_ms >= 250) {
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
// thread_local 复用 RGB 提交缓冲，避免每次提交分配整帧
static thread_local cv::Mat rgbBuf;
cv::cvtColor(rgba, rgbBuf, cv::COLOR_RGBA2RGB);
yolo_submit_frame(rgbBuf);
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