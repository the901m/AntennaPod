cmake_minimum_required(VERSION 3.22)
project(antennapod_transcription)

# libtinyasr.a is built by the buildTinyasr Gradle task (cargo) or provided prebuilt
# in src/main/cpp/libs/<abi>/libtinyasr.a.
add_library(tinyasr_jni SHARED tinyasr_jni.c)
target_include_directories(tinyasr_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/include)

target_link_libraries(tinyasr_jni
        ${CMAKE_CURRENT_SOURCE_DIR}/libs/${ANDROID_ABI}/libtinyasr.a
        android
        log)
