const fs = require("node:fs");
const path = require("node:path");
const assert = require("node:assert/strict");
const { chromium } = require("playwright");

(async () => {
  const root = path.resolve(__dirname, "..");
  const expected = "clipdown://pair?url=http%3A%2F%2F192.168.1.8%3A8765&pin=012345";
  const browser = await chromium.launch({
    executablePath: "C:/Program Files/Google/Chrome/Application/chrome.exe",
    headless: true,
    args: ["--no-sandbox"]
  });
  try {
    const page = await browser.newPage();
    const decoded = await page.evaluate(({ encoder, decoder, text }) => {
      eval(encoder);
      eval(decoder);
      const target = document.createElement("div");
      document.body.appendChild(target);
      const qr = qrcode(0, "M");
      qr.addData(text);
      qr.make();
      target.innerHTML = qr.createSvgTag({ cellSize: 8, margin: 32 });
      const svg = target.querySelector("svg");
      const image = new Image();
      image.src = "data:image/svg+xml;charset=utf-8," + encodeURIComponent(svg.outerHTML);
      const canvas = document.createElement("canvas");
      canvas.width = 320;
      canvas.height = 320;
      const context = canvas.getContext("2d", { willReadFrequently: true });
      return image.decode().then(() => {
      context.drawImage(image, 0, 0, 320, 320);
      const data = context.getImageData(0, 0, canvas.width, canvas.height);
      return jsQR(data.data, canvas.width, canvas.height, { inversionAttempts: "dontInvert" })?.data || "";
      });
    }, {
      encoder: fs.readFileSync(path.join(root, "extension/lib/qrcode-generator.js"), "utf8"),
      decoder: fs.readFileSync(path.join(root, "extension/lib/jsqr.js"), "utf8"),
      text: expected
    });
    assert.equal(decoded, expected, "电脑扩展生成的二维码必须能被手机同款 jsQR 独立解码");
    console.log("扩展标准二维码生成与解码契约通过");
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
