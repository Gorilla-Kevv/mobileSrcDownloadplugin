const fs = require("node:fs");
const path = require("node:path");

const root = path.resolve(__dirname, "..");
const src = fs.readFileSync(
  path.join(root, "app/src/main/java/com/clipdown/app/clip/WebViewHtmlFetcher.kt"),
  "utf8"
);

function extractJs(fnName) {
  const i = src.indexOf(fnName);
  if (i < 0) return null;
  const start = src.indexOf("evaluateJavascript(", i);
  let end = src.indexOf("\n    }", start);
  if (end < 0) end = src.length;
  const seg = src.slice(start, end);
  const strs = seg.match(/"(?:[^"\\]|\\.)*"/g) || [];
  return strs.map(s => s.slice(1, -1)).join("");
}

let failed = 0;
for (const [name, marker] of [
  ["installPageHook", "private fun installPageHook"],
  ["installIgHook", "private fun installIgHook"]
]) {
  const js = extractJs(marker);
  if (!js) {
    console.log(name, "NOT FOUND");
    failed++;
    continue;
  }
  try {
    new Function(js);
    console.log(name, "OK");
  } catch (e) {
    console.log(name, "ERR", e.message, "\n  JS=", js);
    failed++;
  }
}

const mainHookPath = path.join(root, "extension/content/page-network-hook.js");
if (!fs.existsSync(mainHookPath)) {
  console.log("page-network-hook.js NOT FOUND");
  failed++;
} else {
  try {
    const hookJs = fs.readFileSync(mainHookPath, "utf8");
    new Function(hookJs);
    console.log("page-network-hook.js OK");
  } catch (e) {
    console.log("page-network-hook.js ERR", e.message);
    failed++;
  }
}

process.exit(failed ? 1 : 0);
