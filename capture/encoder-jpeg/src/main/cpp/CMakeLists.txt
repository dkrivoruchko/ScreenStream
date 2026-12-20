cmake_minimum_required(VERSION 4.1.2)

project(screenstream_jpeg LANGUAGES CXX)

if (NOT ANDROID_WEAK_API_DEFS)
    message(FATAL_ERROR "ANDROID_WEAK_API_DEFS=ON is required")
endif ()

add_library(screenstream_jpeg SHARED
        native_jpeg_runtime.cpp
        screen_capture_engine_jni.cpp
)

set_target_properties(screenstream_jpeg PROPERTIES
        CXX_VISIBILITY_PRESET hidden
        LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/screenstream_jpeg.map.txt"
        VISIBILITY_INLINES_HIDDEN YES
)

target_compile_features(screenstream_jpeg PRIVATE cxx_std_17)
target_compile_options(screenstream_jpeg PRIVATE
        -Wall
        -Wextra
        -Wpedantic
        -Werror
)

find_library(jnigraphics_library jnigraphics REQUIRED)

target_link_libraries(screenstream_jpeg PRIVATE
        ${jnigraphics_library}
)

# JNI methods are registered dynamically; the version script permits only JNI_OnLoad to remain exported.
target_link_options(screenstream_jpeg PRIVATE
        "-Wl,--no-undefined"
        "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/screenstream_jpeg.map.txt"
)
