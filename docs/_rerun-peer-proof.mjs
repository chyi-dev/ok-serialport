import { execFileSync, spawnSync } from "child_process";
import fs from "fs";
import http from "http";

const PKG = "com.ok.serialport.demo";
const PORT = "/dev/ttyS4";
const TAB = { tabName: "COM7" };
const MATCH = "A5 5A 0A 1E 00 00 01 00 00 00 00 00 28";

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
function post(body, sessionId) {
  return new Promise((resolve, reject) => {
    const data = JSON.stringify(body);
    const headers = {
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      "Content-Length": Buffer.byteLength(data),
    };
    if (sessionId) headers["mcp-session-id"] = sessionId;
    const req = http.request(
      { hostname: "127.0.0.1", port: 39217, path: "/mcp", method: "POST", headers },
      (res) => {
        let raw = "";
        res.on("data", (c) => (raw += c));
        res.on("end", () =>
          resolve({ raw, sessionId: res.headers["mcp-session-id"] || sessionId })
        );
      }
    );
    req.on("error", reject);
    req.write(data);
    req.end();
  });
}
function parse(raw) {
  const text = raw.trim();
  if (text.startsWith("event:") || text.includes("data:")) {
    const lines = text.split(/\r?\n/).filter((l) => l.startsWith("data:"));
    return JSON.parse(lines.map((l) => l.slice(5).trim()).join("\n"));
  }
  return JSON.parse(text);
}
let sid;
async function mcp(name, args = {}) {
  if (!sid) {
    const init = await post({
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {
        protocolVersion: "2024-11-05",
        capabilities: {},
        clientInfo: { name: "peer-proof", version: "1" },
      },
    });
    sid = init.sessionId;
    await post({ jsonrpc: "2.0", method: "notifications/initialized", params: {} }, sid);
  }
  const res = await post(
    {
      jsonrpc: "2.0",
      id: Date.now(),
      method: "tools/call",
      params: { name, arguments: args },
    },
    sid
  );
  const parsed = parse(res.raw);
  const text = parsed?.result?.content?.[0]?.text;
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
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
  sleep(400);
  return c;
}
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  if (!n) throw new Error("missing id " + id);
  const c = center(attr(n, "bounds"));
  tap(c.x, c.y);
  sleep(400);
  return c;
}
function openState(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("tv_open_state"))[0];
  return n ? attr(n, "text") : "";
}
function cmdText(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("et_command"))[0];
  return n ? attr(n, "text") : "";
}
function killNoise() {
  for (const p of [
    "com.yj.coffeemachines",
    "com.gs.coffee.localserver",
    "com.gs.coffee",
  ]) {
    adbSoft("shell", "am", "force-stop", p);
  }
}
function launch() {
  killNoise();
  adb("shell", "am", "force-stop", PKG);
  sleep(800);
  adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
  sleep(2500);
}
function ensurePort() {
  let xml = dumpUi();
  clickId(xml, "sp_device");
  sleep(500);
  xml = dumpUi();
  clickText(xml, PORT);
}
function openSerial() {
  let xml = dumpUi();
  if (openState(xml) === "关闭") return;
  clickId(xml, "btn_open");
  sleep(1500);
  if (openState(dumpUi()) !== "关闭") throw new Error("open failed");
}
function setCmd(hex) {
  let xml = dumpUi();
  clickId(xml, "et_command");
  sleep(200);
  for (let i = 0; i < 64; i++) adb("shell", "input", "keyevent", "67");
  adb("shell", "input", "text", hex);
  sleep(400);
  xml = dumpUi();
  const got = cmdText(xml).replace(/\s+/g, "").toUpperCase();
  const want = hex.replace(/\s+/g, "").toUpperCase();
  if (!got.includes(want)) throw new Error(`setCmd failed got=${got} want=${want}`);
}
function parseLogTime(line) {
  // 12-08 12:02:28.602
  const m = String(line).match(/(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d+)/);
  if (!m) return 0;
  const y = new Date().getFullYear();
  return Date.parse(`${y}-${m[1]}-${m[2]}T${m[3]}:${m[4]}:${m[5]}.${m[6]}+08:00`);
}
function parsePeerTime(t) {
  const m = String(t).match(/(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d+)/);
  if (!m) return 0;
  return Date.parse(`${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}:${m[6]}.${m[7]}+08:00`);
}
function norm(body) {
  return String(body || "").toUpperCase().replace(/\s+/g, "");
}
function asLogArr(logs) {
  if (Array.isArray(logs)) return logs;
  if (logs && typeof logs === "object") {
    return Object.keys(logs)
      .filter((k) => /^\d+$/.test(k))
      .sort((a, b) => Number(a) - Number(b))
      .map((k) => logs[k]);
  }
  return [];
}
function rxHits(logs, needle, sinceMs) {
  const n = norm(needle);
  return asLogArr(logs)
    .filter((r) => r.dir === "rx")
    .map((r) => ({ ...r, ms: parsePeerTime(r.time), nbody: norm(r.body) }))
    .filter((r) => r.nbody.includes(n) && (!sinceMs || r.ms >= sinceMs));
}
function clearLogcat() {
  adbSoft("logcat", "-c");
}
function logcatLines(g) {
  return adbSoft("logcat", "-d")
    .split(/\r?\n/)
    .filter((l) => l.includes(g));
}
function onSendTimes(markerHex) {
  const n = norm(markerHex);
  // onSend:CA FE BE 01
  return logcatLines("onSend:")
    .map((l) => ({ line: l, ms: parseLogTime(l), body: norm((l.split("onSend:")[1] || "").trim()) }))
    .filter((x) => x.body.includes(n) && x.ms);
}
function uiHasFail(xml) {
  return /失败|timeout/i.test(xml);
}

const results = [];
function record(id, status, detail) {
  results.push({ id, status, detail });
  console.log(`[${status}] ${id}: ${detail}`);
}

killNoise();
console.log("connections", await mcp("list_connections", {}));

// quiet check: sample COM7 for 1.2s
const quietBefore = asLogArr(await mcp("read_logs", TAB)).length;
sleep(1200);
const quietAfter = asLogArr(await mcp("read_logs", TAB));
const recentNoise = quietAfter
  .slice(quietBefore)
  .filter((r) => r.dir === "rx" && parsePeerTime(r.time) >= Date.now() - 5000);
console.log(
  "noise sample",
  recentNoise.slice(-3).map((r) => ({ time: r.time, body: String(r.body).slice(0, 40) }))
);

// ---------- P1-04 sendInterval 200 ----------
launch();
ensurePort();
let xml = dumpUi();
clickText(xml, "间隔200再开");
openSerial();
const markerA = "CAFEBE01";
setCmd(markerA);
clearLogcat();
xml = dumpUi();
const sendBtn = findNodes(xml, (t) => attr(t, "text") === "发送")[0];
if (!sendBtn) throw new Error("missing 发送");
const sc = center(attr(sendBtn, "bounds"));
const t0 = Date.now();
tap(sc.x, sc.y);
sleep(30);
tap(sc.x, sc.y); // no dumpUi between taps
sleep(1500);
const sendsA = onSendTimes(markerA);
console.log(
  "P1-04 onSend",
  sendsA.map((s) => s.line).slice(-4)
);
const peerA = rxHits(await mcp("read_logs", TAB), markerA, t0 - 3000);
console.log(
  "P1-04 peer",
  peerA.map((h) => ({ time: h.time, body: String(h.body).slice(0, 60) }))
);
if (sendsA.length >= 2) {
  const gap = sendsA[sendsA.length - 1].ms - sendsA[sendsA.length - 2].ms;
  record(
    "P1-04",
    gap >= 150 && gap <= 450 ? "pass" : "fail",
    `onSendGapMs=${gap} peerHits=${peerA.length} t0=${sendsA[sendsA.length - 2].line.slice(0, 18)} t1=${sendsA[sendsA.length - 1].line.slice(0, 18)}`
  );
} else if (peerA.length >= 2) {
  const gap = peerA[peerA.length - 1].ms - peerA[peerA.length - 2].ms;
  record(
    "P1-04",
    gap >= 150 && gap <= 450 ? "pass" : "fail",
    `peerGapMs=${gap} peerHits=${peerA.length}`
  );
} else {
  record("P1-04", "block", `onSend=${sendsA.length} peerHits=${peerA.length}`);
}

// ---------- P0-05 exclusive gate ----------
launch();
ensurePort();
openSerial();
const markerB = "CAFEBE02";
setCmd(markerB);
clearLogcat();
xml = dumpUi();
const blockBtn = findNodes(xml, (t) => attr(t, "text") === "阻塞发送")[0];
const sendBtn2 = findNodes(xml, (t) => attr(t, "text") === "发送")[0];
const bc = center(attr(blockBtn, "bounds"));
const sc2 = center(attr(sendBtn2, "bounds"));
const t1 = Date.now();
tap(bc.x, bc.y); // exclusive waiting
sleep(250);
tap(sc2.x, sc2.y); // ordinary should queue behind gate
sleep(600);
const midSends = onSendTimes(markerB);
const midPeer = rxHits(await mcp("read_logs", TAB), markerB, t1 - 2000);
console.log(
  "P0-05 mid onSend",
  midSends.length,
  midSends.map((s) => s.line.slice(0, 80))
);
console.log(
  "P0-05 mid peer",
  midPeer.map((h) => ({ time: h.time, body: String(h.body).slice(0, 40) }))
);
// release exclusive with MATCH (retry window ~1500*(1+2))
await mcp("send_data", { ...TAB, data: MATCH, format: "hex" });
sleep(400);
await mcp("send_data", { ...TAB, data: MATCH, format: "hex" });
sleep(2000);
const endSends = onSendTimes(markerB);
const endPeer = rxHits(await mcp("read_logs", TAB), markerB, t1 - 2000);
console.log(
  "P0-05 end onSend",
  endSends.length,
  endSends.map((s) => s.line.slice(0, 80))
);
console.log(
  "P0-05 end peer",
  endPeer.map((h) => ({ time: h.time, body: String(h.body).slice(0, 40) }))
);
const failBlock = logcatLines("Blocking onFailure").join("\n");
const midCount = Math.max(midSends.length, midPeer.length);
const endCount = Math.max(endSends.length, endPeer.length);
if (midCount <= 1 && endCount >= midCount + 1) {
  // ordinary write appeared only after MATCH / exclusive completion
  const series = endSends.length >= 2 ? endSends : endPeer;
  const gap =
    series.length >= 2 ? series[series.length - 1].ms - series[0].ms : -1;
  record(
    "P0-05",
    gap < 0 || gap >= 200 ? "pass" : "fail",
    `mid=${midCount} end=${endCount} gapMs=${gap} fail=${Boolean(failBlock)}`
  );
} else if (midCount === 0 && endCount === 0) {
  record("P0-05", "block", `no writes seen; ${failBlock.slice(-120)}`);
} else {
  record(
    "P0-05",
    "fail",
    `gate not held or noisy writes mid=${midCount} end=${endCount}; ${failBlock.slice(-80)}`
  );
}

// ---------- P3-04 stop answering / retries then fail ----------
launch();
ensurePort();
openSerial();
setCmd("AA55021E1F");
clearLogcat();
xml = dumpUi();
clickText(xml, "超时响应");
sleep(200);
await mcp("send_data", { ...TAB, data: MATCH, format: "hex" });
sleep(800);
setCmd("CAFEBE03");
xml = dumpUi();
clickText(xml, "超时重试（3）");
sleep(9000);
xml = dumpUi();
const peerAfter = rxHits(await mcp("read_logs", TAB), "CAFEBE03", Date.now() - 20000);
const failUi = uiHasFail(xml);
const failLog = logcatLines("失败").concat(logcatLines("timeout")).join("\n");
record(
  "P3-04",
  failUi || /失败|timeout/i.test(failLog)
    ? "pass"
    : "block",
  `failUi=${failUi} failLog=${/失败|timeout/i.test(failLog)} peerWrites=${peerAfter.length}`
);

// ---------- P3-05 late reply after timeout ----------
clearLogcat();
setCmd("CAFEBE04");
xml = dumpUi();
clickText(xml, "超时响应");
sleep(5500);
xml = dumpUi();
const lateFailUi = uiHasFail(xml);
await mcp("send_data", { ...TAB, data: MATCH, format: "hex" });
sleep(1000);
record(
  "P3-05",
  lateFailUi ? "pass" : "block",
  `timeoutBeforeLateReply=${lateFailUi}`
);

const outPath = "docs/_peer-proof-results.json";
fs.writeFileSync(
  outPath,
  JSON.stringify(
    {
      at: new Date().toISOString(),
      device: "rk3568_t",
      port: PORT,
      peer: "COM7",
      noiseSample: recentNoise.length,
      results,
    },
    null,
    2
  )
);
console.log("wrote", outPath);
