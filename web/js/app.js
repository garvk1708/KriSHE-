/**
 * app.js - KriSHE Carbon Web App Main Controller
 * Orchestrates UI tabs, live telemetry updates, charts, alerts, and settings.
 */

document.addEventListener('DOMContentLoaded', () => {
  // --- UI Elements ---
  const elStatusPill = document.getElementById('connectionStatusPill');
  const elStatusText = document.getElementById('statusText');
  const elRttText = document.getElementById('rttText');
  const elAlertBanner = document.getElementById('alertBanner');
  const elAlertMsg = document.getElementById('alertMessage');
  const elAlertAction = document.getElementById('alertActionBtn');

  // Clock
  const elIstTime = document.getElementById('istTimeValue');
  const elIstDate = document.getElementById('istDateValue');
  const elSyncBadge = document.getElementById('syncSourceBadge');

  // Kiln State
  const elKilnStatePill = document.getElementById('kilnStatePill');
  const elDeviceId = document.getElementById('deviceIdVal');
  const elUptime = document.getElementById('uptimeVal');
  const elDieTemp = document.getElementById('dieTempVal');

  // Probes
  const elTopVal = document.getElementById('topTempVal');
  const elTopStatus = document.getElementById('topStatusBadge');
  const elTopDelta = document.getElementById('topDeltaVal');

  const elMidVal = document.getElementById('midTempVal');
  const elMidStatus = document.getElementById('midStatusBadge');
  const elMidDelta = document.getElementById('midDeltaVal');

  const elBotVal = document.getElementById('botTempVal');
  const elBotStatus = document.getElementById('botStatusBadge');
  const elBotDelta = document.getElementById('botDeltaVal');

  // GNSS
  const elGnssFix = document.getElementById('gnssFixVal');
  const elGnssCoords = document.getElementById('gnssCoordsVal');
  const elGnssSats = document.getElementById('gnssSatsVal');
  const elMapLink = document.getElementById('mapLinkBtn');

  // Audio & Settings State
  let audioEnabled = localStorage.getItem('krishe_sound') !== 'false';
  let tempUnit = localStorage.getItem('krishe_temp_unit') || 'C';
  let topOffset = parseFloat(localStorage.getItem('krishe_offset_top')) || 0.0;
  let midOffset = parseFloat(localStorage.getItem('krishe_offset_mid')) || 0.0;
  let botOffset = parseFloat(localStorage.getItem('krishe_offset_bot')) || 0.0;

  let lastState = 'IDLE';
  let lastPacketTs = 0;
  let recordedTelemetry = [];
  let prevSample = null;

  // Audio Synthesizer via Web Audio API
  let audioCtx = null;
  function playAlertChime(type) {
    if (!audioEnabled) return;
    try {
      if (!audioCtx) {
        audioCtx = new (window.AudioContext || window.webkitAudioContext)();
      }
      if (audioCtx.state === 'suspended') {
        audioCtx.resume();
      }
      const osc = audioCtx.createOscillator();
      const gain = audioCtx.createGain();
      osc.connect(gain);
      gain.connect(audioCtx.destination);

      if (type === 'active') {
        // Ascending alert chime for ACTIVE burn
        osc.frequency.setValueAtTime(440, audioCtx.currentTime);
        osc.frequency.exponentialRampToValueAtTime(880, audioCtx.currentTime + 0.2);
        gain.gain.setValueAtTime(0.15, audioCtx.currentTime);
        gain.gain.exponentialRampToValueAtTime(0.01, audioCtx.currentTime + 0.35);
        osc.start();
        osc.stop(audioCtx.currentTime + 0.35);
      } else if (type === 'cooldown') {
        // Descending chime for COOLDOWN
        osc.frequency.setValueAtTime(660, audioCtx.currentTime);
        osc.frequency.exponentialRampToValueAtTime(330, audioCtx.currentTime + 0.25);
        gain.gain.setValueAtTime(0.12, audioCtx.currentTime);
        gain.gain.exponentialRampToValueAtTime(0.01, audioCtx.currentTime + 0.35);
        osc.start();
        osc.stop(audioCtx.currentTime + 0.35);
      }
    } catch (e) {
      // Audio autoplay policy catch
    }
  }

  // Initialize Temperature Chart
  const chart = new KrisheTemperatureChart('chartCanvas');
  chart.setUnit(tempUnit);

  // --- Tab Navigation ---
  const tabButtons = document.querySelectorAll('.nav-tab-btn, .mobile-nav-item');
  const tabPanes = document.querySelectorAll('.tab-pane');

  function switchTab(targetTabId) {
    tabButtons.forEach(btn => {
      btn.classList.toggle('active', btn.dataset.tab === targetTabId);
    });
    tabPanes.forEach(pane => {
      pane.classList.toggle('active', pane.id === targetTabId);
    });

    if (targetTabId === 'tab-dashboard' || targetTabId === 'tab-analytics') {
      setTimeout(() => chart.resize(), 50);
    }
  }

  tabButtons.forEach(btn => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });

  // --- Quick Header Controls ---
  const btnToggleUnit = document.getElementById('btnToggleUnit');
  if (btnToggleUnit) {
    btnToggleUnit.textContent = `°${tempUnit}`;
    btnToggleUnit.addEventListener('click', () => {
      tempUnit = tempUnit === 'C' ? 'F' : 'C';
      localStorage.setItem('krishe_temp_unit', tempUnit);
      btnToggleUnit.textContent = `°${tempUnit}`;
      chart.setUnit(tempUnit);
      document.querySelectorAll('.unit-label').forEach(el => el.textContent = `°${tempUnit}`);
      if (prevSample) renderTelemetry(prevSample);
    });
  }

  const btnToggleSound = document.getElementById('btnToggleSound');
  if (btnToggleSound) {
    btnToggleSound.classList.toggle('active', audioEnabled);
    btnToggleSound.addEventListener('click', () => {
      audioEnabled = !audioEnabled;
      localStorage.setItem('krishe_sound', audioEnabled ? 'true' : 'false');
      btnToggleSound.classList.toggle('active', audioEnabled);
    });
  }

  const btnToggleDemo = document.getElementById('btnToggleDemo');
  if (btnToggleDemo) {
    btnToggleDemo.classList.toggle('active', window.KrisheApi.isDemoMode);
    btnToggleDemo.addEventListener('click', () => {
      const newMode = !window.KrisheApi.isDemoMode;
      window.KrisheApi.setDemoMode(newMode);
      btnToggleDemo.classList.toggle('active', newMode);
      if (newMode) {
        setAlertBanner('info', 'Switched to Demo Simulation Mode (Kiln burn simulated).', 'Stop Demo', () => {
          btnToggleDemo.click();
        });
      } else {
        clearAlertBanner();
      }
    });
  }

  // --- Probe Filters on Chart ---
  const chipTop = document.getElementById('chipTop');
  const chipMid = document.getElementById('chipMid');
  const chipBot = document.getElementById('chipBot');

  if (chipTop) chipTop.addEventListener('click', () => {
    chart.showTop = !chart.showTop;
    chipTop.classList.toggle('active', chart.showTop);
    chart.render();
  });
  if (chipMid) chipMid.addEventListener('click', () => {
    chart.showMid = !chart.showMid;
    chipMid.classList.toggle('active', chart.showMid);
    chart.render();
  });
  if (chipBot) chipBot.addEventListener('click', () => {
    chart.showBot = !chart.showBot;
    chipBot.classList.toggle('active', chart.showBot);
    chart.render();
  });

  // Time Range Buttons
  document.querySelectorAll('.time-range-btn').forEach(btn => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('.time-range-btn').forEach(b => b.classList.remove('active'));
      btn.classList.add('active');
      const sec = parseInt(btn.dataset.sec, 10);
      chart.setTimeWindow(sec);
    });
  });

  // --- Realtime Indian Standard Time (IST) Clock ---
  function updateClock() {
    const now = new Date();
    // Format IST (UTC +5:30)
    const istOptionsTime = {
      timeZone: 'Asia/Kolkata',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: true
    };
    const istOptionsDate = {
      timeZone: 'Asia/Kolkata',
      weekday: 'long',
      day: '2-digit',
      month: 'long',
      year: 'numeric'
    };

    if (elIstTime) elIstTime.textContent = now.toLocaleTimeString('en-US', istOptionsTime);
    if (elIstDate) elIstDate.textContent = `${now.toLocaleDateString('en-US', istOptionsDate)} • IST (UTC+05:30)`;

    // Check packet freshness
    if (lastPacketTs > 0) {
      const ageSec = Math.round((Date.now() - lastPacketTs) / 1000);
      if (ageSec > 5 && !window.KrisheApi.isDemoMode) {
        elStatusPill.className = 'status-pill offline';
        elStatusText.textContent = `STALE (${ageSec}s)`;
      }
    }
  }
  setInterval(updateClock, 1000);
  updateClock();

  // --- Alert Banner Helpers ---
  function setAlertBanner(type, msg, btnText, btnAction) {
    if (!elAlertBanner) return;
    elAlertBanner.className = `alert-banner active ${type}`;
    if (elAlertMsg) elAlertMsg.textContent = msg;
    if (btnText && btnAction) {
      elAlertAction.style.display = 'inline-block';
      elAlertAction.textContent = btnText;
      elAlertAction.onclick = btnAction;
    } else {
      elAlertAction.style.display = 'none';
    }
  }

  function clearAlertBanner() {
    if (elAlertBanner) {
      elAlertBanner.className = 'alert-banner';
    }
  }

  // --- Temperature Conversion & Formatting ---
  function formatTemp(celsius, offset = 0) {
    if (celsius === null || celsius === undefined) return '—';
    const calibratedC = celsius + offset;
    const finalVal = tempUnit === 'F' ? (calibratedC * 9) / 5 + 32 : calibratedC;
    return finalVal.toFixed(1);
  }

  // --- Telemetry Handler ---
  function renderTelemetry(data) {
    lastPacketTs = Date.now();
    prevSample = data;
    recordedTelemetry.push(data);
    if (recordedTelemetry.length > 5000) recordedTelemetry.shift();

    // Calibrate values for chart
    const topCal = data.top !== null ? data.top + topOffset : null;
    const midCal = data.mid !== null ? data.mid + midOffset : null;
    const botCal = data.bot !== null ? data.bot + botOffset : null;
    chart.addSample(topCal, midCal, botCal);

    // Update Probes Readout
    if (elTopVal) elTopVal.textContent = formatTemp(data.top, topOffset);
    if (elMidVal) elMidVal.textContent = formatTemp(data.mid, midOffset);
    if (elBotVal) elBotVal.textContent = formatTemp(data.bot, botOffset);

    // Probe Status Badges
    const updateProbeStatus = (el, status, offset) => {
      if (!el) return;
      el.className = `probe-status-badge status-${status}`;
      el.textContent = offset !== 0 && status === 'OK' ? `CAL (${offset > 0 ? '+' : ''}${offset.toFixed(1)}°)` : status;
    };
    updateProbeStatus(elTopStatus, data.topStatus, topOffset);
    updateProbeStatus(elMidStatus, data.midStatus, midOffset);
    updateProbeStatus(elBotStatus, data.botStatus, botOffset);

    // Kiln State
    if (elKilnStatePill) {
      elKilnStatePill.className = `state-hero-pill state-${data.state}`;
      elKilnStatePill.textContent = data.state;
    }

    if (data.state !== lastState) {
      if (data.state === 'ACTIVE') playAlertChime('active');
      if (data.state === 'COOLDOWN') playAlertChime('cooldown');
      lastState = data.state;
    }

    // Uptime formatting
    if (elUptime) {
      const h = Math.floor(data.uptime / 3600);
      const m = Math.floor((data.uptime % 3600) / 60);
      const s = data.uptime % 60;
      elUptime.textContent = `${h}h ${m.toString().padStart(2, '0')}m ${s.toString().padStart(2, '0')}s`;
    }

    if (elDeviceId) elDeviceId.textContent = data.deviceId;
    if (elDieTemp) elDieTemp.textContent = data.dieTemp !== null ? `${data.dieTemp.toFixed(1)} °C` : '—';

    // Time Sync Source Badge
    if (elSyncBadge) {
      if (data.timeSource === 'GNSS_UTC') {
        elSyncBadge.className = 'sync-badge atomic';
        elSyncBadge.textContent = 'GNSS ATOMIC SYNC';
      } else if (data.timeSource === 'RECONSTRUCTED') {
        elSyncBadge.className = 'sync-badge reconstructed';
        elSyncBadge.textContent = 'RECONSTRUCTED';
      } else {
        elSyncBadge.className = 'sync-badge none';
        elSyncBadge.textContent = 'NO TIME FIX';
      }
    }

    // GNSS Geospatial
    if (elGnssFix) {
      const hasFix = data.lat !== null && data.lon !== null;
      elGnssFix.textContent = hasFix ? 'LOCKED (3D FIX)' : 'SEARCHING...';
      elGnssFix.style.color = hasFix ? 'var(--status-ok)' : 'var(--status-warn)';

      if (elGnssCoords) {
        elGnssCoords.textContent = hasFix ? `${data.lat.toFixed(5)}° N, ${data.lon.toFixed(5)}° E` : '—';
      }
      if (elGnssSats) {
        elGnssSats.textContent = `${data.satellites} tracked`;
      }
      if (elMapLink && hasFix) {
        elMapLink.style.display = 'inline-block';
        elMapLink.href = `https://www.openstreetmap.org/?mlat=${data.lat}&mlon=${data.lon}&zoom=16`;
      }
    }

    // Degraded session alert
    if (data.sessionDegraded) {
      setAlertBanner('warning', 'Session Marked as Degraded: GNSS time loss or missing sensor data.', null, null);
    }

    // Append to live table if log pane exists
    appendLogRow(data);
  }

  // Append row to streaming table
  const logsTableBody = document.getElementById('logsTableBody');
  function appendLogRow(data) {
    if (!logsTableBody) return;
    const row = document.createElement('tr');
    const timeStr = new Date(data.utcEpochMs || data.rxTime).toLocaleTimeString('en-US', { hour12: false });
    const fmt = (v) => v !== null ? v.toFixed(1) : 'NULL';

    row.innerHTML = `
      <td>${timeStr}</td>
      <td><span class="probe-status-badge status-${data.state}" style="font-size:0.65rem;">${data.state}</span></td>
      <td style="color:var(--probe-top);">${fmt(data.top)}</td>
      <td style="color:var(--probe-mid);">${fmt(data.mid)}</td>
      <td style="color:var(--probe-bot);">${fmt(data.bot)}</td>
      <td>${data.dieTemp !== null ? data.dieTemp.toFixed(1) : '—'}</td>
      <td>${data.satellites}</td>
    `;

    logsTableBody.insertBefore(row, logsTableBody.firstChild);
    if (logsTableBody.children.length > 100) {
      logsTableBody.removeChild(logsTableBody.lastChild);
    }
  }

  // --- API Client Callbacks ---
  window.KrisheApi.onTelemetry = renderTelemetry;

  window.KrisheApi.onConnectionChange = (state, rttMs) => {
    if (state === 'online') {
      elStatusPill.className = 'status-pill online';
      elStatusText.textContent = 'ONLINE (WIFI)';
      if (elRttText && rttMs) elRttText.textContent = `${rttMs}ms`;
      clearAlertBanner();
    } else if (state === 'demo') {
      elStatusPill.className = 'status-pill demo';
      elStatusText.textContent = 'DEMO SIMULATOR';
      if (elRttText) elRttText.textContent = '4ms';
    } else {
      elStatusPill.className = 'status-pill offline';
      elStatusText.textContent = 'OFFLINE';
      if (elRttText) elRttText.textContent = '—';
      setAlertBanner('error', `Cannot reach Wi-Fi node at ${window.KrisheApi.baseUrl}. Connect to "KriSHE_Carbon_AP" or try Demo Mode.`, 'Run Demo', () => {
        window.KrisheApi.setDemoMode(true);
        if (btnToggleDemo) btnToggleDemo.classList.add('active');
      });
    }
  };

  window.KrisheApi.onError = (err) => {
    // Only show alert if multiple errors
    if (window.KrisheApi.consecutiveErrors >= 2 && !window.KrisheApi.isDemoMode) {
      setAlertBanner('warning', `Wi-Fi poll timeout (${window.KrisheApi.baseUrl}). Ensure you are connected to the ESP32 Access Point.`, 'Switch to Demo', () => {
        window.KrisheApi.setDemoMode(true);
        if (btnToggleDemo) btnToggleDemo.classList.add('active');
      });
    }
  };

  // --- Settings Form ---
  const inputIp = document.getElementById('settingApiUrl');
  const inputPoll = document.getElementById('settingPollMs');
  const inputOffTop = document.getElementById('settingOffsetTop');
  const inputOffMid = document.getElementById('settingOffsetMid');
  const inputOffBot = document.getElementById('settingOffsetBot');
  const btnSaveSettings = document.getElementById('btnSaveSettings');

  if (inputIp) inputIp.value = window.KrisheApi.baseUrl;
  if (inputPoll) inputPoll.value = window.KrisheApi.pollIntervalMs;
  if (inputOffTop) inputOffTop.value = topOffset;
  if (inputOffMid) inputOffMid.value = midOffset;
  if (inputOffBot) inputOffBot.value = botOffset;

  if (btnSaveSettings) {
    btnSaveSettings.addEventListener('click', () => {
      if (inputIp) window.KrisheApi.setBaseUrl(inputIp.value);
      if (inputPoll) window.KrisheApi.setPollInterval(parseInt(inputPoll.value, 10));

      topOffset = parseFloat(inputOffTop.value) || 0;
      midOffset = parseFloat(inputOffMid.value) || 0;
      botOffset = parseFloat(inputOffBot.value) || 0;

      localStorage.setItem('krishe_offset_top', topOffset);
      localStorage.setItem('krishe_offset_mid', midOffset);
      localStorage.setItem('krishe_offset_bot', botOffset);

      alert('Settings saved successfully!');
      switchTab('tab-dashboard');
    });
  }

  // --- Export Buttons ---
  const btnExportCsv = document.getElementById('btnExportCsv');
  const btnExportJson = document.getElementById('btnExportJson');

  if (btnExportCsv) {
    btnExportCsv.addEventListener('click', () => {
      window.KrisheExport.exportCsv(recordedTelemetry);
    });
  }
  if (btnExportJson) {
    btnExportJson.addEventListener('click', () => {
      window.KrisheExport.exportJson(recordedTelemetry, {
        deviceId: prevSample?.deviceId,
        firmware: prevSample?.firmware
      });
    });
  }

  // Start API client
  window.KrisheApi.start();
});
