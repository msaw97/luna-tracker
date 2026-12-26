#pragma once

#include "link.hpp"

namespace luna {
struct State {
    Role role{Role::New};
    Key master{};
    bool armed{};
    Profile profile{Profile::Walk};
    uint64_t reserved{}, received{};
};
enum class Field { Armed, Profile, Reserved, Received };

// One owner, one clock. Successful writes mean committed AND read back.
struct Board {
    virtual uint64_t now() = 0;
    virtual bool stage(Role role, const Key& key) = 0;
    virtual bool persist(Field field, uint64_t value) = 0;
    virtual bool start(Role role) = 0;
    virtual bool transmit(const Frame&) = 0;
    virtual bool listen(bool enabled) = 0;
    virtual void usb(std::string_view line) = 0;
};

class Node {
public:
    Node(Board& board, State& state) : board_(board), state_(state), sent_(state.reserved) {}
    bool begin(uint64_t warmup_ms = 0);
    void input(char byte);
    void tick(const Gnss& gps);
    void receive(const Frame& frame, int rssi, int snr10);
    bool fault() const { return fault_; }
    uint64_t eco_sleep_ms() const;

private:
    Board& board_;
    State& state_;
    Key radio_key_{};
    bool fault_{};
    uint64_t sent_, allowed_at_{}, next_report_{}, last_fix_{};
    uint64_t window_end_{};
    Message response_{};
    struct Request {
        Kind kind{};
        Profile desired{};
        unsigned tries{};
        uint64_t due{}, window{}, report{}, sent{}, expires{};
    } request_;
    char line_[127]{}, setup_[17]{}, session_[17]{};
    size_t used_{};

    bool command(std::string_view line);
    void output(const char* fmt, ...) __attribute__((format(printf, 2, 3)));
    bool send(Message& msg);
    void report(const Gnss& gps);
    void handle_command(const Message& m);
    void handle_report(const Message& m, int rssi, int snr10);
    void fail_request();
};
}  // namespace luna
