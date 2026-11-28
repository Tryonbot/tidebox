# TideBox native guest runtime 构建（NDK 环境）
#
# 产物：libtide_guest.so，打包进 app/src/main/jniLibs/arm64-v8a/
# 说明：本骨架实现通信协议与生命周期；完整 Android 用户空间需另接 AOSP 产物。
cmake_minimum_required(VERSION 3.18)
project(tide_guest C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -Wall -Wextra -fPIC")

add_library(tide_guest SHARED
        src/tide_guest.c)

target_include_directories(tide_guest PRIVATE
        include)

# Android NDK 下链接 log（若需要可用 __android_log_print 替换 fprintf）
if(ANDROID)
    find_library(log-lib log)
    target_link_libraries(tide_guest ${log-lib})
endif()
