#include "usb.h"

#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <map>
#include <sstream>

#ifdef _WIN32
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>
#else
#include <poll.h>
#include <signal.h>
#include <sys/wait.h>
#include <unistd.h>
#endif

namespace fs = std::filesystem;

UsbBridge::UsbBridge(unsigned short port) : m_port(port) {
    m_thread = std::thread([this] { loop(); });
}

UsbBridge::~UsbBridge() {
    m_quit = true;
    m_cv.notify_all();
    if (m_thread.joinable()) m_thread.join();
}

void UsbBridge::setEnabled(bool on) {
    m_enabled = on;
    if (!on) setStatus("");
    m_cv.notify_all();
}

std::string UsbBridge::status() const {
    std::lock_guard<std::mutex> l(m_mutex);
    return m_status;
}

void UsbBridge::setStatus(const std::string& s) {
    std::lock_guard<std::mutex> l(m_mutex);
    m_status = s;
}

void UsbBridge::loop() {
    std::map<std::string, std::chrono::steady_clock::time_point> forwarded;  // serial -> when
    std::string adb;
    while (!m_quit) {
        if (m_enabled) {
            if (adb.empty() || !fs::exists(fs::u8path(adb))) adb = findAdb();
            if (adb.empty()) {
                setStatus("Needs Android's platform-tools (adb) on this computer.");
            } else {
                std::string out;
                if (!run({adb, "devices"}, out, 10000)) {
                    setStatus("adb isn't responding.");
                } else {
                    std::istringstream lines(out);
                    std::string line;
                    int ready = 0, unauthorized = 0;
                    std::set<std::string> present;
                    while (std::getline(lines, line)) {
                        std::istringstream f(line);
                        std::string serial, state;
                        if (!(f >> serial >> state) || serial == "List") continue;
                        if (state == "unauthorized") ++unauthorized;
                        if (state != "device") continue;
                        present.insert(serial);
                        auto it = forwarded.find(serial);
                        // (re)forward now and then: a phone or adb restart loses it
                        if (it == forwarded.end() || std::chrono::steady_clock::now() - it->second > std::chrono::seconds(15)) {
                            std::string ignored;
                            const std::string p = "tcp:" + std::to_string(m_port);
                            if (run({adb, "-s", serial, "reverse", p, p}, ignored, 10000)) forwarded[serial] = std::chrono::steady_clock::now();
                            else forwarded.erase(serial);
                        }
                        if (forwarded.count(serial)) ++ready;
                    }
                    for (auto it = forwarded.begin(); it != forwarded.end();) it = present.count(it->first) ? std::next(it) : forwarded.erase(it);
                    if (ready > 0) setStatus(ready == 1 ? "Phone connected by USB: choose it in the app." : "Phones connected by USB.");
                    else if (unauthorized > 0) setStatus("On the phone, allow USB debugging for this computer.");
                    else setStatus("No phone on USB. Turn on USB debugging on the phone and plug it in.");
                }
            }
        } else {
            forwarded.clear();
        }
        std::unique_lock<std::mutex> l(m_mutex);
        m_cv.wait_for(l, std::chrono::seconds(2), [this] { return m_quit.load(); });
    }
}

std::string UsbBridge::findAdb() {
#ifdef _WIN32
    const char* exe = "adb.exe";
    const char sep = ';';
#else
    const char* exe = "adb";
    const char sep = ':';
#endif
    std::vector<fs::path> candidates;
    auto env = [](const char* name) -> std::string {
        const char* v = std::getenv(name);
        return v ? v : "";
    };
    for (const char* var : {"ANDROID_HOME", "ANDROID_SDK_ROOT"})
        if (!env(var).empty()) candidates.push_back(fs::u8path(env(var)) / "platform-tools" / exe);
#ifdef _WIN32
    if (!env("LOCALAPPDATA").empty()) candidates.push_back(fs::u8path(env("LOCALAPPDATA")) / "Android" / "Sdk" / "platform-tools" / exe);
    if (!env("USERPROFILE").empty()) candidates.push_back(fs::u8path(env("USERPROFILE")) / "platform-tools" / exe);
    candidates.push_back("C:\\platform-tools\\adb.exe");
#elif defined(__APPLE__)
    if (!env("HOME").empty()) candidates.push_back(fs::u8path(env("HOME")) / "Library" / "Android" / "sdk" / "platform-tools" / exe);
    candidates.push_back("/opt/homebrew/bin/adb");  // brew install android-platform-tools
    candidates.push_back("/usr/local/bin/adb");
#else
    if (!env("HOME").empty()) candidates.push_back(fs::u8path(env("HOME")) / "Android" / "Sdk" / "platform-tools" / exe);
    candidates.push_back("/usr/bin/adb");
#endif
    std::istringstream path(env("PATH"));  // apps started from the Dock / Start menu have a short PATH
    for (std::string dir; std::getline(path, dir, sep);)
        if (!dir.empty()) candidates.push_back(fs::u8path(dir) / exe);
    std::error_code ec;
    for (const auto& c : candidates)
        if (fs::is_regular_file(c, ec)) return c.u8string();
    return "";
}

#ifdef _WIN32
bool UsbBridge::run(const std::vector<std::string>& argv, std::string& out, int timeoutMs) {
    std::wstring cmd;
    for (const std::string& a : argv) {
        int n = MultiByteToWideChar(CP_UTF8, 0, a.c_str(), -1, nullptr, 0);
        std::wstring w(n > 0 ? n - 1 : 0, L'\0');
        if (n > 1) MultiByteToWideChar(CP_UTF8, 0, a.c_str(), -1, &w[0], n);
        if (!cmd.empty()) cmd += L' ';
        cmd += L'"' + w + L'"';
    }
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE readEnd = nullptr, writeEnd = nullptr;
    if (!CreatePipe(&readEnd, &writeEnd, &sa, 0)) return false;
    SetHandleInformation(readEnd, HANDLE_FLAG_INHERIT, 0);
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdOutput = writeEnd;
    si.hStdError = writeEnd;
    PROCESS_INFORMATION pi{};
    const BOOL ok = CreateProcessW(nullptr, &cmd[0], nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi);
    CloseHandle(writeEnd);
    if (!ok) {
        CloseHandle(readEnd);
        return false;
    }
    // read until the process exits (not until EOF: adb may leave its server running with the pipe)
    const auto start = std::chrono::steady_clock::now();
    bool exited = false;
    char buf[4096];
    while (std::chrono::steady_clock::now() - start < std::chrono::milliseconds(timeoutMs)) {
        DWORD avail = 0;
        while (PeekNamedPipe(readEnd, nullptr, 0, nullptr, &avail, nullptr) && avail > 0) {
            DWORD got = 0;
            if (!ReadFile(readEnd, buf, sizeof(buf), &got, nullptr) || got == 0) break;
            out.append(buf, got);
        }
        if (exited) break;
        exited = WaitForSingleObject(pi.hProcess, 50) == WAIT_OBJECT_0;  // one more read after exit
    }
    DWORD code = 1;
    if (!exited) TerminateProcess(pi.hProcess, 1);
    else GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
    CloseHandle(readEnd);
    return exited && code == 0;
}
#else
bool UsbBridge::run(const std::vector<std::string>& argv, std::string& out, int timeoutMs) {
    int fds[2];
    if (pipe(fds) != 0) return false;
    pid_t pid = fork();
    if (pid < 0) {
        close(fds[0]);
        close(fds[1]);
        return false;
    }
    if (pid == 0) {
        dup2(fds[1], 1);
        dup2(fds[1], 2);
        close(fds[0]);
        close(fds[1]);
        std::vector<char*> args;
        for (const std::string& a : argv) args.push_back(const_cast<char*>(a.c_str()));
        args.push_back(nullptr);
        execv(args[0], args.data());
        _exit(127);
    }
    close(fds[1]);
    // read until the process exits (not until EOF: adb may leave its server running with the pipe)
    const auto start = std::chrono::steady_clock::now();
    int status = 0;
    bool exited = false;
    char buf[4096];
    while (std::chrono::steady_clock::now() - start < std::chrono::milliseconds(timeoutMs)) {
        pollfd p{fds[0], POLLIN, 0};
        while (poll(&p, 1, 0) > 0 && (p.revents & POLLIN)) {
            ssize_t n = read(fds[0], buf, sizeof(buf));
            if (n <= 0) break;
            out.append(buf, static_cast<size_t>(n));
        }
        if (exited) break;
        exited = waitpid(pid, &status, WNOHANG) == pid;
        if (!exited) poll(&p, 1, 50);
    }
    if (!exited) {
        kill(pid, SIGKILL);
        waitpid(pid, &status, 0);
    }
    close(fds[0]);
    return exited && WIFEXITED(status) && WEXITSTATUS(status) == 0;
}
#endif
