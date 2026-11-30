"use strict";

// Plain JS dashboard: polls the REST API and renders with DOM APIs (textContent only, never
// innerHTML), so values coming from the API cannot inject markup.

const REFRESH_MS = 3000;

async function getJson(path) {
  const response = await fetch(path, { headers: { Accept: "application/json" } });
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
  const updated = document.getElementById("updated");
  try {
    const [summary, stations, sessions, cdrs] = await Promise.all([
      getJson("/api/stats/summary"),
      getJson("/api/stations"),
      getJson("/api/sessions?size=10"),
      getJson("/api/cdrs?size=10"),
    ]);
    renderSummary(summary);
    renderStations(stations);
    renderSessions(sessions);
    renderCdrs(cdrs);
    updated.textContent = "updated " + new Date().toLocaleTimeString();
  } catch (e) {
    updated.textContent = "cannot reach the API (" + e.message + ")";
  }
}

refresh();
setInterval(refresh, REFRESH_MS);
