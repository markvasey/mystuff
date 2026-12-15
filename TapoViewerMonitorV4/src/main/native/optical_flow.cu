/*
 * optical_flow.cu  —  GPU motion & fused YOLOv8 letterbox preprocessing
 *
 * Improvements:
 * 1. Grow-only capacity allocation in calculate_motion_magnitude (eliminates
 *    per-frame cudaFree/cudaMalloc thrashing when bounding boxes jitter by 1-2 px).
 * 2. Single fused CUDA kernel (bgr_letterbox_to_chw_kernel) replacing 5 separate
 *    NPP/CUDA passes: performs aspect-preserving bilinear letterbox resize (114/255
 *    gray padding matching Ultralytics YOLOv8), BGR->RGB swap, /255 normalization,
 *    and HWC->CHW planar transposition in a single global memory pass.
 * 3. Pinned host staging buffers for true DMA H2D and D2H transfers over eGPU links.
 */

#include "optical_flow.h"
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <math.h>
#include <cuda_runtime.h>

/* NPP umbrella headers */
#include <npp.h>
#include <nppi.h>

#define CUDA_CHECK(call) \
    do { \
        cudaError_t err = (call); \
        if (err != cudaSuccess) { \
            fprintf(stderr, "[CUDA ERROR] %s failed in %s:%d - %s\n", \
                    #call, __FILE__, __LINE__, cudaGetErrorString(err)); \
        } \
    } while (0)

#define NPP_CHECK(call) \
    do { \
        NppStatus status = (call); \
        if (status != NPP_SUCCESS) { \
            fprintf(stderr, "[NPP ERROR] %s failed in %s:%d - status %d\n", \
                    #call, __FILE__, __LINE__, (int)status); \
        } \
    } while (0)

/* ========================================================================
 * Fused BGR HWC uint8 → Letterboxed 640×640 RGB CHW float32 [0,1] kernel
 *
 * One thread per output pixel (640×640 = 409,600 threads).
 * Writes R, G, B planes directly to planar CHW output with 114/255 padding.
 * ======================================================================== */
__global__ void bgr_letterbox_to_chw_kernel(
    const unsigned char* __restrict__ bgr_src,
    int src_w, int src_h,
    float* __restrict__ chw_dst,
    int dst_w, int dst_h,
    int pad_x, int pad_y,
    int new_w, int new_h,
    float inv_scale)
{
    int dx = blockIdx.x * blockDim.x + threadIdx.x;
    int dy = blockIdx.y * blockDim.y + threadIdx.y;
    if (dx >= dst_w || dy >= dst_h) return;

    int spatial = dst_w * dst_h;
    int out_idx = dy * dst_w + dx;

    int rx = dx - pad_x;
    int ry = dy - pad_y;

    float r_val, g_val, b_val;
    if (rx < 0 || rx >= new_w || ry < 0 || ry >= new_h) {
        /* Standard YOLOv8 letterbox gray pad (114 / 255.0) */
        const float pad = 114.0f / 255.0f;
        r_val = pad;
        g_val = pad;
        b_val = pad;
    } else {
        /* Bilinear sampling with pixel-center alignment */
        float fx = (rx + 0.5f) * inv_scale - 0.5f;
        float fy = (ry + 0.5f) * inv_scale - 0.5f;

        int x0 = (int)floorf(fx);
        int y0 = (int)floorf(fy);
        int x1 = x0 + 1;
        int y1 = y0 + 1;

        float wx1 = fx - x0;
        float wy1 = fy - y0;
        float wx0 = 1.0f - wx1;
        float wy0 = 1.0f - wy1;

        /* Clamp to source bounds */
        x0 = max(0, min(x0, src_w - 1));
        x1 = max(0, min(x1, src_w - 1));
        y0 = max(0, min(y0, src_h - 1));
        y1 = max(0, min(y1, src_h - 1));

        const unsigned char* p00 = bgr_src + (y0 * src_w + x0) * 3;
        const unsigned char* p10 = bgr_src + (y0 * src_w + x1) * 3;
        const unsigned char* p01 = bgr_src + (y1 * src_w + x0) * 3;
        const unsigned char* p11 = bgr_src + (y1 * src_w + x1) * 3;

        float w00 = wx0 * wy0;
        float w10 = wx1 * wy0;
        float w01 = wx0 * wy1;
        float w11 = wx1 * wy1;

        const float inv255 = 1.0f / 255.0f;
        /* Source is BGR: [0]=B, [1]=G, [2]=R */
        b_val = (w00 * p00[0] + w10 * p10[0] + w01 * p01[0] + w11 * p11[0]) * inv255;
        g_val = (w00 * p00[1] + w10 * p10[1] + w01 * p01[1] + w11 * p11[1]) * inv255;
        r_val = (w00 * p00[2] + w10 * p10[2] + w01 * p01[2] + w11 * p11[2]) * inv255;
    }

    chw_dst[out_idx]               = r_val;
    chw_dst[spatial + out_idx]     = g_val;
    chw_dst[2 * spatial + out_idx] = b_val;
}

/* ========================================================================
 * Legacy helpers (kept for CudaBridge backward-compat)
 * ======================================================================== */
/* ========================================================================
 * RAII thread_local CUDA buffer managers (prevent VRAM & pinned RAM leaks
 * when camera worker threads exit on reconnect / stream restart).
 * ======================================================================== */
namespace {

struct MotionThreadContext {
    cudaStream_t   stream            = nullptr;
    unsigned char* d_prev            = nullptr;
    unsigned char* d_curr            = nullptr;
    Npp64f*        d_normDiff        = nullptr;
    Npp64f*        h_result          = nullptr;
    Npp8u*         d_scratch         = nullptr;
    unsigned char* h_prev_pin        = nullptr;
    unsigned char* h_curr_pin        = nullptr;
    size_t         cached_capacity   = 0;
    int            cached_scratch_cap = 0;

    ~MotionThreadContext() {
        if (stream) {
            cudaStreamSynchronize(stream);
        }
        if (h_prev_pin)  cudaFreeHost(h_prev_pin);
        if (h_curr_pin)  cudaFreeHost(h_curr_pin);
        if (h_result)    cudaFreeHost(h_result);
        if (d_prev)      cudaFree(d_prev);
        if (d_curr)      cudaFree(d_curr);
        if (d_normDiff)  cudaFree(d_normDiff);
        if (d_scratch)   cudaFree(d_scratch);
        if (stream)      cudaStreamDestroy(stream);
        // Clear any cudaErrorCudartUnloading during JVM process teardown
        (void)cudaGetLastError();
    }
};

struct YoloPreprocThreadContext {
    cudaStream_t   stream         = nullptr;
    unsigned char* d_bgr_src      = nullptr;
    unsigned char* h_bgr_pin      = nullptr;
    size_t         cached_src_cap = 0;
    float*         d_chw_f32      = nullptr;
    float*         h_chw_pin      = nullptr;
    bool           fixed_ready    = false;

    ~YoloPreprocThreadContext() {
        if (stream) {
            cudaStreamSynchronize(stream);
        }
        if (h_bgr_pin) cudaFreeHost(h_bgr_pin);
        if (h_chw_pin) cudaFreeHost(h_chw_pin);
        if (d_bgr_src) cudaFree(d_bgr_src);
        if (d_chw_f32) cudaFree(d_chw_f32);
        if (stream)    cudaStreamDestroy(stream);
        // Clear any cudaErrorCudartUnloading during JVM process teardown
        (void)cudaGetLastError();
    }
};

} /* anonymous namespace */

extern "C" {

void* cuda_malloc(size_t size) {
    void* ptr = nullptr;
    cudaError_t err = cudaMalloc(&ptr, size);
    if (err != cudaSuccess) {
        fprintf(stderr, "cudaMalloc failed: %s\n", cudaGetErrorString(err));
        return nullptr;
    }
    return ptr;
}

void cuda_free(void* ptr) {
    if (ptr) cudaFree(ptr);
}

int cuda_memcpy_to_device(void* dest, const void* src, size_t size) {
    cudaError_t err = cudaMemcpy(dest, src, size, cudaMemcpyHostToDevice);
    if (err != cudaSuccess) {
        fprintf(stderr, "cudaMemcpyH2D failed: %s\n", cudaGetErrorString(err));
        return (int)err;
    }
    return 0;
}

int cuda_memcpy_to_host(void* dest, const void* src, size_t size) {
    cudaError_t err = cudaMemcpy(dest, src, size, cudaMemcpyDeviceToHost);
    if (err != cudaSuccess) {
        fprintf(stderr, "cudaMemcpyD2H failed: %s\n", cudaGetErrorString(err));
        return (int)err;
    }
    return 0;
}

/* ========================================================================
 * calculate_motion_magnitude — Grow-only capacity + NPP L1 norm-diff
 * ======================================================================== */
float calculate_motion_magnitude(const unsigned char* prev_host,
                                  const unsigned char* curr_host,
                                  int width, int height)
{
    size_t size = (size_t)width * (size_t)height;
    if (width <= 0 || height <= 0 || size == 0) return 0.0f;

    thread_local MotionThreadContext ctx;

    if (!ctx.stream) {
        CUDA_CHECK(cudaStreamCreate(&ctx.stream));
        if (!ctx.stream) return 0.0f;
        CUDA_CHECK(cudaMallocHost((void**)&ctx.h_result, sizeof(Npp64f)));
        CUDA_CHECK(cudaMalloc((void**)&ctx.d_normDiff, sizeof(Npp64f)));
        if (!ctx.h_result || !ctx.d_normDiff) return 0.0f;
    }

    NppStreamContext nppCtx;
    NPP_CHECK(nppGetStreamContext(&nppCtx));
    nppCtx.hStream = ctx.stream;

    /* Grow-only allocation (with 25% headroom) prevents per-frame realloc on bbox jitter */
    if (size > ctx.cached_capacity) {
        size_t alloc_cap = size + (size >> 2) + 4096;
        if (ctx.h_prev_pin) { cudaFreeHost(ctx.h_prev_pin); ctx.h_prev_pin = nullptr; }
        if (ctx.h_curr_pin) { cudaFreeHost(ctx.h_curr_pin); ctx.h_curr_pin = nullptr; }
        if (ctx.d_prev)     { cudaFree(ctx.d_prev);          ctx.d_prev     = nullptr; }
        if (ctx.d_curr)     { cudaFree(ctx.d_curr);          ctx.d_curr     = nullptr; }

        CUDA_CHECK(cudaMallocHost((void**)&ctx.h_prev_pin, alloc_cap));
        CUDA_CHECK(cudaMallocHost((void**)&ctx.h_curr_pin, alloc_cap));
        CUDA_CHECK(cudaMalloc((void**)&ctx.d_prev, alloc_cap));
        CUDA_CHECK(cudaMalloc((void**)&ctx.d_curr, alloc_cap));

        if (!ctx.h_prev_pin || !ctx.h_curr_pin || !ctx.d_prev || !ctx.d_curr) {
            ctx.cached_capacity = 0;
            fprintf(stderr, "[CUDA ERROR] Failed to allocate buffers in %s\n", __FUNCTION__);
            return 0.0f;
        }
        ctx.cached_capacity = alloc_cap;
    }

    /* Grow-only NPP scratch buffer */
    int scratchBytes = 0;
    NppiSize roi = {width, height};
    NPP_CHECK(nppiNormDiffL1GetBufferHostSize_8u_C1R_Ctx(roi, &scratchBytes, nppCtx));
    if (scratchBytes > ctx.cached_scratch_cap) {
        int newScratch = scratchBytes + (scratchBytes >> 2) + 256;
        if (ctx.d_scratch) { cudaFree(ctx.d_scratch); ctx.d_scratch = nullptr; }
        CUDA_CHECK(cudaMalloc((void**)&ctx.d_scratch, newScratch));
        if (!ctx.d_scratch) {
            ctx.cached_scratch_cap = 0;
            fprintf(stderr, "[CUDA ERROR] Failed to allocate scratch in %s\n", __FUNCTION__);
            return 0.0f;
        }
        ctx.cached_scratch_cap = newScratch;
    }

    memcpy(ctx.h_prev_pin, prev_host, size);
    memcpy(ctx.h_curr_pin, curr_host, size);

    CUDA_CHECK(cudaMemcpyAsync(ctx.d_prev, ctx.h_prev_pin, size, cudaMemcpyHostToDevice, ctx.stream));
    CUDA_CHECK(cudaMemcpyAsync(ctx.d_curr, ctx.h_curr_pin, size, cudaMemcpyHostToDevice, ctx.stream));

    NPP_CHECK(nppiNormDiff_L1_8u_C1R_Ctx(
        (const Npp8u*)ctx.d_prev, width,
        (const Npp8u*)ctx.d_curr, width,
        roi, ctx.d_normDiff, ctx.d_scratch, nppCtx));

    CUDA_CHECK(cudaMemcpyAsync(ctx.h_result, ctx.d_normDiff, sizeof(Npp64f),
                    cudaMemcpyDeviceToHost, ctx.stream));

    cudaError_t syncErr = cudaStreamSynchronize(ctx.stream);
    if (syncErr != cudaSuccess) {
        fprintf(stderr, "[CUDA ERROR] cudaStreamSynchronize failed in %s: %s\n",
                __FUNCTION__, cudaGetErrorString(syncErr));
        return 0.0f;
    }

    return (float)(*ctx.h_result / (double)size);
}

/* ========================================================================
 * preprocess_frame_for_yolo — Single Fused Letterbox + RGB + Norm + CHW
 * ======================================================================== */
void preprocess_frame_for_yolo(const unsigned char* bgr_host,
                                int src_w, int src_h,
                                int src_step,
                                float* out_chw_host)
{
    static const int DST_W  = 640;
    static const int DST_H  = 640;
    static const int DST_C  = 3;
    static const size_t OUT_BYTES = (size_t)DST_W * DST_H * DST_C * sizeof(float);

    if (src_w <= 0 || src_h <= 0 || !bgr_host || !out_chw_host) return;

    thread_local YoloPreprocThreadContext ctx;

    if (!ctx.stream) {
        CUDA_CHECK(cudaStreamCreate(&ctx.stream));
        if (!ctx.stream) return;
    }

    if (!ctx.fixed_ready) {
        CUDA_CHECK(cudaMalloc((void**)&ctx.d_chw_f32, OUT_BYTES));
        CUDA_CHECK(cudaMallocHost((void**)&ctx.h_chw_pin, OUT_BYTES));
        if (!ctx.d_chw_f32 || !ctx.h_chw_pin) {
            fprintf(stderr, "[CUDA ERROR] Failed to allocate fixed YOLO buffers\n");
            return;
        }
        ctx.fixed_ready = true;
    }

    size_t row_bytes = (size_t)src_w * DST_C;
    size_t input_sz  = row_bytes * (size_t)src_h;
    if (input_sz > ctx.cached_src_cap) {
        if (ctx.d_bgr_src) { cudaFree(ctx.d_bgr_src);     ctx.d_bgr_src = nullptr; }
        if (ctx.h_bgr_pin) { cudaFreeHost(ctx.h_bgr_pin); ctx.h_bgr_pin = nullptr; }
        CUDA_CHECK(cudaMalloc((void**)&ctx.d_bgr_src, input_sz));
        CUDA_CHECK(cudaMallocHost((void**)&ctx.h_bgr_pin, input_sz));
        if (!ctx.d_bgr_src || !ctx.h_bgr_pin) {
            ctx.cached_src_cap = 0;
            fprintf(stderr, "[CUDA ERROR] Failed to allocate input buffer of size %zu\n", input_sz);
            return;
        }
        ctx.cached_src_cap = input_sz;
    }

    /* 1. Pack rows into pinned host staging buffer (handles OpenCV row padding) */
    if ((size_t)src_step == row_bytes) {
        memcpy(ctx.h_bgr_pin, bgr_host, input_sz);
    } else {
        for (int r = 0; r < src_h; r++) {
            memcpy(ctx.h_bgr_pin + (size_t)r * row_bytes,
                   bgr_host + (size_t)r * (size_t)src_step,
                   row_bytes);
        }
    }

    /* 2. True DMA async H→D transfer */
    CUDA_CHECK(cudaMemcpyAsync(ctx.d_bgr_src, ctx.h_bgr_pin, input_sz,
                               cudaMemcpyHostToDevice, ctx.stream));

    /* 3. Compute exact aspect-preserving letterbox geometry (matches YoloPoseDetector.java) */
    float scale_x = (float)DST_W / (float)src_w;
    float scale_y = (float)DST_H / (float)src_h;
    float scale   = (scale_x < scale_y) ? scale_x : scale_y;
    int new_w     = (int)lroundf(src_w * scale);
    int new_h     = (int)lroundf(src_h * scale);
    if (new_w > DST_W) new_w = DST_W;
    if (new_h > DST_H) new_h = DST_H;
    int pad_x     = (DST_W - new_w) / 2;
    int pad_y     = (DST_H - new_h) / 2;
    float inv_scale = 1.0f / scale;

    /* 4. Single fused kernel: Bilinear Letterbox + BGR→RGB + /255 + HWC→CHW */
    dim3 block(16, 16);
    dim3 grid((DST_W + block.x - 1) / block.x, (DST_H + block.y - 1) / block.y);
    bgr_letterbox_to_chw_kernel<<<grid, block, 0, ctx.stream>>>(
        ctx.d_bgr_src, src_w, src_h,
        ctx.d_chw_f32, DST_W, DST_H,
        pad_x, pad_y, new_w, new_h, inv_scale);
    CUDA_CHECK(cudaGetLastError());

    /* 5. True DMA async D→H into pinned host buffer, then fast CPU copy to caller */
    CUDA_CHECK(cudaMemcpyAsync(ctx.h_chw_pin, ctx.d_chw_f32, OUT_BYTES,
                               cudaMemcpyDeviceToHost, ctx.stream));

    cudaError_t syncErr = cudaStreamSynchronize(ctx.stream);
    if (syncErr != cudaSuccess) {
        fprintf(stderr, "[CUDA ERROR] cudaStreamSynchronize failed in %s: %s\n",
                __FUNCTION__, cudaGetErrorString(syncErr));
        return;
    }

    memcpy(out_chw_host, ctx.h_chw_pin, OUT_BYTES);
}

} /* extern "C" */
