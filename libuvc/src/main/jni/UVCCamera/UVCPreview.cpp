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
//   默认 yolo26n_640：assets 中只有 fishn_640（27 类鱼）/ yolo26n_640（80 类）两套模型。
//   旧默认值 yolov26n_320 在 assets 中不存在，导致 CameraUVC 每次打开时的
//   无参 initYolo() 必然失败（日志 "model files not found"），随后
//   demo 层再用真实模型重加载一次，白白多耗约 1 秒。
// ================================================================
static const char* DEFAULT_MODEL_NAME = "yolo26n_640";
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
//   ★ 现在预览、录像叠加、拍照叠绘线程都会调用，统一由 g_draw_mutex 串行保护。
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

// ★ 去水增强（水下）：自动检测水体并去除蓝绿偏色/浑浊雾化，仅在水下生效
static std::atomic<bool>  g_water_remove_enabled(false);   // 开关（默认关）
static std::atomic<int>   g_wr_level(1);                   // 强度档位 0柔和/1标准/2强/3极致
static std::atomic<bool>  g_wr_in_water(false);            // 滞回水体判定状态
static std::atomic<float> g_wr_strength(0.0f);             // 去水强度（低通平滑后 0~1）
static std::atomic<float> g_wr_water_ratio(0.0f);          // 最近水体像素占比
static std::atomic<float> g_wr_depth01(0.0f);              // 等效水深 0~1
static std::atomic<float> g_wr_turbidity(0.0f);            // 估计浑浊度 0~1

// ================================================================
// 曲面纠正（鱼眼 / 270° 环视广角近距畸变矫正）
// ================================================================
static std::atomic<bool>  g_fisheye_enabled(false);
static std::atomic<float> g_fisheye_strength(0.35f);   // 0~1，越大越接近直线
static pthread_mutex_t g_fisheye_mutex = PTHREAD_MUTEX_INITIALIZER;
static cv::Mat g_fisheye_mapX, g_fisheye_mapY;
static int g_fisheye_mapW = 0, g_fisheye_mapH = 0;
static float g_fisheye_mapStrength = -1.0f;

// ================================================================
// 物体距离估算（针孔模型 + 类别真实尺寸表）
// ================================================================
static std::atomic<bool>  g_dist_enabled(true);
static std::atomic<float> g_hfov_deg(120.0f);          // 镜头水平视场角（度）
// 产生当前 g_last_detections 的帧尺寸，由检测线程与检测结果同步更新（g_det_mutex 保护）
static int g_det_frame_w = 640, g_det_frame_h = 480;

// ★ 绘制互斥锁：预览线程 / 录像回调线程 / 拍照 JNI 线程都会进入 draw_time、
//   draw_detections（共享 FreeType face、g_ft_last_size 与 g_glyph_cache，非线程安全）
static pthread_mutex_t g_draw_mutex = PTHREAD_MUTEX_INITIALIZER;

// ★ 录像帧叠加开关：仅 Java 侧录像中打开，避免平时回调帧白白做色彩转换
static std::atomic<bool> g_video_overlay_enabled(false);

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
// 去水增强（水下自适应，默认关闭，由画面设置开关控制）
//   目标：自动检测画面是否在水下，剥离水体造成的蓝绿偏色与浑浊雾化，
//         只保留鱼/物体本身画面，提升目视清晰度与 YOLO 识别率。
//   难点：水的色偏与浑浊随水深、水质剧烈变化 → 分层自适应解决：
//   ① 水体检测：160x120 跨步采样，蓝/绿主导 + 红通道缺失 + 蓝绿不悬殊
//      （排除草地等陆地绿色场景），滞回（进 0.40 / 出 0.24）防临界闪烁；
//   ② 等效水深 depth01：由红通道缺失度推算（红光衰减越重水越深），
//      水深模块有实测值时取两者较大；浑浊度 turb01：图像估计（暗通道雾化 +
//      亮度方差）与用户浑浊度档位先验融合；
//   ③ 处理链路（按物理成因分步）：
//      a. 暗通道先验去浑 DCP：A=暗通道最亮 0.5% 像素均值，透射率
//         t=1-ω·min(Ic/Ac) 低分辨率求解 + erode/blur 平滑，ω/t0 随浑浊度自适应；
//      b. 红通道增益补偿（随水深/浑浊自适应，上限 2.7 防噪声爆炸）+ G/B 轻微互衡；
//      c. 低分辨率 CLAHE 亮度比值图局部对比（保色相），去雾感、提暗部细节；
//      d. 全分辨率单趟 parallel_for_ 合成，结果与原图按平滑强度混合。
//   性能：水面以上仅采样统计即早退（~0.1ms）；水下低分辨率求映射 +
//         全分辨率单趟合成，thread_local 复用缓冲避免每帧分配。
// ================================================================
static inline float wr_clamp(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static void applyWaterRemoval(cv::Mat& rgba) {
    if (rgba.empty() || rgba.type() != CV_8UC4) return;
    const int W = rgba.cols, H = rgba.rows;
    if (W < 64 || H < 48) return;

    // ---- ① 低分辨率跨步采样（160x120）：水体统计 + 缩略图 ----
    const int LW = 160, LH = 120;
    static thread_local cv::Mat smallRgb, grayLow;
    smallRgb.create(LH, LW, CV_8UC3);
    grayLow.create(LH, LW, CV_8UC1);
    const int stepX = std::max(1, W / LW);
    const int stepY = std::max(1, H / LH);
    const int total = LH * LW;

    uint32_t darkHist[256] = {0};
    long long sumR = 0, sumMaxGB = 0, sumLum = 0, sumLum2 = 0, darkSum = 0;
    int waterPx = 0;
    for (int y = 0; y < LH; ++y) {
        const uint8_t* row = rgba.ptr<uint8_t>(std::min(H - 1, y * stepY));
        uint8_t* dst = smallRgb.ptr<uint8_t>(y);
        uint8_t* gdst = grayLow.ptr<uint8_t>(y);
        for (int x = 0; x < LW; ++x) {
            const uint8_t* p = row + (size_t)std::min(W - 1, x * stepX) * 4;
            const int pr = p[0], pg = p[1], pb = p[2];
            dst[x * 3 + 0] = p[0];
            dst[x * 3 + 1] = p[1];
            dst[x * 3 + 2] = p[2];
            const int luma = (pr * 299 + pg * 587 + pb * 114) / 1000;
            gdst[x] = (uint8_t)luma;
            const int mx = pg > pb ? pg : pb;
            const int mn = pg < pb ? pg : pb;
            const int dark = pr < mn ? pr : mn;
            darkHist[dark]++;
            darkSum += dark;
            sumR += pr;
            sumMaxGB += mx;
            sumLum += luma;
            sumLum2 += (long long)luma * luma;
            // 水体像素：蓝/绿显著高于红（水下红光被吸收）且蓝绿不悬殊（排除草地型）
            if (luma >= 16 && luma <= 228 && mx >= 32
                && (mx - pr) >= std::max(12, mx * 14 / 100)
                && pr * 100 <= mx * 80
                && pb * 100 >= pg * 62) {
                waterPx++;
            }
        }
    }
    const float waterRatio = (float)waterPx / (float)total;

    // ---- 滞回水体判定 + 强度低通（进快出慢，避免临界闪烁）----
    bool inWater = g_wr_in_water.load();
    if (!inWater && waterRatio >= 0.40f) inWater = true;
    else if (inWater && waterRatio < 0.24f) inWater = false;
    g_wr_in_water.store(inWater);

    // ★ 强度档位参数表（弱/标准/强/极致）：标准档数值与无档位版完全一致
    static const float kLvStrengthScale[4] = {0.72f, 1.00f, 1.32f, 1.70f};  // 混合强度系数
    static const float kLvGainBase[4]      = {0.22f, 0.30f, 0.40f, 0.50f};  // 红增益基础项
    static const float kLvGainDepth[4]     = {0.70f, 0.95f, 1.25f, 1.55f};  // 红增益水深项
    static const float kLvGainCap[4]       = {2.00f, 2.70f, 3.50f, 4.40f};  // 红增益上限
    static const float kLvOmegaAdd[4]      = {-0.10f, 0.0f, 0.10f, 0.20f};  // 去雾力度增量
    static const float kLvClipAdd[4]       = {-0.5f, 0.0f, 0.8f, 1.6f};     // CLAHE 对比增量
    int wrLevel = g_wr_level.load();
    if (wrLevel < 0) wrLevel = 0;
    if (wrLevel > 3) wrLevel = 3;

    const float baseTarget = inWater ? wr_clamp((waterRatio - 0.18f) / 0.40f, 0.30f, 1.0f) : 0.0f;
    const float target = wr_clamp(baseTarget * kLvStrengthScale[wrLevel], 0.0f, 1.0f);
    const float prevS = g_wr_strength.load();
    const float strength = prevS + (target - prevS) * (target > prevS ? 0.55f : 0.15f);
    if (strength < 0.02f) {
        // 非水体（陆地/出水）：复位后直接返回，零额外处理开销
        if (prevS != 0.0f) g_wr_strength.store(0.0f);
        return;
    }
    g_wr_strength.store(strength);

    // ---- ② 水深 / 浑浊度自适应 ----
    const float meanLum = (float)sumLum / total;
    float lumVar = (float)((double)sumLum2 / total - (double)meanLum * meanLum);
    if (!(lumVar > 0.0f)) lumVar = 0.0f;
    const float lumStd = std::sqrt(lumVar);
    const float meanMaxGB = (float)sumMaxGB / total;
    const float meanR = (float)sumR / total;
    float depth01 = wr_clamp((meanMaxGB - meanR) / std::max(meanMaxGB, 24.0f), 0.0f, 1.0f);
    if (g_depth_enabled) {
        pthread_mutex_lock(&g_depth_mutex);
        const float dcm = g_depth_cm;
        pthread_mutex_unlock(&g_depth_mutex);
        const float dcm01 = wr_clamp(dcm / 400.0f, 0.0f, 1.0f);
        if (dcm01 > depth01) depth01 = dcm01;
    }
    const float veil = wr_clamp(((float)darkSum / total) / 96.0f, 0.0f, 1.0f);
    const float turbStd = wr_clamp(1.0f - lumStd / 55.0f, 0.0f, 1.0f);
    const float turbImg = 0.55f * veil + 0.45f * turbStd;
    int userTurb = g_depth_turbidity.load();
    if (userTurb < 0) userTurb = 0;
    if (userTurb > 2) userTurb = 2;
    const float turb01 = wr_clamp(0.74f * turbImg + 0.26f * (userTurb * 0.5f), 0.0f, 1.0f);
    g_wr_water_ratio.store(waterRatio);
    g_wr_depth01.store(depth01);
    g_wr_turbidity.store(turb01);

    // ---- ③ 暗通道先验去浑：背景光 A + 低分辨率透射率图 ----
    const int topCount = std::max(1, total / 200);   // 最亮 0.5%
    int acc = 0, darkThresh = 255;
    for (int v = 255; v >= 0; --v) {
        acc += (int)darkHist[v];
        if (acc >= topCount) { darkThresh = v; break; }
    }
    long long aR = 0, aG = 0, aB = 0;
    int aN = 0;
    for (int y = 0; y < LH; ++y) {
        const uint8_t* s = smallRgb.ptr<uint8_t>(y);
        for (int x = 0; x < LW; ++x) {
            const int r = s[x * 3], g = s[x * 3 + 1], b = s[x * 3 + 2];
            int d = r < g ? r : g;
            d = d < b ? d : b;
            if (d >= darkThresh) { aR += r; aG += g; aB += b; aN++; }
        }
    }
    if (aN <= 0) aN = 1;
    // A 各通道设下限 24：水下背景光红分量极低，防恢复公式除零放大
    const float Ar = std::max(24.0f, (float)aR / aN);
    const float Ag = std::max(24.0f, (float)aG / aN);
    const float Ab = std::max(24.0f, (float)aB / aN);
    const float omega = wr_clamp(0.52f + 0.33f * turb01 + kLvOmegaAdd[wrLevel], 0.42f, 0.92f);  // 清澈~浑浊 + 档位增量
    const float t0 = wr_clamp(0.36f - 0.15f * turb01, 0.20f, 0.36f);   // 透射率下限随浑浊降低

    static thread_local cv::Mat tLow, lumLow, claheOut;
    tLow.create(LH, LW, CV_32FC1);
    const float invAr = 1.0f / Ar, invAg = 1.0f / Ag, invAb = 1.0f / Ab;
    for (int y = 0; y < LH; ++y) {
        const uint8_t* s = smallRgb.ptr<uint8_t>(y);
        float* td = tLow.ptr<float>(y);
        for (int x = 0; x < LW; ++x) {
            const float rr = s[x * 3 + 0] * invAr;
            const float gg = s[x * 3 + 1] * invAg;
            const float bb = s[x * 3 + 2] * invAb;
            float mn = rr < gg ? rr : gg;
            if (bb < mn) mn = bb;
            mn = wr_clamp(mn, 0.0f, 1.0f);
            td[x] = 1.0f - omega * mn;
        }
    }
    static thread_local cv::Mat kernel3;
    if (kernel3.empty()) kernel3 = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(3, 3));
    cv::erode(tLow, tLow, kernel3);   // 3x3 min filter（雾最浓处取透射率，抑制光晕）
    cv::blur(tLow, tLow, cv::Size(9, 9), cv::Point(-1, -1), cv::BORDER_REPLICATE);

    // ---- ④ 低分辨率 CLAHE 亮度比值图（局部对比 / 去雾感 / 提暗部细节）----
    static thread_local cv::Ptr<cv::CLAHE> clahe;
    static thread_local double claheLastClip = -1.0;
    if (clahe.empty()) clahe = cv::createCLAHE(2.0, cv::Size(8, 8));
    const double clipLimit = std::max(1.2, 2.0 + 2.0 * (double)turb01 + (double)kLvClipAdd[wrLevel]);
    if (std::fabs(clipLimit - claheLastClip) > 0.05) {
        clahe->setClipLimit(clipLimit);
        claheLastClip = clipLimit;
    }
    clahe->apply(grayLow, claheOut);
    lumLow.create(LH, LW, CV_32FC1);
    const float contrastAmt = 0.55f + 0.45f * turb01;
    for (int y = 0; y < LH; ++y) {
        const uint8_t* g = grayLow.ptr<uint8_t>(y);
        const uint8_t* c = claheOut.ptr<uint8_t>(y);
        float* ld = lumLow.ptr<float>(y);
        for (int x = 0; x < LW; ++x) {
            float ratio = ((float)c[x] + 12.0f) / ((float)g[x] + 12.0f);
            ratio = 1.0f + (ratio - 1.0f) * contrastAmt;
            ld[x] = wr_clamp(ratio, 0.72f, 1.55f);
        }
    }
    cv::blur(lumLow, lumLow, cv::Size(3, 3), cv::Point(-1, -1), cv::BORDER_REPLICATE);

    // ---- ⑤ 全分辨率单趟合成：DCP 恢复 → 红增益补偿 → CLAHE 比值 → 强度混合 ----
    // 映射场低分辨率上采样：超大分辨率（拍照原图）用半尺寸映射，省内存与耗时
    const bool halfMap = ((W & 1) == 0) && ((H & 1) == 0) && (W * H > 1200000);
    const int mw = halfMap ? (W / 2) : W;
    const int mh = halfMap ? (H / 2) : H;
    static thread_local cv::Mat tFull, lumFull;
    cv::resize(tLow, tFull, cv::Size(mw, mh), 0, 0, cv::INTER_LINEAR);
    cv::resize(lumLow, lumFull, cv::Size(mw, mh), 0, 0, cv::INTER_LINEAR);

    // 红通道增益：随水深/浑浊/档位自适应（上限 弱2.0 → 极致4.4），G/B 轻微互衡去剩留青蓝偏
    const float gainR = std::min(kLvGainCap[wrLevel],
                                 1.0f + (kLvGainBase[wrLevel] + kLvGainDepth[wrLevel] * depth01
                                         + 0.35f * turb01) * strength);
    const float gainG = 1.0f - 0.05f * strength;
    const float gainB = 1.0f - 0.10f * strength;
    const float s = strength;
    const int mapShift = halfMap ? 1 : 0;
    uint8_t* dp0 = rgba.ptr<uint8_t>(0);
    // ★ 映射数据基址/行步长提前提取为普通局部变量：TBB 工作线程内的 thread_local
    //   实例从未构造（step.p 为 NULL），lambda 内不得直接访问 tFull/lumFull，否则崩溃
    const float* tMapBase = tFull.ptr<float>(0);
    const float* lMapBase = lumFull.ptr<float>(0);
    const size_t tMapStride = tFull.step[0] / sizeof(float);
    const size_t lMapStride = lumFull.step[0] / sizeof(float);
    cv::parallel_for_(cv::Range(0, H), [&](const cv::Range& r) {
        for (int y = r.start; y < r.end; ++y) {
            uint8_t* d = dp0 + (size_t)y * W * 4;
            const float* tp = tMapBase + (size_t)(y >> mapShift) * tMapStride;
            const float* lp = lMapBase + (size_t)(y >> mapShift) * lMapStride;
            for (int x = 0; x < W; ++x, d += 4) {
                float t = tp[x >> mapShift];
                if (t < t0) t = t0;
                const float invT = 1.0f / t;
                const float o0 = d[0], o1 = d[1], o2 = d[2];
                float j0 = ((o0 - Ar) * invT + Ar) * gainR;
                float j1 = ((o1 - Ag) * invT + Ag) * gainG;
                float j2 = ((o2 - Ab) * invT + Ab) * gainB;
                const float lg = lp[x >> mapShift];
                j0 *= lg; j1 *= lg; j2 *= lg;
                j0 = o0 + (wr_clamp(j0, 0.0f, 255.0f) - o0) * s;
                j1 = o1 + (wr_clamp(j1, 0.0f, 255.0f) - o1) * s;
                j2 = o2 + (wr_clamp(j2, 0.0f, 255.0f) - o2) * s;
                int i0 = (int)(j0 + 0.5f); i0 = i0 < 0 ? 0 : (i0 > 255 ? 255 : i0);
                int i1 = (int)(j1 + 0.5f); i1 = i1 < 0 ? 0 : (i1 > 255 ? 255 : i1);
                int i2 = (int)(j2 + 0.5f); i2 = i2 < 0 ? 0 : (i2 > 255 ? 255 : i2);
                d[0] = (uint8_t)i0;
                d[1] = (uint8_t)i1;
                d[2] = (uint8_t)i2;
            }
        }
    }, 64);

    // 入水/离水切换日志（仅状态变化时输出，避免刷屏）
    static std::atomic<int> s_lastLogInWater(-1);
    const int iw = inWater ? 1 : 0;
    if (s_lastLogInWater.exchange(iw) != iw) {
        LOGI("[waterRemove] %s: ratio=%.2f depth=%.2f turb=%.2f strength=%.2f",
             inWater ? "IN-WATER" : "OUT-WATER", waterRatio, depth01, turb01, strength);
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
            // ★ 记录检测坐标系帧尺寸：距离估算要用原始帧宽计算焦距像素
            g_det_frame_w = frame.cols;
            g_det_frame_h = frame.rows;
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
// 曲面纠正：径向畸变矫正 remap（向内采样，无黑边）
//   鱼眼/270° 环视镜头近距边缘弯曲，用径向映射把外围内容拉直：
//   k = -0.45 * strength，采样点内缩 (1 + k*r_n^2)，r_n 为到画面中心的归一化半径。
//   映射表按 (W,H,强度) 缓存，重建在锁内、remap 在锁外执行。
// ================================================================
static void ensure_fisheye_map_locked(int W, int H, float strength) {
    float q = std::round(strength * 20.0f) / 20.0f;   // 强度量化到 0.05 步长，减少重建
    if (g_fisheye_mapW == W && g_fisheye_mapH == H &&
        std::fabs(g_fisheye_mapStrength - q) < 0.001f &&
        !g_fisheye_mapX.empty()) {
        return;
    }
    g_fisheye_mapX.create(H, W, CV_32FC1);
    g_fisheye_mapY.create(H, W, CV_32FC1);
    const float cx = (W - 1) * 0.5f, cy = (H - 1) * 0.5f;
    const float maxR = std::sqrt(cx * cx + cy * cy);
    const float k = -0.45f * q;
    float* mx = g_fisheye_mapX.ptr<float>(0);
    float* my = g_fisheye_mapY.ptr<float>(0);
    for (int y = 0; y < H; y++) {
        float dy = (float)y - cy;
        for (int x = 0; x < W; x++) {
            float dx = (float)x - cx;
            float rn2 = (dx * dx + dy * dy) / (maxR * maxR);
            float s = 1.0f + k * rn2;
            float sx = cx + dx * s;
            float sy = cy + dy * s;
            if (sx < 0) sx = 0; else if (sx > W - 1) sx = W - 1;
            if (sy < 0) sy = 0; else if (sy > H - 1) sy = H - 1;
            mx[y * W + x] = sx;
            my[y * W + x] = sy;
        }
    }
    g_fisheye_mapW = W; g_fisheye_mapH = H; g_fisheye_mapStrength = q;
}

static bool prepare_fisheye_maps(int W, int H, cv::Mat& mapX, cv::Mat& mapY) {
    if (!g_fisheye_enabled.load()) return false;
    if (W < 32 || H < 16) return false;
    float strength = g_fisheye_strength.load();
    if (strength < 0.01f) return false;
    pthread_mutex_lock(&g_fisheye_mutex);
    ensure_fisheye_map_locked(W, H, strength);
    mapX = g_fisheye_mapX;    // 浅拷贝：引用计数保证旧表在本帧 remap 期间存活
    mapY = g_fisheye_mapY;
    pthread_mutex_unlock(&g_fisheye_mutex);
    return true;
}

static void apply_fisheye_rgba(cv::Mat& rgba) {
    int W = rgba.cols, H = rgba.rows;
    cv::Mat mapX, mapY;
    if (!prepare_fisheye_maps(W, H, mapX, mapY)) return;
    static thread_local cv::Mat tmp;
    cv::remap(rgba, tmp, mapX, mapY, cv::INTER_LINEAR, cv::BORDER_REPLICATE);
    tmp.copyTo(rgba);
}

static void apply_fisheye_yuyv(uvc_frame_t *frame) {
    int W = frame->width, H = frame->height;
    cv::Mat mapX, mapY;
    if (!prepare_fisheye_maps(W, H, mapX, mapY)) return;
    static thread_local cv::Mat tmp;
    cv::Mat yuyv(H, W, CV_8UC2, frame->data);
    cv::remap(yuyv, tmp, mapX, mapY, cv::INTER_LINEAR, cv::BORDER_REPLICATE);
    memcpy(frame->data, tmp.data, (size_t) W * H * 2);
}

// ================================================================
// 物体距离估算：针孔模型 dist = f_px * realSize / size_px
//   焦距像素 f_px = (frameW / 2) / tan(hfov / 2)；变焦等效增大焦距，乘 zoom 补偿。
//   各类别按真实最大尺寸表匹配（中文类名），未命中用 30cm 兜底。
// ================================================================
struct KnownRealSize { const char* name; float cm; };
static const KnownRealSize kKnownRealSizes[] = {
    // ---- 鱼类模型 fishn_640（27 类，以成鱼常见体长为准）----
    {"鲫鱼", 22}, {"草鱼", 50}, {"鲢鱼", 45}, {"鳙鱼", 50}, {"青鱼", 65},
    {"鲶鱼", 40}, {"黑鱼", 45}, {"黄颡鱼", 15}, {"罗非鱼", 25}, {"中华倒刺鲃", 30},
    {"四川华鳊", 20}, {"宽鳍鱲", 12}, {"岩原鲤", 35}, {"江团", 40}, {"沙塘鳢", 12},
    {"溪石斑", 15}, {"白甲鱼", 25}, {"翘嘴", 35}, {"马口鱼", 15}, {"泥鳅", 15},
    {"白条", 15}, {"虾虎鱼", 8}, {"食蚊鱼", 4}, {"鳑鲏", 8}, {"麦穗鱼", 10},
    {"鲤鱼", 40}, {"鱼", 25},
    // ---- COCO 80 中文 ----
    {"人", 170}, {"自行车", 170}, {"汽车", 450}, {"摩托车", 200}, {"飞机", 3500},
    {"公交车", 1100}, {"火车", 2000}, {"卡车", 800}, {"船", 600}, {"红绿灯", 30},
    {"消防栓", 60}, {"停止标志", 60}, {"停车计时器", 150}, {"长椅", 150}, {"鸟", 25},
    {"猫", 45}, {"狗", 70}, {"马", 200}, {"羊", 110}, {"牛", 200},
    {"大象", 400}, {"熊", 180}, {"斑马", 220}, {"长颈鹿", 400}, {"背包", 45},
    {"雨伞", 100}, {"手提包", 35}, {"领带", 140}, {"行李箱", 70}, {"飞盘", 27},
    {"滑雪板", 160}, {"单板滑雪", 150}, {"运动球", 24}, {"风筝", 100}, {"棒球棒", 85},
    {"棒球手套", 30}, {"滑板", 80}, {"冲浪板", 200}, {"网球拍", 68}, {"瓶子", 24},
    {"酒杯", 20}, {"杯子", 10}, {"叉子", 20}, {"刀", 25}, {"勺子", 20},
    {"碗", 15}, {"香蕉", 18}, {"苹果", 8}, {"三明治", 15}, {"橙子", 8},
    {"西兰花", 18}, {"胡萝卜", 22}, {"热狗", 18}, {"披萨", 35}, {"甜甜圈", 12},
    {"蛋糕", 25}, {"椅子", 90}, {"沙发", 200}, {"盆栽", 80}, {"床", 200},
    {"餐桌", 150}, {"马桶", 70}, {"电视", 110}, {"笔记本电脑", 35}, {"鼠标", 12},
    {"遥控器", 18}, {"键盘", 45}, {"手机", 16}, {"微波炉", 50}, {"烤箱", 60},
    {"烤面包机", 28}, {"水槽", 80}, {"冰箱", 180}, {"书", 24}, {"时钟", 30},
    {"花瓶", 30}, {"剪刀", 18}, {"泰迪熊", 40}, {"吹风机", 22}, {"牙刷", 19},
};

static float get_real_size_cm(int label) {
    std::string name = get_class_name(label);
    for (const auto& ks : kKnownRealSizes) {
        if (name == ks.name) return ks.cm;
    }
    return 30.0f;
}

static int estimate_dist_cm(const Object& obj, int frameW) {
    if (!g_dist_enabled.load()) return 0;
    if (frameW <= 0) return 0;
    float sizePx = std::max(obj.rect.width, obj.rect.height);
    if (sizePx < 8.0f) return 0;   // 过小的框距离估计不可靠
    float hfov = g_hfov_deg.load();
    if (hfov < 30.0f) hfov = 30.0f;
    if (hfov > 175.0f) hfov = 175.0f;
    const float kDeg2Rad = 3.14159265f / 180.0f;
    float f_px = (frameW * 0.5f) / std::tan(hfov * 0.5f * kDeg2Rad);
    float zoom = g_zoom_scale.load();
    if (zoom < 1.0f) zoom = 1.0f;
    float realCm = get_real_size_cm(obj.label);
    float dist = f_px * zoom * realCm / sizePx;
    if (dist < 3.0f) dist = 3.0f;
    if (dist > 2000.0f) dist = 2000.0f;
    return (int)(dist + 0.5f);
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
    pthread_mutex_lock(&g_draw_mutex);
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
    if (s_last_line.empty()) { pthread_mutex_unlock(&g_draw_mutex); return; }
    int boxRight = rgba.cols - margin / 2;
    int boxLeft = boxRight - s_last_boxW;
    int boxTop = margin;
    if (g_ft_face) {
        int baselineY = boxTop + padY + (int)(32 * 0.82f);
        putTextCN(rgba, s_last_line, cv::Point(boxLeft + padX, baselineY),
                  32, cv::Scalar(0, 255, 0, 255));
    }
    pthread_mutex_unlock(&g_draw_mutex);
}

static void draw_detections(cv::Mat& rgba) {
    std::vector<Object> objs;
    int frameW = 640;
    pthread_mutex_lock(&g_det_mutex);
    objs = g_last_detections;
    frameW = g_det_frame_w;
    pthread_mutex_unlock(&g_det_mutex);
    if (objs.empty()) return;
    pthread_mutex_lock(&g_draw_mutex);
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
        int distCm = estimate_dist_cm(obj, frameW);
        char text[256];
        if (distCm > 0) {
            snprintf(text, sizeof(text), "%s %.1f%% %dcm", name.c_str(), obj.prob * 100, distCm);
        } else {
            snprintf(text, sizeof(text), "%s %.1f%%", name.c_str(), obj.prob * 100);
        }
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
    pthread_mutex_unlock(&g_draw_mutex);
}

// ================================================================
// 成片叠绘：时间 + 识别框(含距离)，供录像 YUYV / 拍照 NV21 两条通路复用
// ================================================================
static void draw_record_overlay_rgba(cv::Mat& rgba) {
    draw_time(rgba);
    if (g_recognize_enabled.load() && g_draw_boxes.load()) {
        draw_detections(rgba);
    }
}

static void apply_overlay_yuyv(uvc_frame_t *frame) {
    // ★ 仅录像叠加开启时进入（时长录像帧才需要色彩转换）；
    //   平时回调帧零开销（去水增强也仅在录像成片路径于此处生效）
    if (!g_video_overlay_enabled.load()) return;
    if (!frame || !frame->data) return;
    int W = frame->width, H = frame->height;
    if (W < 32 || H < 16) return;
    static thread_local cv::Mat overlayRgba;
    static thread_local cv::Mat overlayOut;
    cv::Mat yuyv(H, W, CV_8UC2, frame->data);
    cv::cvtColor(yuyv, overlayRgba, cv::COLOR_YUV2RGBA_YUY2);
    // ★ 去水增强先于成片叠绘：时间/识别框不被染色，录像成片与预览效果一致
    if (g_water_remove_enabled.load()) applyWaterRemoval(overlayRgba);
    draw_record_overlay_rgba(overlayRgba);
    cv::cvtColor(overlayRgba, overlayOut, cv::COLOR_RGBA2YUV_YUY2);
    memcpy(frame->data, overlayOut.data, (size_t) W * H * 2);
}

// ★ RGBA → NV21(YUV420sp，VU 交错)：OpenCV 无 RGBA2YUV_NV21 转换码，
//   先转 YV12(Y+V+U 三平面)再把 V/U 平面交错成 NV21
static void rgba_to_nv21(const cv::Mat& rgba, cv::Mat& nv21Out) {
    if (rgba.empty() || rgba.type() != CV_8UC4) return;
    int W = rgba.cols, H = rgba.rows;
    if ((W & 1) || (H & 1)) return;
    static thread_local cv::Mat yv12;
    cv::cvtColor(rgba, yv12, cv::COLOR_RGBA2YUV_YV12);
    const size_t ySize = (size_t) W * H;
    const size_t uvSize = ySize / 4;
    nv21Out.create(H * 3 / 2, W, CV_8UC1);
    uint8_t *dst = nv21Out.data;
    memcpy(dst, yv12.data, ySize);
    const uint8_t *vPlane = yv12.data + ySize;
    const uint8_t *uPlane = vPlane + uvSize;
    uint8_t *vuDst = dst + ySize;
    for (size_t i = 0; i < uvSize; ++i) {
        vuDst[i * 2] = vPlane[i];
        vuDst[i * 2 + 1] = uPlane[i];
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
        // ★ 每次新预览会话重置变焦为 1.0，防止全局静态 g_zoom_scale 残留上一次
        //   会话的倍率导致刚出画面被中心裁剪（看起来被拉近）。
        //   Java 侧 handleCameraOpened 会随后显式 applyZoom 恢复用户保存的倍率。
        float prevZoom = g_zoom_scale.exchange(1.0f);
        if (std::fabs(prevZoom - 1.0f) > 0.001f) {
            LOGI("startPreview: reset zoom %.3f -> 1.000", prevZoom);
        }
        // ★ 同步重置曲面纠正开关：g_fisheye_enabled 是进程级全局静态量，上一次预览
        //   会话若开着曲面纠正（k<0 向内采样 remap，画面会被放大），新会话在 Java 侧
        //   applyPictureSettings 下发前的前几帧仍会按旧状态处理，表现为“关闭了曲面
        //   纠正，开始画面还是近焦（放大）”。这里每次新会话从关闭开始，
        //   Java 侧 handleCameraOpened 会随后按用户保存的设置重新下发。
        bool prevFisheye = g_fisheye_enabled.exchange(false);
        if (prevFisheye) {
            LOGI("startPreview: reset fisheye enabled -> 0");
        }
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
    // ★ 曲面纠正先于变焦/识别应用，保证预览、检测框、成片叠绘共用同一坐标系
    apply_fisheye_rgba(rgba);
    bool noDetect = !g_recognize_enabled.load()
                    && !g_motion_enabled.load() && !g_depth_enabled
                    && g_zoom_scale.load() < 1.001f && !g_enhance_enabled.load()
                    && !g_water_remove_enabled.load();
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
        static int s_motion_tick = 0;
        if ((++s_motion_tick & 1) == 0) update_motion_level(rgba);
        static int64_t s_last_depth_ms = 0;
        int64_t t_depth = now_ms();
        // ★ 250ms 采样节奏对齐鸿蒙 yuv_pipeline：入水确认/触底判定的帧数阈值才有意义
        if (t_depth - s_last_depth_ms >= 250) {
            s_last_depth_ms = t_depth;
            update_depth_cm(rgba);
        }
        // ★ 去水增强放在运动/水深之后、YOLO 提交之前：
        //   水深模块需基于原始色偏图像判定入水（红→蓝判据），不能被红通道恢复干扰；
        //   去水后再画时间文字，避免文字被红通道增益染色
        if (g_water_remove_enabled.load()) applyWaterRemoval(rgba);
        draw_time(rgba);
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
    if (!frame || !frame->data) return;
    // ★ 曲面纠正先于变焦执行，与预览管线 copyToSurface 的顺序保持一致
    apply_fisheye_yuyv(frame);
    float zoom = g_zoom_scale.load();
    if (zoom <= 1.001f) return;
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
        // ★ 录像中叠加时间/识别框(含距离)：成片与预览所见一致
        apply_overlay_yuyv(frame);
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
//   与当前模型（默认 yolo26n_640 共 80 类）完全不符。这里按当前模型名即时从 assets 读取。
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
float prev = g_zoom_scale.exchange(scale);
if (std::fabs(prev - scale) > 0.01f) {
LOGI("nativeSetZoomScale: %.3f -> %.3f", prev, scale);
}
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
Java_com_ayf_uvc_UVCCamera_nativeSetWaterRemoveEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
bool v = enabled == JNI_TRUE;
bool prev = g_water_remove_enabled.exchange(v);
if (prev != v) {
LOGI("nativeSetWaterRemoveEnabled: %d -> %d", prev ? 1 : 0, v ? 1 : 0);
}
// ★ 关闭时复位去水状态（滞回/强度/统计），下次开启重新检测水体
if (!v) {
g_wr_in_water.store(false);
g_wr_strength.store(0.0f);
g_wr_water_ratio.store(0.0f);
g_wr_depth01.store(0.0f);
g_wr_turbidity.store(0.0f);
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ayf_uvc_UVCCamera_nativeIsWaterRemoveEnabled(JNIEnv* env, jclass clazz) {
return g_water_remove_enabled.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetWaterRemoveLevel(JNIEnv* env, jclass clazz, jint level) {
if (level < 0) level = 0;
if (level > 3) level = 3;
int prev = g_wr_level.exchange(level);
if (prev != level) LOGI("nativeSetWaterRemoveLevel: %d -> %d", prev, level);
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

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetFisheyeEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
bool v = enabled == JNI_TRUE;
bool prev = g_fisheye_enabled.exchange(v);
if (prev != v) {
LOGI("nativeSetFisheyeEnabled: %d -> %d", prev ? 1 : 0, v ? 1 : 0);
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ayf_uvc_UVCCamera_nativeIsFisheyeEnabled(JNIEnv* env, jclass clazz) {
return g_fisheye_enabled.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetFisheyeStrength(JNIEnv* env, jclass clazz, jfloat strength) {
if (strength < 0.0f) strength = 0.0f;
if (strength > 1.0f) strength = 1.0f;
float prev = g_fisheye_strength.exchange(strength);
if (std::fabs(prev - strength) > 0.005f) {
LOGI("nativeSetFisheyeStrength: %.2f -> %.2f", prev, strength);
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetDistanceEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
g_dist_enabled.store(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ayf_uvc_UVCCamera_nativeIsDistanceEnabled(JNIEnv* env, jclass clazz) {
return g_dist_enabled.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetCameraFov(JNIEnv* env, jclass clazz, jfloat fovDeg) {
if (fovDeg < 30.0f) fovDeg = 30.0f;
if (fovDeg > 175.0f) fovDeg = 175.0f;
g_hfov_deg.store(fovDeg);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_ayf_uvc_UVCCamera_nativeGetCameraFov(JNIEnv* env, jclass clazz) {
return g_hfov_deg.load();
}

extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeSetVideoOverlayEnabled(JNIEnv* env, jclass clazz, jboolean enabled) {
g_video_overlay_enabled.store(enabled == JNI_TRUE);
}

// ★ 拍照成片叠绘：NV21 原地叠加时间 + 识别框(含距离)，供 USB 拍照在存 JPEG 前调用
extern "C" JNIEXPORT void JNICALL
Java_com_ayf_uvc_UVCCamera_nativeDrawOverlayOnNv21(JNIEnv* env, jclass clazz,
jbyteArray data, jint width, jint height) {
if (!data || width <= 0 || height <= 0) return;
if ((width & 1) != 0 || (height & 1) != 0) return;
jsize len = env->GetArrayLength(data);
if (len < width * height * 3 / 2) return;
jbyte* bytes = env->GetByteArrayElements(data, nullptr);
if (!bytes) return;
try {
cv::Mat nv21(height * 3 / 2, width, CV_8UC1, (void*)bytes);
static thread_local cv::Mat rgbaBuf;
static thread_local cv::Mat nv21Out;
cv::cvtColor(nv21, rgbaBuf, cv::COLOR_YUV2RGBA_NV21);
// ★ 去水增强先于叠绘：拍摄成片与预览效果一致，时间/识别框不被染色
if (g_water_remove_enabled.load()) applyWaterRemoval(rgbaBuf);
draw_record_overlay_rgba(rgbaBuf);
rgba_to_nv21(rgbaBuf, nv21Out);
memcpy(bytes, nv21Out.data, (size_t) width * height * 3 / 2);
} catch (...) {
LOGE("nativeDrawOverlayOnNv21 failed");
}
env->ReleaseByteArrayElements(data, bytes, 0);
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
// ★ 去水增强：水深判定之后、YOLO 提交之前（手机检测帧同样受益）
if (g_water_remove_enabled.load()) applyWaterRemoval(rgba);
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
int frameW = 640;
pthread_mutex_lock(&g_det_mutex);
objs = g_last_detections;
frameW = g_det_frame_w;
pthread_mutex_unlock(&g_det_mutex);

// 每个目标 7 个 float：[label, prob, x, y, w, h, distCm]
const int stride = 7;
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
flat.push_back((float)estimate_dist_cm(o, frameW));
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