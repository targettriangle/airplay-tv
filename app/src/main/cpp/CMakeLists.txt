cmake_minimum_required(VERSION 3.22)
project(airplaytv C)

set(NATIVE ${CMAKE_CURRENT_SOURCE_DIR}/../../../../native)
set(OPENSSL_DIR ${NATIVE}/openssl/${ANDROID_ABI})
if(NOT EXISTS ${OPENSSL_DIR}/lib/libcrypto.a)
  message(FATAL_ERROR "OpenSSL for ${ANDROID_ABI} missing: run scripts/docker-build.sh scripts/build-openssl.sh")
endif()

add_library(crypto STATIC IMPORTED)
set_target_properties(crypto PROPERTIES IMPORTED_LOCATION ${OPENSSL_DIR}/lib/libcrypto.a)

# libplist (C part only)
file(GLOB PLIST_SRC ${NATIVE}/libplist/src/*.c ${NATIVE}/libplist/libcnary/*.c)
add_library(plist STATIC ${PLIST_SRC})
target_include_directories(plist PUBLIC ${NATIVE}/libplist/include
                           PRIVATE ${NATIVE}/libplist/src ${NATIVE}/libplist/libcnary/include)
target_compile_definitions(plist PRIVATE HAVE_STRNDUP HAVE_STRDUP HAVE_TM_TM_GMTOFF HAVE_TM_TM_ZONE
                           HAVE_TIMEGM HAVE_GMTIME_R HAVE_LOCALTIME_R HAVE_MEMMEM PACKAGE_STRING="libplist-2.7.0" PACKAGE_VERSION="2.7.0")
target_compile_options(plist PRIVATE -w)

# UxPlay protocol core (RAOP / AirPlay mirroring, FairPlay, pairing, internal mDNS responder)
file(GLOB UX_SRC ${NATIVE}/uxplay/*.c ${NATIVE}/uxplay/playfair/*.c ${NATIVE}/uxplay/fairplay_v2/*.c
                 ${NATIVE}/uxplay/llhttp/*.c ${NATIVE}/uxplay/mdnsd/*.c)
add_library(airplay STATIC ${UX_SRC})
target_include_directories(airplay PUBLIC ${NATIVE}/uxplay ${NATIVE}/uxplay/playfair
                           ${NATIVE}/uxplay/fairplay_v2 ${NATIVE}/uxplay/llhttp ${OPENSSL_DIR}/include)
target_compile_definitions(airplay PRIVATE STANDALONE TARGET_POSIX _LINUX _REENTRANT NOHOLD
                           PLIST_210 PLIST_230 OPENSSL_API_COMPAT=0x10101000L)
target_compile_options(airplay PRIVATE -O2 -Wno-everything)
target_link_libraries(airplay PUBLIC plist crypto)

add_library(alac STATIC ${NATIVE}/alac/alac.c)
target_include_directories(alac PUBLIC ${NATIVE}/alac)
target_compile_options(alac PRIVATE -O2 -w)

add_library(airplaytv SHARED jni_bridge.c)
target_compile_options(airplaytv PRIVATE -Wall)
target_link_libraries(airplaytv airplay alac log)
# Reproducible builds: no random build ID in the shared library.
target_link_options(airplaytv PRIVATE -Wl,--build-id=none)
