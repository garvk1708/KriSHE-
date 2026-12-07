# Goal
Firmware-only changes (ESP-IDF 5.2 via PlatformIO, ESP32-S3) so that:
1. The already-installed Android app (which cannot be rebuilt) reliably shows the
   thermocouple temperatures as valid, by making the BLE JSON telemetry a superset
   of every field name any app version may parse.
2. The on-board WS2812 RGB LED on GPIO48 shows BLE connection status.
3. The firmware has flash headroom (currently 98.8% of a 1 MB app partition).

Files: `src/ble_service.c`, new `src/status_led.c` + `src/status_led.h`,
`src/config.h`, `src/main.c` (init call only), `src/CMakeLists.txt`,
`sdkconfig.defaults`, `sdkconfig.esp32-s3-devkitc-1`.

# Acceptance criteria

## BLE telemetry (src/ble_service.c)
- [ ] One shared helper builds the JSON for both the READ handler (`ble_chr_access`) and
      `ble_service_notify_state` (no duplicated format strings).
- [ ] The JSON keeps every existing key unchanged (`state, top, mid, bot, top_v, mid_v,
      bot_v, lat, lon, sat, utc, rate, batch_id, duration, up`) AND adds:
      `top_valid, mid_valid, middle_valid, bot_valid, bottom_valid` (JSON true/false) and
      `top_open, mid_open, middle_open, bot_open, bottom_open` (JSON true/false, from
      `device_state_t.*_open`).
- [ ] The JSON buffer is large enough for the full payload (use 512 bytes) and the
      `snprintf` return value is checked for truncation.
- [ ] Before notifying, the payload length is compared with the negotiated ATT MTU
      (`ble_att_mtu(s_conn_handle) - 3`). If the full payload does not fit, send the
      compact legacy payload instead (exactly the current key set) so it is never
      truncated mid-JSON. Same rule for the READ handler.
- [ ] Temperatures that are NaN/inf are emitted as `0.00` (never `nan`, which is invalid JSON).

## MTU / flash config (sdkconfig.defaults AND sdkconfig.esp32-s3-devkitc-1)
- [ ] `CONFIG_BT_NIMBLE_ATT_PREFERRED_MTU=512`.
- [ ] Flash size set to 16MB (`CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y`,
      `CONFIG_ESPTOOLPY_FLASHSIZE="16MB"`, and the 2MB option disabled).
- [ ] Partition table `CONFIG_PARTITION_TABLE_SINGLE_APP_LARGE=y` (and SINGLE_APP disabled,
      `CONFIG_PARTITION_TABLE_FILENAME="partitions_singleapp_large.csv"`).

## Status LED (src/status_led.c/.h, src/config.h)
- [ ] `config.h` defines `STATUS_LED_GPIO GPIO_NUM_48` and `STATUS_LED_BRIGHTNESS 32`.
- [ ] Driver uses the IDF 5.x RMT TX API (`driver/rmt_tx.h`, `rmt_new_tx_channel`,
      `rmt_new_bytes_encoder`), 10 MHz resolution, WS2812 timing bit0 = 3/9 ticks high/low,
      bit1 = 9/3 ticks, MSB first, GRB byte order. No external components.
- [ ] API: `esp_err_t status_led_init(void);` and
      `void status_led_set(status_led_mode_t mode);` with modes
      `STATUS_LED_BOOT` (dim white), `STATUS_LED_ADVERTISING` (blue),
      `STATUS_LED_CONNECTED` (green).
- [ ] `status_led_set` is thread-safe (mutex) and a no-op if init failed; init failure
      only logs a warning and never stops boot.
- [ ] `main.c` calls `status_led_init()` + `status_led_set(STATUS_LED_BOOT)` early in
      `app_main` (before BLE init).
- [ ] `ble_service.c`: set ADVERTISING whenever advertising starts successfully,
      CONNECTED on a successful `BLE_GAP_EVENT_CONNECT`, back to ADVERTISING on disconnect.
- [ ] `status_led.c` added to `src/CMakeLists.txt` SRCS.

## General
- [ ] No other behaviour changes; Wi-Fi dashboard and `/api/status` untouched.
- [ ] Build succeeds with no new warnings in the touched files.

# Test/verify command
pio run 2>&1 | grep -E "warning:.*src/(ble_service|status_led|main)|SUCCESS|FAILED|error:"
