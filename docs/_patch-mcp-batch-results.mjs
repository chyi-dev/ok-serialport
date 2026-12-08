import fs from "fs";

const peer = JSON.parse(fs.readFileSync("docs/_mcp-batch-results.json", "utf8"));
const byId = Object.fromEntries(peer.results.map((r) => [r.id, r]));

function upsert(list, id, status, detail) {
  const i = list.findIndex((x) => x.id === id);
  const row = { id, status, detail };
  if (i >= 0) list[i] = row;
  else list.push(row);
}

const layer2 = JSON.parse(fs.readFileSync("docs/_layer2-results.json", "utf8"));
for (const r of peer.results) {
  upsert(layer2.results, r.id, r.status, r.detail);
}
layer2.at = peer.at;
layer2.mcpBatchAt = peer.at;
layer2.summary =
  `MCP 批跑 ${peer.results.length} 条（Demo+adb+COM7）；` +
  peer.results.map((r) => `${r.id}=${r.status}`).join(",");
fs.writeFileSync("docs/_layer2-results.json", JSON.stringify(layer2, null, 2));

const device = JSON.parse(fs.readFileSync("docs/serial-port-device-test-results.json", "utf8"));
device.at = peer.at;
if (!device.rounds) device.rounds = [];
device.rounds.push({ at: peer.at, name: "mcp-batch", peer: "COM7", results: peer.results });
if (Array.isArray(device.results)) {
  for (const r of peer.results) upsert(device.results, r.id, r.status, r.detail);
}
device.summary = layer2.summary;
fs.writeFileSync("docs/serial-port-device-test-results.json", JSON.stringify(device, null, 2));

let md = fs.readFileSync("docs/serial-port-device-test-results.md", "utf8");
const rows = peer.results
  .map((r) => `| ${r.id} | ${r.status} | ${String(r.detail).replace(/\|/g, "/")} |`)
  .join("\n");
const section = `## 2026-12-08 MCP 批跑结果

时间：${peer.at}（\`${peer.device}\` / \`${peer.port}\` / ${peer.peer}）

| 条目 | 结果 | 说明 |
|---|---|---|
${rows}

机器可读：[\\_mcp-batch-results.json](_mcp-batch-results.json)

`;
if (!md.includes("MCP 批跑结果")) {
  md = md.replace(
    "## 2026-12-08 MCP 批跑范围（Demo + adb + COM7）",
    section + "## 2026-12-08 MCP 批跑范围（Demo + adb + COM7）"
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
for (const r of peer.results) {
  run.marks[r.id] = r.status;
  run.notes[r.id] = r.detail;
}
html = html.replace(
  m[0],
  `<script id="run-result" type="application/json">${JSON.stringify(run)}</script>`
);
fs.writeFileSync(htmlPath, html);
console.log("patched results for", peer.results.length, "cases");
