const assert = require("node:assert/strict");
const { parseResponse } = require("../extension/shared/instagram.js");

const target = {
  code: "Target12345",
  caption: { text: "目标图集" },
  user: { username: "author" },
  carousel_media: [
    { image_versions2: { candidates: [{ width: 1080, url: "https://cdn.example/one.jpg" }] } },
    { video_versions: [{ url: "https://cdn.example/two.mp4" }] }
  ]
};
const unrelated = { code: "Other12345", image_versions2: { candidates: [{ url: "https://cdn.example/wrong.jpg" }] } };
const parsed = parseResponse(JSON.stringify({ data: { items: [unrelated, target] } }), "Target12345");
assert.equal(parsed.author, "author");
assert.equal(parsed.title, "目标图集");
assert.deepEqual(parsed.items.map(item => item.url), ["https://cdn.example/one.jpg", "https://cdn.example/two.mp4"]);
assert.equal(parseResponse(JSON.stringify({ items: [unrelated] }), "Target12345"), null);
assert.equal(parseResponse("not-json", "Target12345"), null);
console.log("Instagram 原生响应解析与正帖隔离测试通过");
