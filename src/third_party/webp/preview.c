#include "src/webp/decode.h"
#include "src/webp/demux.h"

// 只公开读取尺寸和解码首帧。调用方持有 BGRA 位图，缩放在解码期间完成。
__declspec(dllexport) int PreviewSize(const uint8_t* data, int length, int* width, int* height) {
    return WebPGetInfo(data, length, width, height);
}

static int Scale(int value, int target, int source) {
    return (int)((int64_t)value * target / source);
}

__declspec(dllexport) int PreviewDecode(const uint8_t* data, int length, uint8_t* pixels,
                                      int stride, int width, int height) {
    WebPDecoderConfig config;
    WebPData input = { data, length };
    WebPIterator frame;
    WebPDemuxer* demux;
    int canvasWidth, canvasHeight, x, y, right, bottom, result = 0;
    if (!WebPInitDecoderConfig(&config) || width < 1 || height < 1 || stride < 4 * width) return 0;
    demux = WebPDemux(&input);
    if (!demux) return 0;
    if (WebPDemuxGetFrame(demux, 1, &frame)) {
        // 动图首帧可能只占画布一角，保留其偏移和画布其余部分的透明度。
        canvasWidth = WebPDemuxGetI(demux, WEBP_FF_CANVAS_WIDTH);
        canvasHeight = WebPDemuxGetI(demux, WEBP_FF_CANVAS_HEIGHT);
        x = Scale(frame.x_offset, width, canvasWidth);
        y = Scale(frame.y_offset, height, canvasHeight);
        right = width - Scale(canvasWidth - frame.x_offset - frame.width, width, canvasWidth);
        bottom = height - Scale(canvasHeight - frame.y_offset - frame.height, height, canvasHeight);
        config.options.use_scaling = 1;
        config.options.scaled_width = right - x;
        config.options.scaled_height = bottom - y;
        config.output.colorspace = MODE_BGRA;
        config.output.is_external_memory = 1;
        config.output.u.RGBA.rgba = pixels + (size_t)y * stride + 4 * x;
        config.output.u.RGBA.stride = stride;
        config.output.u.RGBA.size = (size_t)(height - y) * stride - 4 * x;
        result = WebPDecode(frame.fragment.bytes, frame.fragment.size, &config) == VP8_STATUS_OK;
        WebPFreeDecBuffer(&config.output);
        WebPDemuxReleaseIterator(&frame);
    }
    WebPDemuxDelete(demux);
    return result;
}
