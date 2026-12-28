cmake_minimum_required(VERSION 3.22.1)
project(chromebook_dvd LANGUAGES C CXX)

set(ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../..")
set(DVDNAV_BUILD "${ROOT}/build/libdvdnav-${ANDROID_ABI}")
set(DVDNAV_SOURCE "${ROOT}/third_party/libdvdnav")
set(DVDREAD_SOURCE "${ROOT}/third_party/libdvdread")

add_library(dvdread STATIC IMPORTED)
set_target_properties(dvdread PROPERTIES
    IMPORTED_LOCATION "${DVDNAV_BUILD}/subprojects/libdvdread/src/libdvdread.a")
add_library(dvdnav STATIC IMPORTED)
set_target_properties(dvdnav PROPERTIES
    IMPORTED_LOCATION "${DVDNAV_BUILD}/src/libdvdnav.a")

add_library(dvdnav_jni SHARED dvdnav_jni.cpp css_auth.cpp)
target_include_directories(dvdnav_jni PRIVATE
    "${DVDNAV_SOURCE}"
    "${DVDNAV_SOURCE}/src"
    "${DVDNAV_SOURCE}/src/dvdnav"
    "${DVDNAV_BUILD}"
    "${DVDNAV_BUILD}/src"
    "${DVDNAV_BUILD}/src/dvdnav"
    "${DVDREAD_SOURCE}"
    "${DVDREAD_SOURCE}/src"
    "${DVDREAD_SOURCE}/src/dvdread"
    "${DVDNAV_BUILD}/subprojects/libdvdread"
    "${DVDNAV_BUILD}/subprojects/libdvdread/src"
    "${DVDNAV_BUILD}/subprojects/libdvdread/src/dvdread")
find_library(android_log log)
target_link_libraries(dvdnav_jni PRIVATE dvdnav dvdread ${android_log} ${CMAKE_DL_LIBS})
