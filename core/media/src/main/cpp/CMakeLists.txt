cmake_minimum_required(VERSION 3.22.1)
project(evcam_media LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
add_compile_options(-Wall -Wextra -Werror)

if(ANDROID)
    add_library(evcam_media SHARED
        camera/capture.cpp
        render/compositor.cpp
        render/render_loop.cpp
        render/encoder_surface.cpp
        render/renderer.cpp
        render/scene.cpp
        render/watermark.cpp
        render/render_jni.cpp
        recording/segment_writer.cpp
        playback/storage.cpp
        playback/recovery.cpp
        playback/storage_jni.cpp
        log.cpp
    )
    target_include_directories(evcam_media PRIVATE .)
    target_compile_options(evcam_media PRIVATE -fvisibility=hidden)
    target_link_libraries(evcam_media PRIVATE android camera2ndk EGL GLESv3 jnigraphics log mediandk)
else()
    enable_testing()
    foreach(test IN ITEMS frame_handoff renderer_geometry gop_order segment_writer storage log_channel)
        add_executable(${test}_test ../../test/cpp/${test}_test.cpp)
        target_include_directories(${test}_test PRIVATE .)
        target_compile_options(${test}_test PRIVATE -UNDEBUG)
        add_test(NAME ${test} COMMAND ${test}_test)
    endforeach()
    target_sources(storage_test PRIVATE playback/storage.cpp)
    target_sources(segment_writer_test PRIVATE playback/storage.cpp)
    find_package(Threads REQUIRED)
    target_link_libraries(frame_handoff_test PRIVATE Threads::Threads)
    target_link_libraries(gop_order_test PRIVATE Threads::Threads)
    target_link_libraries(log_channel_test PRIVATE Threads::Threads)
    set_tests_properties(frame_handoff gop_order log_channel PROPERTIES TIMEOUT 5)
endif()
