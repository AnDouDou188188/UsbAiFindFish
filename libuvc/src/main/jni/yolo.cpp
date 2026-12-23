/**
 * @author mpj
 * @date 2025/2/20 22:25
 * @version V1.3
 * @since C++11
**/

#include "yolo.h"

#include <opencv2/core/core.hpp>
#include <opencv2/imgproc/imgproc.hpp>
#include <android/log.h>
#include <android/asset_manager.h>
#include <vector>
#include <cstdio>

#include "cpu.h"

#define LOG_TAG "Yolo"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static inline float intersection_area(const Object &a, const Object &b) {
    cv::Rect_<float> inter = a.rect & b.rect;
    return inter.area();
}

static void qsort_descent_inplace(std::vector<Object> &faceobjects, int left, int right) {
    int i = left;
    int j = right;
    float p = faceobjects[(left + right) / 2].prob;
    while (i <= j) {
        while (faceobjects[i].prob > p) i++;
        while (faceobjects[j].prob < p) j--;
        if (i <= j) {
            std::swap(faceobjects[i], faceobjects[j]);
            i++; j--;
        }
    }
    if (left < j) qsort_descent_inplace(faceobjects, left, j);
    if (i < right) qsort_descent_inplace(faceobjects, i, right);
}

static void qsort_descent_inplace(std::vector<Object> &faceobjects) {
    if (faceobjects.empty()) return;
    qsort_descent_inplace(faceobjects, 0, faceobjects.size() - 1);
}

static void nms_sorted_bboxes(const std::vector<Object> &faceobjects, std::vector<int> &picked,
                              float nms_threshold, bool agnostic = false) {
    picked.clear();
    const int n = faceobjects.size();
    std::vector<float> areas(n);
    for (int i = 0; i < n; i++) areas[i] = faceobjects[i].rect.area();

    // ★ 跨类别"同目标多标签"消歧阈值：一条鱼被模型判成多个鱼种时，各框几乎完全
    //   重合（IoU 极高）；per-class NMS 互不抑制会出现"一条鱼多个框多个名字"。
    //   仅在高度重合时抑制低分框，真实鱼群不同鱼种部分重叠仍可共处。
    const float kCrossClassIou = 0.75f;

    for (int i = 0; i < n; i++) {
        const Object &a = faceobjects[i];
        int keep = 1;
        for (int j = 0; j < (int) picked.size(); j++) {
            const Object &b = faceobjects[picked[j]];
            float inter_area = intersection_area(a, b);
            float union_area = areas[i] + areas[picked[j]] - inter_area;
            float iou = inter_area / (union_area + 1e-6f);
            if (!agnostic && a.label != b.label) {
                // 不同类别：仅几乎同框（重合 > kCrossClassIou）才视为同一目标的多标签误判
                if (iou > kCrossClassIou) keep = 0;
                continue;
            }
            // 同类别：常规 IoU 抑制 + IoM 补丁（小框被大框包住时 IoU 分母是并集
            // 偏低压不掉，按交集占小框比例判包含）
            float iom = inter_area / (std::min(areas[i], areas[picked[j]]) + 1e-6f);
            if (iou > nms_threshold || iom > 0.80f) keep = 0;
        }
        if (keep) picked.push_back(i);
    }
}

static inline float clampf(float d, float min, float max) {
    const float t = d < min ? min : d;
    return t > max ? max : t;
}

// ============================================================
// 解析 YOLO 输出
//   ★ 关键修复：output.t() 后必须 .clone()，否则 row() 非连续
// ============================================================
static void parse_yolo_detections(
        float *inputs, float confidence_threshold,
        int num_channels, int num_anchors, int num_labels,
        int infer_img_width, int infer_img_height,
        std::vector<Object> &objects, bool is_v5) {

    std::vector<Object> detections;

    cv::Mat output = cv::Mat((int) num_channels, (int) num_anchors, CV_32F, inputs);
    if (!is_v5) {
        cv::Mat transposed;
        cv::transpose(output, transposed);
        output = transposed;
    }

    int classes_index = is_v5 ? 5 : 4;

    for (int i = 0; i < output.rows; i++) {
        const float *row_ptr = output.row(i).ptr<float>();
        const float *bboxes_ptr = row_ptr;
        const float *classes_ptr = row_ptr + classes_index;
        const float *max_s_ptr = std::max_element(classes_ptr, classes_ptr + num_labels);
        float score = *max_s_ptr;
        if (is_v5) score = score * (*(row_ptr + 4));

        if (score > confidence_threshold) {
            float x = *bboxes_ptr++;
            float y = *bboxes_ptr++;
            float w = *bboxes_ptr++;
            float h = *bboxes_ptr;

            float x0 = clampf((x - 0.5f * w), 0.f, (float) infer_img_width);
            float y0 = clampf((y - 0.5f * h), 0.f, (float) infer_img_height);
            float x1 = clampf((x + 0.5f * w), 0.f, (float) infer_img_width);
            float y1 = clampf((y + 0.5f * h), 0.f, (float) infer_img_height);

            cv::Rect_<float> bbox;
            bbox.x = x0;
            bbox.y = y0;
            bbox.width = x1 - x0;
            bbox.height = y1 - y0;

            Object object;
            object.label = max_s_ptr - classes_ptr;
            object.prob = score;
            object.rect = bbox;
            detections.push_back(object);
        }
    }
    objects = detections;
}


Yolo::Yolo() {
    blob_pool_allocator.set_size_compare_ratio(0.f);
    workspace_pool_allocator.set_size_compare_ratio(0.f);
}


int Yolo::load(AAssetManager *mgr, const char *modeltype, int _target_size,
               const float *_mean_vals, const float *_norm_vals, bool use_gpu) {
    if (!mgr || !modeltype) {
        LOGE("load: invalid args");
        return -1;
    }

    yolo.clear();
    blob_pool_allocator.clear();
    workspace_pool_allocator.clear();

    ncnn::set_cpu_powersave(2);
    ncnn::set_omp_num_threads(1);

    yolo.opt = ncnn::Option();

#if NCNN_VULKAN
    yolo.opt.use_vulkan_compute = use_gpu;
#endif

    yolo.opt.num_threads = ncnn::get_big_cpu_count();
    yolo.opt.blob_allocator = &blob_pool_allocator;
    yolo.opt.workspace_allocator = &workspace_pool_allocator;

    char parampath[256];
    char modelpath[256];
    snprintf(parampath, sizeof(parampath), "%s.param", modeltype);
    snprintf(modelpath, sizeof(modelpath), "%s.bin",   modeltype);

    LOGI("load: opening %s / %s", parampath, modelpath);

    int ret_param = yolo.load_param(mgr, parampath);
    if (ret_param != 0) {
        LOGE("load_param FAILED ret=%d", ret_param);
        return -1;
    }
    int ret_model = yolo.load_model(mgr, modelpath);
    if (ret_model != 0) {
        LOGE("load_model FAILED ret=%d", ret_model);
        return -2;
    }

    target_size = _target_size;
    mean_vals[0] = _mean_vals[0];
    mean_vals[1] = _mean_vals[1];
    mean_vals[2] = _mean_vals[2];
    norm_vals[0] = _norm_vals[0];
    norm_vals[1] = _norm_vals[1];
    norm_vals[2] = _norm_vals[2];

    LOGI("load: success, model=%s", modeltype);
    return 0;
}

int Yolo::detect(const cv::Mat &rgb, std::vector<Object> &objects, float prob_threshold,
                 float nms_threshold) {
    if (rgb.empty()) {
        LOGE("detect: image is empty");
        return -1;
    }
    objects.clear();

    int width = rgb.cols;
    int height = rgb.rows;

    int w = width;
    int h = height;
    float scale;
    if (w > h) {
        scale = (float) target_size / w;
        w = target_size;
        h = h * scale;
    } else {
        scale = (float) target_size / h;
        h = target_size;
        w = w * scale;
    }

    ncnn::Mat in = ncnn::Mat::from_pixels_resize(rgb.data, ncnn::Mat::PIXEL_RGB,
                                                 width, height, w, h);

    int wpad = (target_size + 31) / 32 * 32 - w;
    int hpad = (target_size + 31) / 32 * 32 - h;
    ncnn::Mat in_pad;
    ncnn::copy_make_border(in, in_pad, hpad / 2, hpad - hpad / 2, wpad / 2, wpad - wpad / 2,
                           ncnn::BORDER_CONSTANT, 114.f);
    in_pad.substract_mean_normalize(mean_vals, norm_vals);

    ncnn::Extractor ex = yolo.create_extractor();

    int in_ret = ex.input("in0", in_pad);
    if (in_ret != 0) {
        LOGE("detect: ex.input failed ret=%d", in_ret);
        return -1;
    }

    ncnn::Mat out;
    int out_ret = ex.extract("out0", out);
    if (out_ret != 0) {
        LOGE("detect: ex.extract failed ret=%d", out_ret);
        return -1;
    }
    if (out.empty() || out.dims == 0 || out.h <= 4 || out.w <= 0) {
        LOGE("detect: out empty/invalid dims=%d h=%d w=%d c=%d",
             out.dims, out.h, out.w, out.c);
        return -1;
    }

    // 打印形状（不做 convert_packing，避免部分 ncnn 版本编译报错）
    //LOGI("out0: dims=%d w=%d h=%d c=%d elempack=%d elemsize=%d",out.dims, out.w, out.h, out.c, out.elempack, (int)out.elemsize);

    bool is_v5 = false;

    int ch_dim, anchor_dim;
    if (out.h < out.w) { ch_dim = out.h; anchor_dim = out.w; }
    else               { ch_dim = out.w; anchor_dim = out.h; }

    int num_labels = ch_dim - 4;
    if (num_labels <= 0) {
        LOGE("detect: num_labels<=0 ch=%d anchor=%d", ch_dim, anchor_dim);
        return -1;
    }

    /*
    // 诊断：前 5 次打印最大类别分数
    {
        static int s_dbg = 0;
        if (s_dbg < 5) {
            s_dbg++;
            const float* data = (const float*) out.data;
            float max_score = -1.f;
            int max_cls = -1;
            int max_anchor = -1;
            int nan_count = 0;
            for (int c = 4; c < ch_dim; c++) {
                for (int a = 0; a < anchor_dim; a++) {
                    float s = data[c * anchor_dim + a];
                    if (s != s) { nan_count++; continue; }
                    if (s > max_score) { max_score = s; max_cls = c - 4; max_anchor = a; }
                }
            }
            LOGI("detect#%d: h=%d w=%d ch=%d anchor=%d labels=%d MAX=%.5f cls=%d anc=%d nan=%d",
                 s_dbg, out.h, out.w, ch_dim, anchor_dim, num_labels,
                 max_score, max_cls, max_anchor, nan_count);
        }
    }
*/
    std::vector<Object> proposals;
    parse_yolo_detections(
            (float *) out.data, prob_threshold,
            ch_dim, anchor_dim, num_labels,
            in_pad.w, in_pad.h,
            proposals, false);

    qsort_descent_inplace(proposals);

    std::vector<int> picked;
    nms_sorted_bboxes(proposals, picked, nms_threshold);

    int count = picked.size();
    if (count == 0) return 0;

    objects.resize(count);
    for (int i = 0; i < count; i++) {
        objects[i] = proposals[picked[i]];

        float x0 = (objects[i].rect.x - (wpad / 2)) / scale;
        float y0 = (objects[i].rect.y - (hpad / 2)) / scale;
        float x1 = (objects[i].rect.x + objects[i].rect.width  - (wpad / 2)) / scale;
        float y1 = (objects[i].rect.y + objects[i].rect.height - (hpad / 2)) / scale;

        x0 = std::max(std::min(x0, (float) (width  - 1)), 0.f);
        y0 = std::max(std::min(y0, (float) (height - 1)), 0.f);
        x1 = std::max(std::min(x1, (float) (width  - 1)), 0.f);
        y1 = std::max(std::min(y1, (float) (height - 1)), 0.f);

        objects[i].rect.x = x0;
        objects[i].rect.y = y0;
        objects[i].rect.width  = x1 - x0;
        objects[i].rect.height = y1 - y0;
    }

    return 0;
}

int Yolo::draw(cv::Mat &rgb, const std::vector<Object> &objects) {
    for (const auto &obj: objects) {
        const unsigned char *color = colors[obj.label % 19];
        cv::Scalar cc(color[0], color[1], color[2]);
        cv::rectangle(rgb, obj.rect, cc, 2);

        char text[256];
        sprintf(text, "%s %.1f%%", class_names[obj.label], obj.prob * 100);

        int baseLine = 0;
        cv::Size label_size = cv::getTextSize(text, cv::FONT_HERSHEY_SIMPLEX, 0.5, 1, &baseLine);

        int x = obj.rect.x;
        int y = obj.rect.y - label_size.height - baseLine;
        if (y < 0) y = 0;
        if (x + label_size.width > rgb.cols) x = rgb.cols - label_size.width;

        cv::rectangle(rgb, cv::Rect(cv::Point(x, y),
                                    cv::Size(label_size.width, label_size.height + baseLine)),
                      cc, -1);

        cv::Scalar textcc = (color[0] + color[1] + color[2] >= 381)
                            ? cv::Scalar(0, 0, 0)
                            : cv::Scalar(255, 255, 255);

        cv::putText(rgb, text, cv::Point(x, y + label_size.height),
                    cv::FONT_HERSHEY_SIMPLEX, 0.5, textcc, 1);
    }
    return 0;
}

Yolo *g_yolo = nullptr;