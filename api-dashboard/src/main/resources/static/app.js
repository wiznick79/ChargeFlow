"use strict";

// Plain JS dashboard: polls the REST API and renders with DOM APIs (textContent only, never
// HTML strings), so values coming from the API cannot inject markup.

const REFRESH_MS = 3000;

// The bearer token (only needed when the service runs with authentication on) lives in
// sessionStorage: it is gone when the tab closes and is never sent anywhere but our own API.
const TOKEN_KEY = "chargeflow.token";

// Fallback when sessionStorage is blocked (privacy settings): the token is kept in this page only,
// so it lasts until a reload or the next 401 instead of sending the user straight back to the form.
let memoryToken = null;

// Set once the token form has been shown: the service runs with authentication on.
let authRequired = false;

function getToken() {
  try {
    const stored = sessionStorage.getItem(TOKEN_KEY);
    return stored !== null ? stored : memoryToken;
  } catch (e) {
    return memoryToken;
  }
}

function storeToken(token) {
  try {
    sessionStorage.setItem(TOKEN_KEY, token);
    memoryToken = null;
  } catch (e) {
    memoryToken = token; // storage blocked
  }
}

function clearToken() {
  memoryToken = null;
  try {
    sessionStorage.removeItem(TOKEN_KEY);
  } catch (e) {
    // nothing stored
  }
}

function authHeaders() {
  const token = getToken();
  return token ? { Authorization: "Bearer " + token } : {};
}

function gateVisible() {
  return !document.getElementById("token-gate").hidden;
}

// Sign out is only useful while a token is stored. Swagger is behind the token on Azure and not
// routed, so its link goes away once a token is in use or the token form has been shown; with
// authentication off it stays.
function syncAuthControls() {
  const signedIn = getToken() !== null;
  document.getElementById("sign-out").hidden = !signedIn;
  document.getElementById("docs-link").hidden = signedIn || authRequired;
}

// Whenever the gate shows, nothing fetched with the previous token may stay on screen.
function clearData() {
  for (const id of ["stat-online", "stat-sessions", "stat-energy", "stat-revenue"]) {
    document.getElementById(id).textContent = "–";
  }
  for (const id of ["stations", "sessions", "cdrs"]) {
    document.querySelector("#" + id + " tbody").replaceChildren();
  }
  document.getElementById("updated").textContent = "sign-in required";
}

function showTokenGate(message) {
  clearData();
  document.getElementById("token-error").textContent = message;
  document.getElementById("token-gate").hidden = false;
  authRequired = true;
  syncAuthControls();
  document.getElementById("token-input").focus();
}

function hideTokenGate() {
  document.getElementById("token-error").textContent = "";
  document.getElementById("token-gate").hidden = true;
  syncAuthControls();
}

function signOut() {
  clearToken();
  showTokenGate("Enter a token to continue");
}

function submitToken(event) {
  event.preventDefault();
  const input = document.getElementById("token-input");
  const token = input.value.trim();
  if (token === "") {
    document.getElementById("token-error").textContent = "Enter a token to continue";
    return;
  }
  storeToken(token);
  input.value = "";
  hideTokenGate();
  refresh();
}

async function getJson(path) {
  const sent = getToken();
  const response = await fetch(path, { headers: { Accept: "application/json", ...authHeaders() } });
  if (response.status === 401) {
    // A response to a request sent before the user submitted a new token must not undo it.
    if (getToken() === sent) {
      clearToken();
      showTokenGate(sent ? "That token was not accepted" : "Enter a token to continue");
    }
    throw new Error(path + " -> HTTP 401");
  }
  if (!response.ok) {
    throw new Error(path + " -> HTTP " + response.status);
  }
  return response.json();
}

function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined && text !== null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function pill(text, kind) {
  return el("span", text, "pill " + kind);
}

function cell(content, className) {
  const td = document.createElement("td");
  if (className) td.className = className;
  if (content instanceof Node) td.appendChild(content);
  else td.textContent = content === undefined || content === null ? "–" : content;
  return td;
}

function fillTable(id, rows, columns) {
  const body = document.querySelector("#" + id + " tbody");
  body.replaceChildren();
  if (rows.length === 0) {
    const tr = document.createElement("tr");
    const td = cell("Nothing yet", "empty");
    td.colSpan = columns;
    tr.appendChild(td);
    body.appendChild(tr);
    return;
  }
  for (const cells of rows) {
    const tr = document.createElement("tr");
    cells.forEach((c) => tr.appendChild(c));
    body.appendChild(tr);
  }
}

const timeFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "short", timeStyle: "medium" });
const formatTime = (iso) => (iso ? timeFormat.format(new Date(iso)) : "–");
const kwh = (wh) => (wh === null || wh === undefined ? "–" : (wh / 1000).toFixed(2) + " kWh");

function money(amount, currency) {
  try {
    return new Intl.NumberFormat(undefined, { style: "currency", currency }).format(amount);
  } catch (e) {
    return amount + " " + currency;
  }
}

function statusKind(status) {
  switch (status) {
    case "AVAILABLE": case "COMPLETED": return "ok";
    case "CHARGING": case "PREPARING": case "FINISHING": case "ACTIVE": return "warn";
    case "FAULTED": return "bad";
    default: return "off";
  }
}

function renderSummary(s) {
  document.getElementById("stat-online").textContent = s.stationsOnline + " / " + s.stationsKnown;
  document.getElementById("stat-sessions").textContent = s.sessions.active + " / " + s.sessions.total;
  document.getElementById("stat-energy").textContent = kwh(s.totalEnergyWh);
  document.getElementById("stat-revenue").textContent =
    s.revenue.length === 0 ? "–" : s.revenue.map((r) => money(r.amount, r.currency)).join(" · ");
}

function renderStations(stations) {
  fillTable("stations", stations.map((s) => [
    cell(s.id),
    cell(pill(s.online ? "online" : "offline", s.online ? "ok" : "off")),
    cell(s.status ? pill(s.status, statusKind(s.status)) : "–"),
    cell(s.connectors.map((c) => c.id + ": " + (c.status || "?")).join("  ")),
    cell(s.latestPowerW === null || s.latestPowerW === undefined ? "–" : (s.latestPowerW / 1000).toFixed(1) + " kW", "num"),
    cell(formatTime(s.lastSeen)),
  ]), 6);
}

function renderSessions(page) {
  fillTable("sessions", page.items.map((s) => [
    cell(formatTime(s.startedAt)),
    cell(s.stationId),
    cell(s.idTag),
    cell(pill(s.status, statusKind(s.status))),
    cell(kwh(s.energyWh), "num"),
  ]), 5);
}

function renderCdrs(page) {
  fillTable("cdrs", page.items.map((c) => [
    cell(formatTime(c.stoppedAt)),
    cell(c.stationId),
    cell(kwh(c.energyWh), "num"),
    cell(c.idleMinutes + " min", "num"),
    cell(money(c.amount, c.currency), "num"),
    cell("v" + c.tariffVersion),
  ]), 6);
}

async function refresh() {
  if (gateVisible()) return; // waiting for a token: do not hammer the API
  const updated = document.getElementById("updated");
  const tokenAtStart = getToken();
  try {
    const [summary, stations, sessions, cdrs] = await Promise.all([
      getJson("/api/stats/summary"),
      getJson("/api/stations"),
      getJson("/api/sessions?size=10"),
      getJson("/api/cdrs?size=10"),
    ]);
    // Signed out (or the token changed) while the requests were in flight: drop the result.
    if (gateVisible() || getToken() !== tokenAtStart) return;
    renderSummary(summary);
    renderStations(stations);
    renderSessions(sessions);
    renderCdrs(cdrs);
    updated.textContent = "updated " + new Date().toLocaleTimeString();
  } catch (e) {
    updated.textContent = gateVisible() ? "sign-in required" : "cannot reach the API (" + e.message + ")";
  }
}

document.getElementById("token-form").addEventListener("submit", submitToken);
document.getElementById("sign-out").addEventListener("click", signOut);
syncAuthControls();
refresh();
setInterval(refresh, REFRESH_MS);
