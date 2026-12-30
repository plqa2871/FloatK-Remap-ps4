// fkd: مساعد C++ لتطبيق FloatingK. يشتغل بصلاحية root أو shell.
// كل شي حساس للتوقيت أو متكرر ينفّذ هنا بدل JVM:
//  - تكرار إطارات أحداث إدخال جاهزة (auto click) بدقة عالية
//  - مراقبة اللمس الخام (لمس الزر وانت ماسك اللعبة، تمرير اللمس، الانزلاق على الزر)
//  - تسجيل لمسات الإصبع
//  - مربع تتبع يحاكي الماوس أو الأنالوج
//
// البروتوكول: أوامر نصية (سطر لكل أمر) عبر stdin، والردود سطر عبر stdout.
//   PING                                        -> OK
//   PREC <spin_us> <rt 0|1>                     -> OK   (دقة التوقيت: تدوير نشط قبل الموعد + أولوية realtime)
//   OPEN <path>                                 -> OK <handle>
//   WRITE <handle> <hex>                        -> OK
//   LOOP <id> <interval_us> <n> {<off_us> <handle> <release 0|1> <hex>} * n   -> OK
//   LB <id> <interval_us> / LA <off_us> <handle> <release> <hex> / LE         -> OK  (نفس LOOP بس على أسطر)
//   STOP <id> | STOPALL                         -> OK   (يرفع الأصابع/الأزرار النازلة قبل ما يوقف)
//   WATCH <path> <n> {<id> <x0> <y0> <x1> <y1> <flags>} * n -> OK
//        flags: 1 = تمرير اللمس (يبلغ حتى لو إصبع واحد)، 2 = انزلاق (إصبع داخل يدخل المستطيل)
//        يرسل: "HIT D <id> <kind>" و "HIT U <id> <kind>"  (kind: 0 إصبع ثاني، 1 تمرير، 2 انزلاق)
//   UNWATCH
//   REC <path> / RECSTOP                        -> يرد "REC <n>" ثم n سطر "F <dt_us> t,c,v t,c,v ..." ثم "RECEND"
//   PADM <id> <touch> <out> <x0> <y0> <x1> <y1> <a> <b> <c> <d> <click>     -> OK   (ماوس)
//   PADS <id> <touch> <out> <x0> <y0> <x1> <y1> <codeX> <codeY> <min> <max> <invY> -> OK (أنالوج)
//   PADT <id> <touch> <out> <x0> <y0> <x1> <y1> <ax> <ay> <zx0> <zy0> <zx1> <zy1> <gx> <gy> <vslot> -> OK
//        مربع كاميرا (يحاكي الجيروسكوب باللمس): حركة إصبعك داخل المربع تحرك إصبع افتراضي على نقطة الكاميرا (ax,ay)
//        داخل المنطقة (zx0..zy1)؛ لو وصل الحد يرفعه ويعيد وضعه (دوران لا نهائي). حركة الجوال الحقيقية تبقى شغّالة.
//   PADG <id> <touch> <fifo> <x0> <y0> <x1> <y1> <gx> <gy> -> OK
//        مربع جيروسكوب حقيقي: يكتب "G wx wy wz" كل 10ms في FIFO (يقرأه حاقن الحساسات).
//   PADSTOP <id> | PADSTOPALL
//   LEARN <path> <timeout_ms>                   -> "LEARNED KEY|ABS|REL <code>" أو ERR (اضغط زر على الجهاز)
//   RMB / RMS <path> <grab> / RMR <TYPE> ... / RME <touchPath|-> / RMSTOP   (ريماب: تحويل أزرار الأجهزة)
//        K2K <src> <code> <outHandle> <outCode>                  زر -> زر في جهاز افتراضي
//        K2T <src> <code> <slot> <x> <y>                         زر -> ضغطة لمس (مثبّتة)
//        A2A <src> <axis> <outHandle> <outAxis> <omin> <omax> <inv>   محور -> محور
//        KS  <src> <up> <left> <down> <right> <slot> <cx> <cy> <R> <m00 m01 m10 m11>   4 أزرار -> جويستك لمس (R بالبكسل، المصفوفة تحوّل اتجاه الشاشة للخام)
//        AS  <src> <axX> <axY> <slot> <cx> <cy> <R> <invY> <m00 m01 m10 m11>           محورين -> جويستك لمس
//        RC  <src> <relX> <relY> <slot> <ax> <ay> <zx0> <zy0> <zx1> <zy1> <gain> <damp> <ccx> <ccy> <slowR> <slowF> <maxX> <maxY> <m00 m01 m10 m11>   ماوس -> كاميرا
//        AC  (نفس RC) أنالوج يمين -> كاميرا
//   QUIT
// عند إغلاق stdin (التطبيق مات) نوقف كل شي ونرفع كل شي ثم نخرج.

#include <array>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <linux/input.h>
#include <map>
#include <memory>
#include <mutex>
#include <poll.h>
#include <sys/ioctl.h>
#include <pthread.h>
#include <sched.h>
#include <sstream>
#include <string>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <vector>

static const int MAX_HANDLES = 64;
static std::atomic<int> g_fds[MAX_HANDLES];
static int g_nfds = 0;
static std::atomic<int> g_spin_us{150};
static std::atomic<int> g_rt{1};

static int64_t now_ns() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static bool write_all(int fd, const void* data, size_t len) {
    ssize_t r;
    do {
        r = write(fd, data, len);
    } while (r < 0 && errno == EINTR);
    return r == (ssize_t)len;
}

static bool write_all(int fd, const std::vector<uint8_t>& b) { return write_all(fd, b.data(), b.size()); }

// أولوية عالية وتقليل تأخر المؤقت لخيوط التوقيت (أفضل جهد، نتجاهل الفشل)
static void tune_thread() {
    prctl(PR_SET_TIMERSLACK, 1UL, 0UL, 0UL, 0UL);
    if (g_rt.load()) {
        struct sched_param sp;
        memset(&sp, 0, sizeof(sp));
        sp.sched_priority = 3;
        if (sched_setscheduler(0, SCHED_FIFO, &sp) != 0) setpriority(PRIO_PROCESS, 0, -8);
    }
}

static std::mutex g_out_mu;
static void reply(const std::string& s) {
    std::lock_guard<std::mutex> lk(g_out_mu);
    fputs(s.c_str(), stdout);
    fputc('\n', stdout);
    fflush(stdout);
}

// ---------------------------------------------------------------- تكرار الإطارات
struct Entry {
    int64_t off_us;
    int handle;
    bool release;
    std::vector<uint8_t> bytes;
};

struct Loop {
    int id = 0;
    int64_t interval_us = 100000;
    std::vector<Entry> entries;
    bool stop = false;
    std::atomic<bool> stop_flag{false};
    pthread_mutex_t mu;
    pthread_cond_t cv;
    std::thread th;

    Loop() {
        pthread_mutex_init(&mu, nullptr);
        pthread_condattr_t at;
        pthread_condattr_init(&at);
        pthread_condattr_setclock(&at, CLOCK_MONOTONIC);
        pthread_cond_init(&cv, &at);
        pthread_condattr_destroy(&at);
    }
    ~Loop() {
        pthread_cond_destroy(&cv);
        pthread_mutex_destroy(&mu);
    }

    // نوم تقريبي لين قبل الموعد بـ spin ثم تدوير نشط قصير: دقة بالميكرو ثانية بدون استهلاك يذكر
    bool sleep_until(int64_t abs_ns) {
        int64_t coarse = abs_ns - (int64_t)g_spin_us.load() * 1000LL;
        pthread_mutex_lock(&mu);
        while (!stop) {
            if (now_ns() >= coarse) break;
            timespec ts;
            ts.tv_sec = coarse / 1000000000LL;
            ts.tv_nsec = coarse % 1000000000LL;
            int r = pthread_cond_timedwait(&cv, &mu, &ts);
            if (r == ETIMEDOUT) break;
        }
        bool stopped = stop;
        pthread_mutex_unlock(&mu);
        if (stopped) return false;
        while (now_ns() < abs_ns) {
            if (stop_flag.load(std::memory_order_relaxed)) return false;
        }
        return true;
    }

    void request_stop() {
        pthread_mutex_lock(&mu);
        stop = true;
        stop_flag.store(true);
        pthread_cond_signal(&cv);
        pthread_mutex_unlock(&mu);
    }

    void run() {
        tune_thread();
        int64_t base = now_ns();
        for (;;) {
            size_t i = 0;
            for (; i < entries.size(); ++i) {
                const Entry& e = entries[i];
                if (!sleep_until(base + e.off_us * 1000LL)) break;
                int fd = g_fds[e.handle].load();
                if (fd >= 0) write_all(fd, e.bytes);
            }
            if (i < entries.size()) {
                // انوقف أثناء الدورة: نرفع كل شي لسا نازل (أحداث release فقط)
                for (; i < entries.size(); ++i) {
                    if (entries[i].release) {
                        int fd = g_fds[entries[i].handle].load();
                        if (fd >= 0) write_all(fd, entries[i].bytes);
                    }
                }
                return;
            }
            int64_t next = base + interval_us * 1000LL;
            int64_t n = now_ns();
            base = next < n ? n : next;
            if (stop_flag.load()) return;
        }
    }
};

static std::map<int, std::unique_ptr<Loop>> g_loops;
static std::unique_ptr<Loop> g_pending;

static void stop_loop(int id) {
    auto it = g_loops.find(id);
    if (it == g_loops.end()) return;
    it->second->request_stop();
    if (it->second->th.joinable()) it->second->th.join();
    g_loops.erase(it);
}

static void stop_all_loops() {
    std::vector<int> ids;
    for (auto& kv : g_loops) ids.push_back(kv.first);
    for (int id : ids) stop_loop(id);
}

static void start_loop(std::unique_ptr<Loop> L) {
    stop_loop(L->id);
    Loop* raw = L.get();
    raw->th = std::thread([raw]() { raw->run(); });
    g_loops[raw->id] = std::move(L);
}

// ---------------------------------------------------------------- أدوات
static int hexval(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static bool parse_hex(const std::string& s, std::vector<uint8_t>& out) {
    if (s.size() % 2 != 0) return false;
    out.clear();
    out.reserve(s.size() / 2);
    for (size_t i = 0; i < s.size(); i += 2) {
        int a = hexval(s[i]), b = hexval(s[i + 1]);
        if (a < 0 || b < 0) return false;
        out.push_back((uint8_t)(a * 16 + b));
    }
    return true;
}

static void emit_events(int fd, const std::vector<std::array<int, 3>>& evs) {
    std::vector<struct input_event> out(evs.size());
    for (size_t i = 0; i < evs.size(); ++i) {
        memset(&out[i], 0, sizeof(struct input_event));
        out[i].type = (uint16_t)evs[i][0];
        out[i].code = (uint16_t)evs[i][1];
        out[i].value = evs[i][2];
    }
    write_all(fd, out.data(), out.size() * sizeof(struct input_event));
}

// قراءة أحداث جهاز مع إيقاف عبر pipe
struct Reader {
    int fd = -1;
    int stop_pipe[2] = {-1, -1};

    bool open_dev(const std::string& path) {
        fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) return false;
        if (pipe2(stop_pipe, O_CLOEXEC) != 0) {
            close(fd);
            fd = -1;
            return false;
        }
        return true;
    }
    // 1 = حدث، 0 = إيقاف/انتهى، 2 = انتهت المهلة
    int next(struct input_event* ev, int timeout_ms = -1) {
        struct pollfd pfd[2];
        pfd[0].fd = fd;
        pfd[0].events = POLLIN;
        pfd[1].fd = stop_pipe[0];
        pfd[1].events = POLLIN;
        for (;;) {
            int r = poll(pfd, 2, timeout_ms);
            if (r < 0) {
                if (errno == EINTR) continue;
                return 0;
            }
            if (r == 0) return 2;
            if (pfd[1].revents) return 0;
            if (pfd[0].revents & (POLLERR | POLLHUP | POLLNVAL)) return 0;
            if (!(pfd[0].revents & POLLIN)) continue;
            ssize_t n = read(fd, ev, sizeof(*ev));
            if (n == (ssize_t)sizeof(*ev)) return 1;
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            return 0;
        }
    }
    void signal_stop() {
        char c = 1;
        ssize_t w = write(stop_pipe[1], &c, 1);
        (void)w;
    }
    void close_all() {
        if (fd >= 0) close(fd);
        if (stop_pipe[0] >= 0) close(stop_pipe[0]);
        if (stop_pipe[1] >= 0) close(stop_pipe[1]);
        fd = stop_pipe[0] = stop_pipe[1] = -1;
    }
};

// ---------------------------------------------------------------- مراقب اللمس
struct Rect {
    int id, x0, y0, x1, y1, flags;
};

struct Watcher {
    Reader rd;
    std::vector<Rect> rects;
    std::thread th;

    const Rect* hit(int x, int y) const {
        for (const Rect& r : rects)
            if (x >= r.x0 && x <= r.x1 && y >= r.y0 && y <= r.y1) return &r;
        return nullptr;
    }

    void run() {
        const int MAXS = 64;
        bool down[MAXS], started[MAXS], isnew[MAXS], rep[MAXS], movd[MAXS];
        int px[MAXS], py[MAXS], cur[MAXS], kind[MAXS];
        for (int i = 0; i < MAXS; ++i) {
            down[i] = started[i] = isnew[i] = rep[i] = movd[i] = false;
            px[i] = py[i] = 0;
            cur[i] = -1;
            kind[i] = 0;
        }
        int slot = 0;
        struct input_event ev;
        while (rd.next(&ev)) {
            if (ev.type == EV_ABS) {
                switch (ev.code) {
                    case ABS_MT_SLOT:
                        if (ev.value >= 0 && ev.value < MAXS) slot = ev.value;
                        break;
                    case ABS_MT_TRACKING_ID:
                        if (ev.value < 0) {
                            down[slot] = false;
                        } else {
                            if (!down[slot]) isnew[slot] = true;
                            down[slot] = true;
                        }
                        break;
                    case ABS_MT_POSITION_X: px[slot] = ev.value; movd[slot] = true; break;
                    case ABS_MT_POSITION_Y: py[slot] = ev.value; movd[slot] = true; break;
                    default: break;
                }
            } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                for (int s = 0; s < MAXS; ++s) {
                    if (down[s] && isnew[s]) {
                        isnew[s] = false;
                        movd[s] = false;
                        int others = 0;
                        for (int t = 0; t < MAXS; ++t)
                            if (t != s && down[t] && started[t]) others++;
                        started[s] = true;
                        rep[s] = false;
                        const Rect* r = hit(px[s], py[s]);
                        cur[s] = r ? r->id : -1;
                        if (r && (others > 0 || (r->flags & 1))) {
                            rep[s] = true;
                            kind[s] = (r->flags & 1) ? 1 : 0;
                            reply("HIT D " + std::to_string(r->id) + " " + std::to_string(kind[s]));
                        }
                    } else if (down[s] && started[s] && movd[s]) {
                        movd[s] = false;
                        const Rect* r = hit(px[s], py[s]);
                        int nid = r ? r->id : -1;
                        if (nid != cur[s]) {
                            // خرج من مستطيل: نرفع. دخل مستطيل فيه انزلاق: نضغط
                            if (rep[s] && cur[s] >= 0) {
                                reply("HIT U " + std::to_string(cur[s]) + " " + std::to_string(kind[s]));
                                rep[s] = false;
                            }
                            cur[s] = nid;
                            if (r && (r->flags & 2)) {
                                rep[s] = true;
                                kind[s] = 2;
                                reply("HIT D " + std::to_string(r->id) + " 2");
                            }
                        }
                    }
                    if (!down[s] && started[s]) {
                        started[s] = false;
                        if (rep[s] && cur[s] >= 0) {
                            reply("HIT U " + std::to_string(cur[s]) + " " + std::to_string(kind[s]));
                        }
                        rep[s] = false;
                        cur[s] = -1;
                    }
                }
            }
        }
    }
};

static std::unique_ptr<Watcher> g_watcher;

static void stop_watch() {
    if (!g_watcher) return;
    g_watcher->rd.signal_stop();
    if (g_watcher->th.joinable()) g_watcher->th.join();
    g_watcher->rd.close_all();
    g_watcher.reset();
}

// ---------------------------------------------------------------- تسجيل اللمس
struct RecFrame {
    int64_t dt_us;
    std::vector<std::array<int, 3>> evs;
};

struct Recorder {
    Reader rd;
    std::thread th;
    std::vector<RecFrame> frames;
    std::vector<std::array<int, 3>> cur;
    int64_t t0 = -1;

    void run() {
        struct input_event ev;
        while (rd.next(&ev)) {
            if (ev.type == EV_ABS) {
                cur.push_back({(int)ev.type, (int)ev.code, ev.value});
            } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                int64_t t = (int64_t)ev.time.tv_sec * 1000000LL + ev.time.tv_usec;
                if (cur.empty()) continue;
                if (t0 < 0) t0 = t;
                if (frames.size() < 40000) {
                    RecFrame f;
                    f.dt_us = t - t0;
                    f.evs = cur;
                    f.evs.push_back({EV_SYN, SYN_REPORT, 0});
                    frames.push_back(std::move(f));
                }
                cur.clear();
            }
        }
    }
};

static std::unique_ptr<Recorder> g_rec;

// ---------------------------------------------------------------- مربع التتبع (ماوس / أنالوج)
struct Pad {
    int id = 0;
    int mode = 0;  // 0 ماوس، 1 أنالوج
    Reader rd;
    int ofd = -1;
    int x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    float a = 1, b = 0, c = 0, d = 1;
    int click = 0;
    int codeX = 0, codeY = 0, vmin = 0, vmax = 0, invY = 0;
    // كاميرا / جيروسكوب
    int ax = 0, ay = 0, zx0 = 0, zy0 = 0, zx1 = 0, zy1 = 0, vslot = 0;
    float gx = 1, gy = 1;
    std::thread th;

    // إصبع افتراضي للكاميرا: نكتب على نفس جهاز اللمس بنقطة (slot) محجوزة
    void vf_down(int& tid, int x, int y) {
        tid = tid >= 65000 ? 62000 : tid + 1;
        emit_events(ofd, {{EV_ABS, ABS_MT_SLOT, vslot}, {EV_ABS, ABS_MT_TRACKING_ID, tid},
                          {EV_ABS, ABS_MT_POSITION_X, x}, {EV_ABS, ABS_MT_POSITION_Y, y},
                          {EV_ABS, ABS_MT_TOUCH_MAJOR, 6}, {EV_ABS, ABS_MT_PRESSURE, 80},
                          {EV_SYN, SYN_REPORT, 0}});
    }
    void vf_move(int x, int y) {
        emit_events(ofd, {{EV_ABS, ABS_MT_SLOT, vslot}, {EV_ABS, ABS_MT_POSITION_X, x},
                          {EV_ABS, ABS_MT_POSITION_Y, y}, {EV_SYN, SYN_REPORT, 0}});
    }
    void vf_up() {
        emit_events(ofd, {{EV_ABS, ABS_MT_SLOT, vslot}, {EV_ABS, ABS_MT_TRACKING_ID, -1},
                          {EV_SYN, SYN_REPORT, 0}});
    }

    // مربع كاميرا (mode 2) ومربع جيروسكوب (mode 3): نتابع إصبعك داخل المربع ونحوّل حركته
    void run_motion() {
        tune_thread();
        const int MAXS = 64;
        bool down[MAXS], isnew[MAXS], owner[MAXS], movd[MAXS];
        int px[MAXS], py[MAXS], lx[MAXS], ly[MAXS];
        for (int i = 0; i < MAXS; ++i) {
            down[i] = isnew[i] = owner[i] = movd[i] = false;
            px[i] = py[i] = lx[i] = ly[i] = 0;
        }
        int slot = 0, tid = 62000;
        bool vdown = false, gyro_active = false;
        float vx = ax, vy = ay, accx = 0, accy = 0;
        int64_t last = now_ns();
        struct input_event ev;
        for (;;) {
            int r = rd.next(&ev, mode == 3 ? 10 : -1);
            if (r == 0) break;
            if (r == 1 && ev.type == EV_ABS) {
                switch (ev.code) {
                    case ABS_MT_SLOT:
                        if (ev.value >= 0 && ev.value < MAXS) slot = ev.value;
                        break;
                    case ABS_MT_TRACKING_ID:
                        if (slot == vslot && mode == 2) break;  // إصبعنا الافتراضي: نتجاهله
                        if (ev.value < 0) {
                            if (owner[slot]) {
                                owner[slot] = false;
                                if (mode == 2 && vdown) {
                                    vf_up();
                                    vdown = false;
                                }
                            }
                            down[slot] = false;
                        } else {
                            if (!down[slot]) isnew[slot] = true;
                            down[slot] = true;
                        }
                        break;
                    case ABS_MT_POSITION_X: if (!(mode == 2 && slot == vslot)) { px[slot] = ev.value; movd[slot] = true; } break;
                    case ABS_MT_POSITION_Y: if (!(mode == 2 && slot == vslot)) { py[slot] = ev.value; movd[slot] = true; } break;
                    default: break;
                }
            } else if (r == 1 && ev.type == EV_SYN && ev.code == SYN_REPORT) {
                for (int s = 0; s < MAXS; ++s) {
                    if (down[s] && isnew[s]) {
                        isnew[s] = false;
                        if (!(mode == 2 && s == vslot) && px[s] >= x0 && px[s] <= x1 && py[s] >= y0 && py[s] <= y1) {
                            owner[s] = true;
                            lx[s] = px[s];
                            ly[s] = py[s];
                        }
                    }
                    if (down[s] && owner[s] && movd[s]) {
                        movd[s] = false;
                        int dRX = px[s] - lx[s], dRY = py[s] - ly[s];
                        lx[s] = px[s];
                        ly[s] = py[s];
                        if (mode == 3) {
                            accx += dRX;
                            accy += dRY;
                            gyro_active = true;
                        } else {
                            if (!vdown) {
                                vx = ax;
                                vy = ay;
                                vf_down(tid, ax, ay);
                                vdown = true;
                            }
                            vx += dRX * gx;
                            vy += dRY * gy;
                            if (vx < zx0 || vx > zx1 || vy < zy0 || vy > zy1) {
                                // وصلنا حد المنطقة: نرفع ونعيد الإصبع لنقطة الكاميرا ونكمل
                                vf_up();
                                vx = ax;
                                vy = ay;
                                vf_down(tid, ax, ay);
                            } else {
                                vf_move((int)vx, (int)vy);
                            }
                        }
                    }
                }
            }
            if (mode == 3) {
                int64_t n = now_ns();
                if (n - last >= 10000000LL) {
                    float dt = (float)(n - last) / 1e9f;
                    bool any = false;
                    for (int s = 0; s < MAXS; ++s) if (owner[s] && down[s]) any = true;
                    if (any || gyro_active) {
                        // إصبعك نازل: نرسل السرعة. رفعته: نرسل صفر مرة وحدة (عشان آخر قيمة عند اللعبة تكون صفر)
                        float wy = any ? accx * gx / dt : 0.0f;   // أفقي = دوران حول المحور الرأسي
                        float wx = any ? accy * gy / dt : 0.0f;
                        char line[96];
                        int len = snprintf(line, sizeof(line), "G %.4f %.4f %.4f\n", wx, wy, 0.0f);
                        write_all(ofd, line, (size_t)len);
                        gyro_active = any;
                    }
                    accx = accy = 0;
                    last = n;
                }
            }
        }
        if (mode == 2 && vdown) vf_up();
    }

    void run() {
        if (mode == 2 || mode == 3) {
            run_motion();
            return;
        }
        tune_thread();
        const int MAXS = 64;
        bool down[MAXS], isnew[MAXS], owner[MAXS], movd[MAXS];
        int px[MAXS], py[MAXS], lx[MAXS], ly[MAXS], moved_total[MAXS];
        int64_t t_down[MAXS];
        for (int i = 0; i < MAXS; ++i) {
            down[i] = isnew[i] = owner[i] = movd[i] = false;
            px[i] = py[i] = lx[i] = ly[i] = moved_total[i] = 0;
            t_down[i] = 0;
        }
        float accx = 0, accy = 0;
        int slot = 0;
        int stick_owner = -1;
        int lastvx = (vmin + vmax) / 2, lastvy = lastvx;
        struct input_event ev;
        while (rd.next(&ev)) {
            if (ev.type == EV_ABS) {
                switch (ev.code) {
                    case ABS_MT_SLOT:
                        if (ev.value >= 0 && ev.value < MAXS) slot = ev.value;
                        break;
                    case ABS_MT_TRACKING_ID:
                        if (ev.value < 0) {
                            if (owner[slot] && mode == 0 && click && moved_total[slot] < 40 &&
                                (now_ns() - t_down[slot]) < 180000000LL) {
                                emit_events(ofd, {{EV_KEY, BTN_LEFT, 1}, {EV_SYN, SYN_REPORT, 0}});
                                emit_events(ofd, {{EV_KEY, BTN_LEFT, 0}, {EV_SYN, SYN_REPORT, 0}});
                            }
                            if (mode == 1 && stick_owner == slot) {
                                int center = (vmin + vmax) / 2;
                                emit_events(ofd, {{EV_ABS, codeX, center}, {EV_ABS, codeY, center}, {EV_SYN, SYN_REPORT, 0}});
                                lastvx = lastvy = center;
                                stick_owner = -1;
                            }
                            down[slot] = false;
                            owner[slot] = false;
                        } else {
                            if (!down[slot]) isnew[slot] = true;
                            down[slot] = true;
                        }
                        break;
                    case ABS_MT_POSITION_X: px[slot] = ev.value; movd[slot] = true; break;
                    case ABS_MT_POSITION_Y: py[slot] = ev.value; movd[slot] = true; break;
                    default: break;
                }
            } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                for (int s = 0; s < MAXS; ++s) {
                    if (down[s] && isnew[s]) {
                        isnew[s] = false;
                        if (px[s] >= x0 && px[s] <= x1 && py[s] >= y0 && py[s] <= y1) {
                            if (mode == 0 || stick_owner < 0) {
                                owner[s] = true;
                                if (mode == 1) stick_owner = s;
                                lx[s] = px[s];
                                ly[s] = py[s];
                                moved_total[s] = 0;
                                t_down[s] = now_ns();
                            }
                        }
                    }
                    if (down[s] && owner[s] && movd[s]) {
                        movd[s] = false;
                        if (mode == 0) {
                            int dRX = px[s] - lx[s], dRY = py[s] - ly[s];
                            lx[s] = px[s];
                            ly[s] = py[s];
                            moved_total[s] += std::abs(dRX) + std::abs(dRY);
                            accx += a * dRX + b * dRY;
                            accy += c * dRX + d * dRY;
                            int ix = (int)accx, iy = (int)accy;
                            accx -= ix;
                            accy -= iy;
                            if (ix != 0 || iy != 0) {
                                std::vector<std::array<int, 3>> evs;
                                if (ix) evs.push_back({EV_REL, REL_X, ix});
                                if (iy) evs.push_back({EV_REL, REL_Y, iy});
                                evs.push_back({EV_SYN, SYN_REPORT, 0});
                                emit_events(ofd, evs);
                            }
                        } else if (stick_owner == s) {
                            float hw = (x1 - x0) / 2.0f, hh = (y1 - y0) / 2.0f;
                            float cx = x0 + hw, cy = y0 + hh;
                            float ox = hw > 0 ? (px[s] - cx) / hw : 0;
                            float oy = hh > 0 ? (py[s] - cy) / hh : 0;
                            ox = std::fmax(-1.f, std::fmin(1.f, ox));
                            oy = std::fmax(-1.f, std::fmin(1.f, oy));
                            if (invY) oy = -oy;
                            int center = (vmin + vmax) / 2;
                            int vx = center + (int)(ox * (vmax - center));
                            int vy = center + (int)(oy * (vmax - center));
                            if (vx != lastvx || vy != lastvy) {
                                emit_events(ofd, {{EV_ABS, codeX, vx}, {EV_ABS, codeY, vy}, {EV_SYN, SYN_REPORT, 0}});
                                lastvx = vx;
                                lastvy = vy;
                            }
                        }
                    }
                }
            }
        }
    }
};

static std::map<int, std::unique_ptr<Pad>> g_pads;

static void stop_pad(int id) {
    auto it = g_pads.find(id);
    if (it == g_pads.end()) return;
    it->second->rd.signal_stop();
    if (it->second->th.joinable()) it->second->th.join();
    it->second->rd.close_all();
    if (it->second->ofd >= 0) close(it->second->ofd);
    g_pads.erase(it);
}

static void stop_all_pads() {
    std::vector<int> ids;
    for (auto& kv : g_pads) ids.push_back(kv.first);
    for (int id : ids) stop_pad(id);
}

static void stop_remap();
static void stop_everything() {
    stop_remap();
    stop_watch();
    stop_all_pads();
    stop_all_loops();
    g_pending.reset();
    if (g_rec) {
        g_rec->rd.signal_stop();
        if (g_rec->th.joinable()) g_rec->th.join();
        g_rec->rd.close_all();
        g_rec.reset();
    }
}

// ---------------------------------------------------------------- الريماب (تحويل أزرار الأجهزة)
static std::atomic<int> g_vtid{62000};

struct VFinger {
    int slot = 0;
    int tid = 0;
    bool down = false;
    int x = 0, y = 0;
};

enum RType { R_K2K, R_K2T, R_A2A, R_KS, R_AS, R_RC, R_AC };

struct RRule {
    RType type = R_K2K;
    int src = 0;
    int c0 = 0, c1 = 0, c2 = 0, c3 = 0;   // أكواد المصدر
    int outHandle = -1, outCode = 0;
    int omin = 0, omax = 0, inv = 0;
    int smin = 0, smax = 255, smin2 = 0, smax2 = 255;
    int x = 0, y = 0, R = 150;             // نقطة اللمس / مركز الجويستك
    VFinger vf;
    bool kdown[4] = {false, false, false, false};
    int axv[2] = {0, 0};
    // كاميرا
    int ax = 0, ay = 0, zx0 = 0, zy0 = 0, zx1 = 0, zy1 = 0, maxX = 0, maxY = 0;
    float gain = 1, damp = 0, slowR = 0, slowF = 1, ccx = 0, ccy = 0;
    float px = 0, py = 0;                  // مؤشر افتراضي (للتباطؤ عند منتصف الشاشة، بوحدات الشاشة)
    float accx = 0, accy = 0;
    int64_t last_move = 0;
    float m00 = 1, m01 = 0, m10 = 0, m11 = 1;   // تحويل اتجاه الشاشة (px) إلى اتجاه اللمس الخام
};

static void abs_range(int fd, int code, int* mn, int* mx) {
    struct input_absinfo ai;
    if (ioctl(fd, EVIOCGABS(code), &ai) == 0 && ai.maximum > ai.minimum) {
        *mn = ai.minimum;
        *mx = ai.maximum;
    } else {
        *mn = 0;
        *mx = 255;
    }
}

struct Remapper {
    struct Src {
        int fd = -1;
        bool grabbed = false;
    };
    std::vector<Src> srcs;
    std::vector<RRule> rules;
    int tfd = -1;
    int stop_pipe[2] = {-1, -1};
    std::thread th;

    void vf_write(VFinger& f, int kind, int x, int y) {
        if (tfd < 0) return;
        if (kind == 0) {  // نزول
            int t = g_vtid.fetch_add(1);
            if (t >= 65000) {
                g_vtid.store(62000);
                t = 62000;
            }
            f.tid = t;
            emit_events(tfd, {{EV_ABS, ABS_MT_SLOT, f.slot}, {EV_ABS, ABS_MT_TRACKING_ID, f.tid},
                              {EV_ABS, ABS_MT_POSITION_X, x}, {EV_ABS, ABS_MT_POSITION_Y, y},
                              {EV_ABS, ABS_MT_TOUCH_MAJOR, 6}, {EV_ABS, ABS_MT_PRESSURE, 80},
                              {EV_SYN, SYN_REPORT, 0}});
            f.down = true;
        } else if (kind == 1) {  // حركة
            emit_events(tfd, {{EV_ABS, ABS_MT_SLOT, f.slot}, {EV_ABS, ABS_MT_POSITION_X, x},
                              {EV_ABS, ABS_MT_POSITION_Y, y}, {EV_SYN, SYN_REPORT, 0}});
        } else {  // رفع
            emit_events(tfd, {{EV_ABS, ABS_MT_SLOT, f.slot}, {EV_ABS, ABS_MT_TRACKING_ID, -1},
                              {EV_SYN, SYN_REPORT, 0}});
            f.down = false;
        }
        f.x = x;
        f.y = y;
    }

    void out_key(int handle, int code, int value) {
        if (handle < 0 || handle >= g_nfds) return;
        int fd = g_fds[handle].load();
        if (fd >= 0) emit_events(fd, {{EV_KEY, code, value}, {EV_SYN, SYN_REPORT, 0}});
    }

    // جويستك لمس: (nx,ny) بين -1 و 1
    void stick_update(RRule& r, float nx, float ny) {
        float m = std::sqrt(nx * nx + ny * ny);
        if (m < 0.2f) {
            if (r.vf.down) vf_write(r.vf, 2, r.vf.x, r.vf.y);
            return;
        }
        if (m > 1.f) {
            nx /= m;
            ny /= m;
        }
        float sx = nx * r.R, sy = ny * r.R;   // R بالبكسل (اتجاه الشاشة)
        int x = r.x + (int)(r.m00 * sx + r.m01 * sy), y = r.y + (int)(r.m10 * sx + r.m11 * sy);
        if (!r.vf.down) vf_write(r.vf, 0, r.x, r.y);
        vf_write(r.vf, 1, x, y);
    }

    static float norm_axis(int v, int mn, int mx) {
        float c = (mn + mx) / 2.0f, h = (mx - mn) / 2.0f;
        if (h <= 0) return 0;
        float n = (v - c) / h;
        return n < -1 ? -1 : (n > 1 ? 1 : n);
    }

    // حركة كاميرا: dx,dy بوحدات المصدر
    void cam_move(RRule& r, float dx, float dy) {
        float mag = std::sqrt(dx * dx + dy * dy);
        float k = r.gain / (1.0f + r.damp * mag * 0.05f);   // تخفيف التسارع للسرعات العالية
        float pdx = dx * k, pdy = dy * k;
        if (r.slowR > 0) {                                   // تباطؤ قرب منتصف الشاشة
            float d = std::sqrt((r.px - r.ccx) * (r.px - r.ccx) + (r.py - r.ccy) * (r.py - r.ccy));
            if (d < r.slowR) {
                pdx *= r.slowF;
                pdy *= r.slowF;
            }
        }
        r.px = std::fmax(0.f, std::fmin((float)r.maxX, r.px + pdx));
        r.py = std::fmax(0.f, std::fmin((float)r.maxY, r.py + pdy));
        if (!r.vf.down) vf_write(r.vf, 0, r.ax, r.ay);
        float vx = r.vf.x + r.m00 * pdx + r.m01 * pdy, vy = r.vf.y + r.m10 * pdx + r.m11 * pdy;
        if (vx < r.zx0 || vx > r.zx1 || vy < r.zy0 || vy > r.zy1) {
            vf_write(r.vf, 2, r.vf.x, r.vf.y);
            vf_write(r.vf, 0, r.ax, r.ay);
        } else {
            vf_write(r.vf, 1, (int)vx, (int)vy);
        }
        r.last_move = now_ns();
    }

    void on_event(int si, const struct input_event& ev) {
        for (RRule& r : rules) {
            if (r.src != si) continue;
            if (ev.type == EV_KEY && ev.value != 2) {
                bool d = ev.value != 0;
                if (r.type == R_K2K && ev.code == r.c0) {
                    out_key(r.outHandle, r.outCode, ev.value);
                } else if (r.type == R_K2T && ev.code == r.c0) {
                    if (d && !r.vf.down) vf_write(r.vf, 0, r.x, r.y);
                    else if (!d && r.vf.down) vf_write(r.vf, 2, r.vf.x, r.vf.y);
                } else if (r.type == R_KS) {
                    int idx = ev.code == r.c0 ? 0 : ev.code == r.c1 ? 1 : ev.code == r.c2 ? 2 : ev.code == r.c3 ? 3 : -1;
                    if (idx >= 0) {
                        r.kdown[idx] = d;
                        float nx = (r.kdown[3] ? 1.f : 0.f) - (r.kdown[1] ? 1.f : 0.f);
                        float ny = (r.kdown[2] ? 1.f : 0.f) - (r.kdown[0] ? 1.f : 0.f);
                        stick_update(r, nx, ny);
                    }
                }
            } else if (ev.type == EV_ABS) {
                if (r.type == R_A2A && ev.code == r.c0) {
                    float n = r.smax > r.smin ? (float)(ev.value - r.smin) / (r.smax - r.smin) : 0.f;
                    if (r.inv) n = 1.f - n;
                    int v = r.omin + (int)(n * (r.omax - r.omin));
                    if (r.outHandle >= 0 && r.outHandle < g_nfds) {
                        int fd = g_fds[r.outHandle].load();
                        if (fd >= 0) emit_events(fd, {{EV_ABS, r.outCode, v}, {EV_SYN, SYN_REPORT, 0}});
                    }
                } else if (r.type == R_AS && (ev.code == r.c0 || ev.code == r.c1)) {
                    r.axv[ev.code == r.c0 ? 0 : 1] = ev.value;
                    float nx = norm_axis(r.axv[0], r.smin, r.smax), ny = norm_axis(r.axv[1], r.smin2, r.smax2);
                    stick_update(r, nx, r.inv ? -ny : ny);
                } else if (r.type == R_AC && (ev.code == r.c0 || ev.code == r.c1)) {
                    r.axv[ev.code == r.c0 ? 0 : 1] = ev.value;
                }
            } else if (ev.type == EV_REL && r.type == R_RC) {
                if (ev.code == r.c0) r.accx += ev.value;
                else if (ev.code == r.c1) r.accy += ev.value;
            } else if (ev.type == EV_SYN && ev.code == SYN_REPORT && r.type == R_RC) {
                if (r.accx != 0 || r.accy != 0) {
                    cam_move(r, r.accx, r.accy);
                    r.accx = r.accy = 0;
                }
            }
        }
    }

    void tick(int64_t dt_ns) {
        float dt = (float)dt_ns / 1e9f;
        int64_t n = now_ns();
        for (RRule& r : rules) {
            if (r.type == R_AC) {
                float nx = norm_axis(r.axv[0], r.smin, r.smax), ny = norm_axis(r.axv[1], r.smin2, r.smax2);
                float m = std::sqrt(nx * nx + ny * ny);
                if (m > 0.15f) {
                    cam_move(r, nx * 600.f * dt, ny * 600.f * dt);  // سرعة قصوى 600 وحدة بالثانية
                } else if (r.vf.down) {
                    vf_write(r.vf, 2, r.vf.x, r.vf.y);
                }
            } else if (r.type == R_RC && r.vf.down && n - r.last_move > 120000000LL) {
                vf_write(r.vf, 2, r.vf.x, r.vf.y);   // الماوس وقف: نرفع الإصبع
            }
        }
    }

    bool need_tick() const {
        for (const RRule& r : rules)
            if (r.type == R_AC || (r.type == R_RC && r.vf.down)) return true;
        return false;
    }

    void run() {
        tune_thread();
        int64_t last = now_ns();
        std::vector<struct pollfd> pfds(srcs.size() + 1);
        for (;;) {
            for (size_t i = 0; i < srcs.size(); ++i) {
                pfds[i].fd = srcs[i].fd;
                pfds[i].events = POLLIN;
                pfds[i].revents = 0;
            }
            pfds[srcs.size()].fd = stop_pipe[0];
            pfds[srcs.size()].events = POLLIN;
            pfds[srcs.size()].revents = 0;
            int r = poll(pfds.data(), pfds.size(), need_tick() ? 8 : -1);
            if (r < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pfds[srcs.size()].revents) break;
            for (size_t i = 0; i < srcs.size(); ++i) {
                if (pfds[i].revents & POLLIN) {
                    struct input_event ev;
                    for (;;) {
                        ssize_t n = read(srcs[i].fd, &ev, sizeof(ev));
                        if (n != (ssize_t)sizeof(ev)) break;
                        on_event((int)i, ev);
                    }
                }
            }
            int64_t n = now_ns();
            if (need_tick() && n - last >= 7000000LL) {
                tick(n - last);
                last = n;
            } else if (!need_tick()) {
                last = n;
            }
        }
        for (RRule& r : rules)
            if (r.vf.down) vf_write(r.vf, 2, r.vf.x, r.vf.y);
        for (Src& s : srcs)
            if (s.grabbed) ioctl(s.fd, EVIOCGRAB, 0);
    }
};

static std::unique_ptr<Remapper> g_remap;
static std::unique_ptr<Remapper> g_remap_pending;

static void stop_remap() {
    if (!g_remap) return;
    char c = 1;
    ssize_t w = write(g_remap->stop_pipe[1], &c, 1);
    (void)w;
    if (g_remap->th.joinable()) g_remap->th.join();
    for (auto& s : g_remap->srcs)
        if (s.fd >= 0) close(s.fd);
    if (g_remap->tfd >= 0) close(g_remap->tfd);
    close(g_remap->stop_pipe[0]);
    close(g_remap->stop_pipe[1]);
    g_remap.reset();
}

// تعلّم زر: ينتظر أول زر/محور/حركة ماوس من الجهاز
static std::string learn_input(const std::string& path, int timeout_ms) {
    int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return std::string("ERR learn open ") + path + ": " + strerror(errno);
    std::map<int, int> base;
    int64_t end = now_ns() + (int64_t)timeout_ms * 1000000LL;
    std::string res = "ERR timeout";
    for (;;) {
        int64_t left = (end - now_ns()) / 1000000LL;
        if (left <= 0) break;
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int r = poll(&pfd, 1, (int)left);
        if (r <= 0) break;
        struct input_event ev;
        bool done = false;
        while (read(fd, &ev, sizeof(ev)) == (ssize_t)sizeof(ev)) {
            if (ev.type == EV_KEY && ev.value == 1) {
                res = "LEARNED KEY " + std::to_string(ev.code);
                done = true;
                break;
            }
            if (ev.type == EV_REL && std::abs(ev.value) >= 3) {
                res = "LEARNED REL " + std::to_string(ev.code);
                done = true;
                break;
            }
            if (ev.type == EV_ABS) {
                int mn = 0, mx = 255;
                abs_range(fd, ev.code, &mn, &mx);
                if (!base.count(ev.code)) {
                    base[ev.code] = ev.value;
                    continue;
                }
                if (std::abs(ev.value - base[ev.code]) > (mx - mn) * 4 / 10) {
                    res = "LEARNED ABS " + std::to_string(ev.code);
                    done = true;
                    break;
                }
            }
        }
        if (done) break;
    }
    close(fd);
    return res;
}

// ---------------------------------------------------------------- الأوامر
int main() {
    for (int i = 0; i < MAX_HANDLES; ++i) g_fds[i].store(-1);
    std::string line;
    static char buf[1 << 20];  // سطر طويل للتسجيلات والتكرارات الكبيرة
    while (fgets(buf, sizeof(buf), stdin)) {
        line.assign(buf);
        while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) line.pop_back();
        std::istringstream is(line);
        std::string cmd;
        is >> cmd;
        if (cmd == "PING") {
            reply("OK");
        } else if (cmd == "PREC") {
            int spin = 150, rt = 1;
            is >> spin >> rt;
            if (spin < 0) spin = 0;
            if (spin > 2000) spin = 2000;
            g_spin_us.store(spin);
            g_rt.store(rt);
            reply("OK");
        } else if (cmd == "OPEN") {
            std::string path;
            is >> path;
            if (g_nfds >= MAX_HANDLES) {
                reply("ERR too many handles");
                continue;
            }
            int fd = open(path.c_str(), O_WRONLY | O_CLOEXEC);
            if (fd < 0) {
                reply(std::string("ERR open ") + path + ": " + strerror(errno));
                continue;
            }
            int h = g_nfds++;
            g_fds[h].store(fd);
            reply("OK " + std::to_string(h));
        } else if (cmd == "WRITE") {
            int h = -1;
            std::string hex;
            is >> h >> hex;
            std::vector<uint8_t> b;
            if (h < 0 || h >= g_nfds || g_fds[h].load() < 0 || !parse_hex(hex, b)) {
                reply("ERR bad write");
                continue;
            }
            reply(write_all(g_fds[h].load(), b) ? "OK" : std::string("ERR write: ") + strerror(errno));
        } else if (cmd == "LOOP") {
            int id = 0;
            long long interval_us = 0;
            int n = 0;
            is >> id >> interval_us >> n;
            if (!is || interval_us < 1000 || n <= 0 || n > 20000) {
                reply("ERR bad loop header");
                continue;
            }
            std::unique_ptr<Loop> L(new Loop());
            L->id = id;
            L->interval_us = interval_us;
            bool ok = true;
            for (int k = 0; k < n; ++k) {
                Entry e;
                long long off = 0;
                int rel = 0;
                std::string hex;
                is >> off >> e.handle >> rel >> hex;
                if (!is || e.handle < 0 || e.handle >= g_nfds || g_fds[e.handle].load() < 0 ||
                    !parse_hex(hex, e.bytes) || off < 0) {
                    ok = false;
                    break;
                }
                e.off_us = off;
                e.release = rel != 0;
                L->entries.push_back(std::move(e));
            }
            if (!ok) {
                reply("ERR bad loop entry");
                continue;
            }
            start_loop(std::move(L));
            reply("OK");
        } else if (cmd == "LB") {
            int id = 0;
            long long interval_us = 0;
            is >> id >> interval_us;
            if (!is || interval_us < 1000) {
                reply("ERR bad LB");
                continue;
            }
            g_pending.reset(new Loop());
            g_pending->id = id;
            g_pending->interval_us = interval_us;
            reply("OK");
        } else if (cmd == "LA") {
            if (!g_pending) {
                reply("ERR no pending loop");
                continue;
            }
            Entry e;
            long long off = 0;
            int rel = 0;
            std::string hex;
            is >> off >> e.handle >> rel >> hex;
            if (!is || e.handle < 0 || e.handle >= g_nfds || g_fds[e.handle].load() < 0 ||
                !parse_hex(hex, e.bytes) || off < 0 || g_pending->entries.size() >= 40000) {
                g_pending.reset();
                reply("ERR bad LA");
                continue;
            }
            e.off_us = off;
            e.release = rel != 0;
            g_pending->entries.push_back(std::move(e));
            reply("OK");
        } else if (cmd == "LE") {
            if (!g_pending || g_pending->entries.empty()) {
                g_pending.reset();
                reply("ERR empty loop");
                continue;
            }
            start_loop(std::move(g_pending));
            g_pending.reset();
            reply("OK");
        } else if (cmd == "STOP") {
            int id = 0;
            is >> id;
            stop_loop(id);
            reply("OK");
        } else if (cmd == "STOPALL") {
            stop_all_loops();
            reply("OK");
        } else if (cmd == "WATCH") {
            std::string path;
            int n = 0;
            is >> path >> n;
            if (!is || n < 0 || n > 64) {
                reply("ERR bad watch header");
                continue;
            }
            std::vector<Rect> rects;
            bool ok = true;
            for (int k = 0; k < n; ++k) {
                Rect r;
                is >> r.id >> r.x0 >> r.y0 >> r.x1 >> r.y1 >> r.flags;
                if (!is) {
                    ok = false;
                    break;
                }
                rects.push_back(r);
            }
            if (!ok) {
                reply("ERR bad watch rect");
                continue;
            }
            stop_watch();
            if (n == 0) {
                reply("OK");
                continue;
            }
            std::unique_ptr<Watcher> w(new Watcher());
            if (!w->rd.open_dev(path)) {
                reply(std::string("ERR watch open ") + path + ": " + strerror(errno));
                continue;
            }
            w->rects = rects;
            Watcher* raw = w.get();
            raw->th = std::thread([raw]() { raw->run(); });
            g_watcher = std::move(w);
            reply("OK");
        } else if (cmd == "UNWATCH") {
            stop_watch();
            reply("OK");
        } else if (cmd == "REC") {
            std::string path;
            is >> path;
            if (g_rec) {
                g_rec->rd.signal_stop();
                if (g_rec->th.joinable()) g_rec->th.join();
                g_rec->rd.close_all();
                g_rec.reset();
            }
            std::unique_ptr<Recorder> r(new Recorder());
            if (!r->rd.open_dev(path)) {
                reply(std::string("ERR rec open ") + path + ": " + strerror(errno));
                continue;
            }
            Recorder* raw = r.get();
            raw->th = std::thread([raw]() { raw->run(); });
            g_rec = std::move(r);
            reply("OK");
        } else if (cmd == "RECSTOP") {
            if (!g_rec) {
                reply("ERR not recording");
                continue;
            }
            g_rec->rd.signal_stop();
            if (g_rec->th.joinable()) g_rec->th.join();
            g_rec->rd.close_all();
            std::ostringstream os;
            os << "REC " << g_rec->frames.size() << "\n";
            for (const RecFrame& f : g_rec->frames) {
                os << "F " << f.dt_us;
                for (const auto& e : f.evs) os << " " << e[0] << "," << e[1] << "," << e[2];
                os << "\n";
            }
            os << "RECEND";
            g_rec.reset();
            reply(os.str());
        } else if (cmd == "PADM" || cmd == "PADS") {
            std::unique_ptr<Pad> p(new Pad());
            std::string tpath, opath;
            is >> p->id >> tpath >> opath >> p->x0 >> p->y0 >> p->x1 >> p->y1;
            if (cmd == "PADM") {
                p->mode = 0;
                is >> p->a >> p->b >> p->c >> p->d >> p->click;
            } else {
                p->mode = 1;
                is >> p->codeX >> p->codeY >> p->vmin >> p->vmax >> p->invY;
            }
            if (!is) {
                reply("ERR bad pad");
                continue;
            }
            stop_pad(p->id);
            p->ofd = open(opath.c_str(), O_WRONLY | O_CLOEXEC);
            if (p->ofd < 0) {
                reply(std::string("ERR pad out ") + opath + ": " + strerror(errno));
                continue;
            }
            if (!p->rd.open_dev(tpath)) {
                close(p->ofd);
                reply(std::string("ERR pad touch ") + tpath + ": " + strerror(errno));
                continue;
            }
            Pad* raw = p.get();
            raw->th = std::thread([raw]() { raw->run(); });
            g_pads[raw->id] = std::move(p);
            reply("OK");
        } else if (cmd == "PADT" || cmd == "PADG") {
            std::unique_ptr<Pad> p(new Pad());
            std::string tpath, opath;
            is >> p->id >> tpath >> opath >> p->x0 >> p->y0 >> p->x1 >> p->y1;
            if (cmd == "PADT") {
                p->mode = 2;
                is >> p->ax >> p->ay >> p->zx0 >> p->zy0 >> p->zx1 >> p->zy1 >> p->gx >> p->gy >> p->vslot;
            } else {
                p->mode = 3;
                is >> p->gx >> p->gy;
            }
            if (!is) {
                reply("ERR bad pad");
                continue;
            }
            stop_pad(p->id);
            // FIFO: نفتحه O_RDWR عشان ما يحجب لين يجي قارئ
            p->ofd = open(opath.c_str(), (cmd == "PADG" ? O_RDWR : O_WRONLY) | O_CLOEXEC);
            if (p->ofd < 0) {
                reply(std::string("ERR pad out ") + opath + ": " + strerror(errno));
                continue;
            }
            if (!p->rd.open_dev(tpath)) {
                close(p->ofd);
                reply(std::string("ERR pad touch ") + tpath + ": " + strerror(errno));
                continue;
            }
            Pad* raw = p.get();
            raw->th = std::thread([raw]() { raw->run(); });
            g_pads[raw->id] = std::move(p);
            reply("OK");
        } else if (cmd == "PADSTOP") {
            int id = 0;
            is >> id;
            stop_pad(id);
            reply("OK");
        } else if (cmd == "PADSTOPALL") {
            stop_all_pads();
            reply("OK");
        } else if (cmd == "LEARN") {
            std::string path;
            int to = 8000;
            is >> path >> to;
            reply(learn_input(path, to));
        } else if (cmd == "RMB") {
            g_remap_pending.reset(new Remapper());
            reply("OK");
        } else if (cmd == "RMS") {
            std::string path;
            int grab = 1;
            is >> path >> grab;
            if (!g_remap_pending) {
                reply("ERR no remap");
                continue;
            }
            int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
            if (fd < 0) {
                reply(std::string("ERR rms open ") + path + ": " + strerror(errno));
                continue;
            }
            Remapper::Src sr;
            sr.fd = fd;
            if (grab && ioctl(fd, EVIOCGRAB, 1) == 0) sr.grabbed = true;
            g_remap_pending->srcs.push_back(sr);
            reply("OK " + std::to_string(g_remap_pending->srcs.size() - 1));
        } else if (cmd == "RMR") {
            if (!g_remap_pending) {
                reply("ERR no remap");
                continue;
            }
            std::string type;
            RRule r;
            is >> type >> r.src;
            if (!is || r.src < 0 || r.src >= (int)g_remap_pending->srcs.size()) {
                reply("ERR bad rule src");
                continue;
            }
            int sfd = g_remap_pending->srcs[r.src].fd;
            if (type == "K2K") {
                r.type = R_K2K;
                is >> r.c0 >> r.outHandle >> r.outCode;
            } else if (type == "K2T") {
                r.type = R_K2T;
                is >> r.c0 >> r.vf.slot >> r.x >> r.y;
            } else if (type == "A2A") {
                r.type = R_A2A;
                is >> r.c0 >> r.outHandle >> r.outCode >> r.omin >> r.omax >> r.inv;
                abs_range(sfd, r.c0, &r.smin, &r.smax);
            } else if (type == "KS") {
                r.type = R_KS;
                is >> r.c0 >> r.c1 >> r.c2 >> r.c3 >> r.vf.slot >> r.x >> r.y >> r.R >> r.m00 >> r.m01 >> r.m10 >> r.m11;
            } else if (type == "AS") {
                r.type = R_AS;
                is >> r.c0 >> r.c1 >> r.vf.slot >> r.x >> r.y >> r.R >> r.inv >> r.m00 >> r.m01 >> r.m10 >> r.m11;
                abs_range(sfd, r.c0, &r.smin, &r.smax);
                abs_range(sfd, r.c1, &r.smin2, &r.smax2);
            } else if (type == "RC" || type == "AC") {
                r.type = type == "RC" ? R_RC : R_AC;
                is >> r.c0 >> r.c1 >> r.vf.slot >> r.ax >> r.ay >> r.zx0 >> r.zy0 >> r.zx1 >> r.zy1 >>
                    r.gain >> r.damp >> r.ccx >> r.ccy >> r.slowR >> r.slowF >> r.maxX >> r.maxY >>
                    r.m00 >> r.m01 >> r.m10 >> r.m11;
                r.px = r.ccx;
                r.py = r.ccy;
                if (r.type == R_AC) {
                    abs_range(sfd, r.c0, &r.smin, &r.smax);
                    abs_range(sfd, r.c1, &r.smin2, &r.smax2);
                }
            } else {
                reply("ERR unknown rule type");
                continue;
            }
            if (!is) {
                reply("ERR bad rule params");
                continue;
            }
            g_remap_pending->rules.push_back(r);
            reply("OK");
        } else if (cmd == "RME") {
            std::string tpath;
            is >> tpath;
            if (!g_remap_pending || g_remap_pending->srcs.empty()) {
                reply("ERR empty remap");
                continue;
            }
            stop_remap();
            std::unique_ptr<Remapper> rm = std::move(g_remap_pending);
            g_remap_pending.reset();
            if (tpath != "-") {
                rm->tfd = open(tpath.c_str(), O_WRONLY | O_CLOEXEC);
                if (rm->tfd < 0) {
                    for (auto& s : rm->srcs) {
                        if (s.grabbed) ioctl(s.fd, EVIOCGRAB, 0);
                        close(s.fd);
                    }
                    reply(std::string("ERR remap touch ") + tpath + ": " + strerror(errno));
                    continue;
                }
            }
            if (pipe2(rm->stop_pipe, O_CLOEXEC) != 0) {
                reply("ERR pipe");
                continue;
            }
            Remapper* raw = rm.get();
            raw->th = std::thread([raw]() { raw->run(); });
            g_remap = std::move(rm);
            reply("OK");
        } else if (cmd == "RMSTOP") {
            stop_remap();
            reply("OK");
        } else if (cmd == "QUIT") {
            stop_everything();
            reply("OK");
            return 0;
        } else if (!cmd.empty()) {
            reply("ERR unknown command");
        }
    }
    stop_everything();
    return 0;
}
