#pragma once

#include "node.hpp"
#include <cmath>

namespace luna {
// RadioLib 8 SX126x::startReceive() selects continuous RX. A successful
// readData() clears that packet's IRQ but stays in RX. Calling startReceive
// after Node's flash write would clear a *new* IRQ and reset the RX buffer.
// Take at most one follow-up packet before servicing deadlines and USB.
template<class Radio, class Ready, class Stamp>
bool drain_radio(Node& node, Board& board, Radio& radio, Ready ready, Stamp stamp) {
    for (unsigned i = 0; i < 2 && ready(); ++i) {
        const auto received = stamp();
        // Missing even after waiting for the ISR: flush this IRQ and reset the
        // edge latch together, never assign this event to the following packet.
        if (!received) return board.listen(true);
        Frame frame{};
        if (radio.getPacketLength() != frame.size() || radio.readData(frame.data(), frame.size()) != 0) {
            // No valid read: clear the error and restore continuous reception.
            return board.listen(true);
        }
        node.receive(frame, std::lround(radio.getRSSI()), std::lround(radio.getSNR() * 10), received);
        if (node.fault()) return false;
        // Node already handles any retune or transition to standby/sleep.
    }
    return true;
}
}  // namespace luna
