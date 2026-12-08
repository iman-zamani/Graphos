#pragma once
// Everything that differs between Windows, macOS and Linux lives behind this interface.
// Implementations: platform_windows.cpp, platform_macos.mm, platform_linux.cpp.

#include <SFML/Graphics.hpp>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

class Canvas;

namespace platform {

// Call first thing in main() (DPI awareness on Windows, X threads on Linux, ...).
void init();
// Handles special command-line modes (e.g. the elevated firewall helper on Windows).
// Returns true if the process should exit afterwards with `exitCode`.
bool handleCommandLine(int& exitCode);
// Lets the platform know which window is the control panel (macOS: re-open it from the Dock).
void registerPanel(sf::Window& window);

std::string computerName();
// Directory for settings / paired phones; created if missing.
std::string configDir();
void openUrl(const std::string& url);
// Bring the control panel to the front (used when a phone asks to pair).
void bringToFront(sf::Window& window);
// UI scale factor for high-DPI screens (1.0 = 96 dpi).
float uiScale();
// A nice system font for the control panel, or "" to use the built-in one.
std::string uiFontPath();

// ---------------------------------------------------------------------------
// Overlay: transparent, click-through, always-on-top window over the main screen.
// The canvas texture is PREMULTIPLIED alpha.
// ---------------------------------------------------------------------------
class Overlay {
public:
    virtual ~Overlay() = default;
    // Size of the main screen, in the same units the overlay and mouse use.
    virtual sf::Vector2u size() const = 0;
    // Show the part of the canvas inside `dirty` (nothing if dirty is empty).
    virtual void present(Canvas& canvas, const sf::IntRect& dirty) = 0;
    virtual void setVisible(bool visible) = 0;
    // Called every frame: process OS messages, re-assert topmost now and then.
    virtual void tick() = 0;
};
std::unique_ptr<Overlay> createOverlay();

// ---------------------------------------------------------------------------
// Screen capture of the main screen, scaled to at most maxWidth pixels wide.
// Runs on a background thread. Frames are tightly packed RGB (3 bytes/pixel).
// ---------------------------------------------------------------------------
struct Frame {
    int width = 0, height = 0;
    std::vector<uint8_t> rgb;
};
class ScreenCapture {
public:
    virtual ~ScreenCapture() = default;
    // Returns false if no frame could be captured (e.g. missing permission).
    virtual bool grab(Frame& out, int maxWidth) = 0;
};
std::unique_ptr<ScreenCapture> createScreenCapture();

// ---------------------------------------------------------------------------
// Mouse control. Absolute positions are normalised 0..1 over the main screen.
// Safe to call from any thread.
// ---------------------------------------------------------------------------
enum class Button { Left = 0, Right = 1, Middle = 2 };
enum class Swipe { Left, Right, Up, Down };  // the direction the fingers moved

// One sample of the phone used as a pen tablet (pen tablet mode).
struct PenState {
    float x = 0.f, y = 0.f;          // 0..1 on the main screen
    float pressure = 0.f;            // 0..1
    float tiltX = 0.f, tiltY = 0.f;  // degrees, -90..90
    bool inRange = false;            // the pen is near the screen (hovering or touching)
    bool contact = false;            // touching
    bool eraser = false;             // the eraser end
    bool barrel = false;             // side button held
};
class Mouse {
public:
    virtual ~Mouse() = default;
    virtual void moveTo(float nx, float ny) = 0;
    virtual void moveBy(float dx, float dy) = 0;           // screen pixels
    virtual void button(Button b, bool down) = 0;
    virtual void scroll(float dx, float dy) = 0;           // pixels; +dy = content moves down
    // A three- or four-finger swipe: does what this OS's own touchpad does for it
    // (switch Spaces / desktops / apps, Mission Control / Task View, ...) via its keyboard shortcut.
    virtual void swipe(int fingers, Swipe dir) = 0;
    // Pinch: zoom the app under the pointer by `steps` (+ in, - out), like Ctrl/Cmd + and -.
    virtual void zoom(int steps) = 0;
    // Pen tablet input with pressure and tilt, as drawing apps (Krita, Photoshop, GIMP...) expect
    // from a real tablet. Returns false with the reason in `why` if this computer can't do it.
    virtual bool pen(const PenState& s, std::string& why) = 0;
    // A keyboard shortcut, e.g. {"mod", "shift", "z"}. "mod" is Cmd on macOS and Ctrl elsewhere.
    // Returns false if a key name is unknown.
    virtual bool keys(const std::vector<std::string>& combo) = 0;
};
std::unique_ptr<Mouse> createMouse();

// ---------------------------------------------------------------------------
// Permissions (macOS only; always "granted" elsewhere)
// ---------------------------------------------------------------------------
// Windows Firewall: is the "allow Graphos" rule missing? (always false elsewhere)
enum class FirewallState { Ok, NeedsSetup, Working };
FirewallState firewallState();
// Asks for administrator rights (UAC) and adds the rule. Returns immediately.
void setupFirewall();

bool needsPermissions();                 // true on macOS
bool hasScreenRecordingPermission();
void requestScreenRecordingPermission();
bool hasAccessibilityPermission();       // needed to control the mouse
void requestAccessibilityPermission();
void relaunch();                         // restart the app (macOS applies screen recording permission on restart)
// Forget Graphos' Screen Recording + Accessibility entries (e.g. ones made for an older build,
// which still show as "on" in System Settings but don't count) and ask again.
void resetPermissions();

} // namespace platform
