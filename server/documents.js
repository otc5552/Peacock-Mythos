/**
 * documents.js — Word, PowerPoint, Excel and PDF files plus zip archives, for the
 * Peacock Mythos agent server. Everything is written inside the workspace folder and
 * the tool returns the absolute path.
 *
 * Arabic is the default case: RTL is set for real where the format supports it
 * (docx bidi runs and right alignment, xlsx sheet direction, pptx right alignment),
 * and it is detected per paragraph/sheet/slide instead of asking for a flag.
 *
 * Nothing here deletes a file, and nothing overwrites one unless the caller says
 * `overwrite: true` — the server turns that into an approval card.
 */
const fs = require("fs");
const path = require("path");

const FONT = path.join(__dirname, "assets", "Amiri-Regular.ttf");

/** Arabic (and Persian/Urdu) ranges, plus the presentation forms. */
function isArabic(text) {
  return /[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF]/.test(String(text || ""));
}

function shapeArabic(text) {
  // Node has no bidi engine in core; this reverses the visual order of an Arabic run
  // word by word, which is what a PDF text run needs. Latin runs keep their order.
  const s = String(text || "");
  if (!isArabic(s)) return s;
  return s
    .split(/(\s+)/)
    .map((word) => (isArabic(word) ? Array.from(word).reverse().join("") : word))
    .reverse()
    .join("");
}

class DocsError extends Error {}

function resolveInside(workspace, target, { mustExist = false } = {}) {
  const root = path.resolve(workspace);
  if (typeof target !== "string" || !target.trim()) throw new DocsError("محتاج مسار الملف.");
  if (path.isAbsolute(target)) throw new DocsError("المسار لازم يكون جوه مجلد الشغل، مش مسار مطلق: " + target);
  const full = path.resolve(root, target);
  if (full !== root && !full.startsWith(root + path.sep)) {
    throw new DocsError("المسار بيخرج بره مجلد الشغل: " + target);
  }
  if (mustExist && !fs.existsSync(full)) throw new DocsError("الملف مش موجود: " + target);
  return full;
}

function stamp(d) {
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

/* ------------------------------------------------------------------ docx */
async function createDocx(file, { title, paragraphs = [], rtl }, overwrite) {
  const { Document, Packer, Paragraph, TextRun, AlignmentType } = require("docx");
  if (fs.existsSync(file) && !overwrite) throw new DocsError("الملف موجود بالفعل ومش هيتم استبداله من غير موافقة: " + path.basename(file));
  const kids = [];
  const push = (text, opts = {}) => {
    const arabic = rtl === true || (rtl !== false && isArabic(text));
    kids.push(new Paragraph({
      alignment: arabic ? AlignmentType.RIGHT : AlignmentType.LEFT,
      bidirectional: arabic,
      spacing: { after: 120 },
      children: [new TextRun({
        text: String(text ?? ""),
        bold: !!opts.bold,
        size: opts.bold ? 32 : 24,
        rightToLeft: arabic,
      })],
    }));
  };
  if (title) push(title, { bold: true });
  for (const p of paragraphs) push(p);
  if (!kids.length) push("");
  const doc = new Document({
    creator: "Peacock Mythos",
    title: title || "مستند",
    sections: [{ properties: { page: { margin: { top: 720, bottom: 720, left: 720, right: 720 } } }, children: kids }],
  });
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, await Packer.toBuffer(doc));
  return file;
}

async function appendDocx(file, { paragraphs = [], rtl }) {
  // docx has no append API: rebuild from the existing text, which keeps the behaviour honest
  const text = await readDocx(file);
  const lines = text.split("\n").filter((l) => l.trim());
  return createDocx(file, { title: lines.shift() || "", paragraphs: [...lines, ...paragraphs], rtl }, true);
}

async function replaceDocx(file, { find, replace }) {
  if (!find) throw new DocsError("محتاج النص اللي هيتغير (find).");
  const text = await readDocx(file);
  if (!text.includes(find)) throw new DocsError("النص مش موجود في الملف: " + find);
  const lines = text.split("\n");
  const next = lines.map((l) => l.split(find).join(replace ?? ""));
  return createDocx(file, { title: next.shift() || "", paragraphs: next.filter((l) => l.trim()), rtl: true }, true);
}

async function readDocx(file) {
  const mammoth = require("mammoth");
  const { value } = await mammoth.extractRawText({ path: file });
  return String(value || "").trim();
}

/* ------------------------------------------------------------------ pptx */
async function createPptx(file, { title, slides = [] }, overwrite) {
  const PptxGenJS = require("pptxgenjs");
  if (fs.existsSync(file) && !overwrite) throw new DocsError("الملف موجود بالفعل ومش هيتم استبداله من غير موافقة: " + path.basename(file));
  const pptx = new PptxGenJS();
  pptx.author = "Peacock Mythos";
  pptx.rtlMode = true;
  if (title) {
    const s = pptx.addSlide();
    s.addText(String(title), {
      x: 0.5, y: 2.2, w: 9, h: 1.4, fontSize: 34, bold: true,
      align: isArabic(title) ? "right" : "left", rtlMode: isArabic(title),
    });
  }
  for (const slide of slides) {
    const s = pptx.addSlide();
    const head = String(slide.title || "");
    s.addText(head, {
      x: 0.5, y: 0.4, w: 9, h: 0.9, fontSize: 26, bold: true,
      align: isArabic(head) ? "right" : "left", rtlMode: isArabic(head),
    });
    const bullets = (slide.bullets || []).map((b) => String(b));
    if (bullets.length) {
      const arabic = bullets.some(isArabic);
      s.addText(bullets.map((b) => ({ text: b, options: { bullet: true, breakLine: true } })), {
        x: 0.6, y: 1.5, w: 8.8, h: 4.4, fontSize: 20,
        align: arabic ? "right" : "left", rtlMode: arabic,
      });
    }
  }
  fs.mkdirSync(path.dirname(file), { recursive: true });
  await pptx.writeFile({ fileName: file });
  return file;
}

async function addSlide(file, { title, bullets = [] }) {
  const existing = await readPptx(file);
  return createPptx(file, {
    title: existing.title,
    slides: [...existing.slides, { title, bullets }],
  }, true);
}

async function readPptx(file) {
  const AdmZip = require("adm-zip");
  const zip = new AdmZip(file);
  const slides = [];
  let title = "";
  const entries = zip.getEntries()
    .filter((e) => /^ppt\/slides\/slide\d+\.xml$/.test(e.entryName))
    .sort((a, b) => Number(a.entryName.match(/(\d+)/)[1]) - Number(b.entryName.match(/(\d+)/)[1]));
  for (const entry of entries) {
    const xml = entry.getData().toString("utf8");
    const texts = [...xml.matchAll(/<a:t>([\s\S]*?)<\/a:t>/g)].map((m) =>
      m[1].replace(/&amp;/g, "&").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&#10;/g, "\n"));
    if (!texts.length) continue;
    if (!title && slides.length === 0) title = texts[0];
    slides.push({ title: texts[0], bullets: texts.slice(1) });
  }
  return { title, slides };
}

/* ------------------------------------------------------------------ xlsx */
async function createXlsx(file, { sheets }, overwrite) {
  const ExcelJS = require("exceljs");
  if (fs.existsSync(file) && !overwrite) throw new DocsError("الملف موجود بالفعل ومش هيتم استبداله من غير موافقة: " + path.basename(file));
  const wb = new ExcelJS.Workbook();
  wb.creator = "Peacock Mythos";
  const entries = Object.entries(sheets && Object.keys(sheets).length ? sheets : { Sheet1: [] });
  for (const [name, rows] of entries) {
    const ws = wb.addWorksheet(String(name).slice(0, 31));
    const arabic = rows.some((row) => row.some(isArabic));
    if (arabic) ws.views = [{ rightToLeft: true }];
    for (const row of rows) {
      const added = ws.addRow(row.map((c) => (c === null || c === undefined ? "" : c)));
      if (arabic) added.alignment = { horizontal: "right" };
    }
  }
  fs.mkdirSync(path.dirname(file), { recursive: true });
  await wb.xlsx.writeFile(file);
  return file;
}

async function setCells(file, { cells }) {
  const ExcelJS = require("exceljs");
  const wb = new ExcelJS.Workbook();
  await wb.xlsx.readFile(file);
  const ws = wb.worksheets[0];
  for (const [ref, value] of Object.entries(cells || {})) {
    ws.getCell(ref).value = value;
    if (isArabic(value)) ws.getCell(ref).alignment = { horizontal: "right" };
  }
  await wb.xlsx.writeFile(file);
  return file;
}

async function readXlsx(file) {
  const ExcelJS = require("exceljs");
  const wb = new ExcelJS.Workbook();
  await wb.xlsx.readFile(file);
  const out = [];
  for (const ws of wb.worksheets) {
    out.push("[" + ws.name + "]");
    ws.eachRow((row) => {
      const cells = [];
      row.eachCell({ includeEmpty: true }, (cell) => cells.push(cell.text ?? ""));
      out.push(cells.join(" | "));
    });
  }
  return out.join("\n");
}

/* ------------------------------------------------------------------ pdf */
async function createPdf(file, { title, paragraphs = [] }, overwrite) {
  const PDFDocument = require("pdfkit");
  if (fs.existsSync(file) && !overwrite) throw new DocsError("الملف موجود بالفعل ومش هيتم استبداله من غير موافقة: " + path.basename(file));
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const doc = new PDFDocument({ size: "A4", margin: 56 });
  const out = fs.createWriteStream(file);
  doc.pipe(out);
  doc.registerFont("amiri", FONT);
  const line = (text, size, boldish) => {
    const arabic = isArabic(text);
    doc.font(arabic ? "amiri" : "Helvetica").fontSize(size);
    doc.fillColor("#111111").text(arabic ? shapeArabic(text) : String(text ?? ""), {
      align: arabic ? "right" : "left",
      width: doc.page.width - 112,
      lineGap: 4,
      features: arabic ? [] : undefined,
    });
    doc.moveDown(boldish ? 0.6 : 0.4);
  };
  if (title) line(title, 22, true);
  for (const p of paragraphs) line(p, 13, false);
  doc.end();
  await new Promise((resolve, reject) => {
    out.on("finish", resolve);
    out.on("error", reject);
  });
  return file;
}

async function readPdf(file) {
  // pdf-parse v2 exposes a class, v1 a function; accept both
  const mod = require("pdf-parse");
  const buf = fs.readFileSync(file);
  if (typeof mod === "function") {
    const data = await mod(buf);
    return String(data.text || "").trim();
  }
  const parser = new mod.PDFParse({ data: buf });
  const result = await parser.getText();
  return String(result.text || "").trim();
}

/* ------------------------------------------------------------------ zip */
async function makeZip(file, { sources = [] }, overwrite) {
  const AdmZip = require("adm-zip");
  if (fs.existsSync(file) && !overwrite) throw new DocsError("الأرشيف موجود بالفعل ومش هيتم استبداله من غير موافقة: " + path.basename(file));
  if (!Array.isArray(sources) || !sources.length) throw new DocsError("محتاج قائمة الملفات اللي هتتضغط (sources).");
  const zip = new AdmZip();
  let count = 0;
  for (const src of sources) {
    const full = resolveInside(workspaceOf(file), src, { mustExist: true });
    if (fs.statSync(full).isDirectory()) {
      for (const child of fs.readdirSync(full)) {
        const p = path.join(full, child);
        if (fs.statSync(p).isFile()) { zip.addLocalFile(p); count++; }
      }
    } else {
      zip.addLocalFile(full);
      count++;
    }
  }
  zip.writeZip(file);
  return { file, count };
}

// the workspace root is the parent chain's first folder that the caller resolved inside;
// the server passes it explicitly, this is only a fallback for direct use
let _workspace = process.cwd();
function workspaceOf() { return _workspace; }
function setWorkspace(dir) { _workspace = dir; }

function unzipArchive(file, { dest }, workspace) {
  const AdmZip = require("adm-zip");
  const zip = new AdmZip(file);
  const target = resolveInside(workspace, dest || path.basename(file).replace(/\.zip$/i, "") + "-unzipped");
  fs.mkdirSync(target, { recursive: true });
  const root = path.resolve(target);
  const names = [];
  let total = 0;
  for (const entry of zip.getEntries()) {
    const out = path.resolve(root, entry.entryName);
    if (out !== root && !out.startsWith(root + path.sep)) {
      throw new DocsError("الأرشيف فيه مسار غريب: " + entry.entryName);
    }
    total += entry.header.size || 0;
    if (total > 200 * 1024 * 1024) throw new DocsError("الأرشيف كبير أوي ومش هيتفك.");
  }
  zip.extractAllTo(root, true);
  for (const entry of zip.getEntries()) names.push(entry.entryName);
  return { dir: target, names };
}

function listZip(file) {
  const AdmZip = require("adm-zip");
  const zip = new AdmZip(file);
  return zip.getEntries().map((e) => `${e.entryName} (${e.header.size} bytes)`);
}

module.exports = {
  isArabic, DocsError, resolveInside, setWorkspace,
  createDocx, appendDocx, replaceDocx, readDocx,
  createPptx, addSlide, readPptx,
  createXlsx, setCells, readXlsx,
  createPdf, readPdf,
  makeZip, unzipArchive, listZip, stamp,
};
