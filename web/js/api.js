/**
 * api.js - KriSHE Carbon Wi-Fi REST API Client
 * Polls http://192.168.4.1/api/status and handles connection state.
 */

class KrisheApiClient {
  constructor() {
    this.baseUrl = localStorage.getItem('krishe_api_url') || 'http://192.168.4.1';
    this.pollIntervalMs = parseInt(localStorage.getItem('krishe_poll_ms'), 10) || 1000;
    this.isPolling = false;
    this.pollTimer = null;
    this.lastPacketTime = 0;
    this.lastRttMs = 0;
    this.consecutiveErrors = 0;
    this.isOnline = false;
    this.isDemoMode = localStorage.getItem('krishe_demo_mode') === 'true';

    this.onTelemetry = null;
    this.onConnectionChange = null;
    this.onError = null;
  }

  setBaseUrl(url) {
    let clean = url.trim();
    if (clean.endsWith('/')) clean = clean.slice(0, -1);
    this.baseUrl = clean;
    localStorage.setItem('krishe_api_url', clean);
  }

  setPollInterval(ms) {
    this.pollIntervalMs = Math.max(250, Math.min(10000, ms));
    localStorage.setItem('krishe_poll_ms', this.pollIntervalMs);
    if (this.isPolling) {
      this.stop();
      this.start();
    }
  }

  setDemoMode(enabled) {
    this.isDemoMode = !!enabled;
    localStorage.setItem('krishe_demo_mode', this.isDemoMode ? 'true' : 'false');
    if (this.isPolling) {
      this.stop();
      this.start();
    }
  }

  start() {
    if (this.isPolling) return;
    this.isPolling = true;

    if (this.isDemoMode) {
      if (window.KrisheSimulator) {
        window.KrisheSimulator.start((sample) => {
          this.lastPacketTime = Date.now();
          this.lastRttMs = 4;
          this.consecutiveErrors = 0;
          if (!this.isOnline) {
            this.isOnline = true;
            if (this.onConnectionChange) this.onConnectionChange('demo', this.lastRttMs);
          }
          if (this.onTelemetry) this.onTelemetry(sample);
        });
      }
      return;
    }

    this.pollLoop();
  }

  stop() {
    this.isPolling = false;
    if (this.pollTimer) {
      clearTimeout(this.pollTimer);
      this.pollTimer = null;
    }
    if (window.KrisheSimulator) {
      window.KrisheSimulator.stop();
    }
  }

  async pollLoop() {
    if (!this.isPolling || this.isDemoMode) return;

    const startTime = performance.now();
    try {
      const controller = new AbortController();
      const timeoutId = setTimeout(() => controller.abort(), 2800);

      const endpoint = `${this.baseUrl}/api/status`;
      const response = await fetch(endpoint, {
        method: 'GET',
        headers: { 'Accept': 'application/json' },
        signal: controller.signal
      });
      clearTimeout(timeoutId);

      if (!response.ok) {
        throw new Error(`HTTP ${response.status} ${response.statusText}`);
      }

      const json = await response.json();
      this.lastRttMs = Math.round(performance.now() - startTime);
      this.lastPacketTime = Date.now();
      this.consecutiveErrors = 0;

      if (!this.isOnline) {
        this.isOnline = true;
        if (this.onConnectionChange) this.onConnectionChange('online', this.lastRttMs);
      }

      const normalized = this.normalizeTelemetry(json);
      if (this.onTelemetry) this.onTelemetry(normalized);

    } catch (err) {
      this.consecutiveErrors++;
      if (this.consecutiveErrors >= 2 && this.isOnline) {
        this.isOnline = false;
        if (this.onConnectionChange) this.onConnectionChange('offline', null);
      }
      if (this.onError) this.onError(err);
    }

    if (this.isPolling && !this.isDemoMode) {
      this.pollTimer = setTimeout(() => this.pollLoop(), this.pollIntervalMs);
    }
  }

  /**
   * Normalize response from ESP32 /api/status to standard structure
   */
  normalizeTelemetry(raw) {
    const isV2 = raw.proto === 2 || raw.proto === '2';

    // Parse Celsius floats or nulls
    const parseTemp = (val) => {
      if (val === null || val === undefined || val === 'null') return null;
      const num = parseFloat(val);
      return isNaN(num) ? null : num;
    };

    return {
      proto: raw.proto || 1,
      deviceId: raw.did || raw.device_id || 'NODE-WIFI',
      firmware: raw.fw || '2.0.0',
      state: raw.st || raw.state || 'IDLE',
      uptime: raw.up || raw.uptime || 0,
      utcEpochMs: raw.utc || raw.utc_ms || 0,
      sessionDegraded: raw.dg === 1 || raw.dg === true,
      dieTemp: raw.die ? parseFloat(raw.die) : null,
      top: parseTemp(raw.top),
      topStatus: raw.top_s || (raw.top !== null ? 'OK' : 'FAULT'),
      mid: parseTemp(raw.mid),
      midStatus: raw.mid_s || (raw.mid !== null ? 'OK' : 'FAULT'),
      bot: parseTemp(raw.bot),
      botStatus: raw.bot_s || (raw.bot !== null ? 'OK' : 'FAULT'),
      lat: raw.lat ? raw.lat / 1000000.0 : (raw.latitude || null),
      lon: raw.lon ? raw.lon / 1000000.0 : (raw.longitude || null),
      satellites: raw.sat || 0,
      timeSource: (raw.lat && raw.utc) ? 'GNSS_UTC' : (raw.ts || 'NONE'),
      rxTime: Date.now()
    };
  }
}

window.KrisheApi = new KrisheApiClient();
