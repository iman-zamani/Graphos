#pragma once
// USB connection through Android's debugging bridge (adb). For every phone plugged in with USB
// debugging on, "adb reverse tcp:5557 tcp:5557" makes the phone's own localhost:5557 reach this
// computer over the cable: lower and steadier latency than Wi-Fi, and no network needed.
// The phone app finds the computer there by itself. Off unless the user turns it on.

#include <atomic>
#include <condition_variable>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

class UsbBridge {
public:
    explicit UsbBridge(unsigned short port);
    ~UsbBridge();
    void setEnabled(bool on);
    std::string status() const;  // one line for the panel

    // Runs a program (no console window) and collects its output. False if it couldn't run,
    // failed, or took longer than timeoutMs.
    static bool run(const std::vector<std::string>& argv, std::string& out, int timeoutMs);
    static std::string findAdb();

private:
    void loop();
    void setStatus(const std::string& s);

    unsigned short m_port;
    std::atomic<bool> m_enabled{false};
    std::atomic<bool> m_quit{false};
    mutable std::mutex m_mutex;
    std::condition_variable m_cv;
    std::string m_status;
    std::thread m_thread;
};
