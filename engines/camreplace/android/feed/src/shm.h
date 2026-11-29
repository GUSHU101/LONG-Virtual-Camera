/*
 * Назначение файла:
 *   ABI shared memory /data/cr/feed для video/photo pipeline. cr_feed_proc
 *   пишет NV21 кадры в triple-buffered slots, camhook читает последний
 *   опубликованный slot внутри cameraserver и подменяет YUV/BLOB buffers.
 *
 * ABI v5 adds two writer slots for timestamp-paced OBS playback. Existing
 * fields retain their offsets during upgrade recovery.
 */

#pragma once

// Shared-memory layout for /data/cr/feed.
// One header, followed by two regions of equally-sized NV21 slots. Writers advance
// write_index after filling a slot; readers pick the latest committed slot
// via the index (typical single-producer / multiple-reader ring).
// Kept tiny and POD — readers in other processes (cameraserver hook,
// debugger) map the same struct without any C++ runtime.

#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#ifdef __ANDROID__
#include <time.h>
#endif
#ifdef __cplusplus
extern "C"
{
#endif

// Magic: 'CRFD' little-endian.
#define CR_FEED_MAGIC 0x44465243u

  typedef struct cr_feed_header
  {
    uint32_t magic;              // CR_FEED_MAGIC
    uint32_t version;            // CR_FEED_SHM_VERSION
    uint32_t width;              // pixels
    uint32_t height;             // pixels
    uint32_t stride;             // == width for NV21
    uint32_t slot_size;          // bytes per slot = width*height*3/2
    uint32_t num_slots;          // >= 1
    uint32_t format;             // NV21 with CR_FEED_COLOR_* flags
    atomic_uint write_index;     // last slot a writer fully committed
    atomic_uint generation;      // bumped on any feed-shape change
    atomic_ullong frame_counter; // monotonic, ++'d per commit
    // Set READY only after SCT2 verification, Finished exchange and
    // authenticated input. Hooks gate replacement on it as a fail-closed
    // availability signal; shared memory is not a root security boundary.
    atomic_uint channel_state;
    // Zero = free, CR_FEED_SLOT_WRITER = producer owns it, otherwise the
    // value is the number of camera callbacks currently reading this slot.
    atomic_uint slot_state[3];
    atomic_ullong published_boottime_ms;
    atomic_uint paced_slot_state[2];
  } cr_feed_header;

  _Static_assert(sizeof(cr_feed_header) == 80, "v5 header must stay 80 bytes");
  _Static_assert(offsetof(cr_feed_header, channel_state) == 48,
                 "host pass-through command depends on channel_state offset");
  _Static_assert(offsetof(cr_feed_header, published_boottime_ms) == 64,
                 "controller reads publication time at offset 64");
  #define CR_FEED_STALE_MS 2000ull

#ifdef __ANDROID__
static inline uint64_t cr_feed_boottime_ms(void)
{
  struct timespec now;
  if (clock_gettime(CLOCK_BOOTTIME, &now) != 0)
    return 0;
  return (uint64_t) now.tv_sec * 1000ull + (uint64_t) now.tv_nsec / 1000000ull;
}
#endif

#ifndef CR_CHANNEL_STATE_NONE
#define CR_CHANNEL_STATE_NONE 0u
#define CR_CHANNEL_STATE_READY 1u
#endif

// Default path — /data/cr exists, u:object_r:system_data_file:s0 after the
// one-time setup we'll do in sprint 4. For sprint 3 the writer creates it.
#define CR_FEED_PATH "/data/cr/feed"

// Number of NV21 slots in the ring. Triple-buffered so the writer can
// memcpy a fresh frame into slot[(wi+1)%N] without ever racing the
// camera-server hook that's reading slot[wi]. Tearing was visible with
// the previous N=1 layout — half top old / half bottom new — even at
// ~3 MB/s sustained writes.
#define CR_FEED_LEGACY_SLOTS 3u
#define CR_FEED_NUM_SLOTS 5u

static inline atomic_uint* cr_feed_slot_state(cr_feed_header* h, uint32_t slot)
{
  return slot < CR_FEED_LEGACY_SLOTS ? &h->slot_state[slot] :
                                      &h->paced_slot_state[slot - CR_FEED_LEGACY_SLOTS];
}

#define CR_FEED_SLOT_WRITER 0x80000000u

static inline int cr_feed_slot_try_read(cr_feed_header* h, uint32_t slot)
{
  if (!h || slot >= CR_FEED_NUM_SLOTS)
    return 0;
  atomic_uint* state = cr_feed_slot_state(h, slot);
  unsigned value = atomic_load_explicit(state, memory_order_acquire);
  for (unsigned attempt = 0; attempt < 8 && value < CR_FEED_SLOT_WRITER - 1u; ++attempt)
  {
    if (atomic_compare_exchange_weak_explicit(state, &value, value + 1u,
                                              memory_order_acquire, memory_order_relaxed))
      return 1;
  }
  return 0;
}

static inline int cr_feed_slot_release_read(cr_feed_header* h, uint32_t slot)
{
  if (!h || slot >= CR_FEED_NUM_SLOTS)
    return 0;
  atomic_uint* state = cr_feed_slot_state(h, slot);
  unsigned value = atomic_load_explicit(state, memory_order_acquire);
  while (value > 0u && value < CR_FEED_SLOT_WRITER)
  {
    if (atomic_compare_exchange_weak_explicit(state, &value,
                                              value - 1u, memory_order_release,
                                              memory_order_relaxed))
      return 1;
  }
  return 0;
}

// A replacement producer may inherit a shared file after its predecessor
// died while owning a writer token. It may reclaim only that exact token;
// low values are live reader pins in cameraserver and must survive reconnect.
static inline void cr_feed_recover_dead_writer(cr_feed_header* h)
{
  if (!h)
    return;
  const uint32_t existing = __atomic_load_n(&h->num_slots, __ATOMIC_ACQUIRE);
  for (uint32_t slot = 0; slot < CR_FEED_NUM_SLOTS; ++slot)
  {
    atomic_uint* state = cr_feed_slot_state(h, slot);
    if (slot >= existing)
    {
      atomic_store_explicit(state, 0u, memory_order_release);
      continue;
    }
    unsigned expected = CR_FEED_SLOT_WRITER;
    (void) atomic_compare_exchange_strong_explicit(
        state, &expected, 0u, memory_order_acq_rel,
        memory_order_relaxed);
  }
}

// Ownership counters remain meaningful even after the previous producer
// revoked `magic` during pass-through. A new producer must therefore not
// clear reader pins merely because the channel is currently inactive: an
// already-running camera callback may still be finishing a copy/JPEG encode.
// Only an unknown ABI layout is safe to initialize from zero.
static inline int cr_feed_ownership_layout_valid(const cr_feed_header* h)
{
  if (!h)
    return 0;
  const uint32_t version = __atomic_load_n(&h->version, __ATOMIC_ACQUIRE);
  const uint32_t slots = __atomic_load_n(&h->num_slots, __ATOMIC_ACQUIRE);
  if (version == CR_FEED_SHM_VERSION)
    return slots == CR_FEED_LEGACY_SLOTS || slots == CR_FEED_NUM_SLOTS;
  return version >= CR_FEED_SHM_VERSION_FHD && version <= CR_FEED_SHM_VERSION_TIMESTAMPED &&
         slots == CR_FEED_LEGACY_SLOTS;
}

static inline void cr_feed_reset_slot_states(cr_feed_header* h)
{
  if (!h)
    return;
  for (uint32_t slot = 0; slot < CR_FEED_NUM_SLOTS; ++slot)
    atomic_store_explicit(cr_feed_slot_state(h, slot), 0u, memory_order_release);
}

static inline int cr_feed_claim_write(cr_feed_header* h, uint32_t current, uint32_t* claimed)
{
  if (!h || !claimed)
    return 0;
  unsigned n = __atomic_load_n(&h->num_slots, __ATOMIC_ACQUIRE);
  if (n == 0 || n > CR_FEED_NUM_SLOTS)
    return 0;
  current %= n;
  for (unsigned step = 1; step <= n; ++step)
  {
    const unsigned slot = (current + step) % n;
    if (n > 1 && slot == current)
      continue;
    unsigned expected = 0;
    if (atomic_compare_exchange_strong_explicit(cr_feed_slot_state(h, slot), &expected,
                                                CR_FEED_SLOT_WRITER,
                                                memory_order_acquire, memory_order_relaxed))
    {
      *claimed = slot;
      return 1;
    }
  }
  return 0;
}

static inline void cr_feed_abort_write(cr_feed_header* h, uint32_t slot)
{
  if (h && slot < CR_FEED_NUM_SLOTS)
    atomic_store_explicit(cr_feed_slot_state(h, slot), 0u, memory_order_release);
}

static inline uint32_t cr_feed_next_generation(uint32_t previous)
{
  const uint32_t next = previous + 1u;
  return next == 0u ? 1u : next;
}

static inline uint64_t cr_feed_publish(cr_feed_header* h, uint32_t slot, uint64_t now_ms)
{
  // Keep the writer token until every publication field is final. Index must
  // precede sequence: a reader that acquires the new sequence then also sees
  // its index. A reader that saw the old sequence plus the new index either
  // fails to pin the writer-owned slot or acquires its final release and then
  // rejects the changed sequence during the post-pin recheck.
  uint64_t sequence = atomic_load_explicit(&h->frame_counter, memory_order_relaxed) + 1ull;
  if (sequence == 0ull)
    sequence = 1ull;
  atomic_store_explicit(&h->published_boottime_ms, now_ms, memory_order_relaxed);
  atomic_store_explicit(&h->write_index, slot, memory_order_release);
  atomic_store_explicit(&h->frame_counter, sequence, memory_order_release);
  atomic_store_explicit(cr_feed_slot_state(h, slot), 0u, memory_order_release);
  return sequence;
}

#define CR_FEED_MAX_WIDTH 3840u
#define CR_FEED_MAX_HEIGHT 3840u
#define CR_FEED_MAX_PIXELS (3840u * 2160u)
#define CR_FEED_FHD_SLOT_BYTES (1920u * 1080u * 3u / 2u)
#define CR_FEED_MAX_NV21_BYTES ((uint32_t) (CR_FEED_MAX_PIXELS * 3u / 2u))
#define CR_FEED_MAP_RESERVE (sizeof(cr_feed_header) + (size_t) CR_FEED_NUM_SLOTS * \
                            (CR_FEED_FHD_SLOT_BYTES + CR_FEED_MAX_NV21_BYTES))

static inline size_t cr_feed_slot_offset(uint32_t slot_size, uint32_t index)
{
  if (slot_size <= CR_FEED_FHD_SLOT_BYTES)
    return sizeof(cr_feed_header) + (size_t) index * CR_FEED_FHD_SLOT_BYTES;
  return sizeof(cr_feed_header) + (size_t) CR_FEED_NUM_SLOTS * CR_FEED_FHD_SLOT_BYTES +
         (size_t) index * CR_FEED_MAX_NV21_BYTES;
}

#ifdef __cplusplus
}
#endif
