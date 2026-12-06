#include "net.h"
#include "jpeg.h"

#include <chrono>
#include <cstdio>
#include <sstream>
#include <thread>

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

using Clock = std::chrono::steady_clock;

namespace {

// The listening socket is opened by hand so it can use SO_REUSEADDR: a restarted Graphos can
// then listen again immediately instead of failing for a minute while old connections linger
// in TIME_WAIT (sf::TcpListener re-creates its socket inside listen(), dropping the option).
#ifdef _WIN32
using RawSocket = SOCKET;
const RawSocket kNoSocket = INVALID_SOCKET;
void closeRaw(RawSocket s) { closesocket(s); }
#else
using RawSocket = int;
const RawSocket kNoSocket = -1;
void closeRaw(RawSocket s) { ::close(s); }
#endif

RawSocket openListener(unsigned short port) {
#ifdef _WIN32
    static bool wsa = [] { WSADATA d; return WSAStartup(MAKEWORD(2, 2), &d) == 0; }();
    (void)wsa;
#endif
    RawSocket s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == kNoSocket) return kNoSocket;
#ifdef _WIN32
    BOOL exclusive = TRUE;  // Windows: refuse to share the port (its SO_REUSEADDR means "steal")
    setsockopt(s, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, reinterpret_cast<const char*>(&exclusive), sizeof(exclusive));
#else
    int yes = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
#endif
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    if (::bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || ::listen(s, 8) != 0) {
        closeRaw(s);
        return kNoSocket;
    }
    return s;
}

// Wraps an accepted OS socket in an sf::TcpSocket (create(handle) is protected).
class AdoptedSocket : public sf::TcpSocket {
public:
    void adopt(sf::SocketHandle h) { create(h); }
};

// Buffered line reader over a blocking SFML socket, with timeouts via a selector.
class LineConn {
public:
    explicit LineConn(std::shared_ptr<sf::TcpSocket> s) : sock(std::move(s)) { selector.add(*sock); }
    // 1 = got a line, 0 = timeout, -1 = closed/error
    int readLine(std::string& line, sf::Time timeout) {
        for (;;) {
            size_t pos = buffer.find('\n');
            if (pos != std::string::npos) {
                line = buffer.substr(0, pos);
                if (!line.empty() && line.back() == '\r') line.pop_back();
                buffer.erase(0, pos + 1);
                return 1;
            }
            if (!selector.wait(timeout)) return 0;
            char chunk[8192];
            std::size_t got = 0;
            sf::Socket::Status st = sock->receive(chunk, sizeof(chunk), got);
            if (st == sf::Socket::Done) {
                buffer.append(chunk, got);
                if (buffer.size() > (1u << 20)) return -1;  // nobody sends 1 MB lines
            } else if (st != sf::Socket::NotReady && st != sf::Socket::Partial) {
                return -1;
            }
        }
    }
    bool send(const std::string& s) { return sock->send(s.data(), s.size()) == sf::Socket::Done; }

    std::shared_ptr<sf::TcpSocket> sock;

private:
    sf::SocketSelector selector;
    std::string buffer;
};

std::string sanitize(std::string s) {
    for (char& c : s)
        if (c == '\n' || c == '\r') c = ' ';
    return s.substr(0, 64);
}

bool parseColor(const std::string& hex, sf::Color& out) {
    if (hex.size() != 8) return false;
    unsigned v = 0;
    if (std::sscanf(hex.c_str(), "%8x", &v) != 1) return false;
    out = sf::Color((v >> 24) & 0xff, (v >> 16) & 0xff, (v >> 8) & 0xff, v & 0xff);
    return true;
}

float clamp01(float v) { return v < 0.f ? 0.f : (v > 1.f ? 1.f : v); }

} // namespace

// ---------------------------------------------------------------------------
struct Server::Session {
    std::unique_ptr<LineConn> conn;
    std::string id, name;
    std::atomic<bool> alive{true};
    std::atomic<bool> wantsPreview{false};

    std::mutex m;
    std::condition_variable cv;
    std::string outText;
    std::shared_ptr<std::vector<uint8_t>> frame;
    int fw = 0, fh = 0;

    void sendText(const std::string& s) {
        std::lock_guard<std::mutex> l(m);
        outText += s;
        cv.notify_one();
    }
    void offerFrame(std::shared_ptr<std::vector<uint8_t>> jpeg, int w, int h) {
        std::lock_guard<std::mutex> l(m);
        frame = std::move(jpeg);  // only the newest frame is kept: slow links skip frames, not lag
        fw = w;
        fh = h;
        cv.notify_one();
    }
    void close() {
        alive = false;
        cv.notify_all();
    }
    void writerLoop() {
        for (;;) {
            std::unique_lock<std::mutex> l(m);
            cv.wait(l, [&] { return !alive || !outText.empty() || frame; });
            std::string text;
            text.swap(outText);
            auto f = std::move(frame);
            frame.reset();
            int w = fw, h = fh;
            bool stillAlive = alive;
            l.unlock();

            if (!text.empty() && !conn->send(text)) break;
            if (!stillAlive) break;
            if (f) {
                std::string header = "FRAME " + std::to_string(f->size()) + " " + std::to_string(w) + " " +
                                     std::to_string(h) + "\n";
                if (!conn->send(header)) break;
                if (conn->sock->send(f->data(), f->size()) != sf::Socket::Done) break;
            }
        }
        close();
    }
};

struct Server::Pending {
    std::string id, name;
    std::atomic<int> decision{-1};  // -1 undecided, 0 deny, 1 allow
};

// ---------------------------------------------------------------------------
Server::Server(Config& config, platform::Mouse* mouse, sf::Vector2u screenSize, std::string name)
    : m_config(config), m_mouse(mouse), m_screen(screenSize), m_name(sanitize(std::move(name))) {}

void Server::start() {
    m_address = sf::IpAddress::getLocalAddress().toString();
    std::thread([this] { listenLoop(); }).detach();
    std::thread([this] { broadcastLoop(); }).detach();
    std::thread([this] { captureLoop(); }).detach();
}

std::shared_ptr<Server::Session> Server::currentSession() const {
    std::lock_guard<std::mutex> l(m_mutex);
    return m_session;
}

void Server::takeDrawEvents(std::vector<DrawEvent>& out) {
    std::lock_guard<std::mutex> l(m_mutex);
    out.swap(m_events);
    m_events.clear();
}

Server::Status Server::status() const {
    std::lock_guard<std::mutex> l(m_mutex);
    Status s;
    if (m_session) {
        s.connected = true;
        s.phone = m_session->name;
    }
    if (m_pending) {
        s.pending = true;
        s.pendingPhone = m_pending->name;
    }
    s.sharing = m_sharing;
    s.captureError = m_captureError;
    s.listenError = m_listenError;
    s.address = m_address;
    return s;
}

bool Server::takePendingNotification() {
    std::lock_guard<std::mutex> l(m_mutex);
    bool n = m_pendingNotify;
    m_pendingNotify = false;
    return n;
}

void Server::answerPending(bool allow) {
    std::lock_guard<std::mutex> l(m_mutex);
    if (m_pending) m_pending->decision = allow ? 1 : 0;
}

void Server::disconnectPhone() {
    auto s = currentSession();
    if (s) {
        s->sendText("BYE\n");
        s->close();
    }
}

void Server::sendToPhone(const std::string& line) {
    if (auto s = currentSession()) s->sendText(line);
}

// ---------------------------------------------------------------------------
void Server::broadcastLoop() {
    sf::UdpSocket udp;  // SFML enables SO_BROADCAST on UDP sockets
    int tick = 0;
    for (;;) {
        std::string msg = "GRAPHOS 2 " + m_config.serverId() + " " + std::to_string(kTcpPort) + " " + m_name;
        udp.send(msg.data(), msg.size(), sf::IpAddress::Broadcast, kDiscoveryPort);
        if (++tick % 10 == 0) {  // Wi-Fi may have changed
            std::string addr = sf::IpAddress::getLocalAddress().toString();
            std::lock_guard<std::mutex> l(m_mutex);
            m_address = addr;
        }
        std::this_thread::sleep_for(std::chrono::seconds(1));
    }
}

void Server::listenLoop() {
    RawSocket listener;
    while ((listener = openListener(kTcpPort)) == kNoSocket) {
        {
            std::lock_guard<std::mutex> l(m_mutex);
            m_listenError = "Port " + std::to_string(kTcpPort) + " is in use. Is Graphos already running? Retrying...";
        }
        std::this_thread::sleep_for(std::chrono::seconds(2));
    }
    {
        std::lock_guard<std::mutex> l(m_mutex);
        m_listenError.clear();
    }
    for (;;) {
        RawSocket client = ::accept(listener, nullptr, nullptr);
        if (client == kNoSocket) {
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
            continue;
        }
        auto socket = std::make_shared<AdoptedSocket>();
        socket->adopt(static_cast<sf::SocketHandle>(client));
        std::thread([this, socket] { handleConnection(socket); }).detach();
    }
}

void Server::handleConnection(std::shared_ptr<sf::TcpSocket> socket) {
    auto conn = std::make_unique<LineConn>(socket);
    std::string line;
    if (conn->readLine(line, sf::seconds(5)) != 1) return;

    std::istringstream in(line);
    std::string cmd, version, id, token, name;
    in >> cmd >> version >> id >> token;
    std::getline(in, name);
    if (cmd != "HELLO" || version != "2" || id.empty()) {
        conn->send("BYE\n");
        return;
    }
    id = sanitize(id);
    name = sanitize(name.empty() ? "Phone" : name.substr(1));

    if (!m_config.isPaired(id, token)) {
        auto pending = std::make_shared<Pending>();
        pending->id = id;
        pending->name = name;
        {
            std::lock_guard<std::mutex> l(m_mutex);
            if (m_pending) {
                conn->send("BUSY\n");
                return;
            }
            m_pending = pending;
            m_pendingNotify = true;
        }
        conn->send("WAIT\n");
        auto deadline = Clock::now() + std::chrono::minutes(2);
        bool gone = false;
        while (pending->decision < 0 && Clock::now() < deadline) {
            if (conn->readLine(line, sf::milliseconds(250)) < 0) {  // phone gave up
                gone = true;
                break;
            }
        }
        {
            std::lock_guard<std::mutex> l(m_mutex);
            if (m_pending == pending) m_pending.reset();
        }
        if (gone) return;
        if (pending->decision != 1) {
            conn->send("DENY\n");
            return;
        }
        token = m_config.pair(id, name);
    }

    auto session = std::make_shared<Session>();
    session->conn = std::move(conn);
    session->id = id;
    session->name = name;
    session->sendText("OK " + token + " " + std::to_string(m_screen.x) + " " + std::to_string(m_screen.y) + " " +
                      m_name + "\n");
    runSession(session);
}

void Server::runSession(std::shared_ptr<Session> s) {
    std::thread writer([s] { s->writerLoop(); });
    {
        std::lock_guard<std::mutex> l(m_mutex);
        if (m_session) m_session->close();  // newest phone wins
        m_session = s;
        ++m_sessionGen;
    }

    auto lastRx = Clock::now();
    std::string line;
    while (s->alive) {
        int r = s->conn->readLine(line, sf::seconds(1));
        if (r < 0) break;
        if (r == 0) {
            if (Clock::now() - lastRx > std::chrono::seconds(15)) break;  // phone vanished
            continue;
        }
        lastRx = Clock::now();
        handleLine(*s, line);
    }

    s->close();
    writer.join();
    uint64_t gen = 0;
    {
        std::lock_guard<std::mutex> l(m_mutex);
        if (m_session != s) return;  // replaced by a newer connection: it owns the drawing now
        m_session.reset();
        gen = m_sessionGen;
    }
    // The phone is gone: remove its drawing. Wait a moment first so a short Wi-Fi drop
    // (the phone reconnects and re-sends its drawing) doesn't make the screen flash.
    std::thread([this, gen] {
        std::this_thread::sleep_for(std::chrono::seconds(3));
        std::lock_guard<std::mutex> l(m_mutex);
        if (!m_session && m_sessionGen == gen) m_events.push_back({DrawEvent::Clear});
    }).detach();
}

void Server::handleLine(Session& s, const std::string& line) {
    if (line.empty()) return;
    std::istringstream in(line);
    std::string cmd;
    in >> cmd;

    auto push = [&](const DrawEvent& e) {
        std::lock_guard<std::mutex> l(m_mutex);
        m_events.push_back(e);
    };

    if (cmd == "M" || cmd == "D") {
        DrawEvent e;
        e.type = cmd == "D" ? DrawEvent::Down : DrawEvent::Move;
        if (!(in >> e.x >> e.y)) return;
        e.x = clamp01(e.x);
        e.y = clamp01(e.y);
        push(e);
    } else if (cmd == "U") {
        push({DrawEvent::Up});
    } else if (cmd == "C") {
        push({DrawEvent::Clear});
    } else if (cmd == "Z") {
        push({DrawEvent::Undo});
    } else if (cmd == "S") {
        std::string hex, tool;
        float w = 0;
        DrawEvent e;
        e.type = DrawEvent::Style;
        if (!(in >> hex >> w >> tool) || !parseColor(hex, e.style.color)) return;
        e.style.width = w < 0.f ? 0.f : (w > 0.5f ? 0.5f : w);
        e.style.tool = tool == "E" ? Tool::Eraser : tool == "H" ? Tool::Highlighter : Tool::Pen;
        push(e);
    } else if (cmd == "PV") {
        int v = 0;
        in >> v;
        s.wantsPreview = v != 0;
    } else if (cmd == "BYE") {  // the phone disconnected on purpose: clear right away
        push({DrawEvent::Clear});
        s.close();
    } else if (cmd == "PING") {
        s.sendText("PONG\n");
    } else if (cmd.size() == 2 && cmd[0] == 'M') {
        if (!m_mouse || !m_config.allowMouse()) return;
        float a = 0, b = 0;
        if (cmd == "MA" && (in >> a >> b)) {
            m_mouse->moveTo(clamp01(a), clamp01(b));
        } else if (cmd == "MR" && (in >> a >> b)) {
            m_mouse->moveBy(a, b);
        } else if (cmd == "MW" && (in >> a >> b)) {
            m_mouse->scroll(a, b);
        } else if (cmd == "MB") {
            int button = 0, down = 0;
            if ((in >> button >> down) && button >= 0 && button <= 2)
                m_mouse->button(static_cast<platform::Button>(button), down != 0);
        }
    }
}

// ---------------------------------------------------------------------------
// Screen preview: ~8 frames/s while a phone wants it; unchanged frames are not re-sent.
// ---------------------------------------------------------------------------
void Server::captureLoop() {
    std::unique_ptr<platform::ScreenCapture> capture;
    auto idleSince = Clock::now();
    Session* lastSession = nullptr;
    bool lastWant = false;
    uint64_t lastHash = 0;

    for (;;) {
        auto s = currentSession();
        bool want = s && s->wantsPreview && m_config.shareScreen();
        if (!want) {
            lastWant = false;
            {
                std::lock_guard<std::mutex> l(m_mutex);
                m_sharing = false;
            }
            if (capture && Clock::now() - idleSince > std::chrono::seconds(5)) capture.reset();
            std::this_thread::sleep_for(std::chrono::milliseconds(150));
            continue;
        }
        idleSince = Clock::now();
        if (s.get() != lastSession || !lastWant) lastHash = 0;  // new viewer: always send a frame
        lastSession = s.get();
        lastWant = true;

        auto t0 = Clock::now();
        if (!capture) capture = platform::createScreenCapture();
        platform::Frame frame;
        bool ok = capture && capture->grab(frame, 1280);
        if (ok && frame.width > 0) {
            // cheap change detection on a sparse sample of pixels
            uint64_t h = 1469598103934665603ull;
            for (size_t i = 0; i < frame.rgb.size(); i += 97) h = (h ^ frame.rgb[i]) * 1099511628211ull;
            if (h != lastHash) {
                lastHash = h;
                auto jpeg = std::make_shared<std::vector<uint8_t>>(encodeJpeg(frame, 60));
                s->offerFrame(jpeg, frame.width, frame.height);
            }
        }
        {
            std::lock_guard<std::mutex> l(m_mutex);
            m_sharing = ok;
            m_captureError = ok ? "" : (platform::hasScreenRecordingPermission()
                                            ? "Could not capture the screen"
                                            : "Screen Recording permission is needed");
        }
        std::this_thread::sleep_until(t0 + std::chrono::milliseconds(ok ? 125 : 1000));
    }
}
