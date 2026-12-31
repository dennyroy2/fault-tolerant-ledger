// Step 34: the dashboard's server (a "backend for frontend").
//
// The browser never sees a token or the client secret. This server gets an
// access token for the read-only "dashboard" client (client credentials),
// keeps it until shortly before it expires, and forwards a fixed list of GET
// requests to the ledger (lib.mjs). It also serves the built React page and a
// summary of the committed harness results. No dependencies: node:http only.
//
//   PORT                    3000
//   HOST                    127.0.0.1 (0.0.0.0 in the container)
//   LEDGER_URL              http://localhost:8080
//   TOKEN_URL               http://localhost:8180/realms/ledger/protocol/openid-connect/token
//   DASHBOARD_CLIENT_ID     dashboard
//   DASHBOARD_CLIENT_SECRET required
//   RESULTS_DIR             the repo's harness/results
//   STATIC_DIR              ../dist

import { createServer } from "node:http";
import { readFile, stat } from "node:fs/promises";
import { extname, join, normalize, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

import {
  CRASH_EXPERIMENTS, ledgerRequestFor, parseCsv, parsePrometheus,
  summarizeBench, summarizeCrashRuns, summarizeMetrics,
} from "./lib.mjs";

const here = fileURLToPath(new URL(".", import.meta.url));
const config = {
  port: Number(process.env.PORT ?? 3000),
  host: process.env.HOST ?? "127.0.0.1",
  ledgerUrl: process.env.LEDGER_URL ?? "http://localhost:8080",
  tokenUrl: process.env.TOKEN_URL ?? "http://localhost:8180/realms/ledger/protocol/openid-connect/token",
  clientId: process.env.DASHBOARD_CLIENT_ID ?? "dashboard",
  clientSecret: process.env.DASHBOARD_CLIENT_SECRET,
  resultsDir: resolve(here, process.env.RESULTS_DIR ?? "../../harness/results"),
  staticDir: resolve(here, process.env.STATIC_DIR ?? "../dist"),
};
if (!config.clientSecret) {
  console.error("DASHBOARD_CLIENT_SECRET is required (local dev: dashboard-dev-secret)");
  process.exit(1);
}

// ---- access token ----------------------------------------------------------

let cached = null; // { token, expiresAt }

async function accessToken() {
  if (cached && Date.now() < cached.expiresAt) return cached.token;
  const response = await fetch(config.tokenUrl, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "client_credentials",
      client_id: config.clientId,
      client_secret: config.clientSecret,
    }),
    signal: AbortSignal.timeout(5000),
  });
  if (!response.ok) throw new Error(`token endpoint answered ${response.status}`);
  const body = await response.json();
  // Renew 30 s early, so a token never expires on its way to the ledger.
  cached = { token: body.access_token, expiresAt: Date.now() + (body.expires_in - 30) * 1000 };
  return cached.token;
}

async function ledgerGet(path) {
  const send = async () =>
    fetch(config.ledgerUrl + path, {
      headers: { authorization: `Bearer ${await accessToken()}` },
      signal: AbortSignal.timeout(5000),
    });
  let response = await send();
  if (response.status === 401) {   // e.g. Keycloak restarted with new keys
    cached = null;
    response = await send();
  }
  return response;
}

// ---- harness results ---------------------------------------------------------

async function harnessSummary() {
  const read = async (path) => {
    try {
      return parseCsv(await readFile(join(config.resultsDir, path), "utf8"));
    } catch {
      return null;
    }
  };
  const crash = [];
  for (const experiment of CRASH_EXPERIMENTS) {
    const rows = await read(join(experiment.dir, "runs.csv"));
    if (rows) crash.push(summarizeCrashRuns(experiment, rows));
  }
  const bench = await read(join("step32-bench", "bench.csv"));
  return { crash, bench: bench ? summarizeBench(bench) : [] };
}

// ---- HTTP --------------------------------------------------------------------

const SECURITY_HEADERS = {
  "content-security-policy":
    "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; " +
    "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
  "x-content-type-options": "nosniff",
  "referrer-policy": "no-referrer",
  "cache-control": "no-store",
};

function send(res, status, body, type = "application/json") {
  res.writeHead(status, { ...SECURITY_HEADERS, "content-type": type });
  res.end(typeof body === "string" || Buffer.isBuffer(body) ? body : JSON.stringify(body));
}

const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript", ".css": "text/css",
  ".svg": "image/svg+xml", ".png": "image/png", ".ico": "image/x-icon", ".json": "application/json" };

async function serveStatic(pathname, res) {
  const target = normalize(join(config.staticDir, decodeURIComponent(pathname)));
  if (target !== config.staticDir && !target.startsWith(config.staticDir + sep)) {
    return send(res, 404, { error: "not found" });
  }
  let file = target;
  try {
    if ((await stat(file)).isDirectory()) file = join(file, "index.html");
  } catch {
    file = join(config.staticDir, "index.html");   // the single page handles its own routes
  }
  try {
    send(res, 200, await readFile(file), TYPES[extname(file)] ?? "application/octet-stream");
  } catch {
    send(res, 404, "Build the page first: npm run build", "text/plain");
  }
}

async function handle(req, res) {
  if (req.method !== "GET" && req.method !== "HEAD") {
    res.setHeader("allow", "GET, HEAD");
    return send(res, 405, { error: "the dashboard is read-only" });
  }
  const url = new URL(req.url, "http://dashboard");
  if (url.pathname === "/api/harness") return send(res, 200, await harnessSummary());
  if (!url.pathname.startsWith("/api/")) return serveStatic(url.pathname, res);

  const path = ledgerRequestFor(url.pathname, url.searchParams);
  if (!path) return send(res, 404, { error: "not found" });
  let response;
  try {
    response = await ledgerGet(path);
  } catch (e) {
    return send(res, 502, { error: "ledger unreachable", detail: String(e.message) });
  }
  if (url.pathname === "/api/reconciliation/latest" && response.status === 404) {
    return send(res, 200, { none: true });
  }
  if (!response.ok) return send(res, 502, { error: `ledger answered ${response.status}` });
  if (url.pathname === "/api/metrics") {
    return send(res, 200, summarizeMetrics(parsePrometheus(await response.text())));
  }
  return send(res, 200, await response.text());
}

createServer((req, res) => {
  handle(req, res).catch((e) => {
    console.error(e);
    if (!res.headersSent) send(res, 500, { error: "internal error" });
  });
}).listen(config.port, config.host, () => {
  console.log(`dashboard on http://${config.host}:${config.port} -> ${config.ledgerUrl}`);
});
