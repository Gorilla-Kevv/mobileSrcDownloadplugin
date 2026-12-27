/**
 * ClipDown 跨端助手 - Popup 交互逻辑
 */

document.addEventListener("DOMContentLoaded", async () => {
  // ── 安全工具函数（HTML 转义 + HTTP(S) URL 校验 + 非阻塞 Toast） ─────────────
  function escapeHtml(raw) {
    return String(raw ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function safeHttpUrl(raw) {
    if (!raw) return "";
    try {
      const u = new URL(String(raw));
      if (u.protocol === "http:" || u.protocol === "https:") return u.href;
    } catch (_) {}
    return "";
  }

  const toastBanner = document.getElementById("toast-banner");
  let toastTimer = null;

  function showToast(message, type = "info", durationMs = 3000) {
    if (!toastBanner) return;
    toastBanner.className = `toast-banner ${type}`;
    toastBanner.textContent = String(message || "");
    toastBanner.classList.remove("hidden");
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(() => {
      toastBanner.classList.add("hidden");
    }, durationMs);
  }

  async function copyTextSafe(text) {
    try {
      await navigator.clipboard.writeText(String(text || ""));
      return true;
    } catch (err) {
      showToast(`复制失败：${err?.message || "剪贴板权限受阻"}`, "error");
      return false;
    }
  }

  // ── DOM 元素获取 ───────────────────────────────────────────────────────────
  const tabs = document.querySelectorAll(".tab-btn");
  const tabPanes = document.querySelectorAll(".tab-pane");
  const connectionPill = document.getElementById("connection-pill");
  const footerStatus = document.getElementById("footer-status");

  const appVersionEl = document.getElementById("app-version");
  if (appVersionEl) {
    const v = chrome?.runtime?.getManifest?.()?.version;
    if (v) appVersionEl.textContent = `v${v}`;
  }

  const mediaPlatformBadge = document.getElementById("media-platform-badge");
  const mediaTypeBadge = document.getElementById("media-type-badge");
  const mediaCoverImg = document.getElementById("media-cover-img");
  const mediaTitleText = document.getElementById("media-title-text");
  const mediaUrlText = document.getElementById("media-url-text");
  const mediaItemsList = document.getElementById("media-items-list");
  const btnPcDownloadPrimary = document.getElementById("btn-pc-download-primary");
  const btnBatchDownloadImages = document.getElementById("btn-batch-download-images");
  const btnPushToMobile = document.getElementById("btn-push-to-mobile");
  const btnCopyMediaUrl = document.getElementById("btn-copy-media-url");
  const manualUrlInput = document.getElementById("manual-url-input");
  const btnManualResolve = document.getElementById("btn-manual-resolve");

  const pageHarvesterBanner = document.getElementById("page-harvester-banner");
  const harvesterBannerTitle = document.getElementById("harvester-banner-title");
  const btnTriggerPageHarvest = document.getElementById("btn-trigger-page-harvest");

  const currentDownloadPathDisplay = document.getElementById("current-download-path-display");
  const btnQuickConfigPath = document.getElementById("btn-quick-config-path");

  const inputDownloadSubfolder = document.getElementById("input-download-subfolder");
  const previewPathText = document.getElementById("preview-path-text");
  const checkGroupByPlatform = document.getElementById("check-group-by-platform");
  const checkPromptSaveas = document.getElementById("check-prompt-saveas");
  const btnSaveDownloadSettings = document.getElementById("btn-save-download-settings");
  const downloadSettingsStatus = document.getElementById("download-settings-status");
  const btnOpenEdgeSettings = document.getElementById("btn-open-edge-settings");
  const btnOpenChromeSettings = document.getElementById("btn-open-chrome-settings");

  const inputCustomRemoteApi = document.getElementById("input-custom-remote-api");
  const inputCustomRemoteToken = document.getElementById("input-custom-remote-token");
  const btnSaveRemoteSettings = document.getElementById("btn-save-remote-settings");
  const remoteSettingsStatus = document.getElementById("remote-settings-status");

  const btnSyncAllCookies = document.getElementById("btn-sync-all-cookies");
  const offlinePlatformSelect = document.getElementById("offline-platform-select");
  const btnQrSync = document.getElementById("btn-qr-sync");
  const btnCopyDeeplink = document.getElementById("btn-copy-deeplink");

  const btnPullTasks = document.getElementById("btn-pull-tasks");
  const tasksStatsText = document.getElementById("tasks-stats-text");
  const tasksSearchInput = document.getElementById("tasks-search-input");
  const tasksListContainer = document.getElementById("tasks-list-container");

  const inputPhoneUrl = document.getElementById("input-phone-url");
  const inputPhonePin = document.getElementById("input-phone-pin");
  const btnTestSaveSettings = document.getElementById("btn-test-save-settings");
  const settingsStatusBox = document.getElementById("settings-status-box");

  const btnPastePairing = document.getElementById("btn-paste-pairing");
  const btnAutoDiscover = document.getElementById("btn-auto-discover");
  const btnShowPairQr = document.getElementById("btn-show-pair-qr");
  const modalPairQr = document.getElementById("modal-pair-qr");
  const btnClosePairQr = document.getElementById("btn-close-pair-qr");
  const btnRefreshPairQr = document.getElementById("btn-refresh-pair-qr");
  const pairQrContainer = document.getElementById("pair-qr-container");
  const pairQrHint = document.getElementById("pair-qr-hint");

  const modalQr = document.getElementById("modal-qr");
  const btnCloseQr = document.getElementById("btn-close-qr");
  const qrPlatformSelect = document.getElementById("qr-platform-select");
  const qrcodeContainer = document.getElementById("qrcode-container");
  const cookieQrHint = document.getElementById("cookie-qr-hint");

  const { sanitizePhoneUrl: sanitizeUrl, parsePairPayload } = ClipDownPairing;

  let currentResolvedMedia = null;
  let currentSourceUrl = "";
  let allPlatformCookies = {};
  let cachedTasks = [];
  let pairPollInterval = null;

  // 封面图加载失败兜底
  mediaCoverImg.addEventListener("error", () => {
    if (!mediaCoverImg.src.endsWith("icons/icon48.png")) {
      mediaCoverImg.src = "../icons/icon48.png";
    }
  });

  // ── 标签页切换工具 ─────────────────────────────────────────────────────────
  function switchToTab(tabId) {
    tabs.forEach(t => {
      if (t.dataset.tab === tabId) t.classList.add("active");
      else t.classList.remove("active");
    });
    tabPanes.forEach(p => {
      if (p.id === tabId) p.classList.add("active");
      else p.classList.remove("active");
    });
  }

  tabs.forEach(tab => {
    tab.addEventListener("click", () => switchToTab(tab.dataset.tab));
  });

  // 顶部连接状态胶囊点击跳转设置页
  connectionPill.addEventListener("click", () => {
    switchToTab("tab-settings");
    document.getElementById("card-mobile-sync-settings")?.scrollIntoView({ behavior: "smooth" });
  });

  // ── 初始化配置加载（兼容新旧存储键） ───────────────────────────────────────
  const stored = await chrome.storage.local.get([
    "phone_url",
    "phone_pin",
    "phoneUrl",
    "phonePin",
    "cached_tasks",
    "downloadSubfolder",
    "groupByPlatform",
    "promptSaveAs",
    "custom_remote_api",
    "custom_remote_token",
    "custom_remote_jwt"
  ]);

  inputPhoneUrl.value = stored.phone_url || stored.phoneUrl || "";
  inputPhonePin.value = stored.phone_pin || stored.phonePin || "";
  cachedTasks = Array.isArray(stored.cached_tasks) ? stored.cached_tasks : [];

  inputDownloadSubfolder.value = stored.downloadSubfolder !== undefined ? stored.downloadSubfolder : "ClipDown";
  checkGroupByPlatform.checked = stored.groupByPlatform !== false;
  checkPromptSaveas.checked = !!stored.promptSaveAs;

  inputCustomRemoteApi.value = stored.custom_remote_api || "";
  inputCustomRemoteToken.value = stored.custom_remote_token || stored.custom_remote_jwt || "";

  function updateDownloadPreview() {
    const sub = (inputDownloadSubfolder.value || "").trim().replace(/^[\\/]+|[\\/]+$/g, "");
    const group = checkGroupByPlatform.checked;
    const prompt = checkPromptSaveas.checked;

    const parts = ["此电脑 &gt; 下载"];
    if (sub) {
      parts.push(`<strong>${escapeHtml(sub)}</strong>`);
    }
    if (group) {
      parts.push("<strong>[平台名]</strong>");
    }
    parts.push("视频.mp4");

    previewPathText.innerHTML = parts.join(" / ");

    const displayFolder = sub
      ? (group ? `Downloads/${sub}/<平台>` : `Downloads/${sub}`)
      : (group ? "Downloads/<平台>" : "Downloads");

    if (prompt) {
      currentDownloadPathDisplay.textContent = `${displayFolder} (单文件另存为)`;
      btnPcDownloadPrimary.textContent = "💻 下载并选择保存位置... (另存为)";
    } else {
      currentDownloadPathDisplay.textContent = displayFolder;
      btnPcDownloadPrimary.textContent = `💻 一键下载到电脑 (${sub || "Downloads"})`;
    }
  }

  inputDownloadSubfolder.addEventListener("input", updateDownloadPreview);
  checkGroupByPlatform.addEventListener("change", updateDownloadPreview);
  checkPromptSaveas.addEventListener("change", updateDownloadPreview);
  updateDownloadPreview();

  btnQuickConfigPath.addEventListener("click", () => {
    switchToTab("tab-settings");
    inputDownloadSubfolder.focus();
  });

  btnSaveDownloadSettings.addEventListener("click", async () => {
    const subfolder = (inputDownloadSubfolder.value || "").trim().replace(/^[\\/]+|[\\/]+$/g, "");
    const groupByPlatform = checkGroupByPlatform.checked;
    const promptSaveAs = checkPromptSaveas.checked;

    await chrome.storage.local.set({
      downloadSubfolder: subfolder,
      groupByPlatform,
      promptSaveAs
    });

    updateDownloadPreview();
    downloadSettingsStatus.className = "status-box success";
    downloadSettingsStatus.textContent = "✅ 下载目录设置已保存！";
    downloadSettingsStatus.classList.remove("hidden");
    setTimeout(() => downloadSettingsStatus.classList.add("hidden"), 3200);
  });

  btnSaveRemoteSettings.addEventListener("click", async () => {
    const rawApi = (inputCustomRemoteApi.value || "").trim().replace(/\/+$/, "");
    const rawToken = (inputCustomRemoteToken.value || "").trim();

    if (rawApi && !/^https?:\/\//i.test(rawApi)) {
      remoteSettingsStatus.className = "status-box error";
      remoteSettingsStatus.textContent = "❌ 解析服务地址必须以 http:// 或 https:// 开头";
      remoteSettingsStatus.classList.remove("hidden");
      return;
    }

    await chrome.storage.local.set({
      custom_remote_api: rawApi,
      custom_remote_token: rawToken
    });

    remoteSettingsStatus.className = "status-box success";
    remoteSettingsStatus.textContent = rawApi
      ? "✅ 远端解析服务配置已保存！"
      : "✅ 已清空远端解析服务配置";
    remoteSettingsStatus.classList.remove("hidden");
    setTimeout(() => remoteSettingsStatus.classList.add("hidden"), 3200);
  });

  btnOpenEdgeSettings.addEventListener("click", async () => {
    if (await copyTextSafe("edge://settings/downloads")) {
      btnOpenEdgeSettings.textContent = "✓ 已复制 Edge 地址";
      setTimeout(() => { btnOpenEdgeSettings.textContent = "复制 Edge 下载设置网址"; }, 1800);
    }
  });

  btnOpenChromeSettings.addEventListener("click", async () => {
    if (await copyTextSafe("chrome://settings/downloads")) {
      btnOpenChromeSettings.textContent = "✓ 已复制 Chrome 地址";
      setTimeout(() => { btnOpenChromeSettings.textContent = "复制 Chrome 下载设置网址"; }, 1800);
    }
  });

  // 初始化状态检查
  testConnection(false);
  refreshCookiesState();
  renderTasks(cachedTasks);
  sniffCurrentTabMedia();

  // ── 主页 / 点赞页检测（严格排除单帖 URL） ─────────────────────────────────
  function isProfileOrLikesUrl(url) {
    if (!url) return false;
    try {
      const u = new URL(url);
      const host = u.hostname.toLowerCase();
      const path = u.pathname.toLowerCase();
      const parts = path.split("/").filter(Boolean);

      if (host.includes("x.com") || host.includes("twitter.com")) {
        if (parts.length === 0) return false;
        if (["home", "explore", "notifications", "messages", "search", "settings", "i", "compose"].includes(parts[0])) {
          return false;
        }
        // 排除单条推文 /<user>/status/<id>
        if (parts.includes("status")) return false;
        return true;
      }

      if (host.includes("instagram.com")) {
        if (url.includes("interactions/likes") || url.includes("/saved/")) return true;
        if (parts.length === 0) return false;
        // 排除单帖 /p/ /reel/ /reels/ /tv/ 以及系统页
        if (["p", "reel", "reels", "tv", "explore", "direct", "stories", "accounts"].includes(parts[0])) {
          return false;
        }
        return true;
      }

      if (host.includes("xiaohongshu.com")) {
        return path.includes("/user/profile/");
      }
    } catch (_) {}
    return false;
  }

  if (btnTriggerPageHarvest) {
    btnTriggerPageHarvest.addEventListener("click", async () => {
      const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
      if (!tab || !tab.id) {
        showToast("未检测到当前活动标签页", "error");
        return;
      }
      try {
        await chrome.tabs.sendMessage(tab.id, { action: "OPEN_HARVESTER_MODE" });
        window.close();
      } catch (_) {
        showToast("当前页面尚未就绪，请刷新网页后重试全页采集", "error");
      }
    });
  }

  // ── 核心：媒体嗅探与下载 ───────────────────────────────────────────────────
  async function sniffCurrentTabMedia() {
    try {
      const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
      if (!tab || !tab.url) return;

      currentSourceUrl = tab.url;
      mediaUrlText.textContent = tab.url;
      mediaTitleText.textContent = tab.title || "正在嗅探网页媒体...";

      if (pageHarvesterBanner && isProfileOrLikesUrl(tab.url)) {
        pageHarvesterBanner.classList.remove("hidden");
        if (tab.url.includes("/likes") || tab.url.includes("interactions/likes")) {
          harvesterBannerTitle.textContent = "检测到点赞页，支持全量下载";
        } else {
          harvesterBannerTitle.textContent = "检测到博主主页，支持全量下载";
        }
      } else if (pageHarvesterBanner) {
        pageHarvesterBanner.classList.add("hidden");
      }

      let inpageData = null;
      try {
        const inpageResp = await chrome.tabs.sendMessage(tab.id, { action: "EXTRACT_INPAGE_MEDIA" });
        if (inpageResp && inpageResp.success) {
          inpageData = inpageResp.data;
        }
      } catch (_) {}

      const resolveResp = await chrome.runtime.sendMessage({
        action: "RESOLVE_MEDIA",
        url: tab.url,
        tabId: tab.id,
        inpageData
      });

      if (resolveResp && resolveResp.success && resolveResp.data) {
        currentResolvedMedia = resolveResp.data;
        renderResolvedMedia(currentResolvedMedia);
      } else if (inpageData && (Array.isArray(inpageData.items) || Array.isArray(inpageData.videos) || Array.isArray(inpageData.images))) {
        const normalized = normalizeInpageData(inpageData);
        if (normalized.items.length > 0) {
          currentResolvedMedia = normalized;
          renderResolvedMedia(currentResolvedMedia);
        } else {
          renderUnknownMedia();
        }
      } else {
        renderUnknownMedia();
      }
    } catch (e) {
      console.warn("Sniff error:", e);
      renderUnknownMedia();
    }
  }

  function normalizeInpageData(inpageData) {
    if (Array.isArray(inpageData.items) && inpageData.items.length > 0) return inpageData;
    const items = [];
    (inpageData.videos || []).forEach((v, idx) => {
      items.push({ url: v, type: "video", label: `视频 ${idx + 1} (MP4)`, ext: "mp4" });
    });
    (inpageData.images || []).forEach((img, idx) => {
      items.push({ url: img, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
    });
    return {
      platform: inpageData.platform || "generic",
      platformName: inpageData.platformName || inpageData.name || "网页媒体",
      title: inpageData.title || "网页媒体",
      cover: inpageData.cover || inpageData.images?.[0] || "",
      items
    };
  }

  function renderResolvedMedia(media) {
    mediaPlatformBadge.className = "pill pill-brand";
    mediaPlatformBadge.textContent = media.platformName || media.name || "媒体已识别";

    const items = Array.isArray(media.items) ? media.items : [];
    const hasVideo = items.some(x => x.type === "video");
    const hasAudio = items.some(x => x.type === "audio");
    const imageCount = items.filter(x => x.type === "image").length;

    if (hasVideo && imageCount > 0) {
      mediaTypeBadge.textContent = `视频 + ${imageCount} 张图集`;
    } else if (hasVideo) {
      mediaTypeBadge.textContent = hasAudio ? "🎬 视频 / 音频流" : "🎬 视频媒体";
    } else if (hasAudio) {
      mediaTypeBadge.textContent = "🎵 音频流";
    } else if (imageCount > 0) {
      mediaTypeBadge.textContent = `🖼️ ${imageCount} 张高清原图`;
    } else {
      mediaTypeBadge.textContent = "在线媒体";
    }

    mediaTitleText.textContent = media.title || "未命名媒体";
    const coverUrl = safeHttpUrl(media.cover);
    mediaCoverImg.src = coverUrl || "../icons/icon48.png";

    mediaItemsList.textContent = "";
    if (items.length > 0) {
      items.forEach((item, idx) => {
        const row = document.createElement("div");
        row.className = "media-item-row";

        const labelEl = document.createElement("span");
        labelEl.className = "item-label";
        labelEl.textContent = item.label || `媒体项 ${idx + 1}`;
        labelEl.title = labelEl.textContent;

        const actionsEl = document.createElement("div");
        actionsEl.className = "item-actions";

        const dlBtn = document.createElement("button");
        dlBtn.className = "btn btn-sm btn-primary btn-item-dl";
        dlBtn.textContent = "下载";
        dlBtn.addEventListener("click", async () => {
          dlBtn.disabled = true;
          dlBtn.textContent = "下载中...";
          const ok = await downloadSingleItem(item, media.platform, false);
          if (ok) {
            dlBtn.textContent = "✓ 已开始";
            dlBtn.style.backgroundColor = "#059669";
          } else {
            dlBtn.textContent = "失败";
            dlBtn.style.backgroundColor = "#DC2626";
          }
          setTimeout(() => {
            dlBtn.disabled = false;
            dlBtn.textContent = "下载";
            dlBtn.style.backgroundColor = "";
          }, 1800);
        });

        const copyBtn = document.createElement("button");
        copyBtn.className = "btn btn-sm btn-secondary btn-item-copy";
        copyBtn.textContent = "复制";
        copyBtn.addEventListener("click", async () => {
          if (await copyTextSafe(item.url || "")) {
            copyBtn.textContent = "✓ 已复制";
            setTimeout(() => { copyBtn.textContent = "复制"; }, 1800);
          }
        });

        actionsEl.appendChild(dlBtn);
        actionsEl.appendChild(copyBtn);
        row.appendChild(labelEl);
        row.appendChild(actionsEl);
        mediaItemsList.appendChild(row);
      });
    } else {
      mediaItemsList.innerHTML = `<div class="item-placeholder">未发现直接下载流，支持一键推送到手机解析</div>`;
    }

    if (imageCount > 1) {
      btnBatchDownloadImages.classList.remove("hidden");
      btnBatchDownloadImages.textContent = `📦 批量下载全部 ${imageCount} 张原图`;
    } else {
      btnBatchDownloadImages.classList.add("hidden");
    }

    btnPcDownloadPrimary.disabled = items.length === 0;
  }

  function renderUnknownMedia() {
    currentResolvedMedia = null;
    mediaPlatformBadge.className = "pill pill-neutral";
    mediaPlatformBadge.textContent = "通用网页";
    mediaTypeBadge.textContent = "未发现直接媒体流";
    mediaCoverImg.src = "../icons/icon48.png";
    btnBatchDownloadImages.classList.add("hidden");
    btnPcDownloadPrimary.disabled = true;
    mediaItemsList.innerHTML = `
      <div class="item-placeholder">
        未在当前页嗅探到直链，可点击下方「🚀 推送到手机」通过移动端内核深度提取
      </div>
    `;
  }

  btnPcDownloadPrimary.addEventListener("click", async () => {
    if (!currentResolvedMedia || !Array.isArray(currentResolvedMedia.items) || currentResolvedMedia.items.length === 0) {
      showToast("当前页面未解析到可下载的媒体直链", "error");
      return;
    }

    const firstItem = currentResolvedMedia.items[0];
    const imageCount = currentResolvedMedia.items.filter(x => x.type === "image").length;

    if (imageCount > 1 && !currentResolvedMedia.items.some(x => x.type === "video")) {
      await downloadBatchImages();
      return;
    }

    await downloadSingleItem(firstItem, currentResolvedMedia.platform, true);
  });

  btnBatchDownloadImages.addEventListener("click", () => {
    downloadBatchImages();
  });

  async function downloadBatchImages() {
    if (!currentResolvedMedia) return;
    const images = (currentResolvedMedia.items || []).filter(x => x.type === "image");
    if (images.length === 0) return;

    btnBatchDownloadImages.disabled = true;
    btnBatchDownloadImages.textContent = "正在批量下载中...";

    try {
      const res = await chrome.runtime.sendMessage({
        action: "DOWNLOAD_BATCH_PC",
        items: images,
        baseTitle: currentResolvedMedia.title || "ClipDown_Image",
        platform: currentResolvedMedia.platform,
        sourceUrl: currentSourceUrl
      });

      if (res && res.success && res.count > 0) {
        const msg = res.failedCount > 0
          ? `✓ 已下载 ${res.count} 张（${res.failedCount} 张失败）`
          : `✓ 全部 ${res.count} 张原图已开始下载`;
        btnBatchDownloadImages.textContent = msg;
        btnBatchDownloadImages.style.backgroundColor = "#059669";
        await reloadCachedTasksFromStorage();
      } else {
        btnBatchDownloadImages.textContent = "❌ 批量下载失败";
        showToast(`批量下载失败：${res?.error || "浏览器拒绝或链接不可用"}`, "error");
      }
    } catch (e) {
      btnBatchDownloadImages.textContent = "❌ 批量下载异常";
      showToast(`批量下载异常：${e.message}`, "error");
    } finally {
      btnBatchDownloadImages.disabled = false;
      setTimeout(() => {
        btnBatchDownloadImages.textContent = `📦 批量下载全部 ${images.length} 张原图`;
        btnBatchDownloadImages.style.backgroundColor = "";
      }, 2200);
    }
  }

  async function downloadSingleItem(item, platform, updatePrimaryBtn = true) {
    const title = (currentResolvedMedia?.title || "ClipDown_Media").substring(0, 60);
    const filename = `${title}.${item.ext || "mp4"}`;

    if (updatePrimaryBtn) {
      btnPcDownloadPrimary.disabled = true;
      btnPcDownloadPrimary.textContent = "正在调用电脑下载器...";
    }

    try {
      const res = await chrome.runtime.sendMessage({
        action: "DOWNLOAD_MEDIA_PC",
        url: item.url,
        filename,
        platform,
        title: currentResolvedMedia?.title || filename,
        coverUrl: currentResolvedMedia?.cover || "",
        sourceUrl: currentSourceUrl
      });

      if (res && res.success) {
        await reloadCachedTasksFromStorage();
        if (updatePrimaryBtn) {
          btnPcDownloadPrimary.textContent = "✓ 已开始下载";
          btnPcDownloadPrimary.style.backgroundColor = "#059669";
          setTimeout(() => {
            btnPcDownloadPrimary.style.backgroundColor = "";
            updateDownloadPreview();
          }, 1800);
        }
        return true;
      } else {
        const errMsg = res?.error || "未知错误";
        showToast(`下载受阻：${errMsg}`, "error");
        if (updatePrimaryBtn) {
          btnPcDownloadPrimary.textContent = `❌ 下载受阻`;
          setTimeout(() => updateDownloadPreview(), 2200);
        }
        return false;
      }
    } catch (e) {
      showToast(`下载异常：${e.message}`, "error");
      if (updatePrimaryBtn) {
        btnPcDownloadPrimary.textContent = "❌ 下载异常";
        setTimeout(() => updateDownloadPreview(), 2200);
      }
      return false;
    } finally {
      if (updatePrimaryBtn) btnPcDownloadPrimary.disabled = false;
    }
  }

  // 推送到手机下载（优先推送当前解析的 currentSourceUrl，兼容手动输入链接）
  btnPushToMobile.addEventListener("click", async () => {
    let targetUrl = currentSourceUrl;
    if (!targetUrl) {
      const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
      targetUrl = tab?.url || "";
    }
    if (!targetUrl) {
      showToast("未检测到可推送的网页链接", "error");
      return;
    }

    btnPushToMobile.disabled = true;
    btnPushToMobile.textContent = "正在推送...";

    try {
      const res = await chrome.runtime.sendMessage({
        action: "ENQUEUE_URL",
        url: targetUrl
      });
      if (res && res.success) {
        btnPushToMobile.textContent = "✓ 已推送到手机！";
        btnPushToMobile.style.backgroundColor = "#059669";
        setTimeout(() => {
          btnPushToMobile.textContent = "🚀 推送到手机下载";
          btnPushToMobile.style.backgroundColor = "";
        }, 1800);
      } else {
        btnPushToMobile.textContent = "❌ 推送失败";
        showToast(`推送失败：${res?.error || "请先配对手机"}`, "error");
        setTimeout(() => { btnPushToMobile.textContent = "🚀 推送到手机下载"; }, 2000);
      }
    } catch (e) {
      btnPushToMobile.textContent = "❌ 推送异常";
      showToast(`推送异常：${e.message}`, "error");
      setTimeout(() => { btnPushToMobile.textContent = "🚀 推送到手机下载"; }, 2000);
    } finally {
      btnPushToMobile.disabled = false;
    }
  });

  btnCopyMediaUrl.addEventListener("click", async () => {
    const target = currentResolvedMedia?.items?.[0]?.url || currentSourceUrl || mediaUrlText.textContent || "";
    if (!target || target === "...") {
      showToast("暂无可复制的链接", "info");
      return;
    }
    if (await copyTextSafe(target)) {
      btnCopyMediaUrl.textContent = currentResolvedMedia?.items?.[0]?.url ? "✓ 已复制直链" : "✓ 已复制网页链接";
      setTimeout(() => { btnCopyMediaUrl.textContent = "📋 复制直链"; }, 1800);
    }
  });

  // 手动解析栏
  btnManualResolve.addEventListener("click", async () => {
    const rawUrl = manualUrlInput.value.trim();
    if (!rawUrl || !/^https?:\/\//i.test(rawUrl)) {
      showToast("请输入以 http:// 或 https:// 开头的帖子链接", "error");
      return;
    }

    const prevTitle = mediaTitleText.textContent;
    currentSourceUrl = rawUrl;
    mediaUrlText.textContent = rawUrl;
    mediaTitleText.textContent = "正在解析手动输入的链接...";
    btnManualResolve.disabled = true;
    btnManualResolve.textContent = "解析中...";

    try {
      const res = await chrome.runtime.sendMessage({
        action: "RESOLVE_MEDIA",
        url: rawUrl
      });

      if (res && res.success && res.data) {
        currentResolvedMedia = res.data;
        renderResolvedMedia(currentResolvedMedia);
      } else {
        mediaTitleText.textContent = "未解析出直链，可直接推送到手机下载";
        renderUnknownMedia();
        showToast("未能解析出直链，可直接点击「🚀 推送到手机下载」", "info");
      }
    } catch (e) {
      mediaTitleText.textContent = prevTitle || "解析失败";
      showToast(`解析失败：${e.message}`, "error");
    } finally {
      btnManualResolve.disabled = false;
      btnManualResolve.textContent = "解析";
    }
  });

  // ── 登录态共享逻辑 ─────────────────────────────────────────────────────────
  async function refreshCookiesState() {
    try {
      const resp = await chrome.runtime.sendMessage({ action: "CHECK_COOKIES" });
      if (!resp || !resp.success) return;

      allPlatformCookies = resp.data || {};
      for (const [key, info] of Object.entries(allPlatformCookies)) {
        const row = document.querySelector(`.platform-row[data-platform="${key}"]`);
        if (!row) continue;

        const pill = row.querySelector(".platform-status .pill");
        const btnSync = row.querySelector(".btn-sync");

        if (info.loggedIn) {
          pill.className = "pill pill-online";
          pill.textContent = "已登录";
          btnSync.disabled = false;
        } else {
          pill.className = "pill pill-neutral";
          pill.textContent = "未登录";
          btnSync.disabled = true;
        }
      }
    } catch (err) {
      console.warn("Refresh cookies error:", err);
    }
  }

  document.querySelectorAll(".btn-sync").forEach(btn => {
    btn.addEventListener("click", async () => {
      const platform = btn.dataset.platform;
      btn.disabled = true;
      btn.textContent = "同步中...";
      try {
        const res = await chrome.runtime.sendMessage({
          action: "SYNC_SINGLE_COOKIE",
          platform
        });
        if (res && res.success) {
          showToast(`✅ ${platform} 登录态已同步至手机！`, "success");
        } else {
          showToast(`❌ 同步失败：${res?.error || "请确认已连接手机"}`, "error");
        }
      } catch (err) {
        showToast(`❌ 同步异常：${err.message}`, "error");
      } finally {
        btn.disabled = false;
        btn.textContent = "同步";
      }
    });
  });

  btnSyncAllCookies.addEventListener("click", async () => {
    btnSyncAllCookies.disabled = true;
    btnSyncAllCookies.textContent = "正在灌入 Cookie 到手机...";
    try {
      const res = await chrome.runtime.sendMessage({ action: "SYNC_COOKIES_TO_PHONE" });
      if (res && res.success) {
        const msg = res.data?.message || "登录态同步成功";
        showToast(`✅ ${msg}`, "success", 3600);
      } else {
        showToast(`❌ 同步失败：${res?.error || "请先确认已登录平台并连接手机"}`, "error", 4000);
      }
    } catch (err) {
      showToast(`❌ 网络错误：${err.message}`, "error");
    } finally {
      btnSyncAllCookies.disabled = false;
      btnSyncAllCookies.textContent = "⚡ 一键同步所有 Cookie 到手机";
    }
  });

  // 离线扫码 & DeepLink 平台选择同步
  offlinePlatformSelect.addEventListener("change", () => {
    qrPlatformSelect.value = offlinePlatformSelect.value;
  });
  qrPlatformSelect.addEventListener("change", () => {
    offlinePlatformSelect.value = qrPlatformSelect.value;
    updateCookieQrCode();
  });

  btnQrSync.addEventListener("click", () => {
    qrPlatformSelect.value = offlinePlatformSelect.value;
    modalQr.classList.remove("hidden");
    updateCookieQrCode();
  });

  btnCloseQr.addEventListener("click", () => modalQr.classList.add("hidden"));
  modalQr.addEventListener("click", e => {
    if (e.target === modalQr) modalQr.classList.add("hidden");
  });

  async function updateCookieQrCode() {
    const platform = qrPlatformSelect.value;
    qrcodeContainer.textContent = "";

    const resp = await chrome.runtime.sendMessage({
      action: "GET_ESSENTIAL_COOKIES_FOR_QR",
      platform
    }).catch(() => null);

    const info = resp?.success ? resp.data : null;
    if (!info || !info.loggedIn || !info.cookie) {
      const msgDiv = document.createElement("div");
      msgDiv.className = "qr-empty-msg";
      msgDiv.textContent = `当前电脑浏览器未检测到 ${info?.name || platform} 的有效登录态，请先登录该网站`;
      qrcodeContainer.appendChild(msgDiv);
      return;
    }

    const deepLink = `clipdown://cookie?platform=${encodeURIComponent(platform)}&data=${encodeURIComponent(info.cookie)}`;
    try {
      const qr = qrcode(0, "M");
      qr.addData(deepLink);
      qr.make();
      qrcodeContainer.innerHTML = qr.createSvgTag({ cellSize: 4, margin: 8, scalable: true });
      cookieQrHint.textContent = `已精简为 ${info.name} 核心登录态字段，手机扫码即可导入 ClipDown`;
    } catch (err) {
      const msgDiv = document.createElement("div");
      msgDiv.className = "qr-empty-msg";
      msgDiv.textContent = `${info.name} 登录态体积超过二维码容量上限，请改用「一键同步所有 Cookie」或「复制 DeepLink 协议」`;
      qrcodeContainer.appendChild(msgDiv);
      cookieQrHint.textContent = `编码失败 (${String(err)})，建议使用局域网一键同步或 DeepLink`;
    }
  }

  btnCopyDeeplink.addEventListener("click", async () => {
    const platform = offlinePlatformSelect.value;
    const resp = await chrome.runtime.sendMessage({
      action: "GET_ESSENTIAL_COOKIES_FOR_QR",
      platform
    }).catch(() => null);
    const info = resp?.success ? resp.data : allPlatformCookies[platform];

    if (!info || !info.loggedIn || !info.cookie) {
      showToast(`当前电脑未检测到 ${info?.name || platform} 登录态`, "error");
      return;
    }
    const deepLink = `clipdown://cookie?platform=${encodeURIComponent(platform)}&data=${encodeURIComponent(info.cookie)}`;
    if (await copyTextSafe(deepLink)) {
      showToast(`✅ 已复制 ${info.name} DeepLink，发送到手机点击即可导入`, "success", 3600);
    }
  });

  // ── 任务记录真实双向同步 ───────────────────────────────────────────────────
  async function reloadCachedTasksFromStorage() {
    const res = await chrome.storage.local.get(["cached_tasks"]);
    cachedTasks = Array.isArray(res.cached_tasks) ? res.cached_tasks : [];
    renderTasks(filterTasks(tasksSearchInput.value));
  }

  btnPullTasks.addEventListener("click", async () => {
    btnPullTasks.disabled = true;
    btnPullTasks.textContent = "同步中...";
    try {
      const localPcTasks = cachedTasks.filter(t => t.source === "pc");
      let pushedCount = 0;

      // 1. 先将电脑本地下载记录推送到手机
      if (localPcTasks.length > 0) {
        const pushResp = await chrome.runtime.sendMessage({
          action: "PUSH_TASKS",
          tasks: localPcTasks
        });
        if (!pushResp || !pushResp.success) {
          throw new Error(pushResp?.error || "推送电脑记录失败");
        }
        pushedCount = localPcTasks.length;
      }

      // 2. 再从手机拉取最新权威列表（自动清理手机端已删除的旧记录）
      const pullResp = await chrome.runtime.sendMessage({ action: "PULL_TASKS" });
      if (!pullResp || !pullResp.success) {
        throw new Error(pullResp?.error || "拉取手机记录失败");
      }

      const phoneTasks = Array.isArray(pullResp.data?.tasks)
        ? pullResp.data.tasks.map(t => ({ ...t, source: t.source || (String(t.id || "").startsWith("pc_") ? "pc" : "mobile") }))
        : [];

      const phoneIds = new Set(phoneTasks.map(t => t.id));
      const remainingLocalPc = localPcTasks.filter(t => !phoneIds.has(t.id));
      cachedTasks = [...phoneTasks, ...remainingLocalPc]
        .sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0))
        .slice(0, 500);

      await chrome.storage.local.set({ cached_tasks: cachedTasks });
      renderTasks(filterTasks(tasksSearchInput.value));
      showToast(`✅ 双向同步完成：推送 ${pushedCount} 条，当前共 ${cachedTasks.length} 条记录`, "success");
    } catch (err) {
      showToast(`❌ 同步失败：${err.message}`, "error", 3600);
    } finally {
      btnPullTasks.disabled = false;
      btnPullTasks.textContent = "🔄 双向同步";
    }
  });

  function filterTasks(rawQuery) {
    const q = String(rawQuery || "").trim().toLowerCase();
    if (!q) return cachedTasks;
    return cachedTasks.filter(t =>
      (t.title && t.title.toLowerCase().includes(q)) ||
      (t.platformId && t.platformId.toLowerCase().includes(q)) ||
      (t.url && t.url.toLowerCase().includes(q)) ||
      (t.sourceUrl && t.sourceUrl.toLowerCase().includes(q))
    );
  }

  tasksSearchInput.addEventListener("input", () => {
    renderTasks(filterTasks(tasksSearchInput.value));
  });

  function renderTasks(list) {
    const mobileCount = cachedTasks.filter(t => t.source !== "pc").length;
    const pcCount = cachedTasks.filter(t => t.source === "pc").length;
    tasksStatsText.textContent = `📱 手机记录: ${mobileCount} · 🖥️ 电脑记录: ${pcCount}`;

    tasksListContainer.textContent = "";
    if (!list || list.length === 0) {
      tasksListContainer.innerHTML = `
        <div class="empty-state">
          <div class="empty-icon">📭</div>
          <div class="empty-text">暂无下载记录，在电脑下载或点击上方「双向同步」即可同步历史任务</div>
        </div>
      `;
      return;
    }

    list.forEach(t => {
      const itemEl = document.createElement("div");
      itemEl.className = "task-item";

      const thumbEl = document.createElement("img");
      thumbEl.className = "task-thumb";
      thumbEl.alt = "封面";
      thumbEl.src = safeHttpUrl(t.coverUrl) || "../icons/icon48.png";
      thumbEl.addEventListener("error", () => {
        if (!thumbEl.src.endsWith("icons/icon48.png")) {
          thumbEl.src = "../icons/icon48.png";
        }
      }, { once: true });

      const contentEl = document.createElement("div");
      contentEl.className = "task-content";

      const titleEl = document.createElement("div");
      titleEl.className = "task-title";
      titleEl.textContent = t.title || "未命名媒体";
      titleEl.title = titleEl.textContent;

      const metaEl = document.createElement("div");
      metaEl.className = "task-meta";

      const statusPill = document.createElement("span");
      const statusText = t.status === "COMPLETED" ? "已完成" : t.status === "DOWNLOADING" ? "下载中" : "已入库";
      statusPill.className = `pill ${t.status === "COMPLETED" ? "pill-online" : "pill-neutral"}`;
      statusPill.textContent = statusText;

      const subEl = document.createElement("span");
      subEl.className = "task-meta-sub";
      const dateStr = t.createdAt ? new Date(t.createdAt).toLocaleDateString() : "";
      const originLabel = t.source === "pc" ? "🖥️" : "📱";
      subEl.textContent = `${originLabel} ${t.platformId || "通用"}${dateStr ? ` · ${dateStr}` : ""}`;

      metaEl.appendChild(statusPill);
      metaEl.appendChild(subEl);

      const validLink = safeHttpUrl(t.sourceUrl);
      if (validLink) {
        const linkEl = document.createElement("a");
        linkEl.className = "task-source-link";
        linkEl.href = validLink;
        linkEl.target = "_blank";
        linkEl.rel = "noopener noreferrer";
        linkEl.textContent = "查看原帖";
        metaEl.appendChild(linkEl);
      }

      contentEl.appendChild(titleEl);
      contentEl.appendChild(metaEl);
      itemEl.appendChild(thumbEl);
      itemEl.appendChild(contentEl);
      tasksListContainer.appendChild(itemEl);
    });
  }

  // ── 配对设置、Option B 挑战二维码 & 自动发现 ────────────────────────────────
  async function applyAndConnectPair(pair, toastPrefix = "") {
    if (!pair || !pair.url || !/^\d{6}$/.test(pair.pin || "")) {
      showStatusBox("连接码不完整，请确认包含完整手机地址和 6 位 PIN", "error");
      return;
    }
    const cleanUrl = sanitizeUrl(pair.url);
    const cleanPin = String(pair.pin || "").trim().replace(/\D/g, "").slice(0, 6);

    inputPhoneUrl.value = cleanUrl;
    inputPhonePin.value = cleanPin;
    await chrome.storage.local.set({ phone_url: cleanUrl, phone_pin: cleanPin });

    switchToTab("tab-settings");
    showStatusBox(`${toastPrefix} 识别到地址 ${cleanUrl}，正在建立连接...`, "info");
    await testConnection(true);
  }

  inputPhoneUrl.addEventListener("input", () => {
    const val = inputPhoneUrl.value;
    const pair = parsePairPayload(val);
    if (pair) {
      inputPhoneUrl.value = pair.url;
      if (pair.pin) inputPhonePin.value = pair.pin;
      return;
    }
    const sanitized = val.replace(/[\s\u200B-\u200D\uFEFF]+/g, "").replace(/：/g, ":").replace(/\s*:\s*/g, ":");
    if (sanitized !== val) {
      inputPhoneUrl.value = sanitized;
    }
  });

  inputPhonePin.addEventListener("input", () => {
    inputPhonePin.value = inputPhonePin.value.replace(/\D/g, "").slice(0, 6);
  });

  function stopPairPollTimer() {
    if (pairPollInterval) {
      clearInterval(pairPollInterval);
      pairPollInterval = null;
    }
  }

  async function closePairQrModal(stopSw = true) {
    stopPairPollTimer();
    modalPairQr.classList.add("hidden");
    if (stopSw) {
      chrome.runtime.sendMessage({ action: "STOP_CHALLENGE_PAIRING" }).catch(() => {});
    }
  }

  function renderChallengeQrSvg(payload) {
    pairQrContainer.textContent = "";
    const qr = qrcode(0, "M");
    qr.addData(payload);
    qr.make();
    pairQrContainer.innerHTML = qr.createSvgTag({ cellSize: 6, margin: 8, scalable: true });
  }

  async function startOptionBPairingModal() {
    modalPairQr.classList.remove("hidden");
    stopPairPollTimer();
    pairQrHint.textContent = "正在生成一次性挑战二维码…";

    try {
      const resp = await chrome.runtime.sendMessage({
        action: "START_CHALLENGE_PAIRING",
        hintUrl: inputPhoneUrl.value.trim()
      });

      if (!resp || !resp.success || !resp.data?.payload) {
        pairQrHint.textContent = `生成二维码失败：${resp?.error || "未知错误"}`;
        return;
      }

      const state = resp.data;
      renderChallengeQrSvg(state.payload);
      pairQrHint.textContent = state.message || "手机「设置 → 连接电脑 · 扫描电脑二维码」扫此码，电脑将自动配对";

      pairPollInterval = setInterval(async () => {
        try {
          const poll = await chrome.runtime.sendMessage({ action: "GET_PAIRING_STATE" });
          if (!poll || !poll.success || !poll.data) return;
          const st = poll.data;

          if (st.status === "waiting") {
            pairQrHint.textContent = st.message || "等待手机扫码确认…";
          } else if (st.status === "paired") {
            stopPairPollTimer();
            const fresh = await chrome.storage.local.get(["phone_url", "phone_pin"]);
            if (fresh.phone_url) inputPhoneUrl.value = fresh.phone_url;
            if (fresh.phone_pin) inputPhonePin.value = fresh.phone_pin;

            updateConnectionPill(true, st.deviceName || "手机");
            footerStatus.textContent = `已连接: ${st.deviceName || "手机"}`;
            showStatusBox(`✅ 扫码配对成功！已连接 ${st.deviceName || "手机"}${st.appVersion ? ` (v${st.appVersion})` : ""}`, "success");
            showToast(`✅ 已成功配对 ${st.deviceName || "手机"}！`, "success", 3600);
            await closePairQrModal(false);
          } else if (st.status === "expired" || st.status === "error") {
            stopPairPollTimer();
            pairQrHint.textContent = st.message || st.error || "二维码已过期，请点击下方重新生成";
          }
        } catch (_) {}
      }, 1200);
    } catch (e) {
      pairQrHint.textContent = `启动配对异常：${e.message}`;
    }
  }

  btnShowPairQr.addEventListener("click", () => startOptionBPairingModal());
  btnRefreshPairQr.addEventListener("click", () => startOptionBPairingModal());
  btnClosePairQr.addEventListener("click", () => closePairQrModal(true));
  modalPairQr.addEventListener("click", event => {
    if (event.target === modalPairQr) closePairQrModal(true);
  });

  // 粘贴口令（直接调用 parsePairPayload，无 :8765 / pin= 预过滤限制）
  if (btnPastePairing) {
    btnPastePairing.addEventListener("click", async () => {
      try {
        const text = await navigator.clipboard.readText();
        if (!text || !text.trim()) {
          showStatusBox("剪贴板为空，请在手机复制连接信息后重试", "error");
          return;
        }
        const pair = parsePairPayload(text);
        if (pair) {
          await applyAndConnectPair(pair, "⚡ 成功解析剪贴板配对口令！");
        } else {
          showStatusBox("剪贴板未包含有效的地址与 6 位 PIN", "error");
        }
      } catch (err) {
        showStatusBox(`读取剪贴板受阻 (${err.message})，可直接按 Ctrl + V 粘贴`, "error");
      }
    });
  }

  // 自动搜寻局域网手机（委托 Service Worker，不误报已配对）
  if (btnAutoDiscover) {
    btnAutoDiscover.addEventListener("click", async () => {
      btnAutoDiscover.disabled = true;
      btnAutoDiscover.textContent = "🔍 搜寻中...";
      showStatusBox("正在扫描常见局域网网段寻找 ClipDown 手机端...", "info");

      try {
        const resp = await chrome.runtime.sendMessage({
          action: "AUTO_DISCOVER_PHONE",
          hintUrl: inputPhoneUrl.value.trim()
        });

        if (resp && resp.success && resp.data?.url) {
          inputPhoneUrl.value = resp.data.url;
          showStatusBox(
            `🔍 发现手机服务 (${resp.data.url})，尚未完成 PIN 认证。请点击「显示二维码，手机扫」或在下方输入 6 位 PIN 测试连接`,
            "info"
          );
          if (/^\d{6}$/.test(inputPhonePin.value.trim())) {
            await chrome.storage.local.set({ phone_url: resp.data.url, phone_pin: inputPhonePin.value.trim() });
            await testConnection(true);
          } else {
            inputPhonePin.focus();
          }
        } else {
          showStatusBox(resp?.error || "未能自动发现手机，请确认手机已开启局域网同步服务", "error");
        }
      } catch (e) {
        showStatusBox(`搜寻失败：${e.message}`, "error");
      } finally {
        btnAutoDiscover.disabled = false;
        btnAutoDiscover.textContent = "🔍 自动搜寻";
      }
    });
  }

  // 全局 Ctrl + V 粘贴识别（直接调用 parsePairPayload，无预过滤限制）
  window.addEventListener("paste", (e) => {
    const pastedText = e.clipboardData?.getData("text");
    if (!pastedText) return;
    const pair = parsePairPayload(pastedText);
    if (pair) {
      e.preventDefault();
      applyAndConnectPair(pair, "⚡ 识别到配对口令！");
    }
  });

  // 手动测试连接并保存
  btnTestSaveSettings.addEventListener("click", async () => {
    const url = sanitizeUrl(inputPhoneUrl.value);
    inputPhoneUrl.value = url;
    const pin = inputPhonePin.value.trim().replace(/\D/g, "");
    inputPhonePin.value = pin;

    if (!url) {
      showStatusBox("请输入有效的手机服务地址（例如 http://192.168.1.108:8765）", "error");
      return;
    }
    if (pin.length !== 6) {
      showStatusBox("请输入手机屏幕显示的 6 位 PIN 码", "error");
      return;
    }

    await chrome.storage.local.set({ phone_url: url, phone_pin: pin });
    showStatusBox("正在探测手机连接并校验 PIN...", "info");
    await testConnection(true);
  });

  async function testConnection(showToastBox) {
    try {
      const resp = await chrome.runtime.sendMessage({ action: "TEST_CONNECTION" });
      if (resp && resp.success) {
        const info = resp.data || {};
        updateConnectionPill(true, info.deviceName || "手机");
        if (showToastBox) {
          showStatusBox(`✅ 连接成功！已连接到 ${info.deviceName || "手机"}（版本 ${info.appVersion || "-"}）`, "success");
        }
        footerStatus.textContent = `已连接: ${info.deviceName || "手机"}`;
      } else {
        updateConnectionPill(false);
        if (showToastBox) {
          const errDetail = resp ? (resp.error || "无法访问手机") : "服务无响应";
          showStatusBox(`❌ 连接失败: ${errDetail}`, "error");
        }
        footerStatus.textContent = "未连接手机";
      }
    } catch (err) {
      updateConnectionPill(false);
      if (showToastBox) {
        showStatusBox(`❌ 网络异常: ${err.message || err}`, "error");
      }
      footerStatus.textContent = "连接异常";
    }
  }

  function updateConnectionPill(online, deviceName) {
    connectionPill.textContent = "";
    const dot = document.createElement("span");
    dot.className = "status-dot";
    const label = document.createElement("span");
    label.className = "status-label";

    if (online) {
      connectionPill.className = "pill pill-online";
      label.textContent = deviceName || "已连接";
    } else {
      connectionPill.className = "pill pill-offline";
      label.textContent = "未连接手机";
    }
    connectionPill.appendChild(dot);
    connectionPill.appendChild(label);
  }

  function showStatusBox(msg, type) {
    settingsStatusBox.className = `status-box ${type}`;
    settingsStatusBox.textContent = String(msg || "");
    settingsStatusBox.classList.remove("hidden");
  }
});
