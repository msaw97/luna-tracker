#include "ota.hpp"
#include <esp_ota_ops.h>
#include <cstdint>

namespace luna {
namespace {
// An app-only write at 0x10000 can boot under an incompatible partition table.
// Refuse it before NVS initialization or a change to the boot selection.
bool matches(esp_partition_type_t type, esp_partition_subtype_t subtype, const char* name,
             uint32_t offset, uint32_t size) {
    const auto* part = esp_partition_find_first(type, subtype, name);
    return part && part->address == offset && part->size == size && !part->readonly;
}

bool luna_layout() {
    return matches(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_NVS, "nvs", 0x9000, 0x5000) &&
           matches(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_OTA, "otadata", 0xe000, 0x2000) &&
           matches(ESP_PARTITION_TYPE_APP, ESP_PARTITION_SUBTYPE_APP_OTA_0, "app0", 0x10000, 0x300000) &&
           matches(ESP_PARTITION_TYPE_APP, ESP_PARTITION_SUBTYPE_APP_OTA_1, "app1", 0x310000, 0x300000) &&
           matches(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_NVS, "llstate", 0x610000, 0x80000) &&
           matches(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_UNDEFINED, "storage", 0x690000, 0x160000) &&
           esp_ota_get_app_partition_count() == 2;
}
}  // namespace

BootImage boot_image() {
    if (!luna_layout()) return BootImage::Unknown;
    const auto* running = esp_ota_get_running_partition();
    esp_ota_img_states_t state{};
    if (!running || esp_ota_get_state_partition(running, &state) != ESP_OK) return BootImage::Unknown;
    // On a clean install with no factory partition, IDF initializes ota_0 as VALID.
    if (state == ESP_OTA_IMG_VALID) return BootImage::Stable;
    // Marking an image changes the selected slot. Never mark a different slot on fallback.
    if (state == ESP_OTA_IMG_PENDING_VERIFY && running == esp_ota_get_boot_partition()) {
        return BootImage::Trial;
    }
    return BootImage::Unknown;
}

bool finish_startup(BootImage image, bool healthy) {
    if (image != BootImage::Trial) return image == BootImage::Stable && healthy;
    if (healthy && esp_ota_mark_app_valid_cancel_rollback() == ESP_OK) return true;

    // A failed confirmation write may have changed the active otadata entry.
    // If rollback is unavailable or fails, stop rather than rebooting in a loop.
    if (boot_image() == BootImage::Trial) esp_ota_mark_app_invalid_rollback_and_reboot();
    return false;
}
}  // namespace luna
