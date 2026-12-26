#include "node.hpp"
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
    int saves{};
    uint64_t now() override { return time; }
    bool stage(Role, const Key& k) override { return !fail_write && k == key(); }
    bool persist(Field f, uint64_t) override {
        if (f == Field::Profile) ++saves;
        return !fail_write;
    }
    bool start(Role role) override { started = true; listening = role == Role::Receiver; return true; }
    bool transmit(const Frame& f) override {
        CHECK(started);
        packets.push_back(f);
        return !fail_tx;
    }
    bool listen(bool on) override { listening = on; return true; }
    void usb(std::string_view line) override { lines.emplace_back(line); }
};

void input(Node& node, const std::string& line) {
    for (char c : line) node.input(c);
    node.input('\n');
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
    input(n, "LL1 ARM 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 ARMED 0123456789abcdef" && board.started);
    input(n, "LL1 HELLO 0123456789abcdef");
    CHECK(board.lines.back() == "LL1 READY 0123456789abcdef");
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
    Pair() {
        CHECK(t.begin() && r.begin());
        input(r, "LL1 HELLO 0123456789abcdef");
    }
    void tick(uint64_t ms) {
        tx.time = rx.time = ms;
        t.tick(gps);
        r.tick({});
    }
    void deliver() { r.receive(tx.packets.back(), -80, 72); }
    void command() { t.receive(rx.packets.back(), -87, 30); }
};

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
    CHECK(p.rx.lines.size() == 2 && p.rx.packets.empty());
    p.tick(1000);
    CHECK(!p.tx.listening);
    p.tick(10600);
    p.deliver();
    CHECK(p.rx.lines.back() == "LL1 S 0123456789abcdef 10 2 -80 72");
    // Reboots retain the high-water mark. No stale coordinates or nonce reuse.
    Node rx(p.rx, p.b), tx(p.tx, p.a);
    CHECK(tx.begin() && rx.begin());
    input(rx, "LL1 HELLO 0123456789abcdef");
    rx.receive(p.tx.packets.front(), -80, 72);
    rx.receive(p.tx.packets.back(), -80, 72);
    CHECK(p.rx.lines.size() == 4);
    p.tx.time += 600;
    tx.tick({});
    rx.receive(p.tx.packets.back(), -80, 72);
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
    CHECK(p.tx.packets.size() == 1 && !p.t.eco_sleep_ms());
    p.tick(1200); // ACK lost
    CHECK(p.tx.packets.size() == 2 && p.t.eco_sleep_ms() == 279500);
    p.tick(300700);
    p.deliver();
    p.tick(300800);
    CHECK(p.rx.packets.size() == 2);
    p.t.receive(p.rx.packets[0], -87, 30); // delayed command bound to previous window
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
    CHECK(q.r.fault() && q.rx.lines.size() == 1);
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
    provision();
    reports();
    active_and_query();
    lost_ack();
    failures();
}
