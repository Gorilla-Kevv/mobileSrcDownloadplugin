const assert = require("node:assert/strict");
const { parseFx, parseVx, parseTweet } = require("../extension/shared/x.js");

const fx = {
  tweet: {
    text: "mixed tweet",
    author: { name: "Alice" },
    media: {
      all: [
        { type: "photo", url: "https://pbs.twimg.com/media/A.jpg" },
        {
          type: "video",
          variants: [
            { url: "https://video.twimg.com/a-low.mp4", bitrate: 100000 },
            { url: "https://video.twimg.com/a-high.mp4", bitrate: 900000 }
          ]
        }
      ]
    }
  }
};
const parsedFx = parseFx(fx);
assert.equal(parsedFx.author, "Alice");
assert.equal(parsedFx.items.length, 3);
assert.equal(parsedFx.items[0].url, "https://pbs.twimg.com/media/A.jpg?name=orig");
assert(parsedFx.items[1].url.includes("high"));
assert.equal(parseFx({ tweet: { media: {} } }), null);

const vx = {
  text: "vx fallback",
  user_name: "Bob",
  media_extended: [
    { type: "image", url: "https://pbs.twimg.com/media/B.jpg" },
    { type: "video", url: "https://video.twimg.com/b.mp4" }
  ]
};
const parsedVx = parseVx(vx);
assert.equal(parsedVx.author, "Bob");
assert.deepEqual(parsedVx.items.map(item => item.type), ["image", "video"]);
assert.equal(parseVx({ media_extended: [{ type: "video" }] }), null);
const parsedVxUrls = parseVx({ mediaURLs: ["https://pbs.twimg.com/media/ONLY.jpg"] });
assert.equal(parsedVxUrls.items.length, 1);
assert.equal(parsedVxUrls.items[0].url, "https://pbs.twimg.com/media/ONLY.jpg?name=orig");

(async () => {
  const calls = [];
  const fakeFetch = async (url, options) => {
    calls.push({ url, options });
    if (url.includes("fxtwitter")) {
      return { ok: false, status: 403, headers: { get: () => "text/html" }, text: async () => "<html>Just a moment</html>" };
    }
    return { ok: true, status: 200, headers: { get: () => "application/json" }, text: async () => JSON.stringify(vx) };
  };
  const result = await parseTweet("123456", fakeFetch);
  assert.equal(result.author, "Bob");
  assert.equal(calls.length, 2);
  assert.equal(
    calls[1].options.headers?.["User-Agent"],
    undefined,
    "fetch() 不应设置被 Chromium 静默剥离的禁止请求头 User-Agent（改由 DNR net-rules.json 注入）"
  );
  const netRules = JSON.parse(
    require("node:fs").readFileSync(
      require("node:path").resolve(__dirname, "../extension/rules/net-rules.json"),
      "utf8"
    )
  );
  const vxRule = netRules.find(r => r.condition?.requestDomains?.includes("api.vxtwitter.com"));
  assert(vxRule, "net-rules.json 必须包含 api.vxtwitter.com 的 User-Agent 规则");
  const uaHeader = vxRule.action?.requestHeaders?.find(h => h.header === "User-Agent");
  assert(uaHeader && uaHeader.value.startsWith("ClipDownExtension/"), "DNR 规则必须为 api.vxtwitter.com 设置 ClipDownExtension UA");
  console.log("X 双镜像解析、Cloudflare 回退与 DNR UA 契约测试通过");
})().catch(error => {
  console.error(error);
  process.exit(1);
});
