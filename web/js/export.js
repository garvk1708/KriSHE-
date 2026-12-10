/**
 * export.js - KriSHE Carbon dMRV Telemetry Export Engine
 * Generates audit-compliant CSV and JSON for biochar carbon credit certification.
 */

class KrisheExportEngine {
  static exportCsv(records, filenamePrefix = 'krishe_carbon_session') {
    if (!records || records.length === 0) {
      alert('No telemetry records recorded in this session to export.');
      return;
    }

    const headers = [
      'Timestamp_ISO',
      'UTC_Epoch_ms',
      'Device_ID',
      'Kiln_State',
      'Top_Celsius',
      'Top_Status',
      'Mid_Celsius',
      'Mid_Status',
      'Bot_Celsius',
      'Bot_Status',
      'Latitude_Deg',
      'Longitude_Deg',
      'Satellites',
      'Die_Temp_C',
      'Degraded_Flag'
    ];

    const rows = records.map((r) => [
      new Date(r.utcEpochMs || r.rxTime).toISOString(),
      r.utcEpochMs || r.rxTime,
      `"${r.deviceId || 'NODE-WIFI'}"`,
      `"${r.state || 'UNKNOWN'}"`,
      r.top !== null ? r.top.toFixed(2) : '',
      `"${r.topStatus || ''}"`,
      r.mid !== null ? r.mid.toFixed(2) : '',
      `"${r.midStatus || ''}"`,
      r.bot !== null ? r.bot.toFixed(2) : '',
      `"${r.botStatus || ''}"`,
      r.lat !== null && r.lat !== undefined ? r.lat.toFixed(6) : '',
      r.lon !== null && r.lon !== undefined ? r.lon.toFixed(6) : '',
      r.satellites || 0,
      r.dieTemp !== null && r.dieTemp !== undefined ? r.dieTemp.toFixed(1) : '',
      r.sessionDegraded ? 1 : 0
    ]);

    const csvContent = [headers.join(','), ...rows.map(e => e.join(','))].join('\r\n');
    const blob = new Blob([csvContent], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    const ts = new Date().toISOString().replace(/[:.]/g, '-');
    link.setAttribute('href', url);
    link.setAttribute('download', `${filenamePrefix}_${ts}.csv`);
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
  }

  static exportJson(records, metadata = {}, filenamePrefix = 'krishe_dmrv_audit') {
    if (!records || records.length === 0) {
      alert('No telemetry records to export.');
      return;
    }

    const payload = {
      spec: 'KriSHE Carbon dMRV Protocol v2',
      exportedAt: new Date().toISOString(),
      metadata,
      sampleCount: records.length,
      records
    };

    const blob = new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    const ts = new Date().toISOString().replace(/[:.]/g, '-');
    link.setAttribute('href', url);
    link.setAttribute('download', `${filenamePrefix}_${ts}.json`);
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
  }
}

window.KrisheExport = KrisheExportEngine;
