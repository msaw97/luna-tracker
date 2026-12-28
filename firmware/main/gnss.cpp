#include "gnss.hpp"

#include <algorithm>
#include <chrono>
#include <cstddef>
#include <iterator>
#include <string_view>

namespace luna {
namespace {

using std::size_t;
using std::string_view;

// Quectel L76K GNSS Protocol Specification V1.1, §§2.3.1–2.3.3. Volatile only.
constexpr string_view rmc_only = "$PCAS03,0,0,0,0,1,0,0,0,0,0,,,0,0*03\r\n";
constexpr string_view baud_9600 = "$PCAS01,1*1D\r\n";
constexpr string_view baud_115200 = "$PCAS01,5*19\r\n";
constexpr string_view rate_1000 = "$PCAS02,1000*2E\r\n";
constexpr string_view rate_500 = "$PCAS02,500*1A\r\n";
constexpr string_view rate_200 = "$PCAS02,200*1D\r\n";
constexpr unsigned guard_ms = 150; // Even the longest command takes <40 ms at 9600.
constexpr unsigned silence_ms = 2400; // Stay locked through a missing 1 Hz sentence.

unsigned desired_baud(unsigned target_ms) {
    if (target_ms == 1000) return 9600;
    if (target_ms == 500 || target_ms == 200) return 115200;
    return 0;
}

// Allow a blocking SF7 transmission (~50 ms), polling and sentence length jitter.
constexpr unsigned tolerance_ms = 75;
constexpr unsigned utc_tolerance_ms = 10; // Measurement time has no host scheduling jitter.
constexpr unsigned off_rate_ms = 4000; // Don't reconfigure on a short run of missed sentences.

bool matches(uint64_t elapsed, uint64_t expected, unsigned tolerance = tolerance_ms) {
    return (elapsed > expected ? elapsed - expected : expected - elapsed) <= tolerance;
}

int hex(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    return -1;
}

bool checked_nmea(string_view line) {
    // Standard two-letter talker and three-letter formatter, not a PCAS echo.
    if (line.size() < 9 || line[5] != ',') return false;
    for (char c : line.substr(0, 5)) {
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
    if (!checked_nmea(body)) return;
    if (body.substr(2, 3) != "RMC") {
        // Keep measuring RMC cadence for configuration and legacy 1 Hz. For
        // fast verification the entire proof (up to four 500 ms gaps) must
        // follow this sentence, even if a PCAS03 retry was just enqueued.
        mixed_ = true;
        fast_after_ = now_ms + 4 * 500 + tolerance_ms;
        return;
    }
    body.remove_suffix(3); // *HH
    string_view fields[14]{};
    size_t count = 0;
    for (;;) {
        if (count == std::size(fields)) return;
        const auto comma = body.find(',');
        fields[count++] = body.substr(0, comma);
        if (comma == string_view::npos) break;
        body.remove_prefix(comma + 1);
    }

    if (baud_ != 9600 && count >= 10) restore_ = true;
    // Void sentences can lack UTC or repeat an invalid time. Use delivery only;
    // neither their timestamps nor their coordinates can advance the fix.
    if (fields[2] == "V" || fields[12] == "N") {
        active_ = false;
        if (fields[2] == "V" && count >= 10) sample(now_ms, 0);
        return;
    }
    Fix next{};
    if (fields[2] != "A" || !utc_ms(fields[1], fields[9], next.unix_ms) ||
        !coordinate(fields[3], fields[4], true, next.lat_e7) ||
        !coordinate(fields[5], fields[6], false, next.lon_e7) ||
        (next.lat_e7 == 0 && next.lon_e7 == 0)) {
        return;
    }

    // A plausible calendar date can still be years ahead. Bound UTC progress
    // by time since the last accepted fix (including sleep), allowing a second
    // for delivery/precision and 1000 ppm of clock drift. Never move the anchor
    // or refresh the old position on a rejected sample.
    const auto elapsed = now_ms - received_ms_;
    if (next.unix_ms <= fix_.unix_ms || now_ms < received_ms_ ||
        (fix_.unix_ms && next.unix_ms - fix_.unix_ms > elapsed + 1000 + elapsed / 1000)) {
        // Still the right UART speed, but repeated fixes must not look like a slower rate.
        probe_at_ = now_ms + silence_ms;
        cadence_ = {};
        return;
    }
    fix_ = next;
    received_ms_ = now_ms;
    active_ = true;
    sample(now_ms, next.unix_ms);
}

void Gnss::sample(uint64_t now_ms, uint64_t utc_ms) {
    probe_at_ = now_ms + silence_ms;
    dwell_ms_ = probe_ms;
    // A retained fast configuration may still emit other sentences at 1 Hz.
    if (!fast_after_) fast_after_ = now_ms + 1000 + tolerance_ms;
    auto &c = cadence_;
    if (!c.started || now_ms <= c.last_ms || now_ms - c.last_ms >= silence_ms) {
        c = {.last_ms = now_ms, .utc_ms = utc_ms, .steady_since = now_ms, .started = true};
        return;
    }

    const auto gap = static_cast<unsigned>(now_ms - c.last_ms);
    // Zero denotes an interval touching a void sentence. Active UTC deltas
    // are strictly positive and bounded by the elapsed-clock check in finish().
    const auto utc_gap = utc_ms && c.utc_ms ? static_cast<unsigned>(utc_ms - c.utc_ms) : 0;
    unsigned interval = 0;
    for (unsigned ms : {200u, 500u, 1000u}) {
        if (matches(gap, ms) && (!utc_gap || matches(utc_gap, ms, utc_tolerance_ms))) interval = ms;
    }

    // Require two matching intervals and their span. At high rates with no
    // reliable UTC, use four intervals: jitter can hide 250 ms as 200 ms over two.
    c.streak = interval && interval == c.interval_ms ? std::min(c.streak + 1, 4u) : 1;
    const unsigned span = gap + c.gaps[0];
    const bool timed = utc_gap && c.utc_gap;
    c.confirmed = c.streak >= 2 && matches(span, 2 * interval);
    if (timed) {
        c.confirmed = c.confirmed && matches(utc_gap + c.utc_gap, 2 * interval, utc_tolerance_ms);
    } else if (interval != 1000) {
        c.confirmed = c.confirmed && c.streak >= 4 && matches(span + c.gaps[1] + c.gaps[2], 4 * interval);
    }

    // Distinguish a live but unsupported rate from silence, bursts or a
    // transition. Only sustained evidence can authorize a corrective command.
    const bool steady = timed ? matches(utc_gap, c.utc_gap, 2 * utc_tolerance_ms)
                              : matches(gap, c.gaps[0], 2 * tolerance_ms);
    if (utc_gap && !matches(gap, utc_gap)) c.steady_since = now_ms;
    else if (!steady) c.steady_since = c.last_ms;
    if (c.confirmed) {
        restore_ = baud_ != 9600 || pending_baud_ || interval != 1000;
        c.steady_since = now_ms;
    } else if (c.steady_since < c.last_ms && interval != 1000) {
        restore_ = true;
    }
    c.gaps[2] = c.gaps[1];
    c.gaps[1] = c.gaps[0];
    c.gaps[0] = gap;
    c.interval_ms = interval;
    c.last_ms = now_ms;
    c.utc_ms = utc_ms;
    c.utc_gap = utc_gap;
}

unsigned Gnss::observed(uint64_t now_ms) const {
    if (!cadence_.confirmed || now_ms < cadence_.last_ms ||
        now_ms - cadence_.last_ms > cadence_.interval_ms + tolerance_ms) return 0;
    return cadence_.interval_ms;
}

bool Gnss::verified(uint64_t now_ms, unsigned target_ms) const {
    return !pending_baud_ && baud_ == desired_baud(target_ms) && observed(now_ms) == target_ms &&
           (target_ms == 1000 || cadence_.last_ms > fast_after_);
}

void Gnss::discard() {
    used_ = 0;
    active_ = false;
    cadence_ = {};
}

void Gnss::reset() {
    discard();
    retry_ = {};
    pending_baud_ = 0;
    rmc_sent_ = mixed_ = false;
    fast_after_ = 0;
    probe_at_ = 0;
    dwell_ms_ = probe_ms;
    // Keep baud_, fix_.unix_ms and the TX drain deadline of any queued command.
}

void Gnss::listen(GnssPort &port, uint64_t now_ms, unsigned baud) {
    if (port.baud(baud)) baud_ = baud;
    used_ = 0;
    cadence_ = {};
    mixed_ = false;
    fast_after_ = 0;
    probe_at_ = now_ms + dwell_ms_;
}

void Gnss::poll(GnssPort &port, uint64_t now_ms, unsigned target_ms) {
    if (now_ms < quiet_until_) return;
    // Follow an enqueued PCAS01 even if the target has changed in the meantime.
    if (pending_baud_) {
        listen(port, now_ms, pending_baud_);
        pending_baud_ = 0;
        return;
    }
    if (!probe_at_) probe_at_ = now_ms + dwell_ms_;
    if (now_ms >= probe_at_) {
        // Passive discovery also recovers a missed baud command or a module reboot.
        rmc_sent_ = false;
        listen(port, now_ms, baud_ == 9600 ? 115200 : 9600);
        dwell_ms_ = std::min(dwell_ms_ + probe_ms, 3 * probe_ms);
        return;
    }

    const unsigned wanted = desired_baud(target_ms);
    if (!wanted || !cadence_.started) return;
    if (verified(now_ms, target_ms)) {
        retry_ = {};
        rmc_sent_ = false;
        return;
    }

    // On the way up a single fresh RMC proves communication at each speed. On
    // discovery at 115200 first measure the existing rate to avoid needless writes.
    // On the way down require measured 1 Hz *before* going back to 9600.
    const bool fast = wanted == 115200;
    const unsigned rate = observed(now_ms);
    const bool off_rate = !cadence_.confirmed && cadence_.last_ms - cadence_.steady_since >= off_rate_ms;
    // With baud and cadence already correct, only retry PCAS03 if we saw
    // other output. Waiting for clean evidence alone calls for no writes.
    const bool select_only = fast && baud_ == wanted && rate == target_ms;
    if (select_only && !mixed_) return;
    if (!rate && !off_rate && !(fast && (baud_ == 9600 || rmc_sent_))) return;
    if (now_ms < cadence_.last_ms || now_ms - cadence_.last_ms > 1000 + tolerance_ms) return;
    const bool change_baud = baud_ != wanted && (fast || rate == 1000);
    if (retry_.target_ms != target_ms || retry_.changing_baud != change_baud) {
        retry_ = {target_ms, change_baud};
    }
    if (now_ms < retry_.at_ms) return;

    // At most one port operation per poll. A successful enqueue is not an ACK.
    string_view command;
    if (fast && (!rmc_sent_ || select_only)) command = rmc_only;
    else if (change_baud) command = fast ? baud_115200 : baud_9600;
    else command = target_ms == 200 ? rate_200 : target_ms == 500 ? rate_500 : rate_1000;
    restore_ = true;
    if (!port.write(command)) {
        quiet_until_ = now_ms + 500; // Bound retries even if the target keeps changing.
    } else {
        quiet_until_ = now_ms + guard_ms;
        if (command == rmc_only) {
            mixed_ = false;
            rmc_sent_ = !select_only;
            if (rmc_sent_) return; // Continue with the baud or rate command after the guard.
        } else {
            cadence_ = {};
            if (change_baud) pending_baud_ = wanted;
            else rmc_sent_ = false;
        }
    }
    // Back off both rejected writes and commands silently ignored by the module.
    retry_.at_ms = now_ms + retry_.delay_ms;
    retry_.delay_ms = std::min(2 * retry_.delay_ms, 30000u);
}

bool Gnss::latest(uint64_t now_ms, Fix &out) const {
    if (!active_ || now_ms < received_ms_ || now_ms - received_ms_ > 2500) return false;
    out = fix_;
    return true;
}

} // namespace luna
