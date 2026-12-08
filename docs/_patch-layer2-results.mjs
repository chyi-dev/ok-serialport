import fs from "fs";

const layer = JSON.parse(fs.readFileSync("docs/_layer2-results.json", "utf8"));
const byId = Object.fromEntries(layer.results.map((r) => [r.id, r]));

// strengthen notes for peer visibility
if (byId["P0-05"]) {
  byId["P0-05"].detail +=
    "; COM7 read_logs last RX ~09:01 while device wrote at ~11:45 — peer not observing current ttyS4 traffic";
}
if (byId["P1-04"]) {
  byId["P1-04"].detail +=
    "; COM7 not receiving DEADBEEF writes; interval fixture is installed but peer proof blocked";
}
if (byId["P3-04"]) {
  byId["P3-04"].detail += "; peer RX stale; cannot script mid-stop reliably this round";
}

layer.results = Object.values(byId);
layer.summary =
  "GapEngineTest 19 方法已并入计划自动化表并 skip 对应真机条；Demo 调试夹具已装；P0-02/P1-01/P1-10/P1-09 pass；P0-05/P1-04/P3-04 block（COM7 日志不跟踪当前写出）；硬件难项 block；浸泡 P3-01/02 block、P3-03 skip。";
fs.writeFileSync("docs/_layer2-results.json", JSON.stringify(layer, null, 2));

// cumulative device results
const cumPath = "docs/serial-port-device-test-results.json";
const cum = JSON.parse(fs.readFileSync(cumPath, "utf8"));
cum.lastContinuationAt = layer.at;
cum.layer2 = layer;
for (const r of layer.results) {
  const idx = cum.results.findIndex((x) => x.id === r.id);
  if (idx >= 0) cum.results[idx] = r;
  else cum.results.push(r);
}
fs.writeFileSync(cumPath, JSON.stringify(cum, null, 2));

// HTML run-result
const htmlPath = "docs/serial-port-test-plan.html";
const html = fs.readFileSync(htmlPath, "utf8");
const m = html.match(/<script id="run-result" type="application\/json">([\s\S]*?)<\/script>/);
const run = JSON.parse(m[1]);
run.at = layer.at;
run.peer = layer.peer;
run.summary = layer.summary;
run.marks = run.marks || {};
run.notes = run.notes || {};
for (const r of layer.results) {
  run.marks[r.id] = r.status;
  run.notes[r.id] = r.detail;
}
run.raw = (run.raw || []).concat(
  layer.results.map((r) => ({ id: r.id, status: r.status, detail: r.detail }))
);
const next = html
  .replace(
    /<script id="run-result" type="application\/json">[\s\S]*?<\/script>/,
    `<script id="run-result" type="application/json">${JSON.stringify(run)}</script>`
  )
  .replace(
    "。映射：P0-01/03/04/06/07/08、P1-05/11/12/18、P3-08 通过；P0-05 阻塞。详情见 docs/serial-port-device-test-results.md。",
    "。映射已续写 2026-12-08 层2：新增 P0-02/P1-01/P1-10/P1-09 通过；多项 skip（Gap 单测）与硬件 block。详情见 docs/serial-port-device-test-results.md。"
  );
fs.writeFileSync(htmlPath, next);

// markdown section
const mdPath = "docs/serial-port-device-test-results.md";
let md = fs.readFileSync(mdPath, "utf8");
const section = `## 2026-12-08 分层续跑（夹具 + Gap 单测 + COM7）

时间：2026-12-08（设备 \`rk3568_t\`，口 \`/dev/ttyS4\`，对端 MCP \`COM7\`）

| 条目 | 结果 | 说明 |
|---|---|---|
| GapEngineTest | pass | 19 方法（原 12 主题）全绿，已并入计划自动化表；对应真机条标 skip |
| P0-02 | pass | disconnect 后 fd=0 且 Reader 仍在；再连可发；close 后线程/fd 清空 |
| P1-01 | pass | 假路径 \`/dev/ttyS4-not-exist\` 可发起 connect |
| P1-10 | pass | 未连接 send → \`not connected\` |
| P1-09 | pass | 一发一收可见响应 |
| P0-05 | block | COM7 \`read_logs\` 未跟踪当前 ttyS4 写出，无法证明 exclusive 门 |
| P1-04 | block | 间隔200夹具已装；对端未收到两次写出时间戳 |
| P3-04 | block | 对端日志陈旧，中途停应答无法可靠脚本 |
| P1-02/P1-03/P2-02/P2-11/P2-12/P2-13 | block | 环境做不到（权限/线参/大包/拔线/写超时） |
| P1-06/13/16/17/19、P2-04/06/07/14/15/16 | skip | GapEngineTest 已锁 |
| P3-01/P3-02 | block | 浸泡待稳定对端排期 |
| P3-03 | skip | 24h 可选，不挡发布 |

机器可读：[\\_layer2-results.json](_layer2-results.json)

### 备注

- Demo 已加调试按钮：\`断开(disconnect)\` / \`间隔200再开\` / \`假路径连接\` / \`队列2/未连发\`。
- COM7 页签 \`open=true\`，但本轮 \`read_logs\` 最近 RX 停在约 09:01，而板子 11:45 仍有写出；对端证明类条目维持 block。
- 跑前 \`am force-stop com.yj.coffeemachines\`。

`;

if (!md.includes("2026-12-08 分层续跑")) {
  md = md.replace("## 2026-12-08 续跑（本机可执行部分）", section + "## 2026-12-08 续跑（本机可执行部分）");
  fs.writeFileSync(mdPath, md);
}

console.log("patched marks", Object.keys(run.marks).length);
console.log(run.summary);
