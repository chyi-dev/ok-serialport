/**
 * Auto soak runner: adb-only. Peer reply comes from the lower device auto-ACK.
 *
 *   node docs/_run-soak.mjs --case P3-01
 *   node docs/_run-soak.mjs --case P3-02
 *   node docs/_run-soak.mjs --case P3-03
 *   node docs/_run-soak.mjs --case P3-01 --minutes 2
 */
import { execFileSync, spawnSync } from "child_process";
import fs from "fs";
import path from "path";

const PKG = "com.ok.serialport.demo";
const PORT = "/dev/ttyS4";
const MATCH = "A5 5A 0A 1E 00 00 01 00 00 00 00 00 28";
const CMD = "AA 55 02 1E 1F";

const CASES = {
  "P3-01": {
    button: "浸泡30m",
    minutes: 30,
    sampleEverySec: 5 * 60,
    failRate: 0.001,
    failAbs: null,
    queueHw: 20,
    cbHw: 64,
    rssCapMb: 8,
    rssAnchorSample: 1,
  },
  "P3-02": {
    button: "浸泡4h",
    minutes: 4 * 60,
    sampleEverySec: 10 * 60,
    failRate: null,
    failAbs: 3,
    queueHw: 999,
    cbHw: 32,
    rssCapMb: 4,
    rssAnchorSample: 1,
  },
  "P3-03": {
    button: "浸泡24h",
    minutes: 24 * 60,
    sampleEverySec: 60 * 60,
    failRate: null,
    failAbs: 10,
    queueHw: 999,
    cbHw: 32,
    rssCapMb: 8,
    rssAnchorSample: 1,
  },
};

function arg(name, def) {
  const i = process.argv.indexOf(name);
  if (i < 0 || i + 1 >= process.argv.length) return def;
  return process.argv[i + 1];
}

const caseId = arg("--case", "P3-01");
const cfg = CASES[caseId];
if (!cfg) {
  console.error("unknown --case", caseId);
  process.exit(1);
}
const overrideMin = arg("--minutes", null);
const runMinutes = overrideMin ? Number(overrideMin) : cfg.minutes;
const sampleEverySec = Math.min(
  cfg.sampleEverySec,
  Math.max(30, Math.floor((runMinutes * 60) / 4))
);

function sleep(ms) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
}
function adb(...args) {
  return execFileSync("adb", args, { encoding: "utf8" }).trim();
}
function adbSoft(...args) {
  const r = spawnSync("adb", args, { encoding: "utf8" });
  return ((r.stdout || "") + (r.stderr || "")).trim();
}
function dumpUi() {
  adb("shell", "uiautomator", "dump", "/sdcard/ui.xml");
  adb("pull", "/sdcard/ui.xml", "docs/_ui.xml");
  return fs.readFileSync("docs/_ui.xml", "utf8");
}
function attr(tag, name) {
  const m = tag.match(new RegExp(`${name}="([^"]*)"`));
  return m ? m[1] : "";
}
function findNodes(xml, pred) {
  const nodes = [];
  const re = /<node\b[^>]*>/g;
  let m;
  while ((m = re.exec(xml))) if (pred(m[0])) nodes.push(m[0]);
  return nodes;
}
function center(bounds) {
  const m = bounds.match(/\[(\d+),(\d+)\]\[(\d+),(\d+)\]/);
  return {
    x: Math.floor((Number(m[1]) + Number(m[3])) / 2),
    y: Math.floor((Number(m[2]) + Number(m[4])) / 2),
  };
}
function tap(x, y) {
  adb("shell", "input", "tap", String(x), String(y));
}
function clickText(xml, text) {
  const n = findNodes(xml, (t) => attr(t, "text") === text)[0];
  if (!n) throw new Error("missing " + text);
  const c = center(attr(n, "bounds"));
  tap(c.x, c.y);
  sleep(500);
}
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  if (!n) throw new Error("missing id " + id);
  const c = center(attr(n, "bounds"));
  tap(c.x, c.y);
  sleep(500);
}
function pid() {
  return adbSoft("shell", "pidof", PKG).trim().split(/\s+/)[0] || "";
}
function ttyFd(p) {
  if (!p) return -1;
  const out = adbSoft("shell", `ls -l /proc/${p}/fd 2>/dev/null | grep ttyS4 | wc -l`);
  const n = Number(String(out).trim().split(/\s+/).pop());
  return Number.isFinite(n) ? n : -1;
}
function serialThreads(p) {
  if (!p) return [];
  const tasks = adbSoft("shell", `ls /proc/${p}/task 2>/dev/null`);
  const ids = tasks.split(/\s+/).filter(Boolean);
  const names = [];
  for (const id of ids) {
    const name = adbSoft("shell", `cat /proc/${p}/task/${id}/comm 2>/dev/null`).trim();
    if (/^Serial/.test(name)) names.push(name);
  }
  return names;
}
function vmRssMb() {
  const mem = adbSoft("shell", "dumpsys", "meminfo", PKG);
  const m =
    mem.match(/TOTAL\s+(\d+)/) ||
    mem.match(/TOTAL PSS:\s+(\d+)/) ||
    mem.match(/Native Heap\s+(\d+)/);
  if (!m) return null;
  return Number(m[1]) / 1024;
}
function num(v, d = 0) {
  return typeof v === "number" && !Number.isNaN(v) ? v : d;
}
function allSoakLines() {
  const raw = adbSoft("logcat", "-d", "-s", "Ok-Serial:I");
  return raw.split(/\r?\n/).filter((l) => l.includes("SOAK:"));
}
function parseSoak(line) {
  const out = { raw: line };
  const re = /(\w+)=([^\s]+)/g;
  let m;
  while ((m = re.exec(line))) out[m[1]] = m[2];
  for (const k of [
    "requestsSent",
    "success",
    "failure",
    "timeout",
    "reconnects",
    "connectionLost",
    "framesDropped",
    "unmatched",
    "callbackErrors",
    "callbackSlow",
    "queueHw",
    "cbQueueHw",
    "queue",
    "inflight",
    "bytesSent",
    "bytesReceived",
  ]) {
    if (out[k] != null && out[k] !== "" && !Number.isNaN(Number(out[k]))) out[k] = Number(out[k]);
  }
  if (out.elapsedMin != null) out.elapsedMin = Number(out.elapsedMin);
  return out;
}
function bestSoak() {
  const parsed = allSoakLines().map(parseSoak);
  if (!parsed.length) return { raw: "" };
  parsed.sort((a, b) => num(a.requestsSent) - num(b.requestsSent));
  return parsed[parsed.length - 1];
}

const stamp = new Date()
  .toISOString()
  .replace(/[-:]/g, "")
  .replace(/\.\d+Z$/, "Z")
  .replace("T", "-");
const logDir = path.join("docs", "soak-logs");
fs.mkdirSync(logDir, { recursive: true });
const base = path.join(logDir, `${caseId}_${stamp}`);
const logPath = base + ".log";
const jsonPath = base + ".json";

function logLine(s) {
  const line = `[${new Date().toISOString()}] ${s}`;
  console.log(line);
  fs.appendFileSync(logPath, line + "\n");
}

const samples = [];
const meta = {
  caseId,
  button: cfg.button,
  runMinutes,
  sampleEverySec,
  startedAt: new Date().toISOString(),
  cmd: CMD,
  match: MATCH,
  port: PORT,
  peer: "device-auto-reply (no MCP send)",
};

logLine(`START case=${caseId} minutes=${runMinutes} sampleEverySec=${sampleEverySec} peer=device-auto-reply`);

for (const p of ["com.yj.coffeemachines", "com.gs.coffee.localserver", "com.gs.coffee"]) {
  adbSoft("shell", "am", "force-stop", p);
}
adbSoft("shell", "am", "force-stop", PKG);
sleep(800);
adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
sleep(2500);

let xml = dumpUi();
clickId(xml, "sp_device");
sleep(500);
xml = dumpUi();
clickText(xml, PORT);

adbSoft("logcat", "-c");
xml = dumpUi();
clickText(xml, cfg.button);
logLine("clicked " + cfg.button);
for (let i = 0; i < 30; i++) {
  sleep(500);
  const s = bestSoak();
  if (String(s.connected) === "true" || num(s.requestsSent) > 0 || s.phase === "sample") {
    logLine(
      `soak armed after ${i * 500}ms phase=${s.phase} connected=${s.connected} sent=${s.requestsSent}`
    );
    break;
  }
}
sleep(1000);

const endAt = Date.now() + runMinutes * 60_000;

function harvest(tag) {
  const p = pid();
  const soak = bestSoak();
  const sample = {
    tag,
    at: new Date().toISOString(),
    pid: p,
    fd: ttyFd(p),
    threads: serialThreads(p),
    rssMb: vmRssMb(),
    soak,
  };
  samples.push(sample);
  logLine(
    `SAMPLE tag=${tag} fd=${sample.fd} rssMb=${sample.rssMb} threads=${sample.threads.join(",") || "none"} soak=${soak.raw || "(none)"}`
  );
  return sample;
}

harvest("t0");

while (Date.now() < endAt) {
  const wait = Math.min(sampleEverySec * 1000, endAt - Date.now());
  if (wait > 0) sleep(wait);
  if (Date.now() >= endAt) break;
  harvest("periodic");
}

logLine("stopping soak");
try {
  clickText(dumpUi(), "停止浸泡");
} catch (e) {
  logLine("stop click: " + e.message);
}
sleep(12_000);
const drained = harvest("after_stop");
sleep(3_000);
const closed = harvest("after_close");

const soakFinal = bestSoak();
const sent = num(soakFinal.requestsSent);
const failure = num(soakFinal.failure);
const timeout = num(soakFinal.timeout);
const success = num(soakFinal.success);
const reconnects = num(soakFinal.reconnects);
const lost = num(soakFinal.connectionLost);
const dropped = num(soakFinal.framesDropped);
const cbErr = num(soakFinal.callbackErrors);
const queueHw = num(soakFinal.queueHw);
const cbHw = num(soakFinal.cbQueueHw);

const midSamples = samples.filter((s) => s.tag === "periodic" || s.tag === "t0");
const anchorIdx = Math.min(cfg.rssAnchorSample, Math.max(0, midSamples.length - 1));
const rss0 = midSamples[anchorIdx]?.rssMb;
const rss1 = closed.rssMb ?? drained.rssMb;
const rssDelta =
  rss0 != null && rss1 != null ? Number((rss1 - rss0).toFixed(2)) : null;

const reasons = [];
let status = "pass";

if (!soakFinal.raw && sent === 0) {
  status = "block";
  reasons.push("no SOAK stats harvested (device/adb?)");
}

const failBudget =
  cfg.failAbs != null ? cfg.failAbs : Math.max(1, Math.floor(sent * cfg.failRate));
if (sent > 0 && (failure > failBudget || timeout > failBudget)) {
  status = "fail";
  reasons.push(
    `failure/timeout over budget fail=${failure} timeout=${timeout} budget=${failBudget}`
  );
}
if (reconnects !== 0 || lost !== 0 || dropped !== 0 || cbErr !== 0) {
  status = "fail";
  reasons.push(
    `counters reconnects=${reconnects} lost=${lost} dropped=${dropped} cbErr=${cbErr}`
  );
}
if (cfg.queueHw < 999 && queueHw > cfg.queueHw) {
  status = "fail";
  reasons.push(`queueHw ${queueHw} > ${cfg.queueHw}`);
}
if (cbHw > cfg.cbHw) {
  status = "fail";
  reasons.push(`cbQueueHw ${cbHw} > ${cfg.cbHw}`);
}
const drainedSoak = drained.soak || {};
if (
  drained.tag === "after_stop" &&
  (num(drainedSoak.queue) > 0 || num(drainedSoak.inflight) > 0) &&
  drainedSoak.phase !== "closed" &&
  drainedSoak.phase !== "done"
) {
  status = status === "block" ? status : "fail";
  reasons.push(`drained queue=${drainedSoak.queue} inflight=${drainedSoak.inflight}`);
}

const liveFd = midSamples.map((s) => s.fd).filter((f) => f >= 0);
if (liveFd.length && liveFd.some((f) => f > 1)) {
  status = "fail";
  reasons.push(`live fd unexpected: ${liveFd.slice(0, 8).join(",")}`);
}
if (sent > 0 && liveFd.every((f) => f === 0)) {
  logLine("note: fd probe stayed 0 while requestsSent>0 (ignored)");
}
if (closed.fd > 0) {
  status = "fail";
  reasons.push(`after close fd=${closed.fd}`);
}
const badThreads = closed.threads.filter((t) => /^Serial/.test(t));
if (badThreads.length > 0) {
  status = "fail";
  reasons.push(`after close threads=${badThreads.join(",")}`);
}
if (rssDelta != null && rssDelta > cfg.rssCapMb) {
  status = "fail";
  reasons.push(`rssDeltaMb=${rssDelta} > ${cfg.rssCapMb}`);
}

if (status === "pass" && reasons.length === 0) reasons.push("all checks ok");
if (status === "pass" && reasons.length && reasons[0] !== "all checks ok") status = "fail";

const verdict = {
  case: caseId,
  status,
  reason: reasons.join("; "),
  requestsSent: sent,
  success,
  failure,
  timeout,
  rssDeltaMb: rssDelta,
  fdFinal: closed.fd,
  threadsAfterClose: closed.threads.join(",") || "none",
  runMinutes,
};

const verdictBlock = [
  "==== VERDICT ====",
  `case: ${verdict.case}`,
  `status: ${verdict.status}`,
  `reason: ${verdict.reason}`,
  `requestsSent: ${verdict.requestsSent} success: ${verdict.success} failure: ${verdict.failure} timeout: ${verdict.timeout}`,
  `rssDeltaMb: ${verdict.rssDeltaMb}  fdFinal: ${verdict.fdFinal}  threadsAfterClose: ${verdict.threadsAfterClose}`,
  "=================",
].join("\n");

logLine("\n" + verdictBlock);
fs.writeFileSync(jsonPath, JSON.stringify({ meta, samples, soakFinal, verdict }, null, 2));
logLine(`wrote ${logPath}`);
logLine(`wrote ${jsonPath}`);
console.log(verdictBlock);
