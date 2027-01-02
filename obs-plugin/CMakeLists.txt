cmake_minimum_required(VERSION 3.24)
project(openstream_obs_plugin VERSION 1.7.0 LANGUAGES CXX)
include(CTest)
find_package(Threads REQUIRED)
# Match the Android release version in android/gradle.properties and the
# installer defaults. Release workflows override OPENSTREAM_VERSION from the tag.
# Releases ship the APK + plugin atomically.
set(OPENSTREAM_VERSION "${PROJECT_VERSION}" CACHE STRING "Version embedded in the OBS plugin")

# Releases are built against OBS Studio 32.2.1 x64.  Its bundled FFmpeg ABI is
# avformat 62, avcodec 62, avutil 60 and swscale 9.  Keeping this declaration
# here makes accidental ABI changes fail at configure time instead of at OBS
# module-load time.  The enforcement below is Windows-only: Linux links the
# distro OBS/FFmpeg system ABI.
set(OPENSTREAM_OBS_BASELINE "32.2.1")
set(OPENSTREAM_FFMPEG_ABI "avformat-62;avcodec-62;avutil-60;swscale-9")

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(openstream-obs MODULE
    src/async-control-client.cpp
    src/iso-recorder.cpp
    src/openstream-source.cpp
)

if (BUILD_TESTING)
    add_executable(openstream-tally-tests tests/test_tally.cpp)
    add_test(NAME openstream-tally-tests COMMAND openstream-tally-tests)
    add_executable(openstream-network-routes-tests tests/test_network_routes.cpp)
    target_link_libraries(openstream-network-routes-tests PRIVATE Threads::Threads)
    add_test(NAME openstream-network-routes-tests COMMAND openstream-network-routes-tests)
    add_executable(openstream-iso-timeline-tests tests/test_iso_timeline.cpp)
    target_include_directories(openstream-iso-timeline-tests PRIVATE src)
    add_test(NAME openstream-iso-timeline-tests COMMAND openstream-iso-timeline-tests)

    add_executable(openstream-obs-contract-tests
        tests/test_contracts.cpp
        src/async-control-client.cpp
    )
    target_include_directories(openstream-obs-contract-tests PRIVATE src)
    target_link_libraries(openstream-obs-contract-tests PRIVATE Threads::Threads)
    add_test(NAME openstream-obs-contract-tests COMMAND openstream-obs-contract-tests)

    # POSIX SIGPIPE hardening for the camera-control channel has no libobs/Qt
    # dependency, so it is covered by a dedicated hermetic test (forked
    # children, disconnected peer, default SIGPIPE disposition).
    add_executable(openstream-obs-sigpipe-tests
        tests/test_sigpipe.cpp
    )
    target_include_directories(openstream-obs-sigpipe-tests PRIVATE src)
    add_test(NAME openstream-obs-sigpipe-tests COMMAND openstream-obs-sigpipe-tests)
endif()

find_package(Qt6 6.2 COMPONENTS Core REQUIRED)

if (BUILD_TESTING)
    add_executable(openstream-camera-presets-tests tests/test_camera_presets.cpp)
    target_include_directories(openstream-camera-presets-tests PRIVATE src)
    target_link_libraries(openstream-camera-presets-tests PRIVATE Qt6::Core)
    add_test(NAME openstream-camera-presets-tests COMMAND openstream-camera-presets-tests)

    add_executable(openstream-automation-tests tests/test_automation.cpp)
    target_include_directories(openstream-automation-tests PRIVATE src)
    target_link_libraries(openstream-automation-tests PRIVATE Qt6::Core)
    add_test(NAME openstream-automation-tests COMMAND openstream-automation-tests)

    add_executable(openstream-control-json-tests tests/test_control_json.cpp)
    target_include_directories(openstream-control-json-tests PRIVATE src)
    target_link_libraries(openstream-control-json-tests PRIVATE Qt6::Core)
    add_test(NAME openstream-control-json-tests COMMAND openstream-control-json-tests)

    add_executable(openstream-camera-link-tests tests/test_camera_link.cpp)
    target_include_directories(openstream-camera-link-tests PRIVATE src)
    target_link_libraries(openstream-camera-link-tests PRIVATE Qt6::Core)
    add_test(NAME openstream-camera-link-tests COMMAND openstream-camera-link-tests)
    if (WIN32)
        set_tests_properties(openstream-camera-link-tests openstream-control-json-tests openstream-camera-presets-tests openstream-automation-tests PROPERTIES
            ENVIRONMENT_MODIFICATION "PATH=path_list_prepend:$<TARGET_FILE_DIR:Qt6::Core>")
    endif()
endif()

if (WIN32)
    if (NOT DEFINED OBS_ROOT)
        message(FATAL_ERROR "Set OBS_ROOT to the OBS Studio install, source checkout, build tree, or development SDK root.")
    endif()

    find_path(OBS_INCLUDE_DIR
        NAMES obs-module.h
        HINTS ${OBS_ROOT}
        PATH_SUFFIXES include libobs
        REQUIRED
    )

    find_path(AVFORMAT_INCLUDE_DIR
        NAMES libavformat/avformat.h
        HINTS ${FFMPEG_ROOT}
        PATH_SUFFIXES include
        REQUIRED
    )
    find_library(AVFORMAT_LIBRARY
        NAMES avformat
        HINTS ${FFMPEG_ROOT}
        PATH_SUFFIXES lib lib/x64
        REQUIRED
    )
    find_library(AVCODEC_LIBRARY
        NAMES avcodec
        HINTS ${FFMPEG_ROOT}
        PATH_SUFFIXES lib lib/x64
        REQUIRED
    )
    find_library(AVUTIL_LIBRARY
        NAMES avutil
        HINTS ${FFMPEG_ROOT}
        PATH_SUFFIXES lib lib/x64
        REQUIRED
    )
    find_library(SWSCALE_LIBRARY
        NAMES swscale
        HINTS ${FFMPEG_ROOT}
        PATH_SUFFIXES lib lib/x64
        REQUIRED
    )

    # Enforce the FFmpeg ABI gate even when OPENSTREAM_OBS_BIN is unset: fail
    # explicitly instead of silently skipping verification and linking an
    # unchecked ABI.
    if (NOT DEFINED OPENSTREAM_OBS_BIN OR "${OPENSTREAM_OBS_BIN}" STREQUAL "")
        message(FATAL_ERROR "OPENSTREAM_OBS_BIN must point to the OBS ${OPENSTREAM_OBS_BASELINE} x64 bin dir for FFmpeg ABI verification.")
    endif()
    foreach(_openstream_ffmpeg_dll IN LISTS OPENSTREAM_FFMPEG_ABI)
        string(REGEX MATCH "^([a-z]+)-([0-9]+)$" _matched "${_openstream_ffmpeg_dll}")
        set(_ffmpeg_library "${CMAKE_MATCH_1}")
        set(_ffmpeg_major "${CMAKE_MATCH_2}")
        string(TOUPPER "${_ffmpeg_library}" _ffmpeg_library_upper)
        set(_ffmpeg_header "${AVFORMAT_INCLUDE_DIR}/lib${_ffmpeg_library}/version_major.h")
        if (NOT EXISTS "${_ffmpeg_header}")
            set(_ffmpeg_header "${AVFORMAT_INCLUDE_DIR}/lib${_ffmpeg_library}/version.h")
        endif()
        file(STRINGS "${_ffmpeg_header}" _ffmpeg_major_definition
             REGEX "^#define[ 	]+LIB${_ffmpeg_library_upper}_VERSION_MAJOR[ 	]+${_ffmpeg_major}([ 	]|$)")
        if (NOT _ffmpeg_major_definition)
            message(FATAL_ERROR "FFmpeg headers must match the OBS runtime ABI (${_openstream_ffmpeg_dll}).")
        endif()
        if (NOT EXISTS "${OPENSTREAM_OBS_BIN}/${_openstream_ffmpeg_dll}.dll" AND
            NOT EXISTS "${OPENSTREAM_OBS_BIN}/${_openstream_ffmpeg_dll}.DLL")
            message(FATAL_ERROR "OpenStream releases require OBS ${OPENSTREAM_OBS_BASELINE} x64 and ${_openstream_ffmpeg_dll}.dll")
        endif()
    endforeach()

    find_library(OBS_LIBRARY
        NAMES obs libobs
        HINTS ${OBS_ROOT} ${FFMPEG_ROOT}
        PATH_SUFFIXES lib lib/x64 build/libobs/Release build_x64/libobs/Release bin/64bit bin/64bit/obs
        REQUIRED
    )
else()
    # Linux: build against the distro OBS Studio / FFmpeg / Qt6 development
    # packages (e.g. libobs-dev, libavformat-dev, qt6-base-dev). OBS_ROOT is
    # not required; pkg-config locates the system ABI first and standard
    # include/library paths are the fallback. There is intentionally no
    # FFmpeg ABI pin on this path: the module links whatever
    # libavformat/libavcodec the system OBS was built against (documented in
    # The Windows release pin above is untouched.
    find_package(PkgConfig QUIET)
    if (PkgConfig_FOUND)
        pkg_check_modules(PC_LIBOBS QUIET libobs)
        pkg_check_modules(PC_OBS_FRONTEND QUIET obs-frontend-api)
        pkg_check_modules(PC_AVFORMAT QUIET libavformat)
        pkg_check_modules(PC_AVCODEC QUIET libavcodec)
        pkg_check_modules(PC_AVUTIL QUIET libavutil)
        pkg_check_modules(PC_SWSCALE QUIET libswscale)
    endif()

    find_path(OBS_INCLUDE_DIR
        NAMES obs-module.h
        HINTS ${PC_LIBOBS_INCLUDE_DIRS}
        PATHS /usr/include/obs /usr/local/include/obs
        REQUIRED
    )
    find_library(OBS_LIBRARY
        NAMES obs
        HINTS ${PC_LIBOBS_LIBRARY_DIRS}
        REQUIRED
    )
    find_path(AVFORMAT_INCLUDE_DIR
        NAMES libavformat/avformat.h
        HINTS ${PC_AVFORMAT_INCLUDE_DIRS}
        PATHS /usr/include /usr/local/include
        REQUIRED
    )
    find_library(AVFORMAT_LIBRARY
        NAMES avformat
        HINTS ${PC_AVFORMAT_LIBRARY_DIRS}
        REQUIRED
    )
    find_library(AVCODEC_LIBRARY
        NAMES avcodec
        HINTS ${PC_AVCODEC_LIBRARY_DIRS}
        REQUIRED
    )
    find_library(AVUTIL_LIBRARY
        NAMES avutil
        HINTS ${PC_AVUTIL_LIBRARY_DIRS}
        REQUIRED
    )
    find_library(SWSCALE_LIBRARY
        NAMES swscale
        HINTS ${PC_SWSCALE_LIBRARY_DIRS}
        REQUIRED
    )
endif()

if (BUILD_TESTING)
    add_executable(openstream-hw-transfer-tests tests/test_hw_transfer.cpp)
    target_include_directories(openstream-hw-transfer-tests PRIVATE src ${AVFORMAT_INCLUDE_DIR})
    add_test(NAME openstream-hw-transfer-tests COMMAND openstream-hw-transfer-tests)
endif()

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/obsconfig.h"
"#pragma once\n"
"#define OBS_DATA_PATH \"data/obs-studio\"\n"
"#define OBS_PLUGIN_PATH \"obs-plugins/64bit\"\n"
"#define OBS_PLUGIN_DESTINATION \"obs-plugins/64bit\"\n"
"#define OBS_RELEASE_CANDIDATE 0\n"
"#define OBS_BETA 0\n"
)

target_include_directories(openstream-obs PRIVATE
    ${CMAKE_CURRENT_BINARY_DIR}
    ${OBS_INCLUDE_DIR}
    ${AVFORMAT_INCLUDE_DIR}
)

target_link_libraries(openstream-obs PRIVATE
    ${OBS_LIBRARY}
    Qt6::Core
    ${AVFORMAT_LIBRARY}
    ${AVCODEC_LIBRARY}
    ${AVUTIL_LIBRARY}
    ${SWSCALE_LIBRARY}
)

if (WIN32 OR (UNIX AND NOT APPLE))
    # Native OBS Studio exposes its dock API through obs-frontend-api. Keep
    # this UI dependency at the plugin boundary; the media engine stays in
    # openstream-source.cpp and does not depend on OBS frontend or Qt Widgets.
    find_package(Qt6 6.2 COMPONENTS Widgets REQUIRED)
    if (WIN32)
        find_path(OBS_FRONTEND_INCLUDE_DIR
            NAMES obs-frontend-api.h
            HINTS ${OBS_ROOT}
            PATH_SUFFIXES frontend/api include
            REQUIRED
        )
        find_library(OBS_FRONTEND_LIBRARY
            NAMES obs-frontend-api
            HINTS ${OBS_ROOT} ${FFMPEG_ROOT}
            PATH_SUFFIXES lib lib/x64 build/UI/obs-frontend-api/Release bin/64bit
            REQUIRED
        )
        target_include_directories(openstream-obs PRIVATE ${OBS_FRONTEND_INCLUDE_DIR})
    else()
        find_library(OBS_FRONTEND_LIBRARY
            NAMES obs-frontend-api
            HINTS ${PC_OBS_FRONTEND_LIBRARY_DIRS} ${PC_LIBOBS_LIBRARY_DIRS}
            REQUIRED
        )
    endif()
    target_sources(openstream-obs PRIVATE src/openstream-dock.cpp src/camera-overview.cpp
        src/update-notice.cpp src/user-count.cpp src/https-request.cpp src/obs-automation.cpp)
    target_link_libraries(openstream-obs PRIVATE Qt6::Widgets ${OBS_FRONTEND_LIBRARY})
endif()

if (MSVC)
    # Keep UTF-8 string literals (for example "1×" lens labels and status dashes)
    # identical between Windows MSVC and Linux GCC builds.
    target_compile_options(openstream-obs PRIVATE /utf-8)
endif()

if (WIN32)
    target_link_libraries(openstream-obs PRIVATE ws2_32 iphlpapi)
endif()

if (BUILD_TESTING AND UNIX AND NOT APPLE)
    add_executable(openstream-source-settings-tests
        tests/test_source_settings.cpp src/async-control-client.cpp src/iso-recorder.cpp)
    get_target_property(_plugin_includes openstream-obs INCLUDE_DIRECTORIES)
    get_target_property(_plugin_libraries openstream-obs LINK_LIBRARIES)
    target_include_directories(openstream-source-settings-tests PRIVATE ${_plugin_includes})
    target_link_libraries(openstream-source-settings-tests PRIVATE ${_plugin_libraries} Threads::Threads)
    target_compile_definitions(openstream-source-settings-tests PRIVATE OPENSTREAM_VERSION="${OPENSTREAM_VERSION}")
    add_test(NAME openstream-source-settings-tests COMMAND openstream-source-settings-tests)

    add_executable(openstream-iso-recorder-tests
        tests/test_iso_recorder.cpp src/iso-recorder.cpp)
    target_include_directories(openstream-iso-recorder-tests PRIVATE src ${_plugin_includes})
    target_link_libraries(openstream-iso-recorder-tests PRIVATE
        Qt6::Core
        ${AVFORMAT_LIBRARY}
        ${AVCODEC_LIBRARY}
        ${AVUTIL_LIBRARY}
        Threads::Threads)
    add_test(NAME openstream-iso-recorder-tests COMMAND openstream-iso-recorder-tests)
    set_tests_properties(openstream-iso-recorder-tests PROPERTIES TIMEOUT 60)

    # A stand-in phone streams into the real source over discovery, HTTP and SRT.
    find_package(Python3 COMPONENTS Interpreter)
    if (Python3_FOUND)
        add_executable(openstream-phone-stream-host
            tests/phone_stream_host.cpp src/async-control-client.cpp src/iso-recorder.cpp)
        target_include_directories(openstream-phone-stream-host PRIVATE ${_plugin_includes})
        target_link_libraries(openstream-phone-stream-host PRIVATE ${_plugin_libraries} Threads::Threads)
        target_compile_definitions(openstream-phone-stream-host PRIVATE OPENSTREAM_VERSION="${OPENSTREAM_VERSION}")
        add_test(NAME openstream-phone-stream COMMAND Python3::Interpreter
            ${CMAKE_CURRENT_SOURCE_DIR}/tests/phone_stream.py $<TARGET_FILE:openstream-phone-stream-host>)
        set_tests_properties(openstream-phone-stream PROPERTIES SKIP_RETURN_CODE 77 TIMEOUT 150)
    endif()

    # The test provides its own cameras, so it does not link libobs.
    add_executable(openstream-camera-overview-tests tests/test_camera_overview.cpp src/camera-overview.cpp)
    target_include_directories(openstream-camera-overview-tests PRIVATE src ${_plugin_includes})
    target_link_libraries(openstream-camera-overview-tests PRIVATE Qt6::Widgets)
    add_test(NAME openstream-camera-overview-tests COMMAND openstream-camera-overview-tests)
    set_tests_properties(openstream-camera-overview-tests PROPERTIES ENVIRONMENT "QT_QPA_PLATFORM=offscreen")

    # The test replaces https_request, so it never touches the network.
    add_executable(openstream-user-count-tests tests/test_user_count.cpp src/user-count.cpp)
    target_include_directories(openstream-user-count-tests PRIVATE src)
    target_link_libraries(openstream-user-count-tests PRIVATE Qt6::Widgets Threads::Threads)
    target_compile_definitions(openstream-user-count-tests PRIVATE OPENSTREAM_VERSION="${OPENSTREAM_VERSION}")
    add_test(NAME openstream-user-count-tests COMMAND openstream-user-count-tests)
    set_tests_properties(openstream-user-count-tests PROPERTIES ENVIRONMENT "QT_QPA_PLATFORM=offscreen")

    add_executable(openstream-dock-tests
        tests/test_openstream_dock.cpp
        src/openstream-dock.cpp
        src/camera-overview.cpp
        src/update-notice.cpp src/user-count.cpp src/https-request.cpp)
    target_include_directories(openstream-dock-tests PRIVATE src ${_plugin_includes})
    target_link_libraries(openstream-dock-tests PRIVATE Qt6::Widgets)
    target_compile_definitions(openstream-dock-tests PRIVATE OPENSTREAM_VERSION="${OPENSTREAM_VERSION}")
    add_test(NAME openstream-dock-tests COMMAND openstream-dock-tests)
    set_tests_properties(openstream-dock-tests PROPERTIES ENVIRONMENT "QT_QPA_PLATFORM=offscreen")
endif()

target_compile_definitions(openstream-obs PRIVATE
    OPENSTREAM_VERSION="${OPENSTREAM_VERSION}"
)

if (WIN32)
    # Keep the existing Windows packaging contract outside this Linux release.
    set_target_properties(openstream-obs PROPERTIES PREFIX "")
else()
    set_target_properties(openstream-obs PROPERTIES PREFIX "")
endif()

# Install rules: `cmake --install` stages the module into OBS's plugin dir.
# Windows keeps the historical obs-plugins/64bit layout; Linux follows the
# distro libdir (e.g. /usr/lib/obs-plugins or ~/.local/lib/obs-plugins).
if (WIN32)
    install(TARGETS openstream-obs
        RUNTIME DESTINATION "obs-plugins/64bit"
        LIBRARY DESTINATION "obs-plugins/64bit"
        ARCHIVE DESTINATION "obs-plugins/64bit")
else()
    include(GNUInstallDirs)
    install(TARGETS openstream-obs
        LIBRARY DESTINATION "${CMAKE_INSTALL_LIBDIR}/obs-plugins")
endif()

message(STATUS "Building OpenStream OBS source with FFmpeg SRT input support.")
message(STATUS "OpenStream OBS baseline: ${OPENSTREAM_OBS_BASELINE}; FFmpeg ABI: ${OPENSTREAM_FFMPEG_ABI}")
if (NOT WIN32)
    message(STATUS "OpenStream Linux build: linking system OBS/FFmpeg ABI (no Windows version pin).")
endif()
