/**
 * reminders.js — items the assistant promised to bring up at a time.
 *
 * Times are stored with their zone (Africa/Cairo by default) and kept as an ISO
 * instant, so a server restart or a DST change never shifts them. The store is a
 * JSON file written atomically, next to the memory store.
 *
 * Honest limit: a reminder fires while the server is running. Reaching a closed app
 * needs a push service (Firebase) and his own Google project, which this does not do.
 */
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");

const TZ = "Africa/Cairo";

function storePath(dataDir) {
  return path.join(dataDir, "reminders.json");
}

function load(dataDir) {
  try {
    const parsed = JSON.parse(fs.readFileSync(storePath(dataDir), "utf8"));
    return Array.isArray(parsed.items) ? parsed.items : [];
  } catch (e) {
    return [];
  }
}

function save(dataDir, items) {
  const file = storePath(dataDir);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = file + ".tmp-" + process.pid;
  fs.writeFileSync(tmp, JSON.stringify({ version: 1, items }, null, 2), "utf8");
  fs.renameSync(tmp, file);
}

/** "2026-12-21 18:30" in Cairo -> an ISO instant. */
function toInstant(whenIso, tz = TZ) {
  if (!whenIso) throw new Error("محتاج وقت التذكير.");
  const s = String(whenIso).trim();
  if (/[zZ]|[+-]\d\d:?\d\d$/.test(s)) {
    const d = new Date(s);
    if (isNaN(d)) throw new Error("الوقت مش مفهوم: " + s);
    return d.toISOString();
  }
  // no zone given: read it as Cairo wall-clock time
  const m = s.match(/^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})/);
  if (!m) throw new Error("الوقت لازم يكون بالشكل 2026-12-21 18:30. جالي: " + s);
  const [, y, mo, d, h, mi] = m;
  const guess = Date.UTC(+y, +mo - 1, +d, +h, +mi);
  // Cairo is UTC+2 (UTC+3 in summer time); correct by the zone offset at that moment
  const asUtc = new Date(guess);
  const offsetMin = zoneOffsetMinutes(asUtc, tz);
  return new Date(guess - offsetMin * 60000).toISOString();
}

function zoneOffsetMinutes(date, tz) {
  const dtf = new Intl.DateTimeFormat("en-US", {
    timeZone: tz, hour12: false,
    year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit",
  });
  const parts = dtf.formatToParts(date).reduce((acc, p) => (acc[p.type] = p.value, acc), {});
  const asUtc = Date.UTC(+parts.year, +parts.month - 1, +parts.day,
                         +parts.hour % 24, +parts.minute, +parts.second);
  return (asUtc - date.getTime()) / 60000;
}

function add(dataDir, { title, when, chatId = "main", tz = TZ }) {
  const text = String(title || "").trim();
  if (!text) throw new Error("محتاج عنوان للتذكير.");
  const due = toInstant(when, tz);
  const item = {
    id: "rem-" + crypto.randomBytes(4).toString("hex"),
    title: text,
    due,
    tz,
    chatId: String(chatId || "main"),
    created: new Date().toISOString(),
    fired: null,
    cancelled: null,
  };
  const items = load(dataDir);
  items.push(item);
  save(dataDir, items);
  return item;
}

function cancel(dataDir, id) {
  const items = load(dataDir);
  const item = items.find((i) => i.id === id);
  if (!item) throw new Error("مفيش تذكير بالرقم ده: " + id);
  item.cancelled = new Date().toISOString();
  save(dataDir, items);
  return item;
}

function upcoming(dataDir, limit = 20) {
  const now = Date.now();
  return load(dataDir)
    .filter((i) => !i.cancelled && !i.fired && new Date(i.due).getTime() >= now)
    .sort((a, b) => new Date(a.due) - new Date(b.due))
    .slice(0, limit);
}

/** Reminders whose time has come, marked fired so they fire once. */
function takeDue(dataDir) {
  const now = Date.now();
  const items = load(dataDir);
  const due = items.filter((i) => !i.cancelled && !i.fired && new Date(i.due).getTime() <= now);
  if (due.length) {
    for (const item of due) item.fired = new Date().toISOString();
    save(dataDir, items);
  }
  return due;
}

function formatCairo(iso, tz = TZ) {
  try {
    return new Intl.DateTimeFormat("ar-EG", {
      timeZone: tz, dateStyle: "medium", timeStyle: "short",
    }).format(new Date(iso));
  } catch (e) {
    return iso;
  }
}

module.exports = { load, add, cancel, upcoming, takeDue, toInstant, formatCairo, TZ };
