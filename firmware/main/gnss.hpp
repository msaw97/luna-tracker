#pragma once

#include <stdint.h>
#include <string_view>

namespace luna {

struct Fix {
    int32_t lat_e7;
    int32_t lon_e7;
    uint64_t unix_ms;
};

class GnssPort {
public:
    // Change the local UART speed and flush RX. On failure keep the old speed.
    virtual bool baud(unsigned bps) = 0;
    // Enqueue a complete sentence including CRLF, or nothing. Never wait for TX.
    virtual bool write(std::string_view sentence) = 0;
    virtual ~GnssPort() = default;
};

class Gnss {
public:
    // Use one monotonic millisecond clock. Feed RX before each poll; start at 9600.
    void feed(char c, uint64_t now_ms);
    void poll(GnssPort &port, uint64_t now_ms, unsigned target_ms);
    // Observed cadence and baud, plus RMC-only output at 500/200 ms. No fix required.
    bool verified(uint64_t now_ms, unsigned target_ms) const;
    // Evidence of non-default settings or a configuration attempt. Sticky across
    // discard/reset until 1 Hz at 9600 is measured; passive probing alone is not evidence.
    bool needs_restore() const { return restore_; }
    // After flushing an RX backlog: drop partial data, fix freshness and cadence only.
    void discard();
    // On wake: also restart discovery. Both retain local baud and UTC high-water mark.
    void reset();
    // Leaves out untouched on loss of fix or more than 2500 ms after reception.
    bool latest(uint64_t now_ms, Fix &out) const;

private:
    void finish(uint64_t now_ms);
    void sample(uint64_t now_ms, uint64_t utc_ms);
    unsigned observed(uint64_t now_ms) const;
    void listen(GnssPort &port, uint64_t now_ms, unsigned baud);

    struct Cadence {
        uint64_t last_ms{}, utc_ms{}, steady_since{};
        unsigned gaps[3]{}, utc_gap{}, interval_ms{}, streak{};
        bool started{}, confirmed{};
    } cadence_;
    struct Retry {
        unsigned target_ms{};
        bool changing_baud{};
        unsigned delay_ms = 2000;
        uint64_t at_ms{};
    } retry_;
    unsigned baud_ = 9600, pending_baud_ = 0;
    bool rmc_sent_ = false, mixed_ = false, restore_ = false;
    uint64_t quiet_until_ = 0, probe_at_ = 0, fast_after_ = 0;
    static constexpr unsigned probe_ms = 1500;
    unsigned dwell_ms_ = probe_ms;

    Fix fix_{};
    uint64_t received_ms_ = 0;
    bool active_ = false;
    uint8_t used_ = 0;
    char line_[96]{};
};

} // namespace luna
