import { execFileSync, spawnSync } from "child_process";
import fs from "fs";

const PKG = "com.ok.serialport.demo";
const RESULTS = [];
const PORT = "/dev/ttyS4";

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

function clearLogcat() {
  adbSoft("logcat", "-c");
}

function logcat(grep) {
  const raw = adbSoft("logcat", "-d");
  if (!grep) return raw;
  return raw
    .split(/\r?\n/)
    .filter((line) => line.includes(grep))
    .join("\n");
}

function dumpUi() {
  adb("shell", "uiautomator", "dump", "/sdcard/ui.xml");
  adb("pull", "/sdcard/ui.xml", "docs/_ui.xml");
  return fs.readFileSync("docs/_ui.xml", "utf8");
}

function boundsCenter(bounds) {
  const m = bounds.match(/\[(\d+),(\d+)\]\[(\d+),(\d+)\]/);
  if (!m) return null;
  return {
    x: Math.floor((Number(m[1]) + Number(m[3])) / 2),
    y: Math.floor((Number(m[2]) + Number(m[4])) / 2),
  };
}

function findNodes(xml, predicate) {
  const nodes = [];
  const re = /<node\b[^>]*>/g;
  let m;
  while ((m = re.exec(xml))) {
    const tag = m[0];
    if (predicate(tag)) nodes.push(tag);
  }
  return nodes;
}

function attr(tag, name) {
  const m = tag.match(new RegExp(`${name}="([^"]*)"`));
  return m ? m[1] : "";
}

function clickText(xml, text) {
  const nodes = findNodes(xml, (tag) => attr(tag, "text") === text);
  if (!nodes.length) throw new Error(`text not found: ${text}`);
  const c = boundsCenter(attr(nodes[0], "bounds"));
  if (!c) throw new Error(`no bounds for ${text}`);
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(350);
}

function clickByResource(xml, idSuffix) {
  const nodes = findNodes(xml, (tag) => attr(tag, "resource-id").endsWith(idSuffix));
  if (!nodes.length) throw new Error(`resource not found: ${idSuffix}`);
  const c = boundsCenter(attr(nodes[0], "bounds"));
  if (!c) throw new Error(`no bounds for ${idSuffix}`);
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(350);
}

function openState(xml) {
  const nodes = findNodes(xml, (tag) => attr(tag, "resource-id").endsWith("tv_open_state"));
  return nodes.length ? attr(nodes[0], "text") : "";
}

function commandText(xml) {
  const nodes = findNodes(xml, (tag) => attr(tag, "resource-id").endsWith("et_command"));
  return nodes.length ? attr(nodes[0], "text") : "";
}

function uiTexts(xml) {
  return findNodes(xml, () => true).map((tag) => attr(tag, "text")).filter(Boolean);
}

function pidOf() {
  const out = adbSoft("shell", `pidof ${PKG}`);
  return out.split(/\s+/).filter(Boolean)[0] || "";
}

function ttyFdCount(pid) {
  if (!pid) return -1;
  const out = adbSoft("shell", `ls -l /proc/${pid}/fd`);
  return (out.match(/ttyS4/g) || []).length;
}

function serialThreads(pid) {
  if (!pid) return [];
  const out = adbSoft("shell", `ls /proc/${pid}/task`);
  const tids = out.split(/\s+/).filter(Boolean);
  const names = [];
  for (const tid of tids) {
    const status = adbSoft("shell", `cat /proc/${pid}/task/${tid}/comm`);
    if (/^Serial/.test(status)) names.push(status.trim());
  }
  return names;
}

function launchApp() {
  adb("shell", "am", "force-stop", PKG);
  sleep(800);
  adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
  sleep(2500);
}

function ensurePortSelected() {
  let xml = dumpUi();
  clickByResource(xml, "sp_device");
  sleep(500);
  xml = dumpUi();
  if (!xml.includes(PORT)) throw new Error(`${PORT} not in device spinner`);
  clickText(xml, PORT);
  sleep(300);
}

function openSerial() {
  let xml = dumpUi();
  if (openState(xml) === "关闭") return;
  clearLogcat();
  clickByResource(xml, "btn_open");
  sleep(1500);
  xml = dumpUi();
  if (openState(xml) !== "关闭") throw new Error(`open failed; state=${openState(xml)}`);
  const logs = logcat("连接成功");
  if (!logs.includes("连接成功")) throw new Error(`no connect success log`);
}

function closeSerialFast() {
  // avoid dumpUi before close; use last known open button coords from a fresh dump
  const xml = dumpUi();
  if (openState(xml) !== "关闭") throw new Error(`expected connected; state=${openState(xml)}`);
  const t0 = Date.now();
  clickByResource(xml, "btn_open");
  let state = "";
  let elapsed = 0;
  for (let i = 0; i < 42; i++) {
    sleep(500);
    const cur = dumpUi();
    elapsed = Date.now() - t0;
    state = openState(cur);
    if (state === "开启") break;
  }
  return { elapsedMs: elapsed, state, xml: dumpUi() };
}

function setSilenceCommand() {
  let xml = dumpUi();
  clickByResource(xml, "et_command");
  sleep(200);
  // select-all then replace; DEL many times is brittle on soft keyboard
  adb("shell", "input", "keyevent", "KEYCODE_MOVE_END");
  for (let i = 0; i < 40; i++) adb("shell", "input", "keyevent", "67"); // DEL
  adb("shell", "input", "text", "DEADBEEF01");
  sleep(400);
  xml = dumpUi();
  const text = commandText(xml).replace(/\s+/g, "").toUpperCase();
  if (!text.includes("DEADBEEF01")) {
    throw new Error(`command not set, got=${commandText(xml)}`);
  }
}

function readStats() {
  const xml = dumpUi();
  clickText(xml, "统计性能");
  sleep(500);
  const after = dumpUi();
  const nodes = findNodes(after, (tag) => attr(tag, "resource-id").endsWith("tv_performance_stats"));
  const text = nodes.length ? attr(nodes[0], "text") : "";
  const num = (label) => {
    const m = text.match(new RegExp(`${label}:(\\d+)`));
    return m ? Number(m[1]) : null;
  };
  return {
    text,
    requestsSent: num("发送请求数"),
    successCount: num("成功数"),
    failureCount: num("失败数"),
    timeoutCount: num("超时数"),
    currentInflight: num("当前运行中请求数"),
  };
}

function hasClosedFailure(xml) {
  const texts = uiTexts(xml).join("\n");
  return /失败[:：]\s*closed/i.test(texts) || /ClosedException/i.test(texts);
}

function runP008() {
  console.log("=== P0-08 in-flight close ===");
  clearLogcat();
  launchApp();
  ensurePortSelected();
  openSerial();
  const pid = pidOf();
  const fdBefore = ttyFdCount(pid);
  const threadsBefore = serialThreads(pid);
  console.log(`pid=${pid} fdBefore=${fdBefore} threads=${threadsBefore.join(",")}`);

  // clear UI logs
  let xml = dumpUi();
  clickText(xml, "清空日志");
  setSilenceCommand();

  const stats0 = readStats();
  xml = dumpUi();
  clickText(xml, "超时响应");
  // race: close before peer auto frame can complete the request
  sleep(80);
  const closeInfo = closeSerialFast();
  sleep(800);
  const closedInUi = hasClosedFailure(closeInfo.xml);
  const stats1 = readStats();
  sleep(4500);
  const pidAfter = pidOf();
  const fdAfter = ttyFdCount(pidAfter || pid);
  const threadsAfter = serialThreads(pidAfter || pid);

  // Demo nulls client after close; send should be blocked by UI toast path
  xml = dumpUi();
  clickText(xml, "发送");
  sleep(600);
  const afterSendState = openState(dumpUi());

  const failDelta =
    stats1.failureCount != null && stats0.failureCount != null
      ? stats1.failureCount - stats0.failureCount
      : null;
  const successDelta =
    stats1.successCount != null && stats0.successCount != null
      ? stats1.successCount - stats0.successCount
      : null;

  const details = {
    closeMs: closeInfo.elapsedMs,
    closeState: closeInfo.state,
    closedInUi,
    failDelta,
    successDelta,
    stats0,
    stats1,
    fdBefore,
    fdAfter,
    threadsBefore,
    threadsAfter,
    afterSendState,
  };
  console.log(JSON.stringify(details, null, 2));

  const closedEvidence = closedInUi || failDelta >= 1;
  const completedBeforeClose = successDelta >= 1 && !closedEvidence;
  if (completedBeforeClose) {
    record(
      "P0-08",
      "block",
      `线路上有匹配帧，请求在 close 前已成功完成 successDelta=${successDelta}; closeMs=${closeInfo.elapsedMs} fd ${fdBefore}->${fdAfter} threadsAfter=${threadsAfter.join("|") || "none"}`
    );
    return;
  }

  const ok =
    closeInfo.state === "开启" &&
    closeInfo.elapsedMs <= 21000 &&
    closedEvidence &&
    fdAfter === 0 &&
    threadsAfter.length === 0;

  record(
    "P0-08",
    ok ? "pass" : "fail",
    `closeMs=${closeInfo.elapsedMs} state=${closeInfo.state} closedInUi=${closedInUi} failDelta=${failDelta} successDelta=${successDelta} fd ${fdBefore}->${fdAfter} threadsAfter=${threadsAfter.join("|") || "none"}`
  );
}

function runP308() {
  console.log("=== P3-08 background and destroy ===");
  clearLogcat();
  launchApp();
  ensurePortSelected();
  openSerial();
  const pid1 = pidOf();
  const fd1 = ttyFdCount(pid1);
  const threads1 = serialThreads(pid1);

  let xml = dumpUi();
  clickText(xml, "清空日志");
  xml = dumpUi();
  clickText(xml, "发送");
  sleep(800);
  const sendLog = logcat("onSend") + "\n" + uiTexts(dumpUi()).join("|");

  adb("shell", "input", "keyevent", "KEYCODE_HOME");
  console.log("waiting 120s in background...");
  sleep(120000);

  adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1");
  sleep(2000);
  xml = dumpUi();
  const stateAfterBg = openState(xml);
  const pidBg = pidOf();
  const fdBg = ttyFdCount(pidBg);
  const threadsBg = serialThreads(pidBg);
  clickText(xml, "发送");
  sleep(1000);

  // Quickstep BACK only pauses. Finish the task like clearing from recents so onDestroy runs.
  const pidBeforeDestroy = pidOf();
  adb("shell", "input", "keyevent", "KEYCODE_BACK");
  sleep(1500);
  let destroyPath = "back";
  let pidMid = pidOf();
  let fdMid = ttyFdCount(pidMid || pidBeforeDestroy);
  let threadsMid = serialThreads(pidMid || pidBeforeDestroy);
  if (fdMid > 0 || threadsMid.length > 0) {
    const dump = adbSoft("shell", "dumpsys", "activity", "activities");
    const m = dump.match(/Task\{[0-9a-f]+ #(\d+) type=standard A=\d+:com\.ok\.serialport\.demo/);
    if (!m) throw new Error("demo task id not found for destroy");
    destroyPath = `stack-remove#${m[1]}`;
    adbSoft("shell", "am", "stack", "remove", m[1]);
    sleep(2500);
  }
  const crash = logcat("FATAL EXCEPTION");
  const focus = adbSoft("shell", "dumpsys window | grep -E mCurrentFocus");
  const demoStillFocused = focus.includes(PKG);
  const pidAfterBack = pidOf();
  const fdAfterBack = ttyFdCount(pidAfterBack || pidBeforeDestroy);
  const threadsAfterBack = serialThreads(pidAfterBack || pidBeforeDestroy);
  const destroyClosed =
    !demoStillFocused &&
    (fdAfterBack === 0 || !pidAfterBack) &&
    (threadsAfterBack.length === 0 || !pidAfterBack);

  clearLogcat();
  launchApp();
  ensurePortSelected();
  openSerial();
  xml = dumpUi();
  clickText(xml, "发送");
  sleep(1000);
  const pidCold = pidOf();
  const fdCold = ttyFdCount(pidCold);
  const threadsCold = serialThreads(pidCold);
  const coldConnect = logcat("连接成功").includes("连接成功");

  const ok =
    stateAfterBg === "关闭" &&
    threadsBg.includes("SerialEngine") &&
    fdBg === 1 &&
    !crash.includes("FATAL EXCEPTION") &&
    destroyClosed &&
    coldConnect &&
    fdCold === 1 &&
    threadsCold.includes("SerialEngine");

  record(
    "P3-08",
    ok ? "pass" : "fail",
    `bgState=${stateAfterBg} fd1=${fd1} fdBg=${fdBg} threadsBg=${threadsBg.join("|")} crash=${Boolean(crash)} destroyPath=${destroyPath} backMidFd=${fdMid} focusAfterDestroy=${demoStillFocused} fdAfterDestroy=${fdAfterBack} threadsAfterDestroy=${threadsAfterBack.join("|") || "none"} coldFd=${fdCold} coldThreads=${threadsCold.join("|")} coldConnect=${coldConnect} sendSeen=${/发送|AA 55|onSend/.test(sendLog)}`
  );
}

const only = process.argv[2] || "all";
try {
  if (only === "all" || only === "p008") runP008();
  if (only === "all" || only === "p308") runP308();
} catch (error) {
  record("runner", "fail", String(error && error.stack ? error.stack : error));
}

const outPath = "docs/_p0-08-p3-08-results.json";
let merged = RESULTS;
if (only !== "all" && fs.existsSync(outPath)) {
  try {
    const prev = JSON.parse(fs.readFileSync(outPath, "utf8"));
    const byId = new Map((prev.results || []).map((r) => [r.id, r]));
    for (const r of RESULTS) byId.set(r.id, r);
    merged = [...byId.values()];
  } catch {
    merged = RESULTS;
  }
}
fs.writeFileSync(
  outPath,
  JSON.stringify({ at: new Date().toISOString(), device: "rk3568_t", port: PORT, results: merged }, null, 2)
);
console.log("wrote docs/_p0-08-p3-08-results.json");
