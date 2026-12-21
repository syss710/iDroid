// SPDX-License-Identifier: GPL-3.0-or-later

// IOSurface, as IOSurface.framework's client sees the kernel (IOSurfaceRootUserClient):
// surfaces are files beside the guest root that every process maps by id, a table of them
// sits in the shared arena. Each file starts with one page of state shared by all clients
// (seed, use count, ...) followed by the pixels.
//
// With a GPU whose host has a surface RAM (kernel/gpu.h), a surface is a part of that one file
// instead, laid out the same, so the GPU works on its pixels in place: the host's device keeps
// its own copy of a surface it draws into, and a CPU's lock of the surface (the lock trap) is
// where that copy reaches the pixels.
#pragma once
#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

namespace idroid::iosurface {

struct Plane {
  uint64_t width, height, offset, bytes_per_row, size;
  uint16_t bytes_per_element;
  uint8_t element_width, element_height;
  uint64_t base = 0;  // IOSurfacePlaneBase: byte offset of plane backing start (<= offset when extended pixels exist)
  bool has_base = false;
  bool has_offset = false;
  uint32_t ext_left = 0, ext_right = 0, ext_top = 0, ext_bottom = 0;
};

// The creation properties that decide a surface's layout (0: derive it).
struct Props {
  uint64_t width, height, bytes_per_row, alloc_size;
  uint32_t pixel_format, plane_count, cache_mode;
  uint16_t bytes_per_element;
  uint8_t element_width, element_height;
  Plane planes[4];
  uint64_t offset = 0;  // IOSurfaceOffset: byte offset of visible pixel (0, 0) for single-plane surfaces
};

// Derives missing stride/size fields and checks that explicit strides and sizes hold every row's elements.
bool layout(Props& p);

// A surface's bulk attachments (colour description, alpha, ...): every client reads them from the
// surface's shared state page. Puts those of `changed` (IOSurface.framework's mask) from `from`,
// which has the first `have` bytes of them, into the ones at `at`; with no `from` takes them away,
// which leaves zeros.
constexpr uint64_t kBulkAttachments = 0x84;
void set_bulk_attachments(uint8_t* at, const uint8_t* from, uint64_t have, uint64_t changed);

// Creates the shared table (first process, before any fork).
void init();
// Forgets this process's mappings (exec: the address space is gone).
void reset();
// Keep this process's local mapping table stable across the host fork.
void before_fork();
void after_fork(bool child);
// In a fork's child: a lock a thread of the parent's held is not held here.
void reset_after_fork();
// Releases orphaned mappings captured across fork once VM and memobj locks are reset.
void finish_fork_cleanup();
void port_gone(uint32_t id);

// A user-client method (io_connect_method on IOSurfaceRoot). props is set for selector 0.
// Returns an IOReturn; struct_out is resized to the bytes produced.
int32_t method(uint32_t selector, const std::vector<uint64_t>& in, const std::string& struct_in,
               const Props* props, std::vector<uint64_t>& out, std::vector<uint8_t>& struct_out);

// iokit_user_client_trap on IOSurfaceRoot: index and its arguments. Returns an IOReturn.
uint64_t trap(uint32_t index, const uint64_t* p);

// For the framebuffer: takes a reference to the surface (as the display does to the
// buffer it shows) and gives its layout and its pixels in this process, which stay mapped
// until unhold. False if there is no such surface.
bool hold(uint32_t id, Props* layout, void** base);
void unhold(uint32_t id);

// For the GPU (the bundle's ask for a surface's block in place): where the pixels of surface
// `id`, which this process maps at `base` and asks `length` bytes of, lie in the surface RAM,
// as whole pages. False for a surface that lies in none, or is not that. The surface's CPU
// locks go to the GPU's host from here on. On success call registration_done
// when the exchange ends, including on failure.
bool pages_for_gpu(uint32_t id, uint64_t base, uint64_t length, uint64_t* at, uint64_t* pages_length);
// Complete the pin taken by pages_for_gpu. If a submitted call lost its
// reply, the shared range must also outlive that GPU client.
void registration_done(uint32_t id, uint64_t unconfirmed_client);
// A locked pixel range already mapped by this process. Unlike pages_for_gpu
// this is a CPU write, and must not mark the surface as GPU-backed.
bool ram_pixels(uint32_t id, uint64_t base, uint64_t length, uint64_t* at);
// Before this process reads the pixels of surface `id` without a lock of the client's (the
// panel link's scan of the front buffer): they hold what the GPU drew.
void cpu_reads(uint32_t id);
// Before this process writes the pixels of surface `id` without a lock of the client's (the
// scaler's copy into it): the GPU reads them at its next use, and the seed changes as at a
// writer's unlock.
void cpu_writes(uint32_t id);

// The screen encoder's view of a surface (kernel/vt_bridge.h). The adapter the firmware
// carries wraps the frame it is about to compress in a scope: an arm, then the encode, then
// the check that what it handed over was the picture it meant.
//
// carplay_token names the surface holding the frame at these plane addresses, or 0 when the
// GPU's own frames cannot be encoded here: the caller then reads the guest's planes and the
// app encodes those. carplay_encoded records that a token's frame was delivered, so the next
// frame knows whether it may build on it. carplay_fallback says whether the pixels at `y` can
// be read at all (a surface the GPU is working on in place cannot). ram_planes gives the host
// addresses of a surface's planes for a copy-free read, and reports false when it has none,
// which leaves the caller copying from the guest's own planes.
uint64_t carplay_token(uint64_t y, uint64_t uv, uint64_t y_stride, uint64_t uv_stride);

// The seed of the surface holding the frame at this plane address. A copy whose seed changes
// underneath it holds half of two pictures - what a tear looks like from inside.
bool frame_seed(uint64_t addr, uint64_t* seed);
// The frame's pixels, held from before the encoder's copy until after it: a second look that
// differs from the first means the surface was drawn into while the frame was read.
void frame_shadow(uint64_t y, uint64_t stride, uint64_t height);
void frame_moved(uint64_t y, uint64_t stride, uint64_t height);
// One file a frame, a quarter size, when vtdump/on asks for it: the picture as the encoder got it.
void frame_dump(uint64_t y, uint64_t stride, uint64_t height);
void carplay_encoded(uint64_t token);
bool carplay_fallback(uint64_t y);
bool carplay_scope(uint64_t mode);
bool ram_planes(uint64_t y, uint64_t y_bytes, uint64_t uv, uint64_t uv_bytes, int* fd,
                uint64_t* y_at, uint64_t* uv_at);

// When the car's last contact arrived on the host's clock, in nanoseconds. The contact arrives
// in the process that receives the session and the frame that shows it is encoded in the one
// that composites, so the two share it here: a touch that takes long to appear is either slow
// to be drawn or slow to be encoded, and this says which.
void note_touch(uint64_t host_ns);
uint64_t last_touch();

// The size of the picture the guest is encoding for the car. The head unit maps its contacts into
// the frame it was sent rather than into the range its HID descriptor declares, and the two need
// not agree, so a contact has to be read in the picture's units.
inline std::atomic<uint32_t> screen_width{0}, screen_height{0};
inline bool screen_size(uint32_t* w, uint32_t* h) {
  const uint32_t cw = screen_width.load(std::memory_order_relaxed);
  const uint32_t ch = screen_height.load(std::memory_order_relaxed);
  if (!cw || !ch) return false;
  *w = cw;
  *h = ch;
  return true;
}

}  // namespace idroid::iosurface
