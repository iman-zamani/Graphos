// Graphos desktop app: control panel + drawing overlay + phone server.
#include "canvas.h"
#include "config.h"
#include "net.h"
#include "platform.h"
#include "usb.h"

#include <imgui-SFML.h>
#include <imgui.h>

#include <SFML/Graphics.hpp>
#include <algorithm>
#include <chrono>
#include <cstdarg>
#include <cstdlib>
#include <iostream>

#ifndef GRAPHOS_VERSION
#define GRAPHOS_VERSION "dev"
#endif

namespace {

const ImVec4 kAccent(0.31f, 0.49f, 1.00f, 1.f);
const ImVec4 kGood(0.30f, 0.80f, 0.50f, 1.f);
const ImVec4 kWarn(1.00f, 0.72f, 0.30f, 1.f);
const ImVec4 kBad(1.00f, 0.42f, 0.42f, 1.f);
const ImVec4 kMuted(0.58f, 0.61f, 0.69f, 1.f);
const sf::Color kBackground(21, 23, 28);

void applyTheme(float scale) {
    ImGui::StyleColorsDark();
    ImGuiStyle& st = ImGui::GetStyle();
    st.WindowRounding = 0.f;
    st.ChildRounding = 12.f;
    st.FrameRounding = 8.f;
    st.GrabRounding = 8.f;
    st.PopupRounding = 8.f;
    st.WindowBorderSize = 0.f;
    st.ChildBorderSize = 0.f;
    st.WindowPadding = ImVec2(20, 18);
    st.FramePadding = ImVec2(12, 7);
    st.ItemSpacing = ImVec2(10, 9);
    ImVec4* c = st.Colors;
    c[ImGuiCol_WindowBg] = ImVec4(0.082f, 0.090f, 0.110f, 1.f);
    c[ImGuiCol_ChildBg] = ImVec4(0.118f, 0.129f, 0.161f, 1.f);
    c[ImGuiCol_Text] = ImVec4(0.91f, 0.92f, 0.94f, 1.f);
    c[ImGuiCol_TextDisabled] = kMuted;
    c[ImGuiCol_FrameBg] = ImVec4(0.17f, 0.18f, 0.22f, 1.f);
    c[ImGuiCol_FrameBgHovered] = ImVec4(0.21f, 0.23f, 0.28f, 1.f);
    c[ImGuiCol_FrameBgActive] = ImVec4(0.24f, 0.26f, 0.32f, 1.f);
    c[ImGuiCol_Button] = ImVec4(0.20f, 0.22f, 0.27f, 1.f);
    c[ImGuiCol_ButtonHovered] = ImVec4(0.25f, 0.27f, 0.33f, 1.f);
    c[ImGuiCol_ButtonActive] = ImVec4(0.29f, 0.31f, 0.38f, 1.f);
    c[ImGuiCol_CheckMark] = kAccent;
    c[ImGuiCol_Header] = ImVec4(0.20f, 0.22f, 0.27f, 1.f);
    c[ImGuiCol_HeaderHovered] = ImVec4(0.25f, 0.27f, 0.33f, 1.f);
    c[ImGuiCol_HeaderActive] = ImVec4(0.29f, 0.31f, 0.38f, 1.f);
    c[ImGuiCol_Separator] = ImVec4(0.22f, 0.24f, 0.29f, 1.f);
    st.ScaleAllSizes(scale);
}

bool accentButton(const char* label, ImVec2 size = ImVec2(0, 0)) {
    ImGui::PushStyleColor(ImGuiCol_Button, kAccent);
    ImGui::PushStyleColor(ImGuiCol_ButtonHovered, ImVec4(0.40f, 0.57f, 1.f, 1.f));
    ImGui::PushStyleColor(ImGuiCol_ButtonActive, ImVec4(0.25f, 0.42f, 0.92f, 1.f));
    ImGui::PushStyleColor(ImGuiCol_Text, ImVec4(1, 1, 1, 1));
    bool r = ImGui::Button(label, size);
    ImGui::PopStyleColor(4);
    return r;
}

// Muted text that wraps to the available width.
void hint(const char* fmt, ...) {
    va_list args;
    va_start(args, fmt);
    ImGui::PushStyleColor(ImGuiCol_Text, kMuted);
    ImGui::TextWrappedV(fmt, args);
    ImGui::PopStyleColor();
    va_end(args);
}

void statusDot(const ImVec4& color) {
    ImVec2 p = ImGui::GetCursorScreenPos();
    float h = ImGui::GetTextLineHeight();
    ImGui::GetWindowDrawList()->AddCircleFilled(ImVec2(p.x + h * 0.35f, p.y + h * 0.55f), h * 0.28f,
                                                ImGui::GetColorU32(color));
    ImGui::Dummy(ImVec2(h * 0.8f, h));
    ImGui::SameLine();
}

void beginCard(const char* id) {
    ImGui::BeginChild(id, ImVec2(0, 0), ImGuiChildFlags_AutoResizeY | ImGuiChildFlags_AlwaysUseWindowPadding);
}

struct PanelState {
    bool askedScreenPermission = false;
    std::chrono::steady_clock::time_point lastPermissionCheck;
    bool hasScreen = true, hasAccessibility = true;
};

void drawPanel(sf::RenderWindow& window, Server& server, Config& config, Canvas& canvas, ImFont* title,
               PanelState& ps, const std::string& computer, UsbBridge& usb) {
    ImGui::SetNextWindowPos(ImVec2(0, 0));
    ImGui::SetNextWindowSize(ImVec2(static_cast<float>(window.getSize().x), static_cast<float>(window.getSize().y)));
    ImGui::Begin("Graphos", nullptr,
                 ImGuiWindowFlags_NoDecoration | ImGuiWindowFlags_NoMove | ImGuiWindowFlags_NoSavedSettings |
                     ImGuiWindowFlags_NoBringToFrontOnFocus);

    Server::Status st = server.status();

    ImGui::PushFont(title);
    ImGui::TextUnformatted("Graphos");
    ImGui::PopFont();
    ImGui::SameLine();
    ImGui::TextDisabled("v%s", GRAPHOS_VERSION);
    hint("Draw on this screen from your phone.");
    ImGui::Spacing();

    // ---- phone ----
    beginCard("phone");
    if (!st.listenError.empty()) {
        statusDot(kBad);
        ImGui::TextWrapped("%s", st.listenError.c_str());
    } else if (st.pending) {
        statusDot(kWarn);
        ImGui::TextWrapped("\"%s\" wants to connect", st.pendingPhone.c_str());
        hint("It will be able to draw on this screen%s.",
                            config.allowMouse() ? " and move the mouse" : "");
        if (accentButton("  Allow  ")) server.answerPending(true);
        ImGui::SameLine();
        if (ImGui::Button("  Deny  ")) server.answerPending(false);
    } else if (st.connected) {
        statusDot(kGood);
        ImGui::Text("Connected to %s", st.phone.c_str());
        if (st.sharing) hint("Your screen is being shown on the phone.");
        if (ImGui::Button("Disconnect")) server.disconnectPhone();
    } else {
        statusDot(kMuted);
        ImGui::TextUnformatted("Waiting for a phone");
        ImGui::TextWrapped("Open Graphos on your phone (same Wi-Fi) and tap \"%s\".", computer.c_str());
        std::string addrs;
        for (size_t i = 0; i < st.addresses.size() && i < 3; ++i) addrs += (i ? ",  " : "") + st.addresses[i];
        if (!addrs.empty()) hint("Not listed? Enter this address in the app: %s", addrs.c_str());
    }
    ImGui::EndChild();
    ImGui::Spacing();

    // ---- Windows Firewall ----
    platform::FirewallState fw = platform::firewallState();
    if (fw != platform::FirewallState::Ok) {
        beginCard("firewall");
        statusDot(kWarn);
        ImGui::TextUnformatted("Windows Firewall");
        hint("Graphos needs to be allowed through the firewall so your phone can connect.");
        if (fw == platform::FirewallState::Working) {
            hint("Waiting for you to confirm in the Windows prompt...");
        } else if (accentButton("Allow Graphos")) {
            platform::setupFirewall();
        }
        ImGui::EndChild();
        ImGui::Spacing();
    }

    // ---- options ----
    beginCard("options");
    bool share = config.shareScreen();
    if (ImGui::Checkbox("Show my screen on the phone", &share)) config.setShareScreen(share);
    hint("A faint preview so you can see where you draw.");
    bool mouse = config.allowMouse();
    if (ImGui::Checkbox("Let the phone control the mouse", &mouse)) config.setAllowMouse(mouse);
    hint("Also lets the phone work as a pen tablet in drawing apps.");
    bool cable = config.allowUsb();
    if (ImGui::Checkbox("Connect phones by USB cable", &cable)) {
        config.setAllowUsb(cable);
        usb.setEnabled(cable);
    }
    if (cable) {
        const std::string st = usb.status();
        hint("%s", st.empty() ? "Looking for phones..." : st.c_str());
    } else {
        hint("Lowest latency. Needs USB debugging on the phone and adb on this computer.");
    }
    if (!st.captureError.empty() && st.connected && share) {
        ImGui::PushStyleColor(ImGuiCol_Text, kWarn);
        ImGui::TextWrapped("%s", st.captureError.c_str());
        ImGui::PopStyleColor();
    }
    ImGui::BeginDisabled(!canvas.hasInk());
    if (ImGui::Button("Clear drawing")) {
        canvas.clear();
        server.sendToPhone("CLR\n");
    }
    ImGui::EndDisabled();
    ImGui::EndChild();

    // ---- macOS permissions ----
    if (platform::needsPermissions()) {
        auto now = std::chrono::steady_clock::now();
        if (now - ps.lastPermissionCheck > std::chrono::seconds(1)) {
            ps.hasScreen = platform::hasScreenRecordingPermission();
            ps.hasAccessibility = platform::hasAccessibilityPermission();
            ps.lastPermissionCheck = now;
        }
        ImGui::Spacing();
        beginCard("perms");
        ImGui::TextUnformatted("Permissions");
        ImGui::PushID("screen");
        statusDot(ps.hasScreen ? kGood : kWarn);
        ImGui::TextUnformatted("Screen Recording");
        ImGui::SameLine();
        if (ps.hasScreen) {
            ImGui::TextDisabled("granted");
        } else if (ImGui::SmallButton("Grant...")) {
            platform::requestScreenRecordingPermission();
            ps.askedScreenPermission = true;
        }
        ImGui::PopID();
        ImGui::PushID("ax");
        statusDot(ps.hasAccessibility ? kGood : kWarn);
        ImGui::TextUnformatted("Accessibility (mouse)");
        ImGui::SameLine();
        if (ps.hasAccessibility) {
            ImGui::TextDisabled("granted");
        } else if (ImGui::SmallButton("Grant...")) {
            platform::requestAccessibilityPermission();
        }
        ImGui::PopID();
        if (!ps.hasScreen || !ps.hasAccessibility || ps.askedScreenPermission) {
            hint("macOS applies Screen Recording only after Graphos restarts. Already switched on but "
                 "still missing here? It was allowed for an older version: reset, then switch it on again.");
            if (accentButton("Restart Graphos")) platform::relaunch();
            ImGui::SameLine();
            if (ImGui::Button("Reset permissions")) {
                platform::resetPermissions();
                ps.askedScreenPermission = true;
            }
        }
        ImGui::EndChild();
    }

    // ---- paired phones ----
    auto devices = config.devices();
    if (!devices.empty()) {
        ImGui::Spacing();
        if (ImGui::CollapsingHeader("Paired phones")) {
            for (const auto& d : devices) {
                ImGui::PushID(d.id.c_str());
                ImGui::TextUnformatted(d.name.c_str());
                ImGui::SameLine(ImGui::GetContentRegionAvail().x - ImGui::CalcTextSize("Forget").x);
                if (ImGui::SmallButton("Forget")) config.forget(d.id);
                ImGui::PopID();
            }
        }
    }

    ImGui::End();
}

} // namespace

int main() {
    int exitCode = 0;
    if (platform::handleCommandLine(exitCode)) return exitCode;
    platform::init();

    Config config;
    config.load();

    auto overlay = platform::createOverlay();
    const sf::Vector2u screen = overlay->size();
    const float scale = platform::uiScale();
    const std::string computer = platform::computerName();

    const unsigned panelW = static_cast<unsigned>(440 * scale), panelH = static_cast<unsigned>(660 * scale);
    sf::RenderWindow panel(sf::VideoMode(panelW, panelH), "Graphos", sf::Style::Titlebar | sf::Style::Close);
    // macOS Retina: the size above is in points but SFML reports framebuffer pixels (2x), and
    // ImGui works in those pixels. Scale fonts and spacing by that ratio so text stays sharp.
    const float uiScale = scale * std::max(1.f, static_cast<float>(panel.getSize().x) / panelW);
    panel.setFramerateLimit(60);
    if (!ImGui::SFML::Init(panel, false)) {
        std::cerr << "Could not initialise the UI\n";
        return 1;
    }
    ImGuiIO& io = ImGui::GetIO();
    io.IniFilename = nullptr;
    ImFont* body = nullptr;
    ImFont* title = nullptr;
    std::string fontPath = platform::uiFontPath();
    if (!fontPath.empty()) {
        body = io.Fonts->AddFontFromFileTTF(fontPath.c_str(), 16.f * uiScale);
        title = io.Fonts->AddFontFromFileTTF(fontPath.c_str(), 26.f * uiScale);
    }
    if (!body || !title) {
        io.Fonts->Clear();
        ImFontConfig cfg;
        cfg.SizePixels = 13.f * uiScale;
        body = io.Fonts->AddFontDefault(&cfg);
        cfg.SizePixels = 20.f * uiScale;
        title = io.Fonts->AddFontDefault(&cfg);
    }
    io.FontDefault = body;
    if (!ImGui::SFML::UpdateFontTexture()) std::cerr << "Could not build the font texture\n";
    applyTheme(uiScale);
    platform::registerPanel(panel);

    Canvas canvas;
    if (!canvas.create(screen)) {
        std::cerr << "Could not create the drawing surface (" << screen.x << "x" << screen.y << ")\n";
        return 1;
    }

    auto mouse = platform::createMouse();
    Server server(config, mouse.get(), screen, computer);
    server.start();
    UsbBridge usb(kTcpPort);
    usb.setEnabled(config.allowUsb());

    PanelState ps;
    std::vector<DrawEvent> events;
    bool overlayVisible = false;
    sf::Clock clock;

    while (panel.isOpen()) {
        sf::Event ev;
        while (panel.pollEvent(ev)) {
            ImGui::SFML::ProcessEvent(panel, ev);
            if (ev.type == sf::Event::Closed) panel.close();
        }

        // ---- drawing from the phone ----
        server.takeDrawEvents(events);
        for (const DrawEvent& e : events) {
            sf::Vector2f p(e.x * screen.x, e.y * screen.y);
            switch (e.type) {
                case DrawEvent::Style: {
                    StrokeStyle s = e.style;
                    s.width = e.style.width * screen.y;
                    canvas.setStyle(s);
                    break;
                }
                case DrawEvent::Down: canvas.penDown(p); break;
                case DrawEvent::Move: canvas.penMove(p); break;
                case DrawEvent::Up: canvas.penUp(); break;
                case DrawEvent::Clear: canvas.clear(); break;
                case DrawEvent::Undo: canvas.undo(); break;
                case DrawEvent::Retract: canvas.removeStroke(static_cast<std::size_t>(e.index)); break;
            }
        }
        events.clear();

        sf::IntRect dirty;
        if (canvas.flush(dirty)) overlay->present(canvas, dirty);
        bool show = canvas.hasInk();
        if (show != overlayVisible) {
            overlay->setVisible(show);
            overlayVisible = show;
            if (show) overlay->present(canvas, sf::IntRect(0, 0, static_cast<int>(screen.x), static_cast<int>(screen.y)));
        }
        overlay->tick();

        if (server.takePendingNotification()) platform::bringToFront(panel);

        // ---- control panel ----
        ImGui::SFML::Update(panel, clock.restart());
        drawPanel(panel, server, config, canvas, title, ps, computer, usb);
        panel.clear(kBackground);
        ImGui::SFML::Render(panel);
        panel.display();
    }

    config.save();
    ImGui::SFML::Shutdown();
    std::_Exit(0);  // network threads are blocked in accept()/receive(); don't wait for them
}
