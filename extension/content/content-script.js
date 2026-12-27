/**
 * ClipDown 跨端助手 - In-page Content Script
 * 深度适配 X (Twitter)、Instagram、小红书与 YouTube 的媒体嗅探、卡片直下、点赞监控与全页面批量采集
 */

(() => {
  if (window.__CLIPDOWN_CONTENT_SCRIPT_LOADED__) return;
  window.__CLIPDOWN_CONTENT_SCRIPT_LOADED__ = true;

  const HOST = window.location.hostname.toLowerCase();
  const IS_INSTAGRAM = HOST.includes("instagram.com");
  const IS_X = HOST.includes("x.com") || HOST.includes("twitter.com");
  const IS_XIAOHONGSHU = HOST.includes("xiaohongshu.com");
  const IS_YOUTUBE = HOST.includes("youtube.com") || HOST.includes("youtu.be");

  // 提升至外层 IIFE 作用域，供卡片下载按钮与悬浮窗共同调用（避免 updateBadge ReferenceError）
  let refreshBadge = () => {};
  let panelCommandHandler = null;
  let onSpaNavigateHook = null;

  // 串行化点赞写入队列，防止快速点赞/并发读取导致 storage 竞态丢数据
  let likedStorageQueue = Promise.resolve();
  function enqueueStorageWrite(fn) {
    likedStorageQueue = likedStorageQueue.then(fn, fn);
    return likedStorageQueue;
  }

  // ── 通用工具函数 ─────────────────────────────────────────────────────────────
  function escapeHtml(text) {
    if (text === null || text === undefined) return "";
    return String(text)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#039;");
  }

  function isSafeHttpUrl(url) {
    return /^https?:\/\//i.test(String(url || "").trim());
  }

  function safeImageSrc(url) {
    const clean = String(url || "").trim();
    return isSafeHttpUrl(clean) ? escapeHtml(clean) : "";
  }

  function sanitizeFilename(raw, fallback = "ClipDown_Media", maxLen = 40) {
    const cleaned = String(raw || "")
      .replace(/[\r\n\t\x00-\x1f\\/:*?"<>|]+/g, "_")
      .replace(/\s+/g, " ")
      .trim()
      .replace(/^[.\s]+|[.\s]+$/g, "")
      .substring(0, maxLen)
      .replace(/[.\s]+$/g, "");
    return cleaned || fallback;
  }

  function safeSendMessage(payload) {
    return new Promise((resolve) => {
      try {
        if (typeof chrome === "undefined" || !chrome.runtime || !chrome.runtime.id) {
          resolve({ success: false, error: "扩展已重载，请刷新页面" });
          return;
        }
        chrome.runtime.sendMessage(payload, (resp) => {
          if (chrome.runtime.lastError) {
            resolve({ success: false, error: chrome.runtime.lastError.message || "扩展通信失败" });
            return;
          }
          resolve(resp || { success: false, error: "后台无响应" });
        });
      } catch (err) {
        resolve({ success: false, error: err?.message || "扩展上下文已失效" });
      }
    });
  }

  function normalizeMediaItems(data) {
    if (!data) return [];
    if (Array.isArray(data.items) && data.items.length > 0) {
      return data.items.filter((it) => it && isSafeHttpUrl(it.url));
    }
    const items = [];
    const seen = new Set();
    const videos = Array.isArray(data.videos) ? data.videos : [];
    const images = Array.isArray(data.images) ? data.images : [];
    videos.forEach((v, idx) => {
      if (isSafeHttpUrl(v) && !seen.has(v)) {
        seen.add(v);
        items.push({ url: v, type: "video", label: `视频 ${idx + 1} (MP4)`, ext: "mp4" });
      }
    });
    images.forEach((img, idx) => {
      if (isSafeHttpUrl(img) && !seen.has(img)) {
        seen.add(img);
        items.push({ url: img, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
      }
    });
    return items;
  }

  function filterDownloadableItems(items) {
    const valid = (Array.isArray(items) ? items : []).filter((it) => it && isSafeHttpUrl(it.url));
    const nonPlaylists = valid.filter((it) => !it.isPlaylist && !/\.m3u8(\?|$)/i.test(it.url));
    return nonPlaylists.length > 0 ? nonPlaylists : valid;
  }

  async function downloadPostItemsToPc(items, rawTitle, platform) {
    const downloadable = filterDownloadableItems(items);
    if (downloadable.length === 0) {
      throw new Error("未找到可下载的媒体直链");
    }
    const safeBase = sanitizeFilename(rawTitle, `${platform || "ClipDown"}_Media`, 40);
    if (downloadable.length === 1) {
      const it = downloadable[0];
      const ext = it.ext || (it.type === "video" ? "mp4" : "jpg");
      const res = await safeSendMessage({
        action: "DOWNLOAD_MEDIA_PC",
        url: it.url,
        filename: `${safeBase}.${ext}`,
        platform
      });
      if (!res || !res.success) {
        throw new Error(res?.error || "下载请求失败");
      }
      return { count: 1 };
    }
    const res = await safeSendMessage({
      action: "DOWNLOAD_BATCH_PC",
      items: downloadable,
      baseTitle: safeBase,
      platform
    });
    if (!res || !res.success || (typeof res.count === "number" && res.count === 0)) {
      throw new Error(res?.error || "批量下载失败");
    }
    return { count: res.count || downloadable.length };
  }

  function getLargestFromSrcset(srcset) {
    if (!srcset) return null;
    const parts = srcset.split(",").map((p) => p.trim());
    let bestUrl = null;
    let maxW = 0;
    for (const part of parts) {
      const [u, w] = part.split(/\s+/);
      const width = parseInt(w, 10) || 0;
      if (u && width >= maxW) {
        maxW = width;
        bestUrl = u;
      }
    }
    return bestUrl;
  }

  // ── 小红书 URL 与 JSON 辅助工具 ─────────────────────────────────────────────
  function decodeXhsJsonString(value) {
    return String(value || "")
      .replace(/\\u002F/gi, "/")
      .replace(/\\\//g, "/")
      .replace(/\\u003D/gi, "=")
      .replace(/\\u0026/gi, "&");
  }

  // 保留 /notes_pre_post/、/spectrum/、/note_pre_post_uhdr/ 等多段路径，避免截断成 404
  function xhsCiImageUrl(raw) {
    if (!raw) return "";
    let id = decodeXhsJsonString(raw).trim();
    if (/^https?:\/\//i.test(id)) {
      try {
        const parsed = new URL(id);
        const host = parsed.hostname.toLowerCase();
        const pathNoSpec = parsed.pathname.split("!")[0].replace(/^\/+/, "");
        if (host === "ci.xiaohongshu.com") {
          return pathNoSpec ? `https://ci.xiaohongshu.com/${pathNoSpec}?imageView2/format/jpeg` : id;
        }
        const markers = ["notes_pre_post/", "spectrum/", "note_pre_post_uhdr/"];
        for (const marker of markers) {
          const idx = pathNoSpec.indexOf(marker);
          if (idx >= 0) {
            return `https://ci.xiaohongshu.com/${pathNoSpec.slice(idx)}?imageView2/format/jpeg`;
          }
        }
        const segments = pathNoSpec.split("/").filter(Boolean);
        // 典型 sns-webpic 路径：/{date}/{hash}/{fileKey...}
        if (segments.length >= 3 && /^\d{6,10}$/.test(segments[0])) {
          return `https://ci.xiaohongshu.com/${segments.slice(2).join("/")}?imageView2/format/jpeg`;
        }
        if (segments.length >= 1) {
          return `https://ci.xiaohongshu.com/${segments[segments.length - 1]}?imageView2/format/jpeg`;
        }
        return id;
      } catch (_) {
        return id;
      }
    }
    id = id.split("?")[0].split("!")[0].replace(/^\/+/, "").trim();
    return id ? `https://ci.xiaohongshu.com/${id}?imageView2/format/jpeg` : "";
  }

  function xhsOriginVideoUrl(raw) {
    const key = decodeXhsJsonString(raw).trim().replace(/^\/+/, "");
    if (!key) return "";
    return /^https?:\/\//i.test(key) ? key : `https://sns-video-bd.xhscdn.com/${key}`;
  }

  function extractBalancedBlock(text, startIdx, openChar, closeChar) {
    let depth = 0;
    let inStr = false;
    let escaped = false;
    for (let i = startIdx; i < text.length; i++) {
      const ch = text[i];
      if (escaped) {
        escaped = false;
        continue;
      }
      if (ch === "\\" && inStr) {
        escaped = true;
        continue;
      }
      if (ch === '"') {
        inStr = !inStr;
        continue;
      }
      if (!inStr && ch === openChar) depth++;
      else if (!inStr && ch === closeChar) {
        depth--;
        if (depth === 0) return { text: text.slice(startIdx, i + 1), end: i };
      }
    }
    return null;
  }

  function extractJsonArrayByKey(text, key, from = 0) {
    const re = new RegExp('"' + key.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + '"\\s*:\\s*\\[');
    const match = re.exec(text.slice(from));
    if (!match) return null;
    const start = from + match.index + match[0].lastIndexOf("[");
    return extractBalancedBlock(text, start, "[", "]");
  }

  function extractJsonObjectByKey(text, key, from = 0) {
    const re = new RegExp('"' + key.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + '"\\s*:\\s*\\{');
    const match = re.exec(text.slice(from));
    if (!match) return null;
    const start = from + match.index + match[0].lastIndexOf("{");
    return extractBalancedBlock(text, start, "{", "}");
  }

  function parseXhsCapturedNote(noteId) {
    const captures = window.__clipdownPageCaptures?.CLIPDOWN_XHS_FEED_RESPONSE;
    if (!Array.isArray(captures) || !captures.length) return null;

    for (let i = captures.length - 1; i >= 0; i--) {
      try {
        const root = JSON.parse(captures[i].body);
        const items = root?.data?.items || root?.items || [];
        if (!Array.isArray(items)) continue;
        for (const entry of items) {
          const id = entry?.id || entry?.note_card?.note_id;
          if (noteId && id && id !== noteId) continue;
          const card = entry?.note_card || entry;
          if (!card || typeof card !== "object") continue;

          const videos = [];
          const images = [];
          const originKey = card?.video?.consumer?.origin_video_key;
          if (originKey) {
            const vUrl = xhsOriginVideoUrl(originKey);
            if (vUrl) videos.push(vUrl);
          }
          const streams = card?.video?.media?.stream || {};
          for (const codec of ["h264", "h265", "av1"]) {
            const list = streams[codec];
            if (Array.isArray(list)) {
              for (const s of list) {
                const mUrl = s?.master_url || s?.backup_urls?.[0];
                if (isSafeHttpUrl(mUrl) && !videos.includes(mUrl)) videos.push(mUrl);
              }
            }
          }
          const imgList = card?.image_list || [];
          if (Array.isArray(imgList)) {
            for (const img of imgList) {
              const raw = img?.file_id || img?.url_default || img?.info_list?.[0]?.url || img?.url_pre || img?.url;
              const ci = xhsCiImageUrl(raw);
              const fallback = decodeXhsJsonString(img?.url_default || img?.info_list?.[0]?.url || "");
              const chosen = isSafeHttpUrl(ci) ? ci : (isSafeHttpUrl(fallback) ? fallback : "");
              if (chosen && !images.includes(chosen)) images.push(chosen);
            }
          }

          if (videos.length || images.length) {
            return {
              id: id || noteId,
              title: card.title || card.desc || "",
              author: card?.user?.nickname || "",
              videos,
              images
            };
          }
        }
      } catch (_) {}
    }
    return null;
  }

  function parseIgFromCaptured(shortcode) {
    if (!shortcode || !globalThis.ClipDownInstagram?.parseResponse) return null;
    const captures = window.__clipdownPageCaptures?.CLIPDOWN_INSTAGRAM_RESPONSE;
    if (!Array.isArray(captures) || !captures.length) return null;
    for (let i = captures.length - 1; i >= 0; i--) {
      const parsed = globalThis.ClipDownInstagram.parseResponse(captures[i].body, shortcode);
      if (parsed && parsed.items && parsed.items.length > 0) return parsed;
    }
    return null;
  }

  function parseXFromCaptured(statusId) {
    if (!statusId || !/^\d+$/.test(String(statusId)) || !globalThis.ClipDownX?.parseGraphQL) return null;
    const captures = window.__clipdownPageCaptures?.CLIPDOWN_X_GRAPHQL_RESPONSE;
    if (!Array.isArray(captures) || !captures.length) return null;
    for (let i = captures.length - 1; i >= 0; i--) {
      const parsed = globalThis.ClipDownX.parseGraphQL(captures[i].body, statusId);
      if (parsed && parsed.items && parsed.items.length > 0) return parsed;
    }
    return null;
  }

  // ── 页面类型判断（精准区分单帖详情页与博主主页）──────────────────────────────
  function isSingleDetailPage() {
    const path = window.location.pathname.toLowerCase();
    if (IS_X) return /\/status\/\d+/.test(path);
    if (IS_INSTAGRAM) return /^\/(p|reel|reels|tv)\/[^/]+/.test(path);
    if (IS_XIAOHONGSHU) return /\/(explore|discovery\/item)\/[a-z0-9_-]+/.test(path);
    if (IS_YOUTUBE) return path === "/watch" || path.includes("/shorts/") || HOST.includes("youtu.be");
    return false;
  }

  function isProfileOrLikesPage() {
    const path = window.location.pathname.toLowerCase();
    const href = window.location.href.toLowerCase();
    if (IS_X) {
      if (/\/status\/\d+/.test(path)) return false;
      const parts = path.split("/").filter(Boolean);
      return parts.length >= 1 && !["home", "explore", "notifications", "messages", "search", "settings", "i", "compose", "intent"].includes(parts[0]);
    }
    if (IS_INSTAGRAM) {
      if (/^\/(p|reel|reels|tv)(\/|$)/.test(path)) return false;
      if (href.includes("interactions/likes") || href.includes("/saved/")) return true;
      const parts = path.split("/").filter(Boolean);
      return parts.length >= 1 && !["explore", "direct", "stories", "accounts"].includes(parts[0]);
    }
    if (IS_XIAOHONGSHU) {
      return path.includes("/user/profile/");
    }
    if (IS_YOUTUBE) {
      return path.includes("/@") || path.includes("/channel/") || path.includes("/c/") || path.includes("/playlist") || path.includes("/videos");
    }
    return false;
  }

  function computeDefaultMode() {
    if (isProfileOrLikesPage()) return "page_full";
    if (isSingleDetailPage()) return "single_media";
    if (IS_INSTAGRAM || IS_X) return "liked";
    return "single_media";
  }

  // ── 注入锚点求解 ─────────────────────────────────────────────────────────────
  const CLIPDOWN_MIN_ANCHOR_AREA = 80 * 80;

  function resolveMediaAnchor(mediaEl, cardRoot) {
    if (!mediaEl) return null;
    let node = mediaEl.parentElement;
    const rootRect = cardRoot ? cardRoot.getBoundingClientRect() : null;

    while (node && node !== document.body) {
      if (cardRoot && node === cardRoot.parentElement) break;

      const rect = node.getBoundingClientRect();
      const area = rect.width * rect.height;
      if (area >= CLIPDOWN_MIN_ANCHOR_AREA && rect.width >= 120) {
        const tooWide = rootRect && rect.width > rootRect.width * 1.02;
        const tooTall = rootRect && rect.height > rootRect.height * 1.5;
        if (!tooWide && !tooTall) {
          const cs = window.getComputedStyle(node);
          if (cs.position === "static") node.style.position = "relative";
          return node;
        }
      }
      node = node.parentElement;
    }
    return null;
  }

  function findPrimaryMedia(cardRoot, { allowVideo = true } = {}) {
    if (!cardRoot) return null;
    const candidates = [];
    cardRoot.querySelectorAll("img, video").forEach((el) => {
      if (el.closest(".clipdown-floating-widget")) return;
      const rect = el.getBoundingClientRect();
      if (rect.width < 100 || rect.height < 100) return;
      if (el.tagName === "VIDEO" && !allowVideo) return;
      const src = el.currentSrc || el.src || "";
      if (src.includes("s150x150") || src.includes("s320x320")) return;
      if (el.closest("header")) return;
      candidates.push({ el, area: rect.width * rect.height });
    });
    if (candidates.length === 0) return null;
    candidates.sort((a, b) => b.area - a.area);
    return candidates[0].el;
  }

  function mountCardButton(cardRoot, btn, { allowVideo = true } = {}) {
    const media = findPrimaryMedia(cardRoot, { allowVideo });
    const anchor = resolveMediaAnchor(media, cardRoot);
    if (!anchor) return false;
    if (anchor.querySelector(".clipdown-card-dl-btn")) return true;
    anchor.setAttribute("data-clipdown-anchor", "true");
    anchor.appendChild(btn);
    return true;
  }

  // ── Instagram 容器与解析器 ───────────────────────────────────────────────────
  function isInstagramArticleCarousel(article) {
    if (!article) return false;
    if (article.querySelector('ul._acay, div._aamz, div._acaz, [aria-label*="slide" i], [aria-label*="幻灯片"]')) return true;
    if (article.querySelector('button[aria-label*="Next" i], button[aria-label*="下一个" i], button[aria-label*="Weiter" i]')) return true;
    const imgs = article.querySelectorAll("img");
    let nonAvatarCount = 0;
    imgs.forEach((img) => {
      if (img.src && !img.src.includes("s150x150") && !img.src.includes("s320x320") && !img.closest("header")) {
        nonAvatarCount++;
      }
    });
    if (nonAvatarCount > 1) return true;
    if (article.querySelector('svg[aria-label*="Carousel" i], svg[aria-label*="图集" i], svg[aria-label*="多图" i]')) return true;
    return false;
  }

  function findInstagramPostContainers() {
    const articles = Array.from(document.querySelectorAll("article"));
    if (articles.length > 0) return articles;

    // 兼容 Instagram /reels/ 与单 Reel 页面（不使用 <article> 包裹）
    if (/^\/(reel|reels)(\/|$)/i.test(window.location.pathname)) {
      const seen = new Set();
      const containers = [];
      document.querySelectorAll("main video, div[role='presentation'] video").forEach((video) => {
        const container =
          video.closest("div[role='presentation']") ||
          video.closest("section") ||
          video.parentElement?.parentElement;
        if (container && !seen.has(container)) {
          seen.add(container);
          containers.push(container);
        }
      });
      return containers;
    }
    return [];
  }

  function extractMediaFromInstagramArticle(article) {
    if (!article) return null;

    let shortcode = null;
    const link = article.querySelector('a[href*="/p/"], a[href*="/reel/"], a[href*="/reels/"]');
    if (link) {
      const m = (link.getAttribute("href") || "").match(/\/(p|reel|reels)\/([a-zA-Z0-9_-]+)/);
      if (m) shortcode = m[2];
    }
    if (!shortcode) {
      const m = window.location.pathname.match(/\/(p|reel|reels)\/([a-zA-Z0-9_-]+)/);
      if (m) shortcode = m[2];
    }
    const hasRealShortcode = Boolean(shortcode);
    if (!shortcode) {
      const anyImg = article.querySelector("img");
      const key = anyImg ? anyImg.src : (article.textContent || String(Math.random()));
      let h = 0;
      for (let i = 0; i < key.length; i++) {
        h = (Math.imul(31, h) + key.charCodeAt(i)) | 0;
      }
      shortcode = "ig_" + Math.abs(h).toString(36);
    }

    let author = "";
    const authorEl = article.querySelector('header a, a[role="link"], span[dir="auto"] a');
    if (authorEl && authorEl.textContent) {
      author = authorEl.textContent.trim().replace(/^@/, "");
    }

    let caption = "";
    const captionEl = article.querySelector('h1, div[data-testid="post-comment-root"] span, span[dir="auto"]');
    if (captionEl && captionEl.textContent) {
      caption = captionEl.textContent.trim().substring(0, 40);
    }
    const title = (author ? `@${author}: ` : "") + (caption || `Instagram 帖子 (${shortcode})`);

    const hasVideoTag = Boolean(article.querySelector("video"));
    const videos = [];
    article.querySelectorAll("video").forEach((v) => {
      if (v.src && v.src.startsWith("http") && !videos.includes(v.src)) {
        videos.push(v.src);
      }
    });

    const images = [];
    let cover = "";
    article.querySelectorAll("img").forEach((img) => {
      const src = img.src || "";
      if (src && !src.includes("s150x150") && !src.includes("s320x320") && !img.closest("header")) {
        const candidate = getLargestFromSrcset(img.srcset) || src;
        if (candidate && !images.includes(candidate)) {
          images.push(candidate);
          if (!cover) cover = candidate;
        }
      }
    });

    const isCarousel = isInstagramArticleCarousel(article);

    // 1. 优先从 MAIN world 实时捕获的 GraphQL/REST 响应解析
    if (hasRealShortcode) {
      const captured = parseIgFromCaptured(shortcode);
      if (captured && captured.items && captured.items.length > 0) {
        const finalCover = cover || captured.cover || captured.items[0].url;
        return {
          platform: "instagram",
          shortcode,
          url: `https://www.instagram.com/p/${shortcode}/`,
          title: captured.title || title,
          author: captured.author || author || "Instagram",
          cover: finalCover,
          coverUrl: finalCover,
          items: captured.items,
          isCarousel: captured.items.length > 1 || isCarousel,
          isVideo: captured.items.some((x) => x.type === "video") || hasVideoTag,
          needsResolve: false,
          likedAt: Date.now()
        };
      }
    }

    // 2. 从页面内嵌 SSR JSON 脚本使用平衡括号 / ClipDownInstagram 解析（替代会截断的懒惰正则）
    if (hasRealShortcode && (isCarousel || hasVideoTag)) {
      try {
        const scripts = document.querySelectorAll('script[type="application/json"]');
        for (const s of scripts) {
          const txt = s.textContent || "";
          if (!txt.includes(shortcode)) continue;

          if (globalThis.ClipDownInstagram?.parseResponse) {
            const parsed = globalThis.ClipDownInstagram.parseResponse(txt, shortcode);
            if (parsed && parsed.items && parsed.items.length > 0) {
              const finalCover = cover || parsed.cover || parsed.items[0].url;
              return {
                platform: "instagram",
                shortcode,
                url: `https://www.instagram.com/p/${shortcode}/`,
                title: parsed.title || title,
                author: parsed.author || author || "Instagram",
                cover: finalCover,
                coverUrl: finalCover,
                items: parsed.items,
                isCarousel: parsed.items.length > 1 || isCarousel,
                isVideo: parsed.items.some((x) => x.type === "video") || hasVideoTag,
                needsResolve: false,
                likedAt: Date.now()
              };
            }
          }

          const sidecarPos = txt.indexOf('"edge_sidecar_to_children"');
          if (sidecarPos >= 0) {
            const edgesArr = extractJsonArrayByKey(txt, "edges", sidecarPos);
            if (edgesArr) {
              const edges = JSON.parse(edgesArr.text);
              const sidecarItems = [];
              edges.forEach((edge, idx) => {
                const node = edge && edge.node;
                if (!node) return;
                if (node.is_video && node.video_url) {
                  sidecarItems.push({ url: node.video_url, type: "video", label: `Reel 视频 ${idx + 1} (MP4)`, ext: "mp4" });
                } else if (node.display_url) {
                  sidecarItems.push({ url: node.display_url, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
                }
              });
              if (sidecarItems.length > 0) {
                const finalCover = cover || sidecarItems[0].url;
                return {
                  platform: "instagram",
                  shortcode,
                  url: `https://www.instagram.com/p/${shortcode}/`,
                  title,
                  author: author || "Instagram",
                  cover: finalCover,
                  coverUrl: finalCover,
                  items: sidecarItems,
                  isCarousel: true,
                  isVideo: sidecarItems.some((x) => x.type === "video") || hasVideoTag,
                  needsResolve: false,
                  likedAt: Date.now()
                };
              }
            }
          }
        }
      } catch (_) {}
    }

    if (videos.length === 0 && images.length === 0 && !hasVideoTag) return null;

    const items = [];
    videos.forEach((v, idx) => {
      items.push({ url: v, type: "video", label: `Reel 视频 ${idx + 1} (MP4)`, ext: "mp4" });
    });
    if (!hasVideoTag || videos.length === 0) {
      images.forEach((img, idx) => {
        items.push({ url: img, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
      });
    }

    const finalCover = cover || (videos[0] || "");
    return {
      platform: "instagram",
      shortcode,
      url: hasRealShortcode ? `https://www.instagram.com/p/${shortcode}/` : window.location.href,
      title,
      author: author || "Instagram",
      cover: finalCover,
      coverUrl: finalCover,
      items: hasVideoTag && videos.length === 0 ? [] : items,
      isCarousel,
      isVideo: hasVideoTag || videos.length > 0,
      needsResolve: hasRealShortcode && (isCarousel || hasVideoTag || items.length <= 1),
      likedAt: Date.now()
    };
  }

  // ── X (Twitter) 单推文独立解析器 ───────────────────────────────────────────
  function extractMediaFromXTweet(tweetEl) {
    if (!tweetEl) return null;

    let statusId = null;
    let tweetUrl = "";
    const statusLink = tweetEl.querySelector('a[href*="/status/"]');
    if (statusLink) {
      const href = statusLink.getAttribute("href") || "";
      const m = href.match(/\/status\/(\d+)/);
      if (m) {
        statusId = m[1];
        tweetUrl = href.startsWith("http") ? href : `https://x.com${href}`;
      }
    }
    if (!statusId) {
      const m = window.location.pathname.match(/\/status\/(\d+)/);
      if (m) {
        statusId = m[1];
        tweetUrl = window.location.href;
      }
    }
    const hasNumericId = Boolean(statusId && /^\d+$/.test(statusId));
    if (!statusId) {
      const anyImg = tweetEl.querySelector("img");
      const key = anyImg ? anyImg.src : (tweetEl.textContent || String(Math.random()));
      let h = 0;
      for (let i = 0; i < key.length; i++) {
        h = (Math.imul(31, h) + key.charCodeAt(i)) | 0;
      }
      statusId = "x_" + Math.abs(h).toString(36);
      tweetUrl = window.location.href;
    }

    let author = "";
    const userEl = tweetEl.querySelector('div[data-testid="User-Name"]');
    if (userEl) {
      const handleMatch = userEl.textContent.match(/@([a-zA-Z0-9_]+)/);
      if (handleMatch) author = handleMatch[1];
    }
    if (!author) {
      const match = tweetUrl.match(/(?:x|twitter)\.com\/([^/]+)\/status/);
      if (match) author = match[1];
    }

    let tweetText = "";
    const textEl = tweetEl.querySelector('div[data-testid="tweetText"]');
    if (textEl) tweetText = textEl.textContent.trim().substring(0, 50);
    const title = (author ? `@${author}: ` : "") + (tweetText || `X 推文 (${statusId})`);

    const hasVideoTag = Boolean(tweetEl.querySelector("video"));

    // 优先检查 MAIN world 捕获的 X GraphQL 响应（支持私密/登录态视频推文）
    if (hasNumericId) {
      const captured = parseXFromCaptured(statusId);
      if (captured && captured.items && captured.items.length > 0) {
        const finalCover = captured.cover || "";
        return {
          platform: "x",
          shortcode: statusId,
          url: tweetUrl,
          title: captured.title ? (author ? `@${author}: ${captured.title}` : captured.title) : title,
          author: author || captured.author || "X_User",
          cover: finalCover,
          coverUrl: finalCover,
          items: captured.items,
          hasVideo: captured.items.some((x) => x.type === "video") || hasVideoTag,
          isVideo: captured.items.some((x) => x.type === "video") || hasVideoTag,
          needsResolve: false,
          likedAt: Date.now()
        };
      }
    }

    const images = [];
    let cover = "";
    tweetEl.querySelectorAll('img[src*="pbs.twimg.com/media/"]').forEach((img) => {
      const rawSrc = img.src || "";
      const origUrl = globalThis.ClipDownX?.mediaUrl
        ? globalThis.ClipDownX.mediaUrl(rawSrc, true)
        : rawSrc.replace(/name=[a-zA-Z0-9_]+/, "name=orig");
      if (origUrl && !images.includes(origUrl)) {
        images.push(origUrl);
        if (!cover) cover = origUrl;
      }
    });

    const videos = [];
    tweetEl.querySelectorAll("video").forEach((v) => {
      if (v.src && !v.src.startsWith("blob:") && isSafeHttpUrl(v.src) && !videos.includes(v.src)) {
        videos.push(v.src);
      }
      if (!cover && v.poster && isSafeHttpUrl(v.poster)) {
        cover = v.poster;
      }
    });

    if (images.length === 0 && videos.length === 0 && !cover) {
      const anyImg = tweetEl.querySelector('img[src*="twimg.com"]');
      if (anyImg && isSafeHttpUrl(anyImg.src)) cover = anyImg.src;
    }

    const items = [];
    videos.forEach((v, idx) => {
      items.push({ url: v, type: "video", label: `推文视频 ${idx + 1} (MP4)`, ext: "mp4" });
    });
    images.forEach((img, idx) => {
      items.push({ url: img, type: "image", label: `最高清原图 ${idx + 1}`, ext: "jpg" });
    });

    return {
      platform: "x",
      shortcode: statusId,
      url: tweetUrl,
      title,
      author: author || "X_User",
      cover,
      coverUrl: cover,
      items,
      hasVideo: hasVideoTag || videos.length > 0,
      isVideo: hasVideoTag || videos.length > 0,
      needsResolve: hasNumericId && ((hasVideoTag && videos.length === 0) || items.length === 0),
      likedAt: Date.now()
    };
  }

  // ── 全页面作品嗅探引擎 ───────────────────────────────────────────────────────
  function harvestCurrentPageItems() {
    const harvested = [];
    const seenCodes = new Set();

    if (IS_X) {
      document.querySelectorAll('article[data-testid="tweet"]').forEach((tweetEl) => {
        const item = extractMediaFromXTweet(tweetEl);
        if (item && item.shortcode && !seenCodes.has(item.shortcode)) {
          seenCodes.add(item.shortcode);
          harvested.push(item);
        }
      });
    } else if (IS_INSTAGRAM) {
      findInstagramPostContainers().forEach((art) => {
        const item = extractMediaFromInstagramArticle(art);
        if (item && item.shortcode && !seenCodes.has(item.shortcode)) {
          seenCodes.add(item.shortcode);
          harvested.push(item);
        }
      });
      document.querySelectorAll('a[href*="/p/"], a[href*="/reel/"], a[href*="/reels/"]').forEach((a) => {
        const href = a.getAttribute("href") || "";
        const m = href.match(/\/(p|reel|reels)\/([a-zA-Z0-9_-]+)/);
        if (m) {
          const shortcode = m[2];
          if (!seenCodes.has(shortcode)) {
            seenCodes.add(shortcode);
            const img = a.querySelector("img");
            const cover = img ? (getLargestFromSrcset(img.srcset) || img.src || "") : "";
            const isVideo =
              !!a.querySelector('svg[aria-label="Reels"], svg[aria-label="Video"], svg[aria-label="Clip"]') ||
              href.includes("/reel");
            // 严禁把封面 JPG 标成 .mp4：视频与网格图集统一交给 SW 解析（needsResolve: true）
            harvested.push({
              platform: "instagram",
              shortcode,
              url: `https://www.instagram.com/${isVideo ? "reel" : "p"}/${shortcode}/`,
              title: img && img.alt ? img.alt.substring(0, 40) : `Instagram 作品 (${shortcode})`,
              author: window.location.pathname.split("/").filter(Boolean)[0] || "Instagram",
              cover,
              coverUrl: cover,
              items: !isVideo && cover ? [{ url: cover, type: "image", label: "无水印原图", ext: "jpg" }] : [],
              isVideo,
              needsResolve: true
            });
          }
        }
      });
    } else if (IS_XIAOHONGSHU) {
      document.querySelectorAll('section.note-item, .note-item, a[href*="/explore/"], a[href*="/discovery/item/"]').forEach((el) => {
        const a = el.tagName === "A" ? el : el.querySelector('a[href*="/explore/"], a[href*="/discovery/item/"]');
        if (!a) return;
        const href = a.getAttribute("href") || "";
        const m = href.match(/\/(?:explore|discovery\/item)\/([a-zA-Z0-9_-]+)/);
        if (m) {
          const noteId = m[1];
          if (!seenCodes.has(noteId)) {
            seenCodes.add(noteId);
            let noteUrl = `https://www.xiaohongshu.com/explore/${noteId}`;
            try {
              noteUrl = new URL(href, window.location.origin).href;
            } catch (_) {}
            const img = el.querySelector("img");
            const rawCover = img ? (img.src || "") : "";
            const cover = rawCover && /^https?:\/\//i.test(rawCover) ? (xhsCiImageUrl(rawCover) || rawCover) : "";
            const titleEl = el.querySelector(".title, .footer .name, span");
            const title = titleEl ? titleEl.textContent.trim() : `小红书笔记 (${noteId})`;
            const isVideo = !!el.querySelector(".play-icon, .video-icon, [class*='play-icon'], [class*='video-icon']");
            harvested.push({
              platform: "xiaohongshu",
              shortcode: noteId,
              url: noteUrl,
              title,
              author: document.querySelector(".user-name, .author-name")?.textContent?.trim() || "小红书博主",
              cover,
              coverUrl: cover,
              items: cover ? [{ url: cover, type: "image", label: isVideo ? "视频封面" : "无水印大图", ext: "jpg" }] : [],
              isVideo,
              needsResolve: true
            });
          }
        }
      });
    } else if (IS_YOUTUBE) {
      document.querySelectorAll("ytd-rich-item-renderer, ytd-video-renderer, ytd-grid-video-renderer, ytd-compact-video-renderer, ytd-reel-item-renderer").forEach((el) => {
        const link = el.querySelector('a#video-title-link, a#thumbnail, a[href*="/watch?v="], a[href*="/shorts/"]');
        if (!link) return;
        const href = link.getAttribute("href") || "";
        const videoId = href.includes("/shorts/")
          ? href.split("/shorts/")[1]?.split(/[?&/]/)[0]
          : href.match(/[?&]v=([^&]+)/)?.[1];
        if (videoId && !seenCodes.has(videoId)) {
          seenCodes.add(videoId);
          const title = el.querySelector("#video-title, #video-title-link")?.textContent?.trim() || `YouTube 视频 (${videoId})`;
          const author = el.querySelector("#channel-name, ytd-channel-name, #owner")?.textContent?.trim() || "YouTube";
          const cover = `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`;
          harvested.push({
            platform: "youtube",
            shortcode: videoId,
            url: href.startsWith("http") ? href : `https://www.youtube.com${href}`,
            title,
            author,
            cover,
            coverUrl: cover,
            items: [],
            isVideo: true,
            needsResolve: true
          });
        }
      });
    }

    return harvested;
  }

  // ── 通用全页单帖媒体嗅探器 ────────────────────────────────────────────────
  function sniffPageMedia() {
    if (IS_X) {
      const match = window.location.pathname.match(/\/status\/(\d+)/);
      const tweetId = match ? match[1] : null;

      if (tweetId) {
        const captured = parseXFromCaptured(tweetId);
        if (captured && captured.items && captured.items.length > 0) {
          return {
            platform: "x",
            name: "X (Twitter)",
            id: tweetId,
            title: captured.title || document.title.replace(/ \/ X$/, ""),
            author: captured.author,
            url: window.location.href,
            cover: captured.cover,
            coverUrl: captured.cover,
            items: captured.items,
            videos: captured.items.filter((x) => x.type === "video").map((x) => x.url),
            images: captured.items.filter((x) => x.type === "image").map((x) => x.url)
          };
        }
      }

      const videos = [];
      document.querySelectorAll("video").forEach((v) => {
        if (v.src && !v.src.startsWith("blob:") && isSafeHttpUrl(v.src) && !videos.includes(v.src)) {
          videos.push(v.src);
        }
      });

      const images = [];
      document.querySelectorAll('article img[src*="pbs.twimg.com/media/"]').forEach((img) => {
        const src = globalThis.ClipDownX?.mediaUrl
          ? globalThis.ClipDownX.mediaUrl(img.src, true)
          : img.src.replace(/name=[a-zA-Z0-9_]+/, "name=orig");
        if (src && !images.includes(src)) images.push(src);
      });

      return {
        platform: "x",
        name: "X (Twitter)",
        id: tweetId,
        title: document.title.replace(/ \/ X$/, ""),
        url: window.location.href,
        cover: images[0] || "",
        coverUrl: images[0] || "",
        videos,
        images
      };
    }

    if (IS_INSTAGRAM) {
      const containers = findInstagramPostContainers();
      const post = extractMediaFromInstagramArticle(containers[0] || document.querySelector("article"));
      if (post) {
        return {
          platform: "instagram",
          name: "Instagram",
          id: post.shortcode,
          title: post.title,
          author: post.author,
          url: post.url,
          cover: post.cover,
          coverUrl: post.cover,
          items: post.items,
          videos: post.items.filter((x) => x.type === "video").map((x) => x.url),
          images: post.items.filter((x) => x.type === "image").map((x) => x.url)
        };
      }
      const m = window.location.pathname.match(/\/(p|reel|reels)\/([a-zA-Z0-9_-]+)/);
      const shortcode = m ? m[2] : null;
      const captured = shortcode ? parseIgFromCaptured(shortcode) : null;
      if (captured) {
        return {
          platform: "instagram",
          name: "Instagram",
          id: shortcode,
          title: captured.title || document.title,
          author: captured.author,
          url: window.location.href,
          cover: captured.cover,
          coverUrl: captured.cover,
          items: captured.items,
          videos: captured.items.filter((x) => x.type === "video").map((x) => x.url),
          images: captured.items.filter((x) => x.type === "image").map((x) => x.url)
        };
      }
      return {
        platform: "instagram",
        name: "Instagram",
        id: shortcode,
        title: document.title,
        url: window.location.href,
        videos: [],
        images: []
      };
    }

    if (IS_XIAOHONGSHU) {
      const match = window.location.pathname.match(/\/(explore|discovery\/item)\/([a-zA-Z0-9_-]+)/);
      const noteId = match ? match[2] : null;

      // 1. 优先从 MAIN world 拦截到的实时 /api/sns/web/v1/feed 响应提取（完美支持 SPA 切帖）
      const captured = parseXhsCapturedNote(noteId);
      if (captured && (captured.videos.length > 0 || captured.images.length > 0)) {
        return {
          platform: "xiaohongshu",
          name: "小红书",
          id: captured.id || noteId,
          title: captured.title || document.title.replace(/ - 小红书.*$/, ""),
          author: captured.author || "",
          url: window.location.href,
          cover: captured.images[0] || "",
          coverUrl: captured.images[0] || "",
          videos: captured.videos,
          images: captured.images
        };
      }

      // 2. 从 SSR __INITIAL_STATE__ 严格按当前 noteId 提取，绝不混入首页/推荐流旧数据
      let noteScope = "";
      try {
        const scripts = document.querySelectorAll("script");
        for (const s of scripts) {
          const text = s.textContent || "";
          if (!text.includes("__INITIAL_STATE__")) continue;
          if (noteId && !text.includes(noteId)) continue; // SPA 跳转后跳过过期 SSR
          const detailIdx = text.indexOf('"noteDetailMap"');
          if (noteId && detailIdx >= 0) {
            const byId = extractJsonObjectByKey(text, noteId, detailIdx);
            if (byId) {
              noteScope = byId.text;
              break;
            }
          }
          if (noteId) {
            const byIdAny = extractJsonObjectByKey(text, noteId, 0);
            if (byIdAny) {
              noteScope = byIdAny.text;
              break;
            }
          } else {
            const noteDataObj = extractJsonObjectByKey(text, "noteData", 0);
            if (noteDataObj) {
              noteScope = noteDataObj.text;
              break;
            }
          }
        }
      } catch (_) {}

      const videos = [];
      const addVideo = (url) => {
        const clean = decodeXhsJsonString(url).trim();
        if (isSafeHttpUrl(clean) && !videos.includes(clean)) videos.push(clean);
      };
      if (noteScope) {
        let originMatch;
        const originRe = /"originVideoKey"\s*:\s*"([^"]+)"/g;
        while ((originMatch = originRe.exec(noteScope)) !== null) addVideo(xhsOriginVideoUrl(originMatch[1]));
        let masterMatch;
        const masterRe = /"masterUrl"\s*:\s*"([^"]+)"/g;
        while ((masterMatch = masterRe.exec(noteScope)) !== null) addVideo(masterMatch[1]);
      }

      const detailContainer = document.querySelector(".note-detail-mask, #noteContainer, .note-container, [class*='note-detail']");
      const domRoot = detailContainer || (noteId ? document : null);

      if (!videos.length && domRoot) {
        domRoot.querySelectorAll("video").forEach((v) => {
          if (v.src && isSafeHttpUrl(v.src)) addVideo(v.src);
        });
      }

      const images = [];
      const addImage = (rawUrl, signedFallback = "") => {
        const ci = xhsCiImageUrl(rawUrl);
        const chosen = isSafeHttpUrl(ci) ? ci : (isSafeHttpUrl(signedFallback) ? signedFallback : "");
        if (chosen && !images.includes(chosen)) images.push(chosen);
      };
      if (noteScope) {
        const arr = extractJsonArrayByKey(noteScope, "imageList");
        if (arr) {
          let fileMatch;
          const fileRe = /"fileId"\s*:\s*"([^"]+)"/g;
          while ((fileMatch = fileRe.exec(arr.text)) !== null) addImage(fileMatch[1]);
          if (!images.length) {
            let urlMatch;
            const urlRe = /"(?:urlDefault|urlPre|url)"\s*:\s*"([^"]+)"/g;
            while ((urlMatch = urlRe.exec(arr.text)) !== null) {
              const decoded = decodeXhsJsonString(urlMatch[1]);
              addImage(decoded, decoded);
            }
          }
        }
      }

      // 3. DOM 兜底严格限定在当前笔记详情容器内，避免抓到背景瀑布流推荐卡片
      if (!images.length && domRoot) {
        domRoot.querySelectorAll('img[src*="sns-webpic"], img[src*="ci.xiaohongshu.com"]').forEach((img) => {
          if (img.closest("section.note-item, .note-item") && detailContainer) return;
          if (img.src && isSafeHttpUrl(img.src)) addImage(img.src, img.src);
        });
      }

      return {
        platform: "xiaohongshu",
        name: "小红书",
        id: noteId,
        title: document.title.replace(/ - 小红书.*$/, ""),
        url: window.location.href,
        cover: images[0] || "",
        coverUrl: images[0] || "",
        videos,
        images
      };
    }

    if (IS_YOUTUBE) {
      let videoId = null;
      const isShorts = window.location.pathname.includes("/shorts/");
      if (HOST.includes("youtu.be")) {
        videoId = window.location.pathname.substring(1).split(/[?&#]/)[0];
      } else if (isShorts) {
        videoId = window.location.pathname.split("/shorts/")[1]?.split(/[?&#/]/)[0] || null;
      } else {
        const params = new URLSearchParams(window.location.search);
        videoId = params.get("v");
      }

      const activeShorts = isShorts ? document.querySelector("ytd-reel-video-renderer[is-active]") : null;
      const ytTitle = (
        activeShorts
          ? activeShorts.querySelector("#title, h2.title, yt-formatted-string.ytd-reel-player-header-renderer")
          : document.querySelector("ytd-watch-metadata h1 yt-formatted-string, h1.ytd-watch-metadata, #title h1")
      )?.textContent?.trim() || document.title.replace(/ - YouTube$/, "").trim();

      const ytAuthor = (
        activeShorts
          ? activeShorts.querySelector("#channel-name a, ytd-channel-name a")
          : document.querySelector("ytd-watch-metadata #channel-name a, #owner #channel-name a, #owner #text a")
      )?.textContent?.trim() || "YouTube";

      const videos = [];
      (activeShorts || document).querySelectorAll("video").forEach((v) => {
        if (v.src && !v.src.startsWith("blob:") && isSafeHttpUrl(v.src) && !videos.includes(v.src)) {
          videos.push(v.src);
        }
      });

      const thumb = videoId ? `https://i.ytimg.com/vi/${videoId}/maxresdefault.jpg` : null;
      const fallbackThumb = videoId ? `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg` : null;

      return {
        platform: "youtube",
        name: "YouTube",
        id: videoId,
        title: ytTitle || "YouTube 视频",
        author: ytAuthor,
        url: window.location.href,
        thumbnail: thumb,
        fallbackThumbnail: fallbackThumb,
        cover: thumb || fallbackThumb || "",
        coverUrl: thumb || fallbackThumb || "",
        videos,
        images: []
      };
    }

    return null;
  }

  // ── 统一单一 chrome.runtime.onMessage 监听器（同步响应返回 false，杜绝通道悬空）──
  chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
    if (!msg || !msg.action) return false;
    if (msg.action === "EXTRACT_INPAGE_MEDIA") {
      sendResponse({ success: true, data: sniffPageMedia() });
      return false;
    }
    if (
      (msg.action === "OPEN_HARVESTER_MODE" || msg.action === "OPEN_LIKED_MODE") &&
      typeof panelCommandHandler === "function"
    ) {
      panelCommandHandler(msg.action);
      sendResponse({ success: true });
      return false;
    }
    return false;
  });

  // ── 核心创新 1：瀑布流帖子右下角直接注入下载按钮 ────────────────────────────
  function createCardButtonElement(titleAttr, labelText) {
    const btn = document.createElement("div");
    btn.className = "clipdown-card-dl-btn";
    btn.title = titleAttr;
    btn.innerHTML = `
      <span class="clipdown-card-dl-icon">
        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round">
          <path d="M12 2v13M17 10l-5 5-5-5"/>
          <path d="M20 21H4"/>
        </svg>
      </span>
      <span class="clipdown-card-dl-label">${escapeHtml(labelText)}</span>
    `;
    return btn;
  }

  function injectCardDownloadButtons() {
    // 1. Instagram 瀑布流单帖 & /reels/
    if (IS_INSTAGRAM) {
      findInstagramPostContainers().forEach((article) => {
        if (
          article.getAttribute("data-clipdown-injected") === "true" &&
          article.querySelector(".clipdown-card-dl-btn")
        ) {
          return;
        }

        const isCarousel = isInstagramArticleCarousel(article);
        const hasVideo = !!article.querySelector("video");
        const labelText = isCarousel ? "📦 下载图集" : (hasVideo ? "🎬 下载视频" : "⬇️ 下载原图");
        const btn = createCardButtonElement("ClipDown 一键下载此帖子 (仅下载此项)", labelText);

        btn.addEventListener("click", async (e) => {
          e.stopPropagation();
          e.preventDefault();
          if (btn.classList.contains("loading")) return;

          const origContent = btn.innerHTML;
          btn.classList.remove("success", "error");
          btn.classList.add("loading");
          btn.innerHTML = `<span class="clipdown-inline-spinner"></span> 正在解析...`;

          try {
            const postData = extractMediaFromInstagramArticle(article);
            if (!postData || !postData.shortcode) throw new Error("未能定位帖子标识");

            if (postData.needsResolve || isCarousel || hasVideo || !postData.items.length) {
              btn.innerHTML = `<span class="clipdown-inline-spinner"></span> 解析媒体中...`;
              const fullRes = await safeSendMessage({
                action: "RESOLVE_INSTAGRAM_POST",
                shortcode: postData.shortcode,
                inpageItems: postData.items
              });

              if (fullRes && fullRes.success && fullRes.data && Array.isArray(fullRes.data.items) && fullRes.data.items.length > 0) {
                postData.items = fullRes.data.items;
                if (fullRes.data.title) postData.title = fullRes.data.title;
                if (fullRes.data.author) postData.author = fullRes.data.author;
              }
            }

            if (!postData.items || postData.items.length === 0) {
              throw new Error("未解析到有效媒体流");
            }

            btn.innerHTML = `⏳ 正在下载 (${postData.items.length}项)...`;
            const { count } = await downloadPostItemsToPc(postData.items, postData.title || "Instagram_Post", "instagram");

            btn.classList.remove("loading");
            btn.classList.add("success");
            btn.textContent = count > 1 ? `✓ 已下载 (${count}项)` : "✓ 已下载";

            const { ins_downloaded_posts = [] } = await chrome.storage.local.get(["ins_downloaded_posts"]);
            if (!ins_downloaded_posts.includes(postData.shortcode)) {
              ins_downloaded_posts.push(postData.shortcode);
              await chrome.storage.local.set({ ins_downloaded_posts });
              refreshBadge();
            }
          } catch (err) {
            console.warn("Instagram inline download error:", err);
            btn.classList.remove("loading");
            btn.classList.add("error");
            btn.textContent = `❌ ${String(err?.message || "下载失败").slice(0, 14)}`;
          }

          setTimeout(() => {
            btn.classList.remove("success", "loading", "error");
            btn.innerHTML = origContent;
          }, 3000);
        });

        // 仅在 mountCardButton 成功挂载后才标记，避免图片尚未布局时被永久跳过
        if (mountCardButton(article, btn)) {
          article.setAttribute("data-clipdown-injected", "true");
        }
      });
    }

    // 2. X (Twitter) 瀑布流单推文
    if (IS_X) {
      document.querySelectorAll('article[data-testid="tweet"]').forEach((tweetEl) => {
        if (
          tweetEl.getAttribute("data-clipdown-injected") === "true" &&
          tweetEl.querySelector(".clipdown-card-dl-btn")
        ) {
          return;
        }

        const hasVideo = !!tweetEl.querySelector("video");
        const labelText = hasVideo ? "🎬 下载视频" : "⬇️ 下载原图";
        const btn = createCardButtonElement("ClipDown 一键下载此推文媒体", labelText);

        btn.addEventListener("click", async (e) => {
          e.stopPropagation();
          e.preventDefault();
          if (btn.classList.contains("loading")) return;

          const origContent = btn.innerHTML;
          btn.classList.remove("success", "error");
          btn.classList.add("loading");
          btn.innerHTML = `<span class="clipdown-inline-spinner"></span> 正在解析...`;

          try {
            const tweetData = extractMediaFromXTweet(tweetEl);
            if (!tweetData) throw new Error("未能定位推文");

            const isNumericId = /^\d+$/.test(String(tweetData.shortcode || ""));
            if (isNumericId && (tweetData.needsResolve || hasVideo || !tweetData.items.length)) {
              const resolvedRes = await safeSendMessage({
                action: "RESOLVE_MEDIA",
                url: tweetData.url,
                inpageData: tweetData
              });
              if (resolvedRes && resolvedRes.success && resolvedRes.data) {
                const resolvedItems = normalizeMediaItems(resolvedRes.data);
                if (resolvedItems.length > 0) {
                  // 若同一视频含多个码率变体，优先保留每条视频最高码率 + 所有图片
                  const nonPlaylistVideos = resolvedItems.filter((x) => x.type === "video" && !x.isPlaylist);
                  const images = resolvedItems.filter((x) => x.type === "image");
                  if (nonPlaylistVideos.length > 0) {
                    tweetData.items = [nonPlaylistVideos[0], ...images];
                  } else {
                    tweetData.items = resolvedItems;
                  }
                }
              }
            }

            const itemsToDownload = tweetData.items.length > 0
              ? tweetData.items
              : (isSafeHttpUrl(tweetData.cover) && !hasVideo
                ? [{ url: tweetData.cover, type: "image", label: "原图", ext: "jpg" }]
                : []);

            if (itemsToDownload.length === 0) {
              throw new Error(hasVideo ? "未能解析视频直链" : "未找到媒体");
            }

            btn.innerHTML = `⏳ 正在下载...`;
            const { count } = await downloadPostItemsToPc(itemsToDownload, tweetData.title || "X_Tweet", "x");

            btn.classList.remove("loading");
            btn.classList.add("success");
            btn.textContent = count > 1 ? `✓ 已下载 (${count}项)` : "✓ 已下载";

            const { x_downloaded_posts = [] } = await chrome.storage.local.get(["x_downloaded_posts"]);
            if (!x_downloaded_posts.includes(tweetData.shortcode)) {
              x_downloaded_posts.push(tweetData.shortcode);
              await chrome.storage.local.set({ x_downloaded_posts });
              refreshBadge();
            }
          } catch (err) {
            console.warn("X inline download error:", err);
            btn.classList.remove("loading");
            btn.classList.add("error");
            btn.textContent = `❌ ${String(err?.message || "下载失败").slice(0, 14)}`;
          }

          setTimeout(() => {
            btn.classList.remove("success", "loading", "error");
            btn.innerHTML = origContent;
          }, 3000);
        });

        if (mountCardButton(tweetEl, btn)) {
          tweetEl.setAttribute("data-clipdown-injected", "true");
        }
      });
    }

    // 3. 小红书瀑布流笔记
    if (IS_XIAOHONGSHU) {
      document.querySelectorAll("section.note-item, .note-item").forEach((noteEl) => {
        if (
          noteEl.getAttribute("data-clipdown-injected") === "true" &&
          noteEl.querySelector(".clipdown-card-dl-btn")
        ) {
          return;
        }

        const btn = createCardButtonElement("ClipDown 一键下载此笔记全部媒体", "下载");

        btn.addEventListener("click", async (e) => {
          e.stopPropagation();
          e.preventDefault();
          if (btn.classList.contains("loading")) return;

          const origContent = btn.innerHTML;
          btn.classList.remove("success", "error");
          btn.classList.add("loading");
          btn.innerHTML = `<span class="clipdown-inline-spinner"></span> 解析中...`;

          try {
            const link = noteEl.querySelector('a[href*="/explore/"], a[href*="/discovery/item/"]');
            const href = link ? (link.getAttribute("href") || "") : "";
            const m = href.match(/\/(?:explore|discovery\/item)\/([a-zA-Z0-9_-]+)/);
            const noteId = m ? m[1] : null;
            let noteUrl = noteId ? `https://www.xiaohongshu.com/explore/${noteId}` : window.location.href;
            if (href) {
              try {
                noteUrl = new URL(href, window.location.origin).href;
              } catch (_) {}
            }

            const img = noteEl.querySelector("img");
            const rawCover = img ? (img.src || "") : "";
            const cover = rawCover && isSafeHttpUrl(rawCover) ? (xhsCiImageUrl(rawCover) || rawCover) : "";
            const title = noteEl.querySelector(".title, .name")?.textContent?.trim() || `小红书笔记_${noteId || Date.now()}`;

            let items = [];
            // 优先查已捕获 API 响应
            if (noteId) {
              const captured = parseXhsCapturedNote(noteId);
              if (captured) {
                items = normalizeMediaItems(captured);
              }
            }
            // 若尚未拿到完整正文媒体，请后台按完整带 xsec_token 的 noteUrl 解析
            if (!items.length && noteId) {
              const resolved = await safeSendMessage({
                action: "RESOLVE_MEDIA",
                url: noteUrl,
                inpageData: {
                  platform: "xiaohongshu",
                  name: "小红书",
                  id: noteId,
                  title,
                  url: noteUrl,
                  videos: [],
                  images: cover ? [cover] : []
                }
              });
              if (resolved && resolved.success && resolved.data) {
                items = normalizeMediaItems(resolved.data);
              }
            }
            // 兜底封面
            if (!items.length && cover) {
              items = [{ url: cover, type: "image", label: "无水印原图", ext: "jpg" }];
            }
            if (!items.length) {
              throw new Error("未解析到媒体");
            }

            btn.innerHTML = `⏳ 下载中...`;
            const { count } = await downloadPostItemsToPc(items, title, "xiaohongshu");

            btn.classList.remove("loading");
            btn.classList.add("success");
            btn.textContent = count > 1 ? `✓ 已下载 (${count}项)` : "✓ 已下载";
          } catch (err) {
            console.warn("XHS inline download error:", err);
            btn.classList.remove("loading");
            btn.classList.add("error");
            btn.textContent = `❌ ${String(err?.message || "下载失败").slice(0, 14)}`;
          }

          setTimeout(() => {
            btn.classList.remove("success", "loading", "error");
            btn.innerHTML = origContent;
          }, 2500);
        });

        if (mountCardButton(noteEl, btn)) {
          noteEl.setAttribute("data-clipdown-injected", "true");
        }
      });
    }

    // 4. YouTube 专属下载通道 (播放详情页操作栏 + Shorts 侧边栏)
    if (IS_YOUTUBE) {
      document.querySelectorAll("ytd-thumbnail .clipdown-card-dl-btn, #thumbnail .clipdown-card-dl-btn, .thumbnail-container .clipdown-card-dl-btn").forEach((b) => b.remove());

      // 4.1 播放详情页操作栏按钮
      if (window.location.pathname === "/watch") {
        const actionsHost = document.querySelector("#actions #top-level-buttons-computed, ytd-watch-metadata #actions");
        if (actionsHost && !actionsHost.querySelector(".clipdown-yt-action-btn")) {
          const ytBtn = document.createElement("button");
          ytBtn.type = "button";
          ytBtn.className = "clipdown-yt-action-btn";
          ytBtn.title = "ClipDown 电脑直接下载 YouTube 视频";
          ytBtn.innerHTML = `
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
              <path d="M12 2v13M17 10l-5 5-5-5"/>
              <path d="M20 21H4"/>
            </svg>
            <span>ClipDown 下载</span>
          `;
          ytBtn.addEventListener("click", async (e) => {
            e.stopPropagation();
            e.preventDefault();
            if (ytBtn.disabled) return;
            const origHtml = ytBtn.innerHTML;
            ytBtn.classList.remove("success", "error");
            ytBtn.innerHTML = `<span class="clipdown-inline-spinner"></span> 正在抓取流...`;
            ytBtn.disabled = true;
            try {
              const inpageData = sniffPageMedia();
              const res = await safeSendMessage({
                action: "DOWNLOAD_CURRENT_TAB_PC",
                inpageData
              });
              if (res && res.success) {
                ytBtn.textContent = "✓ 已开始下载";
                ytBtn.classList.add("success");
              } else {
                ytBtn.textContent = `❌ ${res?.error || "下载失败"}`;
                ytBtn.classList.add("error");
              }
            } catch (_) {
              ytBtn.textContent = "❌ 下载异常";
              ytBtn.classList.add("error");
            }
            setTimeout(() => {
              ytBtn.disabled = false;
              ytBtn.classList.remove("success", "error");
              ytBtn.innerHTML = origHtml;
            }, 3000);
          });
          actionsHost.prepend(ytBtn);
        }
      }

      // 4.2 YouTube Shorts 右侧操作栏下载按钮（精准定位 [is-active] 活动视频）
      if (window.location.pathname.includes("/shorts/")) {
        const shortsActions =
          document.querySelector("ytd-reel-video-renderer[is-active] #actions, ytd-reel-video-renderer[is-active] ytd-reel-player-overlay-renderer #actions") ||
          document.querySelector("ytd-reel-player-overlay-renderer #actions, ytd-reel-video-renderer #actions");
        if (shortsActions && !shortsActions.querySelector(".clipdown-shorts-dl-btn")) {
          const sBtn = document.createElement("button");
          sBtn.type = "button";
          sBtn.className = "clipdown-shorts-dl-btn";
          sBtn.title = "ClipDown 一键下载此 Shorts 视频";
          sBtn.innerHTML = `
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="#fff" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
              <path d="M12 2v13M17 10l-5 5-5-5"/>
              <path d="M20 21H4"/>
            </svg>
            <span style="font-size:11px; margin-top:2px;">下载</span>
          `;
          sBtn.addEventListener("click", async (e) => {
            e.stopPropagation();
            e.preventDefault();
            if (sBtn.disabled) return;
            sBtn.disabled = true;
            sBtn.classList.remove("success", "error");
            const span = sBtn.querySelector("span");
            if (span) span.textContent = "解析中";
            try {
              const inpageData = sniffPageMedia();
              const res = await safeSendMessage({
                action: "DOWNLOAD_CURRENT_TAB_PC",
                inpageData
              });
              if (res && res.success) {
                sBtn.classList.add("success");
                if (span) span.textContent = "已开始";
              } else {
                sBtn.classList.add("error");
                if (span) span.textContent = "失败";
                sBtn.title = res?.error || "下载失败";
              }
            } catch (_) {
              sBtn.classList.add("error");
              if (span) span.textContent = "异常";
            }
            setTimeout(() => {
              sBtn.disabled = false;
              sBtn.classList.remove("success", "error");
              sBtn.title = "ClipDown 一键下载此 Shorts 视频";
              if (span) span.textContent = "下载";
            }, 2500);
          });
          shortsActions.appendChild(sBtn);
        }
      }
    }
  }

  // ── 全局悬浮挂件、点赞监控与全页面采集体系 ───────────────────────────────────
  function injectFloatingWidget() {
    if (!document.body || document.getElementById("clipdown-floating-widget")) return;

    const widget = document.createElement("div");
    widget.id = "clipdown-floating-widget";
    widget.className = "clipdown-floating-widget";
    widget.innerHTML = `
      <div class="clipdown-float-btn" id="clipdown-float-trigger" title="ClipDown 媒体下载">
        <span class="clipdown-pulse"></span>
        <span class="clipdown-badge hidden" id="clipdown-badge">❤️ 0</span>
        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="#C084FC" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
          <path d="M12 2v12M17 9l-5 5-5-5"/>
          <path d="M20 21H4"/>
        </svg>
      </div>
      <div class="clipdown-float-panel hidden" id="clipdown-float-panel"></div>
    `;

    document.body.appendChild(widget);

    const trigger = widget.querySelector("#clipdown-float-trigger");
    const panel = widget.querySelector("#clipdown-float-panel");
    const badge = widget.querySelector("#clipdown-badge");

    let currentMode = computeDefaultMode();
    let downloadConfig = { downloadSubfolder: "ClipDown", groupByPlatform: true, promptSaveAs: false };

    // 全页面采集运行时状态
    let accumulatedHarvesterMap = new Map();
    const uncheckedHarvesterCodes = new Set();
    let isAutoScanning = false;
    let autoScanInterval = null;
    let harvesterFilter = "all";

    function stopAutoScan(shouldRerender = false) {
      const wasScanning = isAutoScanning;
      isAutoScanning = false;
      if (autoScanInterval) {
        clearInterval(autoScanInterval);
        autoScanInterval = null;
      }
      if (shouldRerender && wasScanning && !panel.classList.contains("hidden") && currentMode === "page_full") {
        renderPageHarvesterPanel();
      }
    }

    panelCommandHandler = (action) => {
      if (action === "OPEN_HARVESTER_MODE") {
        currentMode = "page_full";
        panel.classList.remove("hidden");
        renderCurrentPanel();
      } else if (action === "OPEN_LIKED_MODE") {
        stopAutoScan(false);
        currentMode = "liked";
        panel.classList.remove("hidden");
        renderCurrentPanel();
      }
    };

    onSpaNavigateHook = () => {
      stopAutoScan(false);
      accumulatedHarvesterMap.clear();
      uncheckedHarvesterCodes.clear();
      currentMode = computeDefaultMode();
      if (!panel.classList.contains("hidden")) {
        renderCurrentPanel();
      }
    };

    // 读取与 SW 一致的 camelCase 配置键，并监听实时变化
    chrome.storage.local.get(["downloadSubfolder", "groupByPlatform", "promptSaveAs"], (res) => {
      if (res) {
        if (res.downloadSubfolder !== undefined) downloadConfig.downloadSubfolder = String(res.downloadSubfolder).trim();
        if (res.groupByPlatform !== undefined) downloadConfig.groupByPlatform = res.groupByPlatform !== false;
        if (res.promptSaveAs !== undefined) downloadConfig.promptSaveAs = !!res.promptSaveAs;
      }
    });

    chrome.storage.onChanged?.addListener((changes, areaName) => {
      if (areaName !== "local") return;
      if (changes.downloadSubfolder) {
        downloadConfig.downloadSubfolder = String(changes.downloadSubfolder.newValue ?? "ClipDown").trim();
      }
      if (changes.groupByPlatform) {
        downloadConfig.groupByPlatform = changes.groupByPlatform.newValue !== false;
      }
      if (changes.promptSaveAs) {
        downloadConfig.promptSaveAs = !!changes.promptSaveAs;
      }
    });

    async function updateBadge() {
      let pendingCount = 0;
      try {
        if (IS_INSTAGRAM) {
          const { ins_liked_posts = [], ins_downloaded_posts = [] } = await chrome.storage.local.get([
            "ins_liked_posts",
            "ins_downloaded_posts"
          ]);
          pendingCount = ins_liked_posts.filter((p) => !ins_downloaded_posts.includes(p.shortcode)).length;
        } else if (IS_X) {
          const { x_liked_posts = [], x_downloaded_posts = [] } = await chrome.storage.local.get([
            "x_liked_posts",
            "x_downloaded_posts"
          ]);
          pendingCount = x_liked_posts.filter((p) => !x_downloaded_posts.includes(p.shortcode)).length;
        }
      } catch (_) {}

      if (pendingCount > 0) {
        badge.textContent = `❤️ ${pendingCount}`;
        badge.classList.remove("hidden");
      } else {
        badge.classList.add("hidden");
      }
    }
    refreshBadge = updateBadge;
    updateBadge();

    function closePanel() {
      stopAutoScan(false);
      panel.classList.add("hidden");
    }

    trigger.addEventListener("click", (e) => {
      e.stopPropagation();
      const isHidden = panel.classList.contains("hidden");
      if (isHidden) {
        panel.classList.remove("hidden");
        renderCurrentPanel();
      } else {
        closePanel();
      }
    });

    document.addEventListener("click", (e) => {
      if (!widget.contains(e.target) && !panel.classList.contains("hidden")) {
        closePanel();
      }
    });

    function renderCurrentPanel() {
      if (currentMode === "liked") {
        renderLikedPanel();
      } else if (currentMode === "page_full") {
        renderPageHarvesterPanel();
      } else {
        renderSingleMediaPanel();
      }
    }

    function renderHeaderTools(active) {
      const hasLiked = IS_INSTAGRAM || IS_X;
      return `
        <div class="clipdown-header-tools">
          <button type="button" class="clipdown-tool-btn ${active === "single_media" ? "active" : ""}" id="clipdown-mode-single" title="单篇嗅探模式">🔍</button>
          ${hasLiked ? `<button type="button" class="clipdown-tool-btn ${active === "liked" ? "active" : ""}" id="clipdown-mode-liked" title="点赞待下载清单">❤️</button>` : ""}
          <button type="button" class="clipdown-tool-btn ${active === "page_full" ? "active" : ""}" id="clipdown-mode-page" title="全页面/主页采集">📦</button>
          <button type="button" class="clipdown-tool-btn" id="clipdown-btn-close" title="收起">×</button>
        </div>
      `;
    }

    function bindHeaderToolEvents() {
      panel.querySelector("#clipdown-btn-close")?.addEventListener("click", (e) => {
        e.stopPropagation();
        closePanel();
      });
      panel.querySelector("#clipdown-mode-single")?.addEventListener("click", (e) => {
        e.stopPropagation();
        stopAutoScan(false);
        currentMode = "single_media";
        renderCurrentPanel();
      });
      panel.querySelector("#clipdown-mode-liked")?.addEventListener("click", (e) => {
        e.stopPropagation();
        stopAutoScan(false);
        currentMode = "liked";
        renderCurrentPanel();
      });
      panel.querySelector("#clipdown-mode-page")?.addEventListener("click", (e) => {
        e.stopPropagation();
        currentMode = "page_full";
        renderCurrentPanel();
      });
    }

    function computeDisplayFolder(platformLabel) {
      const parts = ["Downloads"];
      if (downloadConfig.downloadSubfolder) parts.push(downloadConfig.downloadSubfolder);
      if (downloadConfig.groupByPlatform && platformLabel) parts.push(platformLabel);
      return parts.join("/");
    }

    // ── 模式 1：点赞监控待下载清单（Instagram / X）─────────────────────────────
    async function renderLikedPanel() {
      const isX = IS_X;
      const platformKey = isX ? "X (Twitter)" : "Instagram";
      const storageKeyLiked = isX ? "x_liked_posts" : "ins_liked_posts";
      const storageKeyDownloaded = isX ? "x_downloaded_posts" : "ins_downloaded_posts";

      const store = await chrome.storage.local.get([storageKeyLiked, storageKeyDownloaded]);
      const likedPosts = store[storageKeyLiked] || [];
      const downloadedPosts = store[storageKeyDownloaded] || [];

      const folderName = isX ? "X (Twitter)" : "Instagram";
      const subfolder = computeDisplayFolder(folderName);
      const pendingCount = likedPosts.filter((p) => !downloadedPosts.includes(p.shortcode)).length;

      panel.innerHTML = `
        <div class="clipdown-panel-header">
          <div class="clipdown-badge-row">
            <span class="clipdown-pill clipdown-pill-brand">${escapeHtml(platformKey)}</span>
            <span class="clipdown-pill clipdown-pill-sub">❤️ 点赞待下载清单</span>
          </div>
          ${renderHeaderTools("liked")}
        </div>

        <div class="clipdown-toolbar-row">
          <span style="color:#CBD5E1; font-weight:600;">共 ${likedPosts.length} 条已点赞 · <strong style="color:#C084FC;">${pendingCount} 待下载</strong></span>
          <div>
            <button type="button" class="clipdown-text-btn" id="btn-select-all">全选</button>
            <button type="button" class="clipdown-text-btn" id="btn-unselect-all">取消全选</button>
          </div>
        </div>

        <div class="clipdown-liked-list" id="clipdown-liked-list">
          ${likedPosts.length > 0 ? likedPosts.map((post) => {
            const isDownloaded = downloadedPosts.includes(post.shortcode);
            const hasVideo = post.isVideo || post.hasVideo || (post.items && post.items.some((x) => x.type === "video"));
            const mediaTypeStr = hasVideo ? "🎬 视频" : `🖼️ ${(post.items || []).length || 1}张原图`;
            const safeCode = escapeHtml(post.shortcode);
            const safeCover = safeImageSrc(post.cover || post.coverUrl);
            return `
              <div class="clipdown-liked-item ${isDownloaded ? "is-downloaded" : ""}" data-shortcode="${safeCode}">
                <input type="checkbox" class="clipdown-post-check" data-shortcode="${safeCode}" ${!isDownloaded ? "checked" : ""} />
                ${safeCover ? `<img src="${safeCover}" class="clipdown-post-thumb" title="首图预览" />` : `<div class="clipdown-post-thumb"></div>`}
                <div class="clipdown-post-info">
                  <div class="clipdown-post-author">@${escapeHtml(post.author)}</div>
                  <div class="clipdown-post-title" title="${escapeHtml(post.title)}">${escapeHtml(post.title)}</div>
                  <div class="clipdown-post-meta">
                    <span>${mediaTypeStr}</span>
                    ${isDownloaded ? `<span class="clipdown-tag-downloaded">已下载</span>` : `<span class="clipdown-tag-pending">待下载</span>`}
                  </div>
                </div>
              </div>
            `;
          }).join("") : `
            <div class="clipdown-empty-text">
              <div style="font-size: 24px; margin-bottom: 6px;">❤️</div>
              <strong style="color: #FFFFFF; font-size: 13px;">${escapeHtml(platformKey)} 智能点赞监控中</strong><br/>
              刷动态时点赞（点击爱心 ❤️ 或双击），已点赞的内容将自动捕获并在此显示首图，一键下载！
            </div>
          `}
        </div>

        <div class="clipdown-panel-actions">
          <button type="button" class="clipdown-action-btn clipdown-btn-batch" id="btn-download-selected-posts">
            💻 一键下载选中的点赞内容
          </button>
          <div style="display:flex; justify-content:space-between; align-items:center;">
            <button type="button" class="clipdown-text-btn" id="btn-clear-downloaded" style="font-size:11px; color:#94A3B8;">清空已下载记录</button>
            <button type="button" class="clipdown-text-btn" id="btn-clear-all-liked" style="font-size:11px; color:#94A3B8;">清空全部点赞列表</button>
          </div>
        </div>

        <div class="clipdown-panel-footer">
          <span class="clipdown-footer-path">📂 存至: <strong>${escapeHtml(subfolder)}</strong></span>
        </div>
      `;

      bindHeaderToolEvents();

      const checkBoxes = panel.querySelectorAll(".clipdown-post-check");
      const btnSelectAll = panel.querySelector("#btn-select-all");
      const btnUnselectAll = panel.querySelector("#btn-unselect-all");
      const btnDownloadSelected = panel.querySelector("#btn-download-selected-posts");

      function updateDownloadBtnCount() {
        const checkedCount = Array.from(checkBoxes).filter((cb) => cb.checked).length;
        if (btnDownloadSelected) {
          btnDownloadSelected.textContent = checkedCount > 0
            ? `💻 一键下载选中的 ${checkedCount} 项`
            : "请先勾选要下载的内容";
          btnDownloadSelected.disabled = checkedCount === 0;
        }
      }

      btnSelectAll?.addEventListener("click", (e) => {
        e.stopPropagation();
        checkBoxes.forEach((cb) => { cb.checked = true; });
        updateDownloadBtnCount();
      });
      btnUnselectAll?.addEventListener("click", (e) => {
        e.stopPropagation();
        checkBoxes.forEach((cb) => { cb.checked = false; });
        updateDownloadBtnCount();
      });
      checkBoxes.forEach((cb) => cb.addEventListener("change", updateDownloadBtnCount));
      updateDownloadBtnCount();

      btnDownloadSelected?.addEventListener("click", async (e) => {
        e.stopPropagation();
        const selectedCodes = Array.from(checkBoxes).filter((cb) => cb.checked).map((cb) => cb.dataset.shortcode);
        if (selectedCodes.length === 0) return;

        const postsToDownload = likedPosts.filter((p) => selectedCodes.includes(p.shortcode));
        if (postsToDownload.length === 0) return;

        btnDownloadSelected.disabled = true;
        btnDownloadSelected.textContent = `⏳ 正在解析并下载 ${postsToDownload.length} 项...`;

        const targetPlatform = isX ? "x" : "instagram";
        const succeededCodes = [];
        let failedCount = 0;

        for (const post of postsToDownload) {
          try {
            let items = normalizeMediaItems(post);
            const isNumericX = isX && /^\d+$/.test(String(post.shortcode || ""));
            if (isX && isNumericX && (post.needsResolve || post.hasVideo || post.isVideo || !items.length)) {
              const resolved = await safeSendMessage({ action: "RESOLVE_MEDIA", url: post.url, inpageData: post });
              if (resolved?.success && resolved.data) {
                const rItems = normalizeMediaItems(resolved.data);
                const vids = rItems.filter((x) => x.type === "video" && !x.isPlaylist);
                const imgs = rItems.filter((x) => x.type === "image");
                if (vids.length) items = [vids[0], ...imgs];
                else if (rItems.length) items = rItems;
              }
            } else if (!isX && (post.needsResolve || post.isCarousel || post.isVideo || items.length <= 1)) {
              const resolved = await safeSendMessage({
                action: "RESOLVE_INSTAGRAM_POST",
                shortcode: post.shortcode,
                inpageItems: items
              });
              if (resolved?.success && resolved.data?.items?.length) {
                items = resolved.data.items;
              }
            }

            if (!items.length && isSafeHttpUrl(post.cover || post.coverUrl) && !(post.hasVideo || post.isVideo)) {
              items = [{ url: post.cover || post.coverUrl, type: "image", label: "原图", ext: "jpg" }];
            }

            await downloadPostItemsToPc(items, post.title || `${targetPlatform}_Post`, targetPlatform);
            succeededCodes.push(post.shortcode);
          } catch (err) {
            console.warn("Liked post download failed:", post.shortcode, err);
            failedCount++;
          }
        }

        if (succeededCodes.length > 0) {
          const updatedDownloaded = Array.from(new Set([...downloadedPosts, ...succeededCodes]));
          const updateObj = {};
          updateObj[storageKeyDownloaded] = updatedDownloaded;
          await chrome.storage.local.set(updateObj);
          btnDownloadSelected.classList.add("clipdown-btn-success");
          btnDownloadSelected.textContent = failedCount > 0
            ? `✓ 成功 ${succeededCodes.length} 项，失败 ${failedCount} 项`
            : `✓ 已开始下载 ${succeededCodes.length} 项点赞内容`;
          updateBadge();
        } else {
          btnDownloadSelected.textContent = `❌ 下载失败 (${failedCount} 项未能解析)`;
        }

        setTimeout(() => {
          renderLikedPanel();
        }, 2000);
      });

      panel.querySelector("#btn-clear-downloaded")?.addEventListener("click", async (e) => {
        e.stopPropagation();
        const remainingLiked = likedPosts.filter((p) => !downloadedPosts.includes(p.shortcode));
        const obj = {};
        obj[storageKeyLiked] = remainingLiked;
        await chrome.storage.local.set(obj);
        renderLikedPanel();
        updateBadge();
      });

      panel.querySelector("#btn-clear-all-liked")?.addEventListener("click", async (e) => {
        e.stopPropagation();
        const obj = {};
        obj[storageKeyLiked] = [];
        await chrome.storage.local.set(obj);
        renderLikedPanel();
        updateBadge();
      });
    }

    // ── 模式 2：全页面/主页资源深度采集与双端批量下载 ───────────────────────────
    function renderPageHarvesterPanel() {
      const prevList = panel.querySelector("#clipdown-harvester-list");
      const prevScrollTop = prevList ? prevList.scrollTop : 0;

      const currentViewportItems = harvestCurrentPageItems();
      currentViewportItems.forEach((item) => {
        if (!accumulatedHarvesterMap.has(item.shortcode)) {
          accumulatedHarvesterMap.set(item.shortcode, item);
        }
      });

      const allItems = Array.from(accumulatedHarvesterMap.values());
      const filteredItems = allItems.filter((item) => {
        const isVid = item.items?.some((x) => x.type === "video") || item.isVideo || item.hasVideo;
        if (harvesterFilter === "video") return isVid;
        if (harvesterFilter === "image") return !isVid;
        return true;
      });

      const videoCount = allItems.filter((item) => item.items?.some((x) => x.type === "video") || item.isVideo || item.hasVideo).length;
      const imageCount = allItems.length - videoCount;

      let platformName = "网页";
      if (IS_X) platformName = "X (Twitter)";
      else if (IS_INSTAGRAM) platformName = "Instagram";
      else if (IS_XIAOHONGSHU) platformName = "小红书";
      else if (IS_YOUTUBE) platformName = "YouTube";

      const subfolder = computeDisplayFolder(`${platformName}_Batch`);

      panel.innerHTML = `
        <div class="clipdown-panel-header">
          <div class="clipdown-badge-row">
            <span class="clipdown-pill clipdown-pill-brand">${escapeHtml(platformName)}</span>
            <span class="clipdown-pill clipdown-pill-sub">📦 全页面批量采集</span>
          </div>
          ${renderHeaderTools("page_full")}
        </div>

        <div class="clipdown-harvester-bar">
          <button type="button" class="clipdown-scan-btn ${isAutoScanning ? "clipdown-btn-scanning" : ""}" id="btn-toggle-auto-scan">
            ${isAutoScanning ? "⏹️ 正在深度滚动扫描...点击停止" : "⚡ 自动向下滚动深度扫描"}
          </button>
        </div>

        <div class="clipdown-toolbar-row" style="margin-top: 6px;">
          <div class="clipdown-filter-chips">
            <span class="clipdown-filter-chip ${harvesterFilter === "all" ? "active" : ""}" data-filter="all">全部 ${allItems.length}</span>
            <span class="clipdown-filter-chip ${harvesterFilter === "video" ? "active" : ""}" data-filter="video">🎬 视频 ${videoCount}</span>
            <span class="clipdown-filter-chip ${harvesterFilter === "image" ? "active" : ""}" data-filter="image">🖼️ 图文 ${imageCount}</span>
          </div>
          <div class="clipdown-sel-actions">
            <button type="button" class="clipdown-text-btn" id="btn-harvester-select-all">全选</button>
            <button type="button" class="clipdown-text-btn" id="btn-harvester-unselect-all">取消</button>
          </div>
        </div>

        <div class="clipdown-liked-list" id="clipdown-harvester-list">
          ${filteredItems.length > 0 ? filteredItems.map((item) => {
            const isVideo = item.items?.some((x) => x.type === "video") || item.isVideo || item.hasVideo;
            const typeText = isVideo ? "🎬 视频" : `🖼️ ${item.items?.length || 1}图`;
            const safeCode = escapeHtml(item.shortcode);
            const safeCover = safeImageSrc(item.cover || item.coverUrl);
            const isChecked = !uncheckedHarvesterCodes.has(item.shortcode);
            return `
              <div class="clipdown-liked-item" data-shortcode="${safeCode}">
                <input type="checkbox" class="clipdown-harvester-check" data-shortcode="${safeCode}" ${isChecked ? "checked" : ""} />
                ${safeCover ? `<img src="${safeCover}" class="clipdown-post-thumb" title="预览" />` : `<div class="clipdown-post-thumb"></div>`}
                <div class="clipdown-post-info">
                  <div class="clipdown-post-author">@${escapeHtml(item.author)}</div>
                  <div class="clipdown-post-title" title="${escapeHtml(item.title)}">${escapeHtml(item.title)}</div>
                  <div class="clipdown-post-meta">
                    <span>${typeText}</span>
                    <span class="clipdown-tag-pending">${item.needsResolve ? "自动解析" : "待下载"}</span>
                  </div>
                </div>
              </div>
            `;
          }).join("") : `
            <div class="clipdown-empty-text">
              <div style="font-size: 24px; margin-bottom: 6px;">📦</div>
              <strong style="color: #FFFFFF; font-size: 13px;">点击上方按钮自动向下滚动扫描</strong><br/>
              支持博主主页、个人点赞页、媒体页。自动深度抓取页面所有卡片！
            </div>
          `}
        </div>

        <div class="clipdown-panel-actions">
          <button type="button" class="clipdown-action-btn clipdown-btn-batch" id="btn-download-harvester-pc">
            💻 一键下载全部选中的 ${filteredItems.length} 项到电脑
          </button>
          <button type="button" class="clipdown-action-btn clipdown-btn-mobile" id="btn-push-harvester-mobile">
            🚀 全量推送到手机下载 (${filteredItems.length} 项)
          </button>
        </div>

        <div class="clipdown-panel-footer">
          <span class="clipdown-footer-path">📂 存至: <strong>${escapeHtml(subfolder)}</strong></span>
        </div>
      `;

      const nextList = panel.querySelector("#clipdown-harvester-list");
      if (nextList && prevScrollTop > 0) {
        nextList.scrollTop = prevScrollTop;
      }

      bindHeaderToolEvents();

      panel.querySelector("#btn-toggle-auto-scan")?.addEventListener("click", (e) => {
        e.stopPropagation();
        if (isAutoScanning) {
          stopAutoScan(true);
        } else {
          startAutoScan();
        }
      });

      function startAutoScan() {
        stopAutoScan(false);
        isAutoScanning = true;
        let noNewCount = 0;

        autoScanInterval = setInterval(() => {
          window.scrollBy({ top: 900, behavior: "smooth" });

          const newlyFound = harvestCurrentPageItems();
          let added = 0;
          newlyFound.forEach((it) => {
            if (!accumulatedHarvesterMap.has(it.shortcode)) {
              accumulatedHarvesterMap.set(it.shortcode, it);
              added++;
            }
          });

          const totalScrollHeight = Math.max(
            document.documentElement?.scrollHeight || 0,
            document.body?.scrollHeight || 0
          );
          const atBottom = window.innerHeight + window.scrollY >= totalScrollHeight - 80;

          if (added === 0) {
            noNewCount++;
            if (noNewCount >= 12 || (atBottom && noNewCount >= 3)) {
              stopAutoScan(true);
              return;
            }
          } else {
            noNewCount = 0;
          }

          if (!panel.classList.contains("hidden") && currentMode === "page_full") {
            renderPageHarvesterPanel();
          }
        }, 900);

        renderPageHarvesterPanel();
      }

      panel.querySelectorAll(".clipdown-filter-chip").forEach((chip) => {
        chip.addEventListener("click", (e) => {
          e.stopPropagation();
          harvesterFilter = chip.dataset.filter;
          renderPageHarvesterPanel();
        });
      });

      const checkBoxes = panel.querySelectorAll(".clipdown-harvester-check");
      const btnDownloadPc = panel.querySelector("#btn-download-harvester-pc");
      const btnPushMobile = panel.querySelector("#btn-push-harvester-mobile");

      function updateHarvesterButtons() {
        const checkedCount = Array.from(checkBoxes).filter((cb) => cb.checked).length;
        if (btnDownloadPc) {
          btnDownloadPc.textContent = checkedCount > 0
            ? `💻 一键下载全部选中的 ${checkedCount} 项到电脑`
            : "请先勾选要下载的作品";
          btnDownloadPc.disabled = checkedCount === 0;
        }
        if (btnPushMobile) {
          btnPushMobile.textContent = checkedCount > 0
            ? `🚀 全量推送到手机下载 (${checkedCount} 项)`
            : "请先勾选要推送的作品";
          btnPushMobile.disabled = checkedCount === 0;
        }
      }

      panel.querySelector("#btn-harvester-select-all")?.addEventListener("click", (e) => {
        e.stopPropagation();
        checkBoxes.forEach((cb) => {
          cb.checked = true;
          uncheckedHarvesterCodes.delete(cb.dataset.shortcode);
        });
        updateHarvesterButtons();
      });

      panel.querySelector("#btn-harvester-unselect-all")?.addEventListener("click", (e) => {
        e.stopPropagation();
        checkBoxes.forEach((cb) => {
          cb.checked = false;
          uncheckedHarvesterCodes.add(cb.dataset.shortcode);
        });
        updateHarvesterButtons();
      });

      checkBoxes.forEach((cb) => {
        cb.addEventListener("change", () => {
          if (cb.checked) uncheckedHarvesterCodes.delete(cb.dataset.shortcode);
          else uncheckedHarvesterCodes.add(cb.dataset.shortcode);
          updateHarvesterButtons();
        });
      });
      updateHarvesterButtons();

      btnDownloadPc?.addEventListener("click", async (e) => {
        e.stopPropagation();
        const selectedCodes = Array.from(checkBoxes).filter((cb) => cb.checked).map((cb) => cb.dataset.shortcode);
        const selectedItems = allItems
          .filter((it) => selectedCodes.includes(it.shortcode))
          .map((it) => ({
            ...it,
            cover: it.cover || it.coverUrl || "",
            coverUrl: it.coverUrl || it.cover || ""
          }));
        if (selectedItems.length === 0) return;

        btnDownloadPc.disabled = true;
        btnDownloadPc.textContent = `⏳ 正在解析并下载 ${selectedItems.length} 项作品...`;

        const res = await safeSendMessage({
          action: "DOWNLOAD_PAGE_BATCH",
          posts: selectedItems,
          platform: platformName
        });

        if (res && res.success && (res.count === undefined || res.count > 0)) {
          btnDownloadPc.classList.add("clipdown-btn-success");
          btnDownloadPc.textContent = `✓ 已开始下载 ${res.count || selectedItems.length} 项作品！`;
        } else {
          btnDownloadPc.textContent = `❌ ${res?.error || "批量下载失败 (0 项成功)"}`;
        }
        setTimeout(() => {
          updateHarvesterButtons();
          btnDownloadPc.classList.remove("clipdown-btn-success");
        }, 2500);
      });

      btnPushMobile?.addEventListener("click", async (e) => {
        e.stopPropagation();
        const selectedCodes = Array.from(checkBoxes).filter((cb) => cb.checked).map((cb) => cb.dataset.shortcode);
        const selectedItems = allItems
          .filter((it) => selectedCodes.includes(it.shortcode))
          .map((it) => ({
            ...it,
            cover: it.cover || it.coverUrl || "",
            coverUrl: it.coverUrl || it.cover || ""
          }));
        if (selectedItems.length === 0) return;

        btnPushMobile.disabled = true;
        btnPushMobile.textContent = `🚀 正在全量推送 ${selectedItems.length} 项到手机...`;

        const res = await safeSendMessage({
          action: "PUSH_BATCH_TO_PHONE",
          posts: selectedItems
        });

        if (res && res.success) {
          btnPushMobile.textContent = `✓ 成功推送 ${selectedItems.length} 项到手机队列！`;
          btnPushMobile.classList.add("clipdown-btn-success");
        } else {
          btnPushMobile.textContent = `❌ ${res?.error || "推送失败 (请确认手机 ClipDown 配对)"}`;
        }
        setTimeout(() => {
          updateHarvesterButtons();
          btnPushMobile.classList.remove("clipdown-btn-success");
        }, 2500);
      });
    }

    // ── 模式 3：通用单篇嗅探面板 ─────────────────────────────────────────────
    async function renderSingleMediaPanel() {
      panel.innerHTML = `
        <div class="clipdown-panel-header">
          <div class="clipdown-badge-row">
            <span class="clipdown-pill clipdown-pill-brand">网页探测</span>
            <span class="clipdown-pill clipdown-pill-sub">单帖深度解析</span>
          </div>
          ${renderHeaderTools("single_media")}
        </div>
        <div class="clipdown-loading-box">
          <div class="clipdown-spinner"></div>
          <div class="clipdown-loading-text">正在深度解析清晰度与媒体流...</div>
        </div>
      `;

      bindHeaderToolEvents();

      const inpageData = sniffPageMedia();
      const resp = await safeSendMessage({
        action: "RESOLVE_MEDIA",
        url: window.location.href,
        inpageData
      });

      if (panel.classList.contains("hidden") || currentMode !== "single_media") return;

      if (resp && resp.success && resp.data) {
        renderResolvedSingleMedia(resp.data, inpageData?.fallbackThumbnail || "");
      } else if (inpageData) {
        const normalized = {
          ...inpageData,
          items: normalizeMediaItems(inpageData)
        };
        renderResolvedSingleMedia(normalized, inpageData.fallbackThumbnail || "");
      } else {
        renderEmptySingleMedia();
      }
    }

    function renderResolvedSingleMedia(data, fallbackThumb = "") {
      const platformName = data.platformName || data.name || "媒体下载";
      const title = (data.title || "ClipDown 媒体").trim();
      const rawCover = data.cover || data.coverUrl || data.thumbnail || (data.images && data.images[0]) || "";
      const safeCover = safeImageSrc(rawCover);
      const items = normalizeMediaItems(data);
      const imageCount = items.filter((x) => x.type === "image").length;
      const hasVideo = items.some((x) => x.type === "video");

      let typeBadge = "在线媒体";
      if (hasVideo && imageCount > 0) typeBadge = `视频 + ${imageCount}图`;
      else if (hasVideo) typeBadge = "🎬 视频媒体";
      else if (imageCount > 0) typeBadge = `🖼️ ${imageCount}张原图`;

      const subfolder = computeDisplayFolder(platformName);

      panel.innerHTML = `
        <div class="clipdown-panel-header">
          <div class="clipdown-badge-row">
            <span class="clipdown-pill clipdown-pill-brand">${escapeHtml(platformName)}</span>
            <span class="clipdown-pill clipdown-pill-sub">${escapeHtml(typeBadge)}</span>
          </div>
          ${renderHeaderTools("single_media")}
        </div>

        <div class="clipdown-media-row">
          ${safeCover ? `<img src="${safeCover}" class="clipdown-media-cover" id="clipdown-single-cover" alt="Cover" />` : ""}
          <div class="clipdown-media-title" title="${escapeHtml(title)}">${escapeHtml(title)}</div>
        </div>

        <div class="clipdown-streams-list" id="clipdown-streams-list">
          ${items.length > 0 ? items.map((item, idx) => `
            <div class="clipdown-stream-item">
              <span class="clipdown-stream-label" title="${escapeHtml(item.label)}">${escapeHtml(item.label)}</span>
              <button type="button" class="clipdown-dl-btn" data-idx="${idx}">💻 下载</button>
            </div>
          `).join("") : `
            <div class="clipdown-empty-text">未直接探测到音视频直链，支持推送到手机下载</div>
          `}
        </div>

        <div class="clipdown-panel-actions">
          ${imageCount > 1 ? `
            <button type="button" class="clipdown-action-btn clipdown-btn-batch" id="clipdown-batch-btn">
              📦 一键下载全部 ${imageCount} 张原图
            </button>
          ` : ""}
          <button type="button" class="clipdown-action-btn clipdown-btn-mobile" id="clipdown-mobile-btn">
            🚀 推送到手机下载
          </button>
        </div>

        <div class="clipdown-panel-footer">
          <span class="clipdown-footer-path">📂 存至: <strong>${escapeHtml(subfolder)}</strong></span>
        </div>
      `;

      // YouTube maxresdefault.jpg -> hqdefault.jpg 封面回退
      const coverImg = panel.querySelector("#clipdown-single-cover");
      if (coverImg) {
        coverImg.addEventListener("error", () => {
          if (fallbackThumb && isSafeHttpUrl(fallbackThumb) && coverImg.src !== fallbackThumb) {
            coverImg.src = fallbackThumb;
          } else if (coverImg.src.includes("maxresdefault.jpg")) {
            coverImg.src = coverImg.src.replace("maxresdefault.jpg", "hqdefault.jpg");
          } else {
            coverImg.style.display = "none";
          }
        });
      }

      bindHeaderToolEvents();

      panel.querySelectorAll(".clipdown-dl-btn").forEach((btn) => {
        btn.addEventListener("click", async (e) => {
          e.stopPropagation();
          const idx = parseInt(btn.dataset.idx, 10);
          const item = items[idx];
          if (!item) return;

          const safeBase = sanitizeFilename(title, "ClipDown_Media", 40);
          const filename = `${safeBase}.${item.ext || (item.type === "video" ? "mp4" : "jpg")}`;
          const origText = btn.textContent;
          btn.disabled = true;
          btn.textContent = "⏳...";

          const res = await safeSendMessage({
            action: "DOWNLOAD_MEDIA_PC",
            url: item.url,
            filename,
            platform: data.platform
          });

          if (res && res.success) {
            btn.textContent = "✓ 已开始";
            btn.classList.add("clipdown-btn-success");
          } else {
            btn.textContent = "❌ 失败";
            btn.title = res?.error || "下载失败";
          }

          setTimeout(() => {
            btn.disabled = false;
            btn.textContent = origText;
            btn.classList.remove("clipdown-btn-success");
          }, 1800);
        });
      });

      const batchBtn = panel.querySelector("#clipdown-batch-btn");
      if (batchBtn) {
        batchBtn.addEventListener("click", async (e) => {
          e.stopPropagation();
          const images = items.filter((x) => x.type === "image");
          if (images.length === 0) return;

          const origText = batchBtn.textContent;
          batchBtn.disabled = true;
          batchBtn.textContent = "⏳ 正在启动批量下载...";

          const res = await safeSendMessage({
            action: "DOWNLOAD_BATCH_PC",
            items: images,
            baseTitle: sanitizeFilename(title, "ClipDown_Batch", 40),
            platform: data.platform
          });

          if (res && res.success && (res.count === undefined || res.count > 0)) {
            batchBtn.classList.add("clipdown-btn-success");
            batchBtn.textContent = `✓ 全部 ${res.count || images.length} 张原图已开始下载`;
          } else {
            batchBtn.textContent = `❌ ${res?.error || "批量下载失败"}`;
          }
          setTimeout(() => {
            batchBtn.disabled = false;
            batchBtn.textContent = origText;
            batchBtn.classList.remove("clipdown-btn-success");
          }, 2000);
        });
      }

      const mobileBtn = panel.querySelector("#clipdown-mobile-btn");
      if (mobileBtn) {
        mobileBtn.addEventListener("click", async (e) => {
          e.stopPropagation();
          const origText = mobileBtn.textContent;
          mobileBtn.disabled = true;
          mobileBtn.textContent = "正在推送...";

          const res = await safeSendMessage({
            action: "ENQUEUE_URL",
            url: window.location.href
          });
          if (res && res.success) {
            mobileBtn.textContent = "✓ 已推送到手机！";
            mobileBtn.classList.add("clipdown-btn-success");
          } else {
            mobileBtn.textContent = `❌ ${res?.error || "推送失败(请查配对)"}`;
          }
          setTimeout(() => {
            mobileBtn.disabled = false;
            mobileBtn.textContent = origText;
            mobileBtn.classList.remove("clipdown-btn-success");
          }, 2000);
        });
      }
    }

    function renderEmptySingleMedia() {
      panel.innerHTML = `
        <div class="clipdown-panel-header">
          <div class="clipdown-badge-row">
            <span class="clipdown-pill clipdown-pill-brand">当前页面</span>
            <span class="clipdown-pill clipdown-pill-sub">通用网页</span>
          </div>
          ${renderHeaderTools("single_media")}
        </div>
        <div class="clipdown-empty-text">未直接探测到下载流，可点击下方按钮推送到手机端深度解析</div>
        <div class="clipdown-panel-actions">
          <button type="button" class="clipdown-action-btn clipdown-btn-mobile" id="clipdown-mobile-btn">
            🚀 推送到手机下载
          </button>
        </div>
      `;
      bindHeaderToolEvents();
      const mobileBtn = panel.querySelector("#clipdown-mobile-btn");
      mobileBtn?.addEventListener("click", async (e) => {
        e.stopPropagation();
        const origText = mobileBtn.textContent;
        mobileBtn.disabled = true;
        mobileBtn.textContent = "正在推送...";
        const res = await safeSendMessage({ action: "ENQUEUE_URL", url: window.location.href });
        if (res && res.success) {
          mobileBtn.textContent = "✓ 已推送到手机！";
          mobileBtn.classList.add("clipdown-btn-success");
        } else {
          mobileBtn.textContent = `❌ ${res?.error || "推送失败(请查配对)"}`;
        }
        setTimeout(() => {
          mobileBtn.disabled = false;
          mobileBtn.textContent = origText;
          mobileBtn.classList.remove("clipdown-btn-success");
        }, 2000);
      });
    }

    // ── 精准点赞监听体系（仅响应真实点赞动作，严禁在 addedNodes 误触发历史已赞帖）──
    if (IS_INSTAGRAM) {
      function isIgLikeAria(label) {
        if (!label) return false;
        const lower = label.trim().toLowerCase();
        if (lower.includes("unlike") || lower.includes("取消")) return false;
        return lower === "like" || lower === "赞" || lower === "喜欢" || lower === "点赞";
      }

      function isIgUnlikeAria(label) {
        if (!label) return false;
        const lower = label.trim().toLowerCase();
        return lower === "unlike" || lower.includes("取消赞") || lower.includes("取消喜欢");
      }

      function onPostLiked(articleEl) {
        if (!articleEl) return;
        const postData = extractMediaFromInstagramArticle(articleEl);
        if (!postData || !postData.shortcode) return;

        enqueueStorageWrite(async () => {
          const { ins_liked_posts = [] } = await chrome.storage.local.get(["ins_liked_posts"]);
          const existingIdx = ins_liked_posts.findIndex((p) => p.shortcode === postData.shortcode);
          if (existingIdx >= 0) {
            ins_liked_posts[existingIdx] = postData;
          } else {
            ins_liked_posts.unshift(postData);
          }
          await chrome.storage.local.set({ ins_liked_posts: ins_liked_posts.slice(0, 60) });
          await updateBadge();

          badge.classList.add("clipdown-badge-heartbeat");
          setTimeout(() => badge.classList.remove("clipdown-badge-heartbeat"), 650);

          if (!panel.classList.contains("hidden") && currentMode === "liked") {
            renderLikedPanel();
          }
        });

        if (postData.needsResolve || postData.isCarousel || postData.isVideo || postData.items.length <= 1) {
          safeSendMessage({
            action: "RESOLVE_INSTAGRAM_POST",
            shortcode: postData.shortcode,
            inpageItems: postData.items
          }).then((resp) => {
            if (resp && resp.success && resp.data && Array.isArray(resp.data.items) && resp.data.items.length > 0) {
              postData.items = resp.data.items;
              postData.needsResolve = false;
              if (resp.data.title) postData.title = resp.data.title;
              if (resp.data.author) postData.author = resp.data.author;
              enqueueStorageWrite(async () => {
                const { ins_liked_posts = [] } = await chrome.storage.local.get(["ins_liked_posts"]);
                const idx = ins_liked_posts.findIndex((p) => p.shortcode === postData.shortcode);
                if (idx >= 0) {
                  ins_liked_posts[idx] = postData;
                  await chrome.storage.local.set({ ins_liked_posts });
                  if (!panel.classList.contains("hidden") && currentMode === "liked") {
                    renderLikedPanel();
                  }
                }
              });
            }
          });
        }
      }

      // 1. 严格匹配真正的 Like 按钮（仅 button / [role="button"]，不再匹配外层 div/span）
      document.addEventListener("click", (e) => {
        if (e.target.closest?.(".clipdown-floating-widget, .clipdown-card-dl-btn")) return;
        const btn = e.target.closest?.('button, [role="button"]');
        if (!btn) return;

        const ownAria = btn.getAttribute("aria-label") || "";
        const svgAria = btn.querySelector("svg")?.getAttribute("aria-label") || "";
        const svgTitle = btn.querySelector("svg title")?.textContent || "";
        const isLikeBtn = isIgLikeAria(ownAria) || isIgLikeAria(svgAria) || isIgLikeAria(svgTitle);

        if (isLikeBtn) {
          const article = btn.closest("article") || btn.closest("div[role='presentation']");
          if (article) {
            setTimeout(() => onPostLiked(article), 180);
          }
        }
      }, true);

      // 2. 双击媒体区域点赞（仅限图片/视频，排除文案区）
      document.addEventListener("dblclick", (e) => {
        if (e.target.closest?.(".clipdown-floating-widget, .clipdown-card-dl-btn")) return;
        const article = e.target.closest?.("article");
        if (!article) return;
        const onMedia = Boolean(e.target.closest?.("img, video, [role='presentation']") || e.target.querySelector?.("img, video"));
        if (onMedia) {
          setTimeout(() => onPostLiked(article), 200);
        }
      }, true);

      // 3. 仅监听属性从 Like -> Unlike 的真实状态切换（不监听 addedNodes，防止历史已赞帖灌满列表）
      const igLikeAttrObserver = new MutationObserver((mutations) => {
        for (const m of mutations) {
          if (m.type !== "attributes" || m.attributeName !== "aria-label") continue;
          const oldVal = m.oldValue || "";
          const newVal = m.target.getAttribute?.("aria-label") || "";
          if (isIgLikeAria(oldVal) && isIgUnlikeAria(newVal)) {
            const article = m.target.closest?.("article") || m.target.closest?.("div[role='presentation']");
            if (article) onPostLiked(article);
          }
        }
      });
      igLikeAttrObserver.observe(document.body, {
        subtree: true,
        attributes: true,
        attributeOldValue: true,
        attributeFilter: ["aria-label"]
      });
    }

    if (IS_X) {
      function onXTweetLiked(tweetEl) {
        if (!tweetEl) return;
        const tweetData = extractMediaFromXTweet(tweetEl);
        if (!tweetData || !tweetData.shortcode) return;

        enqueueStorageWrite(async () => {
          const { x_liked_posts = [] } = await chrome.storage.local.get(["x_liked_posts"]);
          const existingIdx = x_liked_posts.findIndex((p) => p.shortcode === tweetData.shortcode);
          if (existingIdx >= 0) {
            x_liked_posts[existingIdx] = tweetData;
          } else {
            x_liked_posts.unshift(tweetData);
          }
          await chrome.storage.local.set({ x_liked_posts: x_liked_posts.slice(0, 60) });
          await updateBadge();

          badge.classList.add("clipdown-badge-heartbeat");
          setTimeout(() => badge.classList.remove("clipdown-badge-heartbeat"), 650);

          if (!panel.classList.contains("hidden") && currentMode === "liked") {
            renderLikedPanel();
          }
        });
      }

      // 1. 点击真正的点赞按钮 [data-testid="like"]
      document.addEventListener("click", (e) => {
        if (e.target.closest?.(".clipdown-floating-widget, .clipdown-card-dl-btn")) return;
        const likeBtn = e.target.closest?.('[data-testid="like"]');
        if (likeBtn) {
          const tweetEl = likeBtn.closest('article[data-testid="tweet"]');
          if (tweetEl) {
            setTimeout(() => onXTweetLiked(tweetEl), 150);
          }
        }
      }, true);

      // 2. 仅监听 data-testid 从 "like" -> "unlike" 的真实状态切换（绝不监听 addedNodes）
      const xLikeAttrObserver = new MutationObserver((mutations) => {
        for (const m of mutations) {
          if (m.type !== "attributes" || m.attributeName !== "data-testid") continue;
          if (m.oldValue === "like" && m.target.getAttribute?.("data-testid") === "unlike") {
            const tweetEl = m.target.closest?.('article[data-testid="tweet"]');
            if (tweetEl) onXTweetLiked(tweetEl);
          }
        }
      });
      xLikeAttrObserver.observe(document.body, {
        subtree: true,
        attributes: true,
        attributeOldValue: true,
        attributeFilter: ["data-testid"]
      });
    }
  }

  // ── 统一防抖 MutationObserver（覆盖全部 4 大平台）+ SPA 导航监听 ─────────────
  let injectDebounceTimer = null;
  function scheduleCardInject(delay = 200) {
    if (injectDebounceTimer) clearTimeout(injectDebounceTimer);
    injectDebounceTimer = setTimeout(() => {
      injectDebounceTimer = null;
      injectCardDownloadButtons();
    }, delay);
  }

  function isClipDownMutationTarget(node) {
    if (!node || node.nodeType !== Node.ELEMENT_NODE) return false;
    return Boolean(
      node.closest?.(".clipdown-floating-widget, .clipdown-card-dl-btn, .clipdown-yt-action-btn, .clipdown-shorts-dl-btn") ||
      node.classList?.contains("clipdown-floating-widget") ||
      node.classList?.contains("clipdown-card-dl-btn") ||
      node.classList?.contains("clipdown-yt-action-btn") ||
      node.classList?.contains("clipdown-shorts-dl-btn")
    );
  }

  function startGlobalObservers() {
    if (!document.body) return;

    const cardObserver = new MutationObserver((mutations) => {
      let hasExternalMutation = false;
      for (const m of mutations) {
        if (m.type !== "childList" || m.addedNodes.length === 0) continue;
        if (isClipDownMutationTarget(m.target)) continue;
        for (const node of m.addedNodes) {
          if (node.nodeType === Node.ELEMENT_NODE && !isClipDownMutationTarget(node)) {
            hasExternalMutation = true;
            break;
          }
        }
        if (hasExternalMutation) break;
      }
      if (hasExternalMutation) {
        scheduleCardInject(200);
      }
    });

    cardObserver.observe(document.body, { childList: true, subtree: true });

    // SPA 导航监听（覆盖 X / IG / XHS / YouTube / YouTube Shorts）
    let lastHref = window.location.href;
    function handleUrlChange() {
      const nowHref = window.location.href;
      if (nowHref === lastHref) return;
      lastHref = nowHref;
      if (typeof onSpaNavigateHook === "function") onSpaNavigateHook();
      scheduleCardInject(150);
      setTimeout(() => injectCardDownloadButtons(), 600);
      setTimeout(() => injectCardDownloadButtons(), 1300);
    }

    window.addEventListener("popstate", handleUrlChange);
    window.addEventListener("hashchange", handleUrlChange);
    if (IS_YOUTUBE) {
      window.addEventListener("yt-navigate-finish", handleUrlChange);
      window.addEventListener("yt-page-data-updated", () => scheduleCardInject(200));
    }
    setInterval(handleUrlChange, 600);

    let scrollTimer = null;
    window.addEventListener("scroll", () => {
      if (!scrollTimer) {
        scrollTimer = setTimeout(() => {
          injectCardDownloadButtons();
          scrollTimer = null;
        }, 250);
      }
    }, { passive: true });
  }

  function boot() {
    if (!document.body) return;
    injectFloatingWidget();
    injectCardDownloadButtons();
    startGlobalObservers();
  }

  setTimeout(boot, 800);
})();
