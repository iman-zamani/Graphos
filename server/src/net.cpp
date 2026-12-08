#include "net.h"
#include "jpeg.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <sstream>
#include <thread>

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#else
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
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

// ---------------------------------------------------------------------------
// Network interfaces. Discovery broadcasts go out of EVERY interface separately, from a socket
// bound to that interface's address. A single 255.255.255.255 broadcast only leaves through one
// interface (on Windows often a virtual Hyper-V/WSL/VirtualBox adapter, or the VPN), so the
// phone on the Wi-Fi never hears it.
// ---------------------------------------------------------------------------
struct Interface {
    uint32_t ip = 0;         // host byte order
    uint32_t broadcast = 0;  // subnet broadcast, host byte order
};

std::string ipToString(uint32_t ip) {
    return std::to_string(ip >> 24) + "." + std::to_string((ip >> 16) & 255) + "." +
           std::to_string((ip >> 8) & 255) + "." + std::to_string(ip & 255);
}

bool isPrivateLan(uint32_t ip) {
    return (ip >> 24) == 192 && ((ip >> 16) & 255) == 168 ? true
         : (ip >> 24) == 172 && ((ip >> 16) & 255) >= 16 && ((ip >> 16) & 255) <= 31 ? true
         : (ip >> 24) == 10;
}

std::vector<Interface> localInterfaces() {
    std::vector<Interface> out;
#ifdef _WIN32
    ULONG size = 16 * 1024;
    std::vector<unsigned char> buf(size);
    auto* list = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data());
    ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    ULONG r = GetAdaptersAddresses(AF_INET, flags, nullptr, list, &size);
    if (r == ERROR_BUFFER_OVERFLOW) {
        buf.resize(size);
        list = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data());
        r = GetAdaptersAddresses(AF_INET, flags, nullptr, list, &size);
    }
    if (r != NO_ERROR) return out;
    for (auto* a = list; a; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp || a->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;
        for (auto* u = a->FirstUnicastAddress; u; u = u->Next) {
            if (u->Address.lpSockaddr->sa_family != AF_INET) continue;
            uint32_t ip = ntohl(reinterpret_cast<sockaddr_in*>(u->Address.lpSockaddr)->sin_addr.s_addr);
            unsigned prefix = u->OnLinkPrefixLength;
            uint32_t mask = prefix == 0 ? 0 : prefix >= 32 ? 0xFFFFFFFFu : ~((1u << (32 - prefix)) - 1);
            out.push_back({ip, ip | ~mask});
        }
    }
#else
    ifaddrs* list = nullptr;
    if (getifaddrs(&list) != 0) return out;
    for (ifaddrs* a = list; a; a = a->ifa_next) {
        if (!a->ifa_addr || a->ifa_addr->sa_family != AF_INET) continue;
        if (!(a->ifa_flags & IFF_UP) || (a->ifa_flags & IFF_LOOPBACK)) continue;
        uint32_t ip = ntohl(reinterpret_cast<sockaddr_in*>(a->ifa_addr)->sin_addr.s_addr);
        uint32_t mask = a->ifa_netmask ? ntohl(reinterpret_cast<sockaddr_in*>(a->ifa_netmask)->sin_addr.s_addr)
                                       : 0xFFFFFF00u;
        out.push_back({ip, ip | ~mask});
    }
    freeifaddrs(list);
#endif
    // likely home/office LAN addresses first (they are shown in the panel)
    std::stable_sort(out.begin(), out.end(), [](const Interface& a, const Interface& b) {
        auto rank = [](uint32_t ip) { return (ip >> 16) == 0xC0A8 ? 0 : isPrivateLan(ip) ? 1 : 2; };
        return rank(a.ip) < rank(b.ip);
    });
    return out;
}

void sendUdp(RawSocket s, uint32_t to, unsigned short port, const std::string& msg) {
    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    dst.sin_port = htons(port);
    dst.sin_addr.s_addr = htonl(to);
    ::sendto(s, msg.data(), static_cast<int>(msg.size()), 0, reinterpret_cast<sockaddr*>(&dst), sizeof(dst));
}

RawSocket openUdp(uint32_t bindIp, unsigned short port) {
#ifdef _WIN32
    static bool wsa = [] { WSADATA d; return WSAStartup(MAKEWORD(2, 2), &d) == 0; }();
    (void)wsa;
#endif
    RawSocket s = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (s == kNoSocket) return kNoSocket;
    int yes = 1;
    setsockopt(s, SOL_SOCKET, SO_BROADCAST, reinterpret_cast<const char*>(&yes), sizeof(yes));
#ifndef _WIN32
    if (port) setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
#endif
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    addr.sin_addr.s_addr = htonl(bindIp);
    if (::bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        closeRaw(s);
        return kNoSocket;
    }
    return s;
}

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
    std::atomic<bool> sharpPreview{false};  // the phone shows the preview (nearly) opaque
    bool penWarned = false;                   // told the phone why pen input doesn't work
    bool penInRange = false;                  // pen tablet mode: the virtual pen is near the screen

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
    for (const auto& i : localInterfaces()) m_addresses.push_back(ipToString(i.ip));
    std::thread([this] { listenLoop(); }).detach();
    std::thread([this] { broadcastLoop(); }).detach();
    std::thread([this] { probeLoop(); }).detach();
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
    s.addresses = m_addresses;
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
std::string Server::announcement() const {
    return "GRAPHOS 2 " + m_config.serverId() + " " + std::to_string(kTcpPort) + " " + m_name;
}

void Server::broadcastLoop() {
    std::vector<Interface> ifaces;
    int tick = 0;
    for (;;) {
        if (tick++ % 5 == 0) {  // Wi-Fi / VPN may come and go
            ifaces = localInterfaces();
            std::vector<std::string> addrs;
            for (const auto& i : ifaces) addrs.push_back(ipToString(i.ip));
            std::lock_guard<std::mutex> l(m_mutex);
            m_addresses = addrs;
        }
        const std::string msg = announcement();
        for (const auto& i : ifaces) {
            RawSocket s = openUdp(i.ip, 0);
            if (s == kNoSocket) continue;
            sendUdp(s, i.broadcast, kDiscoveryPort, msg);  // e.g. 192.168.1.255
            sendUdp(s, 0xFFFFFFFFu, kDiscoveryPort, msg);  // 255.255.255.255 out of THIS interface
            closeRaw(s);
        }
        std::this_thread::sleep_for(std::chrono::seconds(1));
    }
}

// The phone also asks ("GRAPHOS? 2") on UDP 5556; we answer straight back to it. This works
// even where our broadcasts get lost, as long as the phone's broadcast reaches us.
void Server::probeLoop() {
    RawSocket s = kNoSocket;
    while ((s = openUdp(0, kProbePort)) == kNoSocket) std::this_thread::sleep_for(std::chrono::seconds(2));
    char buf[512];
    for (;;) {
        sockaddr_in from{};
#ifdef _WIN32
        int len = sizeof(from);
#else
        socklen_t len = sizeof(from);
#endif
        int n = static_cast<int>(::recvfrom(s, buf, sizeof(buf) - 1, 0, reinterpret_cast<sockaddr*>(&from), &len));
        if (n <= 0) {
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
            continue;
        }
        std::string msg(buf, static_cast<size_t>(n));
        if (msg.rfind("GRAPHOS? 2", 0) != 0) continue;
        std::string reply = announcement();
        ::sendto(s, reply.data(), static_cast<int>(reply.size()), 0, reinterpret_cast<sockaddr*>(&from), len);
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

    if (line == "GRAPHOS? 2") {  // a phone looking for us over USB (adb reverse): introduce ourselves
        conn->send(announcement() + "\n");
        return;
    }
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
    session->sendText("CAPS " + capabilities() + "\n");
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
    if (s->penInRange && m_mouse) {  // never leave the virtual pen pressed or hovering
        std::string why;
        m_mouse->pen(platform::PenState{}, why);
    }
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

// Words for the CAPS line: features this desktop understands beyond the 1.x protocol.
std::string Server::capabilities() const {
    return "retract tablet keys";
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
    } else if (cmd == "X") {
        DrawEvent e;
        e.type = DrawEvent::Retract;
        if (!(in >> e.index) || e.index < 0) return;
        push(e);
    } else if (cmd == "S") {
        std::string hex, tool;
        float w = 0;
        DrawEvent e;
        e.type = DrawEvent::Style;
        if (!(in >> hex >> w >> tool) || !parseColor(hex, e.style.color)) return;
        e.style.width = w < 0.f ? 0.f : (w > 0.5f ? 0.5f : w);
        e.style.tool = tool == "E"   ? Tool::Eraser
                       : tool == "H" ? Tool::Highlighter
                       : tool == "L" ? Tool::Line
                                     : Tool::Pen;
        push(e);
    } else if (cmd == "PV") {
        int v = 0;
        in >> v;
        s.wantsPreview = v != 0;
        s.sharpPreview = v >= 2;
    } else if (cmd == "BYE") {  // the phone disconnected on purpose: clear right away
        push({DrawEvent::Clear});
        s.close();
    } else if (cmd == "T") {  // pen tablet mode
        if (!m_mouse || !m_config.allowMouse()) return;
        std::string st;
        int flags = 0;
        platform::PenState p;
        if (!(in >> st >> p.x >> p.y >> p.pressure >> p.tiltX >> p.tiltY >> flags) || st.size() != 1) return;
        const char c = st[0];
        if (c != 'H' && c != 'D' && c != 'M' && c != 'U' && c != 'L') return;
        p.x = clamp01(p.x);
        p.y = clamp01(p.y);
        p.pressure = clamp01(p.pressure);
        p.tiltX = std::clamp(p.tiltX, -90.f, 90.f);
        p.tiltY = std::clamp(p.tiltY, -90.f, 90.f);
        p.inRange = c != 'L';
        p.contact = c == 'D' || c == 'M';
        p.eraser = (flags & 1) != 0;
        p.barrel = (flags & 2) != 0;
        std::string why;
        if (m_mouse->pen(p, why)) {
            s.penInRange = p.inRange;
        } else if (!s.penWarned) {
            s.penWarned = true;
            s.sendText("NOTE " + why + "\n");
        }
    } else if (cmd == "K") {  // keyboard shortcut, e.g. "K mod+z"
        if (!m_mouse || !m_config.allowMouse()) return;
        std::string combo;
        if (!(in >> combo) || combo.size() > 64) return;
        std::vector<std::string> keys;
        std::stringstream parts(combo);
        for (std::string k; std::getline(parts, k, '+');)
            if (!k.empty()) keys.push_back(k);
        if (!keys.empty() && keys.size() <= 5) m_mouse->keys(keys);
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
        } else if (cmd == "MG") {
            int fingers = 0;
            std::string dir;
            if (!(in >> fingers >> dir) || fingers < 3 || dir.size() != 1) return;
            const char d = dir[0];
            if (d != 'L' && d != 'R' && d != 'U' && d != 'D') return;
            m_mouse->swipe(std::min(fingers, 4), d == 'L' ? platform::Swipe::Left
                                                 : d == 'R' ? platform::Swipe::Right
                                                 : d == 'U' ? platform::Swipe::Up
                                                            : platform::Swipe::Down);
        } else if (cmd == "MZ") {
            int steps = 0;
            if ((in >> steps) && steps != 0) m_mouse->zoom(std::clamp(steps, -5, 5));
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
    bool lastSharp = false;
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
        const bool sharp = s->sharpPreview;
        if (s.get() != lastSession || !lastWant || sharp != lastSharp) lastHash = 0;  // always send a fresh frame
        lastSharp = sharp;
        lastSession = s.get();
        lastWant = true;

        auto t0 = Clock::now();
        if (!capture) capture = platform::createScreenCapture();
        platform::Frame frame;
        bool ok = capture && capture->grab(frame, sharp ? 1920 : 1280);
        if (ok && frame.width > 0) {
            // cheap change detection on a sparse sample of pixels
            uint64_t h = 1469598103934665603ull;
            for (size_t i = 0; i < frame.rgb.size(); i += 97) h = (h ^ frame.rgb[i]) * 1099511628211ull;
            if (h != lastHash) {
                lastHash = h;
                auto jpeg = std::make_shared<std::vector<uint8_t>>(encodeJpeg(frame, sharp ? 75 : 60));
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
