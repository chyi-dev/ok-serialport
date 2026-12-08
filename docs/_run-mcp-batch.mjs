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
        clientInfo: { name: "mcp-batch", version: "1" },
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
  sleep(500);
  return c;
}
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  if (!n) throw new Error("missing id " + id);
  const c = center(attr(n, "bounds"));
  tap(c.x, c.y);
  sleep(500);
  return c;
}
function openState(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("tv_open_state"))[0];
  return n ? attr(n, "text") : "";
}
function killNoise() {
  for (const p of ["com.yj.coffeemachines", "com.gs.coffee.localserver", "com.gs.coffee"]) {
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
  sleep(1800);
  if (openState(dumpUi()) !== "关闭") throw new Error("open failed");
}
function closeSerial() {
  let xml = dumpUi();
  if (openState(xml) !== "关闭") return;
  clickId(xml, "btn_open");
  sleep(1200);
}
function clearLogcat() {
  adbSoft("logcat", "-c");
}
function logcat() {
  return adbSoft("logcat", "-d");
}
function lines(grep) {
  return logcat()
    .split(/\r?\n/)
    .filter((l) => l.includes(grep));
}
function onSendLines() {
  return lines("onSend:");
}
function parseLogTime(line) {
  const m = String(line).match(/(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d+)/);
  if (!m) return 0;
  const y = new Date().getFullYear();
  return Date.parse(`${y}-${m[1]}-${m[2]}T${m[3]}:${m[4]}:${m[5]}.${m[6]}+08:00`);
}
function tapLabel(label) {
  const xml = dumpUi();
  clickText(xml, label);
}
async function peerHex(hex) {
  await mcp("send_data", { ...TAB, data: hex, format: "hex" });
}

const results = [];
function record(id, status, detail) {
  results.push({ id, status, detail });
  console.log(`[${status}] ${id}: ${detail}`);
}

async function freshSession() {
  launch();
  ensurePort();
  openSerial();
}

async function runP115() {
  clearLogcat();
  tapLabel("超时800重试1");
  sleep(2800);
  const sends = onSendLines().filter((l) => /DE AD BE EF 15|DEADBEEF15/i.test(l.replace(/\s/g, "")) || l.includes("DE AD BE EF"));
  const allSend = onSendLines();
  const fails = lines("P115:").filter((l) => l.includes("fail") || l.includes("phase=DATA"));
  const ok =
    allSend.length >= 2 &&
    allSend.length <= 3 &&
    fails.some((l) => /phase=DATA|timeout/i.test(l));
  record(
    "P1-15",
    ok ? "pass" : allSend.length ? "fail" : "block",
    `onSend=${allSend.length} p115=${fails.slice(-2).join(" | ").slice(0, 200)}`
  );
}

async function runP306() {
  clearLogcat();
  tapLabel("永远NAK配置");
  for (let i = 0; i < 6; i++) {
    sleep(350);
    await peerHex("15");
  }
  sleep(1500);
  const sends = onSendLines();
  const nak = lines("P306:").concat(lines("Nak"));
  const fail = nak.some((l) => /fail|Nak|NAK/i.test(l));
  const status =
    sends.length >= 3 && sends.length <= 4 && fail
      ? "pass"
      : sends.length
        ? "fail"
        : "block";
  record("P3-06", status, `onSend=${sends.length} nakLog=${fail}`);
}

async function runP217() {
  clearLogcat();
  tapLabel("双截止500");
  sleep(3500);
  const fails = lines("P217:").filter((l) => l.includes("fail"));
  const sends = onSendLines();
  record(
    "P2-17",
    fails.length === 1 ? "pass" : fails.length > 1 ? "fail" : "block",
    `failCount=${fails.length} onSend=${sends.length}`
  );
}

async function runP201() {
  clearLogcat();
  tapLabel("空包发送");
  sleep(2000);
  const ff = lines("P201FF:");
  const w = lines("P201W:").filter((l) => /fail|phase=DATA/i.test(l));
  const connected = openState(dumpUi()) === "关闭";
  record(
    "P2-01",
    ff.some((l) => l.includes("complete")) && w.length >= 1 && connected
      ? "pass"
      : "block",
    `ff=${ff.length} waitFail=${w.length} connected=${connected}`
  );
}

async function runP107() {
  clearLogcat();
  tapLabel("双规则连发");
  sleep(400);
  await peerHex("B1");
  sleep(200);
  await peerHex("A1");
  sleep(1200);
  const aOk = lines("P107A:").some((l) => /ok|complete/i.test(l));
  const bOk = lines("P107B:").some((l) => /ok|complete/i.test(l));
  clearLogcat();
  tapLabel("全局兜底连发");
  sleep(2000);
  await peerHex("F1");
  sleep(150);
  await peerHex("F2");
  sleep(3500);
  const g1 = lines("P107G1:");
  const g2 = lines("P107G2:");
  const g1Done = g1.some((l) => /ok|complete/i.test(l));
  const g2Fail = g2.some((l) => /fail/i.test(l));
  const dual = aOk && bOk;
  const global = g1Done && g2Fail;
  record(
    "P1-07",
    dual && global ? "pass" : dual || global ? "fail" : "block",
    `dual A=${aOk} B=${bOk}; global g1Done=${g1Done} g2Fail=${g2Fail}`
  );
}

async function runP108() {
  // ensure raw mode
  try {
    tapLabel("RawChunk再开");
    sleep(2000);
  } catch {}
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  tapLabel("P1-08 探针");
  sleep(600);
  await peerHex("55 22");
  sleep(120);
  await peerHex("11");
  sleep(120);
  await peerHex("99");
  sleep(1200);
  const after = lines("P108:").slice(-8);
  const joined = after.join("\n");
  const phaseOk =
    /data55=[1-9]/.test(joined) &&
    /dataMiss=0/.test(joined) &&
    /unmatched=[1-9]/.test(joined) &&
    /success=[1-9]/.test(joined);
  const last = after[after.length - 1] || "";
  const m = last.match(
    /trafficRx=(\d+) data55=(\d+) dataMiss=(\d+) unmatched=(\d+) onSend=(\d+) success=(\d+)/
  );
  clearLogcat();
  tapLabel("P1-08 移除监听");
  sleep(400);
  await peerHex("55 22");
  sleep(100);
  await peerHex("11");
  sleep(100);
  await peerHex("99");
  sleep(800);
  const afterRm = lines("P108:").filter((l) => !l.includes("phase=removed"));
  let grew = false;
  if (m) {
    for (const l of afterRm) {
      const n = l.match(
        /trafficRx=(\d+) data55=(\d+) dataMiss=(\d+) unmatched=(\d+) onSend=(\d+) success=(\d+)/
      );
      if (!n) continue;
      if (
        Number(n[1]) > Number(m[1]) ||
        Number(n[2]) > Number(m[2]) ||
        Number(n[4]) > Number(m[4])
      ) {
        grew = true;
      }
    }
  }
  record(
    "P1-08",
    phaseOk && !grew ? "pass" : phaseOk && grew ? "fail" : "block",
    `phaseOk=${phaseOk} grewAfterRemove=${grew} sample=${joined.slice(0, 220)}`
  );
}

async function runP114() {
  clearLogcat();
  tapLabel("收06当数据");
  sleep(400);
  await peerHex("06");
  sleep(1000);
  const ok06 = lines("P114:").some((l) => /ok|complete/i.test(l));
  clearLogcat();
  tapLabel("ACK classify抛");
  sleep(400);
  await peerHex("06");
  sleep(2500);
  const throwLines = lines("P114:");
  record(
    "P1-14",
    ok06 ? "pass" : "block",
    `recv06=${ok06} classifyLog=${throwLines.slice(-2).join(" | ").slice(0, 180)}`
  );
}

async function runP209() {
  closeSerial();
  sleep(500);
  tapLabel("定长2再开");
  sleep(2000);
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  tapLabel("定长收2");
  sleep(400);
  await peerHex("11 22 33 44");
  sleep(1500);
  const oks = lines("P209:").filter((l) => /ok|complete/i.test(l));
  record("P2-09", oks.length >= 2 ? "pass" : oks.length ? "fail" : "block", `hits=${oks.length}`);
}

async function runP208() {
  closeSerial();
  sleep(400);
  tapLabel("定长4再开");
  sleep(2000);
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  tapLabel("定长等待");
  sleep(400);
  await peerHex("AA BB CC");
  sleep(100);
  await peerHex("01 02");
  sleep(200);
  await peerHex("03 04");
  sleep(1500);
  const ok = lines("P2xx:").concat(lines("P208:")).some((l) => /ok|complete/i.test(l));
  const connected = openState(dumpUi()) === "关闭";
  record("P2-08", ok && connected ? "pass" : "block", `ok=${ok} connected=${connected}`);
}

async function runP210() {
  closeSerial();
  sleep(400);
  tapLabel("定长4 idle400");
  sleep(2000);
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  tapLabel("定长等待");
  sleep(400);
  await peerHex("01 02");
  sleep(800);
  await peerHex("03 04");
  sleep(1500);
  const fails = lines("P2xx:").filter((l) => /fail|phase=DATA/i.test(l));
  const lateOk = lines("P2xx:").some((l) => /ok|complete/i.test(l) && !l.includes("fail"));
  record(
    "P2-10",
    fails.length >= 1 && !lateOk ? "pass" : fails.length ? "fail" : "block",
    `fail=${fails.length} lateComplete=${lateOk}`
  );
}

async function runP218() {
  closeSerial();
  sleep(400);
  tapLabel("LengthField FAIL再开");
  sleep(2000);
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  tapLabel("定长等待");
  sleep(500);
  await peerHex("00 FF");
  sleep(2000);
  const lost = lines("连接失败").concat(lines("LOST")).concat(lines("overflow")).concat(lines("P2xx:"));
  const hit = lost.some((l) => /overflow|LOST|ConnectionLost|连接失败|fail/i.test(l));
  record("P2-18", hit ? "pass" : "block", `hit=${hit} sample=${lost.slice(-3).join(" | ").slice(0, 200)}`);
}

async function runP203() {
  try {
    tapLabel("RawChunk再开");
    sleep(2000);
  } catch {}
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  tapLabel("连发20");
  sleep(800);
  const order = [];
  for (let i = 20; i >= 1; i--) order.push(i);
  for (const i of order) {
    const hex = i.toString(16).padStart(2, "0").toUpperCase();
    await peerHex(hex);
    sleep(40);
  }
  sleep(3000);
  const oks = lines("P203:").filter((l) => /ok=20/.test(l));
  const fails = lines("P203:").filter((l) => l.includes("fail "));
  record(
    "P2-03",
    oks.length >= 1 && fails.length === 0 ? "pass" : oks.length ? "fail" : "block",
    `ok20=${oks.length} failLines=${fails.length}`
  );
}

async function runP307() {
  try {
    tapLabel("RawChunk再开");
    sleep(2000);
  } catch {}
  if (openState(dumpUi()) !== "关闭") openSerial();
  clearLogcat();
  for (let i = 1; i <= 20; i++) {
    tapLabel("严匹配发");
    sleep(250);
    const junk = ["FE", "FD", "FC", "FB", "FA"];
    for (const j of junk) {
      await peerHex(j);
      sleep(20);
    }
    const hex = i.toString(16).padStart(2, "0").toUpperCase();
    await peerHex(hex);
    sleep(120);
  }
  sleep(1500);
  const ok = lines("P307:").filter((l) => /ok|complete/i.test(l)).length;
  record("P3-07", ok >= 15 ? "pass" : ok ? "fail" : "block", `completes≈${ok}`);
}

async function runP205() {
  try {
    tapLabel("RawChunk再开");
    sleep(2000);
  } catch {}
  let okRounds = 0;
  for (let i = 1; i <= 20; i++) {
    if (openState(dumpUi()) === "关闭") {
      tapLabel("断开(disconnect)");
      sleep(400);
    }
    openSerial();
    sleep(300);
    okRounds++;
  }
  clearLogcat();
  tapLabel("超时响应");
  sleep(300);
  await peerHex(MATCH);
  sleep(1500);
  const ui = dumpUi();
  const hasResp = /A5 5A|响应|onReceive|成功/.test(ui + logcat());
  record(
    "P2-05",
    okRounds >= 20 && openState(ui) === "关闭" && hasResp ? "pass" : "block",
    `rounds=${okRounds} connected=${openState(ui)} resp=${hasResp}`
  );
}

killNoise();
console.log("connections", await mcp("list_connections", {}));
await freshSession();

await runP115();
await runP306();
await runP217();
await runP201();
await runP107();
await runP108();
await runP114();
await runP209();
await runP208();
await runP210();
await runP218();
await runP203();
await runP307();
await runP205();

const out = {
  at: new Date().toISOString(),
  device: "rk3568_t",
  port: PORT,
  peer: "COM7",
  results,
};
fs.writeFileSync("docs/_mcp-batch-results.json", JSON.stringify(out, null, 2));
console.log("wrote docs/_mcp-batch-results.json");
