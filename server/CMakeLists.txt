cmake_minimum_required(VERSION 3.22)
project(Graphos VERSION 1.2.1 LANGUAGES C CXX)

if(APPLE)
    enable_language(OBJCXX)
    set(CMAKE_OSX_DEPLOYMENT_TARGET "12.3" CACHE STRING "ScreenCaptureKit needs macOS 12.3")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_OBJCXX_STANDARD 17)
set(CMAKE_OBJCXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

# The version shown in the app; CI passes the git tag.
set(GRAPHOS_VERSION "${PROJECT_VERSION}" CACHE STRING "Version string shown in the app")
# Bundle versions must be plain numbers: 1.3.0-beta.1 -> 1.3.0
string(REGEX MATCH "^[0-9]+(\\.[0-9]+)*" GRAPHOS_VERSION_NUMBER "${GRAPHOS_VERSION}")

# ---------------------------------------------------------------------------
# Dependencies, all built from source and linked statically
# ---------------------------------------------------------------------------
include(FetchContent)
set(FETCHCONTENT_QUIET ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SFML_BUILD_AUDIO OFF CACHE BOOL "" FORCE)
set(SFML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SFML_BUILD_DOC OFF CACHE BOOL "" FORCE)
set(SFML_USE_STATIC_STD_LIBS OFF CACHE BOOL "" FORCE)
# macOS Retina: SFML 2.6's Cocoa backend hard-codes highDpi = NO for windowed windows, so the
# OpenGL surface is 1x and Retina screens get a blurry upscale whatever Info.plist says
# (SFML issue #353). When SFML is downloaded, patch it so that windows WITH a title bar (the
# control panel) get a Retina surface, and borderless ones (the full-screen drawing overlay)
# keep the 1x surface: at Retina size the overlay has 4x the pixels to redraw on every pen
# move, which made drawing visibly less smooth. In a Retina window, sizes are asked for in
# points while SFML reports framebuffer pixels; main.cpp scales the UI to match.
# The sed program is in a file of its own so that CMake doesn't touch its ; and \ characters.
set(SFML_PATCH "")
if(APPLE)
    set(SFML_PATCH PATCH_COMMAND sed -i.orig -f "${CMAKE_CURRENT_SOURCE_DIR}/cmake/sfml-retina.sed"
        src/SFML/Window/OSX/SFWindowController.mm)
endif()
FetchContent_Declare(sfml
    GIT_REPOSITORY https://github.com/SFML/SFML.git
    GIT_TAG 2.6.2
    GIT_SHALLOW ON
    ${SFML_PATCH})

# Sources only (SOURCE_SUBDIR points nowhere so their CMake projects aren't added);
# they are compiled straight into our target below.
FetchContent_Declare(imgui
    GIT_REPOSITORY https://github.com/ocornut/imgui.git
    GIT_TAG v1.91.9
    GIT_SHALLOW ON
    SOURCE_SUBDIR do-not-build)

FetchContent_Declare(imgui_sfml
    GIT_REPOSITORY https://github.com/SFML/imgui-sfml.git
    GIT_TAG v2.6.1
    GIT_SHALLOW ON
    SOURCE_SUBDIR do-not-build)

FetchContent_MakeAvailable(sfml imgui imgui_sfml)

if(APPLE)  # fail loudly instead of shipping a blurry app if the patch above didn't apply
    file(READ "${sfml_SOURCE_DIR}/src/SFML/Window/OSX/SFWindowController.mm" _sfml_wc)
    if(NOT _sfml_wc MATCHES "m_highDpi = \\(style & sf::Style::Titlebar\\) \\? YES : NO;")
        message(FATAL_ERROR "SFML Retina patch was not applied to SFWindowController.mm")
    endif()
endif()

# ---------------------------------------------------------------------------
# The app
# ---------------------------------------------------------------------------
set(SOURCES
    src/main.cpp
    src/canvas.cpp
    src/net.cpp
    src/config.cpp
    src/jpeg.cpp
    src/usb.cpp
    ${imgui_SOURCE_DIR}/imgui.cpp
    ${imgui_SOURCE_DIR}/imgui_draw.cpp
    ${imgui_SOURCE_DIR}/imgui_tables.cpp
    ${imgui_SOURCE_DIR}/imgui_widgets.cpp
    ${imgui_sfml_SOURCE_DIR}/imgui-SFML.cpp)

if(WIN32)
    list(APPEND SOURCES src/platform_windows.cpp packaging/windows/graphos.rc)
elseif(APPLE)
    list(APPEND SOURCES src/platform_macos.mm)
else()
    list(APPEND SOURCES src/platform_linux.cpp)
endif()

if(APPLE)
    set(ICON_FILE "${CMAKE_CURRENT_SOURCE_DIR}/packaging/macos/Graphos.icns")
    if(EXISTS "${ICON_FILE}")
        list(APPEND SOURCES "${ICON_FILE}")
        set_source_files_properties("${ICON_FILE}" PROPERTIES MACOSX_PACKAGE_LOCATION Resources)
    endif()
    add_executable(Graphos MACOSX_BUNDLE ${SOURCES})
    set_target_properties(Graphos PROPERTIES
        MACOSX_BUNDLE_INFO_PLIST "${CMAKE_CURRENT_SOURCE_DIR}/packaging/macos/Info.plist.in"
        MACOSX_BUNDLE_BUNDLE_VERSION "${GRAPHOS_VERSION_NUMBER}"
        MACOSX_BUNDLE_SHORT_VERSION_STRING "${GRAPHOS_VERSION_NUMBER}")
else()
    add_executable(Graphos ${SOURCES})
endif()

target_include_directories(Graphos PRIVATE
    src third_party ${imgui_SOURCE_DIR} ${imgui_sfml_SOURCE_DIR})
target_compile_definitions(Graphos PRIVATE
    GRAPHOS_VERSION="${GRAPHOS_VERSION}"
    IMGUI_USER_CONFIG="imconfig-SFML.h")

find_package(OpenGL REQUIRED)
target_link_libraries(Graphos PRIVATE sfml-graphics sfml-window sfml-network sfml-system OpenGL::GL)

if(WIN32)
    target_compile_definitions(Graphos PRIVATE NOMINMAX WIN32_LEAN_AND_MEAN UNICODE _UNICODE)
    target_link_libraries(Graphos PRIVATE dwmapi shcore iphlpapi ws2_32 gdi32 user32 shell32 ole32 advapi32)
    set_target_properties(Graphos PROPERTIES WIN32_EXECUTABLE TRUE)  # no console window
    if(MINGW)
        # one self-contained .exe: no libstdc++/libgcc/winpthread DLLs
        target_link_options(Graphos PRIVATE -static -static-libgcc -static-libstdc++ $<$<CONFIG:Release>:-s>)
    endif()
elseif(APPLE)
    target_link_libraries(Graphos PRIVATE
        "-framework Cocoa" "-framework ScreenCaptureKit" "-framework CoreMedia"
        "-framework CoreVideo" "-framework ApplicationServices" "-framework CoreGraphics")
    target_compile_options(Graphos PRIVATE $<$<COMPILE_LANGUAGE:OBJCXX>:-fobjc-arc>)
    # -ObjC: keep the Objective-C categories inside the static SFML libraries.
    # dead_strip_dylibs: drop SFML's freetype framework if nothing uses it (we never load fonts through SFML).
    target_link_options(Graphos PRIVATE -ObjC -Wl,-dead_strip_dylibs)
else()
    find_package(X11 REQUIRED)
    find_package(Threads REQUIRED)
    target_link_libraries(Graphos PRIVATE X11::X11 X11::Xext X11::Xtst Threads::Threads)
    target_link_options(Graphos PRIVATE -Wl,--as-needed $<$<CONFIG:Release>:-s>)
endif()
