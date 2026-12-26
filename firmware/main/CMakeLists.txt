idf_component_register(SRCS "main.cpp" "gnss.cpp" "node.cpp" "link.cpp" "usb.cpp" "ota.cpp"
    INCLUDE_DIRS "."
    PRIV_REQUIRES RadioLib esp_timer esp_driver_uart esp_driver_usb_serial_jtag
                  esp_driver_gpio nvs_flash mbedtls app_update)
target_compile_features(${COMPONENT_LIB} PRIVATE cxx_std_20)
