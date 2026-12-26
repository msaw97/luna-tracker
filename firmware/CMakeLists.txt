cmake_minimum_required(VERSION 3.22)
set(IDF_TARGET esp32s3)
set(PROJECT_VER "1.0.0-dev")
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
project(luna-link)

# An existing build/sdkconfig takes precedence over sdkconfig.defaults.
if(NOT CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE OR NOT CONFIG_ESPTOOLPY_FLASHSIZE_8MB
   OR NOT CONFIG_PARTITION_TABLE_CUSTOM OR NOT CONFIG_PARTITION_TABLE_FILENAME STREQUAL "partitions.csv")
    message(FATAL_ERROR "Luna Link requires its 8 MiB A/B layout and rollback bootloader. Use a fresh build directory (idf.py -B build/ab build).")
endif()
