#pragma once

#include <array>
#include <cstdint>

namespace luna {
// This byte is shared by the authenticated body and the settings record.
// Keep the three original wire values. The remaining indexes are append-only.
enum class Profile : uint8_t { None, Active, Walk, Eco };
struct Settings {
    unsigned gps_ms{}, radio_ms{}, sf{};
    constexpr bool operator==(const Settings&) const = default;
};
inline constexpr std::array gps_periods{1000u, 5000u, 10000u, 30000u, 60000u, 300000u};
inline constexpr std::array radio_periods{1000u, 2000u, 3000u, 5000u, 10000u, 15000u, 30000u, 60000u, 120000u, 300000u};
inline constexpr unsigned custom_base = 4, fast_base = 244;
static_assert(custom_base + gps_periods.size() * radio_periods.size() * 4 == fast_base);

// CFG2 IDs are explicit: never widen or reorder the CFG1 product above.
inline constexpr std::array<Settings, 12> fast_settings{{
    {200, 1000, 7}, {200, 800, 7}, {500, 1000, 7}, {500, 500, 6},
    {200, 400, 6}, {200, 200, 5}, {200, 1000, 6}, {200, 400, 5},
    {200, 2000, 8}, {200, 3000, 9}, {200, 5000, 10}, {200, 10000, 7}
}};
static_assert(fast_base + fast_settings.size() == 256);
constexpr bool fast(Profile p) { return static_cast<unsigned>(p) >= fast_base; }

// SF5..10, BW250, 40 bytes. Check RadioLib's bound on every retune.
struct Timing {
    unsigned airtime_us, max_ms, holdoff_ms, window_ms, turnaround_ms, deadline_ms;
};
inline constexpr std::array<Timing, 6> timing{{
    { 14752,  15,  173, 140,  45,  90},
    { 25664,  30,  360, 300,  80, 175},
    { 45184,  50,  600, 400, 100, 200},
    { 85248,  90, 1080, 500, 100, 200},
    {160256, 170, 2040, 600, 100, 200},
    {300032, 310, 3720, 800, 100, 200}
}};
constexpr Timing timings(unsigned sf) { return timing[sf - 5]; }
static_assert([] {
    for (auto t : timing) {
        if (t.airtime_us > t.max_ms * 1000 || t.max_ms * 23 > t.holdoff_ms * 2 ||
            t.turnaround_ms >= t.deadline_ms || t.deadline_ms + t.max_ms >= t.window_ms ||
            t.window_ms >= t.holdoff_ms) return false;
    }
    return true;
}());

constexpr Profile profile_for(Settings s) {
    if (s.sf < 5 || s.sf > 10 || s.radio_ms > 300000 || !s.radio_ms || !s.gps_ms) return Profile::None;
    const auto t = timings(s.sf);
    if ((s.gps_ms % s.radio_ms && s.radio_ms % s.gps_ms) || t.max_ms + t.holdoff_ms > s.radio_ms ||
        t.airtime_us > s.radio_ms * 80) return Profile::None; // 8% report budget
    for (unsigned i = 0; i < fast_settings.size(); ++i)
        if (fast_settings[i] == s) return static_cast<Profile>(fast_base + i);
    if (s.sf < 7) return Profile::None;
    if (s == Settings{1000, 1000, 7}) return Profile::Active;
    if (s == Settings{1000, 10000, 7}) return Profile::Walk;
    if (s == Settings{300000, 300000, 7}) return Profile::Eco;
    for (unsigned g = 0; g < gps_periods.size(); ++g) {
        if (s.gps_ms != gps_periods[g]) continue;
        for (unsigned r = 0; r < radio_periods.size(); ++r) {
            if (s.radio_ms == radio_periods[r])
                return static_cast<Profile>(custom_base + (g * radio_periods.size() + r) * 4 + s.sf - 7);
        }
    }
    return Profile::None;
}

constexpr Settings settings(Profile p) {
    switch (p) {
        case Profile::None: return {};
        case Profile::Active: return {1000, 1000, 7};
        case Profile::Walk: return {1000, 10000, 7};
        case Profile::Eco: return {300000, 300000, 7};
    }
    if (fast(p)) return fast_settings[static_cast<unsigned>(p) - fast_base];
    const unsigned i = static_cast<unsigned>(p) - custom_base;
    const auto g = i / 4 / radio_periods.size();
    if (g >= gps_periods.size()) return {};
    const Settings s{gps_periods[g], radio_periods[(i / 4) % radio_periods.size()], 7 + i % 4};
    return profile_for(s) == p ? s : Settings{}; // reject holes, aliases and illegal timings
}
constexpr unsigned period_ms(Profile p) { return settings(p).radio_ms; }
static_assert([] {
    for (unsigned i = 0; i < fast_settings.size(); ++i)
        if (profile_for(fast_settings[i]) != static_cast<Profile>(fast_base + i)) return false;
    return true;
}());
}  // namespace luna
