(function () {
  "use strict";
  if (window.__clipDownInstagramHook) return;
  window.__clipDownInstagramHook = true;
  function notify(url, text) {
    if (!text || text.length < 30) return;
    const source = String(url || "");
    if (!source.includes("graphql") && !source.includes("/api/v1/") &&
        !text.includes("video_versions") && !text.includes("image_versions2") &&
        !text.includes("xdt_shortcode_media")) return;
    const message = { type: "CLIPDOWN_INSTAGRAM_RESPONSE", url: source, body: text };
    if (chrome.runtime?.id) chrome.runtime.sendMessage(message).catch(() => {});
  }

  window.addEventListener("message", event => {
    if (event.source === window && event.data?.type === "CLIPDOWN_INSTAGRAM_RESPONSE") {
      chrome.runtime.sendMessage(event.data).catch(() => {});
    }
  });

  const originalOpen = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.addEventListener("load", () => {
      try {
        if (this.status === 200 && this.responseType !== "blob" && this.responseType !== "arraybuffer") {
          notify(url, this.responseText);
        }
      } catch (_) {}
    });
    return originalOpen.apply(this, arguments);
  };

  if (window.fetch) {
    const originalFetch = window.fetch;
    window.fetch = function () {
      const request = arguments[0];
      const url = typeof request === "string" ? request : request?.url;
      return originalFetch.apply(this, arguments).then(response => {
        if (response.ok) response.clone().text().then(text => notify(url, text)).catch(() => {});
        return response;
      });
    };
  }

  // content_scripts 在 isolated world 中运行；MAIN world 脚本尽早覆盖页面自己的请求。
  const script = document.createElement("script");
  script.textContent = `(${function () {
    if (window.__clipDownInstagramMainHook) return;
    window.__clipDownInstagramMainHook = true;
    function notify(url, text) {
      if (!text || text.length < 30) return;
      const source = String(url || "");
      if (!source.includes("graphql") && !source.includes("/api/v1/") &&
          !text.includes("video_versions") && !text.includes("image_versions2") &&
          !text.includes("xdt_shortcode_media")) return;
      window.postMessage({ type: "CLIPDOWN_INSTAGRAM_RESPONSE", url: source, body: text }, location.origin);
    }
    const originalOpen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url) {
      this.addEventListener("load", () => {
        try {
          if (this.status === 200 && this.responseType !== "blob" && this.responseType !== "arraybuffer") {
            notify(url, this.responseText);
          }
        } catch (_) {}
      });
      return originalOpen.apply(this, arguments);
    };
    if (window.fetch) {
      const originalFetch = window.fetch;
      window.fetch = function () {
        const request = arguments[0];
        const url = typeof request === "string" ? request : request?.url;
        return originalFetch.apply(this, arguments).then(response => {
          if (response.ok) response.clone().text().then(text => notify(url, text)).catch(() => {});
          return response;
        });
      };
    }
  }.toString()})();`;
  (document.head || document.documentElement).appendChild(script);
  script.remove();
})();
