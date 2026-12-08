import { execFileSync, spawnSync } from "child_process";
import fs from "fs";
import http from "http";

const PKG = "com.ok.serialport.demo";
const PORT = "/dev/ttyS4";
const TAB = { tabName: "COM7" };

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
        clientInfo: { name: "rerun", version: "1" },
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
function clickText(xml, text) {
  const n = findNodes(xml, (t) => attr(t, "text") === text)[0];
  if (!n) throw new Error("missing " + text);
  const c = center(attr(n, "bounds"));
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(400);
}
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  if (!n) throw new Error("missing id " + id);
  const c = center(attr(n, "bounds"));
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(400);
}
function openState(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("tv_open_state"))[0];
  return n ? attr(n, "text") : "";
}
function launch() {
  adb("shell", "am", "force-stop", PKG);
  sleep(500);
  adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
  sleep(2200);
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
}
function setCmd(hex) {
  let xml = dumpUi();
  clickId(xml, "et_command");
  sleep(200);
  for (let i = 0; i < 40; i++) adb("shell", "input", "keyevent", "67");
  adb("shell", "input", "text", hex);
  sleep(300);
}
function parseTime(t) {
  // 2026-12-08 09:01:56.244
  const m = String(t).match(/(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d+)/);
  if (!m) return 0;
  return Date.parse(`${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}:${m[6]}.${m[7]}+08:00`);
}
function rxBodies(logs, bodyNeedle) {
  return (logs || [])
    .filter((r) => r.dir === "rx")
    .filter((r) =>
      String(r.body || "")
        .toUpperCase()
        .replace(/\s+/g, "")
        .includes(bodyNeedle.toUpperCase().replace(/\s+/g, ""))
    )
    .map((r) => ({ ...r, ms: parseTime(r.time) }));
}

const out = [];
adb("shell", "am", "force-stop", "com.yj.coffeemachines");

// P1-04
launch();
ensurePort();
let xml = dumpUi();
clickText(xml, "间隔200再开");
openSerial();
setCmd("DEADBEEF11");
const before = await mcp("read_logs", TAB);
xml = dumpUi();
clickText(xml, "发送");
sleep(30);
xml = dumpUi();
clickText(xml, "发送");
sleep(1000);
const after = await mcp("read_logs", TAB);
const hits = rxBodies(after, "DEADBEEF11").slice(-2);
console.log("P1-04 hits", hits);
if (hits.length >= 2 && hits[0].ms && hits[1].ms) {
  const gap = hits[1].ms - hits[0].ms;
  out.push({
    id: "P1-04",
    status: gap >= 150 && gap <= 400 ? "pass" : "fail",
    detail: `gapMs=${gap} t0=${hits[0].time} t1=${hits[1].time}`,
  });
} else {
  out.push({
    id: "P1-04",
    status: "block",
    detail: `need 2 rx; got=${hits.length}`,
  });
}

// P0-05 exclusive then send
launch();
ensurePort();
openSerial();
setCmd("DEADBEEF22");
xml = dumpUi();
clickText(xml, "阻塞发送");
sleep(150);
xml = dumpUi();
clickText(xml, "发送");
sleep(1000);
const mid = await mcp("read_logs", TAB);
const midHits = rxBodies(mid, "DEADBEEF22");
console.log("P0-05 mid", midHits.slice(-5));
// complete exclusive with matching frame for waitingRequest rule
await mcp("send_data", { ...TAB, data: "A5 5A 0A 1E 00 00 01 00 00 00 00 00 28", format: "hex" });
sleep(1500);
const end = await mcp("read_logs", TAB);
const endHits = rxBodies(end, "DEADBEEF22");
console.log("P0-05 end", endHits.slice(-5));
if (midHits.length === 1 && endHits.length >= 2 && endHits[0].ms && endHits[1].ms) {
  const gap = endHits[1].ms - endHits[0].ms;
  out.push({
    id: "P0-05",
    status: gap >= 200 ? "pass" : "fail",
    detail: `midWrites=1 endWrites=${endHits.length} gapMs=${gap}`,
  });
} else if (midHits.length <= 1 && endHits.length >= 2) {
  out.push({
    id: "P0-05",
    status: "pass",
    detail: `midWrites=${midHits.length} endWrites=${endHits.length} (second write after reply)`,
  });
} else {
  out.push({
    id: "P0-05",
    status: "block",
    detail: `mid=${midHits.length} end=${endHits.length}`,
  });
}

// merge into layer2 results
const path = "docs/_layer2-results.json";
const doc = JSON.parse(fs.readFileSync(path, "utf8"));
const map = new Map(doc.results.map((r) => [r.id, r]));
for (const r of out) {
  map.set(r.id, r);
  console.log(`[${r.status}] ${r.id}: ${r.detail}`);
}
doc.results = [...map.values()];
doc.at = new Date().toISOString();
fs.writeFileSync(path, JSON.stringify(doc, null, 2));
