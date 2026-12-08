import http from "http";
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
const init = await post({
  jsonrpc: "2.0",
  id: 1,
  method: "initialize",
  params: {
    protocolVersion: "2024-11-05",
    capabilities: {},
    clientInfo: { name: "peek", version: "1" },
  },
});
const sid = init.sessionId;
await post({ jsonrpc: "2.0", method: "notifications/initialized", params: {} }, sid);
const res = await post(
  {
    jsonrpc: "2.0",
    id: 2,
    method: "tools/call",
    params: { name: "read_logs", arguments: { tabName: "COM7" } },
  },
  sid
);
const logs = JSON.parse(parse(res.raw).result.content[0].text);
const rx = logs.filter((l) => l.dir === "rx").slice(-10);
console.log(JSON.stringify(rx, null, 2));
