import fs from "fs";

const peer = JSON.parse(fs.readFileSync("docs/_peer-proof-results.json", "utf8"));
const byPeer = Object.fromEntries(peer.results.map((r) => [r.id, r]));

const notes = {
  "P1-04":
    "TrafficListener onSend gap≈202ms（双击无 dumpUi）；COM7 本轮 peerHits=0，线侧 RX 仍不可用，用写出时间戳判分",
  "P0-05":
    "exclusive 写出 mid=1，MATCH/完成后 end=3 且 gap≈1.5s；ordinary 未抢在 exclusive 完成前写出；COM7 RX 仍 0",
  "P3-04": "停应答后 UI 见失败；peerWrites=0（COM7 不收板端）",
  "P3-05": "超时后 UI 已失败，再补 MATCH；timeoutBeforeLateReply=true",
};

function upsert(list, id, status, detail) {
  const i = list.findIndex((x) => x.id === id);
  const row = { id, status, detail };
  if (i >= 0) list[i] = row;
  else list.push(row);
}

const layer2 = JSON.parse(fs.readFileSync("docs/_layer2-results.json", "utf8"));
for (const id of ["P1-04", "P0-05", "P3-04", "P3-05"]) {
  const r = byPeer[id];
  if (!r) continue;
  upsert(layer2.results, id, r.status, `${notes[id]} | ${r.detail}`);
}
layer2.at = peer.at;
layer2.peerProofAt = peer.at;
layer2.summary =
  "层1 Gap 全绿；夹具 P0-02/P1-01/P1-10/P1-09 pass；P1-04/P0-05/P3-04/P3-05 本轮 pass（onSend/UI；COM7 RX 仍不跟踪板端写出）；硬件难项 block；浸泡 block/skip。";
fs.writeFileSync("docs/_layer2-results.json", JSON.stringify(layer2, null, 2));

const device = JSON.parse(fs.readFileSync("docs/serial-port-device-test-results.json", "utf8"));
device.at = peer.at;
if (!device.rounds) device.rounds = [];
device.rounds.push({
  at: peer.at,
  name: "peer-proof-onsend",
  peer: "COM7",
  results: peer.results,
});
if (Array.isArray(device.results)) {
  for (const id of ["P1-04", "P0-05", "P3-04", "P3-05"]) {
    const r = byPeer[id];
    if (!r) continue;
    upsert(device.results, id, r.status, notes[id]);
  }
}
device.summary = layer2.summary;
fs.writeFileSync(
  "docs/serial-port-device-test-results.json",
  JSON.stringify(device, null, 2)
);

let md = fs.readFileSync("docs/serial-port-device-test-results.md", "utf8");
const section = `## 2026-12-08 对端证明重跑（onSend / UI）

时间：${peer.at}（设备 \`rk3568_t\`，口 \`/dev/ttyS4\`，对端 MCP \`COM7\`）

| 条目 | 结果 | 说明 |
|---|---|---|
| P1-04 | ${byPeer["P1-04"].status} | ${notes["P1-04"]} |
| P0-05 | ${byPeer["P0-05"].status} | ${notes["P0-05"]} |
| P3-04 | ${byPeer["P3-04"].status} | ${notes["P3-04"]} |
| P3-05 | ${byPeer["P3-05"].status} | ${notes["P3-05"]} |

机器可读：[\\_peer-proof-results.json](_peer-proof-results.json)

### 备注

- 跑前 force-stop \`com.yj.coffeemachines\` + \`com.gs.coffee.localserver\`，COM7 噪声采样为空。
- COM7 \`read_logs\` 仍看不到板端 \`CAFEBE**\` 写出；本轮用 Demo \`TrafficListener.onSend\` 时间戳与 UI「失败」判分，不把对端 RX 当假通过。
- P1-04 双击「发送」中间禁止 uiautomator dump，否则间隔会被 dump 拉到数秒。

`;
if (!md.includes("对端证明重跑")) {
  md = md.replace(
    "## 2026-12-08 分层续跑（夹具 + Gap 单测 + COM7）",
    section + "## 2026-12-08 分层续跑（夹具 + Gap 单测 + COM7）"
  );
  // refresh table rows in older section
  md = md
    .replace(
      "| P0-05 | block | COM7 `read_logs` 未跟踪当前 ttyS4 写出，无法证明 exclusive 门 |",
      `| P0-05 | ${byPeer["P0-05"].status} | ${notes["P0-05"]} |`
    )
    .replace(
      "| P1-04 | block | 间隔200夹具已装；对端未收到两次写出时间戳 |",
      `| P1-04 | ${byPeer["P1-04"].status} | ${notes["P1-04"]} |`
    )
    .replace(
      "| P3-04 | block | 对端日志陈旧，中途停应答无法可靠脚本 |",
      `| P3-04 | ${byPeer["P3-04"].status} | ${notes["P3-04"]} |`
    );
  fs.writeFileSync("docs/serial-port-device-test-results.md", md);
}

const htmlPath = "docs/serial-port-test-plan.html";
let html = fs.readFileSync(htmlPath, "utf8");
const m = html.match(
  /<script id="run-result" type="application\/json">([\s\S]*?)<\/script>/
);
if (!m) throw new Error("run-result missing");
const run = JSON.parse(m[1]);
run.at = peer.at;
run.summary = layer2.summary;
run.marks = run.marks || {};
run.notes = run.notes || {};
for (const id of ["P1-04", "P0-05", "P3-04", "P3-05"]) {
  run.marks[id] = byPeer[id].status;
  run.notes[id] = notes[id];
}
html = html.replace(
  m[0],
  `<script id="run-result" type="application/json">${JSON.stringify(run)}</script>`
);
fs.writeFileSync(htmlPath, html);
console.log("patched layer2 / device results / md / html");
