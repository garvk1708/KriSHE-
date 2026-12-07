#ifndef STATUS_LED_H
#define STATUS_LED_H

#include "esp_err.h"

typedef enum {
    STATUS_LED_BOOT,
    STATUS_LED_ADVERTISING,
    STATUS_LED_CONNECTED
} status_led_mode_t;

esp_err_t status_led_init(void);
void status_led_set(status_led_mode_t mode);

#endif
