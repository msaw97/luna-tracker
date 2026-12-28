#pragma once

#include "diagnostics.hpp"
#include "link.hpp"
#include "maintenance.hpp"
#include "power.hpp"

namespace luna {
struct State {
    Role role{Role::New};
    Key master{};
    bool armed{};
    Profile profile{Profile::Walk};
    uint64_t reserved{}, received{};
    Profile candidate{}; // Receiver only: durable second listening SF during an SF change.
    bool restore{}; // T: a physical rate change may have outlived its request.
};
enum class Field { Armed, Profile, Reserved, Received, Settings, Extension, Restore };
enum class TxResult { Skipped, Failed, Done };

// Validate *both* records. An active settings2 overrides but never replaces settings1.
inline bool load_settings(State& s, uint64_t value, bool extension) {
    const auto current = static_cast<Profile>(value & 0xff);
    const auto candidate = static_cast<Profile>((value >> 8) & 0xff);
    if (value > 0xffff || !period_ms(current) || extension != (fast(current) || fast(candidate)) ||
        (candidate != Profile::None && (s.role != Role::Receiver || !period_ms(candidate) ||
         settings(candidate).sf == settings(current).sf))) return false;
    s.profile = current;
    s.candidate = candidate;
    return true;
}

// One owner, one clock. Successful writes mean committed AND read back.
struct Board {
    Diagnostics stats{};
    virtual uint64_t now() = 0;
    virtual uint64_t rtc_ms() = 0; // across timer sleep only
    virtual bool stage(Role role, const Key& key) = 0;
    virtual bool save_wifi_password(std::string_view password) = 0;
    virtual bool persist(Field field, uint64_t value) = 0;
    virtual bool start(Role role, unsigned sf) = 0; // leave in standby
    virtual bool tune(unsigned sf) = 0; // leave in standby
    virtual bool boost_rx() = 0; // set and verify while in standby
    virtual bool gps_power(bool awake) = 0;
    virtual TxResult transmit(const Frame&, uint64_t deadline) = 0;
    virtual bool listen(bool enabled) = 0;
    virtual bool usb(std::string_view lines) = 0; // nonblocking, complete batch or nothing; append final LF
    virtual bool try_report(std::string_view line) = 0; // nonblocking, complete line or nothing
};

class Node {
public:
    Node(Board& board, State& state, MaintenanceButton* maintenance = nullptr)
        : board_(board), state_(state), maintenance_(maintenance), sent_(state.reserved) {}
    bool begin(const SleepPlan* resume = nullptr);
    void input(char byte);
    void tick(const Gnss& gps);
    void receive(const Frame& frame, int rssi, int snr10, uint64_t rx_done_ms = UINT64_MAX);
    bool fault() const { return fault_; }
    uint64_t deep_sleep_ms(SleepPlan& plan) const;
    unsigned idle_ms() const;
    unsigned gps_target_ms() const;

private:
    Board& board_;
    State& state_;
    MaintenanceButton* maintenance_; // Only supplied by builds with the owner public key.
    Key radio_key_{};
    bool fault_{};
    uint64_t sent_, allowed_at_{}, next_report_{}, last_fix_{};
    uint64_t window_end_{}, next_sample_{}, scan_at_{}, recovery_at_{};
    bool recovering_{}, awaiting_fix_{};
    unsigned sf_{};
    bool gps_awake_{true}, peer_cfg2_{}, restoring_{};
    Acquisition acquisition_{};
    uint64_t cold_until_{}, woke_at_{}, first_fix_at_{};
    bool measuring_{};
    unsigned continuous_fixes_{};
    Message response_{};
    struct Verification {
        Profile desired{};
        uint64_t command{}, expires{};
        bool previously_pending{};
    } verifying_;
    struct Request {
        Kind kind{};
        Profile desired{};
        unsigned tries{};
        uint64_t due{}, window{}, report{}, sent{}, expires{};
    } request_;
    struct LiveLine {
        char text[127]{};
        uint64_t expires{};
    };
    struct Telemetry {
        LiveLine position, status;
        uint64_t fix_ms{};
    } telemetry_;
    LiveLine result_{}; // single terminal reply, ahead of any pending telemetry
    char line_[127]{}, setup_[17]{}, session_[17]{};
    size_t used_{};

    bool command(std::string_view line);
    bool output(const char* fmt, ...) __attribute__((format(printf, 2, 3)));
    bool stats(std::string_view nonce, std::string_view metric);
    void finish_request(const char* verb, const char* token = nullptr);
    void flush_result();
    void flush_report();
    bool reserve();
    bool send(Message& msg, uint64_t deadline = UINT64_MAX);
    bool save(Profile current, Profile candidate = Profile::None);
    bool start_receiver();
    bool retune(unsigned sf);
    void receiver_tick(uint64_t now);
    void tracker_tick(const Gnss& gps, uint64_t now);
    void sample_done(uint64_t now, bool fresh);
    bool mark_restore(bool pending);
    void report(const Gnss& gps, bool sample);
    void handle_command(const Message& m);
    void apply(Profile desired, uint64_t command);
    void handle_report(const Message& m, int rssi, int snr10, uint64_t received_at);
    void fail_request();
};
}  // namespace luna
