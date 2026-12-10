/*
 * dashboard.h  --  KriSHE Carbon firmware v2.0.0
 *
 * Wi-Fi SoftAP and HTTP REST server.
 * The SoftAP SSID uses the same device-specific name as BLE.
 * The password is generated once at first boot and stored in NVS.
 *
 * File: src/dashboard.h
 */

#pragma once

#include <stdbool.h>

/* Initialise and start the Wi-Fi SoftAP.  Call once in app_main.          */
void wifi_init_softap(void);

/* Start the HTTP server.  Call after wifi_init_softap.                     */
void start_web_server(void);

/* Called from BLE connect event: stop Wi-Fi to reduce heat.               */
void wifi_stop_softap(void);

/* Called from BLE disconnect event: restore Wi-Fi.                        */
void wifi_resume_softap(void);

/* Called by BLE "wifi_diag" command: keep SoftAP running even while BLE
 * is connected, for WIFI_DIAG_DURATION_S seconds.                         */
void wifi_enable_diagnostic_mode(int duration_s);

/* Returns true if Wi-Fi is currently active.                               */
bool wifi_is_active(void);
