cmake_minimum_required(VERSION 3.22)
set(IDF_TARGET esp32s3)
set(LUNA_BUILD "1" CACHE STRING "Monotonic Luna RadioLink image revision")
set(LUNA_OTA_PUBLIC_KEY "" CACHE FILEPATH "Owner's uncompressed P-256 public key; empty disables USB and Wi-Fi updates")
if(NOT LUNA_BUILD MATCHES "^[1-9][0-9]*$" OR LUNA_BUILD GREATER 2147483647)
    message(FATAL_ERROR "LUNA_BUILD must be a positive decimal integer up to 2147483647")
endif()
set(PROJECT_VER "ll1-${LUNA_BUILD}")
set(SDKCONFIG "${CMAKE_BINARY_DIR}/sdkconfig")

# Use the upstream ESP-IDF component with its native EspHal, not Arduino.
set(deps "${CMAKE_BINARY_DIR}/deps")
set(archive "${deps}/RadioLib.tar.gz")
set(hash "82e3c968da9e53d45d299935ff2deb519014184863d1213f7f9274d7772d60df")
file(MAKE_DIRECTORY "${deps}")
file(DOWNLOAD "https://codeload.github.com/jgromes/RadioLib/tar.gz/refs/tags/8.0.0"
     "${archive}" EXPECTED_HASH SHA256=${hash} TLS_VERIFY ON TIMEOUT 120)
if(NOT EXISTS "${deps}/RadioLib-${hash}.ok" OR NOT EXISTS "${deps}/RadioLib/CMakeLists.txt")
    file(ARCHIVE_EXTRACT INPUT "${archive}" DESTINATION "${deps}")
    file(RENAME "${deps}/RadioLib-8.0.0" "${deps}/RadioLib")
    file(TOUCH "${deps}/RadioLib-${hash}.ok")
endif()
set(EXTRA_COMPONENT_DIRS "${deps}/RadioLib")
set(COMPONENTS main)
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
# Stable ESP-IDF image ID checked by existing OTA boot paths, not the product label.
project(luna-link)

# An existing build/sdkconfig takes precedence over sdkconfig.defaults.
if(NOT CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE OR NOT CONFIG_ESPTOOLPY_FLASHSIZE_8MB
   OR NOT CONFIG_PARTITION_TABLE_CUSTOM OR NOT CONFIG_PARTITION_TABLE_FILENAME STREQUAL "partitions.csv")
    message(FATAL_ERROR "Luna RadioLink requires its 8 MiB A/B layout and rollback bootloader. Use a fresh build directory (idf.py -B build/ab build).")
endif()
if(NOT CONFIG_PM_ENABLE OR CONFIG_PM_DFS_INIT_AUTO OR NOT CONFIG_FREERTOS_USE_TICKLESS_IDLE
   OR NOT CONFIG_LIBC_TIME_SYSCALL_USE_RTC_HRT OR NOT CONFIG_FREERTOS_HZ EQUAL 1000)
    message(FATAL_ERROR "Tracker power management requires the current sdkconfig.defaults. Use a fresh build directory.")
endif()
