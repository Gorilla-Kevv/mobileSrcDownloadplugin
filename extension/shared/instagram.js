(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.ClipDownInstagram = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function pickHighestRes(candidates) {
    if (!Array.isArray(candidates) || !candidates.length) return "";
    let best = null;
    let bestScore = -1;
    for (const item of candidates) {
      if (!item) continue;
      const url = item.url || item.src;
      if (!url) continue;
      const w = Number(item.width || item.config_width || 0);
      const h = Number(item.height || item.config_height || 0);
      const score = w && h ? w * h : w;
      if (!best || score > bestScore) {
        best = url;
        bestScore = score;
      }
    }
    return best || "";
  }

  function bestVideoUrl(node) {
    if (!node || typeof node !== "object") return "";
    const fromVersions = pickHighestRes(node.video_versions);
    if (fromVersions) return fromVersions;
    return node.video_url || node.playable_url_quality_hd || node.playable_url || "";
  }

  function bestImageUrl(node) {
    if (!node || typeof node !== "object") return "";
    const fromV2 = pickHighestRes(node.image_versions2 && node.image_versions2.candidates);
    if (fromV2) return fromV2;
    const fromResources = pickHighestRes(node.display_resources);
    if (fromResources) return fromResources;
    return node.display_url || "";
  }

  function parseMedia(media) {
    if (!media || typeof media !== "object") return null;
    const items = [];
    const seen = new Set();
    const edgeNodes =
      media.edge_sidecar_to_children &&
      Array.isArray(media.edge_sidecar_to_children.edges)
        ? media.edge_sidecar_to_children.edges.map((edge) => edge && edge.node).filter(Boolean)
        : null;
    const children =
      (Array.isArray(media.carousel_media) && media.carousel_media.length ? media.carousel_media : null) ||
      (edgeNodes && edgeNodes.length ? edgeNodes : null);
    const nodes = children || [media];

    for (const node of nodes) {
      if (!node || typeof node !== "object") continue;
      const video = bestVideoUrl(node);
      const image = bestImageUrl(node);
      const url = video || image;
      if (!url || seen.has(url)) continue;
      seen.add(url);
      items.push({
        url,
        type: video ? "video" : "image",
        label: video ? `Reel 视频 ${items.length + 1} (MP4)` : `无水印原图 ${items.length + 1}`,
        ext: video ? "mp4" : "jpg"
      });
    }

    if (!items.length) return null;
    const author = (media.user && media.user.username) || (media.owner && media.owner.username) || "";
    const captionText =
      (media.caption && media.caption.text) ||
      (media.edge_media_to_caption &&
        media.edge_media_to_caption.edges &&
        media.edge_media_to_caption.edges[0] &&
        media.edge_media_to_caption.edges[0].node &&
        media.edge_media_to_caption.edges[0].node.text) ||
      "";
    const cover = bestImageUrl(media) || items[0].url;
    return {
      author,
      title: captionText || "Instagram 帖子",
      cover,
      coverUrl: cover,
      items
    };
  }

  function stripXssiPrefix(raw) {
    return String(raw || "").trim().replace(/^for\s*\(\s*;\s*;\s*\)\s*;?\s*/, "");
  }

  function parseJsonDocuments(text) {
    const cleaned = stripXssiPrefix(text);
    if (!cleaned) return [];
    try {
      return [JSON.parse(cleaned)];
    } catch (_) {}

    // 支持 Relay @defer / NDJSON 多行流式响应
    const docs = [];
    const lines = cleaned.split(/\r?\n/);
    for (const line of lines) {
      const part = stripXssiPrefix(line);
      if (!part || (part[0] !== "{" && part[0] !== "[")) continue;
      try {
        docs.push(JSON.parse(part));
      } catch (_) {}
    }
    return docs;
  }

  function hasMediaFields(node) {
    return Boolean(
      node.carousel_media ||
      node.edge_sidecar_to_children ||
      node.video_versions ||
      node.image_versions2 ||
      node.video_url ||
      node.display_url ||
      node.display_resources
    );
  }

  function findMedia(value, shortcode, visited) {
    if (!value || typeof value !== "object") return null;
    if (visited.has(value)) return null;
    visited.add(value);

    if (Array.isArray(value)) {
      for (const el of value) {
        const hit = findMedia(el, shortcode, visited);
        if (hit) return hit;
      }
      return null;
    }

    const code = value.code || value.shortcode;
    // 关键剪枝：当目标 shortcode 明确且当前对象属于其他帖子时，绝不递归进入其 carousel_media 子节点
    if (shortcode && code && code !== shortcode) {
      return null;
    }

    if (hasMediaFields(value)) {
      if (!shortcode || code === shortcode) {
        const parsed = parseMedia(value);
        if (parsed) return parsed;
      }
    }

    for (const child of Object.values(value)) {
      if (child && typeof child === "object") {
        const hit = findMedia(child, shortcode, visited);
        if (hit) return hit;
      }
    }
    return null;
  }

  function parseResponse(text, shortcode) {
    if (!text) return null;
    const docs = typeof text === "string" ? parseJsonDocuments(text) : [text];
    if (!docs.length) return null;

    for (const doc of docs) {
      const hit = findMedia(doc, shortcode || null, new Set());
      if (hit) return hit;
    }
    return null;
  }

  return { parseMedia, parseResponse };
});
