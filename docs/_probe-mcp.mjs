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
          resolve({
            status: res.statusCode,
            headers: res.headers,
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
    const payload = lines.map((l) => l.slice(5).trim()).join("\n");
    return JSON.parse(payload);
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
    clientInfo: { name: "ok-serialport", version: "1.0" },
  },
});
console.log("init", init.status, init.sessionId);
console.log(parse(init.raw));
const sid = init.sessionId;
await post(
  {
    jsonrpc: "2.0",
    method: "notifications/initialized",
    params: {},
  },
  sid
);
const tools = await post(
  {
    jsonrpc: "2.0",
    id: 2,
    method: "tools/list",
    params: {},
  },
  sid
);
const listed = parse(tools.raw);
console.log(
  "tools",
  (listed?.result?.tools || []).map((t) => t.name).join(", ")
);
