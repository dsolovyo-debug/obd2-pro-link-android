#!/usr/bin/env node
// Sync guard (Claude, 2026-12-04, Dmitry's request): every inline <script> in the given
// HTML files must parse. The app loads app/src/main/assets/index.html from main at run
// time, so a syntax error there reaches phones even when the APK build passes.
// Usage: node .github/scripts/check_ui_scripts.js file1.html [file2.html ...]
"use strict";
const fs = require("fs");
const os = require("os");
const path = require("path");
const { execFileSync } = require("child_process");

let bad = 0;
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "ui-guard-"));
for (const file of process.argv.slice(2)) {
  if (!fs.existsSync(file)) { console.log(`skip: ${file} (not present)`); continue; }
  const html = fs.readFileSync(file, "utf8");
  const scripts = [...html.matchAll(/<script(?![^>]*\bsrc=)([^>]*)>([\s\S]*?)<\/script>/gi)]
    .filter((m) => !/type\s*=\s*["']?(application\/(ld\+)?json|text\/template)/i.test(m[1]))
    .map((m) => m[2]);
  scripts.forEach((code, i) => {
    const f = path.join(tmp, `${path.basename(path.dirname(file))}_${i}.js`);
    fs.writeFileSync(f, code);
    try {
      execFileSync(process.execPath, ["--check", f], { stdio: "pipe" });
      console.log(`ok:   ${file} inline script ${i} parses`);
    } catch (e) {
      bad++;
      console.log(`FAIL: ${file} inline script ${i}: ${String(e.stderr || e.message).split("\n").slice(0, 5).join(" ")}`);
    }
  });
}
if (bad) { console.log(`\nUI GUARD FAILED (${bad}). Nothing was committed; main is unchanged.`); process.exit(1); }
console.log("\nUI GUARD PASSED");
