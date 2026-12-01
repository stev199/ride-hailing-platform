// Test Viewer (Part E4) - live and replay modes, no paid services.
// LIVE: streams each connected adb device as MJPEG (screencap polling), accepts step()
// events from the Step Storyboard helper (POST /api/step), shows pass/fail counters and
// logcat tails. REPLAY: serves any run directory's storyboard + timeline.json.
// Token protection: set VIEWER_TOKEN - requests without ?token= or header are rejected.
const express = require("express");
const { spawn } = require("child_process");
const fs = require("fs");
const path = require("path");
const http = require("http");
const { WebSocketServer } = require("ws");

const PORT = process.env.PORT || 7070;
/** CodeQL js/missing-rate-limiting close-out (P11-4): the viewer is a CI/dev
 * evidence tool - bind to loopback by default so only same-host processes
 * (adb scripts, the cloudflared quick tunnel) reach it; VIEWER_PUBLIC=1
 * restores the all-interfaces bind for a deliberately exposed deployment. */
const HOST = process.env.VIEWER_PUBLIC === "1" ? undefined : "127.0.0.1";
const TOKEN = process.env.VIEWER_TOKEN || "";
const REPLAY_DIR = process.env.REPLAY_DIR || "";
const app = express();
app.use(express.json({ limit: "4mb" }));

/** CodeQL js/prototype-polluting-assignment close-out (P11-4): state keys
 * (testId, device key) come from request bodies - reject prototype keys and
 * non-printable junk before anything is used as an object key. */
const SAFE_KEY = /^[A-Za-z0-9._:@\-]{1,128}$/;
function safeKey(s) {
  return typeof s === "string" && SAFE_KEY.test(s) && !/^(__proto__|constructor|prototype)$/.test(s)
    ? s
    : null;
}

/** CodeQL js/missing-rate-limiting close-out (P11-4): the adb-spawning and
 * fs-scanning endpoints get a per-IP sliding-window limiter (the UI polls at
 * ~1 fps per device, so 30/10s per IP is 15x headroom; floods 429). */
const RATE = { windowMs: 10_000, max: 30 };
const rateHits = new Map(); // ip -> [timestamps]
function rateLimit(req, res, next) {
  const ip = req.socket.remoteAddress || "unknown";
  const now = Date.now();
  const hits = (rateHits.get(ip) || []).filter((t) => now - t < RATE.windowMs);
  if (hits.length >= RATE.max) {
    res.status(429).json({ error: "rate limited" });
    return;
  }
  hits.push(now);
  rateHits.set(ip, hits);
  next();
}

function cookieToken(req) {
  for (const pair of (req.headers.cookie || "").split(";")) {
    const [k, ...rest] = pair.trim().split("=");
    if (k === "viewer_token") return rest.join("=");
  }
  return null;
}

function auth(req, res, next) {
  if (!TOKEN) return next();
  const direct = req.query.token || req.header("x-viewer-token");
  const t = direct || cookieToken(req);
  if (t !== TOKEN) return res.status(401).send("viewer token required");
  // Round-21 handshake (stuck-at-loading fix): the tunnel URL carries ?token=X
  // only on the page load - the page's own fetches / MJPEG img do NOT. Remember
  // a directly-authenticated caller so the browser carries the token from here
  // on (query/header tokens still always work).
  if (direct) {
    res.setHeader("Set-Cookie", `viewer_token=${TOKEN}; Path=/; HttpOnly; SameSite=Lax`);
  }
  next();
}
app.use(auth);

// ---------- state ----------
const state = {
  tests: {}, // testId -> { name, app, shard, status, steps: [], startedAt }
  counters: { passed: 0, failed: 0, running: 0 },
  logs: { backend: [], devices: {} },
};
const clients = new Set();
function broadcast(msg) {
  const data = JSON.stringify(msg);
  for (const c of clients) if (c.readyState === 1) c.send(data);
}

// ---------- API: storyboard step events (from androidTest helper / playwright) ----------
app.post("/api/step", (req, res) => {
  const { testId, test, app, shard, step, status, screenshot, event } = req.body || {};
  const key = safeKey(testId);
  if (!key) return res.status(400).json({ error: "testId required (safe key)" });
  let t = state.tests[key];
  if (!t) {
    t = state.tests[key] = {
      name: String(test || key).slice(0, 200), app: String(app || "unknown").slice(0, 40), shard: Number.isFinite(shard) ? shard : 0,
      status: "running", steps: [], startedAt: new Date().toISOString(),
    };
    state.counters.running++;
  }
  if (event === "test-end") {
    t.status = status === "passed" || status === "failed" ? status : "done";
    t.endedAt = new Date().toISOString();
    state.counters.running = Math.max(0, state.counters.running - 1);
    if (t.status === "passed") state.counters.passed++;
    if (t.status === "failed") state.counters.failed++;
  } else if (step) {
    t.steps.push({ step: String(step).slice(0, 200), at: new Date().toISOString(), screenshot: screenshot || null });
  }
  broadcast({ type: "step", testId: key, test: t });
  res.json({ ok: true });
});

app.post("/api/log", (req, res) => { // backend/device log tails
  const { source, device, line } = req.body || {};
  const key = safeKey(device || source || "backend");
  if (!key) return res.status(400).json({ error: "safe source/device key required" });
  const buf = state.logs.devices[key] || (state.logs.devices[key] = []);
  buf.push(`${new Date().toISOString()} ${String(line || "").slice(0, 2000)}`);
  if (buf.length > 500) buf.shift();
  broadcast({ type: "log", key, line });
  res.json({ ok: true });
});

app.get("/api/state", (req, res) => res.json(state));

// ---------- device frames ----------
// Round-21: one-shot frame endpoint. The MJPEG /stream below works on direct
// connections but EMPIRICALLY STALLS behind a cloudflared quick tunnel - even
// with frames flowing every ~850ms, ZERO bytes (headers included) reach the
// browser for the long-lived multipart response (sandbox tunnel test, run vs
// localhost), so the live page's device panels would stay black through the
// tunnel. /frame/:serial returns ONE screencap per COMPLETED request - the same
// short response shape as /api/state, which provably crosses the tunnel. The
// page polls it (~1 fps). /stream is kept for direct (localhost) use.
const shotCache = new Map(); // serial -> {at, buf}
app.get("/frame/:serial", rateLimit, (req, res) => {
  const serial = req.params.serial;
  const cached = shotCache.get(serial);
  if (cached && Date.now() - cached.at < 500) { // coalesce concurrent page polls
    res.type("png").set("Cache-Control", "no-store").send(cached.buf);
    return;
  }
  let buf = Buffer.alloc(0);
  let done = false;
  const fail = (code, msg) => {
    if (done) return;
    done = true;
    res.status(code).json({ error: msg });
  };
  let proc;
  try {
    proc = spawn("adb", ["-s", serial, "exec-out", "screencap", "-p"]);
  } catch (_) {
    return fail(404, "adb unavailable");
  }
  const timeout = setTimeout(() => { try { proc.kill("SIGKILL"); } catch (_) {} fail(404, "screencap timeout"); }, 5000);
  proc.stdout.on("data", (d) => (buf = Buffer.concat([buf, d])));
  proc.on("error", () => { clearTimeout(timeout); fail(404, "adb unavailable"); });
  proc.on("close", () => {
    clearTimeout(timeout);
    if (done) return;
    done = true;
    if (buf.length > 8) {
      shotCache.set(serial, { at: Date.now(), buf });
      res.type("png").set("Cache-Control", "no-store").send(buf);
    } else {
      fail(404, "no frame from device " + serial);
    }
  });
});

// ---------- MJPEG (direct connections only; see /frame above) ----------
const mjpegStreams = new Map();
app.get("/stream/:serial", (req, res) => {
  const serial = req.params.serial;
  res.writeHead(200, {
    "Content-Type": "multipart/x-mixed-replace; boundary=frame",
    "Cache-Control": "no-store",
  });
  // Round-21: flush the headers NOW. writeHead alone does not put bytes on the
  // wire - headers only go out with the first frame write (~700ms later IF the
  // screencap succeeds; NEVER when the device is gone). The browser <img> then
  // hangs with no response at all. flushHeaders makes the MJPEG response start
  // immediately; frames follow when devices exist.
  res.flushHeaders();
  let timer = null;
  const push = async () => {
    try {
      const proc = spawn("adb", ["-s", serial, "exec-out", "screencap", "-p"]);
      let buf = Buffer.alloc(0);
      proc.stdout.on("data", (d) => (buf = Buffer.concat([buf, d])));
      proc.on("close", () => {
        if (buf.length > 8 && res.writable) {
          res.write(`--frame\r\nContent-Type: image/png\r\nContent-Length: ${buf.length}\r\n\r\n`);
          res.write(buf);
          res.write("\r\n");
        }
      });
      proc.on("error", () => {});
    } catch (_) { /* device gone */ }
  };
  timer = setInterval(push, 700); // ~1.5 fps base; scrcpy upgrade path documented in README
  mjpegStreams.set(serial, timer);
  req.on("close", () => { clearInterval(timer); mjpegStreams.delete(serial); });
});

app.get("/api/serials", rateLimit, (req, res) => {
  // adb may be absent (viewer used for REPLAY-only runs / non-Android hosts): an
  // unhandled spawn 'error' event CRASHED the whole server here - the web view died
  // instead of degrading (caught by the round-11 local smoke). Answer the empty list.
  let p;
  try {
    p = spawn("adb", ["devices"]);
  } catch (_) {
    return res.json({ serials: [], replayDir: REPLAY_DIR || null });
  }
  let out = "";
  let answered = false;
  const answer = (serials) => {
    if (answered) return;
    answered = true;
    res.json({ serials, replayDir: REPLAY_DIR || null });
  };
  p.stdout.on("data", (d) => (out += d));
  p.on("error", () => answer([]));
  p.on("close", () => {
    const serials = out.split("\n").filter((l) => /device\s*$/.test(l)).map((l) => l.split("\t")[0]);
    answer(serials);
  });
});

// ---------- static UI ----------
app.get("/", (req, res) => {
  res.type("html").send(`<!doctype html><html><head><meta charset="utf-8">
<title>ride-hailing Test Viewer</title>
<style>
 body{font-family:system-ui,sans-serif;background:#0f172a;color:#e2e8f0;margin:0}
 h1{font-size:1.2rem;padding:.8rem 1rem;margin:0;background:#1e293b}
 #grid{display:flex;flex-wrap:wrap;gap:12px;padding:12px}
 .panel{background:#1e293b;border-radius:8px;padding:8px;min-width:320px}
 .panel h3{margin:.2rem 0 .5rem;font-size:.9rem}
 img{max-width:100%;border-radius:4px;background:#000}
 #tests{padding:0 12px 20px}
 table{border-collapse:collapse;width:100%}
 td,th{border:1px solid #334155;padding:4px 8px;font-size:.85rem;text-align:left}
 .pass{color:#4ade80}.fail{color:#f87171}.run{color:#facc15}
 #counters{padding:.5rem 1rem;font-size:.95rem}
</style></head><body>
<h1>ride-hailing-platform Test Viewer</h1>
<div id="counters">loading…</div>
<div id="grid"></div>
<div id="tests"><table id="tbl"><tr><th>test</th><th>app</th><th>shard</th><th>status</th><th>last step</th><th>steps</th></tr></table></div>
<script>
// Round-21 (stuck-at-loading fix): propagate the ?token= from the tunnel URL to
// every in-page request (fetch + MJPEG img). The server also issues a cookie on
// the page load, so this is belt and braces for cookie-less browsers.
const TOK = new URLSearchParams(location.search).get('token') || '';
function tk(p){ return p + (p.includes('?') ? '&' : '?') + 'token=' + encodeURIComponent(TOK); }
async function refresh(){
  try {
    const s = await (await fetch(tk('/api/state'))).json();
    document.getElementById('counters').innerHTML =
      'passed: <b class="pass">'+s.counters.passed+'</b> failed: <b class="fail">'+s.counters.failed+
      '</b> running: <b class="run">'+s.counters.running+'</b>';
    const r = await (await fetch(tk('/api/serials'))).json();
    const grid = document.getElementById('grid');
    if(!grid.childElementCount || grid.dataset.sig!==r.serials.join(',')){
      grid.dataset.sig=r.serials.join(','); grid.innerHTML='';
      for(const ser of r.serials){
        const d=document.createElement('div'); d.className='panel';
        // Round-21: poll /frame (completed request per frame) - the MJPEG
        // /stream stalls behind the quick tunnel; see server.js /frame.
        d.innerHTML='<h3>device '+ser+'</h3><img data-ser="'+ser+'" alt="screen '+ser+'" style="min-height:120px">';
        const im=d.querySelector('img');
        im.onload=()=>{ im.dataset.ok='1'; };
        im.onerror=()=>{ im.dataset.ok='0'; }; // device gone: keep the last good frame
        grid.appendChild(d);
      }
    }
    for(const im of grid.querySelectorAll('img')){
      if(im.dataset.ok!=='0') im.src=tk('/frame/'+im.dataset.ser)+'&t='+Date.now();
    }
    const tb=document.getElementById('tbl');
    const rows=Object.entries(s.tests).map(([id,t])=>
      '<tr><td>'+t.name+'</td><td>'+t.app+'</td><td>'+t.shard+'</td><td class="'+t.status+'">'+t.status+
      '</td><td>'+(t.steps.length?t.steps[t.steps.length-1].step:'-')+'</td><td>'+t.steps.length+'</td></tr>');
    tb.innerHTML='<tr><th>test</th><th>app</th><th>shard</th><th>status</th><th>last step</th><th>steps</th></tr>'+rows.join('');
  } catch(e) {
    // A viewer that silently stays on "loading…" is how round-21 shipped broken.
    document.getElementById('counters').innerHTML =
      '<b class="fail">viewer error: '+String(e.message || e)+'</b> (retrying…)';
  }
}
refresh(); setInterval(refresh,2000);
</script></body></html>`);
});

// ---------- REPLAY mode: serve a run directory's storyboard statically ----------
if (REPLAY_DIR && fs.existsSync(REPLAY_DIR)) {
  app.use("/replay", express.static(REPLAY_DIR));
  let replayIndexCache = { at: 0, runs: [] }; // 2s cache: the dir scan is the CodeQL-flagged cost
  app.get("/replay-index", rateLimit, (req, res) => {
    const now = Date.now();
    if (now - replayIndexCache.at > 2000) {
      replayIndexCache = {
        at: now,
        runs: fs.readdirSync(REPLAY_DIR).filter((f) => fs.statSync(path.join(REPLAY_DIR, f)).isDirectory()),
      };
    }
    res.json({ runs: replayIndexCache.runs });
  });
}

const server = http.createServer(app);
const wss = new WebSocketServer({ server });
wss.on("connection", (c) => { clients.add(c); c.on("close", () => clients.delete(c)); });

server.listen(PORT, HOST, () => console.log(`Test Viewer on http://${HOST || "0.0.0.0"}:${PORT}${TOKEN ? " (token protected)" : ""}${REPLAY_DIR ? ` replay=${REPLAY_DIR}` : ""}${HOST ? " (loopback bind)" : " (PUBLIC bind)"}`));
