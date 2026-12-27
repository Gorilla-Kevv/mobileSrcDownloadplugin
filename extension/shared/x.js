(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.ClipDownX = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function mediaUrl(url, original) {
    if (!url) return "";
    if (!original) return url;
    try {
      const parsed = new URL(String(url));
      parsed.searchParams.set("name", "orig");
      return parsed.toString();
    } catch (_) {
      const str = String(url);
      if (/[?&]name=[^&]*/i.test(str)) {
        return str.replace(/([?&]name=)[^&]*/i, "$1orig");
      }
      return str + (str.includes("?") ? "&" : "?") + "name=orig";
    }
  }

  function inferImageExt(url) {
    if (!url) return "jpg";
    try {
      const parsed = new URL(String(url));
      const fmt = (parsed.searchParams.get("format") || "").toLowerCase();
      if (fmt === "png" || fmt === "webp" || fmt === "jpg" || fmt === "jpeg") {
        return fmt === "jpeg" ? "jpg" : fmt;
      }
      const m = parsed.pathname.match(/\.(png|webp|jpe?g)$/i);
      if (m) return m[1].toLowerCase() === "jpeg" ? "jpg" : m[1].toLowerCase();
    } catch (_) {}
    return "jpg";
  }

  function isM3u8Url(url) {
    return /\.m3u8(\?|$)/i.test(String(url || ""));
  }

  function uniqueItems(items) {
    const seen = new Set();
    return items.filter((item) => {
      const key = String(item.url || "").split("?")[0].toLowerCase();
      if (!key || seen.has(key)) return false;
      seen.add(key);
      return true;
    });
  }

  function buildVideoItem(url, type, bitrate) {
    if (!url) return null;
    if (isM3u8Url(url)) {
      return {
        url,
        type: "video",
        label: "HLS 流 (M3U8)",
        ext: "m3u8",
        isPlaylist: true
      };
    }
    const isRealGif = /\.gif(\?|$)/i.test(url);
    const isAnimatedGif = type === "gif" || type === "animated_gif";
    if (isRealGif) {
      return { url, type: "image", label: "GIF 原图", ext: "gif" };
    }
    const isWebm = /\.webm(\?|$)/i.test(url);
    if (isAnimatedGif) {
      // X / Twitter 的 animated_gif 实际为 tweet_video/*.mp4，绝不可标成 .gif 导致文件损坏
      return {
        url,
        type: "video",
        label: "动图 (MP4)",
        ext: isWebm ? "webm" : "mp4"
      };
    }
    const ext = isWebm ? "webm" : "mp4";
    const label = bitrate
      ? `视频 ${Math.round(bitrate / 1000)} kbps`
      : `视频 (${ext.toUpperCase()})`;
    return { url, type: "video", label, ext };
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
    all.forEach((entry) => {
      if (!entry) return;
      const type = String(entry.type || "").toLowerCase();
      if (type === "photo" || (entry.url && !type && !entry.variants)) {
        if (entry.url) {
          items.push({
            url: mediaUrl(entry.url, true),
            type: "image",
            label: "原图",
            ext: inferImageExt(entry.url)
          });
        }
        return;
      }
      const variants = Array.isArray(entry.variants) ? entry.variants : [];
      const progressive = variants
        .filter((v) => v && v.url && !isM3u8Url(v.url) && /\.(mp4|gif|webm)(\?|$)/i.test(v.url))
        .sort((a, b) => {
          const mp4 = /\.mp4(\?|$)/i;
          const order = Number(mp4.test(b.url)) - Number(mp4.test(a.url));
          return order || Number(b.bitrate || 0) - Number(a.bitrate || 0);
        });
      if (!progressive.length && entry.url) {
        progressive.push({ url: entry.url, bitrate: 0 });
      }
      progressive.forEach((v) => {
        const built = buildVideoItem(v.url, type, Number(v.bitrate || 0));
        if (built) items.push(built);
      });
    });
    const clean = uniqueItems(items);
    if (!clean.length) return null;
    const author = tweet.author || {};
    const cover =
      (clean[0] && clean[0].type === "image" ? clean[0].url : null) ||
      (all[0] && all[0].thumbnail_url) ||
      author.avatar_url ||
      null;
    return {
      platform: "x",
      platformName: "X (Twitter)",
      title: tweet.text ? String(tweet.text).substring(0, 60) : "X_Tweet",
      author: author.name || author.screen_name || "",
      cover,
      coverUrl: cover,
      items: clean
    };
  }

  function parseVx(root) {
    if (!root) return null;
    const extended = Array.isArray(root.media_extended) ? root.media_extended : [];
    const urls = Array.isArray(root.mediaURLs) ? root.mediaURLs : [];
    const media = extended.length ? extended : urls.map((url) => ({ url }));
    if (!media.length) return null;
    const items = [];
    media.forEach((entry) => {
      if (!entry || !entry.url) return;
      const type = String(entry.type || "").toLowerCase();
      const url = entry.url;
      const isPlaylist = isM3u8Url(url);
      const isGif = type === "gif" || type === "animated_gif" || /\.gif(\?|$)/i.test(url);
      const isVideo = type === "video" || /\.(mp4|webm)(\?|$)/i.test(url);
      if (isPlaylist || isGif || isVideo) {
        const built = buildVideoItem(url, type, 0);
        if (built) items.push(built);
      } else {
        items.push({
          url: mediaUrl(url, true),
          type: "image",
          label: "原图",
          ext: inferImageExt(url)
        });
      }
    });
    const clean = uniqueItems(items);
    if (!clean.length) return null;
    const cover = (media[0] && media[0].thumbnail_url) || (clean[0] && clean[0].type === "image" ? clean[0].url : null);
    return {
      platform: "x",
      platformName: "X (Twitter)",
      title: root.text ? String(root.text).substring(0, 60) : "X_Tweet",
      author: root.user_name || root.user_screen_name || "",
      cover,
      coverUrl: cover,
      items: clean
    };
  }

  function parseGraphQL(text, tweetId) {
    let root;
    try {
      root = typeof text === "string" ? JSON.parse(text) : text;
    } catch (_) {
      return null;
    }
    if (!root || typeof root !== "object") return null;

    const targetId = tweetId ? String(tweetId) : null;
    let matchedTweet = null;
    const visited = new Set();

    function walk(node) {
      if (matchedTweet || !node || typeof node !== "object" || visited.has(node)) return;
      visited.add(node);
      if (Array.isArray(node)) {
        for (const el of node) {
          walk(el);
          if (matchedTweet) return;
        }
        return;
      }
      const legacy = node.legacy;
      const restId = node.rest_id || (legacy && legacy.id_str);
      if (legacy && typeof legacy === "object" && restId) {
        const mediaList =
          (legacy.extended_entities && Array.isArray(legacy.extended_entities.media) && legacy.extended_entities.media) ||
          (legacy.entities && Array.isArray(legacy.entities.media) && legacy.entities.media) ||
          [];
        if (mediaList.length > 0 && (!targetId || String(restId) === targetId)) {
          matchedTweet = node;
          return;
        }
      }
      for (const child of Object.values(node)) {
        walk(child);
        if (matchedTweet) return;
      }
    }

    walk(root);
    if (!matchedTweet || !matchedTweet.legacy) return null;

    const legacy = matchedTweet.legacy;
    const mediaList =
      (legacy.extended_entities && Array.isArray(legacy.extended_entities.media) && legacy.extended_entities.media) ||
      (legacy.entities && Array.isArray(legacy.entities.media) && legacy.entities.media) ||
      [];
    const items = [];
    mediaList.forEach((m) => {
      if (!m) return;
      const type = String(m.type || "").toLowerCase();
      if (type === "photo" && m.media_url_https) {
        items.push({
          url: mediaUrl(m.media_url_https, true),
          type: "image",
          label: "原图",
          ext: inferImageExt(m.media_url_https)
        });
        return;
      }
      const variants = (m.video_info && Array.isArray(m.video_info.variants)) ? m.video_info.variants : [];
      const progressive = variants
        .filter((v) => v && v.url && !isM3u8Url(v.url) && (/mp4|webm/i.test(v.content_type || "") || /\.(mp4|webm)(\?|$)/i.test(v.url)))
        .sort((a, b) => Number(b.bitrate || 0) - Number(a.bitrate || 0));
      if (progressive.length > 0) {
        progressive.forEach((v) => {
          const built = buildVideoItem(v.url, type, Number(v.bitrate || 0));
          if (built) items.push(built);
        });
      } else {
        const hls = variants.find((v) => v && v.url && isM3u8Url(v.url));
        if (hls) {
          const built = buildVideoItem(hls.url, type, 0);
          if (built) items.push(built);
        }
      }
    });

    const clean = uniqueItems(items);
    if (!clean.length) return null;
    const userLegacy =
      matchedTweet.core &&
      matchedTweet.core.user_results &&
      matchedTweet.core.user_results.result &&
      matchedTweet.core.user_results.result.legacy;
    const author = (userLegacy && (userLegacy.screen_name || userLegacy.name)) || "";
    const cover =
      (mediaList[0] && mediaList[0].media_url_https) ||
      (clean[0] && clean[0].type === "image" ? clean[0].url : null);
    return {
      platform: "x",
      platformName: "X (Twitter)",
      title: legacy.full_text ? String(legacy.full_text).substring(0, 60) : "X_Tweet",
      author,
      cover,
      coverUrl: cover,
      items: clean
    };
  }

  async function parseTweet(tweetId, fetchImpl) {
    const fetcher = fetchImpl || fetch;
    // 注意：User-Agent 在浏览器/SW fetch() 中属于 Forbidden Header，会被 Chromium 静默丢弃；
    // vxTwitter 所需的 User-Agent 由 manifest declarativeNetRequest 规则统一注入。
    const sources = [
      { name: "fxTwitter", url: `https://api.fxtwitter.com/i/status/${tweetId}`, parse: parseFx, headers: { Accept: "application/json" } },
      { name: "vxTwitter", url: `https://api.vxtwitter.com/i/status/${tweetId}`, parse: parseVx, headers: { Accept: "application/json" } }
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
        try {
          root = JSON.parse(text);
        } catch (_) {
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

  return { mediaUrl, parseFx, parseVx, parseGraphQL, parseTweet };
});
