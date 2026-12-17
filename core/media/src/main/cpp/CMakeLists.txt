cmake_minimum_required(VERSION 3.22.1)
project(evcam_media LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
add_compile_options(-Wall -Wextra -Werror)

set(STORAGE_SOURCES
    storage/file_publication.cpp
    storage/segment_file.cpp
    storage/media_files.cpp
    storage/storage.cpp
    storage/mp4.cpp
    playback/playback_files.cpp
)

add_library(storage_objects OBJECT ${STORAGE_SOURCES})
target_include_directories(storage_objects PRIVATE .)

if(ANDROID)
    target_sources(storage_objects PRIVATE playback/recovery.cpp)
    add_library(render_objects OBJECT
        camera/capture.cpp
        render/compositor.cpp
        render/render_loop.cpp
        render/encoder_egl_context.cpp
        render/encoder_surface.cpp
        render/thumbnail_readback.cpp
        render/image_acquirer.cpp
        render/lens_plan.cpp
        render/preview_output.cpp
        render/renderer.cpp
        render/scene.cpp
        render/watermark.cpp
    )
    add_library(recording_objects OBJECT
        recording/codec_lane.cpp
        recording/codec_drain.cpp
        recording/mux_input.cpp
        recording/recovery_journal.cpp
        recording/segment_muxer.cpp
        recording/segment_writer.cpp
    )
    add_library(evcam_media SHARED
        diagnostics/log.cpp
        jni/diagnostics_jni.cpp
        jni/render_jni.cpp
        jni/storage_jni.cpp
    )
    foreach(target IN ITEMS storage_objects render_objects recording_objects evcam_media)
        target_include_directories(${target} PRIVATE .)
        set_target_properties(${target} PROPERTIES POSITION_INDEPENDENT_CODE ON CXX_VISIBILITY_PRESET hidden)
    endforeach()
    target_link_libraries(evcam_media PRIVATE render_objects recording_objects storage_objects
        android camera2ndk EGL GLESv3 jnigraphics log mediandk)
else()
    enable_testing()
    foreach(test IN ITEMS frame_handoff renderer_geometry gop_order mux_queue segment_writer storage log_channel metrics)
        add_executable(${test}_test ../../test/cpp/${test}_test.cpp)
        target_include_directories(${test}_test PRIVATE .)
        target_compile_options(${test}_test PRIVATE -UNDEBUG)
        add_test(NAME ${test} COMMAND ${test}_test)
    endforeach()
    target_link_libraries(storage_test PRIVATE storage_objects)
    target_link_libraries(segment_writer_test PRIVATE storage_objects)
    find_package(Threads REQUIRED)
    target_sources(renderer_geometry_test PRIVATE render/lens_plan.cpp)
    target_link_libraries(renderer_geometry_test PRIVATE Threads::Threads)
    target_link_libraries(storage_test PRIVATE Threads::Threads)
    target_link_libraries(segment_writer_test PRIVATE Threads::Threads)
    target_link_libraries(frame_handoff_test PRIVATE Threads::Threads)
    target_link_libraries(gop_order_test PRIVATE Threads::Threads)
    target_link_libraries(log_channel_test PRIVATE Threads::Threads)
    target_sources(mux_queue_test PRIVATE recording/recovery_journal.cpp)
    target_link_libraries(mux_queue_test PRIVATE Threads::Threads)
    set_tests_properties(frame_handoff gop_order mux_queue segment_writer log_channel PROPERTIES TIMEOUT 5)
endif()
