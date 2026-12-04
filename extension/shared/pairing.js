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
    const cleanPin = String(pin || "").trim();
    return cleanUrl && /^\d{6}$/.test(cleanPin) ? { url: cleanUrl, pin: cleanPin } : null;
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
        const pair = validPair(data.url || (data.ip ? `http://${data.ip}:${data.port || 8765}` : ""), data.pin);
        if (pair) return pair;
      } catch (_) {}
    }
    const urlMatch = raw.match(/https?:\/\/(?:\d{1,3}\.){3}\d{1,3}:\d{1,5}/i);
    const pinMatch = raw.match(/(?:PIN|配对码)\s*[:：]?\s*(\d{6})(?!\d)/i);
    return urlMatch && pinMatch ? validPair(urlMatch[0], pinMatch[1]) : null;
  }

  function connectionErrorForStatus(status) {
    if (status === 401 || status === 403) {
      return "PIN 不匹配：请在手机重新打开「连接电脑」，用最新连接码重试";
    }
    return `手机服务返回 HTTP ${status}，请重新读取手机连接码`;
  }

  function requirePairedStatus(status) {
    if (!status || status.paired !== true) {
      throw new Error("PIN 不匹配或手机尚未完成配对：请在电脑显示最新二维码，再用手机扫码确认");
    }
    return status;
  }

  return { sanitizePhoneUrl, parsePairPayload, connectionErrorForStatus, requirePairedStatus };
});
