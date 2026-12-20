/* =========================================================================
   mail.js — أدوات الإيميل لسيرفر بيكوك ميثوس
   قراءة وبحث وصياغة مسودة وإرسال (الإرسال بيعدي على موافقة المستخدم).
   بيانات الدخول بتتقرا من mail.json جانب السيرفر — مش من الكود ولا من الريبو.
   ========================================================================= */
"use strict";

const fs = require("fs");
const path = require("path");
const { ImapFlow } = require("imapflow");
const nodemailer = require("nodemailer");
const { simpleParser } = require("mailparser");
const MailComposer = require("nodemailer/lib/mail-composer");

const MAIL_FILE = "mail.json";

function mailConfigPath(dir) {
  return path.join(dir, MAIL_FILE);
}

function loadMailConfig(dir) {
  const p = mailConfigPath(dir);
  if (!fs.existsSync(p)) return null;
  let raw;
  try {
    raw = JSON.parse(fs.readFileSync(p, "utf8"));
  } catch (e) {
    const err = new Error("mail.json فيه غلط في الصيغة: " + e.message);
    err.code = "MAIL_CONFIG_BAD";
    throw err;
  }
  const user = String(raw.user || "").trim();
  const pass = String(raw.pass || "").replace(/\s+/g, "");
  if (!user || !pass) {
    const err = new Error("mail.json ناقص: لازم user (الإيميل) و pass (app password)");
    err.code = "MAIL_CONFIG_BAD";
    throw err;
  }
  return {
    user,
    pass,
    imapHost: raw.imapHost || "imap.gmail.com",
    imapPort: Number(raw.imapPort || 993),
    smtpHost: raw.smtpHost || "smtp.gmail.com",
    smtpPort: Number(raw.smtpPort || 465)
  };
}

function makeClient(cfg) {
  return new ImapFlow({
    host: cfg.imapHost,
    port: cfg.imapPort,
    secure: true,
    auth: { user: cfg.user, pass: cfg.pass },
    logger: false,
    tls: { rejectUnauthorized: true }
  });
}

function friendly(err) {
  const m = String((err && err.message) || err);
  if (/AUTHENTICATIONFAILED|Invalid credentials|LOGIN failed/i.test(m)) {
    return new Error("الإيميل رفض كلمة السر (app password). غالباً اتلغت أو الحساب مفيهوش 2FA شغال. اعمل app password جديد وحطه في mail.json.");
  }
  if (/ETIMEDOUT|ENOTFOUND|ECONNREFUSED/i.test(m)) {
    return new Error("مش قادر أوصل لسيرفر الإيميل — اتأكد من النت ومن إن الشبكة مش بتمنع IMAP.");
  }
  return new Error("الإيميل رجع خطأ: " + m);
}

async function withClient(cfg, fn) {
  const client = makeClient(cfg);
  try {
    await client.connect();
  } catch (e) {
    throw friendly(e);
  }
  try {
    return await fn(client);
  } catch (e) {
    throw friendly(e);
  } finally {
    try { await client.logout(); } catch (e) { /* خلاص */ }
  }
}

function clean(s, n) {
  return String(s || "").replace(/\s+/g, " ").trim().slice(0, n);
}

/* ------------------------------ بحث ------------------------------ */
async function searchMail(cfg, query, limit) {
  const n = Math.max(1, Math.min(25, Number(limit) || 10));
  const q = String(query || "").trim();
  if (!q) throw new Error("محتاج كلمة بحث");
  return withClient(cfg, async (client) => {
    const lock = await client.getMailboxLock("INBOX");
    try {
      let uids = [];
      try {
        uids = await client.search({ gmraw: q }, { uid: true });
      } catch (e) {
        uids = await client.search({ or: [{ subject: q }, { from: q }, { body: q }] }, { uid: true });
      }
      if (!uids || !uids.length) return [];
      const take = uids.slice(-n).reverse();
      const out = [];
      for await (const msg of client.fetch(take, { uid: true, envelope: true, source: true }, { uid: true })) {
        let text = "";
        try {
          const p = await simpleParser(msg.source);
          text = clean(p.text || (p.html ? String(p.html).replace(/<[^>]+>/g, " ") : ""), 240);
        } catch (e) { /* لو مش قادر أقرا، أمشي */ }
        const env = msg.envelope || {};
        const from = env.from && env.from[0] ? (env.from[0].name ? env.from[0].name + " <" + env.from[0].address + ">" : env.from[0].address) : "";
        out.push({
          uid: msg.uid,
          from,
          subject: env.subject || "(بدون عنوان)",
          date: env.date ? new Date(env.date).toISOString() : "",
          snippet: text
        });
      }
      return out;
    } finally {
      lock.release();
    }
  });
}

/* ------------------------------ قراءة رسالة ------------------------------ */
async function readMail(cfg, uid, maxChars) {
  const id = Number(uid);
  if (!id) throw new Error("محتاج uid الرسالة (من نتيجة البحث)");
  const cap = Math.max(500, Math.min(20000, Number(maxChars) || 6000));
  return withClient(cfg, async (client) => {
    const lock = await client.getMailboxLock("INBOX");
    try {
      let found = null;
      for await (const msg of client.fetch([id], { uid: true, envelope: true, source: true }, { uid: true })) {
        found = msg;
      }
      if (!found) throw new Error("مفيش رسالة بالـ uid ده");
      const p = await simpleParser(found.source);
      const from = p.from && p.from.value && p.from.value[0]
        ? (p.from.value[0].name ? p.from.value[0].name + " <" + p.from.value[0].address + ">" : p.from.value[0].address)
        : "";
      return {
        uid: id,
        from,
        to: (p.to && p.to.text) || "",
        subject: p.subject || "(بدون عنوان)",
        date: p.date ? p.date.toISOString() : "",
        text: String(p.text || "").slice(0, cap),
        attachments: (p.attachments || []).map((a) => ({ filename: a.filename, bytes: a.size, type: a.contentType }))
      };
    } finally {
      lock.release();
    }
  });
}

/* ------------------------------ مسودة ------------------------------ */
async function findDraftsMailbox(client) {
  const list = await client.list();
  const d = list.find((m) => m.specialUse === "\\Drafts") ||
    list.find((m) => /drafts|مسودات/i.test(m.path)) ||
    list.find((m) => /drafts/i.test(m.name || ""));
  return d ? d.path : "INBOX.Drafts";
}

function buildRaw({ from, to, subject, text }) {
  const mail = new MailComposer({
    from,
    to,
    subject,
    text,
    textEncoding: "base64"
  });
  return mail.compile().build();
}

async function createDraft(cfg, { to, subject, body }) {
  if (!to) throw new Error("محتاج to (المستلم)");
  const raw = await buildRaw({ from: cfg.user, to, subject: subject || "(بدون عنوان)", text: body || "" });
  return withClient(cfg, async (client) => {
    const box = await findDraftsMailbox(client);
    await client.append(box, raw, ["\\Draft"]);
    return { ok: true, mailbox: box, to, subject: subject || "(بدون عنوان)" };
  });
}

/* ------------------------------ إرسال ------------------------------ */
async function sendMail(cfg, { to, subject, body, cc }) {
  if (!to) throw new Error("محتاج to (المستلم)");
  if (!subject) throw new Error("محتاج subject");
  const transporter = nodemailer.createTransport({
    host: cfg.smtpHost,
    port: cfg.smtpPort,
    secure: cfg.smtpPort === 465,
    auth: { user: cfg.user, pass: cfg.pass }
  });
  try {
    const info = await transporter.sendMail({ from: cfg.user, to, cc, subject, text: body || "" });
    return { ok: true, messageId: info.messageId, accepted: info.accepted, rejected: info.rejected };
  } catch (e) {
    throw friendly(e);
  }
}

module.exports = { loadMailConfig, mailConfigPath, searchMail, readMail, createDraft, sendMail };
