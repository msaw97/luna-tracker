#include "node.hpp"
#include "ota.hpp"
#ifdef LUNA_HAS_OTA
#include "usb_update.hpp"
#include "wireless.hpp"
#include <esp_system.h>
extern "C" const uint8_t luna_owner_pub[65];
#endif
#include <RadioLib.h>
#include <driver/gpio.h>
#include <driver/uart.h>
#include <driver/usb_serial_jtag.h>
#include <esp_sleep.h>
#include <esp_timer.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>
#include <mbedtls/platform_util.h>
#include <nvs_flash.h>
#include <algorithm>
#include <cmath>
#include <cstring>

namespace luna {
namespace {
constexpr gpio_num_t gnss_enable = GPIO_NUM_1;
constexpr gpio_num_t dio1 = GPIO_NUM_39;
constexpr uart_port_t gnss_port = UART_NUM_1;
constexpr const char* fields[] = {"armed", "profile", "reserved", "received", "settings1", "settings2"};

#ifdef LUNA_HAS_OTA
class SerialPort final : public UpdatePort {
public:
    uint64_t now() override { return esp_timer_get_time() / 1000; }
    bool write(std::string_view bytes) override {
        return usb_serial_jtag_write_bytes(bytes.data(), bytes.size(), pdMS_TO_TICKS(500)) ==
               static_cast<int>(bytes.size());
    }
    bool wait_tx_done(uint32_t timeout_ms) override {
        return usb_serial_jtag_wait_tx_done(pdMS_TO_TICKS(timeout_ms)) == ESP_OK;
    }
    int read(void* buffer, size_t capacity, uint32_t timeout_ms) override {
        return usb_serial_jtag_read_bytes(buffer, capacity, pdMS_TO_TICKS(timeout_ms));
    }
};
#endif

class Xiao final : public Board, public GnssPort {
    nvs_handle_t nvs_{};
    EspHal hal_{7, 8, 9}; // SCK, MISO, MOSI
    Module module_{&hal_, 41, dio1, 42, 40}; // NSS, DIO1, reset, busy
    SX1262 radio_{&module_};
    bool listening_{};
    bool tracker_{}, gps_awake_{}, reset_gps_{};
    uint64_t drained_at_{};
#ifdef LUNA_HAS_OTA
    MaintenanceButton button_;
    Role role_{};
    bool button_ready_{};

    bool maintenance() {
        char password[64]{};
        size_t size = sizeof(password);
        const bool configured = nvs_get_str(nvs_, "wifi", password, &size) == ESP_OK && valid_password(password);
        // No concurrent client, LoRa or Eco sleep while this task owns the AP.
        if (configured && (!listening_ || listen(false))) {
            usb("LL1 BOOT"); // invalidate the phone's USB session
            wireless_update(role_, password);
        }
        mbedtls_platform_zeroize(password, sizeof(password));
        return !configured; // If radio shutdown failed, stop instead of silently losing reception.
    }
#endif

    bool read(Field field, uint64_t& value) {
        return nvs_get_u64(nvs_, fields[static_cast<unsigned>(field)], &value) == ESP_OK;
    }

    bool gps_init() {
        uart_config_t cfg{};
        cfg.baud_rate = 9600;
        cfg.data_bits = UART_DATA_8_BITS;
        cfg.parity = UART_PARITY_DISABLE;
        cfg.stop_bits = UART_STOP_BITS_1;
        cfg.flow_ctrl = UART_HW_FLOWCTRL_DISABLE;
        cfg.source_clk = UART_SCLK_DEFAULT;
        gps_awake_ = reset_gps_ = true;
        gpio_deep_sleep_hold_dis();
        return gpio_set_direction(gnss_enable, GPIO_MODE_OUTPUT) == ESP_OK &&
               gpio_set_level(gnss_enable, 1) == ESP_OK && gpio_hold_dis(gnss_enable) == ESP_OK &&
               uart_param_config(gnss_port, &cfg) == ESP_OK &&
               uart_set_pin(gnss_port, 43, 44, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE) == ESP_OK &&
               uart_driver_install(gnss_port, 2048, 0, 0, nullptr, 0) == ESP_OK;
    }

public:
    uint64_t now() override { return esp_timer_get_time() / 1000; }

    MaintenanceButton* maintenance_button() {
#ifdef LUNA_HAS_OTA
        return &button_;
#else
        return nullptr;
#endif
    }

    bool load(State& s) {
        // Never erase or reset counters on an NVS error. A new pair requires a fresh key.
        if (nvs_flash_init_partition("llstate") != ESP_OK ||
            nvs_open_from_partition("llstate", "link1", NVS_READWRITE, &nvs_) != ESP_OK) return false;
        uint8_t role{};
        const auto err = nvs_get_u8(nvs_, "role", &role);
        if (err == ESP_ERR_NVS_NOT_FOUND) return true;
        if (err != ESP_OK) return false;
        s.role = static_cast<Role>(role);
        size_t len = s.master.size();
        uint64_t armed{}, profile{};
        if ((s.role != Role::Tracker && s.role != Role::Receiver) ||
            nvs_get_blob(nvs_, "master", s.master.data(), &len) != ESP_OK || len != s.master.size() ||
            !read(Field::Armed, armed) || armed > 1 || !read(Field::Profile, profile) || profile > 3 || !profile ||
            !read(Field::Reserved, s.reserved) || !read(Field::Received, s.received)) return false;
        s.armed = armed;
        // Leave the original 1..3 profile key readable by an older A/B slot.
        uint64_t saved{};
        const auto result = nvs_get_u64(nvs_, "settings1", &saved);
        if (result == ESP_ERR_NVS_NOT_FOUND) saved = profile;
        else if (result != ESP_OK || saved > 0xffff) return false;
        if (!load_settings(s, saved, false)) return false;
        const auto ext = nvs_get_u64(nvs_, "settings2", &saved);
        return ext == ESP_ERR_NVS_NOT_FOUND || (ext == ESP_OK && load_settings(s, saved, true));
    }

    bool persist(Field field, uint64_t value) override {
        uint64_t actual{};
        if (field == Field::Extension && !value) {
            return nvs_erase_key(nvs_, "settings2") == ESP_OK && nvs_commit(nvs_) == ESP_OK &&
                   nvs_get_u64(nvs_, "settings2", &actual) == ESP_ERR_NVS_NOT_FOUND;
        }
        return nvs_set_u64(nvs_, fields[static_cast<unsigned>(field)], value) == ESP_OK &&
               nvs_commit(nvs_) == ESP_OK && read(field, actual) && actual == value;
    }

    bool stage(Role role, const Key& key) override {
        uint8_t present{};
        if (nvs_get_u8(nvs_, "role", &present) != ESP_ERR_NVS_NOT_FOUND ||
            !persist(Field::Armed, 0) || !persist(Field::Profile, static_cast<uint8_t>(Profile::Walk)) ||
            !persist(Field::Reserved, 0) || !persist(Field::Received, 0) ||
            nvs_set_blob(nvs_, "master", key.data(), key.size()) != ESP_OK || nvs_commit(nvs_) != ESP_OK ||
            nvs_set_u8(nvs_, "role", static_cast<uint8_t>(role)) != ESP_OK || nvs_commit(nvs_) != ESP_OK) return false;
        State stored;
        const bool ok = load(stored) && stored.role == role && stored.master == key && !stored.armed;
        mbedtls_platform_zeroize(stored.master.data(), stored.master.size());
        return ok;
    }

    bool save_wifi_password(std::string_view password) override {
#ifdef LUNA_HAS_OTA
        if (!button_ready_ || !valid_password(password)) return false;
        char text[64]{};
        password.copy(text, password.size());
        bool ok = nvs_set_str(nvs_, "wifi", text) == ESP_OK && nvs_commit(nvs_) == ESP_OK;
        mbedtls_platform_zeroize(text, sizeof(text));
        size_t size = sizeof(text);
        ok = ok && nvs_get_str(nvs_, "wifi", text, &size) == ESP_OK && password == text;
        mbedtls_platform_zeroize(text, sizeof(text));
        return ok;
#else
        return false;
#endif
    }

    bool gps_power(bool awake) override {
        if (!tracker_ || gpio_set_level(gnss_enable, awake) != ESP_OK) return false;
        gps_awake_ = awake;
        reset_gps_ = true;
        return true;
    }

    bool baud(unsigned rate) override {
        if (uart_wait_tx_done(gnss_port, 0) != ESP_OK || uart_set_baudrate(gnss_port, rate) != ESP_OK) return false;
        reset_gps_ = uart_flush_input(gnss_port) != ESP_OK;
        return true;
    }

    bool write(std::string_view sentence) override {
        // No software TX buffer. Only this task writes; require an idle FIFO big enough for a whole command.
        return sentence.size() <= UART_HW_FIFO_LEN(gnss_port) && uart_wait_tx_done(gnss_port, 0) == ESP_OK &&
               uart_tx_chars(gnss_port, sentence.data(), sentence.size()) == static_cast<int>(sentence.size());
    }

    void poll_gps(Gnss& gps, unsigned target_ms) {
        const auto stamp = now();
        size_t pending{};
        if (reset_gps_ || stamp - drained_at_ >= target_ms ||
            uart_get_buffered_data_len(gnss_port, &pending) != ESP_OK || pending > 256) {
            // A long TX/flash stall may queue several fixes. Drop the backlog;
            // never turn a batch into a stream of apparently new measurements.
            if (reset_gps_) gps.reset();
            else gps.discard();
            reset_gps_ = uart_flush_input(gnss_port) != ESP_OK;
        } else if (pending) {
            char data[256];
            const int count = uart_read_bytes(gnss_port, data, pending, 0);
            if (count != static_cast<int>(pending)) {
                // A short drain can omit the newest RMC. Invalidate before this tick's report.
                gps.discard();
                reset_gps_ = true;
            } else {
                // The oldest possible receipt is the preceding drain, not the end of a blocking TX.
                for (int i = 0; i < count; ++i) gps.feed(data[i], drained_at_);
            }
        }
        drained_at_ = stamp;
        if (!reset_gps_) gps.poll(*this, stamp, target_ms);
    }

    bool tune(unsigned sf) override {
        if (sf < 5 || sf > 10 || radio_.standby() != RADIOLIB_ERR_NONE ||
            radio_.setSpreadingFactor(sf) != RADIOLIB_ERR_NONE) return false;
        listening_ = false;
        const auto airtime = radio_.getTimeOnAir(Frame{}.size());
        const auto spec = timings(sf);
        return airtime >= spec.airtime_us - 1000 && airtime <= spec.max_ms * 1000;
    }

    bool start(Role role, unsigned sf) override {
#ifdef LUNA_HAS_OTA
        role_ = role;
        button_ready_ = gpio_set_direction(GPIO_NUM_0, GPIO_MODE_INPUT) == ESP_OK &&
                        gpio_set_pull_mode(GPIO_NUM_0, GPIO_PULLUP_ONLY) == ESP_OK;
        if (!button_ready_) return false;
#endif
        tracker_ = role == Role::Tracker;
        if (tracker_ && !gps_init()) return false;
        // RadioLib 8 uses integer Hz (not MHz/kHz as in earlier releases).
        ConfigLoRa_t cfg{};
        cfg.frequency = 869525000;
        cfg.bandwidth = 250000;
        cfg.spreadingFactor = sf;
        cfg.codingRate = 5;
        cfg.syncWord = RADIOLIB_LORA_SYNC_WORD_PRIVATE;
        cfg.power = 5;
        cfg.preambleLength = 16;
        radio_.tcxoVoltage = Voltage1V8;
        if (radio_.begin(cfg) != RADIOLIB_ERR_NONE || radio_.setDio2AsRfSwitch(true) != RADIOLIB_ERR_NONE ||
            radio_.setCRC(2) != RADIOLIB_ERR_NONE) return false;
        radio_.setRfSwitchPins(38, RADIOLIB_NC);
        return tune(sf);
    }

    bool boost_rx() override {
        // RadioLib 8.0.0's writeRegister returns success even without readback.
        return !tracker_ && radio_.setRxBoostedGainMode(true, true) == RADIOLIB_ERR_NONE &&
               module_.SPIreadRegister(RADIOLIB_SX126X_REG_RX_GAIN) == RADIOLIB_SX126X_RX_GAIN_BOOSTED;
    }

    bool listen(bool enabled) override {
        listening_ = enabled;
        return (enabled ? radio_.startReceive() : radio_.sleep()) == RADIOLIB_ERR_NONE;
    }

    bool transmit(const Frame& frame) override {
        listening_ = false;
        return radio_.transmit(frame.data(), frame.size()) == RADIOLIB_ERR_NONE;
    }

    static bool write_line(std::string_view line, TickType_t wait) {
        char bytes[129];
        if (line.size() + 1 > sizeof(bytes)) return false;
        std::memcpy(bytes, line.data(), line.size());
        bytes[line.size()] = '\n';
        // ESP-IDF 5.5.2 enqueues the entire buffer or returns zero.
        const auto written = usb_serial_jtag_write_bytes(bytes, line.size() + 1, wait);
        mbedtls_platform_zeroize(bytes, sizeof(bytes));
        return written == static_cast<int>(line.size() + 1);
    }

    void usb(std::string_view line) override { write_line(line, pdMS_TO_TICKS(10)); }

    bool try_report(std::string_view line) override {
        // Do not fill the driver's FIFO with old reports while the host is busy.
        return usb_serial_jtag_wait_tx_done(0) == ESP_OK && write_line(line, 0);
    }

    bool poll(Node& node, Gnss& gps) {
        char buf[128];
        int n = usb_serial_jtag_read_bytes(buf, sizeof(buf), 0);
        for (int i = 0; i < n; ++i) node.input(buf[i]);
        mbedtls_platform_zeroize(buf, sizeof(buf));
        if (node.fault()) return false;
#ifdef LUNA_HAS_OTA
        if (button_ready_) {
            if (!usb_serial_jtag_is_connected()) button_.cancel_usb();
            const auto activation = button_.sample(gpio_get_level(GPIO_NUM_0) == 0, now());
            if (activation == Activation::Wifi && !maintenance()) return false;
            if (activation == Activation::Usb) {
                if (listening_ && !listen(false)) return false;
                SerialPort port;
                usb_update(port, button_.nonce(), role_, LUNA_BUILD, luna_owner_pub);
                // Restart even on status loss: a slot may already be selected,
                // and unread upload bytes must never reach Node.
                esp_restart();
            }
        }
#endif
        if (tracker_ && gps_awake_) poll_gps(gps, node.gps_target_ms());
        if (listening_ && gpio_get_level(dio1)) {
            Frame frame{};
            if (radio_.getPacketLength() == frame.size() &&
                radio_.readData(frame.data(), frame.size()) == RADIOLIB_ERR_NONE) {
                node.receive(frame, std::lround(radio_.getRSSI()), std::lround(radio_.getSNR() * 10));
            }
            if (listening_ && !listen(true)) return false;
        }
        node.tick(gps);
#ifdef LUNA_HAS_OTA
        if (button_.held()) return !node.fault();
#endif
        const auto sleep_ms = node.eco_sleep_ms();
        if (sleep_ms && !usb_serial_jtag_is_connected()) {
            if (gpio_set_level(gnss_enable, 0) != ESP_OK || gpio_hold_en(gnss_enable) != ESP_OK ||
                esp_sleep_enable_timer_wakeup(sleep_ms * 1000) != ESP_OK) return false;
            gpio_deep_sleep_hold_en();
            esp_deep_sleep_start();
        }
        return !node.fault();
    }
};
}  // namespace
}  // namespace luna

extern "C" void app_main() {
    using namespace luna;
    const auto image = boot_image();
    usb_serial_jtag_driver_config_t usb = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
#ifdef LUNA_HAS_OTA
    usb.rx_buffer_size = 4096; // more than twice the largest granted DATA frame (< 1.5 KiB)
#endif
    const bool usb_ready = usb_serial_jtag_driver_install(&usb) == ESP_OK;
    static Xiao board;
    static State state;
    static Gnss gps;
    if (usb_ready) board.usb("LL1 BOOT");
    const bool loaded = usb_ready && image != BootImage::Unknown && board.load(state);
    Node node(board, state, board.maintenance_button()); // Snapshot the reservation only after loading NVS.
    const bool waking = esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_TIMER;
    // Run role-specific initialization, but don't process commands, transmit, or
    // enter Eco sleep until the bootloader knows this image is healthy.
    if (finish_startup(image, loaded && node.begin(waking ? 20000 : 0))) {
        while (board.poll(node, gps)) vTaskDelay(pdMS_TO_TICKS(2));
    }
    if (usb_ready) board.usb("LL1 ERROR"); // no automatic NVS erase or retry
}
