/**
 * V2GET API (Cloudflare Worker)
 *
 * Bindings: DB (D1 database), ADMIN_SECRET (secret). V2GET_KV (the old KV namespace) is optional: while it is bound,
 * a user or a session that is not in D1 yet is read from it once and copied over, so nobody has to sign in again;
 * remove the binding when the move is done.
 *
 * Why D1 and not KV: KV's free plan allows 1000 writes a day, D1's allows 100,000 rows written and 5 million rows read.
 * D1 also does the counting in one atomic statement, so two reports at the same moment are both counted.
 *
 * Passwords are stored as PBKDF2-SHA256 hashes; sessions are random tokens stored hashed.
 * Time is the Worker's own: quota and expiry are decided here, never by the phone's clock.
 */

const enc = new TextEncoder();
const PBKDF2_ITERATIONS = 100000; // the most Workers' WebCrypto accepts
const SESSION_TTL = 7 * 24 * 3600;
// A session lives past SESSION_TTL for as long as its account is still valid (no expiry date: up to this cap),
// so a user is not signed out in the middle of the account's period.
const SESSION_MAX_TTL = 400 * 24 * 3600;
const MAX_FAILS = 10;
const FAIL_WINDOW = 900;
const MAX_DELTA = 50 * 1024 ** 3;
const DUMMY_SALT = new Uint8Array(16);
const REPORT_KEEP_MS = 2 * 24 * 3600 * 1000; // how long a report id is remembered

const json = (data, status = 200) =>
  new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
  });

const toHex = (bytes) => [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
const fromHex = (hex) => Uint8Array.from(hex.match(/../g) || [], (h) => parseInt(h, 16));
const toB64Url = (bytes) =>
  btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");

function equalBytes(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

async function sha256(text) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(text)));
}

async function pbkdf2(password, salt, iterations) {
  const key = await crypto.subtle.importKey("raw", enc.encode(password), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits({ name: "PBKDF2", salt, iterations, hash: "SHA-256" }, key, 256);
  return new Uint8Array(bits);
}

async function hashNewPassword(password) {
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const hash = await pbkdf2(password, salt, PBKDF2_ITERATIONS);
  return { salt: toHex(salt), hash: toHex(hash), iterations: PBKDF2_ITERATIONS };
}

function normalizeUsername(value) {
  const name = String(value || "").trim().toLowerCase();
  return /^[a-z0-9._-]{3,32}$/.test(name) ? name : null;
}

async function readJson(request) {
  try {
    const body = await request.json();
    return body && typeof body === "object" ? body : {};
  } catch {
    return {};
  }
}

/** The end of an expiry written as a date (yyyy-mm-dd) is the end of that day, UTC. */
function expiryMillis(expiresAt) {
  if (!expiresAt) return Infinity;
  const text = String(expiresAt);
  const ms = Date.parse(text.length === 10 ? `${text}T23:59:59Z` : text);
  return Number.isNaN(ms) ? 0 : ms;
}

function accountState(user, nowMs) {
  const expired = nowMs > expiryMillis(user.expiresAt);
  const exhausted = user.quotaBytes > 0 && user.usedBytes >= user.quotaBytes;
  // The reason an account cannot be used, for the app's "account ended / blocked" screen.
  const status = user.disabled ? "disabled" : expired ? "expired" : exhausted ? "exhausted" : "active";
  return { expired, exhausted, status, active: status === "active" };
}

function userView(user, nowMs) {
  const state = accountState(user, nowMs);
  return {
    username: user.displayName || user.username,
    quotaBytes: user.quotaBytes,
    usedBytes: user.usedBytes,
    expiresAt: user.expiresAt || "",
    subscriptionType: user.plan || "",
    isActive: state.active,
    status: state.status,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Storage (D1). The tables are created by the Worker itself the first time it runs, so there is nothing to paste
// into a console; the same statements are in schema.sql for anyone who prefers to.
// ---------------------------------------------------------------------------------------------------------------

const SCHEMA = [
  `CREATE TABLE IF NOT EXISTS users (
    username TEXT PRIMARY KEY,
    display_name TEXT NOT NULL DEFAULT '',
    salt TEXT NOT NULL,
    hash TEXT NOT NULL,
    iterations INTEGER NOT NULL DEFAULT 100000,
    quota_bytes INTEGER NOT NULL DEFAULT 0,
    used_bytes INTEGER NOT NULL DEFAULT 0,
    expires_at TEXT NOT NULL DEFAULT '',
    plan TEXT NOT NULL DEFAULT '',
    disabled INTEGER NOT NULL DEFAULT 0
  )`,
  `CREATE TABLE IF NOT EXISTS sessions (
    token_id TEXT PRIMARY KEY,
    username TEXT NOT NULL,
    created INTEGER NOT NULL
  )`,
  `CREATE TABLE IF NOT EXISTS login_fails (
    username TEXT PRIMARY KEY,
    count INTEGER NOT NULL,
    last_at INTEGER NOT NULL
  )`,
  `CREATE TABLE IF NOT EXISTS app_settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
  )`,
  `CREATE TABLE IF NOT EXISTS server_votes (
    server_key TEXT NOT NULL,
    username TEXT NOT NULL,
    ok INTEGER NOT NULL,
    at INTEGER NOT NULL,
    PRIMARY KEY (server_key, username)
  )`,
  `CREATE INDEX IF NOT EXISTS server_votes_at ON server_votes (at)`,
  `CREATE TABLE IF NOT EXISTS reports (
    username TEXT NOT NULL,
    session_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    at INTEGER NOT NULL,
    PRIMARY KEY (username, session_id, seq)
  )`,
  `CREATE TABLE IF NOT EXISTS device_log (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL DEFAULT '',
    ip TEXT NOT NULL DEFAULT '',
    version TEXT NOT NULL DEFAULT '',
    model TEXT NOT NULL DEFAULT '',
    first_seen INTEGER NOT NULL,
    last_seen INTEGER NOT NULL,
    hits INTEGER NOT NULL DEFAULT 1
  )`,
  `CREATE INDEX IF NOT EXISTS device_log_user ON device_log (username, last_seen)`,
  `CREATE TABLE IF NOT EXISTS rate_limit (
    key TEXT PRIMARY KEY,
    count INTEGER NOT NULL,
    window_start INTEGER NOT NULL
  )`,
];

let schemaReady = null;

/** Creates the tables once per Worker instance; a table that exists costs no row. */
function ensureSchema(env) {
  if (!schemaReady) {
    schemaReady = env.DB.batch(SCHEMA.map((sql) => env.DB.prepare(sql)))
      // A database made before phone models were kept gets the column; where it exists the statement just fails.
      .then(() => env.DB.prepare("ALTER TABLE device_log ADD COLUMN model TEXT NOT NULL DEFAULT ''").run().catch(() => null))
      .catch((error) => {
      schemaReady = null;
      throw error;
    });
  }
  return schemaReady;
}

// ---------------------------------------------------------------------------------------------------------------
// Anti-spam and device log. A fixed-window counter in D1 (table rate_limit) bounds logins, guest pings and failed
// admin attempts per IP; table device_log keeps the latest IP of every signed-in session and every guest device.
// ---------------------------------------------------------------------------------------------------------------

function clientIp(request) {
  return request.headers.get("CF-Connecting-IP") || "";
}

/** Counts one hit for [key] in a window of [windowSec] seconds and returns the count inside the window. */
async function rateHit(env, key, windowSec, nowMs) {
  const start = nowMs - windowSec * 1000;
  const row = await env.DB.prepare(
    "INSERT INTO rate_limit (key, count, window_start) VALUES (?, 1, ?) " +
      "ON CONFLICT(key) DO UPDATE SET " +
      "count = CASE WHEN window_start < ? THEN 1 ELSE count + 1 END, " +
      "window_start = CASE WHEN window_start < ? THEN ? ELSE window_start END " +
      "RETURNING count",
  )
    .bind(key, nowMs, start, start, nowMs)
    .first();
  return row ? Number(row.count) : 1;
}

/** The count of [key] inside its window, without counting a hit. */
async function rateCount(env, key, windowSec, nowMs) {
  const row = await env.DB.prepare("SELECT count, window_start FROM rate_limit WHERE key = ?").bind(key).first();
  return row && Number(row.window_start) >= nowMs - windowSec * 1000 ? Number(row.count) : 0;
}

function tooMany() {
  return json({ error: "too_many_requests" }, 429);
}

/**
 * Writes the device's IP and phone model. A guest ("g:" id) is written once, the first time: later pings change
 * nothing. A session is rewritten only when its IP or model changed, or at most every ten minutes.
 */
async function recordDevice(env, id, username, ip, version, nowMs, model) {
  const m = String(model || "").replace(/[^\x20-\x7e]/g, "").trim().slice(0, 64);
  const v = String(version || "").slice(0, 24);
  try {
    if (id.startsWith("g:")) {
      await env.DB.prepare(
        "INSERT OR IGNORE INTO device_log (id, username, ip, version, model, first_seen, last_seen, hits) VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
      )
        .bind(id, username, ip.slice(0, 64), v, m, nowMs, nowMs)
        .run();
      return;
    }
    await env.DB.prepare(
      "INSERT INTO device_log (id, username, ip, version, model, first_seen, last_seen, hits) VALUES (?, ?, ?, ?, ?, ?, ?, 1) " +
        "ON CONFLICT(id) DO UPDATE SET ip = excluded.ip, version = excluded.version, " +
        "model = CASE WHEN excluded.model != '' THEN excluded.model ELSE device_log.model END, " +
        "last_seen = excluded.last_seen, hits = device_log.hits + 1 " +
        "WHERE device_log.ip != excluded.ip OR device_log.last_seen < excluded.last_seen - 600000 " +
        "OR (excluded.model != '' AND device_log.model != excluded.model)",
    )
      .bind(id, username, ip.slice(0, 64), v, m, nowMs, nowMs)
      .run();
  } catch (error) {
    // The log is a help: a failure of it never stops a request.
  }
}

/** The id a session has in the device log: the start of its token's hash, so the token itself is never stored. */
async function deviceIdOf(request) {
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) return null;
  return "s:" + toHex(await sha256(header.slice(7).trim())).slice(0, 16);
}

function rowToUser(row) {
  if (!row) return null;
  return {
    username: row.username,
    displayName: row.display_name,
    salt: row.salt,
    hash: row.hash,
    iterations: row.iterations,
    quotaBytes: row.quota_bytes,
    usedBytes: row.used_bytes,
    expiresAt: row.expires_at,
    plan: row.plan,
    disabled: Boolean(row.disabled),
  };
}

const insertUserSql = `INSERT OR IGNORE INTO users
  (username, display_name, salt, hash, iterations, quota_bytes, used_bytes, expires_at, plan, disabled)
  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`;

/** A user of the old KV storage copied into D1 once (INSERT OR IGNORE: a user already in D1 is never overwritten). */
async function importKvUser(env, username) {
  if (!env.V2GET_KV) return;
  const old = await env.V2GET_KV.get(`user:${username}`, { type: "json" });
  if (!old || !old.salt || !old.hash) return;
  await env.DB.prepare(insertUserSql)
    .bind(
      username,
      old.displayName || "",
      old.salt,
      old.hash,
      old.iterations || PBKDF2_ITERATIONS,
      Math.max(0, Math.round(old.quotaBytes || 0)),
      Math.max(0, Math.round(old.usedBytes || 0)),
      old.expiresAt || "",
      old.plan || "",
      old.disabled ? 1 : 0,
    )
    .run();
}

async function getUser(env, username) {
  const query = () => env.DB.prepare("SELECT * FROM users WHERE username = ?").bind(username).first();
  let row = await query();
  if (!row && env.V2GET_KV) {
    await importKvUser(env, username);
    row = await query();
  }
  return rowToUser(row);
}


// ---------------------------------------------------------------------------------------------------------------
// App updates. The latest version and its download link live in D1 (table app_settings, key "release") and are set
// with one curl (POST /api/v1/admin/release). The app sends its version in X-App-Version; a version older than the
// latest gets 426 "update_required" with the link on login and on the account check, so it cannot go on.
// ---------------------------------------------------------------------------------------------------------------

/** "v2.3.14-beta" -> [2, 3, 14]; null when there is no number at all. */
function parseVersion(value) {
  const match = /^v?(\d+(?:\.\d+){0,3})/i.exec(String(value || "").trim());
  return match ? match[1].split(".").map(Number) : null;
}

/** Negative when a is older than b, 0 when equal, positive when newer. */
function compareVersions(a, b) {
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const diff = (a[i] || 0) - (b[i] || 0);
    if (diff !== 0) return diff;
  }
  return 0;
}

async function getRelease(env) {
  const row = await env.DB.prepare("SELECT value FROM app_settings WHERE key = 'release'").first();
  if (!row) return null;
  try {
    return JSON.parse(row.value);
  } catch {
    return null;
  }
}

/** A 426 response when the app that asks is older than the latest release (and the release is forced), else null. */
async function updateGate(request, env) {
  const release = await getRelease(env);
  if (!release || !release.force) return null;
  const latest = parseVersion(release.version);
  if (!latest) return null;
  // An app that does not send its version is older than the check itself.
  const current = parseVersion(request.headers.get("X-App-Version")) || [0];
  if (compareVersions(current, latest) >= 0) return null;
  return json(
    { error: "update_required", latest_version: release.version, update_url: release.url, notes: release.notes || "" },
    426,
  );
}

/**
 * The announcement every app shows: the one the admin wrote, else a notice that a newer app version is out (so
 * guests and accounts learn of a release that is not forced). Its id is the release time, so a new release shows again.
 */
async function announcementFor(request, env) {
  const own = await getAnnouncement(env);
  if (own) return own;
  const release = await getRelease(env);
  const latest = release && parseVersion(release.version);
  const current = parseVersion(request.headers.get("X-App-Version"));
  if (!latest || !current || compareVersions(current, latest) >= 0) return null;
  return {
    id: release.updatedAt || 1,
    text: "نسخه جدید " + release.version + " منتشر شد." + (release.notes ? " " + release.notes : "") + " برای دانلود بزنید.",
    url: release.url,
  };
}

async function adminRelease(request, env, nowMs) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const body = await readJson(request);
  const version = String(body.version || "").trim().replace(/^v/i, "");
  const url = String(body.url || "").trim();
  if (!parseVersion(version)) return json({ error: "invalid_version" }, 400);
  if (!/^https:\/\/[^\s]+$/i.test(url) || url.length > 1000) return json({ error: "invalid_url" }, 400);
  const release = {
    version,
    url,
    notes: typeof body.notes === "string" ? body.notes.slice(0, 500) : "",
    // force:false only records the release; nobody is stopped until it is true.
    force: body.force === undefined ? true : Boolean(body.force),
    updatedAt: Math.floor(nowMs / 1000),
  };
  await env.DB.prepare(
    "INSERT INTO app_settings (key, value) VALUES ('release', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
  )
    .bind(JSON.stringify(release))
    .run();
  return json({ ok: true, release });
}

async function login(request, env, nowMs) {
  // Anti-spam: one IP may try this many logins in ten minutes (generous, since many phones share a carrier address).
  const ip = clientIp(request);
  if (ip && (await rateHit(env, "login:" + ip, 600, nowMs)) > 60) return tooMany();
  const body = await readJson(request);
  const username = normalizeUsername(body.username);
  const password = typeof body.password === "string" ? body.password : "";
  if (!username || password.length < 1 || password.length > 256) {
    return json({ error: "invalid_credentials" }, 401);
  }

  // An old app is stopped before any password work is done.
  const outdated = await updateGate(request, env);
  if (outdated) return outdated;

  const failRow = await env.DB.prepare("SELECT count, last_at FROM login_fails WHERE username = ?").bind(username).first();
  // The count lives for FAIL_WINDOW seconds after the last failure.
  const fails = failRow && nowMs - failRow.last_at < FAIL_WINDOW * 1000 ? failRow.count : 0;
  if (fails >= MAX_FAILS) return json({ error: "too_many_attempts" }, 429);

  const user = await getUser(env, username);
  // A missing user costs the same hashing as a present one, so timing does not say which names exist.
  const derived = await pbkdf2(
    password,
    user ? fromHex(user.salt) : DUMMY_SALT,
    user ? user.iterations || PBKDF2_ITERATIONS : PBKDF2_ITERATIONS,
  );
  const ok = user && equalBytes(derived, fromHex(user.hash));
  if (!ok) {
    await env.DB.prepare(
      "INSERT INTO login_fails (username, count, last_at) VALUES (?, ?, ?) " +
        "ON CONFLICT(username) DO UPDATE SET count = excluded.count, last_at = excluded.last_at",
    )
      .bind(username, fails + 1, nowMs)
      .run();
    return json({ error: "invalid_credentials" }, 401);
  }
  if (user.disabled) return json({ error: "account_disabled" }, 403);

  const token = toB64Url(crypto.getRandomValues(new Uint8Array(32)));
  const tokenId = toHex(await sha256(token));
  const statements = [
    env.DB.prepare("INSERT INTO sessions (token_id, username, created) VALUES (?, ?, ?)").bind(tokenId, username, nowMs),
    // Expired sessions are swept when someone signs in; nothing else ever removes them.
    env.DB.prepare("DELETE FROM sessions WHERE created < ?").bind(nowMs - SESSION_MAX_TTL * 1000),
    env.DB.prepare("DELETE FROM device_log WHERE last_seen < ?").bind(nowMs - 30 * 86400000),
    env.DB.prepare("DELETE FROM rate_limit WHERE window_start < ?").bind(nowMs - 86400000),
  ];
  // The newest sessions stay, up to the account's device limit; the oldest ones are signed out.
  const limit = await deviceLimit(env, username);
  if (limit > 0) {
    statements.push(
      env.DB.prepare(
        "DELETE FROM sessions WHERE username = ? AND token_id NOT IN " +
          "(SELECT token_id FROM sessions WHERE username = ? ORDER BY created DESC LIMIT ?)",
      ).bind(username, username, limit),
    );
  }
  // Nothing is deleted when nothing failed: a row that is not there costs nothing to leave alone.
  if (failRow) statements.push(env.DB.prepare("DELETE FROM login_fails WHERE username = ?").bind(username));
  await env.DB.batch(statements);
  await recordDevice(env, "s:" + tokenId.slice(0, 16), username, ip, request.headers.get("X-App-Version"), nowMs, request.headers.get("X-Device-Model"));

  return json({
    success: true,
    token,
    server_time: Math.floor(nowMs / 1000),
    user: userView(user, nowMs),
    // The worker hands out no core settings: the configuration is public and the app reads it from the repository.
  });
}

async function sessionUser(request, env, nowMs) {
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) return null;
  const tokenId = toHex(await sha256(header.slice(7).trim()));
  const minCreated = nowMs - SESSION_MAX_TTL * 1000;
  const find = async () => {
    const found = await env.DB.prepare(
      "SELECT u.*, s.created AS session_created FROM sessions s JOIN users u ON u.username = s.username WHERE s.token_id = ? AND s.created > ?",
    )
      .bind(tokenId, minCreated)
      .first();
    if (!found) return null;
    // Older than SESSION_TTL: still good while the account itself has not expired.
    const young = Number(found.session_created) > nowMs - SESSION_TTL * 1000;
    return young || expiryMillis(found.expires_at) > nowMs ? found : null;
  };
  let row = await find();
  if (!row && env.V2GET_KV) {
    // A session made before the move to D1: copied over once, with its own creation time, so it expires when it would have.
    const old = await env.V2GET_KV.get(`sess:${tokenId}`, { type: "json" });
    if (old && old.username && Number(old.created) > minCreated) {
      await importKvUser(env, old.username);
      await env.DB.prepare("INSERT OR IGNORE INTO sessions (token_id, username, created) VALUES (?, ?, ?)")
        .bind(tokenId, old.username, Number(old.created))
        .run();
      row = await find();
    }
  }
  return rowToUser(row);
}

/** True when the token belongs to a live session whose user is gone: the account was deleted from the panel. */
async function sessionWithoutUser(request, env, nowMs) {
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) return false;
  const tokenId = toHex(await sha256(header.slice(7).trim()));
  const row = await env.DB.prepare("SELECT 1 AS found FROM sessions WHERE token_id = ? AND created > ?")
    .bind(tokenId, nowMs - SESSION_MAX_TTL * 1000)
    .first();
  return Boolean(row);
}

async function usage(request, env, user, nowMs) {
  const body = await readJson(request);
  const sessionId = String(body.session_id || "");
  const seq = body.seq;
  const up = body.delta_uplink;
  const down = body.delta_downlink;
  const validDelta = (n) => Number.isInteger(n) && n >= 0 && n <= MAX_DELTA;
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(sessionId) || !Number.isInteger(seq) || seq < 0 || !validDelta(up) || !validDelta(down)) {
    return json({ error: "invalid_report" }, 400);
  }

  if (up + down > 0) {
    // One atomic batch: the report id is recorded, and the bytes are added only when it was not there yet (changes()
    // is 1 after an insert that happened, 0 after one that was ignored). The same report sent twice counts once, and
    // two reports at the same moment are both counted, because the addition is done by the database itself.
    await env.DB.batch([
      env.DB.prepare("INSERT OR IGNORE INTO reports (username, session_id, seq, at) VALUES (?, ?, ?, ?)").bind(
        user.username,
        sessionId,
        seq,
        nowMs,
      ),
      env.DB.prepare("UPDATE users SET used_bytes = used_bytes + ? WHERE username = ? AND changes() > 0").bind(
        up + down,
        user.username,
      ),
      // Report ids only matter while a phone may still resend one.
      env.DB.prepare("DELETE FROM reports WHERE at < ?").bind(nowMs - REPORT_KEEP_MS),
    ]);
    const fresh = await env.DB.prepare("SELECT used_bytes FROM users WHERE username = ?").bind(user.username).first();
    if (fresh) user.usedBytes = fresh.used_bytes;
  }
  const state = accountState(user, nowMs);
  return json({
    server_time: Math.floor(nowMs / 1000),
    is_active: state.active,
    status: state.status,
    quotaBytes: user.quotaBytes,
    usedBytes: user.usedBytes,
    action: state.active ? "CONTINUE" : "TERMINATE_SESSION",
  });
}

async function adminUser(request, env, nowMs) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const body = await readJson(request);
  const username = normalizeUsername(body.username);
  if (!username) return json({ error: "invalid_username" }, 400);

  const existing = await getUser(env, username);
  const user = existing || { username, usedBytes: 0 };
  if (typeof body.password === "string" && body.password.length >= 8) {
    Object.assign(user, await hashNewPassword(body.password));
  } else if (!existing) {
    return json({ error: "password_min_8_chars" }, 400);
  }
  if (body.quotaGB !== undefined) user.quotaBytes = Math.max(0, Math.round(Number(body.quotaGB) * 1024 ** 3));
  if (body.days !== undefined) user.expiresAt = new Date(nowMs + Number(body.days) * 86400000).toISOString().slice(0, 10);
  if (typeof body.expiresAt === "string") user.expiresAt = body.expiresAt;
  if (body.disabled !== undefined) user.disabled = Boolean(body.disabled);
  const resetUsage = Boolean(body.resetUsage);
  if (resetUsage) user.usedBytes = 0;
  if (typeof body.displayName === "string") user.displayName = body.displayName;
  if (typeof body.plan === "string") user.plan = body.plan;
  user.quotaBytes = user.quotaBytes ?? 0;

  // An upsert that leaves used_bytes alone unless the usage is reset: a report that lands meanwhile is not overwritten.
  await env.DB.prepare(
    `INSERT INTO users (username, display_name, salt, hash, iterations, quota_bytes, used_bytes, expires_at, plan, disabled)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT(username) DO UPDATE SET
       display_name = excluded.display_name, salt = excluded.salt, hash = excluded.hash,
       iterations = excluded.iterations, quota_bytes = excluded.quota_bytes, expires_at = excluded.expires_at,
       plan = excluded.plan, disabled = excluded.disabled,
       used_bytes = CASE WHEN ? THEN 0 ELSE users.used_bytes END`,
  )
    .bind(
      username,
      user.displayName || "",
      user.salt,
      user.hash,
      user.iterations || PBKDF2_ITERATIONS,
      user.quotaBytes,
      user.usedBytes || 0,
      user.expiresAt || "",
      user.plan || "",
      user.disabled ? 1 : 0,
      resetUsage ? 1 : 0,
    )
    .run();
  if (body.maxDevices !== undefined) {
    if (body.maxDevices === null) {
      await env.DB.prepare("DELETE FROM app_settings WHERE key = ?").bind("devices:" + username).run();
    } else {
      await putSetting(env, "devices:" + username, Math.max(0, Math.min(100, Math.round(Number(body.maxDevices) || 0))));
    }
  }
  const saved = (await getUser(env, username)) || user;
  return json({ ok: true, user: userView(saved, nowMs) });
}

// ---------------------------------------------------------------------------------------------------------------
// Admin: the same secret as the curl calls. A web page at /admin uses these endpoints.
// ---------------------------------------------------------------------------------------------------------------

async function requireAdmin(request, env) {
  const nowMs = Date.now();
  const ip = clientIp(request);
  // Anti-spam: ten wrong secrets from one IP lock the admin endpoints for that IP for fifteen minutes.
  if (ip && (await rateCount(env, "adm:" + ip, 900, nowMs)) >= 10) return tooMany();
  const given = request.headers.get("X-Admin-Secret") || "";
  if (!env.ADMIN_SECRET || !equalBytes(await sha256(given), await sha256(env.ADMIN_SECRET))) {
    if (ip) await rateHit(env, "adm:" + ip, 900, nowMs);
    return json({ error: "forbidden" }, 403);
  }
  return null;
}

const ADMIN_PAGE = `<!doctype html>
<html lang="fa" dir="rtl">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="robots" content="noindex">
<title>V2GET Admin</title>
<style>
:root{--bg1:#fff5f7;--bg2:#ffe3ea;--card:#fff;--ink:#2a1320;--muted:#7a5a68;--pink:#ff758f;--hot:#e20476;--soft:#fff0f3;--line:#f5c9d3;--ok:#10b981;--warn:#f59e0b;--bad:#ef4444;--shadow:#e2047614}
@media(prefers-color-scheme:dark){:root{--bg1:#1a0f15;--bg2:#241019;--card:#2a1822;--ink:#fbeef2;--muted:#c9a3b1;--soft:#35202b;--line:#4a2d3a;--shadow:#00000040}}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;font-family:system-ui,Tahoma,sans-serif;background:linear-gradient(var(--bg1),var(--bg2)) fixed;color:var(--ink);min-height:100vh;padding-bottom:84px}
.wrap{max-width:760px;margin:0 auto;padding:14px}
.top{display:flex;align-items:center;gap:10px;margin:4px 0 12px}
.logo{width:38px;height:38px;border-radius:12px;background:linear-gradient(135deg,var(--pink),var(--hot));display:grid;place-items:center;color:#fff;font-weight:900}
.top h1{font-size:18px;margin:0;flex:1}
.card{background:var(--card);border:1px solid var(--line);border-radius:18px;padding:14px;margin-bottom:12px;box-shadow:0 6px 20px var(--shadow)}
input,textarea,select{width:100%;padding:11px;border:1px solid var(--line);border-radius:12px;font:inherit;background:var(--soft);color:var(--ink);margin:4px 0}
label{font-size:12px;color:var(--muted);display:block;margin-top:6px}
button{border:0;border-radius:999px;padding:10px 16px;font:inherit;font-weight:700;color:#fff;background:linear-gradient(90deg,var(--pink),var(--hot));cursor:pointer}
button.alt{background:var(--card);color:var(--hot);border:1px solid var(--line)}
button.bad{background:var(--bad)}
button.sm{padding:7px 12px;font-size:13px}
button:disabled{opacity:.5}
.stats{display:grid;grid-template-columns:repeat(4,1fr);gap:8px;margin-bottom:12px}
.stat{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:10px 6px;text-align:center}
.stat b{display:block;font-size:18px}
.stat span{font-size:11px;color:var(--muted)}
.chips{display:flex;gap:6px;overflow-x:auto;padding:2px 0 8px}
.chip{white-space:nowrap;padding:6px 12px;border-radius:999px;border:1px solid var(--line);background:var(--card);color:var(--muted);font-size:13px;font-weight:700;cursor:pointer}
.chip.on{background:linear-gradient(90deg,var(--pink),var(--hot));color:#fff;border-color:transparent}
.user{cursor:pointer}
.urow{display:flex;align-items:center;gap:8px}
.urow .name{font-weight:800;flex:1;word-break:break-all}
.tag{display:inline-block;padding:2px 9px;border-radius:999px;font-size:11px;font-weight:700;background:var(--soft);color:var(--hot)}
.tag.ok{background:#d9f7ec;color:#0b7a56}.tag.warn{background:#fff1d6;color:#a15c00}.tag.bad{background:#fde0e0;color:#b3261e}
.bar{height:9px;border-radius:5px;background:var(--soft);overflow:hidden;margin:9px 0 5px}
.bar i{display:block;height:100%;border-radius:5px;background:var(--pink)}
.meta{display:flex;justify-content:space-between;font-size:12px;color:var(--muted);gap:8px;flex-wrap:wrap}
.row2{display:grid;grid-template-columns:1fr 1fr;gap:8px}
.btns{display:flex;gap:6px;flex-wrap:wrap;margin:6px 0}
.muted{color:var(--muted);font-size:12px}
.tabbar{position:fixed;bottom:0;left:0;right:0;display:flex;background:var(--card);border-top:1px solid var(--line);padding:6px 6px calc(6px + env(safe-area-inset-bottom));z-index:5}
.tabbar button{flex:1;background:none;color:var(--muted);border-radius:12px;font-size:12px;padding:8px 2px}
.tabbar button.on{color:var(--hot);background:var(--soft)}
.fab{position:fixed;left:16px;bottom:84px;width:54px;height:54px;border-radius:50%;font-size:28px;padding:0;z-index:6;box-shadow:0 8px 22px #e2047655}
.bg{position:fixed;inset:0;background:#0007;z-index:20;display:flex;align-items:flex-end;justify-content:center}
.sheet{background:var(--card);width:100%;max-width:560px;max-height:88vh;overflow-y:auto;border-radius:22px 22px 0 0;padding:16px 16px calc(18px + env(safe-area-inset-bottom));animation:up .2s ease-out}
@keyframes up{from{transform:translateY(40px);opacity:0}to{transform:none;opacity:1}}
.sheet h3{margin:0 0 8px;font-size:16px}
.sec{border-top:1px solid var(--line);margin-top:12px;padding-top:8px}
.empty{text-align:center;color:var(--muted);padding:28px 0}
#msg{position:fixed;bottom:90px;left:14px;right:14px;background:var(--ink);color:var(--bg1);padding:11px 14px;border-radius:14px;display:none;z-index:50;text-align:center}
[hidden]{display:none!important}
</style>
</head>
<body>
<div class="wrap">
<div class="top"><div class="logo">V</div><h1>V2GET - پنل مدیریت</h1><button class="alt sm" id="out" hidden>خروج</button></div>

<div id="login" class="card">
<label>رمز ادمین (ADMIN_SECRET)</label>
<input id="secret" type="password" autocomplete="off">
<button id="go" style="width:100%;margin-top:8px">ورود</button>
</div>

<div id="app" hidden>
<div class="stats" id="stats"></div>

<div id="p-users">
<input id="search" placeholder="جستجوی کاربر...">
<div class="chips" id="chips"></div>
<div id="list"></div>
</div>

<div id="p-release" hidden>
<div class="card" id="r-cur"></div>
<div class="card">
<h3 style="margin:0 0 4px">انتشار نسخه جدید</h3>
<label>شماره نسخه (مثل 2.4.1)</label><input id="r-ver" dir="ltr">
<label>لینک دانلود APK (https)</label><input id="r-url" dir="ltr" placeholder="https://github.com/.../releases/download/.../app.apk">
<label>توضیح تغییرات (اختیاری)</label><textarea id="r-notes" rows="3" maxlength="500"></textarea>
<label style="display:flex;gap:8px;align-items:center;color:var(--ink)"><input id="r-force" type="checkbox" style="width:auto;margin:0"> اجباری (نسخه‌های قدیمی‌تر قفل می‌شوند)</label>
<div class="btns"><button id="r-save">ثبت نسخه</button><button class="alt" id="r-test">تست لینک</button></div>
</div>
</div>

<div id="p-ann" hidden>
<div class="card">
<div class="muted" id="a-now"></div>
<label>متن اعلان (حداکثر ۳۰۰ حرف)</label><textarea id="a-text" rows="3" maxlength="300"></textarea>
<label>لینک (اختیاری)</label><input id="a-url" dir="ltr">
<div class="btns"><button id="a-save">نمایش برای همه</button><button class="alt" id="a-clear">برداشتن اعلان</button></div>
</div>
</div>

<div id="p-set" hidden>
<div class="card">
<label>حداکثر دستگاه هر حساب (۰ = نامحدود)</label><input id="s-dev" type="number" min="0">
<label>(دیگر استفاده نمی‌شود: مهمان حجم محدود ندارد، فقط زمان اتصال دارد)</label><input id="s-guest" type="number" min="0" step="0.5" dir="ltr">
<label>تبلیغ مهمان: کد HTML شبکه‌ی تبلیغاتی (خالی = غیرفعال)</label><textarea id="s-adhtml" rows="5" dir="ltr"></textarea>
<label>مدت تماشای تبلیغ (ثانیه، ۵ تا ۶۰)</label><input id="s-adsec" type="number" min="5" max="60" dir="ltr">
<label>تعداد تبلیغ برای هر اتصال مهمان (۱ تا ۵)</label><input id="s-adcount" type="number" min="1" max="5" dir="ltr">
<label>حداکثر مدت هر اتصال مهمان (دقیقه، ۵ تا ۶۰۰)</label><input id="s-sessmin" type="number" min="5" max="600" dir="ltr">
<div class="btns"><button id="s-save">ذخیره</button></div>
<div class="muted">با ورود دستگاه جدید، قدیمی‌ترین نشست‌ها خارج می‌شوند. برای هر کاربر می‌توانید مقدار جدا هم بدهید (داخل برگه کاربر).</div>
</div>
</div>
</div>
</div>

<button class="fab" id="fab" hidden>+</button>
<div class="tabbar" id="tabbar" hidden></div>
<div id="msg"></div>

<script>
var $ = function (id) { return document.getElementById(id); };
var GIB = 1073741824;
var secret = "";
try { secret = sessionStorage.getItem("s") || ""; } catch (e) {}
var S = { users: [], devs: {}, release: null, ann: null, maxDevices: 0, guests: [], guestCount: 0, guestQuotaGB: 1, filter: "all", q: "", tab: "users" };
var NL = String.fromCharCode(10);

function h(tag, props, kids) {
  var e = document.createElement(tag);
  for (var k in (props || {})) {
    var v = props[k];
    if (k === "class") e.className = v;
    else if (k === "text") e.textContent = v;
    else if (k.slice(0, 2) === "on") e[k] = v;
    else e.setAttribute(k, v);
  }
  (kids || []).forEach(function (c) { if (c != null) e.appendChild(typeof c === "string" ? document.createTextNode(c) : c); });
  return e;
}
function say(t) { var m = $("msg"); m.textContent = t; m.style.display = "block"; setTimeout(function () { m.style.display = "none"; }, 3200); }
function api(path, body) {
  return fetch(path, {
    method: body ? "POST" : "GET",
    headers: { "X-Admin-Secret": secret, "Content-Type": "application/json" },
    body: body ? JSON.stringify(body) : undefined
  }).then(function (r) {
    return r.json().catch(function () { return {}; }).then(function (t) {
      if (r.status === 403) { logout(); throw new Error("رمز اشتباه است"); }
      if (!r.ok) throw new Error(t.error || ("خطا " + r.status));
      return t;
    });
  });
}
function fail(e) { say(e.message || "خطا"); }
function logout() { secret = ""; try { sessionStorage.removeItem("s"); } catch (e) {} $("app").hidden = true; $("tabbar").hidden = true; $("fab").hidden = true; $("out").hidden = true; $("login").hidden = false; }
function copy(text) {
  if (navigator.clipboard) navigator.clipboard.writeText(text).then(function () { say("کپی شد"); }, function () { say("کپی نشد"); });
  else say("کپی پشتیبانی نمی‌شود");
}
function fmt(bytes) { return bytes >= GIB ? (bytes / GIB).toFixed(2) + " GB" : (bytes / 1048576).toFixed(0) + " MB"; }
function today() { return new Date().toISOString().slice(0, 10); }
function daysLeft(u) {
  if (!u.expiresAt) return null;
  var ms = Date.parse(u.expiresAt.length === 10 ? u.expiresAt + "T23:59:59Z" : u.expiresAt);
  return isNaN(ms) ? null : Math.ceil((ms - Date.now()) / 86400000);
}
function addDays(u, n) {
  var d = daysLeft(u);
  var base = d !== null && d > 0 ? new Date(Date.parse(u.expiresAt.slice(0, 10) + "T00:00:00Z")) : new Date(today() + "T00:00:00Z");
  return new Date(base.getTime() + n * 86400000).toISOString().slice(0, 10);
}
function ago(ms) {
  var s = Math.floor((Date.now() - ms) / 1000);
  if (s < 60) return "لحظاتی پیش";
  if (s < 3600) return Math.floor(s / 60) + " دقیقه پیش";
  if (s < 86400) return Math.floor(s / 3600) + " ساعت پیش";
  return Math.floor(s / 86400) + " روز پیش";
}
function devRow(d, showLive) {
  var tags = [];
  if (showLive) tags.push(h("span", { class: "tag " + (d.live ? "ok" : ""), text: d.live ? "وارد" : "خارج‌شده" }));
  return h("div", { class: "card", style: "margin:6px 0;padding:10px" }, [
    h("div", { class: "urow" }, [h("b", { text: d.ip || "؟", dir: "ltr", style: "flex:1;cursor:pointer", onclick: function () { copy(d.ip); } })].concat(tags)),
    h("div", { class: "meta" }, [h("span", { text: d.model || "مدل نامشخص", dir: "ltr" }), h("span", { text: "نسخه " + (d.version || "؟") }), h("span", { text: ago(showLive ? d.lastSeen : d.firstSeen) })])
  ]);
}
function loadGuests() {
  return api("/api/v1/admin/devices?kind=guest").then(function (d) {
    S.guests = d.devices || []; S.guestCount = Math.max(S.guestCount, S.guests.length);
    renderUsers();
  }).catch(fail);
}
function renderGuests(box) {
  var q = S.q, list = S.guests.filter(function (x) { return !q || (x.ip || "").toLowerCase().indexOf(q) >= 0 || (x.model || "").toLowerCase().indexOf(q) >= 0; });
  var day = Date.now() - 86400000, fresh = S.guests.filter(function (x) { return x.firstSeen > day; }).length;
  var ips = {}; S.guests.forEach(function (x) { ips[x.ip] = 1; });
  box.appendChild(h("div", { class: "card muted", text: S.guests.length + " دستگاه مهمان | " + fresh + " جدید در ۲۴ ساعت | " + Object.keys(ips).length + " IP متفاوت (هر مهمان فقط یک بار ثبت می‌شود)" }));
  if (!list.length) { box.appendChild(h("div", { class: "empty", text: "مهمانی پیدا نشد" })); return; }
  list.forEach(function (x) { box.appendChild(devRow(x, false)); });
}
function genCode() {
  var chars = "abcdefghjkmnpqrstuvwxyz23456789";
  var a = new Uint32Array(16); crypto.getRandomValues(a);
  var s = ""; for (var i = 0; i < a.length; i++) s += chars[a[i] % chars.length];
  return s;
}
function genPass() {
  var chars = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  var a = new Uint32Array(10); crypto.getRandomValues(a);
  var s = ""; for (var i = 0; i < a.length; i++) s += chars[a[i] % chars.length];
  return s;
}

function stateOf(u) {
  var d = daysLeft(u);
  if (u.disabled) return ["مسدود", "bad", "disabled"];
  if (u.status === "expired") return ["منقضی", "bad", "expired"];
  if (u.status === "exhausted") return ["حجم تمام", "warn", "exhausted"];
  if (d !== null && d <= 3) return ["رو به پایان", "warn", "soon"];
  return ["فعال", "ok", "active"];
}
function matches(u) {
  var st = stateOf(u)[2];
  if (S.filter === "active" && st !== "active" && st !== "soon") return false;
  if (S.filter !== "all" && S.filter !== "active" && S.filter !== st) return false;
  return !S.q || u.username.toLowerCase().indexOf(S.q) >= 0 || (u.displayName || "").toLowerCase().indexOf(S.q) >= 0;
}

function renderStats() {
  var total = S.users.length, active = 0, ended = 0, used = 0;
  S.users.forEach(function (u) { var st = stateOf(u)[2]; if (st === "active" || st === "soon") active++; else ended++; used += u.usedBytes || 0; });
  var box = $("stats"); box.textContent = "";
  [[total, "کاربران"], [active, "فعال"], [ended, "غیرفعال"], [fmt(used), "مصرف کل"]].forEach(function (x) {
    box.appendChild(h("div", { class: "stat" }, [h("b", { text: String(x[0]) }), h("span", { text: x[1] })]));
  });
}
function renderChips() {
  var defs = [["all", "همه"], ["active", "فعال"], ["soon", "رو به پایان"], ["expired", "منقضی"], ["exhausted", "حجم تمام"], ["disabled", "مسدود"]];
  var box = $("chips"); box.textContent = "";
  defs.forEach(function (d) {
    var n = S.users.filter(function (u) { var save = S.filter, q = S.q; S.filter = d[0]; S.q = ""; var r = matches(u); S.filter = save; S.q = q; return r; }).length;
    box.appendChild(h("div", { class: "chip" + (S.filter === d[0] ? " on" : ""), text: d[1] + " " + n, onclick: function () { S.filter = d[0]; renderUsers(); } }));
  });
  box.appendChild(h("div", { class: "chip" + (S.filter === "guest" ? " on" : ""), text: "🕶 مهمان " + S.guestCount, onclick: function () { S.filter = "guest"; renderUsers(); loadGuests(); } }));
}
function renderUsers() {
  renderChips();
  var box = $("list"); box.textContent = "";
  if (S.filter === "guest") { renderGuests(box); return; }
  var list = S.users.filter(matches);
  if (!list.length) { box.appendChild(h("div", { class: "empty", text: "کاربری پیدا نشد" })); return; }
  list.forEach(function (u) {
    var st = stateOf(u), d = daysLeft(u);
    var frac = u.quotaBytes > 0 ? Math.min(1, u.usedBytes / u.quotaBytes) : 0;
    var color = frac >= 0.95 ? "var(--bad)" : frac >= 0.75 ? "var(--warn)" : "var(--pink)";
    var exp = d === null ? "بدون انقضا" : d < 0 ? "منقضی شد" : d + " روز مانده";
    var kids = [h("div", { class: "urow" }, [h("div", { class: "name", text: u.username }), h("span", { class: "tag " + st[1], text: st[0] })])];
    if (u.quotaBytes > 0) kids.push(h("div", { class: "bar" }, [h("i", { style: "width:" + Math.round(frac * 100) + "%;background:" + color })]));
    else kids.push(h("div", { style: "height:8px" }));
    kids.push(h("div", { class: "meta" }, [
      h("span", { text: fmt(u.usedBytes) + (u.quotaBytes > 0 ? " / " + fmt(u.quotaBytes) : " / نامحدود") }),
      h("span", { text: exp }),
      h("span", { text: u.devices + " دستگاه" })
    ]));
    if (u.lastIp || u.lastModel) kids.push(h("div", { class: "meta", style: "margin-top:4px" }, [
      h("span", { text: u.lastModel || "مدل نامشخص", dir: "ltr" }),
      h("span", { text: u.lastIp || "", dir: "ltr" })
    ]));
    box.appendChild(h("div", { class: "card user", onclick: function () { openUser(u.username); } }, kids));
  });
}

function load() {
  return api("/api/v1/admin/users").then(function (d) {
    S.users = d.users || []; S.devs = d.userDevices || {}; S.release = d.release; S.ann = d.announcement; S.maxDevices = d.maxDevices || 0; S.guestCount = d.guestCount || 0; S.guestQuotaGB = d.guestQuotaGB === undefined ? 1 : d.guestQuotaGB;
    renderStats(); renderUsers(); renderRelease(); renderAnn();
    $("s-dev").value = S.maxDevices; $("s-guest").value = S.guestQuotaGB;
    var ad = d.guestAd || {}; $("s-adhtml").value = ad.html || ""; $("s-adsec").value = ad.seconds || 15; $("s-adcount").value = ad.count || 2; $("s-sessmin").value = ad.minutes || 120;
  });
}
function patch(u, p, ok) {
  var body = { username: u.username };
  for (var k in p) body[k] = p[k];
  return api("/api/v1/admin/user", body).then(function () { say(ok || "انجام شد"); return load(); }).then(function () { if (document.querySelector(".bg")) openUser(u.username); }).catch(fail);
}

function closeSheet() { var b = document.querySelector(".bg"); if (b) b.remove(); }
function sheet(kids) {
  closeSheet();
  var bg = h("div", { class: "bg", onclick: function (e) { if (e.target === bg) closeSheet(); } }, [h("div", { class: "sheet" }, kids)]);
  document.body.appendChild(bg);
}
function chipBtn(text, fn, cls) { return h("button", { class: "sm " + (cls || "alt"), text: text, onclick: fn }); }

function openUser(username) {
  var u = S.users.filter(function (x) { return x.username === username; })[0];
  if (!u) { closeSheet(); return; }
  var st = stateOf(u), d = daysLeft(u);
  var quotaIn = h("input", { type: "number", min: "0", step: "1", value: u.quotaBytes > 0 ? String(Math.round(u.quotaBytes / GIB * 100) / 100) : "0", dir: "ltr" });
  var passIn = h("input", { placeholder: "رمز جدید (حداقل ۸ حرف)", dir: "ltr" });
  var devIn = h("input", { type: "number", min: "0", placeholder: S.devs[u.username] !== undefined ? String(S.devs[u.username]) : "پیش‌فرض (" + S.maxDevices + ")", dir: "ltr" });
  var expIn = h("input", { type: "date", value: u.expiresAt ? u.expiresAt.slice(0, 10) : "", dir: "ltr" });
  sheet([
    h("div", { class: "urow" }, [h("h3", { text: u.username, style: "flex:1;word-break:break-all" }), h("span", { class: "tag " + st[1], text: st[0] })]),
    h("div", { class: "meta" }, [h("span", { text: "مصرف: " + fmt(u.usedBytes) + (u.quotaBytes > 0 ? " از " + fmt(u.quotaBytes) : " (نامحدود)") }), h("span", { text: d === null ? "بدون انقضا" : d < 0 ? "منقضی شد" : d + " روز مانده" })]),

    h("div", { class: "sec" }, [h("label", { text: "تمدید" }), h("div", { class: "btns" }, [
      chipBtn("+7 روز", function () { patch(u, { expiresAt: addDays(u, 7) }); }),
      chipBtn("+30 روز", function () { patch(u, { expiresAt: addDays(u, 30) }); }),
      chipBtn("+90 روز", function () { patch(u, { expiresAt: addDays(u, 90) }); })
    ]), h("div", { class: "row2" }, [expIn, chipBtn("ثبت تاریخ", function () { patch(u, { expiresAt: expIn.value }); }, "")])]),

    h("div", { class: "sec" }, [h("label", { text: "حجم (گیگابایت، ۰ = نامحدود)" }), h("div", { class: "btns" }, [
      chipBtn("+10", function () { patch(u, { quotaGB: Math.round(u.quotaBytes / GIB) + 10 }); }),
      chipBtn("+50", function () { patch(u, { quotaGB: Math.round(u.quotaBytes / GIB) + 50 }); }),
      chipBtn("ریست مصرف", function () { patch(u, { resetUsage: true }, "مصرف صفر شد"); })
    ]), h("div", { class: "row2" }, [quotaIn, chipBtn("ثبت حجم", function () { patch(u, { quotaGB: Number(quotaIn.value) || 0 }); }, "")])]),

    h("div", { class: "sec" }, [h("label", { text: "حداکثر دستگاه این کاربر (خالی = پیش‌فرض)" }), h("div", { class: "row2" }, [devIn, chipBtn("ثبت", function () {
      patch(u, { maxDevices: devIn.value === "" ? null : Number(devIn.value) });
    }, "")])]),

    h("div", { class: "sec" }, [h("label", { text: "کد فعال‌سازی" }), h("div", { class: "btns" }, [chipBtn("کپی کد فعال‌سازی", function () { copy(u.username); })])]),

    h("div", { class: "sec", id: "u-devs" }, [h("label", { text: "دستگاه‌ها و IP" }), h("div", { class: "muted", text: "در حال بارگذاری..." })]),

    h("div", { class: "sec" }, [h("div", { class: "btns" }, [
      chipBtn(u.disabled ? "باز کردن حساب" : "مسدود کردن", function () { patch(u, { disabled: !u.disabled }); }),
      chipBtn("حذف حساب", function () {
        if (!confirm("حساب " + u.username + " برای همیشه حذف شود؟")) return;
        api("/api/v1/admin/user/delete", { username: u.username }).then(function () { say("حذف شد"); closeSheet(); return load(); }).catch(fail);
      }, "bad"),
      chipBtn("بستن", closeSheet)
    ])])
  ]);
  loadUserDevices(u.username);
}

function loadUserDevices(username) {
  api("/api/v1/admin/devices?username=" + encodeURIComponent(username)).then(function (d) {
    var box = $("u-devs"); if (!box) return;
    box.textContent = "";
    box.appendChild(h("label", { text: "دستگاه‌ها و IP (" + (d.devices || []).filter(function (x) { return x.live; }).length + " وارد)" }));
    if (!(d.devices || []).length) box.appendChild(h("div", { class: "muted", text: "هنوز IP ثبت نشده (از ورود بعدی کاربر ثبت می‌شود)" }));
    (d.devices || []).forEach(function (x) { box.appendChild(devRow(x, true)); });
  }).catch(function () {});
}

function openNew() {
  var f = {
    user: h("input", { dir: "ltr", autocapitalize: "off", value: genCode() }),
    quota: h("input", { type: "number", value: "50", dir: "ltr" }), days: h("input", { type: "number", value: "30", dir: "ltr" }),
    name: h("input"), plan: h("input")
  };
  sheet([
    h("h3", { text: "کاربر جدید" }),
    h("label", { text: "کد فعال‌سازی (۸ تا ۳۲ حرف کوچک انگلیسی، عدد، نقطه یا خط)" }), h("div", { class: "row2" }, [f.user, chipBtn("کد تصادفی", function () { f.user.value = genCode(); })]),
    h("div", { class: "row2" }, [h("div", {}, [h("label", { text: "حجم (GB، ۰ = نامحدود)" }), f.quota]), h("div", {}, [h("label", { text: "مدت (روز)" }), f.days])]),
    h("div", { class: "row2" }, [h("div", {}, [h("label", { text: "نام نمایشی" }), f.name]), h("div", {}, [h("label", { text: "نوع اشتراک" }), f.plan])]),
    h("div", { class: "btns" }, [h("button", { text: "ساخت کاربر", onclick: function () {
      var code = f.user.value.trim().toLowerCase();
      var body = { username: code, password: code, quotaGB: Number(f.quota.value) || 0, days: Number(f.days.value) || 0, displayName: f.name.value.trim(), plan: f.plan.value.trim() };
      if (!/^[a-z0-9._-]{8,32}$/.test(code)) { say("کد باید ۸ تا ۳۲ حرف کوچک انگلیسی، عدد، نقطه یا خط باشد"); return; }
      api("/api/v1/admin/user", body).then(function () { return load(); }).then(function () {
        var text = "کد فعال‌سازی: " + code;
        sheet([h("h3", { text: "کاربر ساخته شد ✓" }), h("div", { class: "card", style: "white-space:pre-wrap;direction:rtl;user-select:all", text: text }),
          h("div", { class: "btns" }, [h("button", { text: "کپی اطلاعات", onclick: function () { copy(text); } }), chipBtn("بستن", closeSheet)])]);
      }).catch(fail);
    } }), chipBtn("انصراف", closeSheet)])
  ]);
}

function renderRelease() {
  var r = S.release, box = $("r-cur"); box.textContent = "";
  if (!r) { box.appendChild(h("div", { class: "muted", text: "هنوز نسخه‌ای ثبت نشده." })); return; }
  box.appendChild(h("div", { class: "urow" }, [h("b", { text: "نسخه فعلی: " + r.version, style: "flex:1" }), h("span", { class: "tag " + (r.force ? "bad" : "ok"), text: r.force ? "اجباری" : "اختیاری" })]));
  box.appendChild(h("div", { class: "muted", dir: "ltr", style: "word-break:break-all;margin-top:6px", text: r.url }));
  if (r.notes) box.appendChild(h("div", { class: "muted", text: r.notes }));
  if (r.updatedAt) box.appendChild(h("div", { class: "muted", text: "آخرین ثبت: " + new Date(r.updatedAt * 1000).toLocaleString("fa-IR") }));
  box.appendChild(h("div", { class: "btns" }, [chipBtn(r.force ? "اختیاری کن" : "اجباری کن", function () {
    api("/api/v1/admin/release", { version: r.version, url: r.url, notes: r.notes || "", force: !r.force }).then(function () { say("انجام شد"); return load(); }).catch(fail);
  }), chipBtn("کپی لینک", function () { copy(r.url); })]));
  if (!$("r-ver").value) { $("r-ver").value = r.version; $("r-url").value = r.url; $("r-notes").value = r.notes || ""; $("r-force").checked = r.force !== false; }
}
function renderAnn() { $("a-now").textContent = S.ann ? "اعلان فعال: " + S.ann.text : "اعلان فعالی وجود ندارد."; }

function show(tab) {
  S.tab = tab;
  ["users", "release", "ann", "set"].forEach(function (t) { $("p-" + t).hidden = t !== tab; });
  $("fab").hidden = tab !== "users";
  var bs = $("tabbar").children; for (var i = 0; i < bs.length; i++) bs[i].className = bs[i].getAttribute("data-t") === tab ? "on" : "";
}
function buildTabs() {
  var box = $("tabbar"); box.textContent = "";
  [["users", "👥 کاربران"], ["release", "📦 نسخه"], ["ann", "📣 اعلان"], ["set", "⚙️ تنظیمات"]].forEach(function (t) {
    box.appendChild(h("button", { "data-t": t[0], text: t[1], onclick: function () { show(t[0]); } }));
  });
}
function enter() {
  secret = $("secret").value.trim();
  if (!secret) return;
  load().then(function () {
    try { sessionStorage.setItem("s", secret); } catch (e) {}
    $("login").hidden = true; $("app").hidden = false; $("tabbar").hidden = false; $("out").hidden = false; buildTabs(); show("users");
  }).catch(fail);
}

$("go").onclick = enter;
$("out").onclick = logout;
$("secret").onkeydown = function (e) { if (e.key === "Enter") enter(); };
$("search").oninput = function () { S.q = $("search").value.trim().toLowerCase(); renderUsers(); };
$("fab").onclick = openNew;
$("r-save").onclick = function () {
  api("/api/v1/admin/release", { version: $("r-ver").value.trim(), url: $("r-url").value.trim(), notes: $("r-notes").value.trim(), force: $("r-force").checked })
    .then(function () { say("نسخه ثبت شد"); return load(); }).catch(fail);
};
$("r-test").onclick = function () { var u = $("r-url").value.trim(); if (u.indexOf("https://") !== 0) { say("لینک باید https باشد"); return; } window.open(u, "_blank"); };
$("a-save").onclick = function () {
  api("/api/v1/admin/announcement", { text: $("a-text").value, url: $("a-url").value.trim() }).then(function () { say("اعلان فعال شد"); return load(); }).catch(fail);
};
$("a-clear").onclick = function () { api("/api/v1/admin/announcement", { clear: true }).then(function () { say("اعلان برداشته شد"); return load(); }).catch(fail); };
$("s-save").onclick = function () { api("/api/v1/admin/settings", { maxDevices: Number($("s-dev").value) || 0, guestQuotaGB: Number($("s-guest").value) || 0, guestAdHtml: $("s-adhtml").value, guestAdSeconds: Number($("s-adsec").value) || 15, guestAdCount: Number($("s-adcount").value) || 2, guestSessionMinutes: Number($("s-sessmin").value) || 120 }).then(function () { say("ذخیره شد"); return load(); }).catch(fail); };
if (secret) { $("secret").value = secret; enter(); }
</script>
</body>
</html>
`;

async function getSetting(env, key) {
  const row = await env.DB.prepare("SELECT value FROM app_settings WHERE key = ?").bind(key).first();
  return row ? row.value : null;
}

async function putSetting(env, key, value) {
  await env.DB.prepare(
    "INSERT INTO app_settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
  )
    .bind(key, String(value))
    .run();
}

/** How many devices an account may be signed in on at once: its own limit, else the general one; 0 means no limit. */
async function deviceLimit(env, username) {
  const rows = await env.DB.prepare("SELECT key, value FROM app_settings WHERE key IN ('max_devices', ?)")
    .bind("devices:" + username)
    .all();
  let general = 0;
  let own = null;
  for (const row of rows.results || []) {
    if (row.key === "max_devices") general = Number(row.value) || 0;
    else own = Number(row.value);
  }
  return own !== null && Number.isFinite(own) ? own : general;
}

async function getAnnouncement(env) {
  const raw = await getSetting(env, "announcement");
  if (!raw) return null;
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

async function adminAnnouncement(request, env, nowMs) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const body = await readJson(request);
  if (body.clear) {
    await env.DB.prepare("DELETE FROM app_settings WHERE key = 'announcement'").run();
    return json({ ok: true });
  }
  const text = String(body.text || "").trim().slice(0, 300);
  if (!text) return json({ error: "invalid_text" }, 400);
  const url = String(body.url || "").trim();
  if (url && (!/^https:\/\/[^\s]+$/i.test(url) || url.length > 1000)) return json({ error: "invalid_url" }, 400);
  // The id is what the app remembers as dismissed, so a new announcement shows again.
  const item = { id: nowMs, text, url };
  await putSetting(env, "announcement", JSON.stringify(item));
  return json({ ok: true, announcement: item });
}

async function adminSettings(request, env) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const body = await readJson(request);
  if (body.maxDevices !== undefined) {
    const value = Math.max(0, Math.min(100, Math.round(Number(body.maxDevices) || 0)));
    await putSetting(env, "max_devices", value);
  }
  if (body.guestQuotaGB !== undefined) {
    const gb = Number(body.guestQuotaGB);
    if (!Number.isFinite(gb) || gb < 0 || gb > 10000) return json({ error: "invalid_quota" }, 400);
    await putSetting(env, "guest_quota_gb", Math.round(gb * 100) / 100);
  }
  if (body.guestAdHtml !== undefined) {
    const html = String(body.guestAdHtml);
    if (html.length > 8000) return json({ error: "ad_too_long" }, 400);
    await putSetting(env, "guest_ad_html", html);
  }
  if (body.guestAdSeconds !== undefined) {
    const n = Math.floor(Number(body.guestAdSeconds));
    if (!Number.isFinite(n) || n < 5 || n > 60) return json({ error: "invalid_ad_seconds" }, 400);
    await putSetting(env, "guest_ad_seconds", n);
  }
  if (body.guestAdCount !== undefined) {
    const n = Math.floor(Number(body.guestAdCount));
    if (!Number.isFinite(n) || n < 1 || n > 5) return json({ error: "invalid_ad_count" }, 400);
    await putSetting(env, "guest_ad_count", n);
  }
  if (body.guestSessionMinutes !== undefined) {
    const n = Math.floor(Number(body.guestSessionMinutes));
    if (!Number.isFinite(n) || n < 5 || n > 600) return json({ error: "invalid_session_minutes" }, 400);
    await putSetting(env, "guest_session_minutes", n);
  }
  if (body.guestAdResets !== undefined) {
    const n = Math.floor(Number(body.guestAdResets));
    if (!Number.isFinite(n) || n < 0 || n > 20) return json({ error: "invalid_ad_resets" }, 400);
    await putSetting(env, "guest_ad_resets", n);
  }
  return json({ ok: true });
}

async function adminUsers(request, env, nowMs) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const rows = await env.DB.prepare("SELECT * FROM users ORDER BY username LIMIT 1000").all();
  const devices = await env.DB.prepare(
    "SELECT username, COUNT(*) AS c FROM sessions WHERE created > ? GROUP BY username",
  )
    .bind(nowMs - SESSION_MAX_TTL * 1000)
    .all();
  const counts = new Map((devices.results || []).map((r) => [r.username, r.c]));
  // Per-account device limits set with maxDevices, shown by the admin page.
  const limits = await env.DB.prepare("SELECT key, value FROM app_settings WHERE key LIKE 'devices:%'").all();
  const userDevices = Object.fromEntries((limits.results || []).map((r) => [String(r.key).slice(8), Number(r.value)]));
  // The phone each account was last seen on: its IP and model.
  const seen = await env.DB.prepare(
    "SELECT username, ip, model, last_seen FROM device_log WHERE username != '' ORDER BY last_seen DESC LIMIT 3000",
  ).all();
  const lastDevice = new Map();
  for (const r of seen.results || []) if (!lastDevice.has(r.username)) lastDevice.set(r.username, r);
  const guestRow = await env.DB.prepare("SELECT COUNT(*) AS c FROM device_log WHERE username = ''").first();
  const users = (rows.results || []).map((row) => {
    const user = rowToUser(row);
    const dev = lastDevice.get(user.username);
    return {
      ...userView(user, nowMs),
      lastIp: dev ? dev.ip : "",
      lastModel: dev ? dev.model || "" : "",
      lastSeen: dev ? dev.last_seen : 0,
      username: user.username,
      displayName: user.displayName || "",
      disabled: Boolean(user.disabled),
      devices: counts.get(user.username) || 0,
    };
  });
  return json({
    users,
    maxDevices: Number(await getSetting(env, "max_devices")) || 0,
    guestQuotaGB: (await guestQuotaBytes(env)) / 1024 ** 3,
    guestAd: await guestAdConfig(env),
    guestCount: guestRow ? Number(guestRow.c) : 0,
    userDevices,
    release: await getRelease(env),
    announcement: await getAnnouncement(env),
  });
}

/** GET /api/v1/admin/devices?kind=guest or ?username=x: the IPs the app was seen from. */
async function adminDevices(request, env, url) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const username = normalizeUsername(url.searchParams.get("username") || "");
  const view = (r) => ({
    ip: r.ip, version: r.version, model: r.model || "", firstSeen: r.first_seen, lastSeen: r.last_seen, hits: r.hits, live: Boolean(r.live),
  });
  if (username) {
    const rows = await env.DB.prepare(
      "SELECT d.*, (SELECT 1 FROM sessions s WHERE substr(s.token_id, 1, 16) = substr(d.id, 3)) AS live " +
        "FROM device_log d WHERE d.username = ? ORDER BY d.last_seen DESC LIMIT 50",
    )
      .bind(username)
      .all();
    return json({ devices: (rows.results || []).map(view) });
  }
  const rows = await env.DB.prepare(
    "SELECT *, 0 AS live FROM device_log WHERE username = '' ORDER BY last_seen DESC LIMIT 300",
  ).all();
  return json({ devices: (rows.results || []).map(view) });
}

/** The daily limit of a guest, in bytes: the admin's setting (guest_quota_gb), else 1 GB; 0 means no limit. */
async function guestQuotaBytes(env) {
  const raw = await getSetting(env, "guest_quota_gb");
  const gb = raw === null || raw === "" ? 1 : Number(raw);
  return Number.isFinite(gb) && gb >= 0 ? Math.round(gb * 1024 ** 3) : 1024 ** 3;
}

/** The rewarded ad of a guest: the admin's ad-network HTML (served at /ad), how long to watch, resets per day. */
async function guestAdConfig(env) {
  const html = String((await getSetting(env, "guest_ad_html")) || "");
  const secs = Number(await getSetting(env, "guest_ad_seconds"));
  const rawResets = await getSetting(env, "guest_ad_resets");
  const resets = rawResets === null || rawResets === "" ? 3 : Math.max(0, Math.min(20, Math.floor(Number(rawResets)) || 0));
  const rawCount = await getSetting(env, "guest_ad_count");
  const count = rawCount === null || rawCount === "" ? 2 : Math.max(1, Math.min(5, Math.floor(Number(rawCount)) || 2));
  const rawMin = await getSetting(env, "guest_session_minutes");
  const minutes = rawMin === null || rawMin === "" ? 120 : Math.max(5, Math.min(600, Math.floor(Number(rawMin)) || 120));
  return { html, seconds: Number.isFinite(secs) && secs >= 5 ? Math.min(60, Math.floor(secs)) : 15, resets, count, minutes };
}

/** GET /ad: the page the app shows in its ad screen; it holds only the admin's ad code. */
async function adPage(env) {
  const { html } = await guestAdConfig(env);
  const page =
    '<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">' +
    "<style>html,body{margin:0;min-height:100%;background:#0b0f1a;color:#fff}body{display:flex;justify-content:center;align-items:center}</style>" +
    "</head><body>" + html + "</body></html>";
  return new Response(page, {
    headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store", "Referrer-Policy": "no-referrer" },
  });
}

/**
 * POST /api/v1/guest/ping: a guest app asks for the announcement, the guest limit and whether it must update. This
 * answer writes nothing. Only {register:true}, which the app sends once per install, writes the guest's IP and phone
 * model (one row, never rewritten), so guests cost no database writes and few requests.
 */
async function guestPing(request, env, nowMs) {
  const body = await readJson(request);
  const id = String(body.id || "");
  if (!/^[0-9a-f]{32}$/.test(id)) return json({ error: "invalid_id" }, 400);
  // A forced release stops an old app here too (426); else the announcement (or the notice of a new version) goes back.
  const outdated = await updateGate(request, env);
  if (outdated) return outdated;
  let registered = false;
  if (body.register === true) {
    const ip = clientIp(request);
    // Many phones share one carrier address, so the bound is generous; past it the app simply asks again later.
    if (!ip || (await rateHit(env, "greg:" + ip, 3600, nowMs)) <= 3000) {
      await recordDevice(env, "g:" + id, "", ip, request.headers.get("X-App-Version"), nowMs, body.model || request.headers.get("X-Device-Model"));
      registered = true;
    }
  }
  const ad = await guestAdConfig(env);
  return json({
    ok: true,
    registered,
    guestAd: { enabled: ad.html.trim() !== "", seconds: ad.seconds, ads: ad.count, minutes: ad.minutes },
    guestQuotaBytes: await guestQuotaBytes(env),
    announcement: await announcementFor(request, env),
  });
}

async function adminDeleteUser(request, env) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const username = normalizeUsername((await readJson(request)).username);
  if (!username) return json({ error: "invalid_username" }, 400);
  await env.DB.batch([
    env.DB.prepare("DELETE FROM users WHERE username = ?").bind(username),
    env.DB.prepare("DELETE FROM sessions WHERE username = ?").bind(username),
    env.DB.prepare("DELETE FROM login_fails WHERE username = ?").bind(username),
    env.DB.prepare("DELETE FROM server_votes WHERE username = ?").bind(username),
    env.DB.prepare("DELETE FROM app_settings WHERE key = ?").bind("devices:" + username),
  ]);
  return json({ ok: true });
}

// ---------------------------------------------------------------------------------------------------------------
// Which servers work for the people who use them. The app tells whether a connection to a server came up; the last
// word of each account counts, one per account and server, so one person cannot outvote everyone. The builder of
// conf2.json asks for the servers most accounts could not use and leaves them out.
// ---------------------------------------------------------------------------------------------------------------

async function serverReport(request, env, user, nowMs) {
  const body = await readJson(request);
  const key = String(body.key || "");
  if (!/^[0-9a-f]{12}$/.test(key)) return json({ error: "invalid_key" }, 400);
  const statements = [
    env.DB.prepare(
      "INSERT INTO server_votes (server_key, username, ok, at) VALUES (?, ?, ?, ?) " +
        "ON CONFLICT(server_key, username) DO UPDATE SET ok = excluded.ok, at = excluded.at",
    ).bind(key, user.username, body.ok ? 1 : 0, nowMs),
  ];
  // Old votes are swept now and then, not on every report.
  if (Math.random() < 0.02) {
    statements.push(env.DB.prepare("DELETE FROM server_votes WHERE at < ?").bind(nowMs - 7 * 24 * 3600 * 1000));
  }
  await env.DB.batch(statements);
  return json({ ok: true });
}

async function badServers(request, env, url, nowMs) {
  const denied = await requireAdmin(request, env);
  if (denied) return denied;
  const clamp = (value, low, high, fallback) => {
    if (value === null || value === "") return fallback;
    const number = Math.round(Number(value));
    return Number.isFinite(number) ? Math.max(low, Math.min(high, number)) : fallback;
  };
  const hours = clamp(url.searchParams.get("hours"), 1, 168, 48);
  const minUsers = clamp(url.searchParams.get("min_users"), 1, 100, 3);
  const rows = await env.DB.prepare(
    "SELECT server_key, SUM(CASE WHEN ok = 0 THEN 1 ELSE 0 END) AS fails, " +
      "SUM(CASE WHEN ok = 1 THEN 1 ELSE 0 END) AS oks FROM server_votes WHERE at > ? " +
      "GROUP BY server_key HAVING fails >= ? AND fails > oks * 2",
  )
    .bind(nowMs - hours * 3600 * 1000, minUsers)
    .all();
  return json({ bad: (rows.results || []).map((r) => r.server_key), hours, min_users: minUsers });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const nowMs = Date.now();
    const path = url.pathname;

    if (!env.DB) return json({ error: "d1_not_bound" }, 500);

    if ((path === "/" || path === "/api/health") && request.method === "GET") {
      return json({ status: "online", brand: "V2GET", server_time: Math.floor(nowMs / 1000) });
    }
    if (path === "/admin" && request.method === "GET") {
      return new Response(ADMIN_PAGE, {
        headers: {
          "Content-Type": "text/html; charset=utf-8",
          "Cache-Control": "no-store",
          "X-Frame-Options": "DENY",
          "Referrer-Policy": "no-referrer",
        },
      });
    }
    try {
      await ensureSchema(env);
    } catch (error) {
      return json({ error: "db_unavailable", detail: String((error && error.message) || error) }, 500);
    }
    if (path === "/ad" && request.method === "GET") return adPage(env);
    if (path === "/api/v1/auth/login" && request.method === "POST") return login(request, env, nowMs);
    if (path === "/api/v1/admin/user" && request.method === "POST") return adminUser(request, env, nowMs);
    if (path === "/api/v1/admin/release" && request.method === "POST") return adminRelease(request, env, nowMs);
    if (path === "/api/v1/admin/announcement" && request.method === "POST") return adminAnnouncement(request, env, nowMs);
    if (path === "/api/v1/admin/settings" && request.method === "POST") return adminSettings(request, env);
    if (path === "/api/v1/admin/users" && request.method === "GET") return adminUsers(request, env, nowMs);
    if (path === "/api/v1/admin/user/delete" && request.method === "POST") return adminDeleteUser(request, env);
    if (path === "/api/v1/admin/devices" && request.method === "GET") return adminDevices(request, env, url);
    if (path === "/api/v1/guest/ping" && request.method === "POST") return guestPing(request, env, nowMs);
    if (path === "/api/v1/servers/bad" && request.method === "GET") return badServers(request, env, url, nowMs);
    if (path === "/api/v1/app/latest" && request.method === "GET") {
      const release = await getRelease(env);
      return release ? json({ version: release.version, url: release.url }) : json({ error: "not_found" }, 404);
    }

    if (path === "/api/v1/user/account" || path === "/api/v1/usage" || path === "/api/v1/user/server-report") {
      const user = await sessionUser(request, env, nowMs);
      if (!user) {
        // A session that still stands for a user that no longer exists is a removed account, not an expired session.
        if (await sessionWithoutUser(request, env, nowMs)) return json({ error: "account_removed" }, 403);
        return json({ error: "unauthorized" }, 401);
      }
      // The IP the account's phone was last seen from (the admin page shows it).
      const deviceId = await deviceIdOf(request);
      if (deviceId) await recordDevice(env, deviceId, user.username, clientIp(request), request.headers.get("X-App-Version"), nowMs, request.headers.get("X-Device-Model"));
      // Anti-spam: reports are rare, so a flood of them from one account is cut off.
      if (path !== "/api/v1/user/account" && (await rateHit(env, "rep:" + user.username, 3600, nowMs)) > 400) return tooMany();
      if (path === "/api/v1/user/account" && request.method === "GET") {
        // The account check is what a connection asks first, so an old app cannot connect either.
        const outdated = await updateGate(request, env);
        if (outdated) return outdated;
        return json({
          server_time: Math.floor(nowMs / 1000),
          user: userView(user, nowMs),
          announcement: await announcementFor(request, env),
        });
      }
      if (path === "/api/v1/user/server-report" && request.method === "POST") return serverReport(request, env, user, nowMs);
      if (path === "/api/v1/usage" && request.method === "POST") return usage(request, env, user, nowMs);
    }
    return json({ error: "not_found" }, 404);
  },
};
