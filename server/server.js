#!/usr/bin/env node
/* =========================================================================
   Peacock Mythos — سيرفر الوكيل المحلي
   بيشتغل على لابتوب ويندوز جانب الموديل، والتليفون بيكلمه من التانيول.
   مفيش أي مكتبة خارجية: Node بس.
   ========================================================================= */
"use strict";

const http = require("http");
const fs = require("fs");
const path = require("path");
const os = require("os");
const crypto = require("crypto");
const { spawn } = require("child_process");
const mail = require("./mail.js");
const cal = require("./calendar.js");
const docs = require("./documents.js");
const memory = require("./memory.js");
const reminders = require("./reminders.js");

const ROOT = __dirname;
const CFG_PATH = path.join(ROOT, "config.json");

/* ------------------------------ الإعدادات ------------------------------ */
const DEFAULTS = {
  port: 8787,
  token: "",
  modelBase: "http://localhost:11434/v1",
  model: "llama3.1:8b",
  modelApiKey: "",
  workspace: "workspace",
  maxSteps: 6,
  chromePath: "",
  mailEnabled: false,
  calendarEnabled: false
};

function loadConfig() {
  let cfg = Object.assign({}, DEFAULTS);
  if (fs.existsSync(CFG_PATH)) {
    try {
      cfg = Object.assign(cfg, JSON.parse(fs.readFileSync(CFG_PATH, "utf8")));
    } catch (e) {
      console.error("⚠️  config.json فيه غلط: " + e.message);
      process.exit(1);
    }
  } else {
    cfg.token = crypto.randomBytes(18).toString("base64url");
    fs.writeFileSync(CFG_PATH, JSON.stringify(cfg, null, 2));
    console.log("📝  عملت config.json جديد وفيه توكن.");
  }
  if (!cfg.token) {
    cfg.token = crypto.randomBytes(18).toString("base64url");
    fs.writeFileSync(CFG_PATH, JSON.stringify(cfg, null, 2));
  }
  cfg.workspaceDir = path.isAbsolute(cfg.workspace) ? cfg.workspace : path.join(ROOT, cfg.workspace);
  fs.mkdirSync(cfg.workspaceDir, { recursive: true });

  cfg.mail = null;
  if (cfg.mailEnabled) {
    let loaded = null;
    try {
      loaded = mail.loadMailConfig(ROOT);
    } catch (e) {
      console.error("\n[X] الإيميل مفعّل في config.json بس فيه مشكلة في mail.json:");
      console.error("    " + e.message + "\n");
      process.exit(1);
    }
    if (!loaded) {
      console.error("\n[X] الإيميل مفعّل (mailEnabled: true) بس ملف mail.json مش موجود جانب server.js.");
      console.error("    اعمل نسخة من mail.example.json باسم mail.json وحط فيها إيميلك والـ app password.");
      console.error("    السيرفر مش هيشتغل من غير الملف ده.\n");
      process.exit(1);
    }
    cfg.mail = loaded;
  }

  // الكالندر بيستخدم نفس بيانات الإيميل (app password واحد للاتنين)
  cfg.calendar = null;
  if (cfg.calendarEnabled) {
    let loaded = null;
    try {
      loaded = mail.loadMailConfig(ROOT);
    } catch (e) {
      console.error("\n[X] الكالندر مفعّل بس فيه مشكلة في mail.json:");
      console.error("    " + e.message + "\n");
      process.exit(1);
    }
    if (!loaded) {
      console.error("\n[X] الكالندر مفعّل (calendarEnabled: true) بس mail.json مش موجود.");
      console.error("    الكالندر بيستخدم نفس إيميلك والـ app password، فالملف لازم يكون موجود.\n");
      process.exit(1);
    }
    cfg.calendar = loaded;
  }
  return cfg;
}

const CFG = loadConfig();
const VERSION = "0.2.0";

/* ------------------------------ أدوات مساعدة ------------------------------ */
function json(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Headers": "authorization,content-type",
    "Access-Control-Allow-Methods": "GET,POST,OPTIONS"
  });
  res.end(body);
}
function readBody(req) {
  return new Promise((resolve, reject) => {
    let data = "";
    req.on("data", (c) => {
      data += c;
      if (data.length > 8 * 1024 * 1024) reject(new Error("الطلب كبير أوي"));
    });
    req.on("end", () => {
      if (!data) return resolve({});
      try { resolve(JSON.parse(data)); } catch (e) { reject(new Error("مش JSON صالح")); }
    });
    req.on("error", reject);
  });
}
function log(...a) {
  const t = new Date().toLocaleTimeString("ar-EG", { hour: "2-digit", minute: "2-digit", second: "2-digit" });
  console.log("[" + t + "] " + a.join(" "));
}
function safeName(s) {
  return String(s || "report").replace(/[\\/:*?"<>|\n\r]+/g, " ").trim().slice(0, 60) || "report";
}

/* ------------------------------ الموديل ------------------------------ */
async function callModel(messages, opts) {
  const base = (CFG.modelBase || "").replace(/\/+$/, "");
  const url = base + "/chat/completions";
  const headers = { "Content-Type": "application/json" };
  if (CFG.modelApiKey) headers["Authorization"] = "Bearer " + CFG.modelApiKey;
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), (opts && opts.timeout) || 180000);
  try {
    const r = await fetch(url, {
      method: "POST",
      headers,
      body: JSON.stringify({ model: CFG.model, stream: false, messages }),
      signal: ctrl.signal
    });
    const raw = await r.text();
    if (!r.ok) {
      const e = new Error("الموديل رد بكود " + r.status + ": " + raw.slice(0, 200));
      e.status = 502;
      throw e;
    }
    let d;
    try { d = JSON.parse(raw); } catch (e2) { throw new Error("رد الموديل مش JSON"); }
    const m = d && d.choices && d.choices[0] && d.choices[0].message;
    return (m && typeof m.content === "string" ? m.content : "").trim();
  } catch (err) {
    if (err.name === "AbortError") {
      const e = new Error("الموديل أخد وقت طويل من غير رد.");
      e.status = 504;
      throw e;
    }
    if (err.status) throw err;
    const e = new Error("مش قادر أوصل للموديل على " + base + " — اتأكد إن Ollama شغال.");
    e.status = 502;
    throw e;
  } finally {
    clearTimeout(timer);
  }
}

/* ------------------------------ أدوات البحث والقراءة ------------------------------ */
const UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";

async function webSearch(query, limit) {
  const n = Math.max(1, Math.min(10, Number(limit) || 5));
  const url = "https://html.duckduckgo.com/html/?q=" + encodeURIComponent(query) + "&kl=eg-ar";
  const r = await fetch(url, { headers: { "User-Agent": UA, "Accept-Language": "ar,en;q=0.8" } });
  const html = await r.text();
  if (!r.ok) throw new Error("البحث رد بكود " + r.status);
  const out = [];
  const re = /<a[^>]+class="result__a"[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/g;
  let m;
  while ((m = re.exec(html)) && out.length < n) {
    let link = decodeURIComponent(m[1].replace(/&amp;/g, "&"));
    const dd = link.match(/uddg=([^&]+)/);
    if (dd) link = decodeURIComponent(dd[1]);
    const title = stripTags(m[2]);
    if (!/^https?:/i.test(link)) continue;
    out.push({ title, url: link });
  }
  // المقاطع
  const snippets = [...html.matchAll(/class="result__snippet"[^>]*>([\s\S]*?)<\/a>/g)].map((x) => stripTags(x[1]));
  out.forEach((o, i) => { o.snippet = snippets[i] || ""; });
  return out;
}

function stripTags(h) {
  return String(h)
    .replace(/<script[\s\S]*?<\/script>/gi, " ")
    .replace(/<style[\s\S]*?<\/style>/gi, " ")
    .replace(/<[^>]+>/g, " ")
    .replace(/&nbsp;/g, " ").replace(/&amp;/g, "&").replace(/&lt;/g, "<").replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"').replace(/&#39;/g, "'")
    .replace(/&#(\d+);/g, (m, d) => String.fromCharCode(Number(d)))
    .replace(/&#x([0-9a-f]+);/gi, (m, h) => String.fromCharCode(parseInt(h, 16)))
    .replace(/\s+/g, " ").trim();
}

async function readPage(url, maxChars) {
  const cap = Math.max(500, Math.min(20000, Number(maxChars) || 8000));
  const r = await fetch(url, {
    headers: { "User-Agent": UA, "Accept-Language": "ar,en;q=0.8" },
    redirect: "follow"
  });
  const ct = r.headers.get("content-type") || "";
  const raw = await r.text();
  if (!r.ok) throw new Error("الصفحة ردت بكود " + r.status);
  if (!/text\/html|text\/plain|application\/xhtml/i.test(ct)) {
    return { url, title: url, text: "[محتوى مش نص: " + ct + " — الطول " + raw.length + " حرف]", contentType: ct };
  }
  const titleM = raw.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
  const bodyM = raw.match(/<body[\s\S]*?<\/body>/i);
  const text = stripTags(bodyM ? bodyM[0] : raw).slice(0, cap);
  return { url: r.url || url, title: titleM ? stripTags(titleM[1]) : url, text, contentType: ct };
}

/* ------------------------------ المتصفح (CDP) ------------------------------ */
function findChrome() {
  if (CFG.chromePath && fs.existsSync(CFG.chromePath)) return CFG.chromePath;
  const cands = [
    "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
    "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
    "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
    "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
  ];
  for (const c of cands) if (fs.existsSync(c)) return c;
  return "";
}

let browserProc = null;
let cdpPort = 0;

async function ensureBrowser() {
  if (browserProc && !browserProc.killed) return cdpPort;
  const exe = findChrome();
  if (!exe) throw new Error("مفيش كروم ولا إيدج على الجهاز — سطّب واحد منهم أو حط مساره في config.json (chromePath).");
  cdpPort = 9300 + Math.floor(Math.random() * 400);
  const profile = path.join(os.tmpdir(), "peacock-profile-" + cdpPort);
  const args = [
    "--headless=new",
    "--disable-gpu",
    "--no-first-run",
    "--no-default-browser-check",
    "--remote-debugging-port=" + cdpPort,
    "--user-data-dir=" + profile,
    "--window-size=1280,900",
    "about:blank"
  ];
  browserProc = spawn(exe, args, { stdio: "ignore", detached: false });
  browserProc.on("exit", () => { browserProc = null; });
  // استنى المنفذ يفتح
  for (let i = 0; i < 40; i++) {
    await sleep(250);
    try {
      const r = await fetch("http://127.0.0.1:" + cdpPort + "/json/version");
      if (r.ok) return cdpPort;
    } catch (e) { /* لسه */ }
  }
  throw new Error("المتصفح مفتحش بورت التحكم.");
}

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

class CDP {
  constructor(wsUrl) { this.wsUrl = wsUrl; this.id = 0; this.pending = new Map(); }
  connect() {
    return new Promise((resolve, reject) => {
      this.ws = new WebSocket(this.wsUrl);
      this.ws.addEventListener("open", () => resolve());
      this.ws.addEventListener("error", (e) => reject(new Error("مش قادر أفتح اتصال بالمتصفح")));
      this.ws.addEventListener("message", (ev) => {
        let msg;
        try { msg = JSON.parse(ev.data); } catch (e) { return; }
        if (msg.id && this.pending.has(msg.id)) {
          const { resolve, reject } = this.pending.get(msg.id);
          this.pending.delete(msg.id);
          if (msg.error) reject(new Error(msg.error.message || "خطأ من المتصفح"));
          else resolve(msg.result);
        }
      });
    });
  }
  send(method, params) {
    const id = ++this.id;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.ws.send(JSON.stringify({ id, method, params: params || {} }));
      setTimeout(() => {
        if (this.pending.has(id)) { this.pending.delete(id); reject(new Error("المتصفح ماردش على " + method)); }
      }, 30000);
    });
  }
  close() { try { this.ws.close(); } catch (e) {} }
}

async function openTab(port, url) {
  const r = await fetch("http://127.0.0.1:" + port + "/json/new?" + encodeURIComponent(url || "about:blank"), { method: "PUT" });
  if (!r.ok) {
    const r2 = await fetch("http://127.0.0.1:" + port + "/json/new?" + encodeURIComponent(url || "about:blank"));
    if (!r2.ok) throw new Error("مش قادر أفتح تاب");
    return r2.json();
  }
  return r.json();
}

async function browse(steps) {
  const port = await ensureBrowser();
  const tab = await openTab(port, "about:blank");
  const cdp = new CDP(tab.webSocketDebuggerUrl);
  await cdp.connect();
  await cdp.send("Page.enable");
  await cdp.send("Runtime.enable");
  const trace = [];
  let lastText = "";
  try {
    for (const st of steps) {
      const a = st.action;
      if (a === "open") {
        await cdp.send("Page.navigate", { url: st.url });
        await sleep(st.waitMs || 1800);
        const t = await evalText(cdp);
        lastText = t;
        trace.push({ action: "open", url: st.url, ok: true, preview: t.slice(0, 180) });
      } else if (a === "text") {
        const t = await evalText(cdp);
        lastText = t;
        trace.push({ action: "text", ok: true, chars: t.length, preview: t.slice(0, 180) });
      } else if (a === "click") {
        const r = await evalJs(cdp, `(()=>{const el=document.querySelector(${JSON.stringify(st.selector)}); if(!el) return {ok:false,err:"مفيش عنصر بالـ selector ده"}; el.scrollIntoView({block:"center"}); el.click(); return {ok:true,text:(el.innerText||"").slice(0,80)};})()`);
        await sleep(st.waitMs || 1200);
        lastText = await evalText(cdp);
        trace.push({ action: "click", selector: st.selector, ok: r.ok, err: r.err, after: lastText.slice(0, 180) });
      } else if (a === "type") {
        const r = await evalJs(cdp, `(()=>{const el=document.querySelector(${JSON.stringify(st.selector)}); if(!el) return {ok:false,err:"مفيش خانة بالـ selector ده"}; el.focus(); el.value=${JSON.stringify(st.text || "")}; el.dispatchEvent(new Event("input",{bubbles:true})); return {ok:true};})()`);
        trace.push({ action: "type", selector: st.selector, ok: r.ok, err: r.err });
      } else if (a === "wait") {
        await sleep(st.ms || 1000);
        trace.push({ action: "wait", ms: st.ms || 1000, ok: true });
      } else {
        trace.push({ action: a, ok: false, err: "خطوة مش معروفة" });
      }
    }
    return { trace, text: lastText.slice(0, 8000), finalUrl: await evalJs(cdp, "location.href") };
  } finally {
    cdp.close();
    try { await fetch("http://127.0.0.1:" + port + "/json/close/" + tab.id); } catch (e) {}
  }
}
async function evalJs(cdp, expr) {
  const r = await cdp.send("Runtime.evaluate", { expression: expr, returnByValue: true, awaitPromise: true });
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.text || "خطأ في الصفحة");
  return r.result && r.result.value;
}
async function evalText(cdp) {
  const t = await evalJs(cdp, "document.body ? document.body.innerText : ''");
  return String(t || "").replace(/\n{3,}/g, "\n\n").trim();
}

/* ------------------------------ التقارير ------------------------------ */
function writeReport(title, markdown) {
  const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, "-");
  const name = safeName(title) + " — " + stamp + ".md";
  const full = path.join(CFG.workspaceDir, name);
  const head = "# " + (title || "تقرير") + "\n\n_اتكتب بواسطة بيكوك ميثوس — " +
    new Date().toLocaleString("ar-EG") + "_\n\n";
  fs.writeFileSync(full, head + (markdown || ""), "utf8");
  return full;
}
function listFiles() {
  try {
    return fs.readdirSync(CFG.workspaceDir)
      .map((f) => {
        const st = fs.statSync(path.join(CFG.workspaceDir, f));
        return { name: f, bytes: st.size, modified: st.mtime.toISOString() };
      })
      .sort((a, b) => (a.modified < b.modified ? 1 : -1))
      .slice(0, 50);
  } catch (e) { return []; }
}

const MIME = {
  ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  ".pdf": "application/pdf",
  ".zip": "application/zip",
  ".md": "text/markdown; charset=utf-8",
  ".txt": "text/plain; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg"
};

function contentTypeFor(file) {
  return MIME[path.extname(file).toLowerCase()] || "application/octet-stream";
}

// اسم الملف بس، جوه مجلد الشغل، ومن غير ملفات الإعدادات
const SECRET_FILES = new Set(["config.json", "mail.json", "config.example.json", "mail.example.json"]);

function safeWorkspaceFile(name) {
  if (!name || typeof name !== "string") return null;
  const base = path.basename(name);
  if (base !== name || SECRET_FILES.has(base)) return null;
  const root = path.resolve(CFG.workspaceDir);
  const full = path.resolve(root, base);
  if (full !== root && !full.startsWith(root + path.sep)) return null;
  if (!fs.existsSync(full) || !fs.statSync(full).isFile()) return null;
  return full;
}

function listWorkspaceFiles() {
  const dir = CFG.workspaceDir;
  let names = [];
  try { names = fs.readdirSync(dir); } catch (e) { return []; }
  return names
    .filter((n) => !SECRET_FILES.has(n) && !n.startsWith("."))
    .map((n) => {
      const full = path.join(dir, n);
      let st = null;
      try { st = fs.statSync(full); } catch (e) { return null; }
      if (!st.isFile()) return null;
      return { name: n, size: st.size, modified: st.mtimeMs, type: contentTypeFor(full) };
    })
    .filter(Boolean)
    .sort((a, b) => b.modified - a.modified);
}

/* ------------------------------ الأدوات ------------------------------ */
const TOOL_SPEC = `
أدواتك المتاحة (نفّذها ببلوك JSON لوحدها في آخر ردك، أداة واحدة في كل مرة):
- {"tool":"web_search","args":{"query":"كلام البحث","limit":5}}
- {"tool":"read_page","args":{"url":"https://..."}}
- {"tool":"browse","args":{"steps":[{"action":"open","url":"https://..."},{"action":"text"},{"action":"click","selector":"..."},{"action":"type","selector":"...","text":"..."}]}}
- {"tool":"write_report","args":{"title":"عنوان","markdown":"محتوى التقرير بالمارك داون"}}
- {"tool":"mail_search","args":{"query":"بحث بصيغة جيميل مثل from:amazon newer_than:7d","limit":10}}
- {"tool":"mail_read","args":{"uid":12345,"maxChars":6000}}
- {"tool":"mail_draft","args":{"to":"a@b.com","subject":"...","body":"..."}}
- {"tool":"mail_send","args":{"to":"a@b.com","subject":"...","body":"..."}}
- {"tool":"calendar_list","args":{"from":"2026-12-20","to":"2026-12-27","limit":20}}
- {"tool":"calendar_free","args":{"date":"2026-12-21","durationMin":60}}
- {"tool":"calendar_create","args":{"summary":"...","date":"2026-12-21","startTime":"10:00","durationMin":60,"location":"...","description":"..."}}
- {"tool":"calendar_update","args":{"uid":"...","summary":"...","date":"2026-12-21","startTime":"11:00"}}
- {"tool":"calendar_delete","args":{"uid":"..."}}
- {"tool":"create_docx","args":{"path":"تقرير.docx","title":"عنوان","paragraphs":["..."],"overwrite":false}}
- {"tool":"append_docx","args":{"path":"تقرير.docx","paragraphs":["..."]}}
- {"tool":"replace_docx","args":{"path":"تقرير.docx","find":"قديم","replace":"جديد"}}
- {"tool":"create_pptx","args":{"path":"عرض.pptx","title":"عنوان","slides":[{"title":"شريحة","bullets":["..."]}]}}
- {"tool":"add_slide","args":{"path":"عرض.pptx","title":"شريحة","bullets":["..."]}}
- {"tool":"create_xlsx","args":{"path":"جدول.xlsx","sheets":{"الاسم":[["عمود","عمود"]]}}}
- {"tool":"set_cells","args":{"path":"جدول.xlsx","cells":{"A1":"قيمة"}}}
- {"tool":"create_pdf","args":{"path":"ملف.pdf","title":"عنوان","paragraphs":["..."]}}
- {"tool":"read_document","args":{"path":"تقرير.docx"}}
- {"tool":"zip","args":{"path":"ملفات.zip","sources":["تقرير.docx","جدول.xlsx"]}}
- {"tool":"unzip","args":{"path":"ملفات.zip","dest":"مفكوك"}}
- {"tool":"memory_save","args":{"text":"...","kind":"preference|project|person|decision|general"}}
- {"tool":"memory_search","args":{"query":"...","limit":5}}
- {"tool":"memory_forget","args":{"id":"mem-..."}}
- {"tool":"set_reminder","args":{"title":"...","when":"2026-12-21 18:30"}}
- {"tool":"list_reminders","args":{}}
- {"tool":"cancel_reminder","args":{"id":"rem-..."}}
قواعد: ما تخترعش نتايج. استخدم نتايج الأدوات اللي بترجعلك. لو محتاج موافقة على حاجة بتدفع أو بتبعت أو بتمسح، متعملهاش — قول إنها محتاجة موافقة.
`;

async function runMemoryTool(name, args) {
  const dir = MEM_DIR;
  try {
    if (name === "memory_save") {
      const r = memory.add(dir, { text: args.text, kind: args.kind, source: args.source });
      return { ok: true, text: (r.duplicate ? "الذاكرة دي موجودة بالفعل: " : "حفظت: ") + r.item.id + " — " + r.item.text };
    }
    if (name === "memory_search") {
      const found = memory.search(dir, args.query, Number(args.limit) || 5);
      return { ok: true, text: found.length
        ? found.map((i) => `${i.id} (${i.kind}, ${i.learned.slice(0,10)}): ${i.text}`).join("\n")
        : "مفيش ذكريات مطابقة." };
    }
    if (name === "memory_forget") {
      const gone = memory.forget(dir, String(args.id || ""));
      return { ok: true, text: "نسيت: " + gone.text };
    }
    return { ok: false, text: "أداة ذاكرة مش معروفة: " + name };
  } catch (e) {
    return { ok: false, text: e.message };
  }
}

async function runReminderTool(name, args) {
  const dir = MEM_DIR;
  try {
    if (name === "set_reminder") {
      const r = reminders.add(dir, { title: args.title, when: args.when, chatId: args.chatId });
      return { ok: true, text: "حطيت تذكير " + r.id + " الساعة " + reminders.formatCairo(r.due) + ": " + r.title };
    }
    if (name === "list_reminders") {
      const items = reminders.upcoming(dir, Number(args.limit) || 10);
      return { ok: true, text: items.length
        ? items.map((i) => `${i.id} — ${reminders.formatCairo(i.due)} — ${i.title}`).join("\n")
        : "مفيش تذكيرات جاية." };
    }
    if (name === "cancel_reminder") {
      const gone = reminders.cancel(dir, String(args.id || ""));
      return { ok: true, text: "لغيت التذكير: " + gone.title };
    }
    return { ok: false, text: "أداة تذكير مش معروفة: " + name };
  } catch (e) {
    return { ok: false, text: e.message };
  }
}

async function runTool(name, args) {
  if (name === "set_reminder" || name === "list_reminders" || name === "cancel_reminder") {
    return await runReminderTool(name, args);
  }
  if (name === "memory_save" || name === "memory_search" || name === "memory_forget") {
    return await runMemoryTool(name, args);
  }
  if (name === "create_docx" || name === "append_docx" || name === "replace_docx" ||
      name === "create_pptx" || name === "add_slide" || name === "create_xlsx" ||
      name === "set_cells" || name === "create_pdf" || name === "read_document" ||
      name === "zip" || name === "unzip") {
    return await runDocumentTool(name, args);
  }
  if (name === "web_search") {
    const items = await webSearch(args.query, args.limit);
    return {
      ok: true,
      text: items.length
        ? items.map((it, i) => (i + 1) + ") " + it.title + "\n   " + it.url + "\n   " + it.snippet).join("\n")
        : "مفيش نتايج.",
      sources: items.map((it) => it.url)
    };
  }
  if (name === "read_page") {
    const p = await readPage(args.url, args.maxChars);
    return { ok: true, text: "العنوان: " + p.title + "\nالرابط: " + p.url + "\n\n" + p.text, sources: [p.url] };
  }
  if (name === "browse") {
    const r = await browse(args.steps || []);
    const traceTxt = r.trace.map((s, i) => (i + 1) + ". " + s.action + (s.url ? " " + s.url : "") + (s.selector ? " " + s.selector : "") + " — " + (s.ok ? "تم" : "فشل: " + (s.err || ""))).join("\n");
    return { ok: true, text: "الخطوات:\n" + traceTxt + "\n\nالصفحة الأخيرة (" + r.finalUrl + "):\n" + r.text, sources: [r.finalUrl], steps: r.trace };
  }
  if (name === "mail_search") {
    const items = await mail.searchMail(CFG.mail, args.query, args.limit);
    return {
      ok: true,
      text: items.length
        ? items.map((it, i) => (i + 1) + ") [" + it.uid + "] " + it.date.slice(0, 10) + " - " + it.from + "\n   " + it.subject + "\n   " + it.snippet).join("\n")
        : "مفيش رسايل مطابقة.",
      sources: []
    };
  }
  if (name === "mail_read") {
    const msg = await mail.readMail(CFG.mail, args.uid, args.maxChars);
    return {
      ok: true,
      text: "من: " + msg.from + "\nإلى: " + msg.to + "\nالتاريخ: " + msg.date + "\nالموضوع: " + msg.subject +
        "\n\n" + msg.text + (msg.attachments.length ? "\n\nالمرفقات: " + msg.attachments.map((a) => a.filename).join(", ") : ""),
      sources: []
    };
  }
  if (name === "mail_draft") {
    const d = await mail.createDraft(CFG.mail, { to: args.to, subject: args.subject, body: args.body });
    return { ok: true, text: "المسودة اتكتبت في " + d.mailbox + " — المستلم: " + d.to + " — الموضوع: " + d.subject, sources: [] };
  }
  if (name === "calendar_list") {
    const r = await cal.listEvents(CFG.calendar, args.from, args.to, args.limit);
    return {
      ok: true,
      text: r.count
        ? "الكالندر: " + r.calendar + " (توقيت " + r.timezone + ")\n" +
          r.events.map((e, i) => (i + 1) + ") " + e.start + (e.end ? " → " + e.end : " (اليوم كله)") + " — " + e.summary + "  [uid: " + e.uid + "]").join("\n")
        : "مفيش أحداث في الفترة دي.",
      sources: []
    };
  }
  if (name === "calendar_free") {
    const r = await cal.freeSlots(CFG.calendar, args.date, args.durationMin);
    return {
      ok: true,
      text: "يوم " + r.date + " (توقيت " + r.timezone + "، نافذة " + r.window + "، مدة " + r.durationMinutes + " دقيقة)\n" +
        (r.slots.length ? "فاضي: " + r.slots.join(" | ") : "مفيش وقت فاضي في النافذة دي.") +
        "\nعدد المشغول: " + r.busyCount,
      sources: []
    };
  }
  if (name === "calendar_create") {
    const r = await cal.createEvent(CFG.calendar, args);
    return { ok: true, text: "اتعمل الحدث: " + r.summary + " — " + r.start + " → " + r.end + " (" + r.timezone + ")  [uid: " + r.uid + "]", sources: [] };
  }
  if (name === "write_report") {
    const p = writeReport(args.title, args.markdown);
    return { ok: true, text: "التقرير اتكتب في: " + p, files: [p] };
  }
  return { ok: false, text: "أداة مش معروفة: " + name };
}

function parseTool(text) {
  if (!text) return null;
  const fence = text.match(/```(?:json)?\s*([\s\S]*?)```/);
  const raw = fence ? fence[1] : text;
  const m = raw.match(/\{[\s\S]*"tool"[\s\S]*\}/);
  if (!m) return null;
  try {
    const o = JSON.parse(m[0]);
    if (o && typeof o.tool === "string") return { tool: o.tool, args: o.args || {} };
  } catch (e) { /* مش JSON */ }
  return null;
}


/* ------------------------------ المستندات ------------------------------ */
// Word / PowerPoint / Excel / PDF وملفات مضغوطة، جوه مجلد الشغل.
// الملفات اللي موجودة بالفعل مش بتتكتب فوقها: لازم overwrite من المستخدم.
async function runDocumentTool(name, args) {
  docs.setWorkspace(CFG.workspaceDir);
  const target = String(args.path || args.file || "").trim();
  if (!target) return { ok: false, text: "محتاج مسار الملف (path) جوه مجلد الشغل." };
  const overwrite = args.overwrite === true;
  try {
    if (name === "create_docx") {
      const p = docs.resolveInside(CFG.workspaceDir, target);
      await docs.createDocx(p, args, overwrite);
      return { ok: true, text: "كتبت ملف وورد: " + p, files: [p] };
    }
    if (name === "append_docx") {
      const p = docs.resolveInside(CFG.workspaceDir, target, { mustExist: true });
      await docs.appendDocx(p, args);
      return { ok: true, text: "ضفت فقرات على: " + p, files: [p] };
    }
    if (name === "replace_docx") {
      const p = docs.resolveInside(CFG.workspaceDir, target, { mustExist: true });
      await docs.replaceDocx(p, args);
      return { ok: true, text: "عدلت النص في: " + p, files: [p] };
    }
    if (name === "create_pptx") {
      const p = docs.resolveInside(CFG.workspaceDir, target);
      await docs.createPptx(p, args, overwrite);
      return { ok: true, text: "كتبت عرض بوربوينت: " + p, files: [p] };
    }
    if (name === "add_slide") {
      const p = docs.resolveInside(CFG.workspaceDir, target, { mustExist: true });
      await docs.addSlide(p, args);
      return { ok: true, text: "ضفت شريحة في: " + p, files: [p] };
    }
    if (name === "create_xlsx") {
      const p = docs.resolveInside(CFG.workspaceDir, target);
      await docs.createXlsx(p, args, overwrite);
      return { ok: true, text: "كتبت ملف إكسل: " + p, files: [p] };
    }
    if (name === "set_cells") {
      const p = docs.resolveInside(CFG.workspaceDir, target, { mustExist: true });
      await docs.setCells(p, args);
      return { ok: true, text: "عدلت خلايا في: " + p, files: [p] };
    }
    if (name === "create_pdf") {
      const p = docs.resolveInside(CFG.workspaceDir, target);
      await docs.createPdf(p, args, overwrite);
      return { ok: true, text: "كتبت ملف PDF: " + p, files: [p] };
    }
    if (name === "read_document") {
      const p = docs.resolveInside(CFG.workspaceDir, target, { mustExist: true });
      const low = p.toLowerCase();
      let text;
      if (low.endsWith(".docx")) text = await docs.readDocx(p);
      else if (low.endsWith(".pptx")) text = JSON.stringify(await docs.readPptx(p), null, 1);
      else if (low.endsWith(".xlsx")) text = await docs.readXlsx(p);
      else if (low.endsWith(".pdf")) text = await docs.readPdf(p);
      else if (low.endsWith(".zip")) text = docs.listZip(p).join("\n");
      else return { ok: false, text: "مش عارف أقرا الامتداد ده. المقبول: docx, pptx, xlsx, pdf, zip." };
      return { ok: true, text: text.slice(0, 8000) };
    }
    if (name === "zip") {
      const p = docs.resolveInside(CFG.workspaceDir, target);
      const r = await docs.makeZip(p, args, overwrite);
      return { ok: true, text: "ضغطت " + r.count + " ملف في: " + p, files: [p] };
    }
    if (name === "unzip") {
      const p = docs.resolveInside(CFG.workspaceDir, target, { mustExist: true });
      const r = docs.unzipArchive(p, args, CFG.workspaceDir);
      return { ok: true, text: "فكيت الأرشيف في " + r.dir + "\n" + r.names.join("\n") };
    }
    return { ok: false, text: "أداة مستندات مش معروفة: " + name };
  } catch (e) {
    return { ok: false, text: e.message };
  }
}

/* ------------------------------ الموافقات ------------------------------ */
const approvals = new Map();
function createApproval(kind, payload) {
  for (const a of approvals.values()) {
    if (a.status === "pending" && a.kind === kind &&
        a.payload.to === payload.to && a.payload.subject === payload.subject &&
        (a.payload.body || "") === (payload.body || "")) return a;
  }
  const id = "ap-" + crypto.randomBytes(6).toString("hex");
  const a = { id, kind, payload, status: "pending", created: Date.now() };
  approvals.set(id, a);
  return a;
}
function publicApproval(a) {
  if (a.kind === "mail_send") {
    const p = a.payload;
    return {
      id: a.id, kind: a.kind, status: a.status,
      title: "إرسال إيميل لـ " + p.to,
      detail: "الموضوع: " + p.subject + "\n\n" + String(p.body || "").slice(0, 400)
    };
  }
  if (a.kind === "calendar_update") {
    const p = a.payload;
    return {
      id: a.id, kind: a.kind, status: a.status,
      title: "تعديل حدث في الكالندر",
      detail: "العنوان: " + (p.summary || "(من غير تغيير)") +
        (p.date ? "\nالتاريخ: " + p.date : "") + (p.startTime ? " الساعة " + p.startTime : "") +
        "\nuid: " + p.uid
    };
  }
  if (a.kind === "calendar_delete") {
    const p = a.payload;
    return {
      id: a.id, kind: a.kind, status: a.status,
      title: "مسح حدث من الكالندر",
      detail: "uid: " + p.uid + (p.summary ? "\n" + p.summary : "") + "\nالحدث هيتشال من كالندرك."
    };
  }
  return { id: a.id, kind: a.kind, status: a.status, title: "موافقة مطلوبة", detail: "" };
}

/* ------------------------------ حلقة الوكيل ------------------------------ */
async function agentLoop(messages) {
  const steps = [];
  const sources = new Set();
  const files = [];
  const msgs = messages.slice();
  const pending = [];
  const hasSystem = msgs.length && msgs[0].role === "system";
  const remembered = memory.promptBlock(MEM_DIR, messages.filter((m) => m.role === "user").slice(-1)[0]?.content || "");
  const sys = (hasSystem ? msgs[0].content : "") +
    (remembered ? "\n\nاللي فاكره عن المستخدم (من جلسات سابقة):\n" + remembered + "\n" : "") +
    "\n\nانت وكيل شخصي شغال على جهاز المستخدم. رد بالعربي المصري.\n" + TOOL_SPEC;
  if (hasSystem) msgs[0] = { role: "system", content: sys };
  else msgs.unshift({ role: "system", content: sys });

  let last = "";
  for (let i = 0; i < CFG.maxSteps; i++) {
    last = await callModel(msgs);
    const tool = parseTool(last);
    if (!tool) return { content: last, steps, sources: [...sources], files, approvals: pending };
    const step = { tool: tool.tool, args: tool.args, status: "running", ts: Date.now() };
    steps.push(step);

    if (tool.tool === "calendar_update" || tool.tool === "calendar_delete") {
      if (!tool.args.uid) {
        step.status = "err";
        step.summary = "محتاج uid الحدث (من calendar_list)";
        msgs.push({ role: "assistant", content: last });
        msgs.push({ role: "user", content: "أداة " + tool.tool + " محتاجة uid الحدث. استخدم calendar_list الأول واخد الـ uid." });
        continue;
      }
      const a = createApproval(tool.tool, tool.args);
      pending.push(a);
      step.status = "wait";
      step.summary = "مستني موافقة المستخدم على " + (tool.tool === "calendar_delete" ? "مسح" : "تعديل") + " حدث";
      const clean = last
        .replace(/```(?:json)?[\s\S]*?```/g, "")
        .replace(/\{[\s\S]*?"tool"[\s\S]*?\}/g, "")
        .trim();
      return {
        content: (clean ? clean + "\n\n" : "") + (tool.tool === "calendar_delete"
          ? "مسح الحدث مستني موافقتك — مش هيتمسح غير لما تدوس «موافق»."
          : "تعديل الحدث مستني موافقتك — مش هيتغير غير لما تدوس «موافق»."),
        steps, sources: [...sources], files, approvals: pending
      };
    }

    if (tool.tool === "mail_send") {
      const to = String(tool.args.to || "").trim();
      const subject = String(tool.args.subject || "").trim();
      if (!to || !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(to) || !subject) {
        step.status = "err";
        step.summary = "بيانات الإرسال ناقصة أو المستلم مش صحيح";
        msgs.push({ role: "assistant", content: last });
        msgs.push({ role: "user", content: "أداة mail_send محتاجة to (إيميل صحيح) و subject. مفيش حاجة اتبعتت. صحّح وكمّل." });
        continue;
      }
      const a = createApproval("mail_send", { to, subject, body: tool.args.body || "" });
      pending.push(a);
      step.status = "wait";
      step.summary = "مستني موافقة المستخدم على إرسال إيميل لـ " + to;
      const clean = last
        .replace(/```(?:json)?[\s\S]*?```/g, "")
        .replace(/\{[\s\S]*?"tool"[\s\S]*?\}/g, "")
        .replace(/^[\s}\]]+|[\s}\]]+$/g, "")
        .trim();
      const answer = (clean ? clean + "\n\n" : "") +
        "الإرسال مستني موافقتك: " + to + " — «" + subject + "». مش هيتنفذ غير لما تدوس «موافق وأبعت».";
      return { content: answer, steps, sources: [...sources], files, approvals: pending };
    }

    let result;
    try {
      result = await runTool(tool.tool, tool.args);
      step.status = result.ok ? "ok" : "err";
      step.summary = (result.text || "").slice(0, 220);
    } catch (e) {
      step.status = "err";
      step.summary = e.message;
      result = { ok: false, text: "الأداة فشلت: " + e.message };
    }
    (result.sources || []).forEach((s) => sources.add(s));
    (result.files || []).forEach((f) => files.push(f));
    msgs.push({ role: "assistant", content: last });
    msgs.push({ role: "user", content: "نتيجة الأداة " + tool.tool + ":\n" + String(result.text || "").slice(0, 6000) });
  }
  const note = "\n\n(وقفت بعد " + CFG.maxSteps + " خطوات أدوات من غير ما أخلص. قولي تكمّل ولا لأ.)";
  return { content: (last || "") + note, steps, sources: [...sources], files, approvals: pending };
}

/* ------------------------------ السيرفر ------------------------------ */
function authOk(req) {
  const h = req.headers["authorization"] || "";
  const t = h.replace(/^Bearer\s+/i, "").trim();
  return t && t === CFG.token;
}

const MEM_DIR = path.join(ROOT, "data");
memory.DATA_DIR = MEM_DIR;

const server = http.createServer(async (req, res) => {
  const u = new URL(req.url, "http://localhost");
  const p = u.pathname;

  if (req.method === "OPTIONS") {
    res.writeHead(204, {
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Headers": "authorization,content-type",
      "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
      "Access-Control-Max-Age": "86400"
    });
    return res.end();
  }

  // فحص سريع من غير توكن
  if (p === "/health") {
    return json(res, 200, {
      ok: true, name: "peacock-mythos-agent", version: VERSION,
      model: CFG.model, modelBase: CFG.modelBase,
      tools: ["web_search", "read_page", "browse", "write_report"]
        .concat(["create_docx", "append_docx", "replace_docx", "create_pptx", "add_slide",
                 "create_xlsx", "set_cells", "create_pdf", "read_document", "zip", "unzip"])
        .concat(["memory_save", "memory_search", "memory_forget"])
        .concat(["set_reminder", "list_reminders", "cancel_reminder"])
        .concat(CFG.mail ? ["mail_search", "mail_read", "mail_draft", "mail_send"] : [])
        .concat(CFG.calendar ? ["calendar_list", "calendar_free", "calendar_create", "calendar_update", "calendar_delete"] : []),
      workspace: CFG.workspaceDir,
      chrome: findChrome() || null,
      mail: CFG.mail ? { enabled: true, address: CFG.mail.user } : { enabled: false },
      calendar: CFG.calendar ? { enabled: true, address: CFG.calendar.user, timezone: cal.TZ } : { enabled: false },
      needsToken: true
    });
  }

  if (!authOk(req)) {
    return json(res, 401, { error: { message: "التوكن مش صح. حط توكن السيرفر في خانة مفتاح API في التطبيق.", type: "auth" } });
  }

  try {
    if (p === "/v1/chat/completions" && req.method === "POST") {
      const body = await readBody(req);
      const messages = Array.isArray(body.messages) ? body.messages : [];
      log("chat ←", messages.length + " رسالة");
      const useAgent = body.peacock_agent !== false;
      const out = useAgent ? await agentLoop(messages) : { content: await callModel(messages), steps: [], sources: [], files: [], approvals: [] };
      return json(res, 200, {
        id: "pm-" + Date.now().toString(36),
        object: "chat.completion",
        created: Math.floor(Date.now() / 1000),
        model: CFG.model,
        choices: [{ index: 0, message: { role: "assistant", content: out.content }, finish_reason: "stop" }],
        peacock: {
          steps: out.steps, sources: out.sources, files: out.files,
          approvals: (out.approvals || []).map(publicApproval),
          version: VERSION
        }
      });
    }

    if (p === "/v1/models") {
      return json(res, 200, { object: "list", data: [{ id: CFG.model, object: "model" }] });
    }

    if (p === "/api/search" && req.method === "GET") {
      const q = u.searchParams.get("q") || "";
      if (!q) return json(res, 400, { error: { message: "محتاج q" } });
      const items = await webSearch(q, u.searchParams.get("limit"));
      return json(res, 200, { query: q, count: items.length, results: items });
    }

    if (p === "/api/read" && req.method === "GET") {
      const target = u.searchParams.get("url") || "";
      if (!/^https?:\/\//i.test(target)) return json(res, 400, { error: { message: "محتاج url يبدأ بـ http" } });
      const page = await readPage(target, u.searchParams.get("max"));
      return json(res, 200, page);
    }

    if (p === "/api/report" && req.method === "POST") {
      const body = await readBody(req);
      if (!body.markdown) return json(res, 400, { error: { message: "محتاج markdown" } });
      const file = writeReport(body.title, body.markdown);
      return json(res, 200, { ok: true, path: file });
    }

    if (p === "/api/memory" && req.method === "GET") {
      return json(res, 200, { items: memory.load(MEM_DIR) });
    }
    if (p.startsWith("/api/memory/") && req.method === "DELETE") {
      const id = p.slice("/api/memory/".length);
      try {
        const gone = memory.forget(MEM_DIR, id);
        return json(res, 200, { ok: true, forgot: gone.id });
      } catch (e) {
        return json(res, 404, { error: { message: e.message } });
      }
    }
    if (p === "/api/reminders" && req.method === "GET") {
      return json(res, 200, {
        items: reminders.upcoming(MEM_DIR, 50).map((i) => ({
          id: i.id, title: i.title, due: i.due, chatId: i.chatId,
          when: reminders.formatCairo(i.due),
        })),
        timezone: reminders.TZ,
        note: "التذكيرات بتشتغل والسيرفر شغال. الوصول لتطبيق مقفول محتاج إشعارات Firebase."
      });
    }
    if (p === "/api/reminders" && req.method === "POST") {
      const body = await readBody(req);
      try {
        const r = reminders.add(MEM_DIR, body);
        return json(res, 200, { ok: true, id: r.id, due: r.due, when: reminders.formatCairo(r.due) });
      } catch (e) {
        return json(res, 400, { error: { message: e.message } });
      }
    }
    if (p.startsWith("/api/reminders/") && req.method === "DELETE") {
      const id = p.slice("/api/reminders/".length);
      try {
        reminders.cancel(MEM_DIR, id);
        return json(res, 200, { ok: true });
      } catch (e) {
        return json(res, 404, { error: { message: e.message } });
      }
    }
    if (p === "/api/reminders/due" && req.method === "GET") {
      const due = reminders.takeDue(MEM_DIR);
      return json(res, 200, {
        items: due.map((i) => ({ id: i.id, title: i.title, due: i.due, chatId: i.chatId,
                                 when: reminders.formatCairo(i.due) }))
      });
    }
    if (p === "/api/files" && req.method === "GET") {
      return json(res, 200, { dir: CFG.workspaceDir, files: listWorkspaceFiles() });
    }

    // تنزيل ملف واحد من مجلد الشغل. مفيش مسارات بره المجلد، ومفيش config ولا mail.json.
    if (p === "/api/files/download" && req.method === "GET") {
      const wanted = u.searchParams.get("name") || "";
      const full = safeWorkspaceFile(wanted);
      if (!full) return json(res, 404, { error: { message: "الملف مش موجود في مجلد الشغل: " + wanted } });
      const stat = fs.statSync(full);
      const type = contentTypeFor(full);
      res.writeHead(200, {
        "Content-Type": type,
        "Content-Length": stat.size,
        "Content-Disposition": 'attachment; filename="' + encodeURIComponent(path.basename(full)) + '"',
        "Access-Control-Allow-Origin": "*",
        "Access-Control-Expose-Headers": "content-disposition,content-length"
      });
      return fs.createReadStream(full).pipe(res);
    }

    if (p === "/api/browse" && req.method === "POST") {
      const body = await readBody(req);
      const r = await browse(body.steps || []);
      return json(res, 200, r);
    }

    if (p === "/api/approvals" && req.method === "GET") {
      return json(res, 200, {
        approvals: [...approvals.values()].filter((a) => a.status === "pending").map(publicApproval)
      });
    }

    if (p.startsWith("/api/approvals/") && req.method === "POST") {
      const id = p.slice("/api/approvals/".length);
      const a = approvals.get(id);
      if (!a) return json(res, 404, { error: { message: "طلب الموافقة مش موجود (ممكن السيرفر اتقفل وفتح)" } });
      const body = await readBody(req);
      if (a.status !== "pending") return json(res, 200, { ok: true, status: a.status });
      if (body.decision !== "approve") {
        a.status = "denied";
        log("approval denied:", id);
        return json(res, 200, { ok: true, status: a.status });
      }
      a.status = "running";
      try {
        if (a.kind === "calendar_update") {
          const r = await cal.updateEvent(CFG.calendar, a.payload);
          a.status = "done";
          log("calendar updated:", r.summary);
          return json(res, 200, { ok: true, status: a.status, result: r });
        }
        if (a.kind === "calendar_delete") {
          const r = await cal.deleteEvent(CFG.calendar, a.payload.uid);
          a.status = "done";
          log("calendar deleted:", r.summary);
          return json(res, 200, { ok: true, status: a.status, result: r });
        }
        if (a.kind === "mail_send") {
          const r = await mail.sendMail(CFG.mail, { to: a.payload.to, subject: a.payload.subject, body: a.payload.body });
          a.status = "sent";
          a.result = { messageId: r.messageId, accepted: r.accepted };
          log("mail sent ->", a.payload.to);
          return json(res, 200, { ok: true, status: a.status, result: a.result });
        }
        a.status = "done";
        return json(res, 200, { ok: true, status: a.status });
      } catch (e) {
        a.status = "error";
        a.error = e.message;
        log("approval failed:", e.message);
        return json(res, 500, { error: { message: e.message } });
      }
    }

    return json(res, 404, { error: { message: "مفيش المسار ده: " + p } });
  } catch (e) {
    log("خطأ:", e.message);
    return json(res, e.status || 500, { error: { message: e.message } });
  }
});

server.listen(CFG.port, "0.0.0.0", () => {
  const line = "=".repeat(62);
  console.log("\n" + line);
  console.log("🦚  بيكوك ميثوس — سيرفر الوكيل شغال");
  console.log(line);
  console.log("  العنوان المحلي : http://localhost:" + CFG.port);
  console.log("  الموديل        : " + CFG.model + "  (" + CFG.modelBase + ")");
  console.log("  مجلد التقارير  : " + CFG.workspaceDir);
  console.log("  كروم/إيدج      : " + (findChrome() || "مش لاقيه — المتصفح مش هيشتغل"));
  console.log("  الإيميل        : " + (CFG.mail ? CFG.mail.user + " (قراءة/مسودات/إرسال بموافقة)" : "مقفول"));
  console.log("  الكالندر       : " + (CFG.calendar ? CFG.calendar.user + " (قراءة/إنشاء/تعديل ومسح بموافقة) — " + cal.TZ : "مقفول"));
  console.log("");
  console.log("  التوكن (ده اللي بيتحط في خانة مفتاح API في التطبيق):");
  console.log("  " + CFG.token);
  console.log("");
  console.log("  من التليفون لازم رابط https. في نافذة تانية شغّل:");
  console.log("     cloudflared tunnel --url http://localhost:" + CFG.port);
  console.log("  وبعدها في التطبيق: الإعدادات → عنوان السيرفر = https://….trycloudflare.com/v1");
  console.log(line + "\n");
});

process.on("SIGINT", () => {
  if (browserProc) { try { browserProc.kill(); } catch (e) {} }
  console.log("\nقفلت. سلام.");
  process.exit(0);
});
