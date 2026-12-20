/* =========================================================================
   calendar.js — جوجل كالندر عن طريق CalDAV (بنفس app password الإيميل)
   قراءة، بحث عن فاضي، إنشاء، تعديل، مسح.
   التعديل والمسح بيتنفذوا بعد موافقة المستخدم بس (من server.js).
   ========================================================================= */
"use strict";

const fs = require("fs");
const path = require("path");

/* جوجل عندها نهايتين: apidata.googleusercontent.com (بترفض Basic auth) و
   www.google.com/calendar/dav (بتقبل الـ app password). بنستخدم التانية. */
const BASE = "https://www.google.com/calendar/dav/";
const TZ = "Africa/Cairo";

/* ------------------------------ helpers ------------------------------ */
function auth(cfg) {
  return "Basic " + Buffer.from(cfg.user + ":" + cfg.pass, "utf8").toString("base64");
}

async function dav(cfg, url, method, body, extra) {
  const headers = Object.assign(
    { Authorization: auth(cfg), "Content-Type": 'application/xml; charset=utf-8', "User-Agent": "PeacockMythos/0.3" },
    extra || {}
  );
  let r;
  try {
    r = await fetch(url, { method, headers, body });
  } catch (e) {
    throw new Error("مش قادر أوصل لجوجل كالندر — اتأكد من النت.");
  }
  const text = await r.text();
  if (r.status === 401 || r.status === 403) {
    throw new Error("جوجل رفض الـ app password للكالندر (كود " + r.status + "). اتأكد إن الـ app password شغال وإن الكالندر مسموح.");
  }
  return { status: r.status, ok: r.ok, text, headers: r.headers };
}

function unescapeXml(s) {
  return String(s)
    .replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'").replace(/&#(\d+);/g, (m, d) => String.fromCharCode(Number(d)))
    .replace(/&amp;/g, "&");
}
function xmlEsc(s) {
  return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
}
function hrefs(xml) {
  return [...xml.matchAll(/<[^>]*href[^>]*>([\s\S]*?)<\/[^>]*href>/gi)].map((m) => unescapeXml(m[1]).trim());
}

/* ------------------------------ discovery ------------------------------ */
let cache = null;

async function discover(cfg) {
  if (cache && cache.user === cfg.user && Date.now() - cache.at < 10 * 60 * 1000) return cache;

  const home = BASE + encodeURIComponent(cfg.user) + "/user";
  const p = await dav(cfg, home, "PROPFIND",
    '<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:displayname/></d:prop></d:propfind>',
    { Depth: "1" });
  if (p.status === 404) throw new Error("جوجل مش لاقي كالندرز للحساب ده.");
  if (!p.ok && p.status !== 207) throw new Error("جوجل رد بكود " + p.status + " على قائمة الكالندرز.");

  const calendars = [];
  for (const block of p.text.split(/<[^>]*response[\s>]/i).slice(1)) {
    if (!/calendar/i.test(block)) continue;
    let href = hrefs(block)[0] || "";
    if (!href) continue;
    if (href.startsWith("/")) href = "https://www.google.com" + href;
    if (!/\/events\/?$/.test(href)) continue;
    const nameM = block.match(/displayname[^>]*>([\s\S]*?)</i);
    calendars.push({ href: href.replace(/\/$/, "") + "/", name: nameM ? unescapeXml(nameM[1]).trim() : href });
  }
  if (!calendars.length) {
    calendars.push({ href: BASE + encodeURIComponent(cfg.user) + "/events/", name: "primary" });
  }
  cache = { user: cfg.user, at: Date.now(), home, calendars };
  return cache;
}

/* ------------------------------ الوقت ------------------------------ */
function tzParts(date, tz) {
  const f = new Intl.DateTimeFormat("en-GB", {
    timeZone: tz, year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false
  });
  const p = {};
  f.formatToParts(date).forEach((x) => { if (x.type !== "literal") p[x.type] = x.value; });
  return p;
}
function tzOffsetMinutes(date, tz) {
  const p = tzParts(date, tz);
  const asUtc = Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour, +p.minute, +p.second);
  return (asUtc - date.getTime()) / 60000;
}
/** "2026-12-21" + "10:00" في توقيت القاهرة → Date (UTC) */
function cairoToUtc(dateStr, timeStr) {
  const [y, m, d] = dateStr.split("-").map(Number);
  const [hh, mm] = (timeStr || "00:00").split(":").map(Number);
  let guess = new Date(Date.UTC(y, m - 1, d, hh, mm, 0));
  for (let i = 0; i < 2; i++) {
    const off = tzOffsetMinutes(guess, TZ);
    guess = new Date(Date.UTC(y, m - 1, d, hh, mm, 0) - off * 60000);
  }
  return guess;
}
function fmtCairo(date) {
  const p = tzParts(date, TZ);
  return p.year + "-" + p.month + "-" + p.day + " " + p.hour + ":" + p.minute;
}
function icsTime(date) {
  return date.toISOString().replace(/[-:]/g, "").replace(/\.\d{3}/, "");
}

/* ------------------------------ ICS ------------------------------ */
function icsEsc(s) {
  return String(s || "").replace(/\\/g, "\\\\").replace(/;/g, "\\;").replace(/,/g, "\\,").replace(/\r?\n/g, "\\n");
}
function icsUnesc(s) {
  return String(s || "").replace(/\\n/gi, "\n").replace(/\\,/g, ",").replace(/\\;/g, ";").replace(/\\\\/g, "\\");
}
/** طي السطور عند 75 بايت من غير ما نكسر حرف عربي */
function fold(line) {
  const bytes = Buffer.from(line, "utf8");
  if (bytes.length <= 73) return line;
  const out = [];
  let start = 0;
  let limit = 73;
  while (start < bytes.length) {
    let end = Math.min(start + limit, bytes.length);
    while (end > start && (bytes[end] & 0xc0) === 0x80) end--; // متقطعش في نص حرف
    out.push((start === 0 ? "" : " ") + bytes.slice(start, end).toString("utf8"));
    start = end;
    limit = 72;
  }
  return out.join("\r\n");
}

function buildIcs(ev) {
  const lines = [
    "BEGIN:VCALENDAR",
    "VERSION:2.0",
    "PRODID:-//Peacock Mythos//AR//EN",
    "CALSCALE:GREGORIAN",
    "METHOD:PUBLISH",
    "BEGIN:VEVENT",
    "UID:" + ev.uid,
    "DTSTAMP:" + icsTime(new Date()),
    "DTSTART:" + icsTime(ev.start),
    "DTEND:" + icsTime(ev.end),
    "SUMMARY:" + icsEsc(ev.summary),
    ev.location ? "LOCATION:" + icsEsc(ev.location) : null,
    ev.description ? "DESCRIPTION:" + icsEsc(ev.description) : null,
    "STATUS:CONFIRMED",
    "TRANSP:OPAQUE",
    "END:VEVENT",
    "END:VCALENDAR"
  ].filter(Boolean);
  return lines.map(fold).join("\r\n") + "\r\n";
}

function parseIcs(text) {
  const unfolded = String(text).replace(/\r?\n[ \t]/g, "");
  const out = [];
  for (const block of unfolded.split(/BEGIN:VEVENT/i).slice(1)) {
    const body = block.split(/END:VEVENT/i)[0];
    const get = (name) => {
      const m = body.match(new RegExp("^" + name + "[;:](.*)$", "mi"));
      return m ? m[1].trim() : "";
    };
    const val = (name) => {
      const m = body.match(new RegExp("^" + name + "([;:][^\\r\\n]*)?:(.*)$", "mi"));
      return m ? { params: m[1] || "", value: m[2].trim() } : { params: "", value: "" };
    };
    const ds = val("DTSTART"), de = val("DTEND"), du = val("DURATION");
    const parseDate = (v) => {
      const s = v.value;
      if (!s) return null;
      let m = s.match(/^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})(Z)?$/);
      if (m) {
        const [, y, mo, d, hh, mi, ss, z] = m;
        if (z) return new Date(Date.UTC(+y, +mo - 1, +d, +hh, +mi, +ss));
        // وقت محلي بالتوقيت المرسل في params أو القاهرة
        return cairoToUtc(y + "-" + mo + "-" + d, hh + ":" + mi);
      }
      m = s.match(/^(\d{4})(\d{2})(\d{2})$/);
      if (m) return { allDay: true, date: m[1] + "-" + m[2] + "-" + m[3] };
      return null;
    };
    const start = parseDate(ds);
    let end = parseDate(de);
    if (!end && du.value) {
      const dm = du.value.match(/^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?)?$/);
      if (dm && start instanceof Date) {
        const ms = ((+dm[1] || 0) * 86400 + (+dm[2] || 0) * 3600 + (+dm[3] || 0) * 60) * 1000;
        end = new Date(start.getTime() + ms);
      }
    }
    out.push({
      uid: get("UID"),
      summary: icsUnesc(get("SUMMARY")),
      description: icsUnesc(get("DESCRIPTION")),
      location: icsUnesc(get("LOCATION")),
      status: get("STATUS"),
      start,
      end
    });
  }
  return out;
}

/* ------------------------------ العمليات ------------------------------ */
function defCal(discovered) {
  const prefer = discovered.calendars.find((c) => /primary/i.test(c.name)) ||
    discovered.calendars.find((c) => /^[^@]+$/i.test(c.name)) ||
    discovered.calendars[0];
  return prefer;
}

async function listEvents(cfg, from, to, limit) {
  const d = await discover(cfg);
  const cal = defCal(d);
  const fromD = from ? cairoToUtc(from, "00:00") : new Date(Date.now() - 86400000);
  const toD = to ? cairoToUtc(to, "23:59") : new Date(Date.now() + 30 * 86400000);
  const body =
    '<?xml version="1.0" encoding="utf-8"?>' +
    '<c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">' +
    "<d:prop><d:getetag/><c:calendar-data/></d:prop>" +
    '<c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT">' +
    '<c:time-range start="' + icsTime(fromD) + '" end="' + icsTime(toD) + '"/>' +
    "</c:comp-filter></c:comp-filter></c:filter></c:calendar-query>";
  const r = await dav(cfg, cal.href, "REPORT", body, { Depth: "1" });
  const events = parseIcs(unescapeXml(r.text));
  const n = Math.max(1, Math.min(60, Number(limit) || 30));
  return {
    calendar: cal.name,
    timezone: TZ,
    count: events.length,
    events: events
      .filter((e) => e.start)
      .sort((a, b) => (a.start.date || a.start.toISOString()).localeCompare(b.start.date || b.start.toISOString()))
      .slice(0, n)
      .map((e) => ({
        uid: e.uid,
        summary: e.summary,
        allDay: !!e.start.allDay,
        start: e.start.allDay ? e.start.date : fmtCairo(e.start),
        end: e.end && !e.end.allDay ? fmtCairo(e.end) : (e.end && e.end.date) || "",
        location: e.location
      }))
  };
}

async function freeSlots(cfg, dateStr, durationMin, dayStart, dayEnd) {
  const dur = Math.max(15, Math.min(480, Number(durationMin) || 60));
  const winStart = dayStart || "09:00";
  const winEnd = dayEnd || "21:00";
  const day = dateStr || fmtCairo(new Date()).slice(0, 10);
  const list = await listEvents(cfg, day, day, 60);
  const busy = list.events
    .filter((e) => !e.allDay)
    .map((e) => {
      const s = cairoToUtc(e.start.slice(0, 10), e.start.slice(11, 16));
      const en = e.end ? cairoToUtc(e.end.slice(0, 10), e.end.slice(11, 16)) : new Date(s.getTime() + 3600000);
      return { s, e: en };
    })
    .sort((a, b) => a.s - b.s);
  const wStart = cairoToUtc(day, winStart);
  const wEnd = cairoToUtc(day, winEnd);
  const slots = [];
  let cursor = wStart;
  for (const b of busy) {
    if (b.e <= cursor) continue;
    if (b.s >= wEnd) break;
    if (b.s - cursor >= dur * 60000) slots.push([cursor, b.s]);
    if (b.e > cursor) cursor = b.e;
  }
  if (wEnd - cursor >= dur * 60000) slots.push([cursor, wEnd]);
  return {
    date: day,
    timezone: TZ,
    window: winStart + "-" + winEnd,
    durationMinutes: dur,
    busyCount: busy.length,
    slots: slots.map(([s, e]) => fmtCairo(s).slice(11) + " → " + fmtCairo(e).slice(11))
  };
}

async function createEvent(cfg, { summary, date, startTime, endTime, durationMin, location, description, calendar }) {
  if (!summary) throw new Error("محتاج summary (عنوان الحدث)");
  if (!date) throw new Error("محتاج date بالشكل 2026-12-21");
  if (!startTime) throw new Error("محتاج startTime بالشكل 10:00");
  const start = cairoToUtc(date, startTime);
  let end;
  if (endTime) end = cairoToUtc(date, endTime);
  else end = new Date(start.getTime() + (Math.max(15, Number(durationMin) || 60)) * 60000);
  if (end <= start) throw new Error("وقت النهاية لازم يكون بعد البداية");
  const d = await discover(cfg);
  const cal = calendar ? (d.calendars.find((c) => c.name === calendar) || defCal(d)) : defCal(d);
  const uid = "pm-" + Date.now().toString(36) + "-" + Math.random().toString(36).slice(2, 8) + "@peacock-mythos";
  const ics = buildIcs({ uid, summary, start, end, location, description });
  const url = cal.href.replace(/\/$/, "") + "/" + encodeURIComponent(uid) + ".ics";
  const r = await dav(cfg, url, "PUT", ics, {
    "Content-Type": "text/calendar; charset=utf-8",
    "If-None-Match": "*"
  });
  if (!r.ok) throw new Error("جوجل رفض إنشاء الحدث (كود " + r.status + "): " + r.text.slice(0, 200));
  return { ok: true, uid, calendar: cal.name, summary, start: fmtCairo(start), end: fmtCairo(end), timezone: TZ };
}

async function findEvent(cfg, uid) {
  const d = await discover(cfg);
  const cal = defCal(d);
  const url = cal.href.replace(/\/$/, "") + "/" + encodeURIComponent(uid) + ".ics";
  const r = await dav(cfg, url, "GET", null, {});
  if (!r.ok) throw new Error("مفيش حدث بالـ uid ده (كود " + r.status + ")");
  const ev = parseIcs(r.text)[0];
  return { url, etag: r.headers.get("etag"), ics: r.text, event: ev, calendar: cal.name };
}

async function updateEvent(cfg, { uid, summary, date, startTime, endTime, location, description }) {
  if (!uid) throw new Error("محتاج uid الحدث");
  const found = await findEvent(cfg, uid);
  const ev = found.event;
  const start = date && startTime ? cairoToUtc(date, startTime) : ev.start;
  const end = date && endTime ? cairoToUtc(date, endTime) : (ev.end instanceof Date ? ev.end : new Date(start.getTime() + 3600000));
  const ics = buildIcs({
    uid,
    summary: summary || ev.summary,
    start,
    end,
    location: location !== undefined ? location : ev.location,
    description: description !== undefined ? description : ev.description
  });
  const headers = { "Content-Type": "text/calendar; charset=utf-8" };
  if (found.etag) headers["If-Match"] = found.etag;
  const r = await dav(cfg, found.url, "PUT", ics, headers);
  if (!r.ok) throw new Error("جوجل رفض تعديل الحدث (كود " + r.status + ")");
  return { ok: true, uid, summary: summary || ev.summary, start: fmtCairo(start), end: fmtCairo(end) };
}

async function deleteEvent(cfg, uid) {
  if (!uid) throw new Error("محتاج uid الحدث");
  const found = await findEvent(cfg, uid);
  const headers = {};
  if (found.etag) headers["If-Match"] = found.etag;
  const r = await dav(cfg, found.url, "DELETE", null, headers);
  if (!r.ok && r.status !== 404) throw new Error("جوجل رفض مسح الحدث (كود " + r.status + ")");
  return { ok: true, uid, summary: found.event.summary };
}

module.exports = {
  TZ, cairoToUtc, fmtCairo,
  listEvents, freeSlots, createEvent, updateEvent, deleteEvent, findEvent
};
