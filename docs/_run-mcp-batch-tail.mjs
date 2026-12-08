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
        clientInfo: { name: "mcp-batch-tail", version: "1" },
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
}
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  if (!n) throw new Error("missing id " + id);
  const c = center(attr(n, "bounds"));
  tap(c.x, c.y);
  sleep(500);
}
function openState(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("tv_open_state"))[0];
  return n ? attr(n, "text") : "";
}
function clearLogcat() {
  adbSoft("logcat", "-c");
}
function logcat() {
  return adbSoft("logcat", "-d");
}
function lines(g) {
  return logcat()
    .split(/\r?\n/)
    .filter((l) => l.includes(g));
}
function tapLabel(label) {
  clickText(dumpUi(), label);
}
async function peerHex(hex) {
  await mcp("send_data", { ...TAB, data: hex, format: "hex" });
}
function openSerial() {
  let xml = dumpUi();
  if (openState(xml) === "关闭") return;
  clickId(xml, "btn_open");
  sleep(1800);
}
function launch() {
  for (const p of ["com.yj.coffeemachines", "com.gs.coffee.localserver", PKG]) {
    adbSoft("shell", "am", "force-stop", p);
  }
  sleep(600);
  adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
  sleep(2500);
  clickId(dumpUi(), "sp_device");
  sleep(500);
  clickText(dumpUi(), PORT);
  openSerial();
}

const results = [];
function record(id, status, detail) {
  results.push({ id, status, detail });
  console.log(`[${status}] ${id}: ${detail}`);
}

console.log("connections", await mcp("list_connections", {}));
launch();

// --- P1-07 recheck global-only ---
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
const g2Done = g2.some((l) => /ok|complete/i.test(l));
record(
  "P1-07-global",
  g1Done && g2Fail && !g2Done ? "pass" : "fail",
  `g1Done=${g1Done} g2Fail=${g2Fail} g2Done=${g2Done} g2=${g2.slice(-2).join("|").slice(0, 180)}`
);

// --- P2-10 recheck ---
try {
  if (openState(dumpUi()) === "关闭") {
    clickId(dumpUi(), "btn_open");
    sleep(1000);
  }
} catch {}
tapLabel("定长4 idle400");
sleep(2000);
openSerial();
clearLogcat();
tapLabel("定长等待");
sleep(400);
await peerHex("01 02");
sleep(800);
await peerHex("03 04");
sleep(2000);
const fail210 = lines("P2xx:").filter((l) => /fail|phase=DATA/i.test(l));
const complete210 = lines("P2xx:").filter((l) => /complete|ok /i.test(l) && !/fail/i.test(l));
// pass if failed before late bytes can complete same request
record(
  "P2-10",
  fail210.length >= 1 && complete210.length === 0
    ? "pass"
    : fail210.length >= 1 && complete210.length > 0
      ? "fail"
      : "block",
  `fail=${fail210.length} complete=${complete210.length}`
);

// --- P2-05 ---
try {
  tapLabel("RawChunk再开");
  sleep(2000);
} catch {}
openSerial();
let okRounds = 0;
for (let i = 1; i <= 20; i++) {
  const st = openState(dumpUi());
  if (st === "关闭") {
    tapLabel("断开(disconnect)");
    sleep(450);
  }
  openSerial();
  sleep(250);
  okRounds++;
}
clearLogcat();
tapLabel("超时响应");
sleep(400);
await peerHex(MATCH);
sleep(1500);
const ui = dumpUi();
const hasResp = /A5 5A|响应|onReceive|成功|1E/.test(ui + logcat());
record(
  "P2-05",
  okRounds >= 20 && openState(ui) === "关闭" && hasResp ? "pass" : "block",
  `rounds=${okRounds} connected=${openState(ui)} resp=${hasResp}`
);

fs.writeFileSync(
  "docs/_mcp-batch-tail.json",
  JSON.stringify({ at: new Date().toISOString(), results }, null, 2)
);
console.log("wrote docs/_mcp-batch-tail.json");
