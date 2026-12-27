/**
 * ClipDown 跨端助手 - MAIN World Network Hook (run_at: document_start)
 * 在页面 MAIN world 中拦截 Instagram / 小红书 / X 的关键 API 响应，
 * 先按 URL 白名单与 Content-Type 过滤，再通过 window.postMessage 发给 ISOLATED 中继脚本。
 */
(function () {
  "use strict";

  if (window.__CLIPDOWN_PAGE_HOOK__) return;
  window.__CLIPDOWN_PAGE_HOOK__ = true;

  const MAX_BODY_CHARS = 2 * 1024 * 1024; // 2 MB 上限，避免大响应内存膨胀
  const X_GRAPHQL_OPS = /(TweetDetail|TweetResultByRestId|HomeTimeline|UserTweets|UserMedia|Likes|TweetResultById)/i;

  function classifyRequest(rawUrl) {
    if (!rawUrl) return null;
    let parsed;
    try {
      parsed = new URL(String(rawUrl), window.location.href);
    } catch (_) {
      return null;
    }

    const host = parsed.hostname.toLowerCase();
    const path = parsed.pathname;

    // 1. Instagram GraphQL / REST / 帖子页
    if (host.includes("instagram.com")) {
      if (
        path.includes("/graphql") ||
        path.includes("/api/v1/media/") ||
        path.includes("/api/v1/feed/") ||
        path.includes("/api/v1/clips/") ||
        /^\/(p|reel|reels)\/[^/]+/i.test(path)
      ) {
        return "CLIPDOWN_INSTAGRAM_RESPONSE";
      }
      return null;
    }

    // 2. 小红书笔记详情 API (含 edith.xiaohongshu.com / www.xiaohongshu.com)
    if (host.includes("xiaohongshu.com") && path.includes("/api/sns/web/v1/feed")) {
      return "CLIPDOWN_XHS_FEED_RESPONSE";
    }

    // 3. X (Twitter) GraphQL 响应
    if ((host.includes("x.com") || host.includes("twitter.com")) && path.includes("/i/api/graphql/")) {
      if (X_GRAPHQL_OPS.test(path)) {
        return "CLIPDOWN_X_GRAPHQL_RESPONSE";
      }
      return null;
    }

    return null;
  }

  function isTextLikeContentType(contentType, type) {
    if (!contentType) return true;
    const ct = String(contentType).toLowerCase();
    if (/^(video|audio|image)\/|octet-stream|font\//.test(ct)) return false;
    if (ct.includes("json") || ct.includes("text/") || ct.includes("javascript") || ct.includes("graphql")) {
      return true;
    }
    if (type === "CLIPDOWN_INSTAGRAM_RESPONSE" && ct.includes("html")) {
      return true;
    }
    return false;
  }

  function emit(type, url, body) {
    if (!type || typeof body !== "string") return;
    if (body.length < 20 || body.length > MAX_BODY_CHARS) return;
    try {
      window.postMessage(
        {
          __clipdown: true,
          type,
          url: String(url || ""),
          body
        },
        window.location.origin
      );
    } catch (_) {}
  }

  // ── 拦截 window.fetch ───────────────────────────────────────────────────────
  if (typeof window.fetch === "function") {
    const originalFetch = window.fetch;
    window.fetch = function (input, init) {
      let reqUrl = "";
      try {
        if (typeof input === "string") reqUrl = input;
        else if (input instanceof URL) reqUrl = input.href;
        else if (input && typeof input.url === "string") reqUrl = input.url;
      } catch (_) {}

      const type = classifyRequest(reqUrl);
      const promise = originalFetch.apply(this, arguments);
      if (!type) return promise;

      promise.then((response) => {
        try {
          if (!response || !response.ok) return;
          const finalUrl = response.url || reqUrl;
          const ct = response.headers ? (response.headers.get("content-type") || "") : "";
          if (!isTextLikeContentType(ct, type)) return;
          const contentLen = response.headers ? parseInt(response.headers.get("content-length") || "0", 10) : 0;
          if (contentLen > MAX_BODY_CHARS) return;

          response
            .clone()
            .text()
            .then((text) => emit(type, finalUrl, text))
            .catch(() => {});
        } catch (_) {}
      }).catch(() => {});

      return promise;
    };
  }

  // ── 拦截 XMLHttpRequest ─────────────────────────────────────────────────────
  if (typeof XMLHttpRequest !== "undefined" && XMLHttpRequest.prototype) {
    const originalOpen = XMLHttpRequest.prototype.open;
    const originalSend = XMLHttpRequest.prototype.send;

    XMLHttpRequest.prototype.open = function (method, url) {
      try {
        this.__clipdownUrl = typeof url === "string" ? url : String(url || "");
        this.__clipdownType = classifyRequest(this.__clipdownUrl);
      } catch (_) {
        this.__clipdownType = null;
      }
      return originalOpen.apply(this, arguments);
    };

    XMLHttpRequest.prototype.send = function () {
      if (this.__clipdownType && !this.__clipdownLoadBound) {
        this.__clipdownLoadBound = true;
        this.addEventListener("load", () => {
          try {
            const type = this.__clipdownType;
            if (!type || this.status < 200 || this.status >= 300) return;

            const ct = typeof this.getResponseHeader === "function"
              ? (this.getResponseHeader("content-type") || "")
              : "";
            if (!isTextLikeContentType(ct, type)) return;

            let text = "";
            const rt = this.responseType;
            if (rt === "" || rt === "text") {
              text = typeof this.responseText === "string" ? this.responseText : "";
            } else if (rt === "json") {
              if (this.response !== null && this.response !== undefined) {
                text = JSON.stringify(this.response);
              }
            } else {
              // blob / arraybuffer / document 等类型绝不读取 responseText
              return;
            }

            if (text) {
              emit(type, this.responseURL || this.__clipdownUrl, text);
            }
          } catch (_) {}
        });
      }
      return originalSend.apply(this, arguments);
    };
  }
})();
