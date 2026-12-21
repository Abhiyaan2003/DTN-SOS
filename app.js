/* DTN-SOS Dispatch Dashboard — Static Leaflet + MQTT.js (WSS) */
(function () {
  "use strict";

  const BROKER_WSS_URL = "wss://broker.hivemq.com:8884/mqtt";
  const DEFAULT_SESSION = "ABC123";
  const DEFAULT_CENTER = [22.5726, 88.3639]; // Kolkata demo center

  const TRIAGE = {
    4: { label: "Critical", color: "#FF4D3D" },
    3: { label: "Trapped",  color: "#F2622C" },
    2: { label: "Injured",  color: "#F5B84A" },
    1: { label: "Supplies", color: "#2FA8F0" },
  };

  // ─── State ────────────────────────────────────────────────────────────────
  const state = {
    sessionCode: resolveSessionFromUrl() || DEFAULT_SESSION,
    sessionToken: resolveTokenFromUrl(),
    client: null,
    packets: new Map(), // id -> normalized packet
    markers: new Map(), // id -> Leaflet marker
    gateways: new Map(), // gatewayId -> { gatewayId, lat, lon, status, ts }
    gatewayMarkers: new Map(), // gatewayId -> Leaflet marker
    dispatchLines: new Map(), // gatewayId -> Leaflet polyline
    userLocation: null, // [lat, lon]
    userMarker: null,
    duplicates: 0,
    invalid: 0,
    filter: "ALL",
    simCounter: 0,
  };

  // ─── DOM Refs ─────────────────────────────────────────────────────────────
  const sessionForm = document.getElementById("session-form");
  const sessionInput = document.getElementById("session-input");
  const tokenInput = document.getElementById("token-input");
  const btnLocate = document.getElementById("btn-locate");
  const btnSimulate = document.getElementById("btn-simulate");
  const btnClear = document.getElementById("btn-clear");
  const mqttDot = document.getElementById("mqtt-dot");
  const mqttText = document.getElementById("mqtt-text");
  const topicLabel = document.getElementById("topic-label");
  const emptyTopic = document.getElementById("empty-topic");

  const statReceived = document.getElementById("stat-received");
  const statPeople = document.getElementById("stat-people");
  const statDuplicates = document.getElementById("stat-duplicates");
  const statInvalid = document.getElementById("stat-invalid");
  const statLatency = document.getElementById("stat-latency");

  const feedList = document.getElementById("feed-list");
  const feedEmpty = document.getElementById("feed-empty");
  const feedCount = document.getElementById("feed-count");
  const gwList = document.getElementById("gw-list");
  const gwEmpty = document.getElementById("gw-empty");
  const gwCount = document.getElementById("gw-count");
  const gwTopicEl = document.getElementById("gw-topic");
  const filterChips = Array.from(document.querySelectorAll(".chip"));

  // ─── Leaflet Map Setup ────────────────────────────────────────────────────
  const mapEl = document.getElementById("map");
  const map = L.map("map", { zoomControl: true }).setView(DEFAULT_CENTER, 13);

  function resolveCartoKey() {
    const urlKey = new URLSearchParams(window.location.search).get("key");
    if (urlKey && urlKey.trim()) return urlKey.trim();
    if (window.DTN_CONFIG && typeof window.DTN_CONFIG.cartoApiKey === "string" && window.DTN_CONFIG.cartoApiKey.trim()) {
      return window.DTN_CONFIG.cartoApiKey.trim();
    }
    return "";
  }

  const cartoKey = resolveCartoKey();
  if (cartoKey) {
    L.tileLayer(`https://basemaps.cartocdn.com/rastertiles/dark_all/{z}/{x}/{y}.png?key=${encodeURIComponent(cartoKey)}`, {
      attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OSM</a> &copy; CARTO',
      maxZoom: 19,
    }).addTo(map);
  } else {
    mapEl.classList.add("osm-dark");
    L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
      attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
      maxZoom: 19,
    }).addTo(map);
  }

  function requestUserLocation(forceCenter) {
    if (!("geolocation" in navigator)) {
      btnLocate.textContent = "Location N/A";
      btnLocate.disabled = true;
      return;
    }

    btnLocate.textContent = "Locating…";
    navigator.geolocation.getCurrentPosition(
      (pos) => {
        const lat = pos.coords.latitude;
        const lon = pos.coords.longitude;
        state.userLocation = [lat, lon];

        if (state.userMarker) {
          state.userMarker.setLatLng([lat, lon]);
        } else {
          const userIcon = L.divIcon({
            className: "",
            iconSize: [14, 14],
            iconAnchor: [7, 7],
            html: `<div class="user-marker"></div>`,
          });
          state.userMarker = L.marker([lat, lon], { icon: userIcon, zIndexOffset: -100 })
            .addTo(map)
            .bindPopup("<strong>Your location</strong>");
        }

        if (forceCenter || state.packets.size === 0) {
          map.setView([lat, lon], 14, { animate: true });
        }
        btnLocate.textContent = "My location";
      },
      () => {
        btnLocate.textContent = "Location off";
      },
      { enableHighAccuracy: true, timeout: 10000, maximumAge: 60000 }
    );
  }

  // ─── Helpers ──────────────────────────────────────────────────────────────
  function resolveSessionFromUrl() {
    const params = new URLSearchParams(window.location.search);
    const s = params.get("s");
    return s ? s.trim().toUpperCase().replace(/[^A-Z0-9_-]/g, "") : "";
  }

  function resolveTokenFromUrl() {
    const params = new URLSearchParams(window.location.search);
    const t = params.get("t");
    return t ? t.trim() : "";
  }

  function isTokenValid(data) {
    if (!state.sessionToken) return true;
    return data && typeof data.token === "string" && data.token === state.sessionToken;
  }

  function topicFor(code) {
    return `dtnsos/${code}/packets`;
  }

  function statusTopicFor(code) {
    return `dtnsos/${code}/status`;
  }

  function gatewaysTopicFor(code) {
    return `dtnsos/${code}/gateways`;
  }

  function dispatchTopicFor(code, gatewayId) {
    return `dtnsos/${code}/dispatch/${gatewayId}`;
  }

  function haversineMeters(lat1, lon1, lat2, lon2) {
    const R = 6371000;
    const toRad = (d) => (d * Math.PI) / 180;
    const dLat = toRad(lat2 - lat1);
    const dLon = toRad(lon2 - lon1);
    const a =
      Math.sin(dLat / 2) ** 2 +
      Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
    return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0, 1 - a)));
  }

  function formatMeters(m) {
    return m < 1000 ? `${Math.round(m)} m` : `${(m / 1000).toFixed(1)} km`;
  }

  function setMqttStatus(status, label) {
    mqttDot.classList.remove("connected", "offline");
    if (status === "connected") mqttDot.classList.add("connected");
    if (status === "offline") mqttDot.classList.add("offline");
    mqttText.textContent = label;
  }

  function escapeHtml(str) {
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function formatAge(tsSec) {
    if (!tsSec) return "—";
    const diff = Math.max(0, Math.floor(Date.now() / 1000) - tsSec);
    if (diff < 60) return `${diff}s ago`;
    if (diff < 3600) return `${Math.floor(diff / 60)}m ago`;
    return `${Math.floor(diff / 3600)}h ago`;
  }

  function formatLatency(sec) {
    if (sec === null || sec === undefined || Number.isNaN(sec)) return "—";
    if (sec < 0) return `${sec}s (skew)`;
    if (sec < 60) return `${Math.round(sec)} s`;
    return `${(sec / 60).toFixed(1)} min`;
  }

  // ─── MQTT Connection ──────────────────────────────────────────────────────
  function connectMqtt(sessionCode, sessionToken) {
    if (state.client) {
      try { state.client.end(true); } catch (_) {}
      state.client = null;
    }

    state.sessionCode = sessionCode || DEFAULT_SESSION;
    if (typeof sessionToken === "string") {
      state.sessionToken = sessionToken.trim();
    }
    sessionInput.value = state.sessionCode;
    if (tokenInput) tokenInput.value = state.sessionToken;

    const topic = topicFor(state.sessionCode);
    const statusTopic = statusTopicFor(state.sessionCode);
    const gwTopic = gatewaysTopicFor(state.sessionCode);
    topicLabel.textContent = topic;
    emptyTopic.textContent = topic;
    if (gwTopicEl) gwTopicEl.textContent = gwTopic;

    const url = new URL(window.location.href);
    url.searchParams.set("s", state.sessionCode);
    if (state.sessionToken) {
      url.searchParams.set("t", state.sessionToken);
    } else {
      url.searchParams.delete("t");
    }
    window.history.replaceState({}, "", url.toString());

    if (typeof window.mqtt === "undefined") {
      setMqttStatus("offline", "MQTT.js unavailable");
      return;
    }

    setMqttStatus("connecting", "Connecting…");
    const client = window.mqtt.connect(BROKER_WSS_URL, {
      clientId: "dtnsos-web-" + Math.random().toString(16).slice(2, 10),
      clean: true,
      reconnectPeriod: 4000,
      connectTimeout: 10000,
    });
    state.client = client;

    client.on("connect", () => {
      setMqttStatus("connected", "Connected");
      client.subscribe([topic, statusTopic, gwTopic], { qos: 1 }, (err) => {
        if (err) setMqttStatus("offline", "Subscribe failed");
      });
    });

    client.on("reconnect", () => setMqttStatus("connecting", "Reconnecting…"));
    client.on("offline", () => setMqttStatus("offline", "Offline"));
    client.on("error", () => setMqttStatus("offline", "Broker error"));

    client.on("message", (msgTopic, payload) => {
      try {
        const data = JSON.parse(payload.toString());
        if (!isTokenValid(data)) {
          state.invalid++;
          renderStats();
          return;
        }
        if (msgTopic === statusTopic) {
          handleStatusUpdate(data);
        } else if (msgTopic === gwTopic) {
          handleGatewayPresence(data);
        } else {
          ingestPacket(data, false);
        }
      } catch (_) {
        state.invalid++;
        renderStats();
      }
    });
  }

  function removeGateway(gatewayId) {
    state.gateways.delete(gatewayId);
    const marker = state.gatewayMarkers.get(gatewayId);
    if (marker) {
      map.removeLayer(marker);
      state.gatewayMarkers.delete(gatewayId);
    }
    const line = state.dispatchLines.get(gatewayId);
    if (line) {
      map.removeLayer(line);
      state.dispatchLines.delete(gatewayId);
    }
  }

  function handleGatewayPresence(data) {
    if (!data || typeof data.gatewayId !== "string") return;
    if (String(data.status || "ONLINE").toUpperCase() === "OFFLINE") {
      removeGateway(data.gatewayId);
      renderGateways();
      return;
    }
    if (typeof data.lat !== "number" || typeof data.lon !== "number") return;
    const gw = {
      gatewayId: data.gatewayId,
      lat: data.lat,
      lon: data.lon,
      status: data.status || "ONLINE",
      ts: data.ts || Math.floor(Date.now() / 1000),
      lastSeenMs: Date.now(),
    };
    state.gateways.set(gw.gatewayId, gw);

    const existing = state.gatewayMarkers.get(gw.gatewayId);
    if (existing) {
      existing.setLatLng([gw.lat, gw.lon]);
    } else {
      const icon = L.divIcon({
        className: "",
        iconSize: [18, 18],
        iconAnchor: [9, 9],
        html: `<div class="gw-marker"></div>`,
      });
      const marker = L.marker([gw.lat, gw.lon], { icon }).addTo(map);
      marker.bindPopup(`<strong>Gateway ${escapeHtml(gw.gatewayId)}</strong><br/>${gw.lat.toFixed(4)}, ${gw.lon.toFixed(4)}`);
      state.gatewayMarkers.set(gw.gatewayId, marker);
    }
    renderGateways();
  }

  // Auto-prune gateways that stop sending heartbeats (e.g. app closed or battery died)
  setInterval(() => {
    const now = Date.now();
    let changed = false;
    for (const [id, gw] of state.gateways.entries()) {
      if (now - (gw.lastSeenMs || 0) > 25000) {
        removeGateway(id);
        changed = true;
      }
    }
    if (changed) {
      renderGateways();
    }
  }, 5000);

  function assignNearestVictim(gatewayId) {
    const gw = state.gateways.get(gatewayId);
    if (!gw) return;

    const candidates = Array.from(state.packets.values()).filter((p) => !p.rescued);
    if (candidates.length === 0) return;

    let nearest = null;
    let bestDist = Infinity;
    for (const pkt of candidates) {
      const d = haversineMeters(gw.lat, gw.lon, pkt.lat, pkt.lon);
      if (d < bestDist) {
        bestDist = d;
        nearest = pkt;
      }
    }
    if (!nearest) return;

    nearest.assignedTo = gw.gatewayId;
    const dispatchObj = {
      gatewayId: gw.gatewayId,
      id: nearest.id,
      ts: nearest.ts,
      lat: nearest.lat,
      lon: nearest.lon,
      triage: nearest.triage,
      headCount: nearest.headCount,
      text: nearest.text,
      ttlHours: 24,
      assignedAt: Math.floor(Date.now() / 1000),
    };
    if (state.sessionToken) {
      dispatchObj.token = state.sessionToken;
    }
    const dispatchPayload = JSON.stringify(dispatchObj);

    if (state.client && state.client.connected) {
      state.client.publish(dispatchTopicFor(state.sessionCode, gw.gatewayId), dispatchPayload, { qos: 1, retain: false });
    }

    const prevLine = state.dispatchLines.get(gw.gatewayId);
    if (prevLine) map.removeLayer(prevLine);
    const line = L.polyline(
      [
        [gw.lat, gw.lon],
        [nearest.lat, nearest.lon],
      ],
      { color: "#2FA8F0", weight: 2.5, dashArray: "6, 6" }
    ).addTo(map);
    state.dispatchLines.set(gw.gatewayId, line);
    map.fitBounds(line.getBounds(), { padding: [50, 50] });

    renderAll();
  }

  function renderGateways() {
    const gws = Array.from(state.gateways.values());
    gwCount.textContent = `${gws.length} online`;
    gwEmpty.style.display = gws.length === 0 ? "block" : "none";
    gwList.innerHTML = "";

    const hasCandidates = Array.from(state.packets.values()).some((p) => !p.rescued);

    for (const gw of gws) {
      const li = document.createElement("li");
      li.className = "gw-item";
      li.innerHTML = `
        <div class="gw-info">
          <div class="gw-title">
            <span class="dot dot-gateway"></span>
            <span class="mono">GW ${escapeHtml(gw.gatewayId)}</span>
          </div>
          <div class="gw-coords">${gw.lat.toFixed(4)}, ${gw.lon.toFixed(4)}</div>
        </div>
        <button class="btn-cream-sm" ${hasCandidates ? "" : "disabled"}>Assign nearest</button>
      `;
      const btn = li.querySelector("button");
      btn.addEventListener("click", (e) => {
        e.stopPropagation();
        assignNearestVictim(gw.gatewayId);
      });
      li.addEventListener("click", () => {
        map.setView([gw.lat, gw.lon], Math.max(map.getZoom(), 14), { animate: true });
      });
      gwList.appendChild(li);
    }
  }

  function handleStatusUpdate(data) {
    if (!data || typeof data.id !== "string") return;
    const pkt = state.packets.get(data.id);
    if (!pkt) return;
    if (String(data.status).toUpperCase() === "RESCUED") {
      pkt.rescued = true;
      const oldMarker = state.markers.get(pkt.id);
      if (oldMarker) map.removeLayer(oldMarker);
      addOrUpdateMarker(pkt);
      renderAll();
    }
  }

  // ─── Packet Ingestion & Validation ────────────────────────────────────────
  function ingestPacket(raw, isSimulated) {
    if (!raw || typeof raw.id !== "string" || typeof raw.lat !== "number" || typeof raw.lon !== "number") {
      state.invalid++;
      renderStats();
      return;
    }
    if (raw.lat < -90 || raw.lat > 90 || raw.lon < -180 || raw.lon > 180) {
      state.invalid++;
      renderStats();
      return;
    }

    if (state.packets.has(raw.id)) {
      state.duplicates++;
      renderStats();
      return;
    }

    const triageCode = TRIAGE[raw.triage] ? raw.triage : 1;
    const nowSec = Math.floor(Date.now() / 1000);
    const ts = typeof raw.ts === "number" ? raw.ts : nowSec;
    const receivedAt = typeof raw.receivedAt === "number" ? raw.receivedAt : nowSec;

    const pkt = {
      id: raw.id,
      ts,
      receivedAt,
      latencySec: receivedAt - ts,
      lat: raw.lat,
      lon: raw.lon,
      triage: triageCode,
      headCount: Math.max(1, Number(raw.headCount) || 1),
      text: typeof raw.text === "string" ? raw.text : "",
      gatewayId: typeof raw.gatewayId === "string" ? raw.gatewayId : "—",
      rssi: typeof raw.rssi === "number" ? raw.rssi : null,
      tokens: typeof raw.tokens === "number" ? raw.tokens : null,
      simulated: Boolean(isSimulated),
      rescued: false,
    };

    state.packets.set(pkt.id, pkt);
    addOrUpdateMarker(pkt);
    renderAll();
  }

  function addOrUpdateMarker(pkt) {
    const t = TRIAGE[pkt.triage];
    const markerColor = pkt.rescued ? "#4ADE80" : t.color;
    const icon = L.divIcon({
      className: "",
      iconSize: [18, 18],
      iconAnchor: [9, 9],
      html: `<div class="sos-marker${pkt.rescued ? " rescued" : ""}" style="background:${markerColor};color:${markerColor};"></div>`,
    });

    const marker = L.marker([pkt.lat, pkt.lon], { icon }).addTo(map);
    const peopleStr = pkt.headCount === 1 ? "1 person" : `${pkt.headCount} people`;
    const rssiStr = pkt.rssi !== null ? `${pkt.rssi} dBm` : "—";
    const tokensStr = pkt.tokens !== null ? `${pkt.tokens}` : "—";
    const badge = pkt.rescued
      ? `<span class="tag rescued">Rescued</span>`
      : (pkt.simulated ? `<span class="tag sim">Simulated</span>` : "");

    marker.bindPopup(`
      <div style="min-width:210px">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:6px">
          <strong style="color:${markerColor}">${t.label} · ${peopleStr}</strong>
          ${badge}
        </div>
        ${pkt.text ? `<div style="margin-bottom:6px">${escapeHtml(pkt.text)}</div>` : ""}
        <div style="color:#9c9ca2;font-size:12px">
          <div>ID: <span class="mono">${escapeHtml(pkt.id)}</span></div>
          <div>Coords: ${pkt.lat.toFixed(4)}, ${pkt.lon.toFixed(4)}</div>
          <div>Gateway: <span class="mono">${escapeHtml(pkt.gatewayId)}</span> · RSSI: ${rssiStr}</div>
          <div>Tokens: ${tokensStr} · Latency: ${formatLatency(pkt.latencySec)}</div>
        </div>
      </div>
    `);

    state.markers.set(pkt.id, marker);
    if (state.packets.size === 1) {
      map.setView([pkt.lat, pkt.lon], 14, { animate: true });
    }
  }

  // ─── Rendering ────────────────────────────────────────────────────────────
  function renderStats() {
    const list = Array.from(state.packets.values());
    statReceived.textContent = String(list.length);
    statPeople.textContent = String(list.reduce((sum, p) => sum + p.headCount, 0));
    statDuplicates.textContent = String(state.duplicates);
    statInvalid.textContent = String(state.invalid);

    const validLatencies = list.map((p) => p.latencySec).filter((v) => v >= 0);
    if (validLatencies.length > 0) {
      const avg = validLatencies.reduce((a, b) => a + b, 0) / validLatencies.length;
      statLatency.textContent = formatLatency(avg);
    } else if (list.length > 0) {
      statLatency.textContent = "skew";
    } else {
      statLatency.textContent = "—";
    }
  }

  function renderFeed() {
    const all = Array.from(state.packets.values()).sort((a, b) => b.receivedAt - a.receivedAt);
    const filtered = state.filter === "ALL" ? all : all.filter((p) => String(p.triage) === state.filter);

    feedCount.textContent = `${filtered.length} shown`;
    feedEmpty.style.display = all.length === 0 ? "block" : "none";
    feedList.innerHTML = "";

    for (const pkt of filtered) {
      const t = TRIAGE[pkt.triage];
      const peopleStr = pkt.headCount === 1 ? "1 person" : `${pkt.headCount} people`;
      const rightTag = pkt.rescued
        ? `<span class="tag rescued">Rescued</span>`
        : (pkt.assignedTo
            ? `<span class="tag assigned">→ GW ${escapeHtml(pkt.assignedTo)}</span>`
            : (pkt.simulated ? `<span class="tag sim">Simulated</span>` : `<span class="tag mono">${escapeHtml(pkt.id.slice(0, 8))}</span>`));
      const li = document.createElement("li");
      li.className = "feed-item";
      li.innerHTML = `
        <div class="feed-item-top">
          <div class="feed-item-title">
            <span class="dot" style="background:${pkt.rescued ? "#4ADE80" : t.color}"></span>
            <span>${t.label} · ${peopleStr}</span>
          </div>
          ${rightTag}
        </div>
        ${pkt.text ? `<div class="feed-item-msg">${escapeHtml(pkt.text)}</div>` : ""}
        <div class="feed-item-meta">
          <span>${formatAge(pkt.ts)}</span>
          <span>·</span>
          <span>GW ${escapeHtml(pkt.gatewayId)}</span>
          ${pkt.rssi !== null ? `<span>· ${pkt.rssi} dBm</span>` : ""}
          ${pkt.tokens !== null ? `<span>· ${pkt.tokens} tok</span>` : ""}
        </div>
      `;
      li.addEventListener("click", () => {
        const marker = state.markers.get(pkt.id);
        if (marker) {
          map.setView([pkt.lat, pkt.lon], Math.max(map.getZoom(), 15), { animate: true });
          marker.openPopup();
        }
      });
      feedList.appendChild(li);
    }
  }

  function renderAll() {
    renderStats();
    renderFeed();
    renderGateways();
  }

  // ─── Event Listeners ──────────────────────────────────────────────────────
  sessionForm.addEventListener("submit", (e) => {
    e.preventDefault();
    const cleaned = sessionInput.value.trim().toUpperCase().replace(/[^A-Z0-9_-]/g, "");
    const tok = tokenInput ? tokenInput.value.trim() : "";
    if (cleaned) connectMqtt(cleaned, tok);
  });

  filterChips.forEach((chip) => {
    chip.addEventListener("click", () => {
      filterChips.forEach((c) => c.classList.remove("active"));
      chip.classList.add("active");
      state.filter = chip.dataset.filter || "ALL";
      renderFeed();
    });
  });

  btnLocate.addEventListener("click", () => {
    requestUserLocation(true);
  });

  btnClear.addEventListener("click", () => {
    state.packets.clear();
    state.duplicates = 0;
    state.invalid = 0;
    for (const marker of state.markers.values()) {
      map.removeLayer(marker);
    }
    state.markers.clear();
    for (const line of state.dispatchLines.values()) {
      map.removeLayer(line);
    }
    state.dispatchLines.clear();
    renderAll();
  });

  btnSimulate.addEventListener("click", () => {
    const samples = [
      { triage: 4, headCount: 3, text: "Basement, water rising", dLat: 0.004, dLon: -0.003 },
      { triage: 3, headCount: 2, text: "Collapsed stairwell, 2nd floor", dLat: -0.005, dLon: 0.006 },
      { triage: 2, headCount: 1, text: "Leg fracture, cannot walk", dLat: 0.007, dLon: 0.004 },
      { triage: 1, headCount: 6, text: "Need drinking water & insulin", dLat: -0.003, dLon: -0.007 },
    ];
    const s = samples[state.simCounter % samples.length];
    state.simCounter++;
    const nowSec = Math.floor(Date.now() / 1000);
    const id = "sim" + Math.random().toString(16).slice(2, 15).padEnd(13, "0");
    const base = state.userLocation || DEFAULT_CENTER;

    ingestPacket(
      {
        id,
        ts: nowSec - (12 + state.simCounter * 7),
        receivedAt: nowSec,
        lat: base[0] + s.dLat + (Math.random() - 0.5) * 0.002,
        lon: base[1] + s.dLon + (Math.random() - 0.5) * 0.002,
        triage: s.triage,
        headCount: s.headCount,
        text: s.text,
        gatewayId: "sim-gw01",
        rssi: -68 - Math.floor(Math.random() * 18),
        tokens: 32,
      },
      true
    );
  });

  // Periodic age refresh every 10s
  setInterval(() => {
    if (state.packets.size > 0) renderFeed();
  }, 10000);

  // Boot
  connectMqtt(state.sessionCode, state.sessionToken);
  requestUserLocation(false);
})();

