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
      { hostname: "127.0.0.1", port: 39217, path: "/mcp", method: "POST", headers, timeout: 15000 },
      (res) => {
        let raw = "";
        res.on("data", (c) => (raw += c));
        res.on("end", () =>
          resolve({ raw, sessionId: res.headers["mcp-session-id"] || sessionId })
        );
      }
    );
    req.on("error", reject);
    req.on("timeout", () => {
      req.destroy();
      reject(new Error("timeout"));
    });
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
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      if (!sid) {
        const init = await post({
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: {
            protocolVersion: "2024-11-05",
            capabilities: {},
            clientInfo: { name: "p205", version: "1" },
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
    } catch (e) {
      sid = undefined;
      sleep(500);
      if (attempt === 2) throw e;
    }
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
}
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  if (!n) throw new Error("missing id " + id);
  const c = center(attr(n, "bounds"));
  tap(c.x, c.y);
  sleep(400);
}
function openState(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("tv_open_state"))[0];
  return n ? attr(n, "text") : "";
}
function openSerial() {
  const xml = dumpUi();
  if (openState(xml) === "关闭") return;
  clickId(xml, "btn_open");
  sleep(1500);
}
function pid() {
  return adbSoft("shell", "pidof", PKG).trim();
}
function ttyFdCount(p) {
  if (!p) return -1;
  const out = adbSoft("shell", `ls -l /proc/${p}/fd 2>/dev/null | grep ttyS4 | wc -l`);
  return Number(out.trim()) || 0;
}
function serialThreads(p) {
  if (!p) return [];
  const out = adbSoft("shell", `ls /proc/${p}/task 2>/dev/null`);
  const ids = out.split(/\s+/).filter(Boolean);
  const names = [];
  for (const id of ids) {
    const name = adbSoft("shell", `cat /proc/${p}/task/${id}/comm 2>/dev/null`).trim();
    if (/^Serial/.test(name)) names.push(name);
  }
  return names;
}

for (const p of ["com.yj.coffeemachines", "com.gs.coffee.localserver", PKG]) {
  adbSoft("shell", "am", "force-stop", p);
}
sleep(600);
adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
sleep(2500);
clickId(dumpUi(), "sp_device");
sleep(400);
clickText(dumpUi(), PORT);
try {
  clickText(dumpUi(), "RawChunk再开");
  sleep(1800);
} catch {
  openSerial();
}
if (openState(dumpUi()) !== "关闭") openSerial();

let okRounds = 0;
let fdOk = true;
let threadSample = [];
for (let i = 1; i <= 20; i++) {
  if (openState(dumpUi()) === "关闭") {
    clickText(dumpUi(), "断开(disconnect)");
    sleep(500);
    const p = pid();
    const fd = ttyFdCount(p);
    if (fd !== 0) fdOk = false;
  }
  openSerial();
  sleep(300);
  okRounds++;
  if (i % 5 === 0) {
    const p = pid();
    threadSample.push({ i, threads: serialThreads(p).join(",") || "none", fd: ttyFdCount(p) });
  }
}

adbSoft("logcat", "-c");
clickText(dumpUi(), "超时响应");
sleep(400);
await mcp("send_data", { ...TAB, data: MATCH, format: "hex" });
sleep(1500);
const ui = dumpUi();
const log = adbSoft("logcat", "-d");
const hasResp = /A5 5A|onReceive|连接成功|1E/.test(ui + log);
const status =
  okRounds >= 20 && openState(ui) === "关闭" && hasResp && fdOk ? "pass" : "block";
const result = {
  id: "P2-05",
  status,
  detail: `rounds=${okRounds} connected=${openState(ui)} resp=${hasResp} fdOk=${fdOk} sample=${JSON.stringify(threadSample).slice(0, 200)}`,
};
console.log(`[${status}] P2-05: ${result.detail}`);
fs.writeFileSync("docs/_p2-05-result.json", JSON.stringify(result, null, 2));
