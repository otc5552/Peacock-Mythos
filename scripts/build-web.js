#!/usr/bin/env node
/* بينسخ ملفات الويب اللي المفروض تتحزم في تطبيق أندرويد لمجلد www.
   المصدر الوحيد للحقيقة هو ملفات الجذر، فمفيش نسختين بيتفرقوا. */
const fs = require("fs");
const path = require("path");

const ROOT = path.join(__dirname, "..");
const OUT = path.join(ROOT, "www");
const FILES = [
  "index.html",
  "app.js",
  "styles.css",
  "manifest.webmanifest",
  "sw.js",
  "icon-192.png",
  "icon-512.png",
  "icon-maskable-512.png"
];

fs.rmSync(OUT, { recursive: true, force: true });
fs.mkdirSync(OUT, { recursive: true });

let copied = 0;
for (const f of FILES) {
  const src = path.join(ROOT, f);
  if (!fs.existsSync(src)) {
    console.error("ناقص: " + f);
    process.exit(1);
  }
  fs.copyFileSync(src, path.join(OUT, f));
  copied++;
}
console.log("copied " + copied + " files to www/");
