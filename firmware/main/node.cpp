#include "node.hpp"
#include <algorithm>

namespace luna {
namespace {
// Fixed PHY, 40 bytes, checked against RadioLib's airtime calculation at startup: at most 50 ms.
// All sends, including failures and command replies, pay the same holdoff.
constexpr uint64_t holdoff = 600;
constexpr uint64_t reservation = 256;
constexpr uint64_t receive_window = 400;
constexpr uint64_t turnaround = 100;
constexpr uint64_t reply_timeout = 1500;
constexpr unsigned max_attempts = 3;
}

bool Node::begin(uint64_t warmup_ms) {
    if (!state_.armed) return true;
    if ((state_.role != Role::Tracker && state_.role != Role::Receiver) ||
        !period(state_.profile) || state_.received > max_counter || sent_ > max_counter ||
        !mac(state_.master, "Luna Link v1 radio", radio_key_) || !board_.start(state_.role)) {
        fault_ = true;
        return false;
    }
    allowed_at_ = board_.now() + holdoff;
    next_report_ = std::max(allowed_at_, board_.now() + warmup_ms);
    return true;
}

bool Node::send(Message& m) {
    if (fault_ || !state_.armed || board_.now() < allowed_at_) return false;
    // Reserve BEFORE encryption. A reset skips the rest of the block, never reusing an IV.
    if (sent_ == state_.reserved) {
        auto end = std::min(max_counter, sent_ + reservation);
        if (end <= sent_ || !board_.persist(Field::Reserved, end)) {
            fault_ = true;
            return false;
        }
        state_.reserved = end;
    }
    m.counter = ++sent_;
    Frame bytes{};
    if (!seal(radio_key_, state_.role, m, bytes)) {
        fault_ = true;
        return false;
    }
    const bool success = board_.transmit(bytes);
    allowed_at_ = board_.now() + holdoff;
    return success;
}

void Node::report(const Gnss& gps) {
    Message m{Kind::Status, state_.profile};
    const auto now = board_.now();
    if (gps.latest(now, m.fix) && m.fix.unix_ms > last_fix_) {
        m.kind = Kind::Position;
        last_fix_ = m.fix.unix_ms;
    }
    next_report_ = now + 1000ULL * period(m.profile);
    if (send(m)) {
        window_end_ = board_.now() + receive_window;
        if (!board_.listen(true)) fault_ = true;
    } else if (!fault_ && !board_.listen(false)) fault_ = true;
}

void Node::fail_request() {
    output("LL1 FAILED %s", session_);
    request_ = {};
}

void Node::tick(const Gnss& gps) {
    if (fault_ || !state_.armed) return;
    const auto now = board_.now();
    if (state_.role == Role::Receiver) {
        if (request_.kind == Kind{}) return;
        if (now >= request_.expires || (request_.tries == max_attempts && now >= request_.due)) {
            fail_request();
        } else if (request_.report && now >= request_.due && now >= allowed_at_) {
            if (now < request_.window) {
                Message cmd{request_.kind, request_.desired, 0, request_.report};
                ++request_.tries;
                send(cmd);
                request_.sent = cmd.counter;
                request_.due = board_.now() + reply_timeout;
                if (!board_.listen(true)) fault_ = true;
            }
            request_.report = 0;
        }
        return;
    }
    if (window_end_ && now >= window_end_) {
        window_end_ = 0;
        if (!board_.listen(false)) fault_ = true;
    }
    if (fault_ || now < allowed_at_) return;
    if (response_.reply_to) {
        send(response_);
        response_ = {};
        if (!board_.listen(false)) fault_ = true;
    } else if (now >= next_report_) {
        report(gps);
    }
}

void Node::receive(const Frame& frame, int rssi, int snr10) {
    if (fault_ || !state_.armed) return;
    const bool tracker = state_.role == Role::Tracker;
    if (tracker && (!window_end_ || board_.now() >= window_end_)) return;
    Message m{};
    if (!open(radio_key_, tracker ? Role::Receiver : Role::Tracker, frame, m) ||
        m.counter <= state_.received || (tracker && m.reply_to != sent_)) return;
    // Persist before any side effect, including publishing a live observation to USB.
    if (!board_.persist(Field::Received, m.counter)) {
        fault_ = true;
        return;
    }
    state_.received = m.counter;
    if (tracker) handle_command(m);
    else handle_report(m, rssi, snr10);
}

void Node::handle_command(const Message& m) {
    window_end_ = 0;
    if (!board_.listen(false)) {
        fault_ = true;
        return;
    }
    // An ACK describes committed state, not just packet reception. Repeating SET is idempotent.
    if (m.kind == Kind::Set && m.profile != state_.profile) {
        if (!board_.persist(Field::Profile, static_cast<uint8_t>(m.profile))) {
            response_ = {Kind::Error, state_.profile, 0, m.counter};
            return;
        }
        state_.profile = m.profile;
        next_report_ = board_.now() + 1000ULL * period(state_.profile);
    }
    response_ = {Kind::Applied, state_.profile, 0, m.counter};
}

void Node::handle_report(const Message& m, int rssi, int snr10) {
    if (!session_[0]) return;
    if (m.kind == Kind::Applied || m.kind == Kind::Error) {
        if (request_.sent != m.reply_to) return;
        if (m.kind == Kind::Error || (request_.kind == Kind::Set && m.profile != request_.desired)) {
            fail_request();
        } else {
            output("LL1 APPLIED %s %u", session_, period(m.profile));
            request_ = {};
        }
        return;
    }
    // Wait for the next observed report rather than transmitting to a sleeping tracker.
    const auto now = board_.now();
    if (request_.kind != Kind{} && request_.tries < max_attempts && now >= request_.due) {
        request_.report = m.counter;
        request_.due = now + turnaround;
        request_.window = now + receive_window / 2;
    }
    const auto count = static_cast<unsigned long long>(m.counter);
    if (m.kind == Kind::Position) {
        output("LL1 P %s %u %llu %llu %d %d %d %d", session_, period(m.profile), count,
               static_cast<unsigned long long>(m.fix.unix_ms), static_cast<int>(m.fix.lat_e7),
               static_cast<int>(m.fix.lon_e7), rssi, snr10);
    } else {
        output("LL1 S %s %u %llu %d %d", session_, period(m.profile), count, rssi, snr10);
    }
}

uint64_t Node::eco_sleep_ms() const {
    const auto now = board_.now();
    if (!state_.armed || fault_ || state_.role != Role::Tracker || state_.profile != Profile::Eco ||
        window_end_ || response_.reply_to || next_report_ <= now + 25000) return 0;
    return next_report_ - now - 20000; // leave time for reboot and fresh GNSS reception
}
}  // namespace luna
