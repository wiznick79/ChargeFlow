// k6 load test: one virtual user = one OCPP 1.6J charging station CF-<1000 + VU number>.
//
// Per connection: BootNotification, then charging sessions back to back until the scenario ends:
// Authorize CARD-001, StartTransaction, six MeterValues one second apart with a rising
// Energy.Active.Import.Register, StopTransaction. The payloads are the ones the gateway validates
// (common/src/main/java/dev/chargeflow/common/ocpp/message) and the simulator sends.
//
// Run through scripts/load-test.ps1, which starts grafana/k6 in Docker and sets:
//   GATEWAY_URL   ws://.../ocpp (default ws://localhost:8080/ocpp)
//   STATIONS      peak number of stations (VUs)
//   RAMP_SECONDS  ramp from 0 to STATIONS (default 60)
//   HOLD_SECONDS  hold at STATIONS (default 300)
//
// Metrics: ocpp_call_rtt_ms (Trend, CALL sent -> CALLRESULT received, tagged by action) and
// sessions_completed (Counter, StopTransaction answered). Thresholds: p95 RTT < 500 ms, checks > 99 %.

import { WebSocket } from 'k6/websockets';
import { setTimeout } from 'k6/timers';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const GATEWAY_URL = __ENV.GATEWAY_URL || 'ws://localhost:8080/ocpp';
const STATIONS = parseInt(__ENV.STATIONS || '1', 10);
const RAMP_SECONDS = parseInt(__ENV.RAMP_SECONDS || '60', 10);
const HOLD_SECONDS = parseInt(__ENV.HOLD_SECONDS || '300', 10);

const ID_TAG = 'CARD-001';
const CONNECTOR_ID = 1;
const METER_VALUES_PER_SESSION = 6;
const METER_INTERVAL_MS = 1000;
const WH_PER_METER_VALUE = 50;      // rising energy register: +50 Wh per reading
const CALL_TIMEOUT_MS = 10000;      // no CALLRESULT within this time counts as a failed check
const SESSION_BUDGET_MS = 10000;    // do not start a session that cannot finish before the end

const rtt = new Trend('ocpp_call_rtt_ms', true);
const sessionsCompleted = new Counter('sessions_completed');

export const options = {
    scenarios: {
        stations: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: `${RAMP_SECONDS}s`, target: STATIONS },
                { duration: `${HOLD_SECONDS}s`, target: STATIONS },
            ],
            gracefulRampDown: '30s',
            gracefulStop: '30s',
        },
    },
    thresholds: {
        ocpp_call_rtt_ms: ['p(95)<500'],
        checks: ['rate>0.99'],
    },
    summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
};

// Per VU (station): the energy register keeps rising across sessions, unique ids never repeat.
// The random prefix keeps ids unique across test runs too: the gateway remembers replies per
// (station, unique id, payload) and would replay an identical Authorize from an earlier run as a
// duplicate instead of processing it.
let meterWh = 1000 + __VU * 10;
let callCounter = 0;
const idPrefix = Math.random().toString(36).slice(2, 10);

function sleepMs(ms) {
    return new Promise((resolve) => setTimeout(resolve, Math.max(0, ms)));
}

function now() {
    return new Date().toISOString();
}

/** Wraps one WebSocket in request/response calls matched by OCPP unique id. */
function connect(stationId) {
    const ws = new WebSocket(`${GATEWAY_URL}/${stationId}`, 'ocpp1.6');
    const pending = new Map();
    let closed = false;

    const failAll = (reason) => {
        for (const [, p] of pending) p.reject(new Error(reason));
        pending.clear();
    };

    const opened = new Promise((resolve, reject) => {
        ws.addEventListener('open', () => resolve());
        ws.addEventListener('error', (e) => {
            const reason = `websocket error: ${e.error}`;
            failAll(reason);
            reject(new Error(reason));
        });
        ws.addEventListener('close', () => {
            closed = true;
            failAll('websocket closed');
            reject(new Error('websocket closed before open'));
        });
    });

    ws.addEventListener('message', (e) => {
        let frame;
        try {
            frame = JSON.parse(e.data);
        } catch (err) {
            return;
        }
        const p = pending.get(frame[1]);
        if (p) {
            pending.delete(frame[1]);
            p.resolve(frame);
        }
    });

    const call = (action, payload) => {
        const uniqueId = `${idPrefix}-${__VU}-${++callCounter}`;
        return new Promise((resolve, reject) => {
            if (closed) {
                reject(new Error('websocket closed'));
                return;
            }
            const sentAt = Date.now();
            const timer = setTimeout(() => {
                if (pending.delete(uniqueId)) reject(new Error(`${action} timed out`));
            }, CALL_TIMEOUT_MS);
            pending.set(uniqueId, {
                resolve: (frame) => {
                    clearTimeout(timer);
                    rtt.add(Date.now() - sentAt, { action });
                    resolve(frame);
                },
                reject: (err) => {
                    clearTimeout(timer);
                    reject(err);
                },
            });
            ws.send(JSON.stringify([2, uniqueId, action, payload]));
        });
    };

    const close = () => {
        if (!closed) {
            closed = true;
            ws.close();
        }
    };

    return { opened, call, close };
}

/** One CALL plus its check: a CALLRESULT (type 3) that passes `accept`. */
async function callChecked(conn, action, payload, accept) {
    let frame = null;
    try {
        frame = await conn.call(action, payload);
    } catch (err) {
        frame = null;
    }
    const ok = frame !== null && frame[0] === 3 && (!accept || accept(frame[2]));
    check(frame, { [`${action} accepted`]: () => ok });
    if (!ok) throw new Error(`${action} failed: ${JSON.stringify(frame)}`);
    return frame[2];
}

async function runSession(conn) {
    const accepted = (p) => p && p.idTagInfo && p.idTagInfo.status === 'Accepted';
    await callChecked(conn, 'Authorize', { idTag: ID_TAG }, accepted);
    const start = await callChecked(conn, 'StartTransaction', {
        connectorId: CONNECTOR_ID, idTag: ID_TAG, meterStart: meterWh, timestamp: now(),
    }, (p) => accepted(p) && typeof p.transactionId === 'number');
    const transactionId = start.transactionId;

    for (let i = 0; i < METER_VALUES_PER_SESSION; i++) {
        await sleepMs(METER_INTERVAL_MS);
        meterWh += WH_PER_METER_VALUE;
        await callChecked(conn, 'MeterValues', {
            connectorId: CONNECTOR_ID,
            transactionId,
            meterValue: [{
                timestamp: now(),
                sampledValue: [{
                    value: String(meterWh), context: 'Sample.Periodic',
                    measurand: 'Energy.Active.Import.Register', unit: 'Wh',
                }],
            }],
        });
    }

    await callChecked(conn, 'StopTransaction', {
        transactionId, idTag: ID_TAG, meterStop: meterWh, timestamp: now(), reason: 'Local',
    });
    sessionsCompleted.add(1);
}

export default async function () {
    const deadline = exec.scenario.startTime + (RAMP_SECONDS + HOLD_SECONDS) * 1000;
    if (deadline - Date.now() < SESSION_BUDGET_MS) {
        // Too late for a whole session: idle until the scenario ends instead of reconnecting.
        await sleepMs(Math.max(deadline - Date.now(), 1000));
        return;
    }

    const stationId = `CF-${1000 + __VU}`;
    const conn = connect(stationId);
    let connected = false;
    try {
        await conn.opened;
        connected = true;
    } catch (err) {
        connected = false;
    }
    check(null, { 'websocket connected': () => connected });
    if (!connected) {
        await sleepMs(1000);
        return;
    }

    try {
        await callChecked(conn, 'BootNotification', {
            chargePointVendor: 'ChargeFlow k6', chargePointModel: 'K6-LOAD', firmwareVersion: '1.0.0',
        }, (p) => p && p.status === 'Accepted');
        while (deadline - Date.now() >= SESSION_BUDGET_MS) {
            await runSession(conn);
        }
    } catch (err) {
        // the failed check is already recorded; reconnect in the next iteration
        await sleepMs(1000);
    } finally {
        conn.close();
    }
}
