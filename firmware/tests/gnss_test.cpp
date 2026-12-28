#include "gnss.hpp"

#include <cstdio>
#include <cstdlib>
#include <initializer_list>
#include <string>
#include <string_view>
#include <vector>

namespace {

using luna::Fix;
using luna::Gnss;
using std::string_view;

void check(bool ok, const char *expression, int line) {
    if (!ok) {
        std::fprintf(stderr, "gnss_test.cpp:%d: %s failed\n", line, expression);
        std::exit(EXIT_FAILURE);
    }
}
#define CHECK(expr) check((expr), #expr, __LINE__)

void bytes(Gnss &gnss, uint64_t now, string_view data) {
    for (char c : data) gnss.feed(c, now);
}

std::string frame(string_view payload) {
    constexpr char hex[] = "0123456789ABCDEF";
    unsigned sum = 0;
    for (char c : payload) sum ^= static_cast<uint8_t>(c);
    return "$" + std::string(payload) + '*' + hex[sum >> 4] + hex[sum & 15] + "\r\n";
}

// Give even malformed payloads a valid checksum to exercise the parser.
void sentence(Gnss &gnss, uint64_t now, string_view payload) {
    bytes(gnss, now, frame(payload));
}

void stream() {
    Gnss gnss;
    Fix fix{1, 2, 3};
    CHECK(!gnss.latest(0, fix));
    CHECK(fix.lat_e7 == 1 && fix.lon_e7 == 2 && fix.unix_ms == 3);
    constexpr string_view line = "$GNRMC,123519.125,A,4807.038,N,01131.000,E,022.4,084.4,290224,003.1,W,A,V";
    for (auto ending : {"\n", "*7\n", "*7C\n", "*7Z\n", "*7B0\n", "*7B*7B\n"}) {
        bytes(gnss, 1, line);
        bytes(gnss, 1, ending);
        CHECK(!gnss.latest(1, fix));
    }
    bytes(gnss, 2, line.substr(1)); // Missing '$'.
    bytes(gnss, 2, "*7B\n$");
    for (int i = 0; i < 512; ++i) gnss.feed('x', 2);
    bytes(gnss, 2, "\nnoise$GPRMC,");
    gnss.feed('\0', 2);
    bytes(gnss, 2, "$GNRMC,partial");
    bytes(gnss, 3, line);
    bytes(gnss, 3, "*7b");
    CHECK(!gnss.latest(3, fix));
    gnss.feed('\n', 4);
    CHECK(gnss.latest(4, fix));
    CHECK(fix.unix_ms == 1709210119125 && fix.lat_e7 == 481173000 && fix.lon_e7 == 115166667);

    const auto midnight = 4 + (1709251200500 - fix.unix_ms);
    sentence(gnss, midnight, "GPRMC,000000.5,A,3351.12345,S,15112.98765,W,,,010324,,,A");
    CHECK(gnss.latest(midnight, fix));
    CHECK(fix.unix_ms == 1709251200500 && fix.lat_e7 == -338520575 && fix.lon_e7 == -1512164608);
}

void freshness() {
    Gnss gnss;
    Fix fix{};
    constexpr string_view first = "GNRMC,000000,A,0000.000,N,00100.000,E,,,010124,,,A";
    constexpr string_view next = "GLRMC,000000.01,A,0100.0,S,00000.0,W,,,010124,,,D";
    sentence(gnss, 100, first);
    CHECK(!gnss.latest(99, fix));
    CHECK(gnss.latest(100, fix));
    CHECK(fix.unix_ms == 1704067200000 && fix.lat_e7 == 0 && fix.lon_e7 == 10000000);
    sentence(gnss, 101, next);
    sentence(gnss, 1500, first); // Older measurement.
    sentence(gnss, 2500, "GPRMC,000000.010,A,0200.0,N,00100.0,E,,,010124,,,A");
    CHECK(gnss.latest(2601, fix));
    CHECK(fix.unix_ms == 1704067200010 && fix.lat_e7 == -10000000 && fix.lon_e7 == 0);
    CHECK(!gnss.latest(2602, fix));
    sentence(gnss, 5000, next);
    CHECK(!gnss.latest(5000, fix));

    Gnss boundary; // Check the upper calendar limit independently of the 2024 stream.
    sentence(boundary, 6000, "GARMC,235959.9999,A,9000.0000,S,18000.0000,W,,,311299,,,A");
    CHECK(boundary.latest(6000, fix));
    CHECK(fix.unix_ms == 4102444799999 && fix.lat_e7 == -900000000 && fix.lon_e7 == -1800000000);
}

void loss() {
    Gnss gnss;
    Fix fix{};
    constexpr string_view active = "GNRMC,123456,A,5000.0,N,01000.0,E,,,010125,,,A";
    sentence(gnss, 0, active);
    bytes(gnss, 1, "$GNRMC,,V,,,,,,,,,,N*00\r\n"); // Corrupt void.
    sentence(gnss, 2, "GNGGA,,V,,,,,,,,,,N");
    CHECK(gnss.latest(2, fix));
    sentence(gnss, 3, "GNRMC,,V,,,,,,,,,");
    CHECK(!gnss.latest(3, fix));
    sentence(gnss, 4, active);
    CHECK(!gnss.latest(4, fix));
    sentence(gnss, 5, "GPRMC,123457,A,5000.0,N,01000.0,E,,,010125,,");
    CHECK(gnss.latest(5, fix));
    sentence(gnss, 6, "GPRMC,123458,A,5000.0,N,01000.0,E,,,010125,,,N");
    CHECK(!gnss.latest(6, fix));
}

void malformed() {
    constexpr string_view invalid[] = {
        "GNGGA,120000,A,5000.0,N,01000.0,E,,,010124",
        "G1RMC,120000,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,120000,AA,5000.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,E",
        "GNRMC,,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,240000,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,006000,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,000060,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,12345,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,123456.,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,123456.001x,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,311223",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,290225",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,310424",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,011324",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,000124",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,0101240",
        "GNRMC,120000,A,0000.0,N,00000.0,W,,,010124",
        "GNRMC,120000,A,9000.00000001,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,18001.0,E,,,010124",
        "GNRMC,120000,A,5060.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01060.0,E,,,010124",
        "GNRMC,120000,A,5000.0,E,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,WW,,,010124",
        "GNRMC,120000,A,500.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,-1000.0,E,,,010124",
        "GNRMC,120000,A,5000.0x,N,01000.0,E,,,010124",
    };
    for (auto payload : invalid) {
        Gnss gnss;
        Fix fix{};
        sentence(gnss, 0, payload);
        if (gnss.latest(0, fix)) {
            std::fprintf(stderr, "Accepted invalid sentence: %s\n", payload.data());
            std::exit(EXIT_FAILURE);
        }
    }
}

constexpr string_view no_fix = "GNRMC,,V,,,,,,,,,,N,V";

void position(Gnss &gnss, uint64_t now, unsigned utc_ms) {
    char payload[80];
    std::snprintf(payload, sizeof(payload), "GNRMC,12%02u%02u.%03u,A,5000.0,N,01000.0,E,,,010125,,,A,V",
                  utc_ms / 60000 % 60, utc_ms / 1000 % 60, utc_ms % 1000);
    sentence(gnss, now, payload);
}

void future_date() {
    Gnss g;
    Fix fix{};
    position(g, 100, 0);
    CHECK(g.latest(100, fix));
    const auto start = fix.unix_ms;
    constexpr string_view future = "GNRMC,120001,A,5400.0,N,01000.0,E,,,010135,,,A";
    sentence(g, 1100, future);
    CHECK(g.latest(1100, fix) && fix.unix_ms == start);
    CHECK(!g.latest(2601, fix)); // The bogus date didn't refresh the first fix.
    position(g, 3100, 3000);
    CHECK(g.latest(3100, fix) && fix.unix_ms == start + 3000);
    g.discard();
    position(g, 4100, 60000); // Even a jump within the same day is implausible.
    CHECK(!g.latest(4100, fix));
    g.reset();
    sentence(g, 60100, future);
    position(g, 60100, 3000);
    CHECK(!g.latest(60100, fix));
    position(g, 60100, 60000); // Genuine elapsed time, including sleep, is allowed.
    CHECK(g.latest(60100, fix) && fix.unix_ms == start + 60000);
}

void cadence() {
    Gnss g;
    Fix fix{};
    position(g, 0, 0);
    position(g, 1050, 1000);
    CHECK(!g.verified(1050, 1000));
    position(g, 2000, 2000);
    CHECK(g.verified(2000, 1000));
    CHECK(!g.verified(1999, 1000) && !g.verified(3200, 1000));
    CHECK(!g.verified(2000, 0) && !g.verified(2000, 500));
    position(g, 3000, 2000); // Duplicate and then backwards.
    position(g, 4000, 1000);
    position(g, 5000, 2000);
    CHECK(!g.verified(5000, 1000) && !g.latest(5000, fix));
    for (unsigned now = 6000; now <= 9000; now += 1000) {
        bytes(g, now, "$GNRMC,,V,,,,,,,,,,N*00\r\n");
        sentence(g, now, "GNRMC,,V"); // Truncated but checksummed.
        sentence(g, now, "GNRMC,123456,A,9001.0,N,01000.0,E,,,010125,,,A");
        sentence(g, now, "GNGGA,,V,,,,,,,,,,N");
        CHECK(!g.verified(now, 1000));
    }
    for (unsigned i = 0; i < 6; ++i) position(g, 10000, 3000 + i * 200); // RX burst.
    CHECK(!g.verified(10000, 1000));
    for (unsigned i = 0; i < 4; ++i) sentence(g, 11000 + i * 200, no_fix);
    CHECK(!g.verified(11600, 200)); // Still at 9600.
    for (unsigned i = 0; i < 3; ++i) sentence(g, 13000 + i * 1000, no_fix);
    CHECK(g.verified(15000, 1000) && !g.latest(15000, fix));
    position(g, 16000, 5000);
    CHECK(g.verified(16000, 1000) && g.latest(16000, fix));
    const auto line = frame("GNRMC,123456,A,5000.0,N,01000.0,E,,,010125,,,A");
    bytes(g, 16001, line.substr(0, 10));
    g.discard();
    bytes(g, 16002, line.substr(10));
    position(g, 16003, 5000);
    CHECK(!g.latest(16003, fix) && !g.verified(16003, 1000));
    position(g, 17000, 6000);
    CHECK(g.latest(17000, fix));
    g.reset();
    position(g, 18000, 6000);
    CHECK(!g.latest(18000, fix));
}

constexpr string_view select_rmc = "PCAS03,0,0,0,0,1,0,0,0,0,0,,,0,0";
constexpr string_view up = "PCAS01,5", down = "PCAS01,1";
constexpr string_view hz1 = "PCAS02,1000", hz2 = "PCAS02,500", hz5 = "PCAS02,200";

// The module and host change speed independently. Simulate both failed local
// operations and successful TX ignored at the other end of the wire.
struct Port : luna::GnssPort {
    Gnss g;
    unsigned now = 0, due = 20, busy_until = 0;
    unsigned host = 9600, module = 9600, period = 1000;
    unsigned switches = 0, samples = 0, fail_baud = 0;
    bool silent = false, void_rmc = false, selection_sent = false;
    unsigned gga_every = 0; // Emit GGA after every Nth RMC until PCAS03 takes effect.
    string_view reject, ignore;
    std::vector<std::string> writes;

    bool baud(unsigned bps) override {
        CHECK(bps == 9600 || bps == 115200);
        CHECK(now >= busy_until);
        ++switches;
        samples = 0;
        if (fail_baud) {
            --fail_baud;
            return false;
        }
        host = bps;
        return true;
    }

    bool write(string_view line) override {
        CHECK(now >= busy_until && host == module && samples > 0);
        const auto cmd = line.substr(1, line.find('*') - 1);
        CHECK(line == frame(cmd)); // Check framing, checksum and CRLF independently.
        CHECK(cmd == select_rmc || cmd == up || cmd == down || cmd == hz1 || cmd == hz2 || cmd == hz5);
        writes.emplace_back(cmd);
        if (cmd == reject) return false;
        busy_until = now + 60;
        if (cmd == up) CHECK(host == 9600 && selection_sent);
        if (cmd == down) CHECK(host == 115200 && period == 1000 && samples >= 3);
        if (cmd == hz2 || cmd == hz5) CHECK(host == 115200 && selection_sent);
        if (cmd == select_rmc) selection_sent = true;
        if (cmd == ignore) return true;
        if (cmd == select_rmc) gga_every = 0;
        else if (cmd == up || cmd == down) module = cmd == up ? 115200 : 9600;
        else {
            period = cmd == hz1 ? 1000 : cmd == hz2 ? 500 : 200;
            due = now + period;
            samples = 0;
        }
        return true;
    }

    void run(unsigned duration, unsigned target, bool jitter = false) {
        const auto end = now + duration;
        while (now < end) {
            now += 2;
            if (now >= due) {
                if (!silent && host == module) {
                    if (jitter && samples % 2) now += 50; // Blocking SF7 transmission.
                    if (void_rmc) sentence(g, now, no_fix);
                    else position(g, now, due);
                    ++samples;
                    if (gga_every && samples % gga_every == 0) {
                        sentence(g, now, "GPGGA,120000.00,5000.0,N,01000.0,E,1,08,1.0,12.0,M,0.0,M,,");
                    }
                }
                due += period;
            }
            g.poll(*this, now, target);
        }
    }

    bool verified(unsigned target) const { return g.verified(now, target); }

    void run_unverified(unsigned duration, unsigned target) {
        const auto end = now + duration;
        while (now < end) {
            run(2, target);
            CHECK(!verified(target)); // Not even transiently between GGA sentences.
        }
    }
};

void measurement_vs_delivery() {
    Port p;
    p.silent = true;
    p.run(1800, 200);
    CHECK(p.host == 115200 && !p.g.needs_restore()); // Passive probe, no traffic yet.
    for (bool valid : {true, false}) {
        p.g.discard();
        unsigned utc = 0;
        for (unsigned arrival : {1998, 2248, 2456, 2748, 2998}) {
            const auto now = valid ? arrival : 3000 + arrival;
            if (valid) position(p.g, now, utc);
            else sentence(p.g, now, no_fix);
            CHECK(!p.g.verified(now, 200));
            CHECK(p.g.needs_restore());
            utc += 250;
        }
    }
    p.g.discard();
    for (unsigned i = 0; i < 6; ++i) {
        // Both directions matter: neither correct delivery alone nor correct
        // UTC alone proves that the requested stream is reaching the tracker.
        position(p.g, 7000 + i * 200, 6000 + i * 250);
        CHECK(!p.g.verified(7000 + i * 200, 200));
    }
    p.g.discard();
    for (unsigned i = 0; i < 6; ++i) {
        position(p.g, 9000 + i * 500, 8000 + i * 200);
        CHECK(!p.g.verified(9000 + i * 500, 200) && !p.g.verified(9000 + i * 500, 500));
    }
}

void restore() {
    Port p;
    CHECK(!p.g.needs_restore());
    p.run(500, 1000);
    CHECK(!p.verified(1000) && !p.g.needs_restore()); // Ordinary legacy boot.
    p.run(100, 200);
    CHECK(p.writes.size() == 1 && p.g.needs_restore());
    p.run(100, 200);
    CHECK(p.host == 9600 && p.module == 115200 && p.g.needs_restore());
    p.g.discard();
    CHECK(p.g.needs_restore());
    p.run(4000, 200);
    CHECK(p.verified(200) && p.g.needs_restore());
    p.g.reset();
    CHECK(p.g.needs_restore());
    p.run(4000, 1000);
    CHECK(p.module == 9600 && p.g.needs_restore()); // No post-switch proof yet.
    p.run(3000, 1000);
    CHECK(p.verified(1000) && !p.g.needs_restore());
    p.g.discard();
    CHECK(!p.g.needs_restore());

    Gnss detected;
    for (unsigned now : {0, 500, 1000}) position(detected, now, now);
    CHECK(detected.needs_restore()); // Wrong measured rate even before poll() attempts a write.
    for (unsigned now : {2000, 3000, 4000}) sentence(detected, now, no_fix);
    CHECK(detected.verified(4000, 1000) && !detected.needs_restore());

    Port wrong;
    wrong.period = 500;
    wrong.run(1200, 1000);
    CHECK(wrong.g.needs_restore() && wrong.writes.size() == 1 && wrong.writes.front() == hz1);
    wrong.run(3000, 1000);
    CHECK(wrong.verified(1000) && !wrong.g.needs_restore());
}

void changes() {
    Port p;
    p.run(6000, 1000, true);
    CHECK(p.verified(1000) && p.writes.empty() && p.switches == 0);
    p.run(5000, 200, true);
    CHECK(p.verified(200) && !p.verified(500) && !p.verified(1000));
    CHECK(p.writes.size() == 3 && p.writes[0] == select_rmc && p.writes[1] == up && p.writes[2] == hz5);
    CHECK(!p.g.verified(p.now + 400, 200));
    p.silent = true;
    p.run(310, 200);
    p.g.discard();
    Fix fix{};
    CHECK(!p.verified(200) && !p.g.latest(p.now, fix));
    p.silent = false;
    p.run(1000, 200, true);
    CHECK(p.verified(200) && p.writes.size() == 3 && p.switches == 1);
    p.run(3000, 500, true);
    CHECK(p.verified(500) && p.switches == 1 && p.writes.back() == hz2);
    p.void_rmc = true;
    p.run(3000, 200);
    CHECK(p.verified(200) && !p.g.latest(p.now, fix));
    p.writes.clear();
    p.run(8000, 1000, true);
    CHECK(p.verified(1000) && p.host == 9600 && p.module == 9600);
    CHECK(p.writes.size() == 2 && p.writes[0] == hz1 && p.writes[1] == down);
}

void recovery() {
    Port p;
    p.module = 115200;
    p.period = 500;
    p.run(5000, 500); // Cold boot with settings retained by the module.
    CHECK(p.verified(500) && p.writes.empty() && p.switches == 1);
    p.g.reset();
    CHECK(!p.verified(500));
    p.run(3000, 500);
    CHECK(p.verified(500) && p.writes.empty() && p.switches == 1);
    p.module = 9600;
    p.period = 1000;
    p.g.reset();
    p.run(10000, 200); // Wake with settings lost.
    CHECK(p.verified(200));
    p.module = 9600;
    p.period = 1000;
    p.selection_sent = false;
    p.run(10000, 200); // Unexpected reboot, no reset notification.
    CHECK(p.verified(200));

    Port lost;
    lost.silent = true;
    lost.run(60000, 200);
    CHECK(!lost.verified(200) && lost.writes.empty() && lost.switches < 20);
    lost.silent = false;
    lost.run(14000, 200);
    CHECK(lost.verified(200));
}

void unsupported() {
    Port off_rate;
    off_rate.module = 115200;
    off_rate.period = 250;
    off_rate.run(5000, 200);
    CHECK(!off_rate.verified(200) && off_rate.writes.empty());
    off_rate.run(3000, 200);
    CHECK(off_rate.verified(200) && off_rate.writes.size() == 2 && off_rate.writes.back() == hz5);

    for (bool no_position : {false, true}) {
        for (unsigned baud : {9600, 115200}) {
            Port p;
            p.module = baud;
            p.period = 333;
            p.void_rmc = no_position;
            p.run(3500, 1000, true);
            CHECK(p.g.needs_restore() && p.writes.empty());
            p.run(11000, 1000, true); // Within the legacy verification deadline.
            CHECK(p.verified(1000) && !p.g.needs_restore());
            CHECK(p.writes.size() == (baud == 9600 ? 1 : 2) && p.writes.front() == hz1);
        }
    }

    Port rapid;
    rapid.period = 100;
    rapid.run(8000, 1000, true); // 50/150 ms delivery gaps despite a steady 10 Hz UTC.
    CHECK(rapid.verified(1000) && rapid.writes.size() == 1);

    Port ignored;
    ignored.period = 250;
    ignored.ignore = hz1;
    ignored.run(60000, 1000, true);
    CHECK(ignored.g.needs_restore() && !ignored.verified(1000));
    CHECK(ignored.writes.size() >= 2 && ignored.writes.size() <= 6);
}

void mixed_output() {
    for (unsigned target : {200u, 500u}) {
        Port p;
        p.gga_every = 1;
        p.ignore = select_rmc;
        p.run(4000, 1000);
        CHECK(p.verified(1000) && !p.g.needs_restore() && p.writes.empty());
        // Both the baud and the rate commands work, but PCAS03 is silently ignored.
        p.run_unverified(15000, target);
        Fix fix{};
        CHECK(p.host == 115200 && p.period == target && p.g.latest(p.now, fix));
        CHECK(p.g.needs_restore() && p.writes.size() >= 4 && p.writes.size() <= 7);
        for (size_t i = 3; i < p.writes.size(); ++i) CHECK(p.writes[i] == select_rmc);
        p.run(12000, 1000); // Restore without requiring RMC-only output at 1 Hz.
        CHECK(p.verified(1000) && !p.g.needs_restore() && p.gga_every == 1);

        Port retained;
        retained.module = 115200;
        retained.period = target;
        retained.void_rmc = target == 500;
        retained.gga_every = 1000 / target; // Sparse GGA even on a 5 Hz stream.
        retained.ignore = select_rmc;
        retained.run_unverified(5000, target);
        retained.ignore = {};
        retained.run(9800, target, true); // Retry and verify within the 15 s deadline.
        CHECK(retained.verified(target) && !retained.gga_every);
        CHECK(retained.writes.size() >= 2 && retained.writes.size() <= 4);
        for (const auto &cmd : retained.writes) CHECK(cmd == select_rmc);
    }
}

void clean_evidence() {
    Port p;
    p.run(5000, 200);
    CHECK(p.verified(200));
    p.writes.clear();
    bytes(p.g, p.now, "$GNGGA,120000*00\r\n"); // Incorrect checksum.
    sentence(p.g, p.now, "G1GGA,120000");
    sentence(p.g, p.now, select_rmc); // Command echo, not a talker sentence.
    CHECK(p.verified(200));

    Fix fix{};
    CHECK(p.g.latest(p.now, fix));
    const auto utc = fix.unix_ms;
    sentence(p.g, p.now, "GLGSV,1,1,04,65,41,194,41,66,34,136,28,67,13,277,25,68,07,310,21");
    CHECK(!p.verified(200) && p.g.latest(p.now, fix) && fix.unix_ms == utc);
    p.run(400, 200);
    CHECK(!p.verified(200)); // A successful write and the old cadence are not proof.
    p.run(2500, 200);
    CHECK(p.verified(200) && p.writes.size() == 1 && p.writes.front() == select_rmc);
}

void failures() {
    Port alternating;
    alternating.reject = select_rmc;
    for (unsigned i = 0; i < 1000; ++i) alternating.run(2, i % 2 ? 200 : 500);
    CHECK(alternating.writes.size() <= 4 && alternating.switches == 0);

    Port blocked;
    blocked.reject = select_rmc;
    blocked.run(15000, 200);
    CHECK(!blocked.verified(200) && blocked.verified(1000) && blocked.switches == 0);
    CHECK(blocked.writes.size() >= 2 && blocked.writes.size() <= 5);
    blocked.reject = {};
    blocked.run(10000, 500); // A different request should not inherit the backoff.
    CHECK(blocked.verified(500));

    Port local;
    local.fail_baud = 1;
    local.run(12000, 200);
    CHECK(local.verified(200));
    for (bool reject : {false, true}) {
        for (auto cmd : {up, hz5}) {
            Port p;
            if (reject) p.reject = cmd;
            else p.ignore = cmd;
            p.run(15000, 200);
            CHECK(!p.verified(200) && p.writes.size() <= 10);
            if (cmd == hz5) CHECK(p.host == 115200 && !p.verified(1000));
            p.run(12000, 1000); // Node rollback, including a possible pending switch.
            CHECK(p.verified(1000));
        }
    }
    Port fast;
    fast.run(5000, 200);
    fast.ignore = hz1;
    fast.run(15000, 1000);
    CHECK(fast.verified(200) && !fast.verified(1000) && fast.switches == 1);
    fast.ignore = {};
    fast.run(1000, 200);
    fast.run(10000, 1000);
    CHECK(fast.verified(1000));
}

void retarget() {
    Port p;
    p.run(100, 200); // RMC-only sent, but no baud command yet.
    p.run(4000, 1000);
    CHECK(p.verified(1000) && p.switches == 0);
    p.run(180, 500);
    CHECK(p.host == 9600 && p.module == 115200 && !p.verified(1000));
    p.g.discard(); // Do not lose an in-flight baud switch.
    p.run(5000, 200);
    CHECK(p.verified(200));
    p.run(200, 1000); // 1 Hz ordered but not yet observed.
    CHECK(!p.verified(200) && !p.verified(1000));
    p.run(8000, 500);
    CHECK(p.verified(500) && p.host == 115200 && p.switches == 1);
}

} // namespace

int main() {
    stream();
    freshness();
    loss();
    malformed();
    future_date();
    cadence();
    measurement_vs_delivery();
    restore();
    changes();
    recovery();
    unsupported();
    mixed_output();
    clean_evidence();
    failures();
    retarget();
    std::puts("GNSS tests passed");
}
