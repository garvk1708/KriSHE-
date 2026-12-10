/*
 * ble_service.h  --  KriSHE Carbon firmware v2.0.0
 *
 * NimBLE GATT peripheral with BLE protocol v2:
 *   Service  0xFFE0
 *   Char 1   0xFFE1 (read, notify)  -- live telemetry JSON
 *   Char 2   0xFFE2 (write)         -- control commands
 *   Char 3   0xFFE3 (notify)        -- history/backfill records
 *
 * File: src/ble_service.h
 */

#pragma once

#include "data_model.h"
#include <stdbool.h>

/* Initialise NimBLE stack and start advertising.                            */
void ble_service_init(void);

/* Send a telemetry notification.  Returns false if MTU is too small or no
 * client is subscribed.                                                    */
bool ble_service_notify_state(const telemetry_sample_t *sample);

/* Returns true if a BLE central is currently connected.                    */
bool ble_service_is_connected(void);

/* Returns the negotiated MTU (0 if not connected).                         */
uint16_t ble_service_get_mtu(void);
