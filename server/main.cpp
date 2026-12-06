
//linux: g++ -std=c++17 -o Graphos main.cpp -lsfml-network -lsfml-graphics -lsfml-window -lsfml-system -lX11 -lXext -lpthread
/* os X: clang++ -std=c++17 main.cpp Transparent.mm \
  -I/opt/homebrew/opt/sfml@2/include \
  -L/opt/homebrew/opt/sfml@2/lib \
  -lsfml-graphics -lsfml-window -lsfml-system -lsfml-network \
  -framework Cocoa \
  -Wl,-rpath,/opt/homebrew/opt/sfml@2/lib  */
/* windows (MinGW, single static .exe; see .github/workflows/build.yml):
   g++ -std=c++17 -O2 -DSFML_STATIC -I SFML/include main.cpp -o Graphos.exe -L SFML/lib \
     -lsfml-graphics-s -lsfml-window-s -lsfml-network-s -lsfml-system-s \
     -lopengl32 -lfreetype -lwinmm -lgdi32 -lws2_32 -static */

/*
 * Protocol (one persistent TCP connection on port 5557, one command per line).
 * (Not 5000: macOS 12+ uses port 5000 for its AirPlay Receiver.)
 * Coordinates are normalised to 0..1 so phone and desktop resolutions don't matter.
 *   D x y   pen down (start a new stroke)
 *   M x y   pen moved (continue the stroke)
 *   U       pen up
 *   C       clear everything
 * Any other line (e.g. the pairing hello) is ignored.
 */

#ifdef _WIN32
    #define NOMINMAX // keep <windows.h> from defining min/max macros
#endif
#include <SFML/Graphics.hpp>
#include <SFML/Network.hpp>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <iostream>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#define debug false
static void print(const std::string& str) {
    if (debug) std::cout << str << std::endl;
}

static const float STROKE_WIDTH = 6.f; // in desktop pixels

// ---------------------------------------------------------------------------
// Events shared between the network threads and the GUI (main) thread
// ---------------------------------------------------------------------------
struct DrawEvent {
    char type;   // 'D', 'M', 'U', 'C'
    float x, y;  // normalised 0..1
};

static std::mutex eventMutex;
static std::vector<DrawEvent> pendingEvents;

static void pushEvent(const DrawEvent& e) {
    std::lock_guard<std::mutex> lock(eventMutex);
    pendingEvents.push_back(e);
}

// ---------------------------------------------------------------------------
// Platform specific transparency
//   Windows: layered window with a colour key -> every magenta pixel is see-through and click-through.
//   Linux:   X Shape extension; the mask is updated incrementally with the same line segments we draw.
//   macOS:   non-opaque NSWindow (Transparent.mm), cleared to transparent.
// ---------------------------------------------------------------------------
#if defined(SFML_SYSTEM_WINDOWS)
    #include <windows.h>
    static const sf::Color CLEAR_COLOR(255, 0, 255);

    struct Overlay {
        void init(sf::RenderWindow& window) {
            HWND hwnd = window.getSystemHandle();
            SetWindowLong(hwnd, GWL_EXSTYLE,
                          GetWindowLong(hwnd, GWL_EXSTYLE) | WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOOLWINDOW);
            SetLayeredWindowAttributes(hwnd, RGB(255, 0, 255), 0, LWA_COLORKEY);
            raise(window);
        }
        void raise(sf::RenderWindow& window) {
            SetWindowPos(window.getSystemHandle(), HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
        }
        void dot(float, float) {}
        void segment(float, float, float, float) {}
        void clear() {}
        void commit() {}
    };

#elif defined(SFML_SYSTEM_LINUX)
    #include <X11/Xlib.h>
    #include <X11/Xutil.h>
    #include <X11/extensions/shape.h>
    #undef None // clashes with sf::Style::None
    static const sf::Color CLEAR_COLOR = sf::Color::Black; // never visible: masked out

    struct Overlay {
        Display* display = nullptr;
        ::Window wnd = 0;
        Pixmap mask = 0;
        GC gc = nullptr;
        unsigned int w = 0, h = 0;
        bool dirty = false;

        void init(sf::RenderWindow& window) {
            display = XOpenDisplay(nullptr);
            wnd = window.getSystemHandle();
            w = window.getSize().x;
            h = window.getSize().y;
            int ev, err;
            if (!display || !XShapeQueryExtension(display, &ev, &err)) {
                std::cerr << "X Shape extension not available; overlay will not be transparent.\n";
                return;
            }
            mask = XCreatePixmap(display, wnd, w, h, 1);
            gc = XCreateGC(display, mask, 0, nullptr);
            // Mask line is 1px thinner than what SFML draws so mask edges never show the background.
            int lw = std::max(1, (int)STROKE_WIDTH - 1);
            XSetLineAttributes(display, gc, lw, LineSolid, CapRound, JoinRound);
            clear();
            commit();
            // Make the whole window click-through (empty input shape).
            XShapeCombineRectangles(display, wnd, ShapeInput, 0, 0, nullptr, 0, ShapeSet, Unsorted);
            raise(window);
        }
        void raise(sf::RenderWindow&) { // always on top
            if (!display) return;
            Atom wmState = XInternAtom(display, "_NET_WM_STATE", False);
            Atom above = XInternAtom(display, "_NET_WM_STATE_ABOVE", False);
            XEvent xe;
            std::memset(&xe, 0, sizeof(xe));
            xe.type = ClientMessage;
            xe.xclient.window = wnd;
            xe.xclient.message_type = wmState;
            xe.xclient.format = 32;
            xe.xclient.data.l[0] = 1;
            xe.xclient.data.l[1] = above;
            xe.xclient.data.l[3] = 1;
            XSendEvent(display, DefaultRootWindow(display), False,
                       SubstructureNotifyMask | SubstructureRedirectMask, &xe);
            XFlush(display);
        }
        void dot(float x, float y) {
            if (!gc) return;
            int r = std::max(1, (int)STROKE_WIDTH / 2);
            XSetForeground(display, gc, 1);
            XFillArc(display, mask, gc, (int)x - r, (int)y - r, 2 * r, 2 * r, 0, 360 * 64);
            dirty = true;
        }
        void segment(float x0, float y0, float x1, float y1) {
            if (!gc) return;
            XSetForeground(display, gc, 1);
            XDrawLine(display, mask, gc, (int)x0, (int)y0, (int)x1, (int)y1);
            dirty = true;
        }
        void clear() {
            if (!gc) return;
            XSetForeground(display, gc, 0);
            XFillRectangle(display, mask, gc, 0, 0, w, h);
            dirty = true;
        }
        void commit() { // at most once per frame
            if (!gc || !dirty) return;
            XShapeCombineMask(display, wnd, ShapeBounding, 0, 0, mask, ShapeSet);
            XFlush(display);
            dirty = false;
        }
    };

#elif defined(SFML_SYSTEM_MACOS)
    bool setShape(sf::WindowHandle handle, const sf::Image& image); // Transparent.mm
    #include <objc/message.h>
    #include <objc/runtime.h>
    static const sf::Color CLEAR_COLOR = sf::Color::Transparent;

    struct Overlay {
        void init(sf::RenderWindow& window) {
            setShape(window.getSystemHandle(), sf::Image());
            id nsWindow = reinterpret_cast<id>(window.getSystemHandle());
            ((void (*)(id, SEL, long))objc_msgSend)(nsWindow, sel_registerName("setLevel:"), 24);           // status level
            ((void (*)(id, SEL, BOOL))objc_msgSend)(nsWindow, sel_registerName("setIgnoresMouseEvents:"), YES); // click-through
        }
        void raise(sf::RenderWindow&) {}
        void dot(float, float) {}
        void segment(float, float, float, float) {}
        void clear() {}
        void commit() {}
    };

#else
    static const sf::Color CLEAR_COLOR = sf::Color::Transparent;
    struct Overlay {
        void init(sf::RenderWindow&) {}
        void raise(sf::RenderWindow&) {}
        void dot(float, float) {}
        void segment(float, float, float, float) {}
        void clear() {}
        void commit() {}
    };
#endif

// ---------------------------------------------------------------------------
// GUI: must run on the main thread (required by macOS/Cocoa).
// Strokes are drawn incrementally into a RenderTexture, so the cost per frame
// does not grow with the amount of ink on screen.
// ---------------------------------------------------------------------------
static void drawDot(sf::RenderTarget& rt, sf::Vector2f p) {
    sf::CircleShape c(STROKE_WIDTH / 2.f, 16);
    c.setOrigin(STROKE_WIDTH / 2.f, STROKE_WIDTH / 2.f);
    c.setPosition(p);
    c.setFillColor(sf::Color::White);
    rt.draw(c);
}

static void drawSegment(sf::RenderTarget& rt, sf::Vector2f a, sf::Vector2f b) {
    sf::Vector2f d = b - a;
    float len = std::sqrt(d.x * d.x + d.y * d.y);
    if (len > 0.01f) {
        sf::RectangleShape r(sf::Vector2f(len, STROKE_WIDTH));
        r.setOrigin(0.f, STROKE_WIDTH / 2.f);
        r.setPosition(a);
        r.setRotation(std::atan2(d.y, d.x) * 180.f / 3.14159265f);
        r.setFillColor(sf::Color::White);
        rt.draw(r);
    }
    drawDot(rt, b); // round join
}

static void runOverlay() {
    sf::VideoMode desktop = sf::VideoMode::getDesktopMode();
    sf::RenderWindow window(sf::VideoMode(desktop.width, desktop.height), "Graphos", sf::Style::None);
    window.setPosition(sf::Vector2i(0, 0));
    window.setVerticalSyncEnabled(true);

    const sf::Vector2u size = window.getSize();
    sf::RenderTexture canvas;
    if (!canvas.create(size.x, size.y)) {
        std::cerr << "Could not create render texture\n";
        return;
    }
    canvas.clear(sf::Color::Transparent);
    canvas.display();
    sf::Sprite canvasSprite(canvas.getTexture());

    Overlay overlay;
    overlay.init(window);

    bool hasInk = false;
    bool visible = true;
    bool penDown = false;
    sf::Vector2f last;
    std::vector<DrawEvent> events;

    while (window.isOpen()) {
        sf::Event ev;
        while (window.pollEvent(ev)) {
            if (ev.type == sf::Event::Closed) window.close();
        }

        {
            std::lock_guard<std::mutex> lock(eventMutex);
            events.swap(pendingEvents);
        }

        bool canvasChanged = false;
        for (const DrawEvent& e : events) {
            sf::Vector2f p(e.x * size.x, e.y * size.y);
            switch (e.type) {
                case 'D':
                    drawDot(canvas, p);
                    overlay.dot(p.x, p.y);
                    last = p;
                    penDown = true;
                    hasInk = canvasChanged = true;
                    break;
                case 'M':
                    if (!penDown) { // tolerate a missing 'D'
                        drawDot(canvas, p);
                        overlay.dot(p.x, p.y);
                    } else {
                        drawSegment(canvas, last, p);
                        overlay.segment(last.x, last.y, p.x, p.y);
                    }
                    last = p;
                    penDown = true;
                    hasInk = canvasChanged = true;
                    break;
                case 'U':
                    penDown = false;
                    break;
                case 'C':
                    canvas.clear(sf::Color::Transparent);
                    overlay.clear();
                    penDown = false;
                    hasInk = false;
                    canvasChanged = true;
                    break;
            }
        }
        events.clear();
        if (canvasChanged) canvas.display();
        overlay.commit();

        // Hide the window entirely when there is nothing to show.
        if (hasInk != visible) {
            window.setVisible(hasInk);
            visible = hasInk;
            if (visible) overlay.raise(window); // re-assert always-on-top after re-mapping
        }

        if (visible) {
            window.clear(CLEAR_COLOR);
            window.draw(canvasSprite);
            window.display();
        } else {
            sf::sleep(sf::milliseconds(16));
        }
    }
}

// ---------------------------------------------------------------------------
// Networking
// ---------------------------------------------------------------------------
static void broadcastLoop() {
    // Keep announcing ourselves forever so the phone can (re)pair at any time.
    sf::UdpSocket socket;
    const std::string message = "Hello from Graphos Desktop app";
    while (true) {
        socket.send(message.c_str(), message.size(), sf::IpAddress::Broadcast, 5555);
        std::this_thread::sleep_for(std::chrono::milliseconds(500));
    }
}

static void handleLine(const std::string& line) {
    if (line.empty()) return;
    std::istringstream in(line);
    char type = 0;
    float x = 0.f, y = 0.f;
    in >> type;
    if (type == 'D' || type == 'M') {
        if (!(in >> x >> y)) return;
        x = std::min(std::max(x, 0.f), 1.f);
        y = std::min(std::max(y, 0.f), 1.f);
        pushEvent({type, x, y});
    } else if (type == 'U' || type == 'C') {
        pushEvent({type, 0.f, 0.f});
    } else {
        print("Ignoring: " + line);
    }
}

static void clientLoop(std::unique_ptr<sf::TcpSocket> client) {
    print("Connection from " + client->getRemoteAddress().toString());
    std::string buffer;
    char chunk[4096];
    std::size_t received = 0;
    while (client->receive(chunk, sizeof(chunk), received) == sf::Socket::Done) {
        buffer.append(chunk, received);
        std::size_t pos;
        while ((pos = buffer.find('\n')) != std::string::npos) {
            handleLine(buffer.substr(0, pos));
            buffer.erase(0, pos + 1);
        }
        if (buffer.size() > 1 << 16) buffer.clear(); // garbage guard
    }
    print("Client disconnected");
}

static void serverLoop() {
    sf::TcpListener listener;
    const unsigned short port = 5557; // must match serverPort in the Android app
    if (listener.listen(port) != sf::Socket::Done) {
        std::cerr << "Error: port " << port << " is already in use. Is another copy of Graphos running?\n"
                  << "Check what holds it with:  lsof -nP -iTCP:" << port << " -sTCP:LISTEN\n";
        std::exit(-1);
    }
    while (true) {
        auto client = std::make_unique<sf::TcpSocket>();
        if (listener.accept(*client) != sf::Socket::Done) continue;
        std::thread(clientLoop, std::move(client)).detach();
    }
}

int main() {
#if defined(SFML_SYSTEM_LINUX)
    XInitThreads();
#endif
    std::thread(serverLoop).detach();
    std::thread(broadcastLoop).detach();
    runOverlay(); // GUI on the main thread
    return 0;
}
