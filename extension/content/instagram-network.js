/**
 * ClipDown 跨端助手 - ISOLATED World Message Relay (run_at: document_start)
 * 仅接收同源 MAIN world page-network-hook.js 发来的白名单媒体响应，
 * 严禁透传任意字段（杜绝页面脚本伪造 action 触发后台特权操作）。
 */
(function () {
  "use strict";

  if (window.__CLIPDOWN_RELAY_INSTALLED__) return;
  window.__CLIPDOWN_RELAY_INSTALLED__ = true;

  const ALLOWED_TYPES = new Set([
    "CLIPDOWN_INSTAGRAM_RESPONSE",
    "CLIPDOWN_XHS_FEED_RESPONSE",
    "CLIPDOWN_X_GRAPHQL_RESPONSE"
  ]);
  const MAX_BODY_CHARS = 2 * 1024 * 1024;
  const MAX_LOCAL_CACHE = 8;

  // 在 ISOLATED world 内保留近期捕获缓存，供 content-script.js 在 SPA 场景下直接查阅
  if (!window.__clipdownPageCaptures) {
    window.__clipdownPageCaptures = {
      CLIPDOWN_INSTAGRAM_RESPONSE: [],
      CLIPDOWN_XHS_FEED_RESPONSE: [],
      CLIPDOWN_X_GRAPHQL_RESPONSE: []
    };
  }

  window.addEventListener("message", (event) => {
    if (event.source !== window) return;
    if (event.origin !== window.location.origin) return;

    const d = event.data;
    if (!d || typeof d !== "object" || d.__clipdown !== true) return;
    if (typeof d.type !== "string" || !ALLOWED_TYPES.has(d.type)) return;
    if (typeof d.body !== "string" || d.body.length < 20 || d.body.length > MAX_BODY_CHARS) return;

    // 严格构造白名单载荷，绝不透传 action 等其他字段
    const payload = {
      type: d.type,
      url: typeof d.url === "string" ? d.url : "",
      body: d.body
    };

    try {
      const bucket = window.__clipdownPageCaptures[d.type];
      if (Array.isArray(bucket)) {
        if (!bucket.some((entry) => entry.body === payload.body)) {
          bucket.push({ url: payload.url, body: payload.body, ts: Date.now() });
          if (bucket.length > MAX_LOCAL_CACHE) {
            bucket.splice(0, bucket.length - MAX_LOCAL_CACHE);
          }
        }
      }
    } catch (_) {}

    try {
      if (typeof chrome !== "undefined" && chrome.runtime && chrome.runtime.id) {
        const res = chrome.runtime.sendMessage(payload);
        if (res && typeof res.catch === "function") {
          res.catch(() => {});
        }
      }
    } catch (_) {}
  });
})();
