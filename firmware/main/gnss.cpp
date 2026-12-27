#include "gnss.hpp"

#include <chrono>
#include <cstddef>
#include <iterator>
#include <string_view>

namespace luna {
namespace {

using std::size_t;
using std::string_view;

int hex(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    return -1;
}

bool checked_rmc(string_view line) {
    if (line.size() < 9 || line.substr(2, 4) != "RMC,") return false;
    for (char c : line.substr(0, 2)) {
        if (c < 'A' || c > 'Z') return false;
    }
    const auto star = line.size() - 3;
    if (line.find('*') != star) return false;
    uint8_t sum = 0;
    for (char c : line.substr(0, star)) sum ^= static_cast<uint8_t>(c);
    return hex(line[star + 1]) == (sum >> 4) && hex(line[star + 2]) == (sum & 15);
}

bool digits(string_view s) {
    return !s.empty() && s.find_first_not_of("0123456789") == string_view::npos;
}

// NMEA uses fixed-width whole parts and variable fractional precision.
bool decimal(string_view s, size_t width, string_view &fraction) {
    if (s.size() < width || !digits(s.substr(0, width))) return false;
    fraction = {};
    if (s.size() == width) return true;
    fraction = s.substr(width + 1);
    return s[width] == '.' && digits(fraction);
}

int32_t scaled_fraction(string_view fraction, int32_t scale) {
    int32_t value = 0;
    for (char c : fraction) {
        scale /= 10;
        value += (c - '0') * scale;
    }
    return value;
}

int pair_at(string_view s, size_t i) {
    return (s[i] - '0') * 10 + (s[i + 1] - '0');
}

bool utc_ms(string_view time, string_view date, uint64_t &result) {
    using namespace std::chrono;
    string_view fraction;
    if (!decimal(time, 6, fraction) || date.size() != 6 || !digits(date)) return false;
    const auto day = year{2000 + pair_at(date, 4)} / pair_at(date, 2) / pair_at(date, 0);
    const int h = pair_at(time, 0), m = pair_at(time, 2), s = pair_at(time, 4);
    if (!day.ok() || day.year() < year{2024} || h > 23 || m > 59 || s > 59) return false;

    const auto utc = sys_days{day} + hours{h} + minutes{m} + seconds{s}
                   + milliseconds{scaled_fraction(fraction, 1000)};
    result = static_cast<uint64_t>(utc.time_since_epoch().count());
    return true;
}

bool coordinate(string_view field, string_view hemisphere, bool latitude, int32_t &result) {
    const size_t width = latitude ? 4 : 5;
    const int limit = latitude ? 90 : 180;
    string_view fraction;
    if (!decimal(field, width, fraction)) return false;
    const int degrees = latitude ? pair_at(field, 0) : (field[0] - '0') * 100 + pair_at(field, 1);
    const int minutes = pair_at(field, width - 2);
    if (degrees > limit || minutes >= 60) return false;
    if (degrees == limit && (minutes != 0 || fraction.find_first_not_of('0') != string_view::npos)) {
        return false;
    }

    // Round minutes to the nearest 1e-7 degree before applying the sign.
    constexpr int32_t unit = 10000000;
    const int32_t minutes_e7 = minutes * unit + scaled_fraction(fraction, unit);
    const int32_t e7 = degrees * unit + (minutes_e7 + 30) / 60;
    if (hemisphere == (latitude ? "N" : "E")) result = e7;
    else if (hemisphere == (latitude ? "S" : "W")) result = -e7;
    else return false;
    return true;
}

} // namespace

void Gnss::feed(char c, uint64_t now_ms) {
    if (c == '$') {
        used_ = 0; // Resynchronize even in the middle of a truncated sentence.
    } else if (used_ == 0) {
        return;
    } else if (c == '\r' || c == '\n') {
        finish(now_ms);
        used_ = 0;
        return;
    } else if (c < ' ' || c > '~' || used_ == sizeof(line_)) {
        used_ = 0;
        return;
    }
    line_[used_++] = c;
}

void Gnss::finish(uint64_t now_ms) {
    string_view body(line_ + 1, used_ - 1); // Exclude '$'.
    if (!checked_rmc(body)) return;
    body.remove_suffix(3); // *HH
    string_view fields[14]{};
    for (size_t i = 0;; ++i) {
        if (i == std::size(fields)) return;
        const auto comma = body.find(',');
        fields[i] = body.substr(0, comma);
        if (comma == string_view::npos) break;
        body.remove_prefix(comma + 1);
    }

    // Void sentences often omit time or coordinates. Keep the UTC high-water mark.
    if (fields[2] == "V" || fields[12] == "N") {
        active_ = false;
        return;
    }
    Fix next{};
    if (fields[2] != "A" || !utc_ms(fields[1], fields[9], next.unix_ms) ||
        next.unix_ms <= fix_.unix_ms ||
        !coordinate(fields[3], fields[4], true, next.lat_e7) ||
        !coordinate(fields[5], fields[6], false, next.lon_e7) ||
        (next.lat_e7 == 0 && next.lon_e7 == 0)) {
        return;
    }

    fix_ = next;
    received_ms_ = now_ms;
    active_ = true;
}

bool Gnss::latest(uint64_t now_ms, Fix &out) const {
    if (!active_ || now_ms < received_ms_ || now_ms - received_ms_ > 2500) return false;
    out = fix_;
    return true;
}

} // namespace luna
