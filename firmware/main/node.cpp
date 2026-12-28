#include "node.hpp"
#include <algorithm>
#include <cstdio>

namespace luna {
namespace {
constexpr uint64_t reservation = 256;
constexpr uint64_t verification_ms = 15000;
constexpr unsigned max_attempts = 3;
constexpr unsigned intermittent_gps = 30000;

// One full expected period plus startup/turnaround margin, only while a handover is unresolved.
uint64_t dwell(Profile profile) { return period_ms(profile) + 6000; }

void usb_token(char (&token)[16], Profile p, bool unverified) {
    const auto s = settings(p);
    if (fast(p)) std::snprintf(token, sizeof token, "%c%u:%u:%u", unverified ? 'U' : 'M', s.gps_ms, s.radio_ms, s.sf);
    else if (static_cast<unsigned>(p) < custom_base) std::snprintf(token, sizeof token, "%u", s.radio_ms / 1000);
    else std::snprintf(token, sizeof token, "%u:%u:%u", s.gps_ms, s.radio_ms / 1000, s.sf);
}
}

bool Node::begin(const SleepPlan* resume) {
    if (!state_.armed) return true;
    sf_ = settings(state_.profile).sf;
    // The LL1 key label is a protocol constant shared with deployed images, not a product name.
    if ((state_.role != Role::Tracker && state_.role != Role::Receiver) ||
        !period_ms(state_.profile) || state_.received > max_counter || sent_ > max_counter ||
        (state_.candidate != Profile::None && (state_.role != Role::Receiver ||
          !period_ms(state_.candidate) || settings(state_.candidate).sf == sf_)) ||
        !mac(state_.master, "Luna Link v1 radio", radio_key_) || !board_.start(state_.role, sf_) ||
        !start_receiver()) {
        fault_ = true;
        return false;
    }
    const auto now = board_.now();
    allowed_at_ = now + timings(sf_).holdoff_ms;
    next_sample_ = next_report_ = allowed_at_;
    if (state_.role == Role::Tracker) {
        awaiting_fix_ = true;
        woke_at_ = now;
        if (!board_.listen(false)) {
            fault_ = true;
            return false;
        }
        const auto remaining = resume ? resume->remaining(state_.profile, board_.rtc_ms()) : 0;
        if (remaining) {
            acquisition_ = resume->acquisition;
            next_sample_ = next_report_ = std::max(allowed_at_, board_.now() + remaining);
            measuring_ = true;
        } else if (const auto g = settings(state_.profile).gps_ms; g >= intermittent_gps) {
            cold_until_ = now + std::min(g, Acquisition::cold);
        }
    }
    if (state_.candidate != Profile::None) {
        recovering_ = true;
        recovery_at_ = now;
        scan_at_ = now + dwell(state_.profile);
    }
    return true;
}

// A single committed NVS value contains both sides of a possible handover. Never
// overwrite the old listening hint with an unconfirmed target, even on USB loss.
bool Node::save(Profile current, Profile candidate) {
    if (state_.profile == current && state_.candidate == candidate) return true;
    const auto value = static_cast<unsigned>(current) | (static_cast<unsigned>(candidate) << 8);
    if (fast(current) || fast(candidate)) {
        if (!board_.persist(Field::Extension, value)) return false;
    } else {
        // On return to CFG1 first commit the complete legacy record. Retire the
        // override last, so a reset between writes still loads both old hints.
        if (!board_.persist(Field::Settings, value)) return false;
        if ((fast(state_.profile) || fast(state_.candidate)) && !board_.persist(Field::Extension, 0)) return false;
    }
    // A report from the previous profile must not undo new settings on the phone.
    if (state_.profile != current) telemetry_ = {};
    state_.profile = current;
    state_.candidate = candidate;
    return true;
}

bool Node::start_receiver() {
    // Only the USB-powered Receiver uses boosted gain. Keep T's command windows unchanged.
    return state_.role != Role::Receiver || (board_.boost_rx() && board_.listen(true));
}

bool Node::retune(unsigned sf) {
    if (sf == sf_) return true;
    if (!board_.tune(sf) || !start_receiver()) {
        fault_ = true;
        return false;
    }
    sf_ = sf;
    return true;
}

// Reserve BEFORE encryption. A reset skips the rest of the block, never reusing an IV.
bool Node::reserve() {
    if (sent_ != state_.reserved) return true;
    const auto end = std::min(max_counter, sent_ + reservation);
    if (end <= sent_ || !board_.persist(Field::Reserved, end)) {
        fault_ = true;
        return false;
    }
    state_.reserved = end;
    return true;
}

bool Node::send(Message& m, uint64_t deadline) {
    if (fault_ || !state_.armed || board_.now() < allowed_at_ || !reserve()) return false;
    m.counter = ++sent_;
    Frame bytes{};
    if (!seal(radio_key_, state_.role, m, bytes)) {
        fault_ = true;
        return false;
    }
    // A counter reservation can stall in flash. Burn this counter rather than
    // transmit into the next report. A zero result means no RF attempt.
    if (board_.now() >= deadline) {
        m.counter = 0;
        return false;
    }
    const auto started = board_.now();
    const auto result = board_.transmit(bytes, deadline);
    if (result == TxResult::Skipped) {
        // Unlike a missed deadline before transmit(), SPI staging left RX.
        if (state_.role == Role::Receiver && !board_.listen(true)) fault_ = true;
        m.counter = 0;
        return false;
    }
    // Account for the SF actually used, including commands, replies and failed attempts.
    const auto finished = board_.now();
    allowed_at_ = finished + timings(sf_).holdoff_ms;
    board_.stats.tx.record(finished - started);
    if (result != TxResult::Done) ++board_.stats.tx_errors;
    return result == TxResult::Done;
}

void Node::report(const Gnss& gps, bool sample) {
    Message m{Kind::Status, state_.profile};
    const auto now = board_.now();
    if (verifying_.command) m.kind = Kind::Configuring;
    else if (fast(m.profile) && !gps.verified(now, gps_target_ms())) m.kind = Kind::Unverified;
    else if (sample && gps.latest(now, m.fix) && m.fix.unix_ms > last_fix_) {
        m.kind = Kind::Position;
        last_fix_ = m.fix.unix_ms;
    }
    next_report_ = now + period_ms(m.profile);
    if (send(m)) {
        window_end_ = board_.now() + timings(sf_).window_ms;
        if (!board_.listen(true)) fault_ = true;
    } else if (!fault_ && !board_.listen(false)) fault_ = true;
}

void Node::fail_request() {
    if (request_.kind == Kind::Set) ++board_.stats.failed;
    finish_request("FAILED");
}

void Node::tick(const Gnss& gps) {
    if (fault_ || !state_.armed) return;
    if (state_.role == Role::Receiver) {
        receiver_tick(board_.now());
        if (!fault_) flush_result();
        if (!fault_ && !result_.expires) flush_report(); // control replies take priority
    } else tracker_tick(gps, board_.now());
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
            Message cmd{request_.kind, request_.desired, 0, request_.report};
            send(cmd, request_.window);
            if (!fault_ && cmd.counter) {
                ++request_.tries;
                request_.sent = cmd.counter;
                const bool verify = request_.kind != Kind::Probe && (fast(state_.profile) || fast(request_.desired));
                request_.due = board_.now() + timings(sf_).holdoff_ms + 900 + (verify ? verification_ms : 0);
                if (changing) {
                    scan_at_ = request_.due;
                    recovering_ = true;
                    recovery_at_ = board_.now();
                }
                if (!board_.listen(true)) fault_ = true;
            } else if (!fault_) {
                ++board_.stats.missed_slots;
                if (changing && !save(state_.profile)) fault_ = true;
            }
        } else ++board_.stats.missed_slots;
        request_.report = 0;
    }
}

unsigned Node::gps_target_ms() const {
    const auto p = verifying_.command ? verifying_.desired : state_.profile;
    return fast(p) ? settings(p).gps_ms : 1000;
}

bool Node::mark_restore(bool pending) {
    if (state_.restore == pending) return true;
    if (!board_.persist(Field::Restore, pending)) return false;
    state_.restore = pending;
    return true;
}

void Node::tracker_tick(const Gnss& gps, uint64_t now) {
    if (window_end_ && now >= window_end_) {
        window_end_ = 0;
        if (!board_.listen(false)) fault_ = true;
    }
    if (verifying_.command) {
        // Keep reporting on the old SF until a real stream proves the change.
        // A timeout restores the old target on the next UART poll, without a settings write.
        if (now >= verifying_.expires) {
            response_ = {Kind::Error, state_.profile, 0, verifying_.command};
            // Silence before the first UART command cannot have changed the
            // module. Don't strand an otherwise working legacy T in recovery.
            if (!fast(state_.profile) && !verifying_.previously_pending && !gps.needs_restore() &&
                !mark_restore(false)) fault_ = true;
            verifying_ = {};
        } else if (gps.verified(now, gps_target_ms())) {
            apply(verifying_.desired, verifying_.command);
            verifying_ = {};
        }
    }
    const auto config = settings(state_.profile);
    restoring_ = gps.needs_restore();
    if (!verifying_.command && !fast(state_.profile) && state_.restore && gps.verified(now, 1000)) {
        if (!mark_restore(false)) fault_ = true;
    }
    if (!gps_awake_ && (verifying_.command || config.gps_ms < intermittent_gps ||
                        now + acquisition_.lead_ms() >= next_sample_)) {
        if (!board_.gps_power(true)) fault_ = true;
        gps_awake_ = true;
        measuring_ = !verifying_.command;
        awaiting_fix_ = true;
        woke_at_ = now;
        first_fix_at_ = 0;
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
    Fix fix{};
    const bool fresh = gps_awake_ && gps.latest(now, fix) && fix.unix_ms > last_fix_;
    if (awaiting_fix_ && fresh) {
        board_.stats.fix.record(now - woke_at_);
        awaiting_fix_ = false;
        if (measuring_) first_fix_at_ = now;
    }
    const bool due = now >= next_report_;
    if (due && (response_.reply_to || board_.now() < allowed_at_)) return;
    // Only the very first long-period report may wait for a cold fix. A
    // shorter radio period still delivers status and opens command windows.
    if (due && !fresh && now < cold_until_ &&
        config.radio_ms >= std::min(config.gps_ms, Acquisition::cold)) return;
    // A flash write can outlast a GPS interval. Poll UART again before selecting
    // a fix if reservation took time; neither deadline nor sample is consumed.
    if (due && sent_ == state_.reserved && (!reserve() || board_.now() != now)) return;
    // A slow sample belongs to a report. Scheduler jitter must not consume
    // it on an idle tick just before the radio becomes eligible to send.
    const bool faster = config.gps_ms < config.radio_ms;
    const bool sample = now >= next_sample_ && (due || faster);
    if (due) report(gps, sample);
    if (sample) {
        if (!fresh && now < cold_until_) {
            next_sample_ = next_report_; // no first position yet; try the next scheduled report
        } else {
            if (config.gps_ms >= intermittent_gps && !verifying_.command) sample_done(now, fresh);
            cold_until_ = 0;
            // report() reads the clock again; a 1 ms boundary must not split
            // equal deadlines and disable deep sleep for this whole period.
            next_sample_ = config.gps_ms == config.radio_ms ? next_report_ : now + config.gps_ms;
            if (faster) next_sample_ = std::min(next_sample_, next_report_);
        }
    }
    // Never cut a UART change short, or cycle the module for a marginal saving.
    if (gps_awake_ && config.gps_ms >= intermittent_gps && !verifying_.command && !cold_until_ &&
        !restoring_ && !state_.restore && next_sample_ > board_.now() + acquisition_.lead_ms() + Acquisition::min_standby) {
        if (!board_.gps_power(false)) fault_ = true;
        gps_awake_ = false;
    }
}

void Node::sample_done(uint64_t now, bool fresh) {
    if (!fresh) {
        acquisition_.miss();
        continuous_fixes_ = 0;
    } else if (measuring_) {
        acquisition_.success((first_fix_at_ ? first_fix_at_ : now) - woke_at_);
        continuous_fixes_ = 0;
    } else if (!cold_until_ && ++continuous_fixes_ >= 4) {
        // If a miss forced continuous operation, retry the conservative lead
        // only after sustained recovery. Continuous fixes aren't wake samples.
        acquisition_ = {};
        continuous_fixes_ = 0;
    }
    measuring_ = false;
}

void Node::receive(const Frame& frame, int rssi, int snr10, uint64_t rx_done_ms) {
    if (fault_ || !state_.armed) return;
    const bool tracker = state_.role == Role::Tracker;
    const auto now = board_.now();
    const auto received_at = rx_done_ms == UINT64_MAX ? now : rx_done_ms;
    if (received_at > now) return;
    if (tracker && (!window_end_ || received_at >= window_end_ || verifying_.command || response_.reply_to)) return;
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
    else handle_report(m, rssi, snr10, received_at);
}

void Node::handle_command(const Message& m) {
    window_end_ = 0;
    if (!board_.listen(false)) {
        fault_ = true;
        return;
    }
    if (m.kind == Kind::Probe) {
        response_ = {Kind::Peer, state_.profile, 0, m.counter};
        return;
    }
    const auto desired = m.kind == Kind::Get ? state_.profile : m.profile;
    if (fast(desired) || fast(state_.profile)) {
        // Write ahead of UART side effects. An interrupted attempt may leave
        // the module at 115200 even when the committed settings are legacy.
        const bool previously_pending = state_.restore || restoring_;
        if (!mark_restore(true)) {
            response_ = {Kind::Error, state_.profile, 0, m.counter};
            return;
        }
        verifying_ = {desired, m.counter, board_.now() + verification_ms, previously_pending};
        return;
    }
    if (state_.restore || restoring_) {
        response_ = {Kind::Error, state_.profile, 0, m.counter};
        return;
    }
    apply(desired, m.counter);
}

// A successful SET (including a retry) describes measured and committed state.
void Node::apply(Profile desired, uint64_t command) {
    if (desired != state_.profile) {
        if (!save(desired)) {
            response_ = {Kind::Error, state_.profile, 0, command};
            return;
        }
        const auto config = settings(state_.profile);
        const auto now = board_.now();
        next_report_ = now + config.radio_ms;
        next_sample_ = now + std::min(config.gps_ms, config.radio_ms);
        cold_until_ = 0;
        measuring_ = false;
        continuous_fixes_ = 0;
        acquisition_ = {};
    }
    response_ = {Kind::Applied, state_.profile, 0, command};
}

void Node::handle_report(const Message& m, int rssi, int snr10, uint64_t received_at) {
    char token[16];
    const bool configuring = m.kind == Kind::Configuring;
    usb_token(token, m.profile, configuring || m.kind == Kind::Unverified);
    if (m.kind == Kind::Applied || m.kind == Kind::Error || m.kind == Kind::Peer) {
        if (!session_[0] || request_.sent != m.reply_to || received_at >= request_.expires) return;
        if (m.kind == Kind::Error && m.profile == state_.profile && settings(m.profile).sf == sf_) {
            // A matched refusal isn't a lost ACK. Give the old SF a full report
            // to confirm it; retain both hints until then in case a write tore.
            if (state_.candidate != Profile::None) scan_at_ = received_at + dwell(state_.profile);
            fail_request();
        } else if (request_.kind == Kind::Probe && m.kind == Kind::Peer && settings(m.profile).sf == sf_) {
            peer_cfg2_ = true;
            finish_request("PEER", "CFG2");
        } else if (m.kind != Kind::Applied || request_.kind == Kind::Probe ||
            (request_.kind == Kind::Set && m.profile != request_.desired) ||
            !save(m.profile) || !retune(settings(m.profile).sf)) {
            fail_request();
        } else {
            telemetry_.status = {}; // Drop provisional status, but retain a same-profile fix on GET.
            if (request_.kind == Kind::Set) ++board_.stats.applied;
            finish_request("APPLIED", token);
        }
        return;
    }
    // A real report resolves an interrupted handover even without a USB host.
    // It is not a substitute for an ACK to a specific command.
    if (settings(m.profile).sf != sf_) return;
    // A provisional report on the old SF must not discard the new listening hint.
    if (!configuring && !save(m.profile)) {
        fault_ = true;
        return;
    }
    if (!configuring && recovering_ && received_at >= recovery_at_) {
        board_.stats.recovery.record(received_at - recovery_at_);
        recovering_ = false;
    }
    if (!session_[0]) return;
    // Anchor deadlines before any flash or USB latency. Skip a missed slot.
    if (!configuring && request_.kind != Kind{} && request_.tries < max_attempts && received_at >= request_.due) {
        request_.report = m.counter;
        request_.due = received_at + timings(sf_).turnaround_ms;
        request_.window = received_at + timings(sf_).deadline_ms;
    }
    // A newer position supersedes both slots. A later status must not evict
    // a pending fix or overtake it (USB counters must strictly increase).
    const auto count = static_cast<unsigned long long>(m.counter);
    const bool newer = m.kind == Kind::Position &&
                       (received_at >= telemetry_.position.expires || m.fix.unix_ms > telemetry_.fix_ms);
    auto& line = newer ? telemetry_.position : telemetry_.status;
    int length;
    if (newer) {
        telemetry_.status = {};
        telemetry_.fix_ms = m.fix.unix_ms;
        length = std::snprintf(line.text, sizeof line.text, "LL1 P %s %s %llu %llu %d %d %d %d", session_, token,
                               count, static_cast<unsigned long long>(m.fix.unix_ms), static_cast<int>(m.fix.lat_e7),
                               static_cast<int>(m.fix.lon_e7), rssi, snr10);
    } else {
        length = std::snprintf(line.text, sizeof line.text, "LL1 S %s %s %llu %d %d", session_, token, count, rssi, snr10);
    }
    if (length <= 0 || static_cast<size_t>(length) >= sizeof line.text) {
        fault_ = true;
        return;
    }
    line.expires = received_at + std::min(2500u, 2 * period_ms(m.profile));
}

void Node::flush_report() {
    if (!telemetry_.position.expires && !telemetry_.status.expires) return;
    const auto now = board_.now();
    auto& position = telemetry_.position;
    if (position.expires) {
        if (now < position.expires && !board_.try_report(position.text)) return;
        position = {};
        telemetry_.fix_ms = 0;
    }
    auto& status = telemetry_.status;
    if (status.expires && (now >= status.expires || board_.try_report(status.text))) status = {};
}

unsigned Node::idle_ms() const {
    if (!state_.armed || fault_ || state_.role != Role::Tracker) return 2;
    const auto now = board_.now();
    auto due = std::max(next_report_, allowed_at_);
    if (window_end_) due = std::min(due, window_end_);
    if (response_.reply_to) due = std::min(due, allowed_at_);
    if (verifying_.command) due = std::min(due, verifying_.expires);
    if (!gps_awake_) due = std::min(due, next_sample_ - std::min<uint64_t>(next_sample_, acquisition_.lead_ms()));
    else if (settings(state_.profile).gps_ms < period_ms(state_.profile)) due = std::min(due, next_sample_);
    // Bound device discovery, UART freshness accounting and USB attach latency.
    const unsigned cap = !gps_awake_ ? 100 : gps_target_ms() < 1000 ? 10 : 50;
    if (due <= now && cold_until_ > now) return std::min<uint64_t>(cap, cold_until_ - now);
    return due <= now ? 1 : std::min<uint64_t>(cap, due - now);
}

uint64_t Node::deep_sleep_ms(SleepPlan& plan) const {
    if (!state_.armed || fault_ || state_.role != Role::Tracker || gps_awake_ || state_.restore ||
        window_end_ || verifying_.command || response_.reply_to || !SleepPlan::eligible(state_.profile) ||
        next_report_ != next_sample_) return 0;
    const auto now = board_.now();
    const auto lead = acquisition_.lead_ms() + SleepPlan::boot_guard;
    if (next_report_ <= now + lead + SleepPlan::min_sleep) return 0;
    plan = {state_.profile, acquisition_, board_.rtc_ms() + (next_report_ - now)};
    return next_report_ - now - lead;
}
}  // namespace luna
