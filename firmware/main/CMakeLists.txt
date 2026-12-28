idf_component_register(SRCS "main.cpp" "gnss.cpp" "node.cpp" "link.cpp" "usb.cpp" "ota.cpp"
    INCLUDE_DIRS "."
    PRIV_REQUIRES RadioLib esp_timer esp_pm esp_driver_uart esp_driver_usb_serial_jtag
                  esp_driver_gpio nvs_flash mbedtls app_update esp_wifi esp_netif esp_event lwip)
target_compile_features(${COMPONENT_LIB} PRIVATE cxx_std_20)
target_compile_definitions(${COMPONENT_LIB} PRIVATE LUNA_BUILD=${LUNA_BUILD})

if(LUNA_OTA_PUBLIC_KEY)
    idf_build_get_property(python PYTHON)
    # Never embed an arbitrary file (in particular, a private key) into a radio image.
    execute_process(COMMAND "${python}" -c [=[
import sys
from cryptography.hazmat.primitives.asymmetric import ec
with open(sys.argv[1], 'rb') as src:
    point = src.read(66)
if len(point) != 65 or point[0] != 4:
    sys.exit(1)
ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
]=] "${LUNA_OTA_PUBLIC_KEY}" RESULT_VARIABLE bad_key ERROR_QUIET)
    if(NOT bad_key STREQUAL "0")
        message(FATAL_ERROR "Expected a raw 65-byte P-256 public key from ota_package.py")
    endif()
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${LUNA_OTA_PUBLIC_KEY}")
    target_add_binary_data(${COMPONENT_LIB} "${LUNA_OTA_PUBLIC_KEY}" BINARY RENAME_TO luna_owner_pub)
    target_sources(${COMPONENT_LIB} PRIVATE wireless.cpp usb_update.cpp transfer.cpp)
    target_compile_definitions(${COMPONENT_LIB} PRIVATE LUNA_HAS_OTA=1)
else()
    message(WARNING "No LUNA_OTA_PUBLIC_KEY: signed USB and Wi-Fi updates disabled. See docs/ota.md before first installation.")
endif()
