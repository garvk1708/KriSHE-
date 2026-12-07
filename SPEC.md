# Goal
The GPIO48 status LED must change colour when the phone connects by EITHER transport.
The Android app can connect over BLE or over Wi-Fi (joins SoftAP `KriSHE_Carbon_AP`
and polls `/api/status`). Today the LED only reacts to BLE, so a Wi-Fi-mode phone
leaves it blue.

Files: `src/status_led.c`, `src/status_led.h`, `src/ble_service.c`, `src/dashboard.c`.

# Acceptance criteria

## status_led (src/status_led.c/.h)
- [ ] Add link tracking API:
      `void status_led_note_ble(bool connected);`
      `void status_led_note_wifi_clients(int count);`
      Both store the value (count clamped to >= 0) and recompute the colour under the
      existing mutex.
- [ ] Colour rule (recomputed on every note_* call):
      BLE connected -> GREEN; else Wi-Fi client count > 0 -> CYAN (green+blue);
      else -> BLUE (advertising/idle).
- [ ] Add `STATUS_LED_WIFI_CLIENT` (cyan) to `status_led_mode_t`; existing
      `status_led_set()` and BOOT/ADVERTISING/CONNECTED modes keep working.
- [ ] Still a safe no-op if init failed; no deadlock (do not call `status_led_set`
      while already holding the mutex — factor out an unlocked write helper).
- [ ] Each colour change logs once at INFO, e.g. `STATUS_LED: link ble=1 wifi=0 -> GREEN`.

## BLE (src/ble_service.c)
- [ ] Replace the direct `status_led_set(...)` calls: successful CONNECT ->
      `status_led_note_ble(true)`; DISCONNECT -> `status_led_note_ble(false)`.
- [ ] `ble_advertise()` must no longer force BLUE (remove its `status_led_set` call),
      so it cannot override a Wi-Fi-client cyan.

## Wi-Fi (src/dashboard.c)
- [ ] In `wifi_init_softap()`, register an `esp_event_handler_instance_register` handler
      for `WIFI_EVENT_AP_STACONNECTED` and `WIFI_EVENT_AP_STADISCONNECTED`. On each event,
      query `esp_wifi_ap_get_sta_list()` and call `status_led_note_wifi_clients(list.num)`
      (do not rely on inc/dec counting). Log the station MAC and new count at INFO.
- [ ] `wifi_stop_softap()` calls `status_led_note_wifi_clients(0)` after stopping Wi-Fi.
- [ ] No other behaviour change to the web server, API JSON, or SoftAP config.

## General
- [ ] Build succeeds with no new warnings in touched files.

# Test/verify command
pio run 2>&1 | grep -E "warning:.*src/(ble_service|status_led|dashboard)|SUCCESS|FAILED|error:"
