# TideBox native guest runtime 构建（NDK 环境）
#
# 产物：libtide_guest.so，打包进 app/src/main/jniLibs/arm64-v8a/
# 用属性/Binder/传输三模块 + JNI 会话层编译；完整 Android 用户空间另接 AOSP 产物。
cmake_minimum_required(VERSION 3.18)
project(tide_guest C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_EXTENSIONS ON)          # 与 gnu11 一致，启用 POSIX
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -Wall -Wextra -fPIC")

add_library(tide_guest SHARED
        src/tide_property.c
        src/tide_binder.c
        src/tide_transport.c
        src/tide_inprocess.c
        src/tide_guest.c)

target_include_directories(tide_guest PRIVATE include)

if(ANDROID)
    find_library(log-lib log)
    target_link_libraries(tide_guest ${log-lib})
endif()
