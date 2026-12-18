#include "status_led.h"
#include "config.h"
#include "driver/rmt_tx.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

static const char *TAG = "STATUS_LED";
static rmt_channel_handle_t s_channel;
static rmt_encoder_handle_t s_encoder;
static SemaphoreHandle_t s_mutex;
static bool s_ready;
static bool s_ble_connected;
static int s_wifi_clients;
static status_led_mode_t s_link_mode = STATUS_LED_BOOT;

static void status_led_write_unlocked(status_led_mode_t mode)
{
    uint8_t grb[3] = {0, 0, 0};
    switch (mode) {
    case STATUS_LED_BOOT:
        grb[0] = STATUS_LED_BRIGHTNESS;
        grb[1] = STATUS_LED_BRIGHTNESS;
        grb[2] = STATUS_LED_BRIGHTNESS;
        break;
    case STATUS_LED_ADVERTISING:
        grb[2] = STATUS_LED_BRIGHTNESS;
        break;
    case STATUS_LED_CONNECTED:
        grb[0] = STATUS_LED_BRIGHTNESS;
        break;
    case STATUS_LED_WIFI_CLIENT:
        grb[0] = STATUS_LED_BRIGHTNESS;
        grb[2] = STATUS_LED_BRIGHTNESS;
        break;
    default:
        return;
    }

    const rmt_transmit_config_t tx_cfg = { .loop_count = 0 };
    esp_err_t err = rmt_transmit(s_channel, s_encoder, grb, sizeof(grb), &tx_cfg);
    if (err == ESP_OK) err = rmt_tx_wait_all_done(s_channel, -1);
    if (err != ESP_OK) ESP_LOGW(TAG, "WS2812 update failed: %s", esp_err_to_name(err));
}

static void status_led_recompute_link_unlocked(void)
{
    status_led_mode_t mode = s_ble_connected ? STATUS_LED_CONNECTED :
                             (s_wifi_clients > 0 ? STATUS_LED_WIFI_CLIENT : STATUS_LED_ADVERTISING);
    if (mode == s_link_mode) return;

    s_link_mode = mode;
    status_led_write_unlocked(mode);
    const char *color = mode == STATUS_LED_CONNECTED ? "GREEN" :
                        (mode == STATUS_LED_WIFI_CLIENT ? "CYAN" : "BLUE");
    ESP_LOGI(TAG, "link ble=%d wifi=%d -> %s", s_ble_connected ? 1 : 0,
             s_wifi_clients, color);
}

esp_err_t status_led_init(void)
{
    rmt_tx_channel_config_t channel_cfg = {
        .gpio_num = STATUS_LED_GPIO,
        .clk_src = RMT_CLK_SRC_DEFAULT,
        .resolution_hz = 10000000,
        .mem_block_symbols = 64,
        .trans_queue_depth = 1,
    };
    esp_err_t err = rmt_new_tx_channel(&channel_cfg, &s_channel);
    if (err != ESP_OK) goto failed;

    rmt_bytes_encoder_config_t encoder_cfg = {
        .bit0 = { .duration0 = 3, .level0 = 1, .duration1 = 9, .level1 = 0 },
        .bit1 = { .duration0 = 9, .level0 = 1, .duration1 = 3, .level1 = 0 },
        .flags.msb_first = 1,
    };
    err = rmt_new_bytes_encoder(&encoder_cfg, &s_encoder);
    if (err != ESP_OK) goto failed;
    err = rmt_enable(s_channel);
    if (err != ESP_OK) goto failed;

    s_mutex = xSemaphoreCreateMutex();
    if (!s_mutex) {
        err = ESP_ERR_NO_MEM;
        goto failed;
    }
    s_ready = true;
    return ESP_OK;

failed:
    ESP_LOGW(TAG, "WS2812 initialization failed: %s", esp_err_to_name(err));
    return err;
}

void status_led_set(status_led_mode_t mode)
{
    if (!s_ready || xSemaphoreTake(s_mutex, portMAX_DELAY) != pdTRUE) return;
    s_link_mode = mode;
    status_led_write_unlocked(mode);
    xSemaphoreGive(s_mutex);
}

void status_led_note_ble(bool connected)
{
    if (!s_ready || xSemaphoreTake(s_mutex, portMAX_DELAY) != pdTRUE) return;
    s_ble_connected = connected;
    status_led_recompute_link_unlocked();
    xSemaphoreGive(s_mutex);
}

void status_led_note_wifi_clients(int count)
{
    if (!s_ready || xSemaphoreTake(s_mutex, portMAX_DELAY) != pdTRUE) return;
    s_wifi_clients = count < 0 ? 0 : count;
    status_led_recompute_link_unlocked();
    xSemaphoreGive(s_mutex);
}
