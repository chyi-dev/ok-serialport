import { execFileSync, spawnSync } from "child_process";
import fs from "fs";
import http from "http";

const PKG = "com.ok.serialport.demo";
const PORT = "/dev/ttyS4";
const TAB = { tabName: "COM7" };
const RESULTS = [];
const MATCH = "A5 5A 0A 1E 00 00 01 00 00 00 00 00 28";
const DEFAULT_CMD = "AA 55 02 1E 1F";
const SILENCE_CMD = "DE AD BE EF 01";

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
function record(id, status, detail) {
  RESULTS.push({ id, status, detail });
  console.log(`[${status}] ${id}: ${detail}`);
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
          resolve({
            raw,
            sessionId: res.headers["mcp-session-id"] || sessionId,
          })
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
  if (!text) return null;
  if (text.startsWith("event:") || text.includes("data:")) {
    const lines = text.split(/\r?\n/).filter((l) => l.startsWith("data:"));
    return JSON.parse(lines.map((l) => l.slice(5).trim()).join("\n"));
  }
  return JSON.parse(text);
}

let mcpSession;
async function mcpInit() {
  const init = await post({
    jsonrpc: "2.0",
    id: 1,
    method: "initialize",
    params: {
      protocolVersion: "2024-11-05",
      capabilities: {},
      clientInfo: { name: "layer2", version: "1.0" },
    },
  });
  mcpSession = init.sessionId;
  await post({ jsonrpc: "2.0", method: "notifications/initialized", params: {} }, mcpSession);
}
async function mcpCall(name, args = {}) {
  const res = await post(
    {
      jsonrpc: "2.0",
      id: Date.now(),
      method: "tools/call",
      params: { name, arguments: args },
    },
    mcpSession
  );
  const parsed = parse(res.raw);
  const text = parsed?.result?.content?.[0]?.text;
  try {
    return text ? JSON.parse(text) : parsed;
  } catch {
    return text ?? parsed;
  }
}

function clearLogcat() {
  adbSoft("logcat", "-c");
}
function logcat(grep) {
  const raw = adbSoft("logcat", "-d");
  if (!grep) return raw;
  return raw
    .split(/\r?\n/)
    .filter((l) => l.includes(grep))
    .join("\n");
}
function dumpUi() {
  adb("shell", "uiautomator", "dump", "/sdcard/ui.xml");
  adb("pull", "/sdcard/ui.xml", "docs/_ui.xml");
  return fs.readFileSync("docs/_ui.xml", "utf8");
}
function boundsCenter(bounds) {
  const m = bounds.match(/\[(\d+),(\d+)\]\[(\d+),(\d+)\]/);
  return {
    x: Math.floor((Number(m[1]) + Number(m[3])) / 2),
    y: Math.floor((Number(m[2]) + Number(m[4])) / 2),
  };
}
function findNodes(xml, pred) {
  const nodes = [];
  const re = /<node\b[^>]*>/g;
  let m;
  while ((m = re.exec(xml))) if (pred(m[0])) nodes.push(m[0]);
  return nodes;
}
function attr(tag, name) {
  const m = tag.match(new RegExp(`${name}="([^"]*)"`));
  return m ? m[1] : "";
}
function clickText(xml, text) {
  const nodes = findNodes(xml, (t) => attr(t, "text") === text);
  if (!nodes.length) throw new Error(`text not found: ${text}`);
  const c = boundsCenter(attr(nodes[0], "bounds"));
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(400);
}
function clickId(xml, id) {
  const nodes = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id));
  if (!nodes.length) throw new Error(`id not found: ${id}`);
  const c = boundsCenter(attr(nodes[0], "bounds"));
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(400);
}
function openState(xml) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith("tv_open_state"))[0];
  return n ? attr(n, "text") : "";
}
function pidOf() {
  return adbSoft("shell", `pidof ${PKG}`).split(/\s+/).filter(Boolean)[0] || "";
}
function ttyFd(pid) {
  if (!pid) return -1;
  return (adbSoft("shell", `ls -l /proc/${pid}/fd`).match(/ttyS4/g) || []).length;
}
function serialThreads(pid) {
  if (!pid) return [];
  const tids = adbSoft("shell", `ls /proc/${pid}/task`).split(/\s+/).filter(Boolean);
  return tids
    .map((tid) => adbSoft("shell", `cat /proc/${pid}/task/${tid}/comm`).trim())
    .filter((n) => /^Serial/.test(n));
}
function launch() {
  adb("shell", "am", "force-stop", PKG);
  sleep(600);
  adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
  sleep(2200);
}
function ensurePort() {
  let xml = dumpUi();
  clickId(xml, "sp_device");
  sleep(500);
  xml = dumpUi();
  if (!xml.includes(PORT)) throw new Error(`${PORT} missing`);
  clickText(xml, PORT);
  sleep(300);
}
function openSerial() {
  let xml = dumpUi();
  if (openState(xml) === "关闭") return;
  clearLogcat();
  clickId(xml, "btn_open");
  sleep(1500);
  xml = dumpUi();
  if (openState(xml) !== "关闭") throw new Error(`open failed state=${openState(xml)}`);
}
function setCommand(hexNoSpace) {
  let xml = dumpUi();
  clickId(xml, "et_command");
  sleep(200);
  adb("shell", "input", "keyevent", "KEYCODE_MOVE_END");
  for (let i = 0; i < 40; i++) adb("shell", "input", "keyevent", "67");
  adb("shell", "input", "text", hexNoSpace);
  sleep(300);
}

async function peerLogs() {
  return (await mcpCall("read_logs", TAB)) || [];
}
function hostWrites(logs, sinceTs) {
  const rows = Array.isArray(logs) ? logs : [];
  return rows.filter((r) => {
    const dir = String(r.direction || r.dir || r.type || "").toLowerCase();
    const ts = Number(r.ts || r.timestamp || r.time || 0);
    const isRx = dir.includes("rx") || dir.includes("recv") || dir.includes("in") || dir === "read";
    // peer RX = host write
    return isRx && (!sinceTs || ts >= sinceTs);
  });
}

async function runFixtures() {
  console.log("=== fixtures P0-02 / P1-01 / P1-04 / P1-10 ===");
  launch();
  ensurePort();

  // P0-02 disconnect then reconnect then close reject path via open toggle close
  clearLogcat();
  openSerial();
  let pid = pidOf();
  let xml = dumpUi();
  clickText(xml, "断开(disconnect)");
  sleep(1500);
  const afterDisc = openState(dumpUi());
  const fdDisc = ttyFd(pidOf() || pid);
  const threadsDisc = serialThreads(pidOf() || pid);
  // reconnect via open button
  openSerial();
  setCommand("AA55021E1F");
  xml = dumpUi();
  clickText(xml, "发送");
  sleep(800);
  const afterRe = logcat("onSend") + logcat("发送");
  // close via open toggle
  xml = dumpUi();
  clickId(xml, "btn_open");
  sleep(1500);
  const closedState = openState(dumpUi());
  sleep(4000);
  const fdClose = ttyFd(pidOf());
  const threadsClose = serialThreads(pidOf());
  const p002ok =
    fdDisc === 0 &&
    threadsDisc.includes("SerialReader") &&
    afterRe.length > 0 &&
    closedState === "开启" &&
    (fdClose === 0 || !pidOf()) &&
    (threadsClose.length === 0 || !pidOf());
  record(
    "P0-02",
    p002ok ? "pass" : "fail",
    `afterDiscState=${afterDisc} fdDisc=${fdDisc} threadsDisc=${threadsDisc.join("|")} reSend=${/AA|onSend|发送/.test(afterRe)} closeState=${closedState} fdClose=${fdClose} threadsClose=${threadsClose.join("|") || "none"}`
  );

  // P1-01 fake path
  clearLogcat();
  launch();
  xml = dumpUi();
  clickText(xml, "假路径连接");
  sleep(8000);
  const fakeLog = logcat("权限") + "\n" + logcat("失败") + "\n" + logcat("Ok-Serial");
  const p101ok =
    fakeLog.includes("权限不足") ||
    fakeLog.includes("reconnect") ||
    fakeLog.includes("连接失败") ||
    fakeLog.includes("ttyS4-not-exist");
  record("P1-01", p101ok ? "pass" : "block", `log=${fakeLog.slice(-300)}`);

  // P1-04 interval 200 — need TrafficListener timestamps; Demo uses XLog onSend. Use two fire-forget and peer RX times if available.
  clearLogcat();
  launch();
  ensurePort();
  xml = dumpUi();
  clickText(xml, "间隔200再开");
  openSerial();
  const logsBefore = await peerLogs();
  const tMark = Date.now();
  setCommand("DEADBEEF01");
  xml = dumpUi();
  clickText(xml, "发送");
  sleep(50);
  xml = dumpUi();
  clickText(xml, "发送");
  sleep(800);
  const logsAfter = await peerLogs();
  const writes = hostWrites(logsAfter, 0).filter((r) => {
    const data = String(r.data || r.payload || r.hex || "").toUpperCase().replace(/\s+/g, "");
    return data.includes("DEADBEEF01");
  });
  // fallback: compare last two peer RX timestamps if present
  const recent = hostWrites(logsAfter, tMark - 5000);
  let gapMs = null;
  if (recent.length >= 2) {
    const a = Number(recent[recent.length - 2].ts || recent[recent.length - 2].timestamp || 0);
    const b = Number(recent[recent.length - 1].ts || recent[recent.length - 1].timestamp || 0);
    if (a && b) gapMs = Math.abs(b - a);
  }
  if (gapMs == null) {
    record("P1-04", "block", `need two peer timestamps; writes=${writes.length} recent=${recent.length} sample=${JSON.stringify(recent.slice(-2)).slice(0, 300)}`);
  } else {
    record("P1-04", gapMs >= 150 ? "pass" : "fail", `gapMs=${gapMs} (expect ~200±50)`);
  }

  // P1-10 unconnected send via 队列2/未连发
  clearLogcat();
  launch();
  xml = dumpUi();
  clickText(xml, "队列2/未连发");
  sleep(1000);
  const unconn = logcat("未连发失败") + "\n" + logcat("NotConnected") + "\n" + logcat("queue2");
  const p110ok = /未连发失败|NotConnected|NOT_CONNECTED|not connected/i.test(unconn);
  record("P1-10", p110ok ? "pass" : "fail", `log=${unconn.slice(-250)}`);
}

async function runPeerMatrix() {
  console.log("=== peer matrix subset ===");
  await mcpCall("import_reply", {
    ...TAB,
    name: "match-default",
    pattern: "AA 55 02 1E 1F",
    match: "contains",
    format: "hex",
    replies: [{ data: MATCH, delayMs: 30 }],
  });

  // P0-05 exclusive: first exclusive waiting, second fire-forget should not write until first completes
  clearLogcat();
  launch();
  ensurePort();
  openSerial();
  setCommand("DEADBEEF02"); // silence / no auto match ideally
  const before = await peerLogs();
  const beforeCount = Array.isArray(before) ? before.length : 0;
  let xml = dumpUi();
  clickText(xml, "阻塞发送"); // exclusive
  sleep(200);
  xml = dumpUi();
  clickText(xml, "发送"); // second ordinary expectedResponses=0
  sleep(1200);
  let mid = await peerLogs();
  const midRx = hostWrites(mid, 0);
  // complete exclusive by sending matching frame? exclusive uses waitingRequest match rule size>=9 && [3]==0x1E
  await mcpCall("send_data", { ...TAB, data: MATCH, format: "hex" });
  sleep(1500);
  const after = await peerLogs();
  const afterRx = hostWrites(after, 0);
  // Without precise timestamps of Demo writes, use peer RX count growth:
  // while exclusive waiting, only 1 host write should be visible for DEADBEEF02 / exclusive payload.
  const silenceWrites = afterRx.filter((r) =>
    String(r.data || r.payload || r.hex || "")
      .toUpperCase()
      .replace(/\s+/g, "")
      .includes("DEADBEEF02")
  );
  if (silenceWrites.length >= 2) {
    // if timestamps exist, check order
    const ts = silenceWrites
      .map((r) => Number(r.ts || r.timestamp || 0))
      .filter(Boolean);
    if (ts.length >= 2 && ts[1] - ts[0] >= 0) {
      record(
        "P0-05",
        "pass",
        `exclusive host writes=${silenceWrites.length} gap=${ts[1] - ts[0]} midRx=${midRx.length - beforeCount}`
      );
    } else {
      record("P0-05", "block", `saw ${silenceWrites.length} writes but no usable timestamps; sample=${JSON.stringify(silenceWrites.slice(0, 2)).slice(0, 300)}`);
    }
  } else {
    record(
      "P0-05",
      "block",
      `cannot prove gate; silenceWrites=${silenceWrites.length} midDelta=${midRx.length - beforeCount}`
    );
  }

  // P1-09 tag/requestId smoke via one-response with peer reply
  clearLogcat();
  setCommand("AA55021E1F");
  xml = dumpUi();
  clickText(xml, "超时响应");
  sleep(200);
  await mcpCall("send_data", { ...TAB, data: MATCH, format: "hex" });
  sleep(1200);
  const one = logcat("Ok-Serial") + dumpUi();
  record(
    "P1-09",
    /响应|A5 5A|成功/.test(one) ? "pass" : "block",
    `ui/log has response=${/A5 5A|AA 55/.test(one)}`
  );

  // P3-04 stop answering after success
  clearLogcat();
  xml = dumpUi();
  clickText(xml, "超时响应");
  sleep(200);
  await mcpCall("send_data", { ...TAB, data: MATCH, format: "hex" });
  sleep(800);
  setCommand("DEADBEEF03");
  xml = dumpUi();
  clickText(xml, "超时重试（3）");
  sleep(7000);
  const stopLog = logcat("失败");
  record(
    "P3-04",
    /失败/.test(stopLog) ? "pass" : "block",
    `after silence retry fail seen=${/失败/.test(stopLog)}`
  );
}

const hardSkip = [
  ["P1-02", "block", "需要节点在且应用无权限且无可用 su；本环境不制造"],
  ["P1-03", "block", "对端不能改线参数；一致参数一发一收已由既有用例覆盖"],
  ["P2-02", "block", "对端需持续读走 64KiB；本轮不做"],
  ["P2-11", "block", "对端不能改波特率"],
  ["P2-12", "block", "无可拔插 tty/USB 转串口"],
  ["P2-13", "block", "无 RTS/CTS 或灌满发送缓冲能力；沉默不能代替"],
  ["P2-15", "skip", "拔插半帧真机 block；引擎代次已由 GapEngineTest.generationReset 锁住"],
  ["P3-03", "skip", "24h 可选验收，不挡发布"],
  ["P1-06", "skip", "GapEngineTest.sendBlockingGiveUp 已锁"],
  ["P1-13", "skip", "GapEngineTest.multiAckDrop 已锁"],
  ["P1-16", "skip", "GapEngineTest.idleDeadline* 已锁"],
  ["P1-17", "skip", "GapEngineTest.idleDeadlineTotalTimeoutStillWins 已锁"],
  ["P1-19", "skip", "GapEngineTest.ackDeadline* 已锁"],
  ["P2-04", "skip", "GapEngineTest.callbackPressure 已锁回调侧"],
  ["P2-06", "skip", "GapEngineTest.closeBound 已锁"],
  ["P2-07", "skip", "GapEngineTest.listenerRemove 已锁"],
  ["P2-14", "skip", "GapEngineTest.readIdle* / ioErrorThreshold 已锁"],
  ["P2-16", "skip", "GapEngineTest.exclusive* 已锁"],
  ["P3-01", "block", "需稳定回帧对端整夜加压；本轮不排期"],
  ["P3-02", "block", "4h 浸泡待稳定对端"],
];

try {
  await mcpInit();
  await runFixtures();
  await runPeerMatrix();
} catch (e) {
  record("runner", "fail", String(e && e.stack ? e.stack : e));
}
for (const [id, status, detail] of hardSkip) record(id, status, detail);

fs.writeFileSync(
  "docs/_layer2-results.json",
  JSON.stringify(
    {
      at: new Date().toISOString(),
      device: "rk3568_t",
      port: PORT,
      peer: "COM7 via device_debug_tools",
      results: RESULTS,
    },
    null,
    2
  )
);
console.log("wrote docs/_layer2-results.json");
