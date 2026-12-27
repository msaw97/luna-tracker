#include "wireless.hpp"
#include "maintenance.hpp"
#include "transfer.hpp"
#include <esp_event.h>
#include <esp_netif.h>
#include <esp_system.h>
#include <esp_timer.h>
#include <esp_wifi.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>
#include <lwip/sockets.h>
#include <mbedtls/platform_util.h>
#include <nvs_flash.h>
#include <cstdio>
#include <cstring>

extern "C" const uint8_t luna_owner_pub[65];

namespace luna {
namespace {
constexpr int64_t window_us = 180'000'000;

bool start_ap(Role role, const char* password) {
    if (!valid_password(password) || nvs_flash_init() != ESP_OK || esp_netif_init() != ESP_OK ||
        esp_event_loop_create_default() != ESP_OK) return false;
    auto* ap = esp_netif_create_default_wifi_ap();
    if (!ap) return false;
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    init.nvs_enable = 0;
    if (esp_wifi_init(&init) != ESP_OK || esp_wifi_set_storage(WIFI_STORAGE_RAM) != ESP_OK ||
        esp_wifi_set_mode(WIFI_MODE_AP) != ESP_OK) return false;
    wifi_config_t config{};
    std::snprintf(reinterpret_cast<char*>(config.ap.ssid), sizeof(config.ap.ssid), "Luna-Link-%c", static_cast<char>(role));
    std::memcpy(config.ap.password, password, std::strlen(password));
    config.ap.channel = 6;
    config.ap.max_connection = 1;
    config.ap.authmode = WIFI_AUTH_WPA2_PSK;
    config.ap.pairwise_cipher = WIFI_CIPHER_TYPE_CCMP;
    const bool ok = esp_wifi_set_config(WIFI_IF_AP, &config) == ESP_OK;
    mbedtls_platform_zeroize(&config, sizeof(config));
    if (!ok || esp_wifi_start() != ESP_OK) return false;
    // The AP starts asynchronously. Wait for its interface before binding the fixed address.
    const auto deadline = esp_timer_get_time() + 5'000'000;
    while (!esp_netif_is_netif_up(ap)) {
        if (esp_timer_get_time() >= deadline) return false;
        vTaskDelay(pdMS_TO_TICKS(20));
    }
    return true;
}

class Client final : public UpdateStream {
    const int fd_;
    const int64_t deadline_;
public:
    Client(int fd, int64_t deadline) : fd_(fd), deadline_(deadline) {}
    bool read(void* buffer, size_t remaining) override {
        auto* p = static_cast<uint8_t*>(buffer);
        while (remaining && esp_timer_get_time() < deadline_) {
            const int count = recv(fd_, p, remaining, 0);
            if (count <= 0) return false;
            remaining -= count;
            p += count;
        }
        return remaining == 0 && esp_timer_get_time() < deadline_;
    }
    UpdateResult serve(Role role) {
        const timeval timeout{5, 0};
        if (setsockopt(fd_, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
            setsockopt(fd_, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout))) return UpdateResult::Probe;
        char banner[40];
        const int n = std::snprintf(banner, sizeof(banner), "LL1 OTA %c %u\n", static_cast<char>(role),
                                    static_cast<unsigned>(LUNA_BUILD));
        if (send(fd_, banner, n, 0) != n) return UpdateResult::Probe;
        const auto result = receive_update(*this, role, LUNA_BUILD, luna_owner_pub);
        if (result != UpdateResult::Probe) {
            const char* status = result == UpdateResult::Selected ? "LL1 REBOOT\n" : "LL1 ERROR\n";
            send(fd_, status, std::strlen(status), 0);
        }
        return result;
    }
};

void listen_for_update(int server, Role role) {
    sockaddr_in ap{};
    ap.sin_family = AF_INET;
    ap.sin_port = htons(41261);
    ap.sin_addr.s_addr = inet_addr("192.168.4.1");
    if (bind(server, reinterpret_cast<sockaddr*>(&ap), sizeof(ap)) || listen(server, 1)) return;
    const auto deadline = esp_timer_get_time() + window_us;
    while (esp_timer_get_time() < deadline) {
        fd_set read_set;
        FD_ZERO(&read_set);
        FD_SET(server, &read_set);
        timeval timeout{1, 0};
        const int ready = select(server + 1, &read_set, nullptr, nullptr, &timeout);
        if (ready < 0) return;
        if (!ready) continue;
        const int fd = accept(server, nullptr, nullptr);
        if (fd < 0) return;
        const auto result = Client(fd, deadline).serve(role);
        close(fd);
        if (result != UpdateResult::Probe) {
            vTaskDelay(pdMS_TO_TICKS(500)); // allow the final status to reach the phone
            return; // at most one upload attempt per physical activation
        }
    }
}
}  // namespace

[[noreturn]] void wireless_update(Role role, const char* password) {
    if (start_ap(role, password)) {
        const int server = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (server >= 0) {
            listen_for_update(server, role);
            close(server);
        }
        esp_wifi_stop();
    }
    esp_restart();
}
}  // namespace luna
