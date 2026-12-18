// SPDX-License-Identifier: GPL-3.0-or-later
// Screen encoder adapter. The function signatures and buffer layouts follow
// the public CoreVideo, CoreMedia and VideoToolbox C interfaces. Function and
// constant addresses are from the 24B156 shared cache export tries. The last
// argument is the refCon supplied to VTCompressionSessionCreate by this one
// screen-streaming caller; its normal infoFlagsOut argument is NULL.
typedef unsigned long Size;
typedef void *Ref;
typedef struct { long value; int scale; unsigned flags; long epoch; } Time;
typedef struct { Time duration, pts, dts; } Timing;
typedef struct {
    Ref session;
    Size width, height, y_stride, uv_stride;
    Ref y, uv;
    long pts_us;
    unsigned force, idr;
    Size bytes, sps_len, pps_len;
    unsigned char sps[1024], pps[1024];
} Frame;
_Static_assert(sizeof(Frame) == 2144, "vt_bridge.h ABI");

#define API(ret, addr, ...) ((ret (*)(__VA_ARGS__))(Size)(addr))
#define KEY(addr) (*(Ref *)(Size)(addr))
#define RELEASE(ref) API(void, 0x180601c70, Ref)(ref)

static inline __attribute__((always_inline)) long bridge(Size op, Ref data, Size n) {
    register Size x0 __asm__("x0") = op;
    register Ref x1 __asm__("x1") = data;
    register Size x2 __asm__("x2") = n;
    register Size nr __asm__("x16") = 0x7f10;
    __asm__ volatile("svc #0x80" : "+r"(x0), "+r"(x1) : "r"(x2), "r"(nr) : "memory", "cc");
    return (long)x0;
}

int vt_screen_encode(Ref session, Ref image, Time pts, Time duration, Ref options, Ref source, Ref context) {
    Frame f;
    Ref block = 0, format = 0, sample = 0;
    if (!image || !context || API(unsigned, 0x1b0f1abc0, Ref)(image) != 0x34323066)
        goto software;
    f.session = session;
    f.width = API(Size, 0x1b0f2107c, Ref)(image);
    f.height = API(Size, 0x1b0f210d4, Ref)(image);
    // ForceKeyFrame holds a CFBoolean: the caller asks for a keyframe only when it reads
    // true. Testing the looked-up object itself keeps kCFBooleanFalse from asking too.
    Ref request = options ? API(Ref, 0x180644f44, Ref, Ref)(options, KEY(0x1e0a16970)) : 0;
    f.force = request == KEY(0x1e01940c8);
    f.pts_us = pts.scale > 0 ? (pts.value / pts.scale) * 1000000 +
        (pts.value % pts.scale) * 1000000 / pts.scale : 0;
    // Scope the optional snapshot read to this lock on this thread. Older
    // kernels reject op 3 and still provide an ordinary CPU-readable image.
    int special = !bridge(3, image, 1);
    if (API(int, 0x1b0f320e0, Ref, Size)(image, 1)) {
        if (special) bridge(3, image, 0);
        goto software;
    }
    f.y = API(Ref, 0x1b0f31e30, Ref, Size)(image, 0);
    f.uv = API(Ref, 0x1b0f31e30, Ref, Size)(image, 1);
    f.y_stride = API(Size, 0x1b0f3281c, Ref, Size)(image, 0);
    f.uv_stride = API(Size, 0x1b0f3281c, Ref, Size)(image, 1);
    long result = bridge(0, &f, sizeof(f));
    if (special) bridge(3, image, result ? 0 : 2);
    API(int, 0x1b0f32164, Ref, Size)(image, 1);
    if (result) goto software;

    // Have CoreMedia allocate and own the packet. The second syscall copies
    // just this access unit, without a maximum-size allocation on every frame.
    if (API(int, 0x18eeb9704, Ref, Ref, Size, Ref, Ref, Size, Size, unsigned, Ref *)
            (0, 0, f.bytes, 0, 0, 0, f.bytes, 1, &block)) goto fail;
    Ref address;
    if (API(int, 0x18eeb9ae8, Ref, Size, Size *, Size *, Ref *)(block, 0, 0, 0, &address) ||
        bridge(1, address, f.bytes)) goto fail;
    Ref sets[] = { f.sps, f.pps };
    Size sizes[] = { f.sps_len, f.pps_len };
    if (API(int, 0x18f054424, Ref, Size, Ref *, Size *, int, Ref *)
            (0, 2, sets, sizes, 4, &format)) goto fail;
    Timing timing = { duration, pts, pts }; // no reordering
    if (API(int, 0x18eec8bd4, Ref, Ref, Ref, long, long, Timing *, long, Size *, Ref *)
            (0, block, format, 1, 1, &timing, 1, &f.bytes, &sample)) goto fail;
    if (!f.idr) {
        Ref array = API(Ref, 0x18eecdc20, Ref, unsigned char)(sample, 1);
        Ref attrs = array ? API(Ref, 0x180621120, Ref, long)(array, 0) : 0;
        if (!attrs) goto fail;
        API(void, 0x180623f54, Ref, Ref, Ref)(attrs, KEY(0x1e0a1cf00), KEY(0x1e01940c8));
    }
    // 24B156 screen stream's VTCompressionOutputCallback. Synchronous
    // delivery keeps source and timing alive for the entire callback.
    API(void, 0x1974700e0, Ref, Ref, int, unsigned, Ref)(context, source, 0, 0, sample);
    RELEASE(sample);
    RELEASE(format);
    RELEASE(block);
    return 0;
fail:
    bridge(2, session, sample ? 4 : format ? 3 : block ? 2 : 1);
    if (sample) RELEASE(sample);
    if (format) RELEASE(format);
    if (block) RELEASE(block);
software: {
    int status = API(int, 0x18e948918, Ref, Ref, Time, Time, Ref, Ref, Ref)
        (session, image, pts, duration, options, source, 0);
    // The screen producer only has two slots. On software submission,
    // finish through this PTS before another frame can consume the pool.
    // The synchronous hardware callback has no pending VT work. Preserve
    // EncodeFrame's status: once submitted, only the callback owns source.
    if (!status) API(int, 0x19811e0a0, Ref, Time)(session, pts); // CompleteFrames
    return status;
}
}
