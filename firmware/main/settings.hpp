#pragma once

#include <array>
#include <cstdint>

namespace luna {
// This byte is shared by the authenticated body and the settings record.
// Keep the three original wire values. The remaining indexes are append-only.
enum class Profile : uint8_t { None, Active, Walk, Eco };
struct Settings {
    unsigned gps_ms{}, seconds{}, sf{};
    constexpr bool operator==(const Settings&) const = default;
};
inline constexpr std::array gps_periods{1000u, 5000u, 10000u, 30000u, 60000u, 300000u};
inline constexpr std::array radio_periods{1u, 2u, 3u, 5u, 10u, 15u, 30u, 60u, 120u, 300u};
inline constexpr unsigned custom_base = 4;
static_assert(custom_base + gps_periods.size() * radio_periods.size() * 4 <= 256);

// SF7..10, BW250, 40 bytes. Bounds independently checked against RadioLib on every retune.
struct Timing {
    unsigned airtime_us, max_ms, window_ms;
    constexpr unsigned holdoff_ms() const { return max_ms * 12; }
};
inline constexpr std::array<Timing, 4> timing{{
    {45184, 50, 400}, {85248, 90, 500}, {160256, 170, 600}, {300032, 310, 800}
}};

constexpr Profile profile_for(Settings s) {
    if (s.sf < 7 || s.sf > 10 || s.seconds > 300 || !s.seconds || !s.gps_ms) return Profile::None;
    const auto radio_ms = 1000 * s.seconds;
    if ((s.gps_ms % radio_ms && radio_ms % s.gps_ms) ||
        timing[s.sf - 7].airtime_us > radio_ms * 80) return Profile::None; // 8% report budget
    if (s == Settings{1000, 1, 7}) return Profile::Active;
    if (s == Settings{1000, 10, 7}) return Profile::Walk;
    if (s == Settings{300000, 300, 7}) return Profile::Eco;
    for (unsigned g = 0; g < gps_periods.size(); ++g) {
        if (s.gps_ms != gps_periods[g]) continue;
        for (unsigned r = 0; r < radio_periods.size(); ++r) {
            if (s.seconds == radio_periods[r])
                return static_cast<Profile>(custom_base + (g * radio_periods.size() + r) * 4 + s.sf - 7);
        }
    }
    return Profile::None;
}

constexpr Settings settings(Profile p) {
    switch (p) {
        case Profile::None: return {};
        case Profile::Active: return {1000, 1, 7};
        case Profile::Walk: return {1000, 10, 7};
        case Profile::Eco: return {300000, 300, 7};
    }
    const unsigned i = static_cast<unsigned>(p) - custom_base;
    const auto g = i / 4 / radio_periods.size();
    if (g >= gps_periods.size()) return {};
    const Settings s{gps_periods[g], radio_periods[(i / 4) % radio_periods.size()], 7 + i % 4};
    return profile_for(s) == p ? s : Settings{}; // reject holes, aliases and illegal timings
}
constexpr unsigned period(Profile p) { return settings(p).seconds; }
}  // namespace luna
