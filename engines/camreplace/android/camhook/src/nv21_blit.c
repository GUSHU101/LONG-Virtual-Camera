// Fast CPU bilinear NV21 blit.
// Use endpoint-aligned Q16 coordinates and truncate after each pass.
// Luma and both chroma channels use the same two-pass filter.

#include "nv21_blit.h"
#include <string.h>

int cr_nv21_center_crop(int src_w, int src_h, int dst_w, int dst_h,
                        cr_nv21_crop_rect* out)
{
  if (!out || src_w < 2 || src_h < 2 || dst_w < 2 || dst_h < 2 ||
      (src_w & 1) || (src_h & 1) || (dst_w & 1) || (dst_h & 1))
    return 0;

  int crop_w = src_w;
  int crop_h = src_h;
  if ((int64_t) src_w * dst_h > (int64_t) dst_w * src_h)
    crop_w = (int) ((int64_t) src_h * dst_w / dst_h);
  else if ((int64_t) src_w * dst_h < (int64_t) dst_w * src_h)
    crop_h = (int) ((int64_t) src_w * dst_h / dst_w);

  crop_w &= ~1;
  crop_h &= ~1;
  if (crop_w < 2 || crop_h < 2)
    return 0;
  out->x = ((src_w - crop_w) / 2) & ~1;
  out->y = ((src_h - crop_h) / 2) & ~1;
  out->width = crop_w;
  out->height = crop_h;
  return 1;
}

int cr_nv21_zoom_crop(int src_w, int src_h, int dst_w, int dst_h,
                        unsigned zoom_q10, cr_nv21_crop_rect* out)
{
  if (!cr_nv21_center_crop(src_w, src_h, dst_w, dst_h, out))
    return 0;
  if (zoom_q10 <= CR_NV21_ZOOM_ONE)
    return 1;
  const int w = (int) ((uint64_t) out->width * CR_NV21_ZOOM_ONE / zoom_q10) & ~1;
  const int h = (int) ((uint64_t) out->height * CR_NV21_ZOOM_ONE / zoom_q10) & ~1;
  if (w < 2 || h < 2)
    return 0;
  out->x += ((out->width - w) / 2) & ~1;
  out->y += ((out->height - h) / 2) & ~1;
  out->width = w;
  out->height = h;
  return 1;
}

static void store_oriented_plane(const uint8_t* display, uint8_t* stored,
                                 int width, int height, int step, unsigned orientation)
{
  const ptrdiff_t stride = (orientation >= 5 ? height : width) * step;
  ptrdiff_t origin = 0, dx = step, dy = stride;
  switch (orientation)
  {
    case 2: origin = (width - 1) * step; dx = -step; break;
    case 3: origin = (width - 1) * step + (height - 1) * stride; dx = -step; dy = -stride; break;
    case 4: origin = (height - 1) * stride; dy = -stride; break;
    case 5: dx = stride; dy = step; break;
    case 6: origin = (height - 1) * step; dx = stride; dy = -step; break;
    case 7: origin = (height - 1) * step + (width - 1) * stride; dx = -stride; dy = -step; break;
    case 8: origin = (width - 1) * stride; dx = -stride; dy = step; break;
    default: memcpy(stored, display, (size_t) width * height * step); return;
  }
  for (int y = 0; y < height; ++y)
  {
    const ptrdiff_t row = origin + y * dy;
    for (int x = 0; x < width; ++x)
    {
      const ptrdiff_t index = row + x * dx;
      *stored++ = display[index];
      if (step == 2) *stored++ = display[index + 1];
    }
  }
}

void cr_nv21_store_jpeg_orientation(const uint8_t* display, uint8_t* stored,
                                     int width, int height, unsigned orientation)
{
  const size_t luma = (size_t) width * height;
  store_oriented_plane(display, stored, width, height, 1, orientation);
  store_oriented_plane(display + luma, stored + luma, width / 2, height / 2, 2, orientation);
}

static inline uint8_t blend(uint8_t a, uint8_t b, uint32_t fx_q16)
{
  // fx in [0,65535], blend = a + (b-a)*fx>>16.
  int32_t d = (int32_t) b - (int32_t) a;
  return (uint8_t) ((int32_t) a + ((d * (int32_t) fx_q16) >> 16));
}

// Match the destination width cap in the public blit and camera buffer checks.
#define CR_BLIT_MAX_DST_W 8192

#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#define CR_BLIT_NEON 1
#endif

typedef struct
{
  uint16_t first;
  uint16_t second;
  uint16_t fraction;
} AxisSample;

#ifdef CR_BLIT_NEON
typedef struct
{
  uint16_t offset;
  uint8_t first[8];
  uint8_t second[8];
  uint16_t fraction[8];
  uint8_t wide_table;
} HorizontalBlock;
#endif

typedef struct
{
  AxisSample columns[CR_BLIT_MAX_DST_W];
#ifdef CR_BLIT_NEON
  HorizontalBlock blocks[CR_BLIT_MAX_DST_W / 8];
  int block_count;
#endif
} HorizontalPlan;

typedef enum
{
  CopyOrder, // Luma or interleaved VU
  SwapPairs, // Interleaved UV
  SplitPairs // Separate V and U destinations
} OutputOrder;

enum { RangeShift = 12, RangeUnit = 1 << RangeShift };

typedef struct
{
  int16_t scale;
  int bias;
  uint8_t low;
  uint8_t high;
} SampleRange;

static SampleRange range_conversion(int output_full, int chroma)
{
  const int limited_span = chroma ? 224 : 219;
  const int input_span = output_full ? limited_span : 255;
  const int output_span = output_full ? 255 : limited_span;
  const int scale = (output_span * RangeUnit + input_span / 2) / input_span;
  const int input_center = chroma ? 128 : (output_full ? 16 : 0);
  const int output_center = chroma ? 128 : (output_full ? 0 : 16);
  return (SampleRange) {(int16_t) scale, output_center * RangeUnit - input_center * scale,
                        (uint8_t) (output_full ? 0 : 16),
                        (uint8_t) (output_full ? 255 : (chroma ? 240 : 235))};
}

static inline uint8_t remap_sample(uint8_t value, const SampleRange* range)
{
  if (!range)
    return value;
  const int mapped = (range->scale * value + range->bias + RangeUnit / 2) >> RangeShift;
  return (uint8_t) (mapped < range->low ? range->low :
                    (mapped > range->high ? range->high : mapped));
}

static uint32_t axis_step(int source, int dest)
{
  return dest > 1 ? (uint32_t) (((uint64_t) (source - 1) << 16) /
                                (uint32_t) (dest - 1)) : 0;
}

static AxisSample axis_sample(int pos, int last_dest, int last_source,
                              uint32_t step)
{
  const uint32_t coordinate = (uint32_t) pos * step;
  const uint32_t index = coordinate >> 16;
  if (pos == last_dest || index >= (uint32_t) last_source)
  {
    const uint16_t end = (uint16_t) last_source;
    return (AxisSample) {end, end, 0};
  }
  return (AxisSample) {(uint16_t) index, (uint16_t) (index + 1),
                       (uint16_t) coordinate};
}

#ifdef CR_BLIT_NEON
static inline uint8x8_t remap_eight(uint8x8_t values, const SampleRange* range)
{
  const int16x8_t widened = vreinterpretq_s16_u16(vmovl_u8(values));
  const int32x4_t bias = vdupq_n_s32(range->bias);
  const int32x4_t low = vmlal_n_s16(bias, vget_low_s16(widened), range->scale);
  const int32x4_t high = vmlal_high_n_s16(bias, widened, range->scale);
  return vqmovn_u16(vcombine_u16(vqrshrun_n_s32(low, RangeShift),
                                 vqrshrun_n_s32(high, RangeShift)));
}

static inline uint16x8_t blend_eight(uint16x8_t a, uint16x8_t b,
                                     uint16x8_t wa, uint16x8_t wb)
{
  uint32x4_t low = vmull_u16(vget_low_u16(a), vget_low_u16(wa));
  uint32x4_t high = vmull_high_u16(a, wa);
  low = vmlal_u16(low, vget_low_u16(b), vget_low_u16(wb));
  high = vmlal_high_u16(high, b, wb);
  return vcombine_u16(vshrn_n_u32(low, 16), vshrn_n_u32(high, 16));
}

static void prepare_horizontal_blocks(HorizontalPlan* plan, int src_w,
                                       int dst_w, int channels)
{
  const int available = src_w * channels;
  plan->block_count = 0;
  if (available < 16)
    return;
  for (int x = 0; x <= dst_w * channels - 8; x += 8)
  {
    HorizontalBlock* block = &plan->blocks[x / 8];
    const int first = plan->columns[x / channels].first * channels;
    const int last = plan->columns[(x + 7) / channels].second * channels + channels - 1;
    const int table_bytes = last - first < 16 ? 16 : 32;
    if (table_bytes > available || last - first >= table_bytes)
      return; // The scalar path handles a wider downscale.
    const int offset = first < available - table_bytes ? first : available - table_bytes;
    block->offset = (uint16_t) offset;
    block->wide_table = table_bytes == 32;
    for (int lane = 0; lane < 8; ++lane)
    {
      const AxisSample tap = plan->columns[(x + lane) / channels];
      const int channel = lane % channels;
      block->first[lane] = (uint8_t) (tap.first * channels + channel - offset);
      block->second[lane] = (uint8_t) (tap.second * channels + channel - offset);
      block->fraction[lane] = tap.fraction;
    }
  }
  plan->block_count = dst_w * channels / 8;
}
#endif

static void horizontal_row(const uint8_t* source, uint8_t* scaled,
                           const HorizontalPlan* plan, int width, int channels)
{
  int x = 0;
#ifdef CR_BLIT_NEON
  for (int i = 0; i < plan->block_count; ++i)
  {
    const HorizontalBlock* block = &plan->blocks[i];
    const uint8_t* pixels = source + block->offset;
    const uint8x16_t low = vld1q_u8(pixels);
    const uint8x8_t first_indices = vld1_u8(block->first);
    const uint8x8_t second_indices = vld1_u8(block->second);
    uint8x8_t first_bytes, second_bytes;
    if (block->wide_table)
    {
      const uint8x16x2_t table = {{low, vld1q_u8(pixels + 16)}};
      first_bytes = vqtbl2_u8(table, first_indices);
      second_bytes = vqtbl2_u8(table, second_indices);
    }
    else
    {
      first_bytes = vqtbl1_u8(low, first_indices);
      second_bytes = vqtbl1_u8(low, second_indices);
    }
    const uint16x8_t first = vmovl_u8(first_bytes);
    const uint16x8_t second = vmovl_u8(second_bytes);
    const uint16x8_t fraction = vld1q_u16(block->fraction);
    const uint16x8_t zero = vdupq_n_u16(0);
    // 65536 does not fit in 16 bits. Use the first tap for exact samples.
    const uint16x8_t blended =
        blend_eight(first, second, vsubq_u16(zero, fraction), fraction);
    vst1_u8(scaled + i * 8, vmovn_u16(vbslq_u16(
        vceqq_u16(fraction, zero), first, blended)));
  }
  x = plan->block_count * 8 / channels;
#endif
  if (channels == 1)
  {
    for (; x < width; ++x)
    {
      const AxisSample s = plan->columns[x];
      scaled[x] = blend(source[s.first], source[s.second], s.fraction);
    }
    return;
  }
  for (; x < width; ++x)
  {
    const AxisSample s = plan->columns[x];
    const uint8_t* first = source + 2 * s.first;
    const uint8_t* second = source + 2 * s.second;
    scaled[2 * x] = blend(first[0], second[0], s.fraction);
    scaled[2 * x + 1] = blend(first[1], second[1], s.fraction);
  }
}

static void write_row(const uint8_t* top, const uint8_t* bottom,
                      uint8_t* dest, uint8_t* dest_u, int bytes,
                      OutputOrder order, uint16_t fraction, const SampleRange* range)
{
  if (fraction == 0 && order == CopyOrder && !range)
  {
    memcpy(dest, top, (size_t) bytes);
    return;
  }
  int x = 0;
#ifdef CR_BLIT_NEON
  const uint16x8_t wa = vdupq_n_u16((uint16_t) (65536u - fraction));
  const uint16x8_t wb = vdupq_n_u16(fraction);
  for (; x <= bytes - 16; x += 16)
  {
    uint8x16_t values = vld1q_u8(top + x);
    if (fraction != 0)
    {
      const uint8x16_t other = vld1q_u8(bottom + x);
      // a + ((b-a)*fraction >> 16) is exactly the same truncated Q16 blend.
      const uint16x8_t low = blend_eight(vmovl_u8(vget_low_u8(values)),
          vmovl_u8(vget_low_u8(other)), wa, wb);
      const uint16x8_t high = blend_eight(vmovl_high_u8(values),
          vmovl_high_u8(other), wa, wb);
      values = vcombine_u8(vmovn_u16(low), vmovn_u16(high));
    }
    if (range)
    {
      values = vcombine_u8(remap_eight(vget_low_u8(values), range),
                           remap_eight(vget_high_u8(values), range));
      values = vminq_u8(vmaxq_u8(values, vdupq_n_u8(range->low)), vdupq_n_u8(range->high));
    }
    if (order == SplitPairs)
    {
      const uint8x8_t low = vget_low_u8(values);
      const uint8x8_t high = vget_high_u8(values);
      vst1_u8(dest + x / 2, vuzp1_u8(low, high));
      vst1_u8(dest_u + x / 2, vuzp2_u8(low, high));
    }
    else
    {
      vst1q_u8(dest + x, order == SwapPairs ? vrev16q_u8(values) : values);
    }
  }
#endif
  if (order == CopyOrder)
  {
    for (; x < bytes; ++x)
      dest[x] = remap_sample(blend(top[x], bottom[x], fraction), range);
    return;
  }
  for (; x < bytes; x += 2)
  {
    uint8_t v = remap_sample(blend(top[x], bottom[x], fraction), range);
    uint8_t u = remap_sample(blend(top[x + 1], bottom[x + 1], fraction), range);
    if (order == SplitPairs)
    {
      dest[x / 2] = v;
      dest_u[x / 2] = u;
    }
    else
    {
      dest[x] = u;
      dest[x + 1] = v;
    }
  }
}

typedef struct
{
  HorizontalPlan plan;
  uint8_t scratch[2][CR_BLIT_MAX_DST_W];
  const uint8_t* source;
  int source_last;
  int source_stride;
  int width;
  int dest_last;
  int channels;
  int first;
  int cached[2];
  uint32_t step_y;
  int copy_rows;
} BilinearRows;

// Successive upscaled rows reuse horizontally scaled source rows. Keep the
// scratch per call so streams and feeder threads can scale concurrently.
static void prepare_rows(BilinearRows* rows, const uint8_t* src,
                          int src_w, int src_h, int src_stride,
                          int dst_w, int dst_h, int channels)
{
  rows->source = src;
  rows->source_last = src_h - 1;
  rows->source_stride = src_stride;
  rows->width = dst_w;
  rows->dest_last = dst_h - 1;
  rows->channels = channels;
  rows->first = 0;
  rows->cached[0] = rows->cached[1] = -1;
  rows->step_y = axis_step(src_h, dst_h);
  rows->copy_rows = src_w == dst_w && src_h == dst_h;
  if (rows->copy_rows)
    return;
  const uint32_t step_x = axis_step(src_w, dst_w);
  for (int x = 0; x < dst_w; ++x)
    rows->plan.columns[x] = axis_sample(x, dst_w - 1, src_w - 1, step_x);
#ifdef CR_BLIT_NEON
  prepare_horizontal_blocks(&rows->plan, src_w, dst_w, channels);
#endif
}

static void scale_row(BilinearRows* rows, int y, uint8_t* dest, uint8_t* dest_u,
                       OutputOrder order, const SampleRange* range)
{
  const int bytes = rows->width * rows->channels;
  if (rows->copy_rows)
  {
    const uint8_t* source = rows->source + (size_t) y * rows->source_stride;
    write_row(source, source, dest, dest_u, bytes, order, 0, range);
    return;
  }
  const AxisSample sample = axis_sample(y, rows->dest_last, rows->source_last, rows->step_y);
  int first = rows->first;
  if (rows->cached[1 - first] == sample.first)
    rows->first = first = 1 - first;
  if (rows->cached[first] != sample.first)
  {
    horizontal_row(rows->source + (size_t) sample.first * rows->source_stride,
                   rows->scratch[first], &rows->plan, rows->width, rows->channels);
    rows->cached[first] = sample.first;
  }
  const int second = sample.fraction == 0 ? first : 1 - first;
  if (sample.fraction != 0 && rows->cached[second] != sample.second)
  {
    horizontal_row(rows->source + (size_t) sample.second * rows->source_stride,
                   rows->scratch[second], &rows->plan, rows->width, rows->channels);
    rows->cached[second] = sample.second;
  }
  write_row(rows->scratch[first], rows->scratch[second], dest, dest_u,
            bytes, order, sample.fraction, range);
}

static void scale_bilinear(const uint8_t* src, int src_w, int src_h,
                           int src_stride, uint8_t* dest, uint8_t* dest_u,
                           int dst_w, int dst_h, int dst_stride,
                           int channels, OutputOrder order, const SampleRange* range)
{
  BilinearRows rows;
  prepare_rows(&rows, src, src_w, src_h, src_stride, dst_w, dst_h, channels);
  for (int y = 0; y < dst_h; ++y)
  {
    const size_t offset = (size_t) y * dst_stride;
    scale_row(&rows, y, dest + offset, dest_u ? dest_u + offset : NULL, order, range);
  }
}

static void scale_and_transform(const uint8_t* src_y, const uint8_t* src_vu,
                                const cr_nv21_crop_rect* crop, int src_stride,
                                uint8_t* dst_y, uint8_t* dst_vu, uint8_t* dst_u,
                                int width, int height, int y_stride, int c_stride,
                                OutputOrder order, cr_nv21_transform_rows transform,
                                const void* context)
{
  BilinearRows luma, chroma;
  prepare_rows(&luma, src_y, crop->width, crop->height, src_stride, width, height, 1);
  prepare_rows(&chroma, src_vu, crop->width / 2, crop->height / 2, src_stride,
               width / 2, height / 2, 2);
  uint8_t yy[CR_BLIT_MAX_DST_W * 2], vu[CR_BLIT_MAX_DST_W];
  for (int y = 0; y < height; y += 2)
  {
    scale_row(&luma, y, yy, NULL, CopyOrder, NULL);
    scale_row(&luma, y + 1, yy + width, NULL, CopyOrder, NULL);
    scale_row(&chroma, y / 2, vu, NULL, CopyOrder, NULL);
    transform(yy, vu, width, context);
    uint8_t* dest_y = dst_y + (size_t) y * y_stride;
    memcpy(dest_y, yy, (size_t) width);
    memcpy(dest_y + y_stride, yy + width, (size_t) width);
    const size_t offset = (size_t) (y / 2) * c_stride;
    write_row(vu, vu, dst_vu + offset, dst_u ? dst_u + offset : NULL,
              width, order, 0, NULL);
  }
}

static void blit_nv21(const uint8_t* src, int src_w, int src_h, uint8_t* dst_y,
                      uint8_t* dst_chroma, uint8_t* dst_u, int dst_w, int dst_h,
                      int dst_y_stride, int dst_uv_stride, OutputOrder order,
                      unsigned zoom_q10, int output_range,
                      cr_nv21_transform_rows transform, const void* context)
{
  if (!src || !dst_y || !dst_chroma || (order == SplitPairs && !dst_u) ||
      src_w > 8192 || src_h > 8192 || dst_w > CR_BLIT_MAX_DST_W || dst_h > 8192 ||
      dst_y_stride < dst_w || dst_uv_stride < (order == SplitPairs ? dst_w / 2 : dst_w) ||
      (uint64_t) src_w * (uint64_t) src_h > 32ull * 1024ull * 1024ull ||
      (uint64_t) dst_w * (uint64_t) dst_h > 32ull * 1024ull * 1024ull)
    return;
  cr_nv21_crop_rect crop;
  if (!cr_nv21_zoom_crop(src_w, src_h, dst_w, dst_h, zoom_q10, &crop))
    return;

  const uint8_t* src_y = src + (size_t) crop.y * src_w + crop.x;
  const uint8_t* src_vu = src + (size_t) src_w * src_h +
                          (size_t) (crop.y / 2) * src_w + crop.x;
  if (transform)
  {
    scale_and_transform(src_y, src_vu, &crop, src_w, dst_y, dst_chroma, dst_u,
                        dst_w, dst_h, dst_y_stride, dst_uv_stride, order, transform, context);
    return;
  }
  const SampleRange y_range = range_conversion(output_range, 0);
  const SampleRange c_range = range_conversion(output_range, 1);
  const SampleRange* luma = output_range < 0 ? NULL : &y_range;
  const SampleRange* chroma = output_range < 0 ? NULL : &c_range;

  // With no scaling, copy the visible luma and preserve all row padding.
  if (crop.width == dst_w && crop.height == dst_h)
  {
    if (!luma && src_w == dst_w && dst_y_stride == dst_w)
      memcpy(dst_y, src_y, (size_t) dst_w * dst_h);
    else
    {
      for (int y = 0; y < dst_h; ++y)
      {
        const uint8_t* source_row = src_y + (size_t) y * src_w;
        write_row(source_row, source_row, dst_y + (size_t) y * dst_y_stride,
                  NULL, dst_w, CopyOrder, 0, luma);
      }
    }
    if (!chroma && order == CopyOrder && src_w == dst_w && dst_uv_stride == dst_w)
    {
      memcpy(dst_chroma, src_vu, (size_t) dst_w * (dst_h / 2));
      return;
    }
    for (int y = 0; y < dst_h / 2; ++y)
    {
      const uint8_t* source_row = src_vu + (size_t) y * src_w;
      const size_t offset = (size_t) y * dst_uv_stride;
      write_row(source_row, source_row, dst_chroma + offset,
                dst_u ? dst_u + offset : NULL, dst_w, order, 0, chroma);
    }
    return;
  }

  // ReCam's useful resolution behaviour is retained here: every camera
  // output is served at exactly its requested size, but the source is first
  // centre-cropped to the target aspect ratio. This avoids the old stretched
  // faces while still filling preview, recording and photo buffers fully.
  scale_bilinear(src_y, crop.width, crop.height, src_w,
                  dst_y, NULL, dst_w, dst_h, dst_y_stride, 1, CopyOrder, luma);
  scale_bilinear(src_vu, crop.width / 2, crop.height / 2, src_w,
                  dst_chroma, dst_u, dst_w / 2, dst_h / 2, dst_uv_stride,
                  2, order, chroma);
}

void cr_nv21_blit(const uint8_t* src, int src_w, int src_h, uint8_t* dst_y,
                  uint8_t* dst_vu, int dst_w, int dst_h, int dst_y_stride,
                  int dst_uv_stride, int dst_uv_swapped)
{
  cr_nv21_blit_zoom(src, src_w, src_h, dst_y, dst_vu, dst_w, dst_h,
                   dst_y_stride, dst_uv_stride, dst_uv_swapped, CR_NV21_ZOOM_ONE);
}

void cr_nv21_blit_zoom(const uint8_t* src, int src_w, int src_h,
                       uint8_t* dst_y, uint8_t* dst_vu, int dst_w, int dst_h,
                       int dst_y_stride, int dst_uv_stride, int dst_uv_swapped,
                       unsigned zoom_q10)
{
  blit_nv21(src, src_w, src_h, dst_y, dst_vu, NULL, dst_w, dst_h,
            dst_y_stride, dst_uv_stride, dst_uv_swapped ? SwapPairs : CopyOrder, zoom_q10,
            -1, NULL, NULL);
}

void cr_nv21_blit_planar(const uint8_t* src, int src_w, int src_h,
                         uint8_t* dst_y, uint8_t* dst_u, uint8_t* dst_v,
                         int dst_w, int dst_h, int dst_y_stride, int dst_uv_stride)
{
  cr_nv21_blit_planar_zoom(src, src_w, src_h, dst_y, dst_u, dst_v, dst_w, dst_h,
                          dst_y_stride, dst_uv_stride, CR_NV21_ZOOM_ONE);
}

void cr_nv21_blit_planar_zoom(const uint8_t* src, int src_w, int src_h,
                              uint8_t* dst_y, uint8_t* dst_u, uint8_t* dst_v,
                              int dst_w, int dst_h, int dst_y_stride, int dst_uv_stride,
                              unsigned zoom_q10)
{
  blit_nv21(src, src_w, src_h, dst_y, dst_v, dst_u, dst_w, dst_h,
            dst_y_stride, dst_uv_stride, SplitPairs, zoom_q10, -1, NULL, NULL);
}

void cr_nv21_blit_range_zoom(const uint8_t* src, int src_w, int src_h,
                             uint8_t* dst_y, uint8_t* dst_chroma, uint8_t* dst_u,
                             int dst_w, int dst_h, int dst_y_stride, int dst_uv_stride,
                             int dst_uv_swapped, unsigned zoom_q10, int output_full)
{
  OutputOrder order = dst_uv_swapped ? SwapPairs : CopyOrder;
  if (dst_u)
    order = SplitPairs;
  blit_nv21(src, src_w, src_h, dst_y, dst_chroma, dst_u, dst_w, dst_h,
            dst_y_stride, dst_uv_stride, order, zoom_q10, output_full != 0, NULL, NULL);
}

void cr_nv21_blit_transform_zoom(const uint8_t* src, int src_w, int src_h,
                                  uint8_t* dst_y, uint8_t* dst_chroma, uint8_t* dst_u,
                                  int dst_w, int dst_h, int dst_y_stride, int dst_uv_stride,
                                  int dst_uv_swapped, unsigned zoom_q10,
                                  cr_nv21_transform_rows transform, const void* context)
{
  OutputOrder order = dst_uv_swapped ? SwapPairs : CopyOrder;
  if (dst_u)
    order = SplitPairs;
  blit_nv21(src, src_w, src_h, dst_y, dst_chroma, dst_u, dst_w, dst_h,
            dst_y_stride, dst_uv_stride, order, zoom_q10, -1, transform, context);
}
