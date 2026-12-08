// Windows implementation.
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>
#include <objbase.h>
#include <shellapi.h>

#include "platform.h"
#include "canvas.h"
#include "jpeg.h"

#include <atomic>
#include <chrono>
#include <cmath>
#include <fstream>
#include <thread>
#include <cstring>
#include <filesystem>
#include <mutex>
#include <initializer_list>
#include <iterator>
#include <vector>


namespace platform {

namespace {
std::string toUtf8(const std::wstring& w) {
    if (w.empty()) return {};
    int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
    std::string s(static_cast<size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), static_cast<int>(w.size()), s.data(), n, nullptr, nullptr);
    return s;
}
std::wstring toWide(const std::string& s) {
    if (s.empty()) return {};
    int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), w.data(), n);
    return w;
}
int screenW() { return GetSystemMetrics(SM_CXSCREEN); }
int screenH() { return GetSystemMetrics(SM_CYSCREEN); }

template <typename T>
T loadUser32(const char* name) {
    return reinterpret_cast<T>(reinterpret_cast<void*>(GetProcAddress(GetModuleHandleW(L"user32.dll"), name)));
}
} // namespace

void init() {
    // Real pixels everywhere (screen size, capture, mouse), no DPI virtualisation.
    using SetCtx = BOOL(WINAPI*)(HANDLE);
    if (auto f = loadUser32<SetCtx>("SetProcessDpiAwarenessContext"))
        f(reinterpret_cast<HANDLE>(static_cast<intptr_t>(-4)));  // PER_MONITOR_AWARE_V2
    else
        SetProcessDPIAware();
}

std::string computerName() {
    wchar_t buf[MAX_COMPUTERNAME_LENGTH + 1] = {};
    DWORD n = MAX_COMPUTERNAME_LENGTH + 1;
    if (GetComputerNameW(buf, &n)) return toUtf8(std::wstring(buf, n));
    return "Windows PC";
}

std::string configDir() {
    std::filesystem::path base;
    if (const wchar_t* a = _wgetenv(L"APPDATA")) base = a;
    else base = std::filesystem::temp_directory_path();
    auto dir = base / L"Graphos";
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    return toUtf8(dir.wstring());
}

void openUrl(const std::string& url) {
    ShellExecuteW(nullptr, L"open", toWide(url).c_str(), nullptr, nullptr, SW_SHOWNORMAL);
}

void bringToFront(sf::Window& window) {
    HWND h = window.getSystemHandle();
    if (IsIconic(h)) ShowWindow(h, SW_RESTORE);
    window.requestFocus();
    SetForegroundWindow(h);
    FLASHWINFO fi{sizeof(fi), h, FLASHW_ALL | FLASHW_TIMERNOFG, 3, 0};
    FlashWindowEx(&fi);
}

float uiScale() {
    using GetDpi = UINT(WINAPI*)();
    UINT dpi = 96;
    if (auto f = loadUser32<GetDpi>("GetDpiForSystem")) {
        dpi = f();
    } else {
        HDC dc = GetDC(nullptr);
        dpi = static_cast<UINT>(GetDeviceCaps(dc, LOGPIXELSX));
        ReleaseDC(nullptr, dc);
    }
    return dpi > 96 ? dpi / 96.f : 1.f;
}

std::string uiFontPath() {
    std::filesystem::path p = std::filesystem::path(_wgetenv(L"WINDIR") ? _wgetenv(L"WINDIR") : L"C:\\Windows") /
                              L"Fonts" / L"segoeui.ttf";
    std::error_code ec;
    return std::filesystem::exists(p, ec) ? toUtf8(p.wstring()) : "";
}

// ---------------------------------------------------------------------------
// Overlay: per-pixel-alpha layered window (UpdateLayeredWindow), click-through, topmost.
// ---------------------------------------------------------------------------
namespace {
LRESULT CALLBACK overlayProc(HWND h, UINT msg, WPARAM w, LPARAM l) {
    if (msg == WM_NCHITTEST) return HTTRANSPARENT;
    if (msg == WM_MOUSEACTIVATE) return MA_NOACTIVATE;
    return DefWindowProcW(h, msg, w, l);
}
} // namespace

class WinOverlay : public Overlay {
public:
    WinOverlay() {
        m_w = static_cast<unsigned>(screenW());
        m_h = static_cast<unsigned>(screenH());
        HINSTANCE inst = GetModuleHandleW(nullptr);
        WNDCLASSEXW wc{};
        wc.cbSize = sizeof(wc);
        wc.lpfnWndProc = overlayProc;
        wc.hInstance = inst;
        wc.lpszClassName = L"GraphosOverlay";
        RegisterClassExW(&wc);
        m_hwnd = CreateWindowExW(WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE,
                                 L"GraphosOverlay", L"Graphos overlay", WS_POPUP, 0, 0, static_cast<int>(m_w),
                                 static_cast<int>(m_h), nullptr, nullptr, inst, nullptr);
        // Not excluded from capture: Zoom/Teams/OBS should show the drawings to your audience.
        // The phone preview leaves it out anyway (GDI capture skips layered windows).

        HDC screen = GetDC(nullptr);
        m_memDC = CreateCompatibleDC(screen);
        ReleaseDC(nullptr, screen);
        BITMAPINFO bi{};
        bi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        bi.bmiHeader.biWidth = static_cast<LONG>(m_w);
        bi.bmiHeader.biHeight = -static_cast<LONG>(m_h);  // top-down
        bi.bmiHeader.biPlanes = 1;
        bi.bmiHeader.biBitCount = 32;
        bi.bmiHeader.biCompression = BI_RGB;
        void* bits = nullptr;
        m_bmp = CreateDIBSection(m_memDC, &bi, DIB_RGB_COLORS, &bits, nullptr, 0);
        m_bits = static_cast<uint32_t*>(bits);
        if (m_bits) std::memset(m_bits, 0, static_cast<size_t>(m_w) * m_h * 4);
        SelectObject(m_memDC, m_bmp);
        update(nullptr);
    }
    ~WinOverlay() override {
        DestroyWindow(m_hwnd);
        DeleteDC(m_memDC);
        DeleteObject(m_bmp);
    }

    sf::Vector2u size() const override { return {m_w, m_h}; }

    void present(Canvas& canvas, const sf::IntRect& d) override {
        if (!m_bits || d.width <= 0 || d.height <= 0) return;
        canvas.readPixels(d, m_scratch);
        GdiFlush();
        for (int y = 0; y < d.height; ++y) {
            const uint8_t* s = m_scratch.data() + static_cast<size_t>(y) * d.width * 4;
            uint32_t* dst = m_bits + static_cast<size_t>(d.top + y) * m_w + d.left;
            for (int x = 0; x < d.width; ++x, s += 4)
                dst[x] = (uint32_t(s[3]) << 24) | (uint32_t(s[0]) << 16) | (uint32_t(s[1]) << 8) | s[2];  // premultiplied BGRA
        }
        RECT r{d.left, d.top, d.left + d.width, d.top + d.height};
        update(&r);
    }

    void setVisible(bool v) override {
        if (v == m_visible) return;
        m_visible = v;
        ShowWindow(m_hwnd, v ? SW_SHOWNOACTIVATE : SW_HIDE);
        if (v) SetWindowPos(m_hwnd, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
    }

    void tick() override {
        MSG msg;
        while (PeekMessageW(&msg, m_hwnd, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        auto now = std::chrono::steady_clock::now();
        if (m_visible && now - m_lastTop > std::chrono::seconds(1)) {  // stay above e.g. slide shows
            SetWindowPos(m_hwnd, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
            m_lastTop = now;
        }
    }

private:
    void update(const RECT* dirty) {
        POINT dst{0, 0}, src{0, 0};
        SIZE sz{static_cast<LONG>(m_w), static_cast<LONG>(m_h)};
        BLENDFUNCTION bf{AC_SRC_OVER, 0, 255, AC_SRC_ALPHA};
        UPDATELAYEREDWINDOWINFO info{};
        info.cbSize = sizeof(info);
        info.pptDst = &dst;
        info.psize = &sz;
        info.hdcSrc = m_memDC;
        info.pptSrc = &src;
        info.pblend = &bf;
        info.dwFlags = ULW_ALPHA;
        info.prcDirty = dirty;
        if (!UpdateLayeredWindowIndirect(m_hwnd, &info))
            UpdateLayeredWindow(m_hwnd, nullptr, &dst, &sz, m_memDC, &src, 0, &bf, ULW_ALPHA);
    }

    HWND m_hwnd = nullptr;
    HDC m_memDC = nullptr;
    HBITMAP m_bmp = nullptr;
    uint32_t* m_bits = nullptr;
    std::vector<uint8_t> m_scratch;
    unsigned m_w = 0, m_h = 0;
    bool m_visible = false;
    std::chrono::steady_clock::time_point m_lastTop;
};

std::unique_ptr<Overlay> createOverlay() { return std::make_unique<WinOverlay>(); }

// ---------------------------------------------------------------------------
// Capture: GDI StretchBlt of the primary screen (layered windows such as our overlay are
// not included without CAPTUREBLT), plus the mouse cursor so the phone can see it.
// ---------------------------------------------------------------------------
class GdiCapture : public ScreenCapture {
public:
    ~GdiCapture() override { release(); }
    bool grab(Frame& out, int maxWidth) override {
        int w = screenW(), h = screenH();
        if (w <= 0 || h <= 0) return false;
        int dw = std::min(maxWidth, w);
        int dh = std::max(1, h * dw / w);
        if (dw != m_dw || dh != m_dh || !m_mem) {
            release();
            HDC screen = GetDC(nullptr);
            m_mem = CreateCompatibleDC(screen);
            ReleaseDC(nullptr, screen);
            BITMAPINFO bi{};
            bi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
            bi.bmiHeader.biWidth = dw;
            bi.bmiHeader.biHeight = -dh;
            bi.bmiHeader.biPlanes = 1;
            bi.bmiHeader.biBitCount = 32;
            bi.bmiHeader.biCompression = BI_RGB;
            m_bmp = CreateDIBSection(m_mem, &bi, DIB_RGB_COLORS, &m_bits, nullptr, 0);
            if (!m_bmp) return false;
            SelectObject(m_mem, m_bmp);
            m_dw = dw;
            m_dh = dh;
        }
        HDC screen = GetDC(nullptr);
        SetStretchBltMode(m_mem, HALFTONE);
        SetBrushOrgEx(m_mem, 0, 0, nullptr);
        BOOL ok = StretchBlt(m_mem, 0, 0, dw, dh, screen, 0, 0, w, h, SRCCOPY);
        ReleaseDC(nullptr, screen);
        if (!ok) return false;

        CURSORINFO ci{};
        ci.cbSize = sizeof(ci);
        if (GetCursorInfo(&ci) && (ci.flags & CURSOR_SHOWING)) {
            ICONINFO ii{};
            int hx = 0, hy = 0;
            if (GetIconInfo(ci.hCursor, &ii)) {
                hx = static_cast<int>(ii.xHotspot);
                hy = static_cast<int>(ii.yHotspot);
                if (ii.hbmMask) DeleteObject(ii.hbmMask);
                if (ii.hbmColor) DeleteObject(ii.hbmColor);
            }
            int cs = std::max(12, GetSystemMetrics(SM_CXCURSOR) * dw / w * 3 / 2);
            DrawIconEx(m_mem, (ci.ptScreenPos.x - hx) * dw / w, (ci.ptScreenPos.y - hy) * dh / h, ci.hCursor, cs,
                       cs, 0, nullptr, DI_NORMAL);
        }
        GdiFlush();
        downscaleToRgb(static_cast<uint8_t*>(m_bits), dw, dh, dw * 4, true, dw, dh, out.rgb);
        out.width = dw;
        out.height = dh;
        return true;
    }

private:
    void release() {
        if (m_mem) DeleteDC(m_mem);
        if (m_bmp) DeleteObject(m_bmp);
        m_mem = nullptr;
        m_bmp = nullptr;
        m_bits = nullptr;
    }
    HDC m_mem = nullptr;
    HBITMAP m_bmp = nullptr;
    void* m_bits = nullptr;
    int m_dw = 0, m_dh = 0;
};

std::unique_ptr<ScreenCapture> createScreenCapture() { return std::make_unique<GdiCapture>(); }

// ---------------------------------------------------------------------------
class WinMouse : public Mouse {
public:
    void moveTo(float nx, float ny) override {
        // MOUSEEVENTF_ABSOLUTE without VIRTUALDESK = primary monitor, 0..65535
        send(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE, static_cast<LONG>(std::lround(nx * 65535.f)),
             static_cast<LONG>(std::lround(ny * 65535.f)), 0);
    }
    void moveBy(float dx, float dy) override {
        std::lock_guard<std::mutex> l(m_mutex);
        POINT p;
        if (!GetCursorPos(&p)) return;
        m_fx += dx;
        m_fy += dy;
        int ix = static_cast<int>(m_fx), iy = static_cast<int>(m_fy);
        m_fx -= ix;
        m_fy -= iy;
        if (!ix && !iy) return;
        // absolute over the whole virtual desktop: no pointer acceleration, works across monitors
        int vx = GetSystemMetrics(SM_XVIRTUALSCREEN), vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
        int vw = GetSystemMetrics(SM_CXVIRTUALSCREEN), vh = GetSystemMetrics(SM_CYVIRTUALSCREEN);
        int x = std::clamp(static_cast<int>(p.x) + ix, vx, vx + vw - 1);
        int y = std::clamp(static_cast<int>(p.y) + iy, vy, vy + vh - 1);
        send(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
             static_cast<LONG>((x - vx) * 65535LL / std::max(1, vw - 1)),
             static_cast<LONG>((y - vy) * 65535LL / std::max(1, vh - 1)), 0);
    }
    void button(Button b, bool down) override {
        DWORD f = b == Button::Left    ? (down ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP)
                  : b == Button::Right ? (down ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP)
                                       : (down ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP);
        send(f, 0, 0, 0);
    }
    void scroll(float dx, float dy) override {
        std::lock_guard<std::mutex> l(m_mutex);
        // 120 = one notch; ~40px of finger movement per notch. Partial notches are fine (smooth scrolling).
        m_sy += dy * 3.f;
        m_sx += -dx * 3.f;
        int iy = static_cast<int>(m_sy), ix = static_cast<int>(m_sx);
        m_sy -= iy;
        m_sx -= ix;
        if (iy) send(MOUSEEVENTF_WHEEL, 0, 0, iy);  // positive = wheel away from user = content moves down
        if (ix) send(MOUSEEVENTF_HWHEEL, 0, 0, ix);
    }
    // Windows precision touchpad defaults:
    //   3 fingers: up = Task View, down = show desktop, left/right = switch apps
    //   4 fingers: up/down as above, left/right = switch virtual desktops
    void swipe(int fingers, Swipe dir) override {
        switch (dir) {
            case Swipe::Up: chord({VK_LWIN}, VK_TAB); break;
            case Swipe::Down: chord({VK_LWIN}, 'D'); break;
            case Swipe::Left:
            case Swipe::Right:
                if (fingers >= 4) chord({VK_LWIN, VK_LCONTROL}, dir == Swipe::Left ? VK_RIGHT : VK_LEFT);  // fingers left = next desktop
                else chord({VK_LMENU}, VK_TAB);
                break;
        }
    }
    // Ctrl + mouse wheel: what Windows itself sends to apps for a touchpad pinch.
    void zoom(int steps) override {
        std::vector<INPUT> in;
        in.push_back(keyInput(VK_LCONTROL, true));
        for (int i = 0; i < std::abs(steps); ++i) {
            INPUT w{};
            w.type = INPUT_MOUSE;
            w.mi.dwFlags = MOUSEEVENTF_WHEEL;
            w.mi.mouseData = static_cast<DWORD>(steps > 0 ? WHEEL_DELTA : -WHEEL_DELTA);
            in.push_back(w);
        }
        in.push_back(keyInput(VK_LCONTROL, false));
        SendInput(static_cast<UINT>(in.size()), in.data(), sizeof(INPUT));
    }

private:
    static INPUT keyInput(WORD vk, bool down) {
        INPUT in{};
        in.type = INPUT_KEYBOARD;
        in.ki.wVk = vk;
        in.ki.wScan = static_cast<WORD>(MapVirtualKeyW(vk, MAPVK_VK_TO_VSC));
        in.ki.dwFlags = down ? 0 : KEYEVENTF_KEYUP;
        switch (vk) {  // keys that need the "extended" flag (or Windows reads them as the number pad)
            case VK_LEFT: case VK_RIGHT: case VK_UP: case VK_DOWN: case VK_LWIN: case VK_RWIN:
                in.ki.dwFlags |= KEYEVENTF_EXTENDEDKEY;
                break;
            default: break;
        }
        return in;
    }
    // Press the modifiers, tap the key, release the modifiers, as one atomic input.
    static void chord(std::initializer_list<WORD> mods, WORD key) {
        std::vector<INPUT> in;
        for (WORD m : mods) in.push_back(keyInput(m, true));
        in.push_back(keyInput(key, true));
        in.push_back(keyInput(key, false));
        for (auto it = std::rbegin(mods); it != std::rend(mods); ++it) in.push_back(keyInput(*it, false));
        SendInput(static_cast<UINT>(in.size()), in.data(), sizeof(INPUT));
    }
    static void send(DWORD flags, LONG x, LONG y, int data) {
        INPUT in{};
        in.type = INPUT_MOUSE;
        in.mi.dx = x;
        in.mi.dy = y;
        in.mi.mouseData = static_cast<DWORD>(data);
        in.mi.dwFlags = flags;
        SendInput(1, &in, sizeof(INPUT));
    }
    std::mutex m_mutex;
    float m_fx = 0, m_fy = 0, m_sx = 0, m_sy = 0;

public:
    // ---- pen tablet mode: a synthetic pen (Windows Ink), Windows 10 1809+ ----
    // Loaded at run time so the app still starts on older Windows.
    bool pen(const PenState& s, std::string& why) override {
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_penTried) {
            m_penTried = true;
            HMODULE user32 = GetModuleHandleW(L"user32.dll");
            m_createPen = reinterpret_cast<CreatePenFn>(GetProcAddress(user32, "CreateSyntheticPointerDevice"));
            m_injectPen = reinterpret_cast<InjectPenFn>(GetProcAddress(user32, "InjectSyntheticPointerInput"));
            if (m_createPen && m_injectPen) m_penDevice = m_createPen(PT_PEN, 1, POINTER_FEEDBACK_DEFAULT);
        }
        if (!m_penDevice) {
            why = "Pen tablet mode needs Windows 10 (version 1809) or newer on the computer.";
            return false;
        }
        const PenState& was = m_pen;
        if (!s.inRange && !was.inRange) return true;
        // Windows wants every state change as its own event: lift before leaving, hover before touching
        if (was.contact && !s.contact) inject(s.inRange ? s : was, POINTER_FLAG_INRANGE | POINTER_FLAG_UP);
        if (s.inRange && s.contact && !was.contact) {
            if (!was.inRange) inject(s, POINTER_FLAG_INRANGE | POINTER_FLAG_UPDATE);
            inject(s, POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN);
        } else if (s.inRange && s.contact) {
            inject(s, POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT | POINTER_FLAG_UPDATE);
        } else if (s.inRange) {
            inject(s, POINTER_FLAG_INRANGE | POINTER_FLAG_UPDATE);  // hovering
        } else {
            inject(was, POINTER_FLAG_UPDATE);  // out of range
        }
        m_pen = s;
        return true;
    }

    bool keys(const std::vector<std::string>& combo) override {
        std::vector<WORD> vks;
        for (const std::string& k : combo) {
            WORD vk = vkFor(k);
            if (!vk) return false;
            vks.push_back(vk);
        }
        std::vector<INPUT> in;
        for (WORD vk : vks) in.push_back(keyInput(vk, true));
        for (auto it = vks.rbegin(); it != vks.rend(); ++it) in.push_back(keyInput(*it, false));
        SendInput(static_cast<UINT>(in.size()), in.data(), sizeof(INPUT));
        return true;
    }

private:
    using CreatePenFn = HANDLE(WINAPI*)(POINTER_INPUT_TYPE, ULONG, POINTER_FEEDBACK_MODE);
    using InjectPenFn = BOOL(WINAPI*)(HANDLE, const POINTER_TYPE_INFO*, UINT32);
    bool m_penTried = false;
    CreatePenFn m_createPen = nullptr;
    InjectPenFn m_injectPen = nullptr;
    HANDLE m_penDevice = nullptr;  // an HSYNTHETICPOINTERDEVICE (declared by newer SDKs only)
    PenState m_pen;

    void inject(const PenState& s, POINTER_FLAGS flags) {
        // the main monitor in physical pixels (SFML makes the process DPI aware)
        const int w = GetSystemMetrics(SM_CXSCREEN), h = GetSystemMetrics(SM_CYSCREEN);
        POINTER_TYPE_INFO info{};
        info.type = PT_PEN;
        POINTER_PEN_INFO& p = info.penInfo;
        p.pointerInfo.pointerType = PT_PEN;
        p.pointerInfo.pointerFlags = flags;
        p.pointerInfo.ptPixelLocation.x = static_cast<LONG>(std::lround(s.x * (w - 1)));
        p.pointerInfo.ptPixelLocation.y = static_cast<LONG>(std::lround(s.y * (h - 1)));
        p.penMask = PEN_MASK_PRESSURE | PEN_MASK_TILT_X | PEN_MASK_TILT_Y;
        p.pressure = (flags & POINTER_FLAG_INCONTACT) ? static_cast<UINT32>(std::clamp(std::lround(s.pressure * 1024.f), 1L, 1024L)) : 0;
        p.tiltX = static_cast<INT32>(std::lround(s.tiltX));
        p.tiltY = static_cast<INT32>(std::lround(s.tiltY));
        if (s.barrel) p.penFlags |= PEN_FLAG_BARREL;
        if (s.eraser) p.penFlags |= PEN_FLAG_INVERTED | ((flags & POINTER_FLAG_INCONTACT) ? PEN_FLAG_ERASER : 0);
        m_injectPen(m_penDevice, &info, 1);
    }

    static WORD vkFor(const std::string& k) {
        if (k.size() == 1 && k[0] >= 'a' && k[0] <= 'z') return static_cast<WORD>('A' + (k[0] - 'a'));
        if (k.size() == 1 && k[0] >= '0' && k[0] <= '9') return static_cast<WORD>(k[0]);
        if (k.size() >= 2 && k[0] == 'f') {
            const int n = std::atoi(k.c_str() + 1);
            if (n >= 1 && n <= 12) return static_cast<WORD>(VK_F1 + n - 1);
        }
        static const std::pair<const char*, WORD> names[] = {
            {"mod", VK_LCONTROL}, {"ctrl", VK_LCONTROL}, {"alt", VK_LMENU}, {"shift", VK_LSHIFT},
            {"win", VK_LWIN}, {"cmd", VK_LWIN}, {"meta", VK_LWIN},
            {"bracketleft", VK_OEM_4}, {"bracketright", VK_OEM_6}, {"minus", VK_OEM_MINUS}, {"equal", VK_OEM_PLUS},
            {"space", VK_SPACE}, {"tab", VK_TAB}, {"escape", VK_ESCAPE}, {"enter", VK_RETURN},
            {"backspace", VK_BACK}, {"delete", VK_DELETE}, {"left", VK_LEFT}, {"right", VK_RIGHT},
            {"up", VK_UP}, {"down", VK_DOWN},
        };
        for (const auto& n : names)
            if (k == n.first) return n.second;
        return 0;
    }
};

std::unique_ptr<Mouse> createMouse() { return std::make_unique<WinMouse>(); }

// ---------------------------------------------------------------------------
// Windows Firewall
//
// The first time a program listens, Windows asks "allow access?" and stores the answer as
// rules for that .exe - including BLOCK rules for the network types that weren't ticked
// (often the one you're on). Block rules beat allow rules, so the phone can't connect.
// The fix runs Graphos.exe --setup-firewall elevated: it deletes every rule for this exe and
// adds one "allow on all networks" rule. Done once per exe location (the installer does it too).
// ---------------------------------------------------------------------------
namespace {
std::wstring exePath() {
    std::wstring buf(32768, L'\0');
    DWORD n = GetModuleFileNameW(nullptr, buf.data(), static_cast<DWORD>(buf.size()));
    buf.resize(n);
    return buf;
}

std::filesystem::path firewallMarker() { return std::filesystem::u8path(configDir()) / "firewall.ok"; }
std::filesystem::path firewallAskedMarker() { return std::filesystem::u8path(configDir()) / "firewall.asked"; }

bool sameText(const std::wstring& a, const std::wstring& b) {
    return CompareStringOrdinal(a.c_str(), -1, b.c_str(), -1, TRUE) == CSTR_EQUAL;
}

bool firewallConfiguredForThisExe() {
    std::wstring exe = exePath();
    // set by the Graphos app after a successful setup...
    std::wifstream in(firewallMarker());
    std::wstring line;
    if (std::getline(in, line) && sameText(line, exe)) return true;
    // ...or by the installer
    wchar_t value[4096];
    DWORD size = sizeof(value);
    if (RegGetValueW(HKEY_LOCAL_MACHINE, L"Software\\Graphos", L"FirewallProgram", RRF_RT_REG_SZ,
                     nullptr, value, &size) == ERROR_SUCCESS &&
        sameText(value, exe))
        return true;
    return false;
}

std::atomic<int> gFirewall{-1};  // -1 unknown, else FirewallState

int runHidden(std::wstring cmd) {
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    if (!CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi))
        return -1;
    WaitForSingleObject(pi.hProcess, 30000);
    DWORD code = 1;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
    return static_cast<int>(code);
}
} // namespace

bool handleCommandLine(int& exitCode) {
    int argc = 0;
    LPWSTR* argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    bool setup = argv && argc >= 2 && wcscmp(argv[1], L"--setup-firewall") == 0;
    if (argv) LocalFree(argv);
    if (!setup) return false;

    wchar_t sys[MAX_PATH];
    GetSystemDirectoryW(sys, MAX_PATH);
    const std::wstring netsh = std::wstring(L"\"") + sys + L"\\netsh.exe\" advfirewall firewall ";
    const std::wstring exe = exePath();
    runHidden(netsh + L"delete rule name=all program=\"" + exe + L"\"");  // fails harmlessly if none
    int r = runHidden(netsh + L"add rule name=\"Graphos\" dir=in action=allow program=\"" + exe +
                      L"\" enable=yes profile=any description=\"Lets your phone connect to Graphos\"");
    exitCode = r == 0 ? 0 : 1;
    return true;
}

FirewallState firewallState() {
    int s = gFirewall;
    if (s < 0) {
        s = static_cast<int>(firewallConfiguredForThisExe() ? FirewallState::Ok : FirewallState::NeedsSetup);
        int expected = -1;
        gFirewall.compare_exchange_strong(expected, s);
        s = gFirewall;
        // first run of this exe: ask right away (once); afterwards the panel shows a button
        std::error_code ec;
        if (s == static_cast<int>(FirewallState::NeedsSetup) && !std::filesystem::exists(firewallAskedMarker(), ec)) {
            std::ofstream(firewallAskedMarker()) << "1";
            setupFirewall();
            s = gFirewall;
        }
    }
    return static_cast<FirewallState>(s);
}

void setupFirewall() {
    int expected = static_cast<int>(FirewallState::NeedsSetup);
    if (!gFirewall.compare_exchange_strong(expected, static_cast<int>(FirewallState::Working))) {
        expected = -1;
        if (!gFirewall.compare_exchange_strong(expected, static_cast<int>(FirewallState::Working))) return;
    }
    std::thread([] {
        CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
        const std::wstring exe = exePath();
        SHELLEXECUTEINFOW sei{};
        sei.cbSize = sizeof(sei);
        sei.fMask = SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC;
        sei.lpVerb = L"runas";  // UAC prompt
        sei.lpFile = exe.c_str();
        sei.lpParameters = L"--setup-firewall";
        sei.nShow = SW_HIDE;
        bool ok = false;
        if (ShellExecuteExW(&sei) && sei.hProcess) {
            WaitForSingleObject(sei.hProcess, 60000);
            DWORD code = 1;
            GetExitCodeProcess(sei.hProcess, &code);
            CloseHandle(sei.hProcess);
            ok = code == 0;
        }
        if (ok) std::wofstream(firewallMarker()) << exe << L"\n";
        gFirewall = static_cast<int>(ok ? FirewallState::Ok : FirewallState::NeedsSetup);
        CoUninitialize();
    }).detach();
}

void registerPanel(sf::Window&) {}

bool needsPermissions() { return false; }
bool hasScreenRecordingPermission() { return true; }
void requestScreenRecordingPermission() {}
bool hasAccessibilityPermission() { return true; }
void requestAccessibilityPermission() {}
void relaunch() {}
void resetPermissions() {}

} // namespace platform
