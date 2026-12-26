#include "ota.hpp"
#include <esp_ota_ops.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include <vector>

namespace {
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "ota_test.cpp:%d: %s\n", __LINE__, #x); std::exit(1); } } while (false)
std::vector<esp_partition_t> table;
struct Boot {
    unsigned running{2}, selected{2}; // indices of app0 and app1 are 2 and 3
    esp_ota_img_states_t state{ESP_OTA_IMG_VALID};
    bool read_error{}, write_error{}, changed_selection{};
    unsigned confirmations{}, rollbacks{};
} boot;

void read_table(const char* path) {
    std::ifstream input(path);
    uint32_t end = 0x9000;
    for (std::string line; std::getline(input, line);) {
        if (line.empty() || line[0] == '#') continue;
        std::replace(line.begin(), line.end(), ',', ' ');
        std::istringstream fields(line);
        esp_partition_t p;
        CHECK(fields >> p.label >> p.type >> p.subtype >> std::hex >> p.address >> p.size);
        CHECK(p.address == end && p.size > 0);
        end += p.size;
        table.push_back(p);
    }
    CHECK(table.size() == 6 && end == 0x7f0000);
}
}  // namespace

const esp_partition_t* esp_partition_find_first(esp_partition_type_t type, esp_partition_subtype_t subtype,
                                                const char* label) {
    for (const auto& p : table) {
        if (p.type == type && p.subtype == subtype && p.label == label) return &p;
    }
    return nullptr;
}
uint8_t esp_ota_get_app_partition_count() {
    return std::count_if(table.begin(), table.end(), [](const auto& p) { return p.type == "app"; });
}
const esp_partition_t* esp_ota_get_running_partition() { return &table.at(boot.running); }
const esp_partition_t* esp_ota_get_boot_partition() { return &table.at(boot.selected); }
int esp_ota_get_state_partition(const esp_partition_t* p, esp_ota_img_states_t* state) {
    CHECK(p == esp_ota_get_running_partition());
    *state = boot.state;
    return boot.read_error ? -1 : ESP_OK;
}
int esp_ota_mark_app_valid_cancel_rollback() {
    ++boot.confirmations;
    if (boot.changed_selection) boot.selected ^= 1;
    if (boot.write_error) return -1;
    boot.state = ESP_OTA_IMG_VALID;
    return ESP_OK;
}
int esp_ota_mark_app_invalid_rollback_and_reboot() {
    CHECK(boot.selected == boot.running);
    ++boot.rollbacks;
    return -1; // Even if no fallback is available, never proceed or retry in a loop.
}

int main(int argc, char** argv) {
    using namespace luna;
    CHECK(argc == 2);
    read_table(argv[1]);
    for (unsigned slot : {2u, 3u}) {
        boot = {slot, slot};
        CHECK(boot_image() == BootImage::Stable);
        CHECK(finish_startup(boot_image(), true));
        CHECK(!finish_startup(boot_image(), false));
        CHECK(!boot.confirmations && !boot.rollbacks);

        boot.state = ESP_OTA_IMG_PENDING_VERIFY;
        CHECK(boot_image() == BootImage::Trial);
        CHECK(finish_startup(boot_image(), true));
        CHECK(finish_startup(boot_image(), true)); // next boot, including Eco wake
        CHECK(boot.confirmations == 1 && !boot.rollbacks);

        boot = {slot, slot, ESP_OTA_IMG_PENDING_VERIFY};
        CHECK(!finish_startup(boot_image(), false));
        CHECK(!boot.confirmations && boot.rollbacks == 1);
    }
    boot = {2, 2, ESP_OTA_IMG_PENDING_VERIFY};
    boot.write_error = true;
    CHECK(!finish_startup(boot_image(), true));
    CHECK(boot.confirmations == 1 && boot.rollbacks == 1);
    boot.changed_selection = true;
    CHECK(!finish_startup(boot_image(), true));
    CHECK(boot.confirmations == 2 && boot.rollbacks == 1);
    CHECK(boot_image() == BootImage::Unknown);

    boot = {};
    for (auto state : {ESP_OTA_IMG_INVALID, ESP_OTA_IMG_ABORTED, ESP_OTA_IMG_NEW, ESP_OTA_IMG_UNDEFINED}) {
        boot.state = state;
        CHECK(!finish_startup(boot_image(), true));
    }
    boot.state = ESP_OTA_IMG_PENDING_VERIFY;
    boot.read_error = true;
    CHECK(!finish_startup(boot_image(), true));
    boot.read_error = false;
    for (auto& p : table) {
        p.address += 0x1000;
        CHECK(boot_image() == BootImage::Unknown);
        p.address -= 0x1000;
    }
    table[4].readonly = true;
    CHECK(!finish_startup(boot_image(), true));
    CHECK(!boot.confirmations && !boot.rollbacks);
}
