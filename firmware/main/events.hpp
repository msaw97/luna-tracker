#pragma once

#include <driver/gpio.h>
#include <driver/uart.h>
#include <esp_timer.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/semphr.h>

namespace luna {
// Single task owns the radio, UART and Node. ISRs never call SPI, build a
// frame or touch a timer deadline. The GPIO level survives a coalesced wake.
class Events {
public:
    static constexpr int uart_depth = 16;
    QueueHandle_t uart{};

    bool init() {
        ready_ = xQueueCreateSet(uart_depth + 1);
        edge_ = xSemaphoreCreateBinary();
        return ready_ && edge_ && xQueueAddToSet(edge_, ready_) == pdPASS;
    }
    bool attach_uart() {
        // Only at startup, before any first drain. A queue must be empty to join.
        return xQueueReset(uart) == pdPASS && xQueueAddToSet(uart, ready_) == pdPASS;
    }
    bool start(gpio_num_t dio, bool button) {
        // EspHal::init has already installed the IRAM GPIO service.
        if (gpio_set_intr_type(dio, GPIO_INTR_POSEDGE) != ESP_OK ||
            gpio_isr_handler_add(dio, radio_isr, this) != ESP_OK) return false;
        return !button || (gpio_set_intr_type(GPIO_NUM_0, GPIO_INTR_ANYEDGE) == ESP_OK &&
                           gpio_isr_handler_add(GPIO_NUM_0, signal, this) == ESP_OK);
    }

    // Call before arming RX and take the earliest edge before reading data.
    uint64_t take_edge_ms() {
        portENTER_CRITICAL(&mux_);
        const auto us = edge_us_;
        edge_us_ = 0;
        portEXIT_CRITICAL(&mux_);
        return us / 1000;
    }

    bool wait(unsigned ms) {
        bool clean = true;
        for (int i = 0; i <= uart_depth; ++i) {
            auto member = xQueueSelectFromSet(ready_, i ? 0 : pdMS_TO_TICKS(ms));
            if (!member) break;
            if (member == edge_) {
                xSemaphoreTake(edge_, 0);
            } else {
                uart_event_t event{};
                if (!xQueueReceive(uart, &event, 0) || event.type != UART_DATA) clean = false;
            }
        }
        return clean;
    }

private:
    QueueSetHandle_t ready_{};
    SemaphoreHandle_t edge_{};
    portMUX_TYPE mux_ = portMUX_INITIALIZER_UNLOCKED;
    int64_t edge_us_{};

    static void IRAM_ATTR signal(void* context) {
        auto& self = *static_cast<Events*>(context);
        BaseType_t woken = pdFALSE;
        xSemaphoreGiveFromISR(self.edge_, &woken);
        if (woken) portYIELD_FROM_ISR();
    }
    static void IRAM_ATTR radio_isr(void* context) {
        auto& self = *static_cast<Events*>(context);
        const auto us = esp_timer_get_time();
        portENTER_CRITICAL_ISR(&self.mux_);
        if (!self.edge_us_) self.edge_us_ = us;
        portEXIT_CRITICAL_ISR(&self.mux_);
        signal(context);
    }
};
}  // namespace luna
