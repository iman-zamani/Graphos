#include "config.h"
#include "platform.h"

#include <algorithm>
#include <filesystem>
#include <fstream>
#include <random>
#include <sstream>

namespace {
std::filesystem::path configFile() {
    return std::filesystem::u8path(platform::configDir()) / "graphos.conf";
}
} // namespace

std::string Config::randomHex(int bytes) {
    static std::mutex m;
    static std::random_device rd;
    std::lock_guard<std::mutex> lock(m);
    static const char* hex = "0123456789abcdef";
    std::string s;
    for (int i = 0; i < bytes; ++i) {
        unsigned v = rd() & 0xff;
        s += hex[v >> 4];
        s += hex[v & 15];
    }
    return s;
}

void Config::load() {
    std::lock_guard<std::mutex> lock(m_mutex);
    std::ifstream in(configFile());
    std::string line;
    while (std::getline(in, line)) {
        std::istringstream ss(line);
        std::string key;
        ss >> key;
        if (key == "server_id") {
            ss >> m_serverId;
        } else if (key == "share_screen") {
            ss >> m_shareScreen;
        } else if (key == "allow_mouse") {
            ss >> m_allowMouse;
        } else if (key == "allow_usb") {
            ss >> m_allowUsb;
        } else if (key == "device") {
            PairedDevice d;
            ss >> d.id >> d.token;
            std::getline(ss, d.name);
            if (!d.name.empty() && d.name[0] == ' ') d.name.erase(0, 1);
            if (!d.id.empty() && !d.token.empty()) m_devices.push_back(d);
        }
    }
    if (m_serverId.empty()) {
        m_serverId = randomHex(8);
        saveLocked();
    }
}

void Config::save() {
    std::lock_guard<std::mutex> lock(m_mutex);
    saveLocked();
}

void Config::saveLocked() {
    std::ofstream out(configFile(), std::ios::trunc);
    out << "server_id " << m_serverId << "\n";
    out << "share_screen " << m_shareScreen << "\n";
    out << "allow_mouse " << m_allowMouse << "\n";
    out << "allow_usb " << m_allowUsb << "\n";
    for (const auto& d : m_devices) out << "device " << d.id << " " << d.token << " " << d.name << "\n";
}

std::string Config::serverId() const { std::lock_guard<std::mutex> l(m_mutex); return m_serverId; }
bool Config::shareScreen() const { std::lock_guard<std::mutex> l(m_mutex); return m_shareScreen; }
bool Config::allowMouse() const { std::lock_guard<std::mutex> l(m_mutex); return m_allowMouse; }
void Config::setShareScreen(bool v) { std::lock_guard<std::mutex> l(m_mutex); m_shareScreen = v; saveLocked(); }
void Config::setAllowMouse(bool v) { std::lock_guard<std::mutex> l(m_mutex); m_allowMouse = v; saveLocked(); }
bool Config::allowUsb() const { std::lock_guard<std::mutex> l(m_mutex); return m_allowUsb; }
void Config::setAllowUsb(bool v) { std::lock_guard<std::mutex> l(m_mutex); m_allowUsb = v; saveLocked(); }

bool Config::isPaired(const std::string& id, const std::string& token) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    return std::any_of(m_devices.begin(), m_devices.end(),
                       [&](const PairedDevice& d) { return d.id == id && d.token == token; });
}

std::string Config::pair(const std::string& id, const std::string& name) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_devices.erase(std::remove_if(m_devices.begin(), m_devices.end(),
                                   [&](const PairedDevice& d) { return d.id == id; }),
                    m_devices.end());
    PairedDevice d{id, randomHex(16), name};
    m_devices.push_back(d);
    saveLocked();
    return d.token;
}

void Config::forget(const std::string& id) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_devices.erase(std::remove_if(m_devices.begin(), m_devices.end(),
                                   [&](const PairedDevice& d) { return d.id == id; }),
                    m_devices.end());
    saveLocked();
}

std::vector<PairedDevice> Config::devices() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    return m_devices;
}
