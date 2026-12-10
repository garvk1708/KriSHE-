/**
 * chart.js - High-DPI Real-time Multi-probe Temperature Canvas Chart
 * Hardware-accelerated, glowing lines, crosshair scrubbing inspection.
 */

class KrisheTemperatureChart {
  constructor(canvasId) {
    this.canvas = document.getElementById(canvasId);
    if (!this.canvas) return;
    this.ctx = this.canvas.getContext('2d');

    this.samples = []; // Array of { time, top, mid, bot }
    this.showTop = true;
    this.showMid = true;
    this.showBot = true;
    this.unit = 'C'; // 'C' or 'F'
    this.timeWindowSec = 300; // 5 min default

    this.hoverX = null;
    this.hoverIndex = null;
    this.tooltipEl = document.getElementById('chartTooltip');

    this.colors = {
      top: '#ff7043',
      topGlow: 'rgba(255, 112, 67, 0.4)',
      topFill: 'rgba(255, 112, 67, 0.08)',
      mid: '#00e5ff',
      midGlow: 'rgba(0, 229, 255, 0.4)',
      midFill: 'rgba(0, 229, 255, 0.06)',
      bot: '#e040fb',
      botGlow: 'rgba(224, 64, 251, 0.4)',
      botFill: 'rgba(224, 64, 251, 0.05)',
      grid: 'rgba(255, 255, 255, 0.06)',
      axisText: '#64748b'
    };

    this.initEvents();
    this.resize();
    window.addEventListener('resize', () => this.resize());
  }

  resize() {
    if (!this.canvas) return;
    const rect = this.canvas.parentElement.getBoundingClientRect();
    const dpr = window.devicePixelRatio || 1;
    this.width = rect.width;
    this.height = rect.height;
    this.canvas.width = this.width * dpr;
    this.canvas.height = this.height * dpr;
    this.ctx.resetTransform();
    this.ctx.scale(dpr, dpr);
    this.render();
  }

  initEvents() {
    this.canvas.addEventListener('mousemove', (e) => {
      const rect = this.canvas.getBoundingClientRect();
      this.hoverX = e.clientX - rect.left;
      this.render();
      this.updateTooltip(e.clientX - rect.left, e.clientY - rect.top);
    });

    this.canvas.addEventListener('mouseleave', () => {
      this.hoverX = null;
      this.hoverIndex = null;
      if (this.tooltipEl) this.tooltipEl.style.opacity = '0';
      this.render();
    });

    this.canvas.addEventListener('touchmove', (e) => {
      if (e.touches.length > 0) {
        const rect = this.canvas.getBoundingClientRect();
        this.hoverX = e.touches[0].clientX - rect.left;
        this.render();
        this.updateTooltip(e.touches[0].clientX - rect.left, e.touches[0].clientY - rect.top);
      }
    }, { passive: true });

    this.canvas.addEventListener('touchend', () => {
      this.hoverX = null;
      if (this.tooltipEl) this.tooltipEl.style.opacity = '0';
      this.render();
    });
  }

  addSample(top, mid, bot) {
    const now = Date.now();
    this.samples.push({ time: now, top, mid, bot });

    // Keep up to 3600 samples (1 hour at 1 Hz)
    if (this.samples.length > 3600) {
      this.samples.shift();
    }

    this.render();
  }

  setTimeWindow(seconds) {
    this.timeWindowSec = seconds;
    this.render();
  }

  setUnit(unit) {
    this.unit = unit;
    this.render();
  }

  convertTemp(val) {
    if (val === null || val === undefined) return null;
    return this.unit === 'F' ? (val * 9) / 5 + 32 : val;
  }

  render() {
    if (!this.ctx || !this.width || !this.height) return;

    const ctx = this.ctx;
    const w = this.width;
    const h = this.height;
    const padL = 48;
    const padR = 20;
    const padT = 20;
    const padB = 30;
    const plotW = w - padL - padR;
    const plotH = h - padT - padB;

    ctx.clearRect(0, 0, w, h);

    // Filter samples within selected time window
    const now = Date.now();
    const cutoff = this.timeWindowSec === 0 ? 0 : now - (this.timeWindowSec * 1000);
    const visibleSamples = this.samples.filter(s => s.time >= cutoff);

    if (visibleSamples.length < 2) {
      // Draw placeholder empty grid
      ctx.fillStyle = this.colors.axisText;
      ctx.font = '12px Outfit, sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText('Waiting for live telemetry stream...', w / 2, h / 2);
      return;
    }

    // Determine min and max temperatures for auto-scaling
    let minT = Infinity;
    let maxT = -Infinity;

    visibleSamples.forEach(s => {
      const vals = [];
      if (this.showTop && s.top !== null) vals.push(this.convertTemp(s.top));
      if (this.showMid && s.mid !== null) vals.push(this.convertTemp(s.mid));
      if (this.showBot && s.bot !== null) vals.push(this.convertTemp(s.bot));

      vals.forEach(v => {
        if (v < minT) minT = v;
        if (v > maxT) maxT = v;
      });
    });

    if (minT === Infinity) {
      minT = this.unit === 'F' ? 70 : 20;
      maxT = this.unit === 'F' ? 1400 : 800;
    } else {
      // Add padding to range
      const span = Math.max(20, maxT - minT);
      minT = Math.floor(Math.max(0, minT - span * 0.1));
      maxT = Math.ceil(maxT + span * 0.15);
    }

    // Draw Y-Axis grid lines & labels
    const gridSteps = 5;
    ctx.font = '10px "JetBrains Mono", monospace';
    ctx.textAlign = 'right';
    ctx.textBaseline = 'middle';

    for (let i = 0; i <= gridSteps; i++) {
      const frac = i / gridSteps;
      const y = padT + plotH - (frac * plotH);
      const val = Math.round(minT + frac * (maxT - minT));

      ctx.strokeStyle = this.colors.grid;
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(padL, y);
      ctx.lineTo(padL + plotW, y);
      ctx.stroke();

      ctx.fillStyle = this.colors.axisText;
      ctx.fillText(`${val}°`, padL - 8, y);
    }

    // Time scaling
    const tStart = visibleSamples[0].time;
    const tEnd = visibleSamples[visibleSamples.length - 1].time;
    const tSpan = Math.max(1000, tEnd - tStart);

    const getX = (t) => padL + ((t - tStart) / tSpan) * plotW;
    const getY = (val) => padT + plotH - ((val - minT) / (maxT - minT)) * plotH;

    // Draw Series helper
    const drawSeries = (key, strokeColor, glowColor, fillColor) => {
      ctx.save();
      ctx.beginPath();
      let hasStarted = false;

      // Draw path
      for (let i = 0; i < visibleSamples.length; i++) {
        const s = visibleSamples[i];
        const rawVal = s[key];
        if (rawVal === null || rawVal === undefined) {
          hasStarted = false;
          continue;
        }

        const x = getX(s.time);
        const y = getY(this.convertTemp(rawVal));

        if (!hasStarted) {
          ctx.moveTo(x, y);
          hasStarted = true;
        } else {
          ctx.lineTo(x, y);
        }
      }

      ctx.strokeStyle = strokeColor;
      ctx.lineWidth = 2.4;
      ctx.shadowColor = glowColor;
      ctx.shadowBlur = 10;
      ctx.stroke();
      ctx.restore();
    };

    if (this.showBot) drawSeries('bot', this.colors.bot, this.colors.botGlow, this.colors.botFill);
    if (this.showMid) drawSeries('mid', this.colors.mid, this.colors.midGlow, this.colors.midFill);
    if (this.showTop) drawSeries('top', this.colors.top, this.colors.topGlow, this.colors.topFill);

    // Crosshair Hover Inspection
    if (this.hoverX !== null && this.hoverX >= padL && this.hoverX <= padL + plotW) {
      const hoverTime = tStart + ((this.hoverX - padL) / plotW) * tSpan;
      // Find closest sample
      let closestIdx = 0;
      let minDiff = Infinity;
      for (let i = 0; i < visibleSamples.length; i++) {
        const diff = Math.abs(visibleSamples[i].time - hoverTime);
        if (diff < minDiff) {
          minDiff = diff;
          closestIdx = i;
        }
      }

      this.hoverIndex = closestIdx;
      const targetSample = visibleSamples[closestIdx];
      const targetX = getX(targetSample.time);

      // Draw vertical cursor line
      ctx.save();
      ctx.strokeStyle = 'rgba(255, 255, 255, 0.3)';
      ctx.lineWidth = 1;
      ctx.setLineDash([4, 4]);
      ctx.beginPath();
      ctx.moveTo(targetX, padT);
      ctx.lineTo(targetX, padT + plotH);
      ctx.stroke();

      // Draw dots on curves
      const drawDot = (val, color) => {
        if (val === null) return;
        const cy = getY(this.convertTemp(val));
        ctx.beginPath();
        ctx.arc(targetX, cy, 4.5, 0, Math.PI * 2);
        ctx.fillStyle = color;
        ctx.shadowColor = color;
        ctx.shadowBlur = 8;
        ctx.fill();
        ctx.strokeStyle = '#fff';
        ctx.lineWidth = 1.5;
        ctx.stroke();
      };

      if (this.showTop && targetSample.top !== null) drawDot(targetSample.top, this.colors.top);
      if (this.showMid && targetSample.mid !== null) drawDot(targetSample.mid, this.colors.mid);
      if (this.showBot && targetSample.bot !== null) drawDot(targetSample.bot, this.colors.bot);
      ctx.restore();
    }
  }

  updateTooltip(mouseX, mouseY) {
    if (!this.tooltipEl || this.hoverIndex === null) return;

    const visibleSamples = this.samples.filter(s => {
      const cutoff = this.timeWindowSec === 0 ? 0 : Date.now() - (this.timeWindowSec * 1000);
      return s.time >= cutoff;
    });

    const s = visibleSamples[this.hoverIndex];
    if (!s) return;

    const timeStr = new Date(s.time).toLocaleTimeString('en-US', { hour12: false });
    const fmt = (v) => v !== null ? `${this.convertTemp(v).toFixed(1)}°${this.unit}` : 'DISC';

    this.tooltipEl.innerHTML = `
      <div style="font-weight:700; margin-bottom:4px; color:#cbd5e1;">${timeStr}</div>
      <div style="display:flex; flex-direction:column; gap:2px;">
        <span style="color:${this.colors.top}">Top: <b>${fmt(s.top)}</b></span>
        <span style="color:${this.colors.mid}">Mid: <b>${fmt(s.mid)}</b></span>
        <span style="color:${this.colors.bot}">Bot: <b>${fmt(s.bot)}</b></span>
      </div>
    `;

    const wrapRect = this.canvas.parentElement.getBoundingClientRect();
    let left = mouseX + 15;
    let top = mouseY - 40;

    if (left + 140 > wrapRect.width) left = mouseX - 145;
    if (top < 10) top = 10;

    this.tooltipEl.style.left = `${left}px`;
    this.tooltipEl.style.top = `${top}px`;
    this.tooltipEl.style.opacity = '1';
  }
}
