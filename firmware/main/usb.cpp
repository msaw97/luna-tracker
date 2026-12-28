#include "node.hpp"
#include <mbedtls/platform_util.h>
#include <algorithm>
#include <charconv>
#include <cstdarg>
#include <cstdio>
#include <cstring>

namespace luna {
namespace {
constexpr std::string_view hex = "0123456789abcdef";

bool valid_hex(std::string_view s, size_t count) {
    return s.size() == count && s.find_first_not_of(hex) == s.npos && s.find_first_not_of('0') != s.npos;
}

bool parse_key(std::string_view text, Key& key) {
    if (!valid_hex(text, 64)) return false;
    for (size_t i = 0; i < key.size(); ++i)
        key[i] = static_cast<uint8_t>(hex.find(text[2*i]) * 16 + hex.find(text[2*i+1]));
    return std::any_of(key.begin(), key.end(), [&](auto v) { return v != key[0]; });
}

Profile parse_settings(std::string_view value, bool cfg2) {
    Settings s{};
    for (auto part : {&s.gps_ms, &s.radio_ms, &s.sf}) {
        if (value.empty() || value.front() == '0') return Profile::None;
        auto end = value.data() + value.size();
        const auto [stop, error] = std::from_chars(value.data(), end, *part);
        if (error != std::errc{}) return Profile::None;
        if (part == &s.sf) {
            if (stop != end || (!cfg2 && s.radio_ms > 300)) return Profile::None;
            if (!cfg2) s.radio_ms *= 1000;
            const auto profile = profile_for(s);
            return fast(profile) == cfg2 ? profile : Profile::None;
        }
        if (stop == end || *stop != ':') return Profile::None;
        value.remove_prefix(stop - value.data() + 1);
    }
    return Profile::None;
}

Profile parse_period(std::string_view value) {
    if (value == "1") return Profile::Active;
    if (value == "10") return Profile::Walk;
    if (value == "300") return Profile::Eco;
    return Profile::None;
}
}  // namespace

bool Node::output(const char* fmt, ...) {
    char buf[128];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    const bool ok = n > 0 && static_cast<size_t>(n) < sizeof(buf) && board_.usb({buf, static_cast<size_t>(n)});
    mbedtls_platform_zeroize(buf, sizeof(buf));
    return ok;
}

bool Node::stats(std::string_view nonce, std::string_view metric) {
    const auto& d = board_.stats;
    if (metric == " LINK") {
        return output("LL1 STATS %.16s LINK %u %u %u %u %u", nonce.data(), unsigned(d.missed_slots),
                      unsigned(d.applied), unsigned(d.failed), unsigned(d.refused_usb), unsigned(d.expired_usb));
    }
    auto timing = [&](const char* name, const Duration& sample, uint32_t errors) {
        return output("LL1 STATS %.16s %s %u %llu %u %u", nonce.data(), name, unsigned(sample.count),
                      static_cast<unsigned long long>(sample.total_ms), unsigned(sample.peak_ms), unsigned(errors));
    };
    if (metric == " GNSS") return timing("GNSS", d.fix, d.discards);
    if (metric == " TX") return timing("TX", d.tx, d.tx_errors);
    if (metric == " SAVE") return timing("SAVE", d.save, d.save_errors);
    if (metric == " RECOVERY") return timing("RECOVERY", d.recovery, recovering_);
    return false;
}

void Node::finish_request(const char* verb, const char* token) {
    const int n = std::snprintf(result_.text, sizeof(result_.text), "LL1 %s %s%s%s", verb, session_,
                                token ? " " : "", token ? token : "");
    request_ = {};
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(result_.text)) {
        fault_ = true;
        return;
    }
    result_.expires = board_.now() + 2500;
    flush_result();
}

void Node::flush_result() {
    if (!result_.expires) return;
    if (board_.now() >= result_.expires) {
        ++board_.stats.expired_usb;
        peer_cfg2_ = false;
    } else if (!board_.usb(result_.text)) return;
    result_ = {};
}

void Node::input(char byte) {
    // Never switch parsers with a pipelined line or partial command in flight.
    if (maintenance_) maintenance_->cancel_usb();
    if (byte == '\n') {
        if (used_ && (used_ >= sizeof(line_) || !command({line_, used_}))) board_.usb("LL1 ERROR");
        mbedtls_platform_zeroize(line_, sizeof(line_));
        used_ = 0;
    } else if (byte < ' ' || byte > '~' || used_ >= sizeof(line_) - 1) {
        used_ = sizeof(line_);  // discard the entire malformed line, never reparse a suffix
    } else {
        line_[used_++] = byte;
    }
}

bool Node::command(std::string_view line) {
    if (fault_ || !line.starts_with("LL1 ")) return false;
    line.remove_prefix(4);
    const auto sep = line.find(' ');
    if (sep == line.npos) return false;
    const auto verb = line.substr(0, sep);
    line.remove_prefix(sep + 1);
    auto nonce = line.substr(0, 16);
    if (!valid_hex(nonce, 16)) return false;
    const auto args = line.substr(16);
    const char* status = state_.armed ? "ARMED" : state_.role == Role::New ? "NEW" : "STAGED";
    if (verb == "STATS" && state_.armed) return stats(nonce, args);
    if (verb == "VERSION" && args.empty()) {
        output("LL1 VERSION %.16s %c %s %u %d", nonce.data(), static_cast<char>(state_.role), status,
               static_cast<unsigned>(LUNA_BUILD), maintenance_ ? 1 : 0);
        return true;
    }
    if (verb == "UPDATE" && maintenance_ && state_.armed &&
        (state_.role == Role::Tracker || state_.role == Role::Receiver)) {
        char expected[16];
        std::snprintf(expected, sizeof(expected), " %c %u", static_cast<char>(state_.role), static_cast<unsigned>(LUNA_BUILD));
        if (args != expected || !maintenance_->request_usb(nonce, board_.now())) return false;
        if (!output("LL1 WAIT %s", maintenance_->nonce())) {
            maintenance_->cancel_usb();
            return false;
        }
        telemetry_ = {};
        return true;
    }
    if (verb == "INFO" && args.empty()) {
        session_[0] = 0;
        result_ = {};
        telemetry_ = {};
        peer_cfg2_ = false;
        request_ = {};
        std::memcpy(setup_, nonce.data(), 16);
        char proof[65] = "-";
        if (state_.role != Role::New) {
            Key hmac{};
            if (!mac(state_.master, nonce, hmac)) return false;
            for (size_t i = 0; i < hmac.size(); ++i) {
                proof[i*2] = hex[hmac[i] >> 4];
                proof[i*2 + 1] = hex[hmac[i] & 15];
            }
        }
        if (output("LL1 INFO %s %c %s %s", setup_, static_cast<char>(state_.role), status, proof)) return true;
        setup_[0] = 0;
        return false;
    }
    if (verb == "STAGE" && nonce == setup_ && state_.role == Role::New &&
        args.size() == 67 && (args.starts_with(" T ") || args.starts_with(" R "))) {
        auto role = static_cast<Role>(args[1]);
        Key key{};
        const bool ok = parse_key(args.substr(3), key) && board_.stage(role, key);
        if (ok) {
            state_.role = role;
            state_.master = key;
            output("LL1 STAGED %s", setup_);
        }
        mbedtls_platform_zeroize(key.data(), key.size());
        setup_[0] = 0;
        return ok;
    }
    if (verb == "ARM" && nonce == setup_ && state_.role != Role::New && args.empty()) {
        if (!state_.armed) {
            if (!board_.persist(Field::Armed, 1)) return false;
            state_.armed = true;
            if (!begin()) return false;
        }
        output("LL1 ARMED %s", setup_);
        setup_[0] = 0;
        return true;
    }
    if (verb == "WIFI" && nonce == setup_ && state_.armed) {
        const bool ok = args.starts_with(' ') && valid_password(args.substr(1)) &&
                        board_.save_wifi_password(args.substr(1));
        if (ok) output("LL1 SAVED %s", setup_);
        setup_[0] = 0;
        return ok;
    }
    if (!state_.armed || state_.role != Role::Receiver) return false;
    if (verb == "HELLO" && args.empty()) {
        setup_[0] = 0;
        result_ = {};
        telemetry_ = {};
        peer_cfg2_ = false;
        request_ = {};
        std::memcpy(session_, nonce.data(), 16);
        // One driver write: a partial handshake would advertise a dead session.
        if (output("LL1 READY %s\nLL1 CAPS %s CFG1\nLL1 CAPS %s CFG2", session_, session_, session_)) return true;
        session_[0] = 0;
        return false;
    }
    if (nonce != session_ || request_.kind != Kind{} || result_.expires) return false;
    Request next{};
    if (verb == "GET" && args.empty()) {
        next.kind = Kind::Get;
    } else if (verb == "PROBE" && args.empty()) {
        peer_cfg2_ = false;
        next.kind = Kind::Probe;
    } else if ((verb == "SET" || verb == "CONFIG" || (verb == "CONFIG2" && peer_cfg2_)) && args.starts_with(' ')) {
        const auto desired = verb == "SET" ? parse_period(args.substr(1)) : parse_settings(args.substr(1), verb == "CONFIG2");
        if (desired == Profile::None) return false;
        next.kind = Kind::Set;
        next.desired = desired;
    } else {
        return false;
    }
    // A full driver FIFO must not turn a rejected USB request into an RF write.
    if (!output("LL1 QUEUED %s", session_)) {
        ++board_.stats.refused_usb;
        return false;
    }
    next.expires = board_.now() + 930000;
    request_ = next;
    return true;
}
}  // namespace luna
