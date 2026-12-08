// macOS implementation (macOS 12.3+). Compiled as Objective-C++ with ARC.
#define GL_SILENCE_DEPRECATION
#import <ApplicationServices/ApplicationServices.h>
#import <Cocoa/Cocoa.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#import <objc/runtime.h>

#include <SFML/OpenGL.hpp>

#include "canvas.h"
#include "jpeg.h"
#include "platform.h"

#include <algorithm>
#include <initializer_list>
#include <iterator>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <mutex>
#include <thread>
#include <unistd.h>

// SFML draws into an NSOpenGLView; make it see-through so the overlay window can be transparent.
@implementation NSOpenGLView (GraphosTransparent)
- (BOOL)isOpaque {
    return NO;
}
@end

namespace platform {

namespace {
id gActivity = nil;               // keeps App Nap off
__weak NSWindow* gPanel = nil;    // the control panel window
std::atomic<long> gOverlayWindowNumber{0};

NSWindow* nsWindow(sf::WindowBase& w) { return (__bridge NSWindow*)w.getSystemHandle(); }

NSScreen* primaryScreen() {
    NSArray<NSScreen*>* screens = [NSScreen screens];
    return screens.count ? screens[0] : [NSScreen mainScreen];  // screens[0] has the menu bar
}
} // namespace

void init() {
    // App Nap throttles background apps; we must react instantly while another app is in front.
    gActivity = [[NSProcessInfo processInfo]
        beginActivityWithOptions:NSActivityUserInitiatedAllowingIdleSystemSleep | NSActivityLatencyCritical
                          reason:@"Live drawing from the phone"];
}

std::string computerName() {
    NSString* name = [[NSHost currentHost] localizedName];
    if (name.length) return name.UTF8String;
    char buf[256] = {};
    gethostname(buf, sizeof(buf) - 1);
    std::string s(buf);
    if (auto dot = s.find('.'); dot != std::string::npos) s.resize(dot);
    return s.empty() ? "Mac" : s;
}

std::string configDir() {
    NSArray<NSString*>* dirs =
        NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, YES);
    std::filesystem::path base = dirs.count ? dirs[0].UTF8String : "/tmp";
    auto dir = base / "Graphos";
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    return dir.string();
}

void openUrl(const std::string& url) {
    NSURL* u = [NSURL URLWithString:[NSString stringWithUTF8String:url.c_str()]];
    if (u) [[NSWorkspace sharedWorkspace] openURL:u];
}

void bringToFront(sf::Window& window) {
    [NSApp activateIgnoringOtherApps:YES];
    window.requestFocus();
}

float uiScale() { return 1.f; }

std::string uiFontPath() {
    for (const char* p : {"/System/Library/Fonts/Supplemental/Arial.ttf", "/Library/Fonts/Arial.ttf"}) {
        std::error_code ec;
        if (std::filesystem::exists(p, ec)) return p;
    }
    return "";
}

// ---------------------------------------------------------------------------
// Overlay: borderless, non-opaque SFML window above everything (also over full-screen
// apps and on every Space), ignoring the mouse, and excluded from screen sharing.
// ---------------------------------------------------------------------------
class MacOverlay : public Overlay {
public:
    MacOverlay() {
        NSRect frame = primaryScreen().frame;
        m_size = {static_cast<unsigned>(frame.size.width), static_cast<unsigned>(frame.size.height)};
        m_window.create(sf::VideoMode(m_size.x, m_size.y), "Graphos overlay", sf::Style::None);
        m_window.setVerticalSyncEnabled(false);
        // Borderless windows keep a 1x (point-sized) OpenGL surface (see cmake/sfml-retina.sed):
        // a Retina-sized canvas has 4x the pixels to redraw on every pen move, which costs
        // smoothness. getSize() is in the surface's units, which is what the canvas must match.
        m_size = m_window.getSize();

        NSWindow* w = nsWindow(m_window);
        GLint opaque = 0;
        [[(NSOpenGLView*)[w contentView] openGLContext] setValues:&opaque
                                                     forParameter:NSOpenGLContextParameterSurfaceOpacity];
        [w setBackgroundColor:[NSColor clearColor]];
        [w setOpaque:NO];
        [w setHasShadow:NO];
        [w setIgnoresMouseEvents:YES];
        [w setLevel:NSStatusWindowLevel];
        [w setCollectionBehavior:NSWindowCollectionBehaviorCanJoinAllSpaces |
                                 NSWindowCollectionBehaviorStationary |
                                 NSWindowCollectionBehaviorFullScreenAuxiliary |
                                 NSWindowCollectionBehaviorIgnoresCycle];
        // No NSWindowSharingNone: Zoom/Teams/OBS should show the drawings to your audience.
        // Only the phone preview leaves the overlay out (see SCKCapture).
        [w setFrame:frame display:NO];
        [w orderOut:nil];
        gOverlayWindowNumber = [w windowNumber];
    }

    sf::Vector2u size() const override { return m_size; }

    void present(Canvas& canvas, const sf::IntRect& dirty) override {
        if (dirty.width <= 0 || dirty.height <= 0) return;
        // The canvas is rendered in another OpenGL context. On macOS its changes are only
        // guaranteed to be visible here after that context flushes AND this one binds the
        // texture again; SFML skips re-binding "the same" texture, so without this the
        // overlay showed the previous state (the last dot appeared only with the next one).
        if (canvas.composite().setActive(true)) {
            glFlush();
            canvas.composite().setActive(false);
        }
        m_texture = &canvas.composite().getTexture();
        draw();
        m_refresh = 3;  // and draw again over the next frames, in case the GPU was still busy
    }

    void setVisible(bool v) override {
        NSWindow* w = nsWindow(m_window);
        // not sf::Window::setVisible: that would make the overlay the key window and steal focus
        if (v) [w orderFrontRegardless];
        else [w orderOut:nil];
    }

    void tick() override {
        sf::Event e;
        while (m_window.pollEvent(e)) {
        }
        if (m_refresh > 0 && m_texture) {
            --m_refresh;
            draw();
        }
    }

private:
    void draw() {
        if (!m_texture || !m_window.setActive(true)) return;
        m_window.resetGLStates();  // forget the cached texture binding: re-bind every time
        m_window.clear(sf::Color::Transparent);
        sf::Sprite sprite(*m_texture);
        // the canvas is premultiplied, which is also what the window compositor expects
        m_window.draw(sprite, sf::RenderStates(sf::BlendMode(sf::BlendMode::One, sf::BlendMode::OneMinusSrcAlpha)));
        m_window.display();
    }

    sf::RenderWindow m_window;
    sf::Vector2u m_size;
    const sf::Texture* m_texture = nullptr;
    int m_refresh = 0;
};

std::unique_ptr<Overlay> createOverlay() { return std::make_unique<MacOverlay>(); }

} // namespace platform

// ---------------------------------------------------------------------------
// Screen capture with ScreenCaptureKit (needs the Screen Recording permission).
// Only the drawing overlay is left out (the phone draws its own strokes); the Graphos
// window itself is included, so you can see and click it with the pointer tool.
// ---------------------------------------------------------------------------
@class GraphosStreamOutput;

struct SharedCapture {
    std::mutex m;
    std::vector<uint8_t> bgra;
    int w = 0, h = 0, stride = 0;
    bool hasFrame = false;
    std::atomic<bool> failed{false};
    std::atomic<bool> cancelled{false};
    SCStream* stream = nil;
    GraphosStreamOutput* output = nil;
};

@interface GraphosStreamOutput : NSObject <SCStreamOutput, SCStreamDelegate>
- (instancetype)initWithShared:(std::shared_ptr<SharedCapture>)shared;
@end

@implementation GraphosStreamOutput {
    std::shared_ptr<SharedCapture> _shared;
}

- (instancetype)initWithShared:(std::shared_ptr<SharedCapture>)shared {
    if ((self = [super init])) _shared = shared;
    return self;
}

- (void)stream:(SCStream*)stream didOutputSampleBuffer:(CMSampleBufferRef)sampleBuffer ofType:(SCStreamOutputType)type {
    if (type != SCStreamOutputTypeScreen || !CMSampleBufferIsValid(sampleBuffer)) return;
    // Idle frames (nothing changed) carry no image.
    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, false);
    if (attachments && CFArrayGetCount(attachments) > 0) {
        NSDictionary* info = (__bridge NSDictionary*)CFArrayGetValueAtIndex(attachments, 0);
        NSNumber* status = info[SCStreamFrameInfoStatus];
        if (status && status.integerValue != SCFrameStatusComplete) return;
    }
    CVImageBufferRef pb = CMSampleBufferGetImageBuffer(sampleBuffer);
    if (!pb) return;
    CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    const uint8_t* base = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pb));
    int w = static_cast<int>(CVPixelBufferGetWidth(pb));
    int h = static_cast<int>(CVPixelBufferGetHeight(pb));
    int stride = static_cast<int>(CVPixelBufferGetBytesPerRow(pb));
    if (base && w > 0 && h > 0) {
        std::lock_guard<std::mutex> l(_shared->m);
        _shared->bgra.assign(base, base + static_cast<size_t>(stride) * h);
        _shared->w = w;
        _shared->h = h;
        _shared->stride = stride;
        _shared->hasFrame = true;
    }
    CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
}

- (void)stream:(SCStream*)stream didStopWithError:(NSError*)error {
    _shared->failed = true;
}
@end

namespace platform {

class SCKCapture : public ScreenCapture {
public:
    SCKCapture() : m_shared(std::make_shared<SharedCapture>()) {}

    ~SCKCapture() override {
        m_shared->cancelled = true;
        SCStream* stream = nil;
        GraphosStreamOutput* output = nil;
        {
            std::lock_guard<std::mutex> l(m_shared->m);
            stream = m_shared->stream;
            output = m_shared->output;
            m_shared->stream = nil;
            m_shared->output = nil;
        }
        if (stream) {
            [stream stopCaptureWithCompletionHandler:^(NSError* error) {
                (void)output;  // keep the delegate alive until the stream has stopped
            }];
        }
    }

    bool grab(Frame& out, int maxWidth) override {
        if (!CGPreflightScreenCaptureAccess()) return false;
        if (!m_started) start(maxWidth);
        // the first frame takes a moment to arrive
        for (int i = 0; i < 30 && !m_shared->failed; ++i) {
            {
                std::lock_guard<std::mutex> l(m_shared->m);
                if (m_shared->hasFrame) {
                    downscaleToRgb(m_shared->bgra.data(), m_shared->w, m_shared->h, m_shared->stride, true,
                                   m_shared->w, m_shared->h, out.rgb);
                    out.width = m_shared->w;
                    out.height = m_shared->h;
                    return true;
                }
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
        return false;
    }

private:
    void start(int maxWidth) {
        m_started = true;
        std::shared_ptr<SharedCapture> shared = m_shared;
        dispatch_queue_t queue = dispatch_queue_create("graphos.capture", DISPATCH_QUEUE_SERIAL);
        const long overlayNumber = gOverlayWindowNumber;
        [SCShareableContent getShareableContentExcludingDesktopWindows:NO
                                                   onScreenWindowsOnly:NO
                                                     completionHandler:^(SCShareableContent* content, NSError* error) {
            if (!content || error || shared->cancelled) {
                shared->failed = true;
                return;
            }
            SCDisplay* display = nil;
            for (SCDisplay* d in content.displays)
                if (d.displayID == CGMainDisplayID()) display = d;
            if (!display) display = content.displays.firstObject;
            if (!display) {
                shared->failed = true;
                return;
            }
            NSMutableArray<SCWindow*>* excluded = [NSMutableArray array];
            for (SCWindow* w in content.windows)
                if (static_cast<long>(w.windowID) == overlayNumber) [excluded addObject:w];

            SCContentFilter* filter = [[SCContentFilter alloc] initWithDisplay:display excludingWindows:excluded];
            SCStreamConfiguration* cfg = [[SCStreamConfiguration alloc] init];
            size_t dw = static_cast<size_t>(display.width), dh = static_cast<size_t>(display.height);
            size_t tw = std::min(static_cast<size_t>(maxWidth), dw);
            cfg.width = tw;
            cfg.height = std::max<size_t>(1, dh * tw / std::max<size_t>(1, dw));
            cfg.minimumFrameInterval = CMTimeMake(1, 8);
            cfg.pixelFormat = kCVPixelFormatType_32BGRA;
            cfg.showsCursor = YES;
            cfg.queueDepth = 3;

            GraphosStreamOutput* output = [[GraphosStreamOutput alloc] initWithShared:shared];
            SCStream* stream = [[SCStream alloc] initWithFilter:filter configuration:cfg delegate:output];
            NSError* addError = nil;
            if (![stream addStreamOutput:output type:SCStreamOutputTypeScreen sampleHandlerQueue:queue error:&addError]) {
                shared->failed = true;
                return;
            }
            {
                std::lock_guard<std::mutex> l(shared->m);
                if (shared->cancelled) return;
                shared->stream = stream;
                shared->output = output;
            }
            [stream startCaptureWithCompletionHandler:^(NSError* startError) {
                if (startError) shared->failed = true;
            }];
        }];
    }

    std::shared_ptr<SharedCapture> m_shared;
    bool m_started = false;
};

std::unique_ptr<ScreenCapture> createScreenCapture() { return std::make_unique<SCKCapture>(); }

// ---------------------------------------------------------------------------
// Mouse via CGEvent (needs the Accessibility permission).
// ---------------------------------------------------------------------------
// Virtual key codes (the kVK_ values from Carbon's Events.h, which we don't otherwise need).
constexpr CGKeyCode kKeyControl = 0x3B, kKeyCommand = 0x37, kKeyEqual = 0x18, kKeyMinus = 0x1B;
constexpr CGKeyCode kKeyOption = 0x3A, kKeyShift = 0x38;
constexpr CGKeyCode kKeyLeft = 0x7B, kKeyRight = 0x7C, kKeyDown = 0x7D, kKeyUp = 0x7E;

class MacMouse : public Mouse {
public:
    void moveTo(float nx, float ny) override {
        std::lock_guard<std::mutex> l(m_mutex);
        CGRect b = CGDisplayBounds(CGMainDisplayID());
        CGPoint p = CGPointMake(b.origin.x + nx * (b.size.width - 1), b.origin.y + ny * (b.size.height - 1));
        postMove(p);
    }
    void moveBy(float dx, float dy) override {
        std::lock_guard<std::mutex> l(m_mutex);
        CGPoint p = current();
        p.x += dx;
        p.y += dy;
        postMove(clampToDisplays(p));
    }
    void button(Button b, bool down) override {
        std::lock_guard<std::mutex> l(m_mutex);
        CGPoint p = current();
        CGMouseButton cb = b == Button::Left ? kCGMouseButtonLeft : b == Button::Right ? kCGMouseButtonRight : kCGMouseButtonCenter;
        CGEventType t;
        if (b == Button::Left) t = down ? kCGEventLeftMouseDown : kCGEventLeftMouseUp;
        else if (b == Button::Right) t = down ? kCGEventRightMouseDown : kCGEventRightMouseUp;
        else t = down ? kCGEventOtherMouseDown : kCGEventOtherMouseUp;

        if (down) {  // macOS needs an explicit click count for double-clicks
            auto now = std::chrono::steady_clock::now();
            bool near = std::hypot(p.x - m_lastClickPos.x, p.y - m_lastClickPos.y) < 8.0;
            if (b == m_lastButton && near && now - m_lastClick < std::chrono::milliseconds(450)) ++m_clicks;
            else m_clicks = 1;
            m_lastClick = now;
            m_lastClickPos = p;
            m_lastButton = b;
        }
        if (b == Button::Left) m_leftDown = down;
        if (b == Button::Right) m_rightDown = down;

        CGEventRef e = CGEventCreateMouseEvent(nullptr, t, p, cb);
        CGEventSetIntegerValueField(e, kCGMouseEventClickState, m_clicks);
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }
    void scroll(float dx, float dy) override {
        std::lock_guard<std::mutex> l(m_mutex);
        m_sx += dx;
        m_sy += dy;
        int ix = static_cast<int>(m_sx), iy = static_cast<int>(m_sy);
        m_sx -= ix;
        m_sy -= iy;
        if (!ix && !iy) return;
        // positive = content moves down / right
        CGEventRef e = CGEventCreateScrollWheelEvent(nullptr, kCGScrollEventUnitPixel, 2, iy, ix);
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }
    // macOS trackpad defaults, via the Mission Control shortcuts:
    //   left/right = next/previous Space (or full-screen app), up = Mission Control,
    //   down = App Exposé (windows of the current app)
    void swipe(int /*fingers*/, Swipe dir) override {
        std::lock_guard<std::mutex> l(m_mutex);
        CGKeyCode arrow = dir == Swipe::Left    ? kKeyRight  // fingers left = the Space on the right
                          : dir == Swipe::Right ? kKeyLeft
                          : dir == Swipe::Up    ? kKeyUp
                                                : kKeyDown;
        // arrow keys carry the fn and keypad flags; Mission Control ignores them otherwise
        chord({{kKeyControl, kCGEventFlagMaskControl}}, arrow, kCGEventFlagMaskSecondaryFn | kCGEventFlagMaskNumericPad);
    }
    void zoom(int steps) override {  // Cmd + / Cmd -
        std::lock_guard<std::mutex> l(m_mutex);
        for (int i = 0; i < std::abs(steps); ++i)
            chord({{kKeyCommand, kCGEventFlagMaskCommand}}, steps > 0 ? kKeyEqual : kKeyMinus, 0);
    }

private:
    struct Modifier {
        CGKeyCode key;
        CGEventFlags flag;
    };
    static void postKey(CGKeyCode key, bool down, CGEventFlags flags) {
        CGEventRef e = CGEventCreateKeyboardEvent(nullptr, key, down);
        CGEventSetFlags(e, flags);
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }
    // Real modifier key presses around the key (a flag alone can leave e.g. the app switcher open).
    static void chord(std::initializer_list<Modifier> mods, CGKeyCode key, CGEventFlags keyFlags) {
        CGEventFlags flags = 0;
        for (const Modifier& m : mods) {
            flags |= m.flag;
            postKey(m.key, true, flags);
        }
        postKey(key, true, flags | keyFlags);
        postKey(key, false, flags | keyFlags);
        for (auto it = std::rbegin(mods); it != std::rend(mods); ++it) {
            flags &= ~it->flag;
            postKey(it->key, false, flags);
        }
    }
    static CGPoint current() {
        CGEventRef e = CGEventCreate(nullptr);
        CGPoint p = CGEventGetLocation(e);
        CFRelease(e);
        return p;
    }
    static CGPoint clampToDisplays(CGPoint p) {
        CGDirectDisplayID ids[16];
        uint32_t n = 0;
        CGGetActiveDisplayList(16, ids, &n);
        for (uint32_t i = 0; i < n; ++i)
            if (CGRectContainsPoint(CGDisplayBounds(ids[i]), p)) return p;
        CGRect b = CGDisplayBounds(CGMainDisplayID());  // off every screen: clamp to the main one
        p.x = std::min(std::max(p.x, b.origin.x), b.origin.x + b.size.width - 1);
        p.y = std::min(std::max(p.y, b.origin.y), b.origin.y + b.size.height - 1);
        return p;
    }
    void postMove(CGPoint p) {
        CGEventType t = m_leftDown ? kCGEventLeftMouseDragged : m_rightDown ? kCGEventRightMouseDragged : kCGEventMouseMoved;
        CGMouseButton b = m_rightDown && !m_leftDown ? kCGMouseButtonRight : kCGMouseButtonLeft;
        CGEventRef e = CGEventCreateMouseEvent(nullptr, t, p, b);
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }

    std::mutex m_mutex;
    bool m_leftDown = false, m_rightDown = false;
    float m_sx = 0, m_sy = 0;
    int m_clicks = 1;
    Button m_lastButton = Button::Left;
    CGPoint m_lastClickPos = CGPointMake(-1000, -1000);
    std::chrono::steady_clock::time_point m_lastClick;

public:
    // ---- pen tablet mode: tablet events like a tablet driver posts them ----
    // A proximity event when the pen comes near / leaves (pen or eraser), then mouse events
    // marked as tablet points that carry pressure and tilt. Apps that support tablets (Krita,
    // Photoshop, GIMP...) read those; others just see the mouse. Needs Accessibility, like the
    // rest of mouse control.
    bool pen(const PenState& s, std::string& /*why*/) override {
        std::lock_guard<std::mutex> l(m_mutex);
        const PenState was = m_pen;
        if (!s.inRange && !was.inRange) return true;
        if (was.inRange && s.inRange && was.eraser != s.eraser) {  // turned the pen around
            if (was.contact) postTablet(kCGEventLeftMouseUp, was, false);
            proximity(false, was.eraser);
        }
        const bool near = was.inRange && was.eraser == s.eraser;
        if (s.inRange && !near) proximity(true, s.eraser);
        const bool wasDown = near && was.contact;
        if (s.inRange) {
            CGEventType type = s.contact ? (wasDown ? kCGEventLeftMouseDragged : kCGEventLeftMouseDown)
                                         : (wasDown ? kCGEventLeftMouseUp : kCGEventMouseMoved);
            postTablet(type, s, s.contact);
        } else {
            if (was.contact) postTablet(kCGEventLeftMouseUp, was, false);
            proximity(false, was.eraser);
        }
        m_pen = s;
        m_leftDown = s.inRange && s.contact;
        return true;
    }

    bool keys(const std::vector<std::string>& combo) override {
        std::lock_guard<std::mutex> l(m_mutex);
        std::vector<Modifier> mods;
        CGKeyCode key = 0xFFFF;
        CGEventFlags keyFlags = 0;
        for (const std::string& k : combo) {
            if (k == "mod" || k == "cmd" || k == "meta" || k == "win") mods.push_back({kKeyCommand, kCGEventFlagMaskCommand});
            else if (k == "ctrl") mods.push_back({kKeyControl, kCGEventFlagMaskControl});
            else if (k == "alt") mods.push_back({kKeyOption, kCGEventFlagMaskAlternate});
            else if (k == "shift") mods.push_back({kKeyShift, kCGEventFlagMaskShift});
            else {
                key = keyCodeFor(k);
                if (key == 0xFFFF) return false;
                if (key >= kKeyLeft && key <= kKeyUp) keyFlags = kCGEventFlagMaskSecondaryFn | kCGEventFlagMaskNumericPad;
            }
        }
        if (key == 0xFFFF) return false;
        chordList(mods, key, keyFlags);
        return true;
    }

private:
    static constexpr int64_t kPenDeviceId = 0x47;  // any id, the same in proximity and point events
    PenState m_pen;

    CGPoint penPoint(const PenState& s) const {
        CGRect b = CGDisplayBounds(CGMainDisplayID());
        return CGPointMake(b.origin.x + s.x * (b.size.width - 1), b.origin.y + s.y * (b.size.height - 1));
    }

    void postTablet(CGEventType type, const PenState& s, bool contact) {
        CGEventRef e = CGEventCreateMouseEvent(nullptr, type, penPoint(s), kCGMouseButtonLeft);
        if (!e) return;
        CGEventSetIntegerValueField(e, kCGMouseEventSubtype, kCGEventMouseSubtypeTabletPoint);
        const double pressure = contact ? std::max(0.001, static_cast<double>(s.pressure)) : 0.0;
        CGEventSetDoubleValueField(e, kCGMouseEventPressure, pressure);
        CGEventSetDoubleValueField(e, kCGTabletEventPointPressure, pressure);
        CGEventSetDoubleValueField(e, kCGTabletEventTiltX, s.tiltX / 90.0);
        CGEventSetDoubleValueField(e, kCGTabletEventTiltY, s.tiltY / 90.0);
        CGEventSetIntegerValueField(e, kCGTabletEventDeviceID, kPenDeviceId);
        CGEventSetIntegerValueField(e, kCGTabletEventPointX, static_cast<int64_t>(s.x * 32767));
        CGEventSetIntegerValueField(e, kCGTabletEventPointY, static_cast<int64_t>(s.y * 32767));
        CGEventSetIntegerValueField(e, kCGTabletEventPointButtons, (contact ? 1 : 0) | (s.barrel ? 2 : 0));
        if (type == kCGEventLeftMouseDown || type == kCGEventLeftMouseUp) CGEventSetIntegerValueField(e, kCGMouseEventClickState, 1);
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }

    void proximity(bool enter, bool eraser) {
        CGEventRef e = CGEventCreate(nullptr);
        if (!e) return;
        CGEventSetType(e, kCGEventTabletProximity);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventVendorID, 0x1d6b);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventTabletID, 1);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventPointerID, eraser ? 2 : 1);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventDeviceID, kPenDeviceId);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventSystemTabletID, 1);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventVendorPointerType, eraser ? 0x080A : 0x0802);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventPointerType, eraser ? 3 : 1);  // NX_TABLET_POINTER_ERASER / _PEN
        // device id, abs x/y, buttons, tilt x/y, pressure (NX_TABLET_CAPABILITY_* bits)
        CGEventSetIntegerValueField(e, kCGTabletProximityEventCapabilityMask, 0x0001 | 0x0002 | 0x0004 | 0x0040 | 0x0080 | 0x0100 | 0x0400);
        CGEventSetIntegerValueField(e, kCGTabletProximityEventEnterProximity, enter ? 1 : 0);
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }

    void chordList(const std::vector<Modifier>& mods, CGKeyCode key, CGEventFlags keyFlags) {
        CGEventFlags flags = 0;
        for (const Modifier& m : mods) {
            flags |= m.flag;
            postKey(m.key, true, flags);
        }
        postKey(key, true, flags | keyFlags);
        postKey(key, false, flags | keyFlags);
        for (auto it = mods.rbegin(); it != mods.rend(); ++it) {
            flags &= ~it->flag;
            postKey(it->key, false, flags);
        }
    }

    // US layout key positions (kVK_ANSI_* and friends from Carbon's Events.h)
    static CGKeyCode keyCodeFor(const std::string& k) {
        static const std::pair<const char*, CGKeyCode> names[] = {
            {"a", 0x00}, {"s", 0x01}, {"d", 0x02}, {"f", 0x03}, {"h", 0x04}, {"g", 0x05}, {"z", 0x06},
            {"x", 0x07}, {"c", 0x08}, {"v", 0x09}, {"b", 0x0B}, {"q", 0x0C}, {"w", 0x0D}, {"e", 0x0E},
            {"r", 0x0F}, {"y", 0x10}, {"t", 0x11}, {"1", 0x12}, {"2", 0x13}, {"3", 0x14}, {"4", 0x15},
            {"6", 0x16}, {"5", 0x17}, {"equal", 0x18}, {"9", 0x19}, {"7", 0x1A}, {"minus", 0x1B},
            {"8", 0x1C}, {"0", 0x1D}, {"bracketright", 0x1E}, {"o", 0x1F}, {"u", 0x20},
            {"bracketleft", 0x21}, {"i", 0x22}, {"p", 0x23}, {"enter", 0x24}, {"l", 0x25}, {"j", 0x26},
            {"k", 0x28}, {"n", 0x2D}, {"m", 0x2E}, {"tab", 0x30}, {"space", 0x31},
            {"backspace", 0x33}, {"escape", 0x35}, {"delete", 0x75}, {"left", kKeyLeft},
            {"right", kKeyRight}, {"down", kKeyDown}, {"up", kKeyUp}, {"f1", 0x7A}, {"f2", 0x78},
            {"f3", 0x63}, {"f4", 0x76}, {"f5", 0x60}, {"f6", 0x61}, {"f7", 0x62}, {"f8", 0x64},
            {"f9", 0x65}, {"f10", 0x6D}, {"f11", 0x67}, {"f12", 0x6F},
        };
        for (const auto& n : names)
            if (k == n.first) return n.second;
        return 0xFFFF;
    }
};

std::unique_ptr<Mouse> createMouse() { return std::make_unique<MacMouse>(); }

// ---------------------------------------------------------------------------
// Permissions. Requesting adds Graphos to the list in System Settings, and we open the
// right page so the user only has to flip one switch.
// ---------------------------------------------------------------------------
bool handleCommandLine(int&) { return false; }

// ---------------------------------------------------------------------------
// Bring the panel back from the Dock. AppKit only restores windows on a Dock click when the
// app has no visible window - but the drawing overlay counts as one, so nothing happened.
// ---------------------------------------------------------------------------
namespace {
void showPanel() {
    NSWindow* panel = gPanel;
    if (!panel) return;
    [NSApp unhide:nil];
    if ([panel isMiniaturized]) [panel deminiaturize:nil];
    [panel makeKeyAndOrderFront:nil];
    [NSApp activateIgnoringOtherApps:YES];
}

BOOL reopenHandler(id, SEL, NSApplication*, BOOL) {
    showPanel();
    return NO;  // handled
}
} // namespace

void registerPanel(sf::Window& window) {
    gPanel = (__bridge NSWindow*)window.getSystemHandle();

    // Dock icon clicked while Graphos is already running
    SEL sel = @selector(applicationShouldHandleReopen:hasVisibleWindows:);
    id delegate = [NSApp delegate];
    if (delegate && ![delegate respondsToSelector:sel]) {
        NSString* types = [NSString stringWithFormat:@"%s@:@%s", @encode(BOOL), @encode(BOOL)];
        class_addMethod([delegate class], sel, reinterpret_cast<IMP>(reopenHandler), types.UTF8String);
    }
    // Switching to Graphos (Dock, Cmd+Tab) while its window is minimised or hidden
    [[NSNotificationCenter defaultCenter] addObserverForName:NSApplicationDidBecomeActiveNotification
                                                      object:nil
                                                       queue:[NSOperationQueue mainQueue]
                                                  usingBlock:^(NSNotification* note) {
        (void)note;
        NSWindow* panel = gPanel;
        if (panel && (![panel isVisible] || [panel isMiniaturized])) showPanel();
    }];
}
FirewallState firewallState() { return FirewallState::Ok; }
void setupFirewall() {}
bool needsPermissions() { return true; }
bool hasScreenRecordingPermission() { return CGPreflightScreenCaptureAccess(); }

void requestScreenRecordingPermission() {
    CGRequestScreenCaptureAccess();
    openUrl("x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture");
}

bool hasAccessibilityPermission() { return AXIsProcessTrusted(); }

void requestAccessibilityPermission() {
    NSDictionary* opts = @{(__bridge NSString*)kAXTrustedCheckOptionPrompt : @YES};
    AXIsProcessTrustedWithOptions((__bridge CFDictionaryRef)opts);  // adds Graphos to the list
    openUrl("x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility");
}

void resetPermissions() {
    NSString* bundleId = [[NSBundle mainBundle] bundleIdentifier];
    if (bundleId.length) {
        for (NSString* service in @[ @"ScreenCapture", @"Accessibility" ]) {
            NSTask* task = [[NSTask alloc] init];
            task.launchPath = @"/usr/bin/tccutil";
            task.arguments = @[ @"reset", service, bundleId ];
            @try {
                [task launch];
                [task waitUntilExit];
            } @catch (NSException*) {
            }
        }
    }
    requestScreenRecordingPermission();  // adds a fresh entry and opens System Settings
}

void relaunch() {
    NSString* path = [[NSBundle mainBundle] bundlePath];
    if ([path hasSuffix:@".app"]) {
        // start the new copy after this one has exited (it needs our network port)
        NSTask* task = [[NSTask alloc] init];
        task.launchPath = @"/bin/sh";
        task.arguments = @[ @"-c", [NSString stringWithFormat:@"sleep 1; /usr/bin/open -n \"%@\"", path] ];
        [task launch];
    }
    std::_Exit(0);
}

} // namespace platform
