#pragma once
#include <cstdint>
#include <string>
#include <string_view>

// Use CSV names so the host test exercises the actual partition table.
using esp_partition_type_t = std::string_view;
using esp_partition_subtype_t = std::string_view;
constexpr auto ESP_PARTITION_TYPE_APP = "app";
constexpr auto ESP_PARTITION_TYPE_DATA = "data";
constexpr auto ESP_PARTITION_SUBTYPE_DATA_NVS = "nvs";
constexpr auto ESP_PARTITION_SUBTYPE_DATA_OTA = "ota";
constexpr auto ESP_PARTITION_SUBTYPE_DATA_UNDEFINED = "undefined";
constexpr auto ESP_PARTITION_SUBTYPE_APP_OTA_0 = "ota_0";
constexpr auto ESP_PARTITION_SUBTYPE_APP_OTA_1 = "ota_1";
struct esp_partition_t {
    std::string label, type, subtype;
    uint32_t address{}, size{};
    bool readonly{};
};
enum esp_ota_img_states_t {
    ESP_OTA_IMG_NEW, ESP_OTA_IMG_PENDING_VERIFY, ESP_OTA_IMG_VALID,
    ESP_OTA_IMG_INVALID, ESP_OTA_IMG_ABORTED, ESP_OTA_IMG_UNDEFINED
};
constexpr int ESP_OK = 0;
const esp_partition_t* esp_partition_find_first(esp_partition_type_t, esp_partition_subtype_t, const char*);
uint8_t esp_ota_get_app_partition_count();
const esp_partition_t* esp_ota_get_running_partition();
const esp_partition_t* esp_ota_get_boot_partition();
int esp_ota_get_state_partition(const esp_partition_t*, esp_ota_img_states_t*);
int esp_ota_mark_app_valid_cancel_rollback();
int esp_ota_mark_app_invalid_rollback_and_reboot();
using esp_ota_handle_t = unsigned;
const esp_partition_t* esp_ota_get_next_update_partition(const esp_partition_t*);
int esp_ota_begin(const esp_partition_t*, size_t, esp_ota_handle_t*);
int esp_ota_write_with_offset(esp_ota_handle_t, const void*, size_t, uint32_t);
int esp_partition_read(const esp_partition_t*, size_t, void*, size_t);
int esp_ota_abort(esp_ota_handle_t);
int esp_ota_end(esp_ota_handle_t);
int esp_ota_set_boot_partition(const esp_partition_t*);
