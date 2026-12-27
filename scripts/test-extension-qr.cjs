const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const assert = require("node:assert/strict");

const root = path.resolve(__dirname, "..");

// 1. 校验 popup.css 为 scalable: true 的 SVG 提供明确宽高，防止 Flexbox 折叠为 0x0
const popupCss = fs.readFileSync(path.join(root, "extension/popup/popup.css"), "utf8");
const svgRuleMatch = popupCss.match(/\.qrcode-wrapper\s+svg\s*\{([\s\S]*?)\}/);
assert(svgRuleMatch, "popup.css 必须定义 .qrcode-wrapper svg 显式尺寸规则");
assert(/width\s*:\s*\d+px/i.test(svgRuleMatch[1]), ".qrcode-wrapper svg 必须显式设置 width");
assert(/height\s*:\s*\d+px/i.test(svgRuleMatch[1]), ".qrcode-wrapper svg 必须显式设置 height");

// 2. 在纯 Node 沙箱中加载扩展自带的 qrcode-generator.js、jsqr.js 与 pairing.js（零 playwright 依赖）
const sandbox = { console };
vm.createContext(sandbox);
vm.runInContext(
  fs.readFileSync(path.join(root, "extension/lib/qrcode-generator.js"), "utf8"),
  sandbox
);
const jsQR = require(path.join(root, "extension/lib/jsqr.js"));
const { generateChallenge, buildChallengePayload } = require(path.join(root, "extension/shared/pairing.js"));

// 纯 Node SVG 栅格化器：精确解析 qrcode-generator.js createSvgTag 输出的 viewBox 与方块 path
function rasterizeQrSvg(svgMarkup) {
  const vbMatch = svgMarkup.match(/viewBox="0 0 (\d+(?:\.\d+)?) (\d+(?:\.\d+)?)"/);
  assert(vbMatch, "生成的 QR SVG 缺少有效 viewBox");
  const width = Math.ceil(Number(vbMatch[1]));
  const height = Math.ceil(Number(vbMatch[2]));
  assert(width > 0 && height > 0, "QR SVG 尺寸必须大于 0");

  // 初始白底 RGBA
  const rgba = new Uint8ClampedArray(width * height * 4);
  rgba.fill(255);

  const pathMatch = svgMarkup.match(/<path d="([^"]+)"/);
  assert(pathMatch, "生成的 QR SVG 缺少 <path>");
  const d = pathMatch[1];

  // 匹配每个模块矩形：M<x>,<y>l<w>,0 0,<h> -<w>,0 0,-<h>z
  const rectRe = /M(\d+(?:\.\d+)?),(\d+(?:\.\d+)?)l(\d+(?:\.\d+)?),0 0,(\d+(?:\.\d+)?)/g;
  let m;
  let rectCount = 0;
  while ((m = rectRe.exec(d)) !== null) {
    rectCount++;
    const x0 = Math.floor(Number(m[1]));
    const y0 = Math.floor(Number(m[2]));
    const rw = Math.ceil(Number(m[3]));
    const rh = Math.ceil(Number(m[4]));
    for (let y = y0; y < Math.min(height, y0 + rh); y++) {
      for (let x = x0; x < Math.min(width, x0 + rw); x++) {
        const idx = (y * width + x) * 4;
        rgba[idx] = 0;
        rgba[idx + 1] = 0;
        rgba[idx + 2] = 0;
        rgba[idx + 3] = 255;
      }
    }
  }
  assert(rectCount > 50, "QR SVG 未渲染出足够的数据模块");
  return { data: rgba, width, height };
}

function verifyQrRoundTrip(label, text) {
  const qr = sandbox.qrcode(0, "M");
  qr.addData(text);
  qr.make();
  // 与 popup.js 完全一致地使用 scalable: true
  const svg = qr.createSvgTag({ cellSize: 6, margin: 24, scalable: true });
  assert(!/\bwidth="/i.test(svg.split(">")[0]), "scalable: true 不应输出内联 width 属性");

  const img = rasterizeQrSvg(svg);
  const decoded = jsQR(img.data, img.width, img.height, { inversionAttempts: "dontInvert" });
  assert.equal(decoded?.data || "", text, `${label} 生成的二维码必须能被手机同款 jsQR 独立解码`);
}

verifyQrRoundTrip(
  "Option B 挑战配对二维码",
  buildChallengePayload(generateChallenge())
);
verifyQrRoundTrip(
  "兼容旧版 URL+PIN 配对二维码",
  "clipdown://pair?url=http%3A%2F%2F192.168.1.8%3A8765&pin=012345"
);

console.log("扩展标准二维码生成、CSS 显式尺寸与纯 Node jsQR 解码契约全部通过");
