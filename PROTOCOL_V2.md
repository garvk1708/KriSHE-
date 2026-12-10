# KriSHE Carbon BLE Protocol v2 Specification

## 1. GATT Layout

| Handle | UUID    | Properties         | Description                     |
|--------|---------|--------------------|----------------------------------|
| Svc    | 0xFFE0  | --                 | KriSHE Carbon primary service    |
| Chr 1  | 0xFFE1  | Read, Notify       | Live telemetry (JSON)            |
| Chr 2  | 0xFFE2  | Write, Write No Rsp| Control commands (JSON)          |
| Chr 3  | 0xFFE3  | Notify             | History / backfill records (JSON)|

## 2. Live Telemetry Payload (0xFFE1 Notify)

Maximum 180 bytes. Format is compact JSON. All keys are short to stay within the limit.

```
{
  "proto": <int>,         // protocol version, always 2
  "did": "<hex6>",        // last 6 MAC hex chars, e.g. "AABBCC"
  "bid": "<batch_id>",    // e.g. "AABBCCDDEEFF-5F3A1B0C-0042"
  "seq": <uint32>,        // monotonic sequence number
  "up": <uint32>,         // uptime in seconds
  "utc": <int64_ms>,      // UTC milliseconds since Unix epoch; 0 if unknown
  "ts": "<NONE|GNSS_UTC|RECONSTRUCTED>",
  "st": "<IDLE|RESTING|PREHEATING|ACTIVE|COOLDOWN|COMPLETE>",
  "top": <int16_qdeg|null>,  // raw_qdeg / 4 = Celsius; null if invalid
  "top_s": "<OK|OPEN|BUS_FAULT|SATURATED|STALE|NOT_READY>",
  "top_f": <0|1>,         // 1 = rate-of-change filter was applied
  "mid": <int16_qdeg|null>,
  "mid_s": "<status>",
  "mid_f": <0|1>,
  "bot": <int16_qdeg|null>,
  "bot_s": "<status>",
  "bot_f": <0|1>,
  "drp": <uint32>,        // total dropped samples since boot
  "dg": <0|1>,            // session degraded flag
  "lat": <int32_udeg|null>,  // micro-degrees N positive; null if no fix
  "lon": <int32_udeg|null>,  // micro-degrees E positive; null if no fix
  "sat": <uint8>,
  "die": <int16>,         // die temp * 10 (e.g. 325 = 32.5 C)
  "hot": <0|1>            // ENV_HOT flag
}
```

### Temperature decoding
`temperature_C = top_qdeg / 4.0`

### MTU below 183 bytes
If the negotiated MTU is below 183 bytes (= 180 payload + 3 ATT header):
- The notification is NOT sent.
- A counter `s_mtu_too_small_count` is incremented.
- A warning is logged at most once per 60 seconds.
- The app must display a "Low MTU" warning and prompt the user to move closer.

## 3. Control Commands (Write to 0xFFE2)

All writes are UTF-8 JSON strings.

### 3.1 Capabilities and version
```json
{"cmd":"caps"}
```
Response on 0xFFE1:
```json
{
  "proto": 2,
  "did": "<hex6>",
  "fw": "<version>",
  "caps": ["backfill","ack_complete","wifi_diag"],
  "log_seq": [<oldest_seq>, <newest_seq>]
}
```

### 3.2 Device ID
```json
{"cmd":"device_id"}
```
Response: same as `caps`.

### 3.3 Backfill range
```json
{"cmd":"backfill","from":<seq_from>,"to":<seq_to>}
```
The firmware streams history records on 0xFFE3, one notification per record.
Each record is JSON with the same schema as the live telemetry payload.
Backfill does not interrupt live notifications; both characteristics are used.

### 3.4 Acknowledge COMPLETE
```json
{"cmd":"ack_complete"}
```
Response on 0xFFE1:
```json
{"proto":2,"ack":"complete"}
```

### 3.5 Wi-Fi diagnostic mode
```json
{"cmd":"wifi_diag"}
```
Keeps the SoftAP running for `WIFI_DIAG_DURATION_S` (60) seconds even while BLE is connected.
Response on 0xFFE1:
```json
{"proto":2,"ack":"wifi_diag"}
```

### 3.6 Unknown command
Any unrecognised `cmd` value returns:
```json
{"proto":2,"err":"unknown_cmd","got":"<received_cmd>"}
```

## 4. History / Backfill Records (0xFFE3 Notify)

Same JSON schema as live telemetry. The `"seq"` field identifies the record's position in the flash log. The app can detect gaps by checking that `seq` values are contiguous.

## 5. Security

Just Works pairing with encryption. NimBLE SM IO cap: `NO_IO`. Bonding enabled. Secure Connections preferred.

**Limitation:** Just Works does not authenticate the peer. An active attacker who is present during the initial pairing exchange can perform a man-in-the-middle attack. Post-pairing communications are encrypted. This limitation is stated plainly in the README.

## 6. v1 Compatibility

Protocol v1 devices produce a different JSON schema (no `proto` field, no `seq`, float temperatures instead of quarter-degrees). The Android app reads `proto` first. If `proto` is absent or equals 1, the app enters legacy read-only mode and displays a banner: "v1 device -- read-only, upgrade firmware for full features."
