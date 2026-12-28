#pragma once

#include "settings.hpp"
#include <algorithm>

namespace luna {
// Durations only. Sleep hints are disposable; never restore counters, keys,
// an in-flight exchange, settings or a position from RTC memory.
struct Acquisition {
    static constexpr unsigned initial = 20000, cold = 45000, limit = 60000;
    static constexpr unsigned margin = 2000, minimum = 5000, min_standby = 5000;
    std::array<unsigned, 4> leads{initial, initial, initial, initial};

    unsigned lead_ms() const { return *std::max_element(leads.begin(), leads.end()); }
    bool valid() const {
        return std::all_of(leads.begin(), leads.end(), [](auto ms) { return ms >= minimum && ms <= limit; });
    }
    void success(uint64_t elapsed) {
        // Increase immediately, shrink only after four good wake cycles.
        std::rotate(leads.begin(), leads.begin() + 1, leads.end());
        leads.back() = std::clamp<unsigned>(std::min<uint64_t>(elapsed, limit) + margin, minimum, limit);
    }
    void miss() { leads.fill(std::clamp(2 * lead_ms(), cold, limit)); }
};

struct SleepPlan {
    static constexpr unsigned boot_guard = 2000, min_sleep = 30000;
    Profile profile{};
    Acquisition acquisition{};
    uint64_t report_rtc_ms{};

    static bool eligible(Profile p) {
        const auto s = settings(p);
        return s.radio_ms == s.gps_ms && s.gps_ms >= 60000;
    }
    uint64_t remaining(Profile p, uint64_t rtc_ms) const {
        if (p != profile || !eligible(p) || !acquisition.valid() || report_rtc_ms <= rtc_ms) return 0;
        const auto delay = report_rtc_ms - rtc_ms;
        return delay <= acquisition.lead_ms() + boot_guard + 3000 ? delay : 0;
    }
};
}  // namespace luna
