(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.ClipDownInstagram = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function walk(value, visit) {
    if (!value || typeof value !== "object") return;
    visit(value);
    for (const child of Object.values(value)) walk(child, visit);
  }

  function parseMedia(media) {
    if (!media || typeof media !== "object") return null;
    const items = [];
    const children = media.carousel_media || media.edge_sidecar_to_children?.edges?.map(edge => edge.node);
    const nodes = Array.isArray(children) && children.length ? children : [media];
    for (const node of nodes) {
      const video = node.video_versions?.[0]?.url || node.video_url || node.playable_url_quality_hd || node.playable_url;
      const images = node.image_versions2?.candidates || [];
      const image = images.reduce((best, item) => (item.width || 0) > (best?.width || 0) ? item : best, null)?.url || node.display_url;
      const url = video || image;
      if (!url) continue;
      items.push({
        url, type: video ? "video" : "image",
        label: video ? `Reel 视频 ${items.length + 1} (MP4)` : `无水印原图 ${items.length + 1}`,
        ext: video ? "mp4" : "jpg"
      });
    }
    if (!items.length) return null;
    const author = media.user?.username || media.owner?.username || "";
    return { author, title: media.caption?.text || `Instagram 帖子`, cover: imagesUrl(media) || items[0].url, items };
  }

  function imagesUrl(media) {
    const candidates = media.image_versions2?.candidates || [];
    return candidates[0]?.url || media.display_url || "";
  }

  function parseResponse(text, shortcode) {
    let root;
    try { root = JSON.parse(text); } catch (_) { return null; }
    let result = null;
    walk(root, node => {
      if (result || !Array.isArray(node) && typeof node !== "object") return;
      const code = node.code || node.shortcode;
      if (code && shortcode && code !== shortcode) return;
      if (node.carousel_media || node.edge_sidecar_to_children || node.video_versions || node.image_versions2) {
        const parsed = parseMedia(node);
        if (parsed) result = parsed;
      }
    });
    return result;
  }

  return { parseResponse };
});
