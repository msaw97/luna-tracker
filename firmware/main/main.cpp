#include "node.hpp"
#include "ota.hpp"
#ifdef LUNA_HAS_OTA
#include "usb_update.hpp"
#include "wireless.hpp"
#include <esp_system.h>
extern "C" const uint8_t luna_owner_pub[65];
#endif
#include <RadioLib.h>
#include "events.hpp"
#include "radio_rx.hpp"
#include <esp_pm.h>
#include <sys/time.h>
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
constexpr const char* fields[] = {"armed", "profile", "reserved", "received", "settings1", "settings2", "restore1"};
RTC_DATA_ATTR constinit SleepPlan resume_plan{};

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
    bool tracker_{}, gps_awake_{}, reset_gps_{}, radio_ready_{}, radio_asleep_{};
    uint64_t drained_at_{}, usb_until_{};
    Events events_;
    Gnss gps_;
    unsigned target_ms_{1000};
    esp_pm_lock_handle_t stay_awake_{};
    bool button_ready_{};
#ifdef LUNA_HAS_OTA
    MaintenanceButton button_;
    Role role_{};

    bool maintenance() {
        char password[64]{};
        size_t size = sizeof(password);
        const bool configured = nvs_get_str(nvs_, "wifi", password, &size) == ESP_OK && valid_password(password);
        // No concurrent client, LoRa or Eco sleep while this task owns the AP.
        if (configured && quiesce()) {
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
        cfg.source_clk = UART_SCLK_XTAL; // independent of CPU/APB frequency changes
        gps_awake_ = reset_gps_ = true;
        gpio_deep_sleep_hold_dis();
        return gpio_set_direction(gnss_enable, GPIO_MODE_OUTPUT) == ESP_OK &&
               gpio_set_level(gnss_enable, 1) == ESP_OK && gpio_hold_dis(gnss_enable) == ESP_OK &&
               uart_param_config(gnss_port, &cfg) == ESP_OK &&
               uart_set_pin(gnss_port, 43, 44, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE) == ESP_OK &&
               uart_driver_install(gnss_port, 2048, 0, Events::uart_depth, &events_.uart, 0) == ESP_OK &&
               uart_disable_rx_intr(gnss_port) == ESP_OK && events_.attach_uart() &&
               uart_enable_rx_intr(gnss_port) == ESP_OK;
    }

    bool power_init() {
        // Never allow automatic Light Sleep inside a UART, USB, flash or RF operation.
        const esp_pm_config_t cfg{CONFIG_ESP_DEFAULT_CPU_FREQ_MHZ, 80, true};
        usb_until_ = now() + 1000;
        return esp_pm_lock_create(ESP_PM_NO_LIGHT_SLEEP, 0, "tracker", &stay_awake_) == ESP_OK &&
               esp_pm_lock_acquire(stay_awake_) == ESP_OK && esp_pm_configure(&cfg) == ESP_OK;
    }

    void wait_events(unsigned ms) {
        if (!events_.wait(ms)) {
            ++stats.discards;
            reset_gps_ = true;
        }
    }

    bool idle(Node& node) {
        const auto start = now();
        if (usb_serial_jtag_is_connected()) usb_until_ = start + 1000;
        bool guarded = start < usb_until_;
#ifdef LUNA_HAS_OTA
        guarded |= button_.held() || gpio_get_level(GPIO_NUM_0) == 0;
#endif
        const bool quiet = !guarded && !gps_awake_ && radio_asleep_;
        SleepPlan plan;
        const auto sleep_ms = quiet ? node.deep_sleep_ms(plan) : 0;
        if (sleep_ms) {
            resume_plan = plan;
            if (gpio_set_level(gnss_enable, 0) != ESP_OK || gpio_hold_en(gnss_enable) != ESP_OK ||
                esp_sleep_enable_timer_wakeup(sleep_ms * 1000) != ESP_OK) return false;
            gpio_deep_sleep_hold_en();
            esp_deep_sleep_start();
        }
        const unsigned ms = guarded ? std::min(2u, node.idle_ms()) : node.idle_ms();
        const bool light = quiet && ms >= 20;
        if (light && esp_pm_lock_release(stay_awake_) != ESP_OK) return false;
        wait_events(ms);
        return !light || esp_pm_lock_acquire(stay_awake_) == ESP_OK;
    }

public:
    uint64_t now() override { return esp_timer_get_time() / 1000; }
    uint64_t rtc_ms() override {
        // RTC-backed across deep sleep. Only used for a bounded restart delay;
        // never used to timestamp a fix or relax the per-boot RF holdoff.
        timeval tv{};
        gettimeofday(&tv, nullptr);
        return uint64_t(tv.tv_sec) * 1000 + tv.tv_usec / 1000;
    }

    bool quiesce() {
        const bool gps_off = !gps_awake_ || gps_power(false);
        return (!radio_ready_ || radio_asleep_ || listen(false)) && gps_off;
    }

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
        const auto restore = nvs_get_u64(nvs_, "restore1", &saved);
        if (restore == ESP_OK && saved <= 1) s.restore = saved;
        else if (restore != ESP_ERR_NVS_NOT_FOUND) return false;
        const auto ext = nvs_get_u64(nvs_, "settings2", &saved);
        return ext == ESP_ERR_NVS_NOT_FOUND || (ext == ESP_OK && load_settings(s, saved, true));
    }

    bool persist(Field field, uint64_t value) override {
        const auto start = now();
        const bool ok = store(field, value);
        stats.save.record(now() - start);
        if (!ok) ++stats.save_errors;
        return ok;
    }

    bool store(Field field, uint64_t value) {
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

    void poll_gps(Gnss& gps, unsigned target_ms, bool drain_only = false) {
        const auto stamp = now();
        size_t pending{};
        if (reset_gps_ || stamp - drained_at_ >= target_ms ||
            uart_get_buffered_data_len(gnss_port, &pending) != ESP_OK || pending > 256) {
            // A long TX/flash stall may queue several fixes. Drop the backlog;
            // never turn a batch into a stream of apparently new measurements.
            if (reset_gps_) gps.reset();
            else {
                ++stats.discards;
                gps.discard();
            }
            reset_gps_ = uart_flush_input(gnss_port) != ESP_OK;
        } else if (pending) {
            char data[256];
            const int count = uart_read_bytes(gnss_port, data, pending, 0);
            if (count != static_cast<int>(pending)) {
                // A short drain can omit the newest RMC. Invalidate before this tick's report.
                ++stats.discards;
                gps.discard();
                reset_gps_ = true;
            } else {
                // The oldest possible receipt is the preceding drain, not the end of a blocking TX.
                for (int i = 0; i < count; ++i) gps.feed(data[i], drained_at_);
            }
        }
        drained_at_ = stamp;
        // Node may have changed the target on this tick (including timeout).
        // During TX only drain; wait for its current target before writing PCAS.
        if (!reset_gps_ && !drain_only) gps.poll(*this, stamp, target_ms);
    }

    bool tune(unsigned sf) override {
        radio_asleep_ = false;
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
        if (!events_.init() || (tracker_ && (!power_init() || !gps_init()))) return false;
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
        radio_ready_ = true;
        if (tracker_) {
            // ESP-IDF may otherwise float all pads during automatic Light Sleep.
            // Preserve WAKEUP, UART TX, RXEN, NSS, RESET and the BOOT pull-up.
            for (const auto pin : {gnss_enable, GPIO_NUM_43, GPIO_NUM_38, GPIO_NUM_41, GPIO_NUM_42, GPIO_NUM_0}) {
                if (gpio_sleep_sel_dis(pin) != ESP_OK) return false;
            }
        }
        return tune(sf) && events_.start(dio1, button_ready_);
    }

    bool boost_rx() override {
        // RadioLib 8.0.0's writeRegister returns success even without readback.
        return !tracker_ && radio_.setRxBoostedGainMode(true, true) == RADIOLIB_ERR_NONE &&
               module_.SPIreadRegister(RADIOLIB_SX126X_REG_RX_GAIN) == RADIOLIB_SX126X_RX_GAIN_BOOSTED;
    }

    bool listen(bool enabled) override {
        if (enabled) events_.take_edge_ms();
        const bool ok = (enabled ? radio_.startReceive() : radio_.sleep()) == RADIOLIB_ERR_NONE;
        listening_ = enabled && ok;
        radio_asleep_ = !enabled && ok;
        return ok;
    }

    TxResult transmit(const Frame& frame, uint64_t deadline) override {
        radio_asleep_ = listening_ = false;
        RadioModeConfig_t cfg{.transmit = {.data = frame.data(), .len = frame.size(), .addr = 0}};
        if (radio_.standby() != RADIOLIB_ERR_NONE ||
            radio_.stageMode(RADIOLIB_RADIO_MODE_TX, &cfg) != RADIOLIB_ERR_NONE) return TxResult::Failed;
        // Charge staging against the reply slot. Leave margin for the launch SPI command.
        const auto timeout = 5 + radio_.getTimeOnAir(frame.size()) * 5 / 1000;
        if (now() + 2 >= deadline) return TxResult::Skipped;
        if (radio_.launchMode() != RADIOLIB_ERR_NONE) return TxResult::Failed;
        // Keep ownership of the exchange, but service UART while the SX1262 is on air.
        const auto end = now() + timeout;
        while (!gpio_get_level(dio1)) {
            const auto stamp = now();
            if (stamp >= end) break;
            wait_events(std::min<uint64_t>(end - stamp, gps_awake_ ? 10 : timeout));
            if (gps_awake_ && !gpio_get_level(dio1)) poll_gps(gps_, target_ms_, true);
        }
        const bool done = gpio_get_level(dio1) && (radio_.getIrqFlags() & RADIOLIB_SX126X_IRQ_TX_DONE);
        return radio_.finishTransmit() == RADIOLIB_ERR_NONE && done ? TxResult::Done : TxResult::Failed;
    }

    static bool write_line(std::string_view line) {
        char bytes[129];
        if (line.size() + 1 > sizeof(bytes)) return false;
        std::memcpy(bytes, line.data(), line.size());
        bytes[line.size()] = '\n';
        // ESP-IDF 5.5.2 enqueues the entire buffer or returns zero.
        const auto written = usb_serial_jtag_write_bytes(bytes, line.size() + 1, 0);
        mbedtls_platform_zeroize(bytes, sizeof(bytes));
        return written == static_cast<int>(line.size() + 1);
    }

    bool usb(std::string_view line) override { return write_line(line); }

    bool try_report(std::string_view line) override {
        // Do not fill the driver's FIFO with old reports while the host is busy.
        return usb_serial_jtag_wait_tx_done(0) == ESP_OK && write_line(line);
    }

    bool poll(Node& node) {
        // Bound parser work per RF pass, including bursts of malformed lines.
        char buf[64];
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
                if (!quiesce()) return false;
                SerialPort port;
                usb_update(port, button_.nonce(), role_, LUNA_BUILD, luna_owner_pub);
                // Restart even on status loss: a slot may already be selected,
                // and unread upload bytes must never reach Node.
                esp_restart();
            }
        }
#endif
        target_ms_ = node.gps_target_ms();
        if (tracker_ && gps_awake_) poll_gps(gps_, target_ms_);
        auto rx_stamp = [this] {
            // A task can see DIO1 high just before the GPIO ISR runs.
            if (const auto stamp = events_.take_edge_ms()) return stamp;
            wait_events(1);
            return events_.take_edge_ms();
        };
        if (!drain_radio(node, *this, radio_, [this] { return listening_ && gpio_get_level(dio1); }, rx_stamp)) return false;
        node.tick(gps_);
        if (node.fault()) return false;
        if (tracker_) return idle(node);
        if (radio_ready_) wait_events(2); // USB-powered Receiver retains fast USB service
        else vTaskDelay(pdMS_TO_TICKS(2));
        return true;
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
    if (usb_ready) board.usb("LL1 BOOT");
    const bool loaded = usb_ready && image != BootImage::Unknown && board.load(state);
    Node node(board, state, board.maintenance_button()); // Snapshot the reservation only after loading NVS.
    const bool waking = esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_TIMER;
    // Run role-specific initialization, but don't process commands, transmit, or
    // enter Eco sleep until the bootloader knows this image is healthy.
    if (finish_startup(image, loaded && node.begin(waking ? &resume_plan : nullptr))) {
        while (board.poll(node)) {}
    }
    board.quiesce();
    if (usb_ready) board.usb("LL1 ERROR"); // no automatic NVS erase or retry
}
