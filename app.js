"use strict";
/* Peacock Mythos 2.0 — وكيل شخصي بالعربي المصري.
   كل الحالة على الجهاز (localStorage). مفيش سيرفر في النص. */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
const now = () => Date.now();
const uid = () => "x" + now().toString(36) + Math.random().toString(36).slice(2, 6);
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
const trunc = (s, n) => (String(s).length > n ? String(s).slice(0, n) + "…" : String(s));


/* هل احنا جوه تطبيق أندرويد (Capacitor) ولا في المتصفح؟ */
const Cap = window.Capacitor;
const isNative = !!(Cap && typeof Cap.isNativePlatform === "function" && Cap.isNativePlatform());
const NativeSR = isNative && Cap.Plugins && Cap.Plugins.SpeechRecognition ? Cap.Plugins.SpeechRecognition : null;
/* ---------------- state ---------------- */
const K = "pm.v2";
const DEFAULT_CFG = {
  baseUrl: "http://localhost:11434/v1",
  model: "llama3.1:8b",
  apiKey: "",
  system: "انت وكيل شخصي مصري. رد بالعربي المصري، باختصار ووضوح، وبطريقة ودودة.",
  speak: true
};
const ACTION_RULE =
  "\n\nقاعدة الموافقة: لو الطلب محتاج تصرف فلوس، أو تبعت حاجة لحد، أو تمسح حاجة — ما تنفذهاش ولا تدّعي إنك نفذتها. " +
  "اكتب في آخر ردك بلوك JSON كده بالظبط: {\"action\":\"اسم_الحاجة\",\"summary\":\"سطر واحد\",\"detail\":\"تفاصيل\"} " +
  "وسيب المستخدم هو اللي يوافق.";

function freshState() {
  return { cfg: Object.assign({}, DEFAULT_CFG), convs: [], activity: [], activeId: null, view: "chat" };
}
function loadState() {
  try {
    const v = JSON.parse(localStorage.getItem(K));
    if (v && typeof v === "object" && Array.isArray(v.convs)) {
      const s = Object.assign(freshState(), v);
      s.cfg = Object.assign({}, DEFAULT_CFG, v.cfg || {});
      if (!Array.isArray(s.activity)) s.activity = [];
      return s;
    }
  } catch (e) { /* أول تشغيل */ }
  return freshState();
}
let S = loadState();
let statusState = "";
const inflight = new Set();

function save() { try { localStorage.setItem(K, JSON.stringify(S)); } catch (e) {} }

function mainConv() {
  let c = S.convs.find((x) => x.kind === "main");
  if (!c) {
    c = { id: uid(), kind: "main", title: "المحادثة الرئيسية", messages: [], updated: now() };
    S.convs.unshift(c);
  }
  return c;
}
function activeConv() {
  const c = S.convs.find((x) => x.id === S.activeId);
  return c || mainConv();
}
function sideConvs() { return S.convs.filter((c) => c.kind === "side").sort((a, b) => b.updated - a.updated); }

/* ---------------- activity ---------------- */
function logAct(icon, text, status, convId, msgId) {
  S.activity.unshift({ id: uid(), ts: now(), icon, text, status: status || "", convId: convId || "", msgId: msgId || "" });
  if (S.activity.length > 300) S.activity.length = 300;
}
function pendingApprovals() {
  const out = [];
  S.convs.forEach((c) => c.messages.forEach((m) => {
    if (m.role === "approval" && m.ap && m.ap.status === "pending") out.push({ conv: c, msg: m });
  }));
  return out;
}

/* ---------------- toast ---------------- */
function toast(msg) {
  const t = $("#toast");
  t.textContent = msg; t.classList.add("show");
  clearTimeout(t._h);
  t._h = setTimeout(() => t.classList.remove("show"), 2600);
}

/* ---------------- views ---------------- */
const VIEWS = ["chat", "side", "activity", "connectors", "settings"];
function switchView(v) {
  S.view = v; save();
  VIEWS.forEach((name) => $("#view-" + name).classList.toggle("hidden", name !== v));
  $$("#tabs .tab").forEach((b) => b.classList.toggle("active", b.dataset.view === v));
  $("#composerWrap").classList.toggle("hidden", v !== "chat");
  $("#scroller").scrollTop = 0;
  if (v === "side") renderSide();
  if (v === "activity") renderActivity();
  if (v === "connectors") renderConnectors();
  if (v === "settings") fillSettings();
}
$$("#tabs .tab").forEach((b) => b.addEventListener("click", () => switchView(b.dataset.view)));

/* ---------------- chat rendering ---------------- */
function renderChat() {
  const conv = activeConv();
  const box = $("#msgs");
  box.innerHTML = "";
  $("#empty").classList.toggle("hidden", conv.messages.length > 0 || conv.kind === "side");
  $("#sideBanner").classList.toggle("hidden", conv.kind !== "side");
  if (conv.kind === "side") $("#sideBannerTitle").textContent = conv.title || "محادثة جانبية";

  conv.messages.forEach((m) => {
    if (m.role === "approval") { box.appendChild(approvalEl(conv, m)); return; }
    const row = document.createElement("div");
    row.className = "row " + (m.role === "user" ? "me" : "bot");
    const b = document.createElement("div");
    b.className = "bubble" + (m.role === "error" ? " err" : "");
    b.textContent = m.content;
    if (m.hint) {
      const h = document.createElement("span");
      h.className = "hint";
      h.innerHTML = m.hint;
      b.appendChild(h);
    }
    if (m.role === "user" && m.state === "waiting") {
      const p = document.createElement("span");
      p.className = "pend";
      p.innerHTML = "<i></i><i></i><i></i> في الطريق";
      b.appendChild(p);
    }
    if (m.meta) b.appendChild(metaEl(m.meta));
    row.appendChild(b);
    box.appendChild(row);
  });

  const n = inflight.size;
  const inf = $("#inflight");
  inf.classList.toggle("hidden", n === 0);
  if (n > 0) inf.innerHTML = '<i></i> ' + n + (n === 1 ? " رد في الطريق — تقدر تبعت كمان" : " ردود في الطريق — تقدر تبعت كمان");
  $("#hdrSub").textContent = conv.kind === "side" ? "محادثة جانبية" : (S.cfg.model || "وكيلك الشخصي");
  updateStatusPill();
  requestAnimationFrame(() => { const s = $("#scroller"); s.scrollTop = s.scrollHeight; });
}

/* خطوات الأدوات + المصادر + الملفات اللي رجعت من سيرفر الوكيل */
const TOOL_AR = {
  create_docx: "إنشاء ملف وورد",
  append_docx: "إضافة على وورد",
  replace_docx: "تعديل نص في وورد",
  create_pptx: "إنشاء عرض بوربوينت",
  add_slide: "إضافة شريحة",
  create_xlsx: "إنشاء ملف إكسل",
  set_cells: "تعديل خلايا إكسل",
  create_pdf: "إنشاء ملف PDF",
  read_document: "قراءة مستند",
  zip: "ضغط ملفات",
  unzip: "فك ضغط",
 web_search: "بحث في الويب", read_page: "قراءة صفحة", browse: "متصفح", write_report: "كتابة تقرير", mail_search: "بحث في الإيميل", mail_read: "قراءة رسالة", mail_draft: "كتابة مسودة", mail_send: "إرسال إيميل", calendar_list: "قراءة الكالندر", calendar_free: "أوقات فاضية", calendar_create: "إنشاء حدث", calendar_update: "تعديل حدث", calendar_delete: "مسح حدث" };
function metaEl(meta) {
  const box = document.createElement("div");
  box.className = "meta-block";
  const steps = meta.steps || [];
  if (steps.length) {
    const d = document.createElement("details");
    d.className = "steps";
    d.open = true;
    const sum = document.createElement("summary");
    sum.textContent = "الخطوات اللي عملها (" + steps.length + ")";
    d.appendChild(sum);
    steps.forEach((s, i) => {
      const el = document.createElement("div");
      el.className = "step " + (s.status === "ok" ? "ok" : s.status === "err" ? "err" : "run");
      const label = (TOOL_AR[s.tool] || s.tool) + (s.args && s.args.query ? " · " + s.args.query : "") +
        (s.args && s.args.url ? " · " + s.args.url : "");
      el.innerHTML = '<span class="sn">' + (i + 1) + '</span><span class="sl"></span>' +
        '<span class="ss">' + (s.status === "ok" ? "تم" : s.status === "err" ? "فشل" : "…") + "</span>";
      el.querySelector(".sl").textContent = label;
      if (s.summary) { const p = document.createElement("small"); p.textContent = s.summary; el.appendChild(p); }
      d.appendChild(el);
    });
    box.appendChild(d);
  }
  if (meta.sources && meta.sources.length) {
    const row = document.createElement("div");
    row.className = "src-row";
    row.innerHTML = '<span class="srclbl">المصادر:</span>';
    meta.sources.slice(0, 6).forEach((u) => {
      const a = document.createElement("a");
      a.href = u; a.target = "_blank"; a.rel = "noreferrer";
      try { a.textContent = new URL(u).hostname.replace(/^www\./, ""); } catch (e) { a.textContent = u.slice(0, 30); }
      row.appendChild(a);
    });
    box.appendChild(row);
  }
  if (meta.files && meta.files.length) {
    meta.files.forEach((f) => {
      const el = document.createElement("div");
      el.className = "file-row";
      el.innerHTML = '<span>📄</span><code></code>';
      el.querySelector("code").textContent = f;
      box.appendChild(el);
    });
  }
  if (meta.approvals && meta.approvals.length) {
    meta.approvals.forEach((a) => box.appendChild(serverApprovalEl(a)));
  }
  return box;
}

/* موافقة جاية من السيرفر: الإرسال ما بيحصلش غير لما تدوس */
function serverBase() {
  return (S.cfg.baseUrl || "").trim().replace(/\/+$/, "").replace(/\/v1$/, "");
}

function serverApprovalEl(a) {
  const el = document.createElement("div");
  el.className = "approval" + (a.status === "sent" ? " approved" : (a.status === "denied" || a.status === "error") ? " denied" : "");
  const top = a.status === "sent" ? "تم الإرسال بعد موافقتك"
    : a.status === "denied" ? "اترفض — مفيش حاجة اتنفذت"
    : a.status === "error" ? "فشل بعد الموافقة"
    : "موافقة مطلوبة";
  el.innerHTML = '<div class="ap-top">' + top + '</div><div class="ap-title"></div><div class="ap-detail"></div>';
  el.querySelector(".ap-title").textContent = a.title || "موافقة مطلوبة";
  el.querySelector(".ap-detail").textContent = a.detail || "";
  if (!a.status || a.status === "pending") {
    const acts = document.createElement("div");
    acts.className = "ap-actions";
    const ok = document.createElement("button");
    ok.className = "btn primary"; ok.textContent = "موافق";
    const no = document.createElement("button");
    no.className = "btn ghost"; no.textContent = "رفض";
    ok.addEventListener("click", () => decideServer(a, el, true));
    no.addEventListener("click", () => decideServer(a, el, false));
    acts.appendChild(ok); acts.appendChild(no);
    el.appendChild(acts);
  } else if (a.error) {
    const st = document.createElement("div");
    st.className = "ap-state";
    st.textContent = a.error;
    el.appendChild(st);
  }
  return el;
}

async function decideServer(a, el, yes) {
  const base = serverBase();
  if (!base) { toast("مفيش عنوان سيرفر"); return; }
  const acts = el.querySelector(".ap-actions");
  if (acts) {
    const w = document.createElement("div");
    w.className = "ap-state";
    w.textContent = "بشتغل…";
    acts.replaceWith(w);
  }
  try {
    const headers = { "Content-Type": "application/json" };
    if (S.cfg.apiKey) headers["Authorization"] = "Bearer " + S.cfg.apiKey;
    const r = await fetch(base + "/api/approvals/" + encodeURIComponent(a.id), {
      method: "POST", headers, body: JSON.stringify({ decision: yes ? "approve" : "deny" })
    });
    const d = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error((d && d.error && d.error.message) || ("كود " + r.status));
    a.status = yes ? (d.status === "sent" ? "sent" : "done") : "denied";
    logAct(yes ? "SENT" : "DENY", (yes ? "وافقت على إرسال إيميل: " : "رفضت إرسال إيميل: ") + (a.title || ""), yes ? "ok" : "", mainConv().id);
    save();
    el.replaceWith(serverApprovalEl(a));
    toast(yes ? "اتبعت" : "اترفض");
  } catch (e) {
    a.status = "error";
    a.error = e.message;
    logAct("ERR", "فشل تنفيذ الموافقة: " + e.message, "err", mainConv().id);
    save();
    el.replaceWith(serverApprovalEl(a));
  }
}

function approvalEl(conv, m) {
  const ap = m.ap;
  const el = document.createElement("div");
  el.className = "approval " + (ap.status === "approved" ? "approved" : ap.status === "denied" ? "denied" : "");
  const top = ap.status === "approved" ? "✅ تمت الموافقة" : ap.status === "denied" ? "🚫 اترفض" : "✋ موافقة مطلوبة";
  el.innerHTML =
    '<div class="ap-top">' + top + "</div>" +
    '<div class="ap-title">' + esc(ap.title) + "</div>" +
    '<div class="ap-detail">' + esc(ap.detail) + "</div>";
  if (ap.status === "pending") {
    const acts = document.createElement("div");
    acts.className = "ap-actions";
    const ok = document.createElement("button");
    ok.className = "btn primary"; ok.textContent = "موافق";
    const no = document.createElement("button");
    no.className = "btn ghost"; no.textContent = "رفض";
    ok.addEventListener("click", () => decide(conv, m, true));
    no.addEventListener("click", () => decide(conv, m, false));
    acts.appendChild(ok); acts.appendChild(no);
    el.appendChild(acts);
  } else {
    const st = document.createElement("div");
    st.className = "ap-state";
    st.textContent = ap.status === "approved" ? "اتنفذت بعد موافقتك." : "مفيش حاجة اتنفذت.";
    el.appendChild(st);
  }
  return el;
}

function decide(conv, m, yes) {
  if (!m.ap || m.ap.status !== "pending") return;
  m.ap.status = yes ? "approved" : "denied";
  m.ap.decidedAt = now();
  const rec = S.activity.find((a) => a.msgId === m.id && a.status === "wait");
  if (rec) { rec.status = yes ? "ok" : "err"; rec.text = rec.text + (yes ? " — اتوافق عليها" : " — اترفضت"); }
  logAct(yes ? "✅" : "🚫", (yes ? "وافقت على: " : "رفضت: ") + m.ap.title, yes ? "ok" : "", conv.id, m.id);
  if (yes && m.ap.kind === "delete") {
    const target = S.convs.find((c) => c.id === m.ap.payload);
    if (target && target.kind === "side") {
      S.convs = S.convs.filter((c) => c.id !== target.id);
      if (S.activeId === target.id) S.activeId = mainConv().id;
      logAct("🗑", "اتمسحت محادثة جانبية: " + (target.title || ""), "ok", conv.id);
    }
  } else if (yes && m.ap.kind === "clearActivity") {
    S.activity = [];
    logAct("🧹", "اتمسح سجل النشاط بعد موافقتك", "ok", conv.id);
  } else if (yes && m.ap.kind === "external") {
    const note = {
      id: uid(), role: "assistant", ts: now(),
      content: "الموافقة اتسجلت. بس التنفيذ نفسه مش متوصل بأي خدمة من التطبيق ده — مفيش حاجة اتبعتت ولا اتدفعت ولا اتمسحت برة."
    };
    conv.messages.push(note);
    logAct("ℹ️", "الموافقة اتسجلت، والتنفيذ مش متوصل بأي خدمة", "", conv.id, note.id);
  }
  save(); renderAll();
}

/* ---------------- sending (not turn-by-turn) ---------------- */
function endpoint() {
  let u = (S.cfg.baseUrl || "").trim().replace(/\/+$/, "");
  if (!u) return "";
  if (!/^https?:\/\//i.test(u)) u = "http://" + u;
  if (!/\/v1$/.test(u) && !/\/v1\//.test(u)) u += "/v1";
  return u + "/chat/completions";
}
function mixedBlocked(url) {
  return location.protocol === "https:" && /^http:\/\//i.test(url) &&
    !/^http:\/\/(localhost|127\.0\.0\.1|\[::1\])/i.test(url);
}

function sendMessage(text) {
  const conv = activeConv();
  const um = { id: uid(), role: "user", content: text, ts: now(), state: "waiting" };
  conv.messages.push(um);
  if (conv.kind === "side" && (!conv.title || conv.title === "محادثة جانبية")) conv.title = trunc(text, 34);
  conv.updated = now();
  logAct("✉️", "بعت رسالة: " + trunc(text, 60), "", conv.id, um.id);
  inflight.add(um.id);
  save(); renderAll();
  runRequest(conv, um);
}

async function runRequest(conv, um) {
  const url = endpoint();
  const fail = (title, hint) => {
    um.state = "done";
    conv.messages.push({ id: uid(), role: "error", content: title, hint: hint || "", ts: now() });
    logAct("⚠️", "فشل: " + title, "err", conv.id, um.id);
    save(); renderAll();
  };
  if (!url) {
    inflight.delete(um.id);
    return fail("مش عارف أبعت لمين — مفيش عنوان سيرفر.",
      "افتح تبويب الإعدادات وحط عنوان السيرفر واسم الموديل.");
  }
  if (mixedBlocked(url)) {
    inflight.delete(um.id);
    return fail("المتصفح بيرفض يبعت لسيرفر http من صفحة https.",
      "العنوان <code>" + esc(url.replace(/\/chat\/completions$/, "")) + "</code> شغال على http، والصفحة https. " +
      "شغّل <code>cloudflared tunnel --url http://localhost:11434</code> وحط الرابط الـ https في الإعدادات.");
  }

  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 180000);
  try {
    const headers = { "Content-Type": "application/json" };
    if (S.cfg.apiKey) headers["Authorization"] = "Bearer " + S.cfg.apiKey;
    const body = { model: S.cfg.model || "llama3.1:8b", stream: false, messages: buildMessages(conv, um.id) };
    const res = await fetch(url, { method: "POST", headers, body: JSON.stringify(body), signal: ctrl.signal });
    const raw = await res.text();
    clearTimeout(timer);
    if (!res.ok) {
      statusState = "bad";
      let extra = "";
      if (res.status === 404) extra = "السيرفر رد ٤٠٤ — غالباً اسم الموديل مش موجود عنده، أو المسار مش <code>/v1</code>.";
      else if (res.status === 401 || res.status === 403) extra = "السيرفر رفض المفتاح — راجع مفتاح API.";
      else if (res.status >= 500) extra = "السيرفر نفسه وقع في مشكلة.";
      inflight.delete(um.id);
      return fail("السيرفر رد بكود " + res.status + ".", extra + (raw ? "<br><code>" + esc(raw.slice(0, 200)) + "</code>" : ""));
    }
    let data;
    try { data = JSON.parse(raw); } catch (e) {
      inflight.delete(um.id);
      return fail("رد السيرفر مش مفهوم (مش JSON).", "أول جزء من الرد: <code>" + esc(raw.slice(0, 160)) + "</code>");
    }
    const msg = data && data.choices && data.choices[0] && data.choices[0].message;
    const content = (msg && typeof msg.content === "string" ? msg.content : "").trim();
    if (!content) {
      inflight.delete(um.id);
      return fail("السيرفر رد فاضي.", "الموديل ما كتبش حاجة. جرّب تاني أو غيّر الموديل.");
    }
    statusState = "ok";
    um.state = "done";
    const am = { id: uid(), role: "assistant", content: content, ts: now() };
    const pk = data.peacock;
    if (pk && ((pk.steps && pk.steps.length) || (pk.sources && pk.sources.length) || (pk.files && pk.files.length) || (pk.approvals && pk.approvals.length))) {
      am.meta = { steps: pk.steps || [], sources: pk.sources || [], files: pk.files || [], approvals: pk.approvals || [] };
      if (pk.steps && pk.steps.length) {
        logAct("🧰", "خطوات الوكيل: " + pk.steps.map((s) => TOOL_AR[s.tool] || s.tool).join(" ← "), "ok", conv.id, am.id);
      }
      if (pk.files && pk.files.length) logAct("📄", "كتب ملف: " + pk.files[0], "ok", conv.id, am.id);
    }
    conv.messages.push(am);
    conv.updated = now();
    logAct("🤖", "رد الوكيل: " + trunc(content, 70), "ok", conv.id, am.id);
    extractAction(conv, am);
    inflight.delete(um.id);
    save(); renderAll();
    speakOut(content);
  } catch (err) {
    clearTimeout(timer);
    inflight.delete(um.id);
    statusState = "bad";
    if (err && err.name === "AbortError") {
      return fail("السيرفر أخد وقت طويل من غير رد (٣ دقايق).",
        "الموديل ممكن يكون بيتحمّل أول مرة. جرّب تاني، ولو فضل كده اتأكد إن اللابتوب مش مشغول.");
    }
    return fail("مش قادر أوصل للسيرفر أصلاً.",
      "اتأكد من: اللابتوب مفتوح وشغال — <code>ollama serve</code> شغال — العنوان صح (<code>" + esc(S.cfg.baseUrl || "") + "</code>) — " +
      "التليفون واللابتوب على نفس الواي فاي — و <code>OLLAMA_ORIGINS=* ollama serve</code>.");
  }
}

function buildMessages(conv, uptoId) {
  const sys = (S.cfg.system || "") + ACTION_RULE;
  const out = [{ role: "system", content: sys }];
  if (conv.kind === "side") {
    const main = mainConv();
    const recent = main.messages.filter((m) => m.role === "user" || m.role === "assistant").slice(-6);
    if (recent.length) {
      out.push({ role: "system", content: "ده آخر كلام في المحادثة الرئيسية، خليه في دماغك:\n" +
        recent.map((m) => (m.role === "user" ? "المستخدم: " : "الوكيل: ") + m.content).join("\n") });
    }
  }
  const list = conv.messages.filter((m) => m.role === "user" || m.role === "assistant");
  const idx = list.findIndex((m) => m.id === uptoId);
  const upto = idx >= 0 ? list.slice(0, idx + 1) : list;
  upto.forEach((m) => out.push({ role: m.role, content: m.content }));
  return out;
}

/* ---------------- approvals from the model ---------------- */
function extractAction(conv, am) {
  const m = am.content.match(/\{[\s\S]*?"action"[\s\S]*?\}/);
  if (!m) return;
  let obj = null;
  try { obj = JSON.parse(m[0]); } catch (e) { return; }
  if (!obj || !obj.action) return;
  am.content = am.content.replace(m[0], "").trim() || "عايز أعمل حاجة محتاجة موافقتك.";
  const ap = {
    id: uid(), role: "approval", ts: now(),
    ap: {
      status: "pending", kind: "external", action: obj.action,
      title: obj.summary || obj.action,
      detail: (obj.detail ? obj.detail + " — " : "") + "الوكيل بيطلب موافقتك قبل أي تصرف أو إرسال أو مسح."
    }
  };
  conv.messages.push(ap);
  logAct("✋", "موافقة مطلوبة: " + (obj.summary || obj.action), "wait", conv.id, ap.id);
}

function requestApproval(kind, title, detail, payload) {
  const conv = mainConv();
  const ap = { id: uid(), role: "approval", ts: now(), ap: { status: "pending", kind, title, detail, payload: payload || "" } };
  conv.messages.push(ap);
  conv.updated = now();
  S.activeId = conv.id;
  logAct("✋", "موافقة مطلوبة: " + title, "wait", conv.id, ap.id);
  save(); switchView("chat"); renderAll();
}

/* ---------------- side chats ---------------- */
function newSideChat() {
  const c = { id: uid(), kind: "side", title: "محادثة جانبية", messages: [], updated: now() };
  S.convs.push(c);
  S.activeId = c.id;
  logAct("🗂", "بدأت محادثة جانبية", "", c.id);
  save(); switchView("chat"); renderAll();
}
function openConv(id) {
  S.activeId = id; save(); switchView("chat"); renderAll();
}
function renderSide() {
  const box = $("#sideList");
  box.innerHTML = "";
  const list = sideConvs();
  if (!list.length) {
    box.innerHTML = '<div class="foot" style="padding:26px 0">مفيش محادثات جانبية لسه. دوس «＋ جديدة».</div>';
    return;
  }
  list.forEach((c) => {
    const el = document.createElement("div");
    el.className = "card" + (c.id === S.activeId ? " active" : "");
    const d = new Date(c.updated);
    const last = [...c.messages].reverse().find((m) => m.role === "user" || m.role === "assistant");
    el.innerHTML =
      '<div class="ic">🗂</div><div class="t"><b></b><small></small></div><button class="del" title="امسح">🗑</button>';
    el.querySelector("b").textContent = c.title || "محادثة جانبية";
    el.querySelector("small").textContent =
      d.toLocaleDateString("ar-EG", { day: "numeric", month: "short" }) + " · " +
      (last ? trunc(last.content, 34) : "فاضية");
    el.addEventListener("click", (ev) => {
      if (ev.target.closest(".del")) {
        requestApproval("delete", "مسح المحادثة الجانبية «" + (c.title || "") + "»؟",
          "المحادثة كلها هتتمسح من التليفون، ومش هترجع تاني.", c.id);
        return;
      }
      openConv(c.id);
    });
    box.appendChild(el);
  });
}
$("#btnNewSide").addEventListener("click", newSideChat);
$("#btnBackToSide").addEventListener("click", () => { S.activeId = mainConv().id; save(); switchView("side"); });

/* ---------------- activity view ---------------- */
function renderActivity() {
  const box = $("#activityList");
  box.innerHTML = "";
  const pend = pendingApprovals();
  if (pend.length) {
    const el = document.createElement("div");
    el.className = "act-pending";
    el.innerHTML = "<b>✋ مستني موافقتك: " + pend.length + "</b><div style=\"font-size:12px;color:#d9cba8;margin-top:6px\">" +
      esc(pend[0].msg.ap.title) + "</div>";
    const b = document.createElement("button");
    b.className = "btn primary";
    b.textContent = "روح للموافقة";
    b.addEventListener("click", () => openConv(pend[0].conv.id));
    el.appendChild(b);
    box.appendChild(el);
  }
  if (!S.activity.length) {
    box.innerHTML += '<div class="foot" style="padding:26px 0">مفيش نشاط لسه.</div>';
    return;
  }
  S.activity.forEach((a) => {
    const el = document.createElement("div");
    el.className = "act";
    const d = new Date(a.ts);
    el.innerHTML = '<div class="ai">' + a.icon + '</div><div class="at"><b></b><small></small></div><div class="ab"></div>';
    el.querySelector("b").textContent = a.text;
    el.querySelector("small").textContent = d.toLocaleDateString("ar-EG", { day: "numeric", month: "short" }) +
      " · " + d.toLocaleTimeString("ar-EG", { hour: "2-digit", minute: "2-digit" });
    const ab = el.querySelector(".ab");
    if (a.status === "wait") { ab.innerHTML = '<span class="tag wait">مستني</span>'; }
    else if (a.status === "ok") { ab.innerHTML = '<span class="tag ok">تم</span>'; }
    else if (a.status === "err") { ab.innerHTML = '<span class="tag err">فشل</span>'; }
    box.appendChild(el);
  });
}
$("#btnClearActivity").addEventListener("click", () => {
  if (!S.activity.length) return toast("السجل فاضي أصلاً");
  requestApproval("clearActivity", "مسح سجل النشاط؟", "كل السطور اللي في التبويب ده هتتمسح. الموافقة دي بنفسها هتتسجل.");
});

/* ---------------- connectors ---------------- */
function connectorRows() {
  const modelOk = statusState === "ok";
  return [
    { ic: "🧠", name: "الموديل (سيرفرك)", ok: modelOk, state: modelOk ? "متوصل" : "مش متأكد",
      desc: modelOk ? "السيرفر رد على آخر تجربة — ده الربط الحقيقي الوحيد الشغال."
                    : "التطبيق بيبعت للموديل اللي في الإعدادات. جرّب «اختبر الاتصال» عشان نتأكد." },
    { ic: "🖥", name: "سيرفر الوكيل (لابتوبك)", ok: !!S.agentOnline, state: S.agentOnline ? "متوصل" : "مش متوصل",
      desc: S.agentOnline ? "السيرفر رد على /health — الأدوات شغالة: بحث، قراءة صفحات، متصفح، تقارير."
        : "لو شغّلت سيرفر الوكيل على اللابتوب وحطيت رابطه في الإعدادات، هنا هيبقى متوصل وتقدر تستخدم البحث والمتصفح والتقارير." },
    { ic: "📅", name: "التقويم", ok: false, state: "مش متوصل",
      desc: "محتاج ربط بحساب جوجل أو آبل، وده بيحتاج سيرفر بيحفظ مفاتيح الوصول. التطبيق ده مفيش فيه السيرفر ده، فمش هقولك متوصل." },
    { ic: "✉️", name: "الإيميل", ok: false, state: "مش متوصل",
      desc: "نفس السبب: قراءة أو إرسال إيميل محتاج ربط OAuth وموافقتك على حسابك، وده مش موجود هنا لسه." },
    { ic: "📁", name: "الملفات والتخزين", ok: false, state: "مش متوصل",
      desc: "مفيش وصول لملفاتك من المتصفح من غير ربط. الملفات بتفضل على تليفونك." },
    { ic: "❤️", name: "الصحة واللياقة", ok: false, state: "مش متوصل",
      desc: "بيانات الصحة بتتقرأ من تطبيق بياخد إذن من النظام. التطبيق ده PWA في المتصفح، مش عنده الوصول ده." },
    { ic: "💚", name: "واتساب", ok: false, state: "مش متوصل",
      desc: "الوكيل مش بيقرا ولا بيبعت واتساب من هنا. لو عايز ده، الطريق إنه يتربط بسيرفر بوت (زي بيكوك) مش من المتصفح." }
  ];
}
function renderConnectors() {
  const box = $("#connectorList");
  box.innerHTML = "";
  connectorRows().forEach((r) => {
    const el = document.createElement("div");
    el.className = "conn";
    el.innerHTML = '<div class="ic">' + r.ic + '</div><div class="t"><b></b><p></p></div><span class="tag ' +
      (r.ok ? "ok" : "err") + '">' + esc(r.state) + "</span>";
    el.querySelector("b").textContent = r.name;
    el.querySelector("p").textContent = r.desc;
    box.appendChild(el);
  });
}

/* ---------------- status ---------------- */
function updateStatusPill() {
  const p = $("#statusPill"), t = $("#statusText");
  p.classList.remove("ok", "bad");
  if (statusState === "ok") { p.classList.add("ok"); t.textContent = "متصل"; }
  else if (statusState === "bad") { p.classList.add("bad"); t.textContent = "مش واصل"; }
  else { t.textContent = "لسه متجرب"; }
}
function updateBadge() {
  const n = pendingApprovals().length;
  const b = $("#actBadge");
  b.classList.toggle("hidden", n === 0);
  b.textContent = String(n);
}

/* ---------------- render all ---------------- */
function renderAll() {
  renderChat();
  if (S.view === "side") renderSide();
  if (S.view === "activity") renderActivity();
  if (S.view === "connectors") renderConnectors();
  updateBadge();
}

/* ---------------- speaking ---------------- */
let voices = [];
function loadVoices() { try { voices = speechSynthesis.getVoices() || []; } catch (e) { voices = []; } }
if ("speechSynthesis" in window) { loadVoices(); speechSynthesis.onvoiceschanged = loadVoices; }
function speakOut(text) {
  if (!S.cfg.speak || !("speechSynthesis" in window)) return;
  try {
    speechSynthesis.cancel();
    const u = new SpeechSynthesisUtterance(String(text).replace(/[*_`#>{}]/g, "").slice(0, 600));
    u.lang = "ar-EG";
    const ar = voices.find((v) => /^ar/i.test(v.lang));
    if (ar) u.voice = ar;
    speechSynthesis.speak(u);
  } catch (e) {}
}
function refreshSpeakBtn() { $("#btnSpeak").textContent = S.cfg.speak ? "🔊" : "🔇"; }
$("#btnSpeak").addEventListener("click", () => {
  S.cfg.speak = !S.cfg.speak; save(); refreshSpeakBtn();
  if (!S.cfg.speak && "speechSynthesis" in window) speechSynthesis.cancel();
  toast(S.cfg.speak ? "الصوت شغال" : "الصوت مقفول");
});

/* ---------------- microphone ---------------- */
const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
let rec = null, listening = false;
function setupNativeMic(btn) {
  let listening = false;
  const setUI = (on) => { listening = on; btn.classList.toggle("rec", on); btn.textContent = on ? "⏹" : "🎙️"; };
  btn.addEventListener("click", async () => {
    if (listening) { try { await NativeSR.stop(); } catch (e) {} setUI(false); return; }
    try {
      const perm = await NativeSR.requestPermissions();
      const st = perm && (perm.speechRecognition || perm.permission);
      if (st && st !== "granted") { toast("لازم تسمح للميكروفون والتعرّف على الكلام"); return; }
    } catch (e) { /* بعض الأجهزة مش بتسأل */ }
    try {
      const av = await NativeSR.available();
      if (av && av.available === false) { toast("التعرّف على الكلام مش متاح على الجهاز ده"); return; }
    } catch (e) {}
    try { await NativeSR.removeAllListeners(); } catch (e) {}
    try {
      await NativeSR.addListener("partialResults", (data) => {
        const m = (data && data.matches && data.matches[0]) || "";
        if (m) { input.value = m; autoGrow(); refreshSend(); }
      });
      await NativeSR.addListener("listeningState", (data) => {
        if (data && data.status === "stopped") setUI(false);
      });
    } catch (e) {}
    setUI(true);
    try {
      await NativeSR.start({ language: "ar-EG", maxResults: 1, partialResults: true, popup: false });
    } catch (e) {
      setUI(false);
      toast("المايك مش راضي يشتغل: " + ((e && e.message) || ""));
    }
  });
}

function setupMic() {
  const btn = $("#mic");
  if (NativeSR) { setupNativeMic(btn); return; }
  if (!SR) {
    btn.addEventListener("click", () => toast("المتصفح ده مش بيدعم الكلام — اكتب بدل ما تتكلم"));
    return;
  }
  rec = new SR();
  rec.lang = "ar-EG"; rec.interimResults = true; rec.continuous = false;
  rec.onstart = () => { listening = true; btn.classList.add("rec"); btn.textContent = "⏹"; };
  rec.onend = () => { listening = false; btn.classList.remove("rec"); btn.textContent = "🎙️"; };
  rec.onerror = (e) => {
    listening = false; btn.classList.remove("rec"); btn.textContent = "🎙️";
    if (e.error === "not-allowed" || e.error === "service-not-allowed") toast("لازم تسمح للمتصفح بالمايك");
    else if (e.error === "no-speech") toast("مسمعتش حاجة — جرّب تاني");
    else if (e.error === "network") toast("تحويل الكلام محتاج نت — جرّب تاني");
    else toast("المايك وقع: " + e.error);
  };
  rec.onresult = (ev) => {
    let fin = "", interim = "";
    for (let i = ev.resultIndex; i < ev.results.length; i++) {
      const t = ev.results[i][0].transcript;
      if (ev.results[i].isFinal) fin += t; else interim += t;
    }
    const inp = $("#input");
    if (fin) { inp.value = (inp.value ? inp.value + " " : "") + fin.trim(); autoGrow(); refreshSend(); }
    else if (interim) inp.placeholder = interim;
  };
  btn.addEventListener("click", () => {
    if (listening) { try { rec.stop(); } catch (e) {} return; }
    try { rec.start(); } catch (e) { toast("المايك مش راضي يشتغل — جرّب تاني"); }
  });
}

/* ---------------- composer ---------------- */
const input = $("#input");
function autoGrow() { input.style.height = "auto"; input.style.height = Math.min(input.scrollHeight, 110) + "px"; }
function refreshSend() { $("#send").disabled = !input.value.trim(); }
input.addEventListener("input", () => { autoGrow(); refreshSend(); });
input.addEventListener("keydown", (e) => {
  if (e.key === "Enter" && !e.shiftKey && window.innerWidth > 720) { e.preventDefault(); submit(); }
});
$("#send").addEventListener("click", submit);
function submit() {
  const text = input.value.trim();
  if (!text) return;
  input.value = ""; autoGrow(); refreshSend();
  sendMessage(text);
  input.focus();
}
$$(".chip").forEach((ch) => ch.addEventListener("click", () => {
  input.value = ch.dataset.fill; autoGrow(); refreshSend(); input.focus();
}));

/* ---------------- settings ---------------- */
function fillSettings() {
  $("#fBase").value = S.cfg.baseUrl || "";
  $("#fModel").value = S.cfg.model || "";
  $("#fKey").value = S.cfg.apiKey || "";
  $("#fSys").value = S.cfg.system || "";
  $("#tSpeak").classList.toggle("on", !!S.cfg.speak);
  $("#testOut").classList.add("hidden");
  checkHttpsWarn();
}
function checkHttpsWarn() {
  const v = $("#fBase").value.trim();
  const show = location.protocol === "https:" && /^http:\/\//i.test(v) &&
    !/^http:\/\/(localhost|127\.0\.0\.1|\[::1\])/i.test(v);
  $("#httpsWarn").classList.toggle("hidden", !show);
}
$("#fBase").addEventListener("input", checkHttpsWarn);
$("#tSpeak").addEventListener("click", () => {
  S.cfg.speak = !S.cfg.speak; save();
  $("#tSpeak").classList.toggle("on", S.cfg.speak); refreshSpeakBtn();
});
$("#btnSave").addEventListener("click", () => {
  S.cfg.baseUrl = $("#fBase").value.trim();
  S.cfg.model = $("#fModel").value.trim();
  S.cfg.apiKey = $("#fKey").value.trim();
  S.cfg.system = $("#fSys").value.trim();
  statusState = ""; save();
  logAct("⚙️", "اتحفظت الإعدادات (الموديل: " + (S.cfg.model || "—") + ")", "", mainConv().id);
  renderAll(); toast("اتحفظ");
});
$("#btnReset").addEventListener("click", () => {
  S.cfg = Object.assign({}, DEFAULT_CFG); save(); fillSettings(); toast("رجع للإعدادات الأصلية");
});
$("#btnTest").addEventListener("click", async () => {
  const out = $("#testOut");
  out.classList.remove("hidden", "ok", "bad");
  out.textContent = "بجرب أوصل...";
  const base = $("#fBase").value.trim().replace(/\/+$/, "").replace(/\/v1$/, "");
  const url = (base || "http://localhost:11434") + "/v1/models";
  if (mixedBlocked(url)) {
    out.classList.add("bad");
    out.innerHTML = "المتصفح مش هيسمح بالطلب ده: الصفحة https والسيرفر http. استخدم رابط https (تانيول) أو جرّب من الكمبيوتر.";
    return;
  }
  try {
    const headers = {};
    if ($("#fKey").value.trim()) headers["Authorization"] = "Bearer " + $("#fKey").value.trim();
    const ctrl = new AbortController();
    const t = setTimeout(() => ctrl.abort(), 15000);
    const r = await fetch(url, { headers, signal: ctrl.signal });
    clearTimeout(t);
    if (!r.ok) throw new Error("HTTP " + r.status);
    const d = await r.json();
    const list = (d.data || d.models || []).map((m) => m.id || m.name).filter(Boolean);
    statusState = "ok"; updateStatusPill();
    // هل ده سيرفر وكيل (فيه أدوات) ولا موديل مباشر؟
    let agentLine = "";
    try {
      const hb = await fetch(base.replace(/\/v1$/, "") + "/health");
      if (hb.ok) {
        const hj = await hb.json();
        S.agentOnline = !!hj.ok;
        if (hj.tools && hj.tools.length) {
          agentLine = "<br>وده <b>سيرفر وكيل</b> — الأدوات: " + hj.tools.join("، ") +
            (hj.workspace ? "<br>مجلد التقارير: <code>" + esc(hj.workspace) + "</code>" : "");
        }
      } else { S.agentOnline = false; }
    } catch (e) { S.agentOnline = false; }
    save(); renderConnectors();
    logAct("🔌", "اختبار الاتصال نجح" + (list.length ? " — موديلات: " + list.slice(0, 3).join(", ") : ""), "ok", mainConv().id);
    out.classList.add("ok");
    out.innerHTML = (list.length
      ? "تمام، السيرفر رد. الموديلات اللي عنده:<br><code>" + list.slice(0, 12).map(esc).join("<br>") + "</code>"
      : "تمام، السيرفر رد بس مش قال الموديلات.") + agentLine;
  } catch (e) {
    statusState = "bad"; updateStatusPill();
    logAct("🔌", "اختبار الاتصال فشل", "err", mainConv().id);
    out.classList.add("bad");
    out.innerHTML = "مش قادر أوصل. اتأكد إن السيرفر شغال على <code>" + esc(url) + "</code> وإن اللابتوب مفتوح.";
  }
  save(); renderConnectors();
});

/* ---------------- install ---------------- */
let installEvt = null;
window.addEventListener("beforeinstallprompt", (e) => {
  e.preventDefault(); installEvt = e;
  const u = $("#underLine");
  u.innerHTML = '<button class="chip" id="btnInstall">ثبّت التطبيق على الشاشة</button>';
  $("#btnInstall").addEventListener("click", async () => {
    if (!installEvt) return;
    installEvt.prompt();
    await installEvt.userChoice;
    installEvt = null;
    u.textContent = "مفيش فلوس لأي شركة — الموديل بتاعك انت";
  });
});

/* ---------------- service worker ---------------- */
if ("serviceWorker" in navigator && !isNative) {
  window.addEventListener("load", () => navigator.serviceWorker.register("./sw.js").catch(() => {}));
}

/* ---------------- boot ---------------- */
mainConv();
if (!S.activeId) S.activeId = mainConv().id;
refreshSpeakBtn();
setupMic();
switchView(S.view || "chat");
renderAll();
refreshSend();
