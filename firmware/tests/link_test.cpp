#include "node.hpp"
#include "radio_rx.hpp"
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

namespace {
using namespace luna;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "link_test.cpp:%d: %s\n", __LINE__, #x); std::exit(1); } } while (false)

constexpr auto key_hex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
Key key() {
    Key k{};
    for (size_t i = 0; i < k.size(); ++i) k[i] = static_cast<uint8_t>(i);
    return k;
}
std::string as_hex(const auto& array) {
    std::string out;
    for (auto v : array) {
        char tmp[3];
        std::snprintf(tmp, sizeof tmp, "%02x", static_cast<unsigned>(v));
        out += tmp;
    }
    return out;
}

void codec() {
    Key radio{};
    CHECK(mac(key(), "Luna Link v1 radio", radio));
    Message m{Kind::Position, Profile::Walk, 1, 0, {-123456789, 12345678, 1800000000123}};
    Frame bytes{};
    CHECK(seal(radio, Role::Tracker, m, bytes));
    // Independently encoded with Python hmac, struct.pack('>BiiIH', ...) and cryptography AESGCM.
    CHECK(as_hex(bytes) == "1100000000000000016815d91e85d592188ac5032ef3c7dd1f24ad354448ef612c7b2e2ce174ca34");
    Message out{};
    CHECK(open(radio, Role::Tracker, bytes, out));
    CHECK(out.counter == 1 && out.kind == m.kind && out.profile == m.profile);
    CHECK(out.fix.lat_e7 == m.fix.lat_e7 && out.fix.lon_e7 == m.fix.lon_e7 && out.fix.unix_ms == m.fix.unix_ms);
    CHECK(!open(radio, Role::Receiver, bytes, out));
    CHECK(!open(key(), Role::Tracker, bytes, out));
    for (size_t i = 0; i < bytes.size(); ++i) {
        Frame damaged = bytes;
        damaged[i] ^= 1;
        CHECK(!open(radio, Role::Tracker, damaged, out));
    }
    CHECK(!seal(radio, Role::Receiver, m, bytes));
    m.fix.lat_e7 = 900000001;
    CHECK(!seal(radio, Role::Tracker, m, bytes));
    m.fix = {0, 0, 1800000000000};
    CHECK(!seal(radio, Role::Tracker, m, bytes));
    CHECK(!seal(radio, Role::Receiver, {Kind::Set, Profile::None, 42, 3}, bytes));
    CHECK(!seal(radio, Role::Receiver, {Kind::Get, Profile::None, 42, 0}, bytes));
    CHECK(!seal(radio, Role::Tracker, {Kind::Status, Profile::Walk, 0}, bytes));
}

struct Fake : Board {
    uint64_t time{};
    std::vector<std::string> lines;
    std::vector<Frame> packets;
    bool started{}, listening{}, fail_write{}, fail_tx{};
    int saves{}, credentials{};
    unsigned sf{};
    bool awake{true}, fail_settings{}, use_airtime{};
    unsigned stall{}, reserve_stall{}, boosts{};
    bool receiver{}, boosted{}, fail_boost{}, usb_busy{}, control_busy{};
    unsigned starts{};
    uint64_t legacy{}, extension{};
    std::vector<unsigned> sent_sf;
    bool save_wifi_password(std::string_view) override { ++credentials; return !fail_write; }
    uint64_t now() override { return time; }
    uint64_t rtc_ms() override { return time + rtc_offset; }
    uint64_t rtc_offset{};
    unsigned preparation{};
    bool stage(Role, const Key& k) override { return !fail_write && k == key(); }
    bool persist(Field f, uint64_t value) override {
        if (fail_write) return false;
        if (f == Field::Received) time += stall;
        if (f == Field::Reserved) time += reserve_stall;
        if (f == Field::Settings || f == Field::Extension) {
            if (fail_settings) return false;
            State test{Role::Receiver};
            CHECK((f == Field::Extension && !value) || load_settings(test, value, f == Field::Extension));
            (f == Field::Extension ? extension : legacy) = value;
            ++saves;
        }
        return true;
    }
    bool start(Role role, unsigned factor) override {
        started = true;
        receiver = role == Role::Receiver;
        return tune(factor);
    }
    bool tune(unsigned factor) override {
        sf = factor;
        listening = boosted = false;
        return true;
    }
    bool boost_rx() override {
        CHECK(started && receiver && !listening);
        ++boosts;
        boosted = !fail_boost;
        return boosted;
    }
    bool gps_power(bool on) override { awake = on; return true; }
    TxResult transmit(const Frame& f, uint64_t deadline) override {
        CHECK(started);
        time += preparation;
        listening = false;
        if (time >= deadline) return TxResult::Skipped;
        packets.push_back(f);
        sent_sf.push_back(sf);
        if (use_airtime) time += timings(sf).max_ms;
        return fail_tx ? TxResult::Failed : TxResult::Done;
    }
    bool listen(bool on) override {
        CHECK(!on || receiver == boosted);
        if (on) ++starts;
        listening = on;
        return true;
    }
    size_t control_capacity{128};
    bool usb(std::string_view line) override {
        if (control_busy || line.size() + 1 > control_capacity) return false;
        while (true) {
            const auto nl = line.find('\n');
            lines.emplace_back(line.substr(0, nl));
            if (nl == line.npos) return true;
            line.remove_prefix(nl + 1);
        }
    }
    bool try_report(std::string_view line) override {
        CHECK(receiver && listening && line.size() <= 126);
        return !usb_busy && usb(line);
    }
};

void input(Node& node, const std::string& line) {
    for (char c : line) node.input(c);
    node.input('\n');
}

void usb_service() {
    const std::string nonce = "1234567890abcdef";
    const std::string version = "LL1 VERSION " + nonce;
    const std::string update = "LL1 UPDATE " + nonce;
    for (bool keyed : {false, true}) {
        Fake board;
        State state;
        MaintenanceButton button;
        Node node(board, state, keyed ? &button : nullptr);
        CHECK(node.begin());
        const std::string build = keyed ? " 12345 1" : " 12345 0";
        for (auto line : {"LL1 VERSION 0000000000000000", "LL1 VERSION 1123456789abcdef ",
                          "LL1 VERSION 1234567890abcdeF", "LL1 VERSION abc", "LL1 VERSION 1234567890abcde\r"}) {
            input(node, line);
            CHECK(board.lines.back() == "LL1 ERROR");
        }
        input(node, version);
        CHECK(board.lines.back() == version + " N NEW" + build);
        input(node, update + " N 12345");
        CHECK(board.lines.back() == "LL1 ERROR");
        input(node, "LL1 STAGE " + nonce + " R " + key_hex); // VERSION did not grant setup access.
        CHECK(board.lines.back() == "LL1 ERROR" && state.role == Role::New);
        input(node, "LL1 INFO aaaaaaaaaaaaaaaa");
        input(node, version);
        input(node, std::string("LL1 STAGE aaaaaaaaaaaaaaaa R ") + key_hex);
        CHECK(board.lines.back() == "LL1 STAGED aaaaaaaaaaaaaaaa");
        input(node, version);
        CHECK(board.lines.back() == version + " R STAGED" + build);
        input(node, update + " R 12345");
        CHECK(board.lines.back() == "LL1 ERROR");
        input(node, "LL1 INFO aaaaaaaaaaaaaaaa");
        input(node, "LL1 ARM aaaaaaaaaaaaaaaa");
        input(node, "LL1 HELLO aaaaaaaaaaaaaaaa");
        input(node, version);
        CHECK(board.lines.back() == version + " R ARMED" + build);
        input(node, "LL1 GET aaaaaaaaaaaaaaaa");
        CHECK(board.lines.back() == "LL1 QUEUED aaaaaaaaaaaaaaaa");
        input(node, version);
        input(node, "LL1 SET aaaaaaaaaaaaaaaa 10"); // pending GET still owns this session
        CHECK(board.lines.back() == "LL1 ERROR");
        for (auto suffix : {" T 12345", " R 12346", " R 012345", " R 12345 ", " R", ""}) {
            input(node, update + suffix);
            CHECK(board.lines.back() == "LL1 ERROR");
        }
        input(node, update + " R 12345");
        CHECK(board.lines.back() == (keyed ? "LL1 WAIT " + nonce : "LL1 ERROR"));
        button.sample(false, 1);
        button.sample(true, 1000);
        node.input('x'); // Any pipelined input disarms the short gesture.
        CHECK(button.sample(false, 2000) == Activation::None);
        node.input('\n');
        input(node, update + " R 12345");
        button.sample(false, 2001);
        button.sample(true, 3000);
        CHECK(button.sample(false, 4000) == (keyed ? Activation::Usb : Activation::None));
        if (keyed) CHECK(button.nonce() == nonce);
        CHECK(board.saves == 0 && board.credentials == 0 && !node.fault());
    }
}

void provision() {
    Fake board;
    State state;
    Node n(board, state);
    CHECK(n.begin());
    n.tick({});
    CHECK(!board.started && board.packets.empty());
    input(n, "LL1 HELLO 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 ERROR");
    input(n, std::string(200, 'a') + "LL1 INFO 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 ERROR");
    input(n, "LL1 INFO 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 INFO 0123456789abcdef N NEW -");
    input(n, std::string("LL1 STAGE 1123456789abcdef R ") + key_hex);
    CHECK(state.role == Role::New);
    input(n, std::string("LL1 STAGE 0123456789abcdef R ") + key_hex);
    CHECK(board.lines.back() == "LL1 STAGED 0123456789abcdef" && !board.started);
    input(n, "LL1 INFO 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 INFO 0123456789abcdef R STAGED 75de808a0aacf75b83f1158ec2a4d3c2d60bd190f438a9a580d2bb27c32005d7");
    input(n, std::string("LL1 STAGE 0123456789abcdef T ") + key_hex);
    CHECK(board.lines.back() == "LL1 ERROR" && state.role == Role::Receiver);
    const std::string setup = "LL1 INFO 0123456789abcdef";
    const std::string wifi = "LL1 WIFI 0123456789abcdef ";
    const auto sample = std::string(15, 'a') + "B";
    input(n, wifi + sample); // STAGED: no password or radio changes
    CHECK(!board.credentials && !board.started);
    input(n, "LL1 ARM 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 ARMED 0123456789abcdef" && board.started);
    input(n, wifi + sample); // ARM consumed the setup nonce
    CHECK(!board.credentials);
    for (const auto& bad : {sample.substr(1), std::string(16, 'a'), sample + " ", sample + "!", std::string(48, 'x') + sample}) {
        input(n, setup);
        input(n, wifi + bad);
        CHECK(!board.credentials && board.lines.back() == "LL1 ERROR");
    }
    input(n, setup);
    input(n, wifi + sample);
    CHECK(board.lines.back() == "LL1 SAVED 0123456789abcdef" && board.credentials == 1);
    input(n, wifi + sample);
    CHECK(board.credentials == 1 && board.lines.back() == "LL1 ERROR");
    input(n, setup);
    board.fail_write = true;
    input(n, wifi + sample);
    CHECK(board.credentials == 2 && board.lines.back() == "LL1 ERROR");
    board.fail_write = false;
    input(n, "LL1 HELLO 0123456789abcdef");
    CHECK(board.lines[board.lines.size()-3] == "LL1 READY 0123456789abcdef");
    CHECK(board.lines[board.lines.size()-2] == "LL1 CAPS 0123456789abcdef CFG1");
    CHECK(board.lines.back() == "LL1 CAPS 0123456789abcdef CFG2");
    for (auto bad : {"200:1:7", "1000:0.2:7", "1000:1:8", "1000:3:10", "5000:2:7", "01000:1:7",
                     "1000:1:7 ", "1000:1:7:", "1000:1:17", "1000:1:7:8", "1000:1:", "1000:1:+7",
                     "1000:1:4294967303", "1000:200:7"}) {
        input(n, std::string("LL1 CONFIG 0123456789abcdef ") + bad);
        CHECK(board.lines.back() == "LL1 ERROR");
    }
    input(n, "LL1 SET 0123456789abcdef 60");
    CHECK(board.lines.back() == "LL1 ERROR");
    input(n, "LL1 GET 0123456789abcdef");
    board.time = 930000;
    n.tick({});
    CHECK(board.packets.empty() && board.lines.back() == "LL1 FAILED 0123456789abcdef");
}

struct Pair {
    Fake tx, rx;
    State a{Role::Tracker, key(), true}, b{Role::Receiver, key(), true};
    Node t{tx, a}, r{rx, b};
    Gnss gps;
    Pair(Profile initial = Profile::Walk) {
        a.profile = b.profile = initial;
        CHECK(t.begin() && r.begin());
        input(r, "LL1 HELLO 0123456789abcdef");
    }
    void tick(uint64_t ms) {
        tx.time = rx.time = ms;
        t.tick(gps);
        r.tick({});
    }
    void deliver() {
        CHECK(rx.sf == tx.sent_sf.back());
        r.receive(tx.packets.back(), -80, 72, rx.time);
        r.tick({});
    }
    void command() {
        CHECK(tx.sf == rx.sent_sf.back());
        t.receive(rx.packets.back(), -87, 30, tx.time);
    }
};

void receiver_gain() {
    Pair p;
    CHECK(p.rx.boosts == 1 && p.rx.listening && !p.tx.boosts);
    input(p.r, "LL1 CONFIG 0123456789abcdef 1000:5:9");
    p.tick(600);
    p.deliver();
    p.tick(700);
    p.command();
    p.tick(1200);
    p.deliver();
    CHECK(p.rx.sf == 9 && p.rx.boosts == 2 && p.rx.listening && !p.tx.boosts);

    Fake bad;
    bad.fail_boost = true;
    State state{Role::Receiver, key(), true};
    Node rx(bad, state);
    CHECK(!rx.begin() && rx.fault() && bad.boosts == 1 && !bad.listening);
    // A failed readback during handover cannot be reported as a successful change.
    input(p.r, "LL1 SET 0123456789abcdef 10");
    p.tick(5700);
    p.deliver();
    p.tick(5800);
    p.command();
    p.rx.fail_boost = true;
    p.tick(7740);
    p.deliver();
    CHECK(p.r.fault() && !p.rx.listening && p.rx.lines.back() == "LL1 FAILED 0123456789abcdef");
}

void reports() {
    Pair p;
    for (char c : std::string_view("$GNRMC,123519.125,A,4807.038,N,01131.000,E,022.4,084.4,290224,003.1,W,A,V*7B\n"))
        p.gps.feed(c, 500);
    p.tick(599);
    CHECK(p.tx.packets.empty());
    p.tick(600);
    CHECK(p.tx.packets.size() == 1 && p.tx.listening);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 P 0123456789abcdef 10 1 1709210119125 481173000 115166667 -80 72");
    p.deliver();
    CHECK(p.rx.lines.size() == 4 && p.rx.packets.empty());
    p.tick(1000);
    CHECK(!p.tx.listening);
    p.tick(10600);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 S 0123456789abcdef 10 2 -80 72");
    // Reboots retain the high-water mark. No stale coordinates or nonce reuse.
    Node rx(p.rx, p.b), tx(p.tx, p.a);
    CHECK(tx.begin() && rx.begin());
    input(rx, "LL1 HELLO 0123456789abcdef");
    rx.receive(p.tx.packets.front(), -80, 72, p.rx.time);
    rx.receive(p.tx.packets.back(), -80, 72, p.rx.time);
    CHECK(p.rx.lines.size() == 8);
    p.tx.time += 600;
    tx.tick({});
    rx.receive(p.tx.packets.back(), -80, 72, p.rx.time);
    rx.tick({});
    CHECK(p.rx.lines.back() == "LL1 S 0123456789abcdef 10 257 -80 72");
}

void active_and_query() {
    Pair p;
    input(p.r, "LL1 SET 0123456789abcdef 1");
    p.tick(600);
    p.deliver();
    p.tick(700);
    p.command();
    p.tick(1200);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 1");
    // The ACK also pays the holdoff, even with a one-second reporting interval.
    p.tick(1700);
    CHECK(p.tx.packets.size() == 2);
    p.tick(1800);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 S 0123456789abcdef 1 3 -80 72");
    input(p.r, "LL1 GET 0123456789abcdef");
    p.tick(2799);
    CHECK(p.tx.packets.size() == 3 && p.rx.packets.size() == 1);
    p.tick(2800);
    p.deliver();
    p.tick(2900);
    p.command();
    p.tick(3400);
    p.deliver();
    CHECK(p.tx.saves == 1 && p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 1");
}

void lost_ack() {
    Pair p;
    input(p.r, "LL1 SET 0123456789abcdef 300");
    p.tick(600);
    p.deliver();
    p.tick(699);
    CHECK(p.rx.packets.empty());
    p.tick(700);
    CHECK(p.rx.packets.size() == 1);
    p.command();
    CHECK(p.a.profile == Profile::Eco && p.tx.saves == 1);
    p.tick(1199);
    SleepPlan plan;
    CHECK(p.tx.packets.size() == 1 && !p.t.deep_sleep_ms(plan));
    p.tick(1200); // ACK lost
    CHECK(p.tx.packets.size() == 2 && p.t.deep_sleep_ms(plan) == 277500);
    p.tick(300700);
    p.deliver();
    p.tick(300800);
    CHECK(p.rx.packets.size() == 2);
    p.t.receive(p.rx.packets[0], -87, 30, p.tx.time); // delayed command bound to previous window
    CHECK(p.tx.listening);
    p.command();
    p.tick(301300);
    p.deliver();
    CHECK(p.tx.saves == 1 && p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 300");
    p.tick(600700);
    p.deliver();
    p.tick(600800);
    CHECK(p.rx.packets.size() == 2);
}

void slider_values() {
    unsigned valid = 0;
    for (unsigned raw = 1; raw < 256; ++raw) {
        const auto p = static_cast<Profile>(raw);
        if (!period_ms(p)) continue;
        if (!fast(p)) ++valid;
        CHECK(profile_for(settings(p)) == p);
    }
    CHECK(valid == 188);
    for (unsigned gps : gps_periods) for (unsigned radio : radio_periods) for (unsigned sf = 7; sf <= 10; ++sf) {
        const Settings s{gps, radio, sf};
        const auto p = profile_for(s);
        constexpr unsigned minimum[] = {1000, 2000, 3000, 5000};
        const bool ok = radio >= minimum[sf-7] && (gps % radio == 0 || radio % gps == 0);
        CHECK(bool(period_ms(p)) == ok);
        if (ok) CHECK(settings(p) == s && !fast(p));
    }
    for (unsigned raw = 244; raw <= 255; ++raw) {
        const auto p = static_cast<Profile>(raw);
        CHECK(fast(p) && period_ms(p) && profile_for(settings(p)) == p);
        CHECK(timings(settings(p).sf).airtime_us <= period_ms(p) * 80);
    }
    CHECK(profile_for({200, 200, 7}) == Profile::None);
    CHECK(profile_for({200, 200, 6}) == Profile::None);
    CHECK(profile_for({500, 200, 5}) == Profile::None);
}

void custom_settings() {
    Pair p;
    input(p.r, "LL1 CONFIG 0123456789abcdef 30000:10:10");
    CHECK(p.rx.lines.back() == "LL1 QUEUED 0123456789abcdef");
    p.tick(600);
    p.deliver();
    p.tick(700);
    CHECK(p.b.candidate == profile_for({30000, 10000, 10}));
    p.command();
    CHECK(p.tx.sf == 7 && p.rx.sf == 7);
    p.tick(1200);
    CHECK(p.tx.sent_sf.back() == 7 && p.tx.sf == 10 && p.rx.sf == 7);
    p.deliver();
    CHECK(p.rx.sf == 10 && p.b.profile == p.a.profile && p.b.candidate == Profile::None);
    CHECK(p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 30000:10:10");
    CHECK(p.tx.awake);
    p.tick(10700);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 S 0123456789abcdef 30000:10:10 3 -80 72");
    CHECK(p.tx.awake); // missed measurement: prefer continuous GPS over another short wake
    p.tick(11499);
    CHECK(p.tx.listening);
    p.tick(11500);
    CHECK(!p.tx.listening);
    p.tick(20702);
    CHECK(p.tx.awake);
    const auto sample = std::string_view("$GNRMC,123519.125,A,4807.038,N,01131.000,E,022.4,084.4,290224,003.1,W,A,V*7B\n");
    for (char c : sample) p.gps.feed(c, 30700);
    p.tick(30704);
    p.deliver();
    CHECK(p.rx.lines.back().starts_with("LL1 S ")); // a valid RMC between sample times is not due
    p.tick(40700); // accumulated timer drift: sample due, report not yet due
    for (char c : std::string_view("$GNRMC,123519.126,A,4807.038,N,01131.000,E,022.4,084.4,290224,003.1,W,A,V*78\n"))
        p.gps.feed(c, 40701);
    input(p.r, "LL1 SET 0123456789abcdef 1");
    p.tick(40706);
    p.deliver();
    CHECK(p.rx.lines.back().starts_with("LL1 P 0123456789abcdef 30000:10:10 "));
    p.tick(40806);
    p.command();
    p.tick(44425);
    CHECK(p.tx.sf == 10 && p.tx.awake);
    p.tick(44426); // SF10 reply at +3720 ms; cannot switch before it
    p.deliver();
    CHECK(p.rx.sf == 7 && p.tx.sf == 7 && p.tx.sent_sf.back() == 10);
    const auto sent = p.tx.packets.size();
    p.tick(48145);
    CHECK(p.tx.packets.size() == sent);
    p.tick(48146);
    CHECK(p.tx.packets.size() == sent + 1);
}

void handover() {
    Pair p;
    input(p.r, "LL1 CONFIG 0123456789abcdef 1000:5:9");
    p.tick(600);
    p.deliver();
    p.tick(700);
    p.command();
    p.tick(1200); // ACK lost; both still have their persisted settings
    CHECK(p.tx.sf == 9 && p.rx.sf == 7);
    p.tick(2200);
    CHECK(p.rx.sf == 9);
    p.tick(5700);
    p.deliver();
    CHECK(p.rx.lines.back().starts_with("LL1 S ") && p.b.candidate == Profile::None);
    p.tick(5800);
    p.command();
    p.tick(7740);
    p.deliver();
    CHECK(p.tx.saves == 1 && p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 1000:5:9");

    Pair dropped;
    input(dropped.r, "LL1 CONFIG 0123456789abcdef 1000:5:8");
    dropped.tick(600);
    dropped.deliver();
    dropped.tick(700); // command lost before reaching the tracker
    dropped.tick(2200);
    CHECK(dropped.rx.sf == 8);
    dropped.tick(10600); // missed while listening on the requested SF
    dropped.tick(13200);
    CHECK(dropped.rx.sf == 7);
    dropped.tick(20600);
    dropped.deliver();
    CHECK(dropped.b.candidate == Profile::None);
    dropped.tick(20700);
    dropped.command();
    dropped.tick(21200);
    // Receiver reboots before ACK. It must still be able to find the new SF.
    Node reboot(dropped.rx, dropped.b);
    CHECK(reboot.begin());
    CHECK(dropped.rx.sf == 7);
    dropped.rx.time += 16000;
    reboot.tick({});
    CHECK(dropped.rx.sf == 8);
    dropped.tx.time = dropped.rx.time;
    dropped.t.tick({});
    reboot.receive(dropped.tx.packets.back(), -80, 72, dropped.rx.time);
    CHECK(dropped.b.profile == dropped.a.profile && dropped.b.candidate == Profile::None);
    CHECK(dropped.rx.packets.size() == 2); // reboot does not repeat the write

    Pair refusal;
    input(refusal.r, "LL1 CONFIG 0123456789abcdef 1000:5:10");
    refusal.tick(600);
    refusal.deliver();
    refusal.rx.fail_settings = true;
    refusal.tick(700);
    CHECK(refusal.rx.packets.empty() && refusal.rx.lines.back() == "LL1 FAILED 0123456789abcdef");
}

constexpr auto fastest = profile_for({200, 200, 5});
constexpr auto fast_command = "LL1 CONFIG2 0123456789abcdef 200:200:5";
constexpr auto probe_command = "LL1 PROBE 0123456789abcdef";

void probe(Pair& p) {
    input(p.r, fast_command);
    CHECK(p.rx.lines.back() == "LL1 ERROR");
    input(p.r, probe_command);
    CHECK(p.rx.lines.back() == "LL1 QUEUED 0123456789abcdef");
    p.tick(600);
    p.deliver();
    p.tick(700);
    p.command();
    p.tick(1200);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 PEER 0123456789abcdef CFG2");
    CHECK(!p.tx.saves && !p.rx.saves);
}

void fast_request(Pair& p) {
    probe(p);
    for (auto bad : {"200:1:7", "200:200:6", "1000:1000:7", "0200:200:5", "M200:200:5", "200:200:5 "}) {
        input(p.r, std::string("LL1 CONFIG2 0123456789abcdef ") + bad);
        CHECK(p.rx.lines.back() == "LL1 ERROR");
    }
    input(p.r, "LL1 CONFIG 0123456789abcdef 200:1:7");
    CHECK(p.rx.lines.back() == "LL1 ERROR");
    input(p.r, fast_command);
    CHECK(p.rx.lines.back() == "LL1 QUEUED 0123456789abcdef");
    p.tick(1800);
    p.deliver();
    p.tick(1900);
    CHECK(p.b.candidate == fastest && p.rx.extension && !p.rx.legacy);
    p.command();
    CHECK(p.t.gps_target_ms() == 200 && p.a.profile == Profile::Active && !p.tx.saves);
}

void negotiation_and_failure() {
    Pair reset;
    probe(reset);
    input(reset.r, "LL1 HELLO 0123456789abcdef");
    input(reset.r, fast_command);
    CHECK(reset.rx.lines.back() == "LL1 ERROR");

    Pair old(Profile::Active);
    input(old.r, probe_command);
    for (unsigned i = 0; i < 3; ++i) {
        old.tick(600 + i * 2000);
        old.deliver();
        old.tick(700 + i * 2000); // deployed T does not understand PROBE
    }
    old.tick(6200);
    CHECK(old.rx.packets.size() == 3 && old.rx.lines.back() == "LL1 FAILED 0123456789abcdef");
    input(old.r, fast_command);
    CHECK(old.rx.lines.back() == "LL1 ERROR");
    input(old.r, "LL1 CONFIG 0123456789abcdef 1000:10:7");
    CHECK(old.rx.lines.back() == "LL1 QUEUED 0123456789abcdef");

    Pair p(Profile::Active);
    fast_request(p);
    for (unsigned now = 2800; now <= 16800; now += 1000) {
        p.tick(now); // No RMC: continue status without losing either listening hint.
        p.deliver();
        CHECK(p.rx.lines.back().starts_with("LL1 S 0123456789abcdef 1 "));
        CHECK(p.b.candidate == fastest && p.rx.sf == 7 && p.rx.packets.size() == 2);
    }
    p.tick(16900);
    CHECK(p.t.gps_target_ms() == 1000 && !p.tx.saves && !p.a.restore);
    p.tick(17400);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 FAILED 0123456789abcdef");
    p.tick(17800);
    p.tick(18000);
    p.deliver();
    CHECK(p.rx.sf == 7 && !p.rx.extension && p.b.profile == Profile::Active);
}

// A streaming L76K double. Only its output changes; Node must measure it via the real parser.
struct Stream : GnssPort {
    unsigned local = 9600, device = 9600, cadence = 1000;
    bool baud(unsigned rate) override { local = rate; return true; }
    bool write(std::string_view command) override {
        CHECK(local == device);
        if (command.starts_with("$PCAS01,")) device = command[8] == '5' ? 115200 : 9600;
        if (command.starts_with("$PCAS02,")) cadence = command[8] == '2' ? 200 : 1000;
        return true;
    }
    void poll(Pair& p, unsigned now) {
        if (now % cadence == 0 && local == device) {
            char body[96], suffix[8];
            std::snprintf(body, sizeof body, "GNRMC,1200%02u.%03u,A,4807.038,N,01131.000,E,,,290224,,,A",
                          now / 1000, now % 1000);
            unsigned checksum{};
            for (char c : std::string_view(body)) checksum ^= c;
            std::snprintf(suffix, sizeof suffix, "*%02X\n", checksum);
            for (char c : std::string("$") + body + suffix) p.gps.feed(c, now);
        }
        p.gps.poll(*this, now, p.t.gps_target_ms());
    }
};

void latest_after_flash() {
    Pair p(Profile::Active);
    Stream stream;
    stream.poll(p, 0);
    p.tx.reserve_stall = 500;
    p.tick(600); // first reservation overlaps a newer sentence
    CHECK(p.a.reserved == 256 && p.tx.time == 1100 && p.tx.packets.empty());
    stream.poll(p, 1000);
    p.tick(1102);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 P 0123456789abcdef 1 1 1709208001000 481173000 115166667 -80 72");
    p.tick(2101);
    CHECK(p.tx.packets.size() == 1); // no catch-up
    p.tick(2102);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 S 0123456789abcdef 1 2 -80 72");

    // At 5 Hz cross another reservation boundary. Re-evaluate the measured rate,
    // not just the coordinates: a flushed UART backlog cannot supply a position.
    Pair f(fastest);
    Stream rapid;
    for (unsigned now = 0; now <= 51374; now += 2) {
        rapid.poll(f, now);
        if (f.tx.packets.size() == 256) f.tx.reserve_stall = 300;
        f.tick(now);
    }
    CHECK(f.tx.packets.size() == 256 && f.a.reserved == 512 && f.tx.time == 51674);
    CHECK(f.gps.verified(51374, 200));
    f.gps.discard();
    f.tick(51676);
    f.deliver();
    CHECK(f.rx.lines.back() == "LL1 S 0123456789abcdef U200:200:5 257 -80 72");
    f.tick(51875);
    CHECK(f.tx.packets.size() == 257);
}

void latest_over_usb() {
    Pair p(fastest);
    Key radio{};
    CHECK(mac(key(), "Luna Link v1 radio", radio));
    auto offer = [&](unsigned counter, uint64_t stamp) {
        Frame frame{};
        Message m{stamp ? Kind::Position : Kind::Status, fastest, counter};
        if (stamp) m.fix = {123, 456, stamp};
        CHECK(seal(radio, Role::Tracker, m, frame));
        p.r.receive(frame, -80, 72, p.rx.time);
        p.r.tick({});
    };
    p.rx.usb_busy = true;
    for (unsigned i = 1; i <= 50; ++i) {
        p.rx.time = 200 * i;
        offer(i, 1709208000000 + p.rx.time);
        CHECK(p.b.received == i && p.rx.lines.size() == 3);
    }
    offer(49, 1709208010200); // late frame, even a newer timestamp cannot rescue the counter
    p.rx.time += 200;
    offer(51, 0); // status cannot displace or overtake the newest unsent position
    p.rx.usb_busy = false;
    p.r.tick({});
    CHECK(p.rx.lines.size() == 5);
    CHECK(p.rx.lines[3] == "LL1 P 0123456789abcdef M200:200:5 50 1709208010000 123 456 -80 72");
    CHECK(p.rx.lines[4] == "LL1 S 0123456789abcdef M200:200:5 51 -80 72");
    p.rx.usb_busy = true;
    p.rx.time += 200;
    offer(52, 1709208010400);
    p.rx.time += 200;
    offer(53, 1709208010000); // higher counter but regressed GNSS time
    p.rx.usb_busy = false;
    p.r.tick({});
    CHECK(p.rx.lines.size() == 7 && p.rx.lines[5].find(" 52 1709208010400 ") != std::string::npos);
    CHECK(p.rx.lines[6] == "LL1 S 0123456789abcdef M200:200:5 53 -80 72");
    p.rx.usb_busy = true;
    offer(54, 1709208010800);
    p.rx.time += 400;
    p.rx.usb_busy = false;
    p.r.tick({});
    CHECK(p.rx.lines.size() == 7); // expired at 2T
    p.rx.usb_busy = true;
    offer(55, 1709208011000);
    input(p.r, "LL1 HELLO 1234567890abcdef");
    p.rx.usb_busy = false;
    p.r.tick({});
    CHECK(p.rx.lines.size() == 10 && p.rx.lines.back() == "LL1 CAPS 1234567890abcdef CFG2");
    p.rx.usb_busy = true;
    offer(56, 1709208011200);
    input(p.r, "LL1 INFO 1234567890abcdef");
    p.rx.usb_busy = false;
    p.r.tick({});
    CHECK(p.rx.lines.size() == 11 && p.rx.lines.back().starts_with("LL1 INFO "));
}

void command_during_backpressure() {
    Pair p;
    Stream stream;
    stream.poll(p, 0);
    input(p.r, "LL1 SET 0123456789abcdef 1");
    p.rx.usb_busy = true;
    p.tick(600);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 QUEUED 0123456789abcdef");
    p.tick(700);
    p.command();
    p.tick(1200);
    p.deliver();
    p.rx.usb_busy = false;
    p.tick(1202);
    CHECK(p.rx.lines.size() == 5 && p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 1");
    stream.poll(p, 1000);
    p.tick(1800);
    p.deliver();
    CHECK(p.rx.lines.back().starts_with("LL1 P 0123456789abcdef 1 3 "));

    Pair read;
    stream.poll(read, 0);
    input(read.r, "LL1 GET 0123456789abcdef");
    read.rx.usb_busy = true;
    read.tick(600);
    read.deliver();
    read.tick(700);
    read.command();
    read.tick(1200);
    read.deliver();
    CHECK(read.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 10");
    read.rx.usb_busy = false;
    read.tick(1202);
    CHECK(read.rx.lines.back().starts_with("LL1 P 0123456789abcdef 10 1 "));
    // Long-period reports still expire after 2.5 seconds, not two walk periods.
    read.rx.usb_busy = true;
    read.tick(10600);
    read.deliver();
    read.rx.usb_busy = false;
    read.tick(13100);
    CHECK(read.rx.lines.size() == 6);
}

void fast_transition(bool lose_ack) {
    Pair p(Profile::Active);
    fast_request(p);
    Stream stream;
    bool pending = false, switched = false;
    for (unsigned now = 1900; now <= 6000; now += 2) {
        stream.poll(p, now);
        const auto count = p.tx.packets.size();
        p.tick(now);
        if (count == p.tx.packets.size()) continue;
        if (p.tx.sf == 7) {
            p.deliver();
            CHECK(p.b.candidate == fastest && p.rx.lines.back().starts_with("LL1 S "));
            pending = true;
        } else {
            CHECK(p.tx.sf == 5 && p.tx.sent_sf.back() == 7 && !p.tx.legacy);
            CHECK(p.tx.extension == static_cast<unsigned>(fastest) && p.gps.verified(now, 200));
            if (!lose_ack) p.deliver();
            switched = true;
            break;
        }
    }
    CHECK(pending && switched);
    if (lose_ack) {
        // Both crash after the switch. No USB request survives; both listening hints must.
        State tx{Role::Tracker, key(), true}, rx{Role::Receiver, key(), true};
        tx.reserved = p.a.reserved;
        tx.received = p.a.received;
        rx.reserved = p.b.reserved;
        rx.received = p.b.received;
        CHECK(load_settings(tx, p.tx.extension, true) && load_settings(rx, p.rx.extension, true));
        Node t(p.tx, tx), r(p.rx, rx);
        CHECK(t.begin() && r.begin() && p.tx.sf == 5 && p.rx.sf == 7);
        input(r, "LL1 HELLO 0123456789abcdef");
        p.tx.time += 7000;
        p.rx.time = p.tx.time;
        r.tick({});
        t.tick({});
        CHECK(p.rx.sf == 5);
        r.receive(p.tx.packets.back(), -80, 72, p.rx.time);
        r.tick({});
        CHECK(rx.candidate == Profile::None && rx.profile == fastest);
        CHECK(p.rx.lines.back().starts_with("LL1 S 0123456789abcdef U200:200:5 "));
        return;
    }
    CHECK(p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef M200:200:5");
    CHECK(p.rx.sf == 5 && p.b.candidate == Profile::None && p.b.profile == fastest);
    // Roll back to a legacy profile. No ACK until 1 Hz at 9600 is measured.
    input(p.r, "LL1 SET 0123456789abcdef 10");
    bool commanded = false;
    for (unsigned now = p.tx.time + 2; now < 19000; now += 2) {
        stream.poll(p, now);
        const auto reports = p.tx.packets.size(), commands = p.rx.packets.size();
        p.tick(now);
        if (commands != p.rx.packets.size()) {
            p.command();
            CHECK(p.t.gps_target_ms() == 1000 && p.tx.sf == 5);
            commanded = true;
        }
        if (reports == p.tx.packets.size()) continue;
        p.deliver();
        if (!commanded) CHECK(p.rx.lines.back().starts_with("LL1 P 0123456789abcdef M200:200:5 "));
        if (p.rx.sf == 7) break;
    }
    CHECK(commanded && p.rx.lines.back() == "LL1 APPLIED 0123456789abcdef 10");
    CHECK(stream.device == 9600 && stream.cadence == 1000 && p.tx.sf == 7 && p.rx.sf == 7);
    CHECK(!p.tx.extension && !p.rx.extension && p.tx.legacy == 2 && p.rx.legacy == 2);
}

void fast_timing() {
    State s{Role::Tracker};
    CHECK(!load_settings(s, 249, false) && !load_settings(s, 1, true));
    CHECK(!load_settings(s, 1 | (249 << 8), true)); // no T candidate
    CHECK(!load_settings(s, 0x10000 + 249, true));
    for (auto spec : fast_settings) {
        Pair p(profile_for(spec));
        p.tx.use_airtime = true;
        const auto start = timings(spec.sf).holdoff_ms;
        for (unsigned i = 0; i < 20; ++i) {
            const auto time = start + i * spec.radio_ms;
            p.tick(time - 1);
            CHECK(p.tx.packets.size() == i);
            p.tick(time);
            CHECK(p.tx.packets.size() == i + 1 && p.tx.listening);
            p.rx.time = p.tx.time;
            p.deliver();
            CHECK(p.rx.lines.back().starts_with("LL1 S 0123456789abcdef U"));
        }
    }
    Pair p(fastest);
    p.tx.use_airtime = p.rx.use_airtime = true;
    input(p.r, probe_command);
    p.tick(173); // through 188
    p.rx.time = p.tx.time;
    p.rx.stall = 100;
    p.deliver();
    p.tick(288); // already too late after flash stall, skip the opportunity
    CHECK(p.rx.packets.empty());
    p.tick(373);
    p.rx.time = p.tx.time;
    p.rx.stall = 0;
    p.deliver();
    p.tick(432);
    CHECK(p.rx.packets.empty());
    p.tick(433); // 45 ms turnaround + 15 ms command
    CHECK(p.rx.packets.size() == 1 && p.rx.time == 448);
    p.tx.time = p.rx.time;
    p.command();
    p.tick(560);
    CHECK(p.tx.packets.size() == 2);
    p.tick(561); // first legal ACK start after 173 ms off
    p.rx.time = p.tx.time;
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 PEER 0123456789abcdef CFG2");
    p.tick(748);
    CHECK(p.tx.packets.size() == 3);
    p.tick(749);
    CHECK(p.tx.packets.size() == 4); // ACK deferred the report, no burst
}

// Each stamp is synthetic elapsed time since noon UTC, even over reboots.
void position(Gnss& gps, uint64_t now, unsigned elapsed) {
    char line[96];
    const int n = std::snprintf(line, sizeof line, "$GNRMC,12%02u%02u.%03u,A,4807.038,N,01131.000,E,,,290224,,,A",
                                elapsed / 60000, elapsed / 1000 % 60, elapsed % 1000);
    unsigned crc{};
    for (int i = 1; i < n; ++i) crc ^= line[i];
    std::snprintf(line + n, sizeof(line) - n, "*%02X\n", crc);
    for (char c : std::string_view(line)) gps.feed(c, now);
}

void cold_start() {
    SleepPlan plan;
    Pair slow(profile_for({300000, 300000, 7}));
    for (auto now : {600, 650, 20000, 44999}) {
        slow.tick(now);
        CHECK(slow.tx.awake && slow.tx.packets.empty() && !slow.t.deep_sleep_ms(plan));
    }
    slow.tick(45000);
    slow.deliver();
    CHECK(slow.rx.lines.back().starts_with("LL1 S ") && !slow.tx.awake && slow.tx.listening);
    CHECK(!slow.t.deep_sleep_ms(plan));
    slow.tick(45400);
    CHECK(slow.t.deep_sleep_ms(plan) == 252600 && plan.acquisition.lead_ms() == 45000);
    CHECK(!slow.r.deep_sleep_ms(plan));

    Pair found(profile_for({60000, 60000, 9}));
    found.tick(20000);
    position(found.gps, 32100, 32100);
    found.tick(32100);
    found.deliver();
    CHECK(found.rx.lines.back().starts_with("LL1 P ") && !found.tx.awake);
    found.tick(32699);
    CHECK(found.t.idle_ms() == 1 && !found.t.deep_sleep_ms(plan));
    found.tick(32700);
    CHECK(found.t.deep_sleep_ms(plan) == 37400);

    Pair unequal(profile_for({300000, 60000, 7}));
    unequal.tick(600);
    CHECK(unequal.tx.awake && unequal.tx.packets.empty());
    position(unequal.gps, 37000, 37000);
    unequal.tick(37000);
    unequal.deliver();
    CHECK(unequal.rx.lines.back().starts_with("LL1 P ") && !unequal.tx.awake);

    Pair frequent(profile_for({60000, 10000, 7}));
    for (unsigned now : {600, 10600, 20600, 30600}) {
        if (now == 30600) position(frequent.gps, now, now);
        frequent.tick(now);
        frequent.deliver();
        CHECK(frequent.rx.lines.back().starts_with(now == 30600 ? "LL1 P " : "LL1 S "));
        CHECK(frequent.tx.awake == (now != 30600));
        frequent.tick(now + 400);
        CHECK(!frequent.t.deep_sleep_ms(plan));
    }
    frequent.tick(40600);
    frequent.deliver();
    CHECK(!frequent.tx.awake && frequent.rx.lines.back().starts_with("LL1 S "));
}

void adaptive_wake() {
    Pair p(profile_for({60000, 60000, 7}));
    SleepPlan plan;
    position(p.gps, 600, 600);
    p.tick(600);
    p.deliver();
    CHECK(!p.tx.awake);
    unsigned due = 600;
    for (unsigned cycle = 0; cycle < 5; ++cycle) {
        p.tick(due + 400);
        CHECK(p.t.deep_sleep_ms(plan) != 0);
        const auto lead = cycle < 4 ? 20000u : 8000u;
        CHECK(plan.acquisition.lead_ms() == lead);
        due += 60000;
        const unsigned wake = due - lead;
        p.tick(wake - 1);
        CHECK(!p.tx.awake && p.t.idle_ms() == 1);
        p.tick(wake);
        CHECK(p.tx.awake && !p.t.deep_sleep_ms(plan));
        p.gps.reset();
        if (cycle < 4) {
            position(p.gps, wake + 6000, wake + 6000);
            p.tick(wake + 6000);
            position(p.gps, due, due);
        }
        p.tick(due);
        p.deliver();
        CHECK(p.rx.lines.back().starts_with(cycle < 4 ? "LL1 P " : "LL1 S "));
    }
    p.tick(due + 400);
    CHECK(!p.t.deep_sleep_ms(plan)); // after a miss at 8 s, allow 45 s, too little idle for reboot
    p.tick(due + 14999);
    CHECK(!p.tx.awake);
    p.tick(due + 15000);
    CHECK(p.tx.awake);
    p.tick(due += 60000);
    CHECK(p.tx.awake); // sustained loss: continuous at 60 s
    for (unsigned i = 0; i < 4; ++i) {
        due += 60000;
        position(p.gps, due, due);
        p.tick(due);
    }
    CHECK(!p.tx.awake && p.tx.packets.size() == 11);
}

void timer_reboot() {
    // Crossing a millisecond between tick() and report() must not split an equal pair.
    struct Jitter : Fake {
        bool advance{};
        uint64_t now() override { return advance ? time++ : time; }
    } clock;
    State equal{Role::Tracker, key(), true, profile_for({60000, 60000, 7})};
    Node sender(clock, equal);
    CHECK(sender.begin());
    Gnss sample;
    position(sample, 5000, 5000);
    clock.time = 5000;
    clock.advance = true;
    sender.tick(sample); // reserve
    sender.tick(sample);
    clock.time += 500;
    sender.tick(sample);
    SleepPlan jitter;
    CHECK(sender.deep_sleep_ms(jitter) > 30000);

    for (unsigned period : {60000u, 300000u}) {
        for (auto sf : {7u, 10u}) {
            const auto code = profile_for({period, period, sf});
            SleepPlan plan;
            State state{Role::Tracker, key(), true, code};
            uint64_t rtc = 0, due = 4000;
            for (unsigned cycle = 0; cycle < 6; ++cycle) {
                Fake tx;
                Gnss gps;
                Node node(tx, state);
                tx.rtc_offset = rtc;
                CHECK(node.begin(cycle ? &plan : nullptr));
                if (cycle) {
                    position(gps, 6000, rtc + 6000);
                    tx.time = 6000;
                    node.tick(gps);
                }
                tx.time = due - rtc - 1;
                node.tick(gps);
                CHECK(tx.packets.empty());
                position(gps, ++tx.time, due);
                node.tick(gps);
                CHECK(tx.packets.size() == 1 && !tx.awake && tx.listening);
                CHECK(state.reserved == (cycle + 1) * 256 && !node.deep_sleep_ms(plan));
                tx.time += timings(sf).window_ms;
                node.tick(gps);
                const auto nap = node.deep_sleep_ms(plan);
                CHECK(nap > 30000 && plan.report_rtc_ms == due + period);
                CHECK(plan.acquisition.lead_ms() == (cycle < 4 ? 20000 : 8000));
                rtc = tx.rtc_ms() + nap + 700; // timer plus simulated boot latency
                due += period;
                CHECK(plan.remaining(code, rtc) == due - rtc);
                CHECK(!plan.remaining(Profile::Walk, rtc) && !plan.remaining(code, due + 1));
                auto corrupt = plan;
                corrupt.acquisition.leads[0] = 0;
                CHECK(!corrupt.remaining(code, rtc));
            }
        }
    }
}

void deadlines() {
    // Sweep all 200 valid settings using only the scheduler's own idle deadlines,
    // including the no-fix path. No skipped TX, burst, shortened window or early sleep.
    unsigned checked{};
    for (unsigned raw = 1; raw < 256; ++raw) {
        const auto code = static_cast<Profile>(raw);
        const auto s = settings(code);
        if (!s.radio_ms) continue;
        Pair p(code);
        const auto spec = timings(s.sf);
        p.tx.use_airtime = true;
        const auto cold = std::min(s.gps_ms, 45000u);
        uint64_t due = s.gps_ms >= 30000 && s.radio_ms >= cold ? cold : spec.holdoff_ms;
        uint64_t window_end{};
        while (p.tx.packets.size() < 3) {
            const auto now = p.tx.time;
            const auto sent = p.tx.packets.size();
            p.t.tick(p.gps);
            CHECK(!p.t.fault() && now <= due);
            if (sent != p.tx.packets.size()) {
                CHECK(now == due && p.tx.listening);
                due += s.radio_ms;
                window_end = p.tx.time + spec.window_ms;
            }
            CHECK((p.tx.time < window_end) == p.tx.listening);
            if (s.gps_ms <= 10000) CHECK(p.tx.awake);
            const auto idle = p.t.idle_ms();
            CHECK(idle && idle <= 100);
            p.tx.time += idle;
        }
        ++checked;
    }
    CHECK(checked == 200);
}

void refusal_and_delays() {
    Pair p(profile_for({200, 10000, 7}));
    p.tx.use_airtime = p.rx.use_airtime = true;
    input(p.r, "LL1 CONFIG 0123456789abcdef 1000:300:8");
    auto deliver = [&](unsigned now) { p.tick(now); p.rx.time = p.tx.time; p.deliver(); };
    deliver(600);
    p.tick(750);
    p.tx.time = p.rx.time;
    p.command();
    deliver(10600);
    deliver(15800);
    CHECK(p.rx.lines.back().starts_with("LL1 FAILED ") && p.b.candidate != Profile::None);
    p.tick(17300);
    CHECK(p.rx.sf == 7);
    deliver(20600);
    CHECK(p.b.candidate == Profile::None && p.rx.lines.back().starts_with("LL1 S "));

    Pair stalled(fastest);
    input(stalled.r, probe_command);
    stalled.tick(173);
    stalled.deliver();
    stalled.rx.reserve_stall = 100; // expires before SPI; RX can already have a pending IRQ
    stalled.tick(218);
    CHECK(stalled.rx.packets.empty() && stalled.rx.listening && stalled.rx.starts == 1);
    CHECK(stalled.rx.stats.missed_slots == 1);

    Pair late(fastest);
    input(late.r, probe_command);
    late.tick(173);
    late.rx.time = 288;
    late.r.receive(late.tx.packets.back(), -80, 72, 188); // service 100 ms after DIO1
    late.r.tick({});
    late.tick(333);
    CHECK(late.rx.packets.empty());
    late.tick(373);
    late.deliver();
    late.rx.preparation = 46; // miss even if the task was on time
    late.tick(418);
    CHECK(late.rx.packets.empty() && late.rx.listening && late.rx.starts == 2);
    late.rx.preparation = 0;
    late.tick(573);
    late.deliver();
    late.tick(618);
    CHECK(late.rx.packets.size() == 1);
}

void restore_guard() {
    Pair p(Profile::Active);
    fast_request(p);
    Stream stream;
    stream.poll(p, 2000);
    stream.poll(p, 2150);
    stream.poll(p, 2300);
    CHECK(stream.local == 115200 && p.a.restore);
    p.tick(16900); // timeout, factory baud not yet confirmed
    p.deliver();
    CHECK(p.rx.lines.back().starts_with("LL1 FAILED "));
    input(p.r, "LL1 CONFIG 0123456789abcdef 1000:10:7");
    p.tick(17500);
    p.deliver();
    p.tick(17600);
    p.command();
    p.tick(18100);
    p.deliver();
    CHECK(p.rx.lines.back().starts_with("LL1 FAILED ") && p.a.restore && p.a.profile == Profile::Active);
    // After a reboot the NVS marker is sufficient even with a clean parser.
    Node reboot(p.tx, p.a);
    CHECK(reboot.begin());
    Gnss gps;
    for (unsigned now : {19000, 20000, 21000}) {
        position(gps, now, now);
        p.tx.time = now;
        reboot.tick(gps);
        CHECK(p.a.restore == (now < 21000));
    }
}

void continuous_rx() {
    Pair p(fastest);
    p.tick(173);
    p.tick(373);
    p.tick(573);
    struct Radio {
        Pair& pair;
        unsigned reads{};
        int error{};
        size_t getPacketLength() const { return Frame{}.size(); }
        int readData(uint8_t* out, size_t size) {
            CHECK(size == Frame{}.size());
            if (error) return error;
            const auto& bytes = pair.tx.packets.at(reads++);
            std::copy(bytes.begin(), bytes.end(), out);
            return 0;
        }
        int getRSSI() const { return -85; }
        float getSNR() const { return 7.5f; }
    } radio{p};
    p.rx.time = 188;
    p.rx.stall = 203;
    auto edge = [&] { return 188 + radio.reads * 200; };
    auto ready = [&] { return p.rx.listening && radio.reads < 3 && p.rx.time >= edge(); };
    // While persisting the first frame a second DIO1 edge occurs. A third
    // is waiting by the second commit. Bound the pass without rearming RX.
    CHECK(drain_radio(p.r, p.rx, radio, ready, edge));
    CHECK(p.b.received == 2 && p.rx.starts == 1 && ready());
    p.rx.stall = 0;
    CHECK(drain_radio(p.r, p.rx, radio, ready, edge));
    p.r.tick({});
    CHECK(p.b.received == 3 && p.rx.starts == 1 && !ready());
    CHECK(p.rx.lines.back().ends_with(" 3 -85 75"));
    radio.error = -1;
    CHECK(drain_radio(p.r, p.rx, radio, [] { return true; }, edge));
    CHECK(p.b.received == 3 && p.rx.starts == 2);
    radio.error = 0;
    CHECK(drain_radio(p.r, p.rx, radio, [] { return true; }, [] { return 0u; }));
    CHECK(radio.reads == 3 && p.rx.starts == 3);
}

void busy_control() {
    Pair partial;
    partial.rx.control_capacity = 40; // enough for READY alone, not READY and both CAPS
    input(partial.r, "LL1 HELLO 1234567890abcdef");
    CHECK(partial.rx.lines.size() == 4 && partial.rx.lines.back() == "LL1 ERROR");
    input(partial.r, "LL1 GET 1234567890abcdef");
    CHECK(partial.rx.lines.back() == "LL1 ERROR");

    Pair p;
    p.rx.control_busy = true;
    input(p.r, "LL1 CONFIG 0123456789abcdef 1000:5:9");
    p.rx.control_busy = false;
    p.tick(600);
    p.deliver();
    p.tick(700);
    CHECK(p.rx.stats.refused_usb == 1 && p.rx.packets.empty() && p.b.candidate == Profile::None);
    input(p.r, "LL1 SET 0123456789abcdef 1");
    CHECK(p.rx.lines.back().starts_with("LL1 QUEUED "));
    p.tick(10600);
    p.deliver();
    p.tick(10700);
    p.command();
    p.rx.control_busy = true;
    p.tick(11200);
    p.deliver();
    p.tick(11800);
    p.deliver();
    CHECK(p.rx.stats.applied == 1 && p.rx.packets.size() == 1);
    const auto count = p.rx.lines.size();
    p.rx.control_busy = false;
    p.tick(11802);
    CHECK(p.rx.lines.size() == count + 2 && p.rx.lines[count] == "LL1 APPLIED 0123456789abcdef 1");
    CHECK(p.rx.lines.back().starts_with("LL1 S "));
    p.tick(11804);
    CHECK(p.rx.lines.size() == count + 2);

    for (bool reset : {true, false}) {
        Pair q;
        input(q.r, probe_command);
        q.tick(600);
        q.deliver();
        q.tick(700);
        q.command();
        q.rx.control_busy = true;
        q.tick(1200);
        q.deliver();
        q.rx.control_busy = false;
        if (reset) input(q.r, "LL1 HELLO 1234567890abcdef");
        q.tick(reset ? 1202 : 3700);
        CHECK(q.rx.stats.expired_usb == (reset ? 0u : 1u));
        for (const auto& line : q.rx.lines) CHECK(!line.starts_with("LL1 PEER "));
        input(q.r, fast_command);
        CHECK(q.rx.lines.back() == "LL1 ERROR");
    }
}

void diagnostics() {
    Pair p;
    const auto query = std::string("LL1 STATS 1234567890abcdef ");
    p.tx.use_airtime = true;
    position(p.gps, 600, 600);
    p.tick(600);
    input(p.t, query + "GNSS");
    CHECK(p.tx.lines.back() == query + "GNSS 1 600 600 0");
    input(p.t, query + "TX");
    CHECK(p.tx.lines.back() == query + "TX 1 50 50 0");
    input(p.r, "LL1 GET 0123456789abcdef");
    input(p.r, query + "LINK");
    CHECK(p.rx.lines.back() == query + "LINK 0 0 0 0 0");
    input(p.r, query + "UNKNOWN");
    CHECK(p.rx.lines.back() == "LL1 ERROR");
    p.rx.time = p.tx.time;
    p.deliver();
    p.tick(750);
    CHECK(p.rx.packets.size() == 1 && p.tx.packets.size() == 1); // GET not cancelled
}

void failures() {
    Pair failed_tx;
    failed_tx.tx.fail_tx = true;
    failed_tx.tick(600);
    CHECK(!failed_tx.tx.listening && !failed_tx.t.fault());
    failed_tx.tx.fail_tx = false;
    failed_tx.tick(10600);
    failed_tx.deliver();
    CHECK(failed_tx.rx.lines.back() == "LL1 S 0123456789abcdef 10 2 -80 72");
    Pair p;
    p.tx.fail_write = true;
    p.tick(600);
    CHECK(p.t.fault() && p.tx.packets.empty());
    Pair q;
    q.tick(600);
    q.rx.fail_write = true;
    q.deliver();
    CHECK(q.r.fault() && q.rx.lines.size() == 3);
    Pair exhausted;
    exhausted.a.reserved = max_counter;
    Node last(exhausted.tx, exhausted.a);
    CHECK(last.begin());
    exhausted.tx.time = 1000;
    last.tick({});
    CHECK(last.fault() && exhausted.tx.packets.empty());
    Pair lost;
    input(lost.r, "LL1 GET 0123456789abcdef");
    for (unsigned i = 0; i < 3; ++i) {
        lost.tick(600 + i * 10000);
        lost.deliver();
        lost.tick(700 + i * 10000);
        lost.tick(1000 + i * 10000);
        lost.command(); // Too late: the receiver window is closed.
    }
    lost.tick(22200);
    CHECK(lost.tx.packets.size() == 3 && lost.rx.packets.size() == 3);
    CHECK(lost.rx.lines.back() == "LL1 FAILED 0123456789abcdef");
}
}  // namespace

int main() {
    codec();
    usb_service();
    provision();
    receiver_gain();
    latest_after_flash();
    latest_over_usb();
    command_during_backpressure();
    reports();
    active_and_query();
    lost_ack();
    slider_values();
    custom_settings();
    handover();
    negotiation_and_failure();
    fast_timing();
    fast_transition(false);
    fast_transition(true);
    cold_start();
    adaptive_wake();
    timer_reboot();
    deadlines();
    refusal_and_delays();
    restore_guard();
    continuous_rx();
    busy_control();
    diagnostics();
    failures();
}
