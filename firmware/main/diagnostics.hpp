#pragma once

#include <algorithm>
#include <cstdint>

namespace luna {
// Single-owner, since boot. No individual events, identifiers or positions.
struct Duration {
    uint32_t count{}, peak_ms{};
    uint64_t total_ms{};

    void record(uint64_t ms) {
        if (count == UINT32_MAX) return;
        ++count;
        const auto value = static_cast<uint32_t>(std::min<uint64_t>(ms, UINT32_MAX));
        total_ms += value;
        peak_ms = std::max(peak_ms, value);
    }
};

struct Diagnostics {
    Duration fix, tx, save, recovery;
    uint32_t discards{}, tx_errors{}, save_errors{}, missed_slots{};
    uint32_t applied{}, failed{}, refused_usb{}, expired_usb{};
};
}  // namespace luna
