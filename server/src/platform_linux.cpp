// Linux (X11) implementation. Wayland sessions are not supported (X11 / XWayland only).
#include "platform.h"
#include "canvas.h"
#include "jpeg.h"

#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xresource.h>
#include <X11/Xutil.h>
#include <X11/extensions/Xrandr.h>
#include <X11/extensions/XTest.h>
#include <X11/extensions/shape.h>
#include <X11/keysym.h>

#include <chrono>
#include <initializer_list>
#include <iterator>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <mutex>
#include <unistd.h>
#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <fcntl.h>
#include <linux/uinput.h>
#include <sys/ioctl.h>

namespace platform {

namespace {
struct MonitorRect {
    int x = 0, y = 0, w = 0, h = 0;
};

// Primary monitor (falls back to the whole root window).
MonitorRect primaryMonitor(Display* dpy) {
    Window root = DefaultRootWindow(dpy);
    MonitorRect r{0, 0, DisplayWidth(dpy, DefaultScreen(dpy)), DisplayHeight(dpy, DefaultScreen(dpy))};
    int n = 0;
    XRRMonitorInfo* mons = XRRGetMonitors(dpy, root, True, &n);
    if (mons) {
        int pick = -1;
        for (int i = 0; i < n; ++i)
            if (mons[i].primary) pick = i;
        if (pick < 0 && n > 0) pick = 0;
        if (pick >= 0) r = {mons[pick].x, mons[pick].y, mons[pick].width, mons[pick].height};
        XRRFreeMonitors(mons);
    }
    return r;
}

const MonitorRect& mainMonitor() {
    static MonitorRect r = [] {
        Display* dpy = XOpenDisplay(nullptr);
        MonitorRect m;
        if (dpy) {
            m = primaryMonitor(dpy);
            XCloseDisplay(dpy);
        }
        return m;
    }();
    return r;
}
} // namespace

void init() { XInitThreads(); }

std::string computerName() {
    char buf[256] = {};
    gethostname(buf, sizeof(buf) - 1);
    std::string s(buf);
    if (auto dot = s.find('.'); dot != std::string::npos) s.resize(dot);
    return s.empty() ? "Linux PC" : s;
}

std::string configDir() {
    std::filesystem::path base;
    if (const char* x = std::getenv("XDG_CONFIG_HOME"); x && *x) base = x;
    else if (const char* h = std::getenv("HOME")) base = std::filesystem::path(h) / ".config";
    else base = "/tmp";
    auto dir = base / "graphos";
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    return dir.u8string();
}

void openUrl(const std::string& url) {
    if (fork() == 0) {
        execlp("xdg-open", "xdg-open", url.c_str(), static_cast<char*>(nullptr));
        _exit(0);
    }
}

void bringToFront(sf::Window& window) { window.requestFocus(); }

std::string uiFontPath() {
    for (const char* p : {"/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf",
                          "/usr/share/fonts/noto/NotoSans-Regular.ttf",
                          "/usr/share/fonts/google-noto/NotoSans-Regular.ttf",
                          "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
                          "/usr/share/fonts/TTF/DejaVuSans.ttf",
                          "/usr/share/fonts/dejavu/DejaVuSans.ttf"}) {
        std::error_code ec;
        if (std::filesystem::exists(p, ec)) return p;
    }
    return "";
}

float uiScale() {
    Display* dpy = XOpenDisplay(nullptr);
    float scale = 1.f;
    if (dpy) {
        if (char* rms = XResourceManagerString(dpy)) {
            XrmInitialize();
            XrmDatabase db = XrmGetStringDatabase(rms);
            char* type = nullptr;
            XrmValue value;
            if (db && XrmGetResource(db, "Xft.dpi", "Xft.Dpi", &type, &value) && value.addr)
                scale = std::max(1.f, static_cast<float>(std::atof(value.addr)) / 96.f);
            if (db) XrmDestroyDatabase(db);
        }
        XCloseDisplay(dpy);
    }
    return scale;
}

// ---------------------------------------------------------------------------
// Overlay: an override-redirect X window.
//  * With a compositor (GNOME, KDE, ...): 32-bit ARGB window -> real per-pixel transparency.
//  * Without one: the window is cut to the drawn pixels with the X Shape extension
//    (antialiasing and highlighter transparency are lost, but it still works).
// ---------------------------------------------------------------------------
class X11Overlay : public Overlay {
public:
    X11Overlay() {
        m_dpy = XOpenDisplay(nullptr);
        if (!m_dpy) return;
        int screen = DefaultScreen(m_dpy);
        Window root = RootWindow(m_dpy, screen);
        MonitorRect mon = mainMonitor();
        m_x = mon.x;
        m_y = mon.y;
        m_w = static_cast<unsigned>(mon.w);
        m_h = static_cast<unsigned>(mon.h);

        char sel[32];
        std::snprintf(sel, sizeof(sel), "_NET_WM_CM_S%d", screen);
        m_composited = XGetSelectionOwner(m_dpy, XInternAtom(m_dpy, sel, False)) != 0;

        XVisualInfo vi;
        bool argb = XMatchVisualInfo(m_dpy, screen, 32, TrueColor, &vi);
        Visual* visual = argb ? vi.visual : DefaultVisual(m_dpy, screen);
        int depth = argb ? 32 : DefaultDepth(m_dpy, screen);
        if (!argb) m_composited = false;

        XSetWindowAttributes attrs{};
        attrs.colormap = XCreateColormap(m_dpy, root, visual, AllocNone);
        attrs.border_pixel = 0;
        attrs.background_pixel = 0;
        attrs.override_redirect = True;  // no WM decorations, stays above normal windows
        m_win = XCreateWindow(m_dpy, root, m_x, m_y, m_w, m_h, 0, depth, InputOutput, visual,
                              CWColormap | CWBorderPixel | CWBackPixel | CWOverrideRedirect, &attrs);
        XStoreName(m_dpy, m_win, "Graphos overlay");

        // click-through: empty input region
        XShapeCombineRectangles(m_dpy, m_win, ShapeInput, 0, 0, nullptr, 0, ShapeSet, Unsorted);

        m_gc = XCreateGC(m_dpy, m_win, 0, nullptr);
        m_pixels.assign(static_cast<size_t>(m_w) * m_h, 0u);
        m_image = XCreateImage(m_dpy, visual, depth, ZPixmap, 0, reinterpret_cast<char*>(m_pixels.data()), m_w,
                               m_h, 32, 0);

        if (!m_composited) {
            m_mask = XCreatePixmap(m_dpy, m_win, m_w, m_h, 1);
            m_maskGc = XCreateGC(m_dpy, m_mask, 0, nullptr);
            XSetForeground(m_dpy, m_maskGc, 0);
            XFillRectangle(m_dpy, m_mask, m_maskGc, 0, 0, m_w, m_h);
            XShapeCombineMask(m_dpy, m_win, ShapeBounding, 0, 0, m_mask, ShapeSet);
        }
        XFlush(m_dpy);
    }

    ~X11Overlay() override {
        if (!m_dpy) return;
        if (m_image) {
            m_image->data = nullptr;  // owned by m_pixels
            XDestroyImage(m_image);
        }
        XDestroyWindow(m_dpy, m_win);
        XCloseDisplay(m_dpy);
    }

    sf::Vector2u size() const override { return {m_w, m_h}; }

    void present(Canvas& canvas, const sf::IntRect& dirty) override {
        if (!m_dpy || dirty.width <= 0 || dirty.height <= 0) return;
        std::vector<uint8_t>& rgba = m_scratch;
        canvas.readPixels(dirty, rgba);

        if (!m_composited) {  // clear the dirty part of the shape mask, then add drawn runs
            XSetForeground(m_dpy, m_maskGc, 0);
            XFillRectangle(m_dpy, m_mask, m_maskGc, dirty.left, dirty.top, dirty.width, dirty.height);
            XSetForeground(m_dpy, m_maskGc, 1);
        }

        for (int y = 0; y < dirty.height; ++y) {
            const uint8_t* src = rgba.data() + static_cast<size_t>(y) * dirty.width * 4;
            uint32_t* dst = m_pixels.data() + static_cast<size_t>(dirty.top + y) * m_w + dirty.left;
            int runStart = -1;
            for (int x = 0; x < dirty.width; ++x, src += 4) {
                uint32_t r = src[0], g = src[1], b = src[2], a = src[3];
                if (m_composited) {
                    dst[x] = (a << 24) | (r << 16) | (g << 8) | b;  // premultiplied ARGB
                } else {
                    bool on = a >= 64;
                    if (on && a < 255) {  // no blending possible: show the un-premultiplied colour
                        r = r * 255 / a; g = g * 255 / a; b = b * 255 / a;
                    }
                    dst[x] = on ? (0xFF000000u | (r << 16) | (g << 8) | b) : 0u;
                    if (on && runStart < 0) runStart = x;
                    if (!on && runStart >= 0) {
                        XFillRectangle(m_dpy, m_mask, m_maskGc, dirty.left + runStart, dirty.top + y, x - runStart, 1);
                        runStart = -1;
                    }
                }
            }
            if (!m_composited && runStart >= 0)
                XFillRectangle(m_dpy, m_mask, m_maskGc, dirty.left + runStart, dirty.top + y, dirty.width - runStart, 1);
        }
        if (!m_composited) XShapeCombineMask(m_dpy, m_win, ShapeBounding, 0, 0, m_mask, ShapeSet);
        XPutImage(m_dpy, m_win, m_gc, m_image, dirty.left, dirty.top, dirty.left, dirty.top, dirty.width, dirty.height);
        XFlush(m_dpy);
    }

    void setVisible(bool v) override {
        if (!m_dpy || v == m_visible) return;
        m_visible = v;
        if (v) {
            XMapRaised(m_dpy, m_win);
            // re-send the whole image after mapping
            XPutImage(m_dpy, m_win, m_gc, m_image, 0, 0, 0, 0, m_w, m_h);
        } else {
            XUnmapWindow(m_dpy, m_win);
        }
        XFlush(m_dpy);
    }

    void tick() override {
        if (!m_dpy) return;
        while (XPending(m_dpy)) {
            XEvent e;
            XNextEvent(m_dpy, &e);
        }
        auto now = std::chrono::steady_clock::now();
        if (m_visible && now - m_lastRaise > std::chrono::seconds(1)) {
            XRaiseWindow(m_dpy, m_win);
            XFlush(m_dpy);
            m_lastRaise = now;
        }
    }

private:
    Display* m_dpy = nullptr;
    Window m_win = 0;
    GC m_gc = nullptr;
    XImage* m_image = nullptr;
    std::vector<uint32_t> m_pixels;
    std::vector<uint8_t> m_scratch;
    Pixmap m_mask = 0;
    GC m_maskGc = nullptr;
    int m_x = 0, m_y = 0;
    unsigned m_w = 0, m_h = 0;
    bool m_composited = false;
    bool m_visible = false;
    std::chrono::steady_clock::time_point m_lastRaise;
};

std::unique_ptr<Overlay> createOverlay() { return std::make_unique<X11Overlay>(); }

// ---------------------------------------------------------------------------
class X11Capture : public ScreenCapture {
public:
    X11Capture() { m_dpy = XOpenDisplay(nullptr); }
    ~X11Capture() override {
        if (m_dpy) XCloseDisplay(m_dpy);
    }
    bool grab(Frame& out, int maxWidth) override {
        if (!m_dpy) return false;
        const MonitorRect& mon = mainMonitor();
        XImage* img = XGetImage(m_dpy, DefaultRootWindow(m_dpy), mon.x, mon.y, mon.w, mon.h, AllPlanes, ZPixmap);
        if (!img) return false;
        bool ok = img->bits_per_pixel == 32;
        if (ok) {
            int dw = std::min(maxWidth, mon.w);
            int dh = std::max(1, mon.h * dw / mon.w);
            bool bgra = img->red_mask == 0xff0000;
            downscaleToRgb(reinterpret_cast<uint8_t*>(img->data), mon.w, mon.h, img->bytes_per_line, bgra, dw, dh,
                           out.rgb);
            out.width = dw;
            out.height = dh;
        }
        XDestroyImage(img);
        return ok;
    }

private:
    Display* m_dpy = nullptr;
};

std::unique_ptr<ScreenCapture> createScreenCapture() { return std::make_unique<X11Capture>(); }

// ---------------------------------------------------------------------------
class X11Mouse : public Mouse {
public:
    X11Mouse() { m_dpy = XOpenDisplay(nullptr); }
    ~X11Mouse() override {
        if (m_dpy) XCloseDisplay(m_dpy);
        if (m_uinput >= 0) {
            ioctl(m_uinput, UI_DEV_DESTROY);
            close(m_uinput);
        }
    }
    void moveTo(float nx, float ny) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return;
        const MonitorRect& m = mainMonitor();
        XTestFakeMotionEvent(m_dpy, -1, m.x + static_cast<int>(std::lround(nx * (m.w - 1))),
                             m.y + static_cast<int>(std::lround(ny * (m.h - 1))), 0);
        XFlush(m_dpy);
    }
    void moveBy(float dx, float dy) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return;
        m_fx += dx;
        m_fy += dy;
        int ix = static_cast<int>(m_fx), iy = static_cast<int>(m_fy);
        m_fx -= ix;
        m_fy -= iy;
        if (ix || iy) {
            XTestFakeRelativeMotionEvent(m_dpy, ix, iy, 0);
            XFlush(m_dpy);
        }
    }
    void button(Button b, bool down) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return;
        unsigned xb = b == Button::Left ? 1 : b == Button::Middle ? 2 : 3;
        XTestFakeButtonEvent(m_dpy, xb, down ? True : False, 0);
        XFlush(m_dpy);
    }
    void scroll(float dx, float dy) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return;
        const float step = 40.f;  // pixels per wheel notch
        m_sx += dx;
        m_sy += dy;
        auto clicks = [&](float& acc, unsigned pos, unsigned neg) {
            while (std::fabs(acc) >= step) {
                unsigned btn = acc > 0 ? pos : neg;
                XTestFakeButtonEvent(m_dpy, btn, True, 0);
                XTestFakeButtonEvent(m_dpy, btn, False, 0);
                acc += acc > 0 ? -step : step;
            }
        };
        clicks(m_sy, 4, 5);  // content moves down = wheel up (button 4)
        clicks(m_sx, 6, 7);  // content moves right = wheel left (button 6)
        XFlush(m_dpy);
    }
    // Desktop shortcuts shared by GNOME, Cinnamon, Xfce and MATE (KDE: overview and show desktop):
    //   left/right = previous/next workspace, up = overview (Super), down = show desktop
    void swipe(int /*fingers*/, Swipe dir) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return;
        switch (dir) {
            case Swipe::Up: chord({}, XK_Super_L); break;
            case Swipe::Down: chord({XK_Super_L}, XK_d); break;
            case Swipe::Left: chord({XK_Control_L, XK_Alt_L}, XK_Right); break;  // fingers left = next workspace
            case Swipe::Right: chord({XK_Control_L, XK_Alt_L}, XK_Left); break;
        }
    }
    void zoom(int steps) override {  // Ctrl + wheel
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return;
        KeyCode ctrl = XKeysymToKeycode(m_dpy, XK_Control_L);
        XTestFakeKeyEvent(m_dpy, ctrl, True, 0);
        for (int i = 0; i < std::abs(steps); ++i) {
            unsigned btn = steps > 0 ? 4 : 5;
            XTestFakeButtonEvent(m_dpy, btn, True, 0);
            XTestFakeButtonEvent(m_dpy, btn, False, 0);
        }
        XTestFakeKeyEvent(m_dpy, ctrl, False, 0);
        XFlush(m_dpy);
    }

private:
    void chord(std::initializer_list<KeySym> mods, KeySym key) {
        for (KeySym m : mods) XTestFakeKeyEvent(m_dpy, XKeysymToKeycode(m_dpy, m), True, 0);
        KeyCode k = XKeysymToKeycode(m_dpy, key);
        XTestFakeKeyEvent(m_dpy, k, True, 0);
        XTestFakeKeyEvent(m_dpy, k, False, 0);
        for (auto it = std::rbegin(mods); it != std::rend(mods); ++it)
            XTestFakeKeyEvent(m_dpy, XKeysymToKeycode(m_dpy, *it), False, 0);
        XFlush(m_dpy);
    }

    std::mutex m_mutex;
    Display* m_dpy = nullptr;
    float m_fx = 0, m_fy = 0, m_sx = 0, m_sy = 0;

public:
    // ---- pen tablet mode: a virtual pen tablet through uinput ----
    // Drawing apps (Krita, GIMP, ...) see it like a real drawing tablet, with pressure and tilt.
    // Creating it needs write access to /dev/uinput (see the message below).
    bool pen(const PenState& s, std::string& why) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (m_uinput < 0) {
            if (!m_uinputError.empty()) {
                why = m_uinputError;
                return false;
            }
            if (!openPen()) {
                why = m_uinputError;
                return false;
            }
        }
        const PenState& was = m_pen;
        if (!s.inRange && !was.inRange) return true;
        // switching between the tip and the eraser: the old tool leaves first
        if (was.inRange && s.inRange && was.eraser != s.eraser) {
            emitLeave(was);
        }
        const PenState& prev = (was.inRange && was.eraser == s.eraser) ? was : PenState{};
        if (s.inRange) {
            const MonitorRect& m = mainMonitor();
            const int rootW = m_dpy ? DisplayWidth(m_dpy, DefaultScreen(m_dpy)) : m.w;
            const int rootH = m_dpy ? DisplayHeight(m_dpy, DefaultScreen(m_dpy)) : m.h;
            // the device covers the whole desktop (all monitors); aim at the main monitor
            const double ax = (m.x + s.x * (m.w - 1)) / std::max(1, rootW - 1);
            const double ay = (m.y + s.y * (m.h - 1)) / std::max(1, rootH - 1);
            if (!prev.inRange) emit(EV_KEY, s.eraser ? BTN_TOOL_RUBBER : BTN_TOOL_PEN, 1);
            emit(EV_ABS, ABS_X, static_cast<int>(std::lround(std::clamp(ax, 0.0, 1.0) * kAbsMax)));
            emit(EV_ABS, ABS_Y, static_cast<int>(std::lround(std::clamp(ay, 0.0, 1.0) * kAbsMax)));
            emit(EV_ABS, ABS_PRESSURE, s.contact ? std::max(1, static_cast<int>(std::lround(s.pressure * kPressureMax))) : 0);
            emit(EV_ABS, ABS_TILT_X, static_cast<int>(std::lround(s.tiltX)));
            emit(EV_ABS, ABS_TILT_Y, static_cast<int>(std::lround(s.tiltY)));
            if (s.contact != prev.contact) emit(EV_KEY, BTN_TOUCH, s.contact ? 1 : 0);
            if (s.barrel != prev.barrel) emit(EV_KEY, BTN_STYLUS, s.barrel ? 1 : 0);
            emit(EV_SYN, SYN_REPORT, 0);
        } else {
            emitLeave(was);
        }
        m_pen = s;
        return true;
    }

    bool keys(const std::vector<std::string>& combo) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_dpy) return false;
        std::vector<KeyCode> codes;
        for (const std::string& k : combo) {
            KeySym sym = keysymFor(k);
            KeyCode c = sym != NoSymbol ? XKeysymToKeycode(m_dpy, sym) : 0;
            if (!c) return false;
            codes.push_back(c);
        }
        for (KeyCode c : codes) XTestFakeKeyEvent(m_dpy, c, True, 0);
        for (auto it = codes.rbegin(); it != codes.rend(); ++it) XTestFakeKeyEvent(m_dpy, *it, False, 0);
        XFlush(m_dpy);
        return true;
    }

private:
    static constexpr int kAbsMax = 32767;
    static constexpr int kPressureMax = 4095;
    int m_uinput = -1;
    std::string m_uinputError;
    PenState m_pen;

    void emit(int type, int code, int value) {
        input_event ev{};
        ev.type = static_cast<__u16>(type);
        ev.code = static_cast<__u16>(code);
        ev.value = value;
        if (write(m_uinput, &ev, sizeof(ev)) < 0) { /* the device went away: nothing to do */ }
    }

    void emitLeave(const PenState& was) {
        if (was.contact) emit(EV_KEY, BTN_TOUCH, 0);
        if (was.barrel) emit(EV_KEY, BTN_STYLUS, 0);
        emit(EV_ABS, ABS_PRESSURE, 0);
        emit(EV_KEY, was.eraser ? BTN_TOOL_RUBBER : BTN_TOOL_PEN, 0);
        emit(EV_SYN, SYN_REPORT, 0);
    }

    bool openPen() {
        int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) fd = open("/dev/input/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) {
            m_uinputError = errno == ENOENT
                ? "Pen tablet mode needs the uinput kernel module on this computer. Run: sudo modprobe uinput"
                : "Pen tablet mode needs permission to create a virtual pen on this computer: install "
                  "60-graphos-uinput.rules from the Graphos download (its first lines say how), then "
                  "restart Graphos.";
            return false;
        }
        bool ok = ioctl(fd, UI_SET_EVBIT, EV_KEY) >= 0 && ioctl(fd, UI_SET_EVBIT, EV_ABS) >= 0 &&
                  ioctl(fd, UI_SET_EVBIT, EV_SYN) >= 0;
        for (int key : {BTN_TOOL_PEN, BTN_TOOL_RUBBER, BTN_TOUCH, BTN_STYLUS}) ok = ok && ioctl(fd, UI_SET_KEYBIT, key) >= 0;
        for (int abs : {ABS_X, ABS_Y, ABS_PRESSURE, ABS_TILT_X, ABS_TILT_Y}) ok = ok && ioctl(fd, UI_SET_ABSBIT, abs) >= 0;
        ok = ok && ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT) >= 0;  // a screen tablet, mapped to the screen
        // axis ranges, with a resolution (units per mm) as libinput wants for tablets
        auto axis = [&](int code, int min, int max, int res) {
            uinput_abs_setup a{};
            a.code = static_cast<__u16>(code);
            a.absinfo.minimum = min;
            a.absinfo.maximum = max;
            a.absinfo.resolution = res;
            return ioctl(fd, UI_ABS_SETUP, &a) >= 0;
        };
        ok = ok && axis(ABS_X, 0, kAbsMax, 100) && axis(ABS_Y, 0, kAbsMax, 100) &&
             axis(ABS_PRESSURE, 0, kPressureMax, 0) && axis(ABS_TILT_X, -90, 90, 0) && axis(ABS_TILT_Y, -90, 90, 0);
        uinput_setup setup{};
        setup.id.bustype = BUS_VIRTUAL;
        setup.id.vendor = 0x1d6b;  // "Linux Foundation" virtual devices
        setup.id.product = 0x0a01;
        setup.id.version = 1;
        std::snprintf(setup.name, UINPUT_MAX_NAME_SIZE, "Graphos phone pen");
        ok = ok && ioctl(fd, UI_DEV_SETUP, &setup) >= 0 && ioctl(fd, UI_DEV_CREATE) >= 0;
        if (!ok) {
            close(fd);
            m_uinputError = "Couldn't create a virtual pen on this computer (uinput). Is the kernel older than 4.5?";
            return false;
        }
        m_uinput = fd;
        return true;
    }

    static KeySym keysymFor(const std::string& k) {
        static const std::pair<const char*, KeySym> names[] = {
            {"mod", XK_Control_L}, {"ctrl", XK_Control_L}, {"alt", XK_Alt_L}, {"shift", XK_Shift_L},
            {"win", XK_Super_L}, {"cmd", XK_Super_L}, {"meta", XK_Super_L},
            {"tab", XK_Tab}, {"escape", XK_Escape}, {"enter", XK_Return}, {"backspace", XK_BackSpace},
            {"delete", XK_Delete}, {"left", XK_Left}, {"right", XK_Right}, {"up", XK_Up}, {"down", XK_Down},
        };
        for (const auto& n : names)
            if (k == n.first) return n.second;
        if (k.size() >= 2 && k[0] == 'f') {
            const int n = std::atoi(k.c_str() + 1);
            if (n >= 1 && n <= 12) return XK_F1 + (n - 1);
        }
        return XStringToKeysym(k.c_str());  // letters, digits, bracketleft, minus, equal, space...
    }
};

std::unique_ptr<Mouse> createMouse() { return std::make_unique<X11Mouse>(); }

// ---------------------------------------------------------------------------
bool handleCommandLine(int&) { return false; }
FirewallState firewallState() { return FirewallState::Ok; }
void setupFirewall() {}
void registerPanel(sf::Window&) {}
bool needsPermissions() { return false; }
bool hasScreenRecordingPermission() { return true; }
void requestScreenRecordingPermission() {}
bool hasAccessibilityPermission() { return true; }
void requestAccessibilityPermission() {}
void relaunch() {}
void resetPermissions() {}

} // namespace platform
