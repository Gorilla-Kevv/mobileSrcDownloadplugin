(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.ClipDownX = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function mediaUrl(url, original) {
    if (!url) return "";
    if (!original || url.includes("?name=")) return url;
    return url + (url.includes("?") ? "&" : "?") + "name=orig";
  }

  function uniqueItems(items) {
    const seen = new Set();
    return items.filter(item => {
      const key = String(item.url || "").split("?")[0].toLowerCase();
      if (!key || seen.has(key)) return false;
      seen.add(key);
      return true;
    });
  }

  function parseFx(root) {
    const tweet = root && root.tweet;
    const media = tweet && tweet.media;
    if (!media) return null;
    let all = Array.isArray(media.all) ? media.all : [];
    if (!all.length) {
      all = [
        ...(Array.isArray(media.videos) ? media.videos : []),
        ...(Array.isArray(media.photos) ? media.photos : [])
      ];
    }
    const items = [];
    all.forEach(entry => {
      if (!entry) return;
      const type = String(entry.type || "").toLowerCase();
      if (type === "photo" || (entry.url && !type && !entry.variants)) {
        if (entry.url) items.push({ url: mediaUrl(entry.url, true), type: "image", label: "原图", ext: "jpg" });
        return;
      }
      const variants = Array.isArray(entry.variants) ? entry.variants : [];
      const videos = variants
        .filter(v => v && v.url && /\.(mp4|gif|webm)(\?|$)/i.test(v.url))
        .sort((a, b) => {
          const mp4 = /\.mp4(\?|$)/i;
          const order = Number(mp4.test(b.url)) - Number(mp4.test(a.url));
          return order || Number(b.bitrate || 0) - Number(a.bitrate || 0);
        });
      if (!videos.length && entry.url) videos.push({ url: entry.url, bitrate: 0 });
      videos.forEach(v => {
        const gif = /\.gif(\?|$)/i.test(v.url) || type === "gif" || type === "animated_gif";
        items.push({
          url: v.url,
          type: gif ? "image" : "video",
          label: gif ? "GIF 原图" : (v.bitrate ? `视频 ${Math.round(v.bitrate / 1000)} kbps` : "视频 (MP4)"),
          ext: gif ? "gif" : "mp4"
        });
      });
    });
    const clean = uniqueItems(items);
    if (!clean.length) return null;
    const author = tweet.author || {};
    return {
      platform: "x",
      platformName: "X (Twitter)",
      title: tweet.text ? String(tweet.text).substring(0, 60) : "X_Tweet",
      author: author.name || author.screen_name || "",
      cover: clean[0] && clean[0].type === "image" ? clean[0].url : (author.avatar_url || null),
      items: clean
    };
  }

  function parseVx(root) {
    if (!root) return null;
    const extended = Array.isArray(root.media_extended) ? root.media_extended : [];
    const urls = Array.isArray(root.mediaURLs) ? root.mediaURLs : [];
    const media = extended.length ? extended : urls.map(url => ({ url }));
    if (!media.length) return null;
    const items = [];
    media.forEach(entry => {
      if (!entry || !entry.url) return;
      const type = String(entry.type || "").toLowerCase();
      const url = entry.url;
      const isGif = type === "gif" || /\.gif(\?|$)/i.test(url);
      const isVideo = type === "video" || /\.(mp4|webm|m3u8)(\?|$)/i.test(url);
      if (isGif) {
        items.push({ url, type: "image", label: "GIF 原图", ext: "gif" });
      } else if (isVideo) {
        items.push({ url, type: "video", label: "视频 (MP4)", ext: "mp4" });
      } else {
        items.push({ url: mediaUrl(url, true), type: "image", label: "原图", ext: "jpg" });
      }
    });
    const clean = uniqueItems(items);
    if (!clean.length) return null;
    return {
      platform: "x",
      platformName: "X (Twitter)",
      title: root.text ? String(root.text).substring(0, 60) : "X_Tweet",
      author: root.user_name || root.user_screen_name || "",
      cover: media[0] && media[0].thumbnail_url || null,
      items: clean
    };
  }

  async function parseTweet(tweetId, fetchImpl) {
    const fetcher = fetchImpl || fetch;
    const sources = [
      { name: "fxTwitter", url: `https://api.fxtwitter.com/i/status/${tweetId}`, parse: parseFx, headers: {} },
      {
        name: "vxTwitter",
        url: `https://api.vxtwitter.com/i/status/${tweetId}`,
        parse: parseVx,
        // Chrome 的默认 UA 是 Mozilla/...，vxTwitter 会对它返回 Cloudflare 403；
        // 用扩展自己的客户端标识可正常返回公开 JSON。
        headers: { "Accept": "application/json", "User-Agent": "ClipDownExtension/1.7.1" }
      }
    ];
    const errors = [];
    for (const source of sources) {
      try {
        const resp = await fetcher(source.url, {
          headers: source.headers,
          signal: AbortSignal.timeout(6000)
        });
        if (!resp.ok) {
          errors.push(`${source.name} HTTP ${resp.status}`);
          continue;
        }
        const type = resp.headers && typeof resp.headers.get === "function" ? (resp.headers.get("content-type") || "") : "";
        const text = await resp.text();
        if (type.includes("text/html") || /^\s*<!doctype html|^\s*<html/i.test(text)) {
          errors.push(`${source.name} 返回了 HTML 挑战页`);
          continue;
        }
        let root;
        try { root = JSON.parse(text); } catch (_) {
          errors.push(`${source.name} 返回非 JSON`);
          continue;
        }
        const parsed = source.parse(root);
        if (parsed) return parsed;
        errors.push(`${source.name} 未返回媒体`);
      } catch (e) {
        errors.push(`${source.name} ${e && e.message ? e.message : "请求失败"}`);
      }
    }
    console.warn("X mirrors unavailable:", errors.join("; "));
    return null;
  }

  return { parseFx, parseVx, parseTweet };
});
