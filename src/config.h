/*
 * config.h  --  KriSHE Carbon kiln dMRV firmware v2.0.0
 *
 * All tuneable constants live here. Every value that appears in a decision
 * (threshold, timeout, buffer size) is defined here so auditors can read the
 * policy in one place.  Hardware facts that cannot change (pin assignments,
 * UART parameters) are also here for the same reason.
 *
 * File: src/config.h
 * Do not include driver headers from this file.
 */

#pragma once

#include <stdint.h>

/* =========================================================================
 * Identity
 * ======================================================================= */

/* BLE advertisement name and SoftAP SSID are built at runtime from the MAC
 * (last 6 hex chars).  The prefix strings are defined here.               */
#define DEVICE_NAME_PREFIX "KriSHE-" /* + 6 MAC hex chars     */
#define WIFI_SSID_PREFIX "KriSHE-"   /* same suffix            */
#define FIRMWARE_VERSION "2.0.0"
#define PROTO_VERSION 2 /* BLE payload proto field*/

/* =========================================================================
 * GPIO pin map  (do not change without re-verifying strapping pin safety)
 * ======================================================================= */

#define PIN_MAX6675_SCK 5
#define PIN_MAX6675_SO 6
#define PIN_MAX6675_CS_TOP 7
#define PIN_MAX6675_CS_MID 15
#define PIN_MAX6675_CS_BOT 4
#define PIN_GNSS_RX 17
#define PIN_GNSS_TX 18

/* =========================================================================
 * UART
 * ======================================================================= */

#define GNSS_UART_NUM UART_NUM_2
#define GNSS_UART_BAUD 9600
/* 1024 bytes handles a full burst of simultaneous GGA + RMC + ZDA sentences
 * at 9600 baud without dropping any character.                             */
#define GNSS_UART_BUF_SIZE 1024

/* =========================================================================
 * MAX6675 timing  (datasheet 19-2235 Rev 3, Section "Electrical
 * Characteristics" and "Functional Description")
 * ======================================================================= */

/* Datasheet specifies conversion time 0.17 s typical, 0.22 s maximum.
 * We wait 250 ms (14 % margin over the 220 ms worst case) before the
 * first read after CS rises.  Enforced via timestamp comparison, not delay.*/
#define MAX6675_MIN_CONV_MS 250

/* CS must be low for tCSS = 100 ns minimum before the first SCK edge.
 * We use 25 us which gives ample setup margin on a bit-banged bus.         */
#define MAX6675_CSS_US 25

/* Half-clock period.  10 us -> 50 kHz bus clock.  Chosen to be slow enough
 * for long thermocouple cable capacitance.                                 */
#define MAX6675_CLK_HALF_US 10

/* Datasheet states D15 must be 0; D1 must be 0; 0xFFFF is invalid.
 * We additionally flag SATURATED when the 12-bit field >= SATURATED_RAW.
 * 0xFF0 = 4080 = 1020.0 C.  Configurable per section 4 decision.          */
#define MAX6675_SATURATED_RAW 4080 /* 12-bit field value, not full word */

/* The first read after power-on is discarded (the chip needs one full cycle
 * to initialise its delta-sigma ADC).                                      */
#define MAX6675_DISCARD_FIRST_READ 1

/* =========================================================================
 * Sampling periods
 * ======================================================================= */

/* Active burn: 1 Hz is fast enough to capture thermal events and leaves
 * 750 ms margin above the 250 ms conversion floor.                         */
#define TEMP_SAMPLE_PERIOD_ACTIVE_MS 1000

/* Resting / idle: halve the rate to reduce CPU wake-ups.                  */
#define TEMP_SAMPLE_PERIOD_RESTING_MS 2000

/* =========================================================================
 * Rate-of-change filter  (section 5, req 1)
 * Max physically plausible rate for a thermocouple inside a kiln: about
 * 20 C/s under extreme conditions.  60 C/s is the flag threshold per the
 * project decision in section 4.                                            */
#define TEMP_ROC_FLAG_THRESHOLD_C_PER_S 60.0f

/* =========================================================================
 * Kiln state machine thresholds  (section 5, req 5)
 *
 * RESTING -> PREHEATING: any probe above this value wakes the node.
 * The code wakes on ANY single valid probe because missing probes are common
 * during field deployment; this is documented in the state-machine table.  */
#define THRESH_PREHEAT_C 35.0f

/* PREHEATING -> ACTIVE: majority (>=2 of 3) valid probes above this value.*/
#define THRESH_ACTIVE_C 60.0f

/* ACTIVE -> COOLDOWN: majority of valid probes drop below this.            */
#define THRESH_COOLDOWN_C 55.0f

/* Minimum valid probes required to enter ACTIVE or count toward
 * verified-pyrolysis checks.  Below this the session is flagged DEGRADED.  */
#define MIN_VALID_PROBES_FOR_ACTIVE 2

/* COOLDOWN -> COMPLETE: majority of valid probes stay below THRESH_COOLDOWN_C
 * for this many consecutive samples.  At 1 Hz this is 60 seconds, which
 * provides strong hysteresis against wind gusts.  Default 60 samples chosen
 * because kiln thermal mass means genuine re-ignition takes >90 s to register
 * above the cooldown threshold.                                             */
#define COOLDOWN_SAMPLES_REQUIRED 60

/* COMPLETE state is latched for at least this many seconds, or until the
 * Android app sends an ACK command, whichever is later.  120 s gives the
 * operator time to see the final summary before the node resets.            */
#define COMPLETE_HOLD_MIN_S 120

/* PREHEATING -> RESTING fallback: if temperature drops below THRESH_PREHEAT_C
 * continuously for this many samples, the node returns to RESTING.         */
#define PREHEAT_DROPOUT_SAMPLES 15

/* IDLE -> RESTING: transition after this many consecutive samples with all
 * probes below THRESH_PREHEAT_C.                                            */
#define IDLE_RESTING_SAMPLES 30

/* =========================================================================
 * Verified pyrolysis thresholds  (section 4 decisions, KriSHE process lead
 * must confirm these values before issuing carbon removal credits)
 *
 * Provisional: Middle probe, or Top+Middle together, at or above 500 C
 * continuously for at least 15 minutes (900 seconds at 1 Hz = 900 samples).*/
#define VERIFY_TEMP_THRESHOLD_C 500.0f
#define VERIFY_DURATION_SAMPLES 900 /* 15 min at 1 Hz              */

/* Additional tracking thresholds for degree-minute accounting.             */
#define TRACK_THRESH_300_C 300.0f
#define TRACK_THRESH_500_C 500.0f
#define TRACK_THRESH_600_C 600.0f

/* =========================================================================
 * Measurement honesty  (section 5, req 12)
 *
 * The ESP32-S3 die temperature sensor reports the processor junction temp.
 * We flag ENV_HOT when the die temperature exceeds this value, warning that
 * the MAX6675 chips (rated -20 to +85 C) may be outside their range.
 * We use 70 C (15 C below the MAX6675 absolute maximum) as the flag point
 * because the thermal gradient between the die and the breakout board varies.
 * The 15 C margin is our stated guard band.                                */
#define DIE_TEMP_ENV_HOT_C 70.0f

/* =========================================================================
 * Wi-Fi SoftAP
 * ======================================================================= */

/* The SSID and password are built at runtime.  SSID = WIFI_SSID_PREFIX +
 * last 6 MAC hex chars.  Password is random, generated once, stored in NVS. */
#define WIFI_AP_DEFAULT_PASS    "krishecarbon"
#define WIFI_AP_CHANNEL 1
#define WIFI_AP_MAX_CONN 4
#define WIFI_AP_TX_POWER_DBM_X4 52 /* 13 dBm; unit is 0.25 dBm steps */

/* Wi-Fi diagnostic mode duration (BLE command "wifi_diag").                */
#define WIFI_DIAG_DURATION_S 60

/* =========================================================================
 * BLE
 * ======================================================================= */

/* Maximum telemetry payload in bytes.  Must fit in a single ATT notification
 * at the negotiated MTU.  We target MTU=512; payload <= 512-3=509. */
#define BLE_PAYLOAD_MAX_BYTES 509

/* Requested MTU.  NimBLE will negotiate with the central; actual MTU is
 * whatever both sides agree on.                                            */
#define BLE_MTU_REQUEST 512

/* If the negotiated MTU is below this value, the notification is not sent
 * and a truncation counter is incremented. */
#define BLE_MTU_MIN_USABLE 183

/* =========================================================================
 * On-device log partition  (section 4, section 5 req 7)
 *
 * Partition label in the partition table: "datalog"
 * Size: 8 MB = 8388608 bytes.
 *
 * Record structure (defined in data_model.h):
 *   4  bytes: magic 0xDEADB10C
 *   4  bytes: CRC32 of everything after this field
 *   8  bytes: prev_hash (truncated SHA-256 of previous record, chain link)
 *   4  bytes: sequence number
 *   4  bytes: length of data payload
 *   N  bytes: data payload (serialised telemetry_sample_t)
 *
 * Smallest record: 24 + sizeof(telemetry_sample_t).  Worst case ~200 bytes
 * per record (generous, actual is ~100).  At 200 bytes/record and 8 MB
 * partition: 8388608 / 200 = 41943 records = ~694 hours at 1 Hz active.
 * Capacity arithmetic for the README.
 *
 * Full-rate: every active sample.  Heartbeat rate while resting:            */
#define LOG_HEARTBEAT_PERIOD_S 60 /* one record per minute when idle  */
#define LOG_PARTITION_LABEL "datalog"
#define LOG_RECORD_MAGIC 0xDEADB10CU

/* =========================================================================
 * FreeRTOS task parameters
 * ======================================================================= */

#define SENSOR_TASK_PRIORITY 5
#define SENSOR_TASK_STACK 4096
#define SENSOR_TASK_CORE 1

#define GNSS_TASK_PRIORITY 4
#define GNSS_TASK_STACK 4096
#define GNSS_TASK_CORE 1

#define STATE_TASK_PRIORITY 3
#define STATE_TASK_STACK 8192
#define STATE_TASK_CORE 0

#define LOG_TASK_PRIORITY 2
#define LOG_TASK_STACK 4096
#define LOG_TASK_CORE 0

/* Sensor queue capacity.  4 slots is enough to absorb one state-task
 * scheduling delay at 1 Hz; we increase to 8 for safety.  The queue
 * uses drop-oldest semantics when full (see main.c).                       */
#define SENSOR_QUEUE_DEPTH 8

/* Maximum time any task waits on a semaphore or queue before a watchdog
 * violation is considered.  Never use portMAX_DELAY in production code.   */
#define TASK_MAX_WAIT_MS 5000

/* =========================================================================
 * NVS keys
 * ======================================================================= */

#define NVS_NAMESPACE "krishe"
#define NVS_KEY_SESSION_COUNTER "sess_ctr"
#define NVS_KEY_WIFI_PASS "wifi_pass"
#define NVS_KEY_LOG_HEAD "log_head" /* byte offset of next write */
#define NVS_KEY_LOG_TAIL "log_tail" /* byte offset of oldest record*/
#define NVS_KEY_RESET_COUNTER "rst_cnt"
