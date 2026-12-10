/*
 * kiln_state.h  --  KriSHE Carbon firmware v2.0.0
 *
 * dMRV kiln state machine header.
 * The machine is implemented as a transition table in kiln_state.c.
 *
 * File: src/kiln_state.h
 */

#pragma once

#include "data_model.h"
#include "gnss.h"

/* Initialise state machine and load any persisted session checkpoint from
 * NVS.  Must be called after data_model_init() and gnss_init().            */
void kiln_state_init(void);

/*
 * Feed a new telemetry sample to the state machine.
 * Modifies the sample in-place (sets state, batch_id, verification metrics,
 * session_degraded, etc.).
 * Returns the new kiln state.
 * Must be called from the state task only (not ISR-safe).
 */
kiln_state_t kiln_state_process(telemetry_sample_t *sample,
                                const gnss_snapshot_t *gnss);

/* Return the current state without processing a new sample.                */
kiln_state_t kiln_state_get_current(void);

/* Command from BLE: acknowledge COMPLETE, allowing the state to reset.     */
void kiln_state_ack_complete(void);

/* Save a session checkpoint to NVS (called internally and by the log task).*/
void kiln_state_save_checkpoint(void);
