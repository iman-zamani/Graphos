#pragma once
// Networking between the desktop and the phone.
//
// Discovery: every second the desktop broadcasts on UDP 5555, out of every network interface:
//     GRAPHOS 2 <serverId> <tcpPort> <computer name>
// The phone may also broadcast "GRAPHOS? 2" to UDP 5556; the desktop answers it directly
// with the same line. Over USB (adb reverse) the phone sends "GRAPHOS? 2" as the first line on
// TCP 5557 instead, and gets that line back.
//
// Session: one TCP connection (port 5557), text lines in both directions, plus binary JPEG frames.
//   phone -> desktop
//     HELLO 2 <deviceId> <token or -> <phone name>     first line
//     S <rrggbbaa> <width> <P|H|E|L> style: colour, width as a fraction of screen height,
//                                    Pen / Highlighter / Eraser / straight Line
//                                    (a Line stroke is one line from D to the latest M)
//     D x y | M x y | U              pen down / move / up (x, y in 0..1)
//     C | Z                          clear / undo last stroke
//     X <k>                          retract a stroke: the k-th from the end (0 = the last one).
//                                    Sent by palm rejection when a stroke turns out to be a palm.
//     PV 0|1|2                       stop / start sending the screen preview (2: sharper, for a
//                                    phone that shows it as a full mirror)
//     MA x y                         move mouse to (0..1)
//     MR dx dy                       move mouse by pixels
//     MB <0|1|2> <0|1>               left/right/middle button up/down
//     MW dx dy                       scroll by pixels (+dy: content moves down)
//     MG <3|4> <L|R|U|D>             three/four-finger swipe (the way the fingers moved); the
//                                    computer does what its own touchpad does for that swipe
//     MZ <steps>                     pinch: zoom in (+) or out (-) by steps, like Ctrl/Cmd +/-
//     T <H|D|M|U|L> x y pressure tiltX tiltY flags
//                                    pen tablet mode: H hover, D touch down, M move while
//                                    touching, U lift (still near), L leave; x, y 0..1 on the
//                                    main screen; pressure 0..1; tilt in degrees;
//                                    flags 1 = eraser end, 2 = side button
//     K <key>+<key>...               keyboard shortcut, e.g. K mod+z (mod = Cmd on macOS,
//                                    Ctrl elsewhere), K bracketleft
//     PING
//     BYE                            leaving: the drawing is cleared (also 3 s after a dropped link)
//   desktop -> phone
//     WAIT                           waiting for the user to approve this phone on the desktop
//     OK <token> <screenW> <screenH> <computer name>
//     CAPS <word>...                 right after OK: what this version supports (retract, ...).
//                                    Older desktops don't send it; phones ignore unknown lines.
//     NOTE <text>                    a message to show on the phone
//     DENY | BUSY | BYE | PONG
//     CLR                            drawing was cleared on the desktop
//     FRAME <bytes> <w> <h>\n<JPEG bytes>

#include "canvas.h"
#include "config.h"
#include "platform.h"

#include <SFML/Network.hpp>
#include <atomic>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

constexpr unsigned short kDiscoveryPort = 5555;
constexpr unsigned short kTcpPort = 5557;
constexpr unsigned short kProbePort = 5556;

struct DrawEvent {
    enum Type { Style, Down, Move, Up, Clear, Undo, Retract } type = Move;
    float x = 0.f, y = 0.f;  // normalised 0..1
    int index = 0;           // Retract: which stroke, counted from the end
    StrokeStyle style;       // width is normalised to the screen height
};

class Server {
public:
    Server(Config& config, platform::Mouse* mouse, sf::Vector2u screenSize, std::string name);
    void start();
    std::string capabilities() const;

    void takeDrawEvents(std::vector<DrawEvent>& out);

    struct Status {
        bool connected = false;
        std::string phone;
        bool pending = false;
        std::string pendingPhone;
        bool sharing = false;
        std::string captureError;
        std::string listenError;
        std::vector<std::string> addresses;  // this computer's IPv4 addresses, LAN first
    };
    Status status() const;
    bool takePendingNotification();  // true once for each new pairing request
    void answerPending(bool allow);
    void disconnectPhone();
    void sendToPhone(const std::string& line);  // e.g. "CLR\n" when cleared on the desktop

    struct Session;
    struct Pending;

private:
    void listenLoop();
    void broadcastLoop();
    void probeLoop();
    std::string announcement() const;
    void captureLoop();
    void handleConnection(std::shared_ptr<sf::TcpSocket> socket);
    void runSession(std::shared_ptr<Session> session);
    void handleLine(Session& session, const std::string& line);
    std::shared_ptr<Session> currentSession() const;

    Config& m_config;
    platform::Mouse* m_mouse;
    sf::Vector2u m_screen;
    std::string m_name;

    mutable std::mutex m_mutex;
    std::shared_ptr<Session> m_session;
    uint64_t m_sessionGen = 0;
    std::shared_ptr<Pending> m_pending;
    bool m_pendingNotify = false;
    std::vector<DrawEvent> m_events;
    bool m_sharing = false;
    std::string m_captureError, m_listenError;
    std::vector<std::string> m_addresses;
};
