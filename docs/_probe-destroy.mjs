import { execFileSync, spawnSync } from "child_process";
import fs from "fs";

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
function boundsCenter(bounds) {
  const m = bounds.match(/\[(\d+),(\d+)\]\[(\d+),(\d+)\]/);
  return {
    x: Math.floor((Number(m[1]) + Number(m[3])) / 2),
    y: Math.floor((Number(m[2]) + Number(m[4])) / 2),
  };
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
function clickId(xml, id) {
  const n = findNodes(xml, (t) => attr(t, "resource-id").endsWith(id))[0];
  const c = boundsCenter(attr(n, "bounds"));
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(400);
}
function clickText(xml, text) {
  const n = findNodes(xml, (t) => attr(t, "text") === text)[0];
  const c = boundsCenter(attr(n, "bounds"));
  adb("shell", "input", "tap", String(c.x), String(c.y));
  sleep(400);
}
function pidOf() {
  return adbSoft("shell", "pidof com.ok.serialport.demo").split(/\s+/).filter(Boolean)[0] || "";
}
function fdCount(pid) {
  if (!pid) return -1;
  return (adbSoft("shell", `ls -l /proc/${pid}/fd`).match(/ttyS4/g) || []).length;
}
function threads(pid) {
  if (!pid) return [];
  const tids = adbSoft("shell", `ls /proc/${pid}/task`).split(/\s+/).filter(Boolean);
  return tids
    .map((tid) => adbSoft("shell", `cat /proc/${pid}/task/${tid}/comm`).trim())
    .filter((n) => /^Serial/.test(n));
}

const mode = process.argv[2] || "stop-app";
adb("shell", "am", "force-stop", "com.ok.serialport.demo");
sleep(500);
adb("shell", "monkey", "-p", "com.ok.serialport.demo", "-c", "android.intent.category.LAUNCHER", "1");
sleep(2000);
let xml = dumpUi();
clickId(xml, "sp_device");
sleep(500);
xml = dumpUi();
clickText(xml, "/dev/ttyS4");
xml = dumpUi();
clickId(xml, "btn_open");
sleep(1500);
const pid = pidOf();
console.log({ before: { pid, fd: fdCount(pid), threads: threads(pid) } });

if (mode === "back") {
  adb("shell", "input", "keyevent", "KEYCODE_BACK");
} else if (mode === "home-kill") {
  adb("shell", "input", "keyevent", "KEYCODE_HOME");
  sleep(800);
  console.log(adbSoft("shell", "am", "kill", "com.ok.serialport.demo"));
} else if (mode === "stack-remove") {
  const dump = adbSoft("shell", "dumpsys", "activity", "activities");
  const m = dump.match(/Task\{[0-9a-f]+ #(\d+) type=standard A=\d+:com\.ok\.serialport\.demo/);
  console.log("task", m && m[1]);
  console.log(adbSoft("shell", "am", "stack", "remove", m[1]));
} else {
  console.log(adbSoft("shell", "am", "stop-app", "com.ok.serialport.demo"));
}
sleep(2500);
const pid2 = pidOf();
console.log({
  after: {
    pid: pid2,
    fd: fdCount(pid2 || pid),
    threads: threads(pid2 || pid),
    focus: adbSoft("shell", "dumpsys window | grep mCurrentFocus").slice(0, 200),
  },
});
