(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.ClipDownPairing = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function sanitizePhoneUrl(rawUrl) {
    if (!rawUrl) return "";
    let url = String(rawUrl).trim().replace(/：/g, ":").replace(/。/g, ".");
    url = url.replace(/[\s\u200B-\u200D\uFEFF]+/g, "");
    if (!url) return "";
    if (!/^https?:\/\//i.test(url)) url = "http://" + url;
    url = url.replace(/\/+$/, "");
    try {
      const parsed = new URL(url);
      if (parsed.protocol !== "http:" && parsed.protocol !== "https:") return "";
      if (!parsed.hostname || parsed.pathname !== "/" || parsed.search || parsed.hash) return "";
      return parsed.origin;
    } catch (_) {
      return "";
    }
  }

  function validPair(url, pin) {
    const cleanUrl = sanitizePhoneUrl(url);
    const cleanPin = String(pin || "").trim().replace(/\D/g, "");
    return cleanUrl && /^\d{6}$/.test(cleanPin) ? { url: cleanUrl, pin: cleanPin } : null;
  }

  function generateChallenge() {
    const bytes = new Uint8Array(8);
    if (typeof globalThis !== "undefined" && globalThis.crypto && typeof globalThis.crypto.getRandomValues === "function") {
      globalThis.crypto.getRandomValues(bytes);
    } else {
      for (let i = 0; i < bytes.length; i++) {
        bytes[i] = Math.floor(Math.random() * 256);
      }
    }
    return Array.from(bytes, b => b.toString(16).padStart(2, "0")).join("");
  }

  function buildChallengePayload(challenge) {
    const clean = String(challenge || "").trim();
    if (!/^[a-zA-Z0-9_-]{8,64}$/.test(clean)) {
      throw new Error("无效的配对挑战令牌");
    }
    return `clipdown://pair?challenge=${encodeURIComponent(clean)}&v=2`;
  }

  function parsePairPayload(text) {
    if (!text) return null;
    const raw = String(text).trim();
    const protocol = raw.match(/clipdown:\/\/pair\?[^\s<>]+/i);
    if (protocol) {
      try {
        const query = protocol[0].slice(protocol[0].indexOf("?") + 1);
        const params = new URLSearchParams(query);
        const pair = validPair(params.get("url") || params.get("pc"), params.get("pin"));
        if (pair) return pair;
      } catch (_) {}
    }
    if (raw.startsWith("{") && raw.endsWith("}")) {
      try {
        const data = JSON.parse(raw);
        const pair = validPair(
          data.url || (data.ip ? `http://${data.ip}:${data.port || 8765}` : ""),
          data.pin
        );
        if (pair) return pair;
      } catch (_) {}
    }
    const normalized = raw.replace(/：/g, ":").replace(/。/g, ".");
    const urlMatch = normalized.match(/https?:\/\/(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?/i)
      || normalized.match(/(?:\d{1,3}\.){3}\d{1,3}:\d{1,5}/);
    const pinMatch = normalized.match(/(?:PIN|配对码|连接码)\s*[:：]?\s*(\d{6})(?!\d)/i);
    return urlMatch && pinMatch ? validPair(urlMatch[0], pinMatch[1]) : null;
  }

  function connectionErrorForStatus(status) {
    if (status === 401 || status === 403) {
      return "PIN 不匹配：请在手机重新打开「连接电脑」，用最新连接码重试";
    }
    if (status === 429) {
      return "尝试次数过多：手机已临时锁定 60 秒，请稍后重试";
    }
    if (status === 422) {
      return "手机拒绝了该数据：请确认登录态或链接格式有效";
    }
    return `手机服务返回 HTTP ${status}，请重新读取手机连接码`;
  }

  function requirePairedStatus(status) {
    if (!status || status.paired !== true) {
      throw new Error("PIN 不匹配或手机尚未完成配对：请在电脑显示最新二维码，再用手机扫码确认");
    }
    return status;
  }

  return {
    sanitizePhoneUrl,
    generateChallenge,
    buildChallengePayload,
    parsePairPayload,
    connectionErrorForStatus,
    requirePairedStatus
  };
});
