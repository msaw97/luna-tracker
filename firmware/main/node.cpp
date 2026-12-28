#include "node.hpp"
#include <algorithm>
#include <cstdio>

namespace luna {
namespace {
constexpr uint64_t reservation = 256;
constexpr uint64_t turnaround = 100;
constexpr unsigned max_attempts = 3;
constexpr uint64_t warmup = 20000;

// One full expected period plus startup/turnaround margin, only while a handover is unresolved.
uint64_t dwell(Profile profile) { return 1000ULL * period(profile) + 6000; }

void usb_token(char (&token)[16], Profile p) {
    const auto s = settings(p);
    if (static_cast<unsigned>(p) < custom_base) std::snprintf(token, sizeof token, "%u", s.seconds);
    else std::snprintf(token, sizeof token, "%u:%u:%u", s.gps_ms, s.seconds, s.sf);
}
}

bool Node::begin(uint64_t warmup_ms) {
    if (!state_.armed) return true;
    sf_ = settings(state_.profile).sf;
    // The LL1 key label is a protocol constant shared with deployed images, not a product name.
    if ((state_.role != Role::Tracker && state_.role != Role::Receiver) ||
        !period(state_.profile) || state_.received > max_counter || sent_ > max_counter ||
        (state_.candidate != Profile::None && (state_.role != Role::Receiver ||
          !period(state_.candidate) || settings(state_.candidate).sf == sf_)) ||
        !mac(state_.master, "Luna Link v1 radio", radio_key_) || !board_.start(state_.role, sf_)) {
        fault_ = true;
        return false;
    }
    allowed_at_ = board_.now() + timing[sf_ - 7].holdoff_ms();
    next_sample_ = next_report_ = std::max(allowed_at_, board_.now() + warmup_ms);
    if (state_.candidate != Profile::None) scan_at_ = board_.now() + dwell(state_.profile);
    return true;
}

// A single committed NVS value contains both sides of a possible handover. Never
// overwrite the old listening hint with an unconfirmed target, even on USB loss.
bool Node::save(Profile current, Profile candidate) {
    if (state_.profile == current && state_.candidate == candidate) return true;
    const auto value = static_cast<unsigned>(current) | (static_cast<unsigned>(candidate) << 8);
    if (!board_.persist(Field::Settings, value)) return false;
    state_.profile = current;
    state_.candidate = candidate;
    return true;
}

bool Node::retune(unsigned sf) {
    if (sf == sf_) return true;
    if (!board_.tune(sf) || (state_.role == Role::Receiver && !board_.listen(true))) {
        fault_ = true;
        return false;
    }
    sf_ = sf;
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
    // Account for the SF actually used, including commands, replies and failed attempts.
    allowed_at_ = board_.now() + timing[sf_ - 7].holdoff_ms();
    return success;
}

void Node::report(const Gnss& gps, bool sample) {
    Message m{Kind::Status, state_.profile};
    const auto now = board_.now();
    if (sample && gps.latest(now, m.fix) && m.fix.unix_ms > last_fix_) {
        m.kind = Kind::Position;
        last_fix_ = m.fix.unix_ms;
    }
    next_report_ = now + 1000ULL * period(m.profile);
    if (send(m)) {
        window_end_ = board_.now() + timing[sf_ - 7].window_ms;
        if (!board_.listen(true)) fault_ = true;
    } else if (!fault_ && !board_.listen(false)) fault_ = true;
}

void Node::fail_request() {
    output("LL1 FAILED %s", session_);
    request_ = {};
}

void Node::tick(const Gnss& gps) {
    if (fault_ || !state_.armed) return;
    if (state_.role == Role::Receiver) receiver_tick(board_.now());
    else tracker_tick(gps, board_.now());
}

void Node::receiver_tick(uint64_t now) {
    // Never scan during normal loss of coverage. Only alternate if a command
    // could have reached the other end without our receiving its ACK.
    if (state_.candidate != Profile::None && now >= scan_at_) {
        const auto next = settings(state_.profile).sf == sf_ ? state_.candidate : state_.profile;
        if (!retune(settings(next).sf)) return;
        scan_at_ = now + dwell(next);
    }
    if (request_.kind == Kind{}) return;
    if (now >= request_.expires || (request_.tries == max_attempts && now >= request_.due)) {
        fail_request();
    } else if (request_.report && now >= request_.due && now >= allowed_at_) {
        if (now < request_.window) {
            const bool changing = request_.kind == Kind::Set && settings(request_.desired).sf != sf_;
            if (changing && !save(state_.profile, request_.desired)) {
                fail_request();
                return;
            }
            if (board_.now() < request_.window) {
                Message cmd{request_.kind, request_.desired, 0, request_.report};
                ++request_.tries;
                send(cmd);
                request_.sent = cmd.counter;
                request_.due = board_.now() + timing[sf_ - 7].holdoff_ms() + 900;
                if (!board_.listen(true)) fault_ = true;
            }
            if (changing) scan_at_ = request_.due;
        }
        request_.report = 0;
    }
}

void Node::tracker_tick(const Gnss& gps, uint64_t now) {
    if (window_end_ && now >= window_end_) {
        window_end_ = 0;
        if (!board_.listen(false)) fault_ = true;
    }
    const auto config = settings(state_.profile);
    if (!gps_awake_ && now + warmup >= next_sample_) {
        if (!board_.gps_power(true)) fault_ = true;
        gps_awake_ = true;
    }
    if (fault_) return;
    if (response_.reply_to && now >= allowed_at_) {
        // Confirm on the old SF. Switch even on a failed transmit: the peer
        // retained both listening hints before sending the change request.
        send(response_);
        response_ = {};
        if (!fault_ && retune(config.sf) && !board_.listen(false)) fault_ = true;
    }
    if (fault_) return;
    const bool due = now >= next_report_;
    if (due && (response_.reply_to || board_.now() < allowed_at_)) return;
    // A slow sample belongs to a report. Scheduler jitter must not consume
    // it on an idle tick just before the radio becomes eligible to send.
    const bool faster = config.gps_ms < config.seconds * 1000;
    const bool sample = now >= next_sample_ && (due || faster);
    if (due) report(gps, sample);
    if (sample) {
        // Short intervals keep the L76K running. Intermediate samples are
        // superseded by the latest RMC at the next aligned reporting time.
        next_sample_ = now + config.gps_ms;
        if (faster) next_sample_ = std::min(next_sample_, next_report_);
    }
    if (gps_awake_ && next_sample_ > now + warmup + 5000) {
        if (!board_.gps_power(false)) fault_ = true;
        gps_awake_ = false;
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
        if (!save(m.profile)) {
            response_ = {Kind::Error, state_.profile, 0, m.counter};
            return;
        }
        const auto config = settings(state_.profile);
        const auto now = board_.now();
        next_report_ = now + 1000ULL * config.seconds;
        next_sample_ = now + std::min(config.gps_ms, 1000 * config.seconds);
    }
    response_ = {Kind::Applied, state_.profile, 0, m.counter};
}

void Node::handle_report(const Message& m, int rssi, int snr10) {
    char token[16];
    usb_token(token, m.profile);
    if (m.kind == Kind::Applied || m.kind == Kind::Error) {
        if (!session_[0] || request_.sent != m.reply_to) return;
        if (m.kind == Kind::Error || (request_.kind == Kind::Set && m.profile != request_.desired) ||
            !save(m.profile) || !retune(settings(m.profile).sf)) {
            fail_request();
        } else {
            output("LL1 APPLIED %s %s", session_, token);
            request_ = {};
        }
        return;
    }
    // A real report resolves an interrupted handover even without a USB host.
    // It is not a substitute for an ACK to a specific command.
    if (settings(m.profile).sf != sf_) return;
    if (!save(m.profile)) {
        fault_ = true;
        return;
    }
    if (!session_[0]) return;
    // Wait for the next observed report rather than transmitting to a sleeping tracker.
    const auto now = board_.now();
    if (request_.kind != Kind{} && request_.tries < max_attempts && now >= request_.due) {
        request_.report = m.counter;
        request_.due = now + turnaround;
        request_.window = now + 200;
    }
    const auto count = static_cast<unsigned long long>(m.counter);
    if (m.kind == Kind::Position) {
        output("LL1 P %s %s %llu %llu %d %d %d %d", session_, token, count,
               static_cast<unsigned long long>(m.fix.unix_ms), static_cast<int>(m.fix.lat_e7),
               static_cast<int>(m.fix.lon_e7), rssi, snr10);
    } else {
        output("LL1 S %s %s %llu %d %d", session_, token, count, rssi, snr10);
    }
}

uint64_t Node::eco_sleep_ms() const {
    const auto now = board_.now();
    const auto config = settings(state_.profile);
    if (!state_.armed || fault_ || state_.role != Role::Tracker || config.seconds != 300 || config.gps_ms != 300000 ||
        window_end_ || response_.reply_to || next_report_ <= now + 25000) return 0;
    return next_report_ - now - 20000; // leave time for reboot and fresh GNSS reception
}
}  // namespace luna
