/**
 * simulator.js - Realistic Biochar Pyrolysis Kiln Simulator
 * Provides live telemetry simulation matching ESP32 firmware v2 behavior.
 */

class KrisheSimulatorEngine {
  constructor() {
    this.interval = null;
    this.uptime = 240;
    this.phase = 'ACTIVE'; // IDLE, PREHEATING, ACTIVE, COOLDOWN, COMPLETE
    this.phaseProgress = 0.35;
    this.topTemp = 642.5;
    this.midTemp = 588.2;
    this.botTemp = 512.0;
    this.dieTemp = 36.4;
    this.subscribers = [];
  }

  start(callback) {
    if (callback) this.subscribers.push(callback);
    if (this.interval) return;

    this.interval = setInterval(() => {
      this.tick();
    }, 1000);
  }

  stop() {
    if (this.interval) {
      clearInterval(this.interval);
      this.interval = null;
    }
    this.subscribers = [];
  }

  tick() {
    this.uptime++;
    this.phaseProgress += 0.005;

    // Phase progression logic
    if (this.phaseProgress > 1.0) {
      this.phaseProgress = 0;
      const states = ['PREHEATING', 'ACTIVE', 'COOLDOWN', 'COMPLETE'];
      const nextIdx = (states.indexOf(this.phase) + 1) % states.length;
      this.phase = states[nextIdx];
    }

    // Realistic temperature fluctuations based on phase
    const noise = () => (Math.random() - 0.5) * 1.8;

    switch (this.phase) {
      case 'PREHEATING':
        this.topTemp = Math.min(450, this.topTemp + 2.5 + noise());
        this.midTemp = Math.min(380, this.midTemp + 2.1 + noise());
        this.botTemp = Math.min(310, this.botTemp + 1.6 + noise());
        break;
      case 'ACTIVE':
        this.topTemp = 650 + Math.sin(this.uptime * 0.05) * 45 + noise();
        this.midTemp = 590 + Math.sin(this.uptime * 0.05) * 38 + noise();
        this.botTemp = 520 + Math.sin(this.uptime * 0.05) * 30 + noise();
        break;
      case 'COOLDOWN':
        this.topTemp = Math.max(120, this.topTemp - 3.2 + noise());
        this.midTemp = Math.max(110, this.midTemp - 2.8 + noise());
        this.botTemp = Math.max(90, this.botTemp - 2.2 + noise());
        break;
      case 'COMPLETE':
        this.topTemp = Math.max(45, this.topTemp - 1.0 + noise());
        this.midTemp = Math.max(42, this.midTemp - 0.9 + noise());
        this.botTemp = Math.max(40, this.botTemp - 0.8 + noise());
        break;
      default:
        this.topTemp = 32.0 + noise();
        this.midTemp = 31.5 + noise();
        this.botTemp = 31.0 + noise();
        break;
    }

    this.dieTemp = 35.0 + Math.sin(this.uptime * 0.02) * 3.5;

    const sample = {
      proto: 2,
      deviceId: 'AABB42',
      firmware: '2.0.0',
      state: this.phase,
      uptime: this.uptime,
      utcEpochMs: Date.now(),
      sessionDegraded: false,
      dieTemp: parseFloat(this.dieTemp.toFixed(1)),
      top: parseFloat(this.topTemp.toFixed(2)),
      topStatus: 'OK',
      mid: parseFloat(this.midTemp.toFixed(2)),
      midStatus: 'OK',
      bot: parseFloat(this.botTemp.toFixed(2)),
      botStatus: 'OK',
      lat: 12.971598, // Bangalore, India
      lon: 77.594562,
      satellites: 9,
      timeSource: 'GNSS_UTC',
      rxTime: Date.now()
    };

    this.subscribers.forEach((cb) => cb(sample));
  }
}

window.KrisheSimulator = new KrisheSimulatorEngine();
