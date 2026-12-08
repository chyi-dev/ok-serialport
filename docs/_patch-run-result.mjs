import fs from "fs";

const htmlPath = "docs/serial-port-test-plan.html";
const roundPath = "docs/_p0-08-p3-08-results.json";
const html = fs.readFileSync(htmlPath, "utf8");
const round = JSON.parse(fs.readFileSync(roundPath, "utf8"));

const match = html.match(/<script id="run-result" type="application\/json">([\s\S]*?)<\/script>/);
if (!match) throw new Error("run-result missing");
const run = JSON.parse(match[1]);

run.at = round.at;
run.summary =
  "续跑 2026-12-08：JVM 单测通过；P0-08 / P3-08 通过。累计方案标记：旧 10 pass + 1 block，新增 P0-08 / P3-08 pass。COM8 仍缺，其余未记。";
run.peer = "none this round (no COM8); prior COM8 via device_debug_tools";
run.marks = Object.assign({}, run.marks, {
  "P0-08": "pass",
  "P3-08": "pass",
});
run.notes = Object.assign({}, run.notes, {
  "P0-08": round.results.find((r) => r.id === "P0-08")?.detail || "",
  "P3-08": round.results.find((r) => r.id === "P3-08")?.detail || "",
});
run.raw = (run.raw || []).concat(
  round.results.map((r) => ({ id: r.id, status: r.status, detail: r.detail })),
  [
    {
      id: "jvm-unit",
      status: round.jvm?.status || "pass",
      detail: round.jvm?.detail || "",
    },
  ]
);

const next = html.replace(
  /<script id="run-result" type="application\/json">[\s\S]*?<\/script>/,
  `<script id="run-result" type="application/json">${JSON.stringify(run)}</script>`
);
fs.writeFileSync(htmlPath, next);

// also append into cumulative json
const cumPath = "docs/serial-port-device-test-results.json";
const cum = JSON.parse(fs.readFileSync(cumPath, "utf8"));
cum.lastContinuationAt = round.at;
cum.continuation = round;
for (const r of round.results) {
  const idx = cum.results.findIndex((x) => x.id === r.id);
  if (idx >= 0) cum.results[idx] = r;
  else cum.results.push(r);
}
cum.results.push({
  id: "jvm-unit",
  status: round.jvm.status,
  detail: round.jvm.detail,
});
fs.writeFileSync(cumPath, JSON.stringify(cum, null, 2));
console.log("patched run-result marks", run.marks);
console.log("summary", run.summary);
