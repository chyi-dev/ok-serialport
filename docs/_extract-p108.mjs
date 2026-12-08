import fs from "fs";
const h = fs.readFileSync("docs/serial-port-test-plan.html", "utf8");
const m = h.match(/<script id="plan-data"[^>]*>([\s\S]*?)<\/script>/);
const d = JSON.parse(m[1]);
const p1 = d.CASES.filter((x) => x.id.startsWith("P1-"));
console.log("P1-08:", JSON.stringify(d.CASES.find((x) => x.id === "P1-08"), null, 2));
console.log("\nP1 with peer needing reply:");
for (const c of p1) {
  if (c.peer && !/不必|口在即可|无需/.test(c.peer)) {
    console.log(c.id, c.title, "| peer:", c.peer.slice(0, 80));
  }
}