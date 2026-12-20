/**
 * memory.js — what the assistant remembers about him, kept next to the workspace.
 *
 * A JSON file, written atomically (write a temp file, then rename) so a crash or a
 * Windows lock never leaves half a file behind. Each item carries the date it was
 * learned, so the model can tell old from new.
 */
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");

const KINDS = new Set(["preference", "project", "person", "decision", "general"]);

function storePath(dataDir) {
  return path.join(dataDir, "memory.json");
}

function load(dataDir) {
  const file = storePath(dataDir);
  try {
    const raw = fs.readFileSync(file, "utf8");
    const parsed = JSON.parse(raw);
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

function add(dataDir, { text, kind = "general", source = "" }) {
  const clean = String(text || "").trim();
  if (!clean) throw new Error("محتاج نص الذاكرة.");
  const items = load(dataDir);
  const dup = items.find((i) => i.text.trim() === clean);
  if (dup) return { item: dup, duplicate: true };
  const item = {
    id: "mem-" + crypto.randomBytes(4).toString("hex"),
    text: clean,
    kind: KINDS.has(kind) ? kind : "general",
    source: String(source || "").slice(0, 200),
    learned: new Date().toISOString(),
  };
  items.push(item);
  save(dataDir, items);
  return { item, duplicate: false };
}

function forget(dataDir, id) {
  const items = load(dataDir);
  const idx = items.findIndex((i) => i.id === id);
  if (idx === -1) throw new Error("مفيش ذكرى بالرقم ده: " + id);
  const [gone] = items.splice(idx, 1);
  save(dataDir, items);
  return gone;
}

/** Word-overlap score: enough for "what does he like" without a vector database. */
function score(item, words) {
  const text = (item.text + " " + item.kind).toLowerCase();
  let hits = 0;
  for (const w of words) {
    if (w.length > 1 && text.includes(w)) hits += 1;
  }
  return hits;
}

function search(dataDir, query, limit = 5) {
  const items = load(dataDir);
  const words = String(query || "").toLowerCase().split(/[\s,،.؛؟!]+/).filter(Boolean);
  if (!words.length) {
    return items.slice(-limit).reverse();
  }
  return items
    .map((i) => ({ item: i, s: score(i, words) }))
    .filter((r) => r.s > 0)
    .sort((a, b) => b.s - a.s)
    .slice(0, limit)
    .map((r) => r.item);
}

/** The block that goes into the system prompt: newest and most used first. */
function promptBlock(dataDir, query = "", limit = 12) {
  const items = query ? search(dataDir, query, limit) : [];
  const rest = load(dataDir).filter((i) => !items.includes(i)).slice(-(limit - items.length));
  const all = [...items, ...rest];
  if (!all.length) return "";
  return all
    .map((i) => `- (${i.kind}, ${i.learned.slice(0, 10)}) ${i.text}`)
    .join("\n");
}

module.exports = { load, add, forget, search, promptBlock, storePath };
