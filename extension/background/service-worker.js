/**
 * ClipDown 跨端助手 - Background Service Worker (MV3)
 * 负责 X (Twitter)、Instagram、YouTube、小红书的媒体解析、PC 本地下载与手机跨端同步
 */

importScripts("../shared/pairing.js");
importScripts("../shared/instagram.js");
importScripts("../shared/x.js");

const {
  sanitizePhoneUrl,
  generateChallenge,
  buildChallengePayload,
  connectionErrorForStatus,
  requirePairedStatus
} = ClipDownPairing;

const PLATFORMS = {
  x: {
    name: "X (Twitter)",
    // .twitter.com 在前，x.com 在后，确保新域 Cookie 优先覆盖旧域
    domains: [".twitter.com", "twitter.com", ".x.com", "x.com"],
    requiredCookieNames: ["auth_token"],
    essentialCookieNames: ["auth_token", "ct0", "twid"],
    requireAll: false,
    urlPattern: /x\.com|twitter\.com/i
  },
  instagram: {
    name: "Instagram",
    domains: [".instagram.com", "instagram.com", "www.instagram.com"],
    requiredCookieNames: ["sessionid"],
    essentialCookieNames: ["sessionid", "csrftoken", "ds_user_id", "mid", "ig_did", "rur"],
    requireAll: false,
    urlPattern: /instagram\.com/i
  },
  xiaohongshu: {
    name: "小红书",
    domains: [".xiaohongshu.com", "xiaohongshu.com", "www.xiaohongshu.com"],
    requiredCookieNames: ["web_session"],
    essentialCookieNames: ["web_session", "a1", "webId", "gid"],
    requireAll: false,
    urlPattern: /xiaohongshu\.com|xhslink\.com|xhslink\.cn/i
  },
  youtube: {
    name: "YouTube",
    domains: [".youtube.com", "youtube.com"],
    requiredCookieNames: ["LOGIN_INFO", "SAPISID", "__Secure-3PAPISID"],
    essentialCookieNames: [
      "LOGIN_INFO", "SAPISID", "APISID", "SID", "HSID", "SSID",
      "__Secure-1PSID", "__Secure-3PSID", "__Secure-3PAPISID"
    ],
    requireAll: false,
    urlPattern: /youtube\.com|youtu\.be/i
  },
  facebook: {
    name: "Facebook",
    domains: [".facebook.com", "facebook.com", "www.facebook.com"],
    requiredCookieNames: ["c_user", "xs"],
    essentialCookieNames: ["c_user", "xs", "datr", "fr", "sb"],
    requireAll: true,
    urlPattern: /facebook\.com/i
  }
};

const COMMON_LAN_SUBNETS = [
  "192.168.1",
  "192.168.0",
  "192.168.31",
  "192.168.43",
  "192.168.137",
  "10.0.0",
  "172.20.10"
];

const CAPTURE_LIMIT_PER_TAB = 8;
const CAPTURE_MAX_BODY_BYTES = 512 * 1024; // 单条 session 缓存上限 512KB，防止爆 chrome.storage.session 10MB 限额
const MAX_CACHED_TASKS = 500;
const WINDOWS_RESERVED_NAMES = /^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$/i;

// ── Per-tab 捕获缓存（内存 L1 + chrome.storage.session 持久化） ────────────
const tabYouTubeStreams = new Map();
const tabInstagramResponses = new Map();
const tabXhsFeedResponses = new Map();
const tabXResponses = new Map();
const tabOrigins = new Map();

function sessionKey(prefix, tabId) {
  return `cap_${prefix}_${tabId}`;
}

function saveSessionSafe(key, value) {
  if (!chrome.storage?.session) return;
  chrome.storage.session.set({ [key]: value }).catch(() => {});
}

async function readSessionSafe(key) {
  if (!chrome.storage?.session) return undefined;
  try {
    const res = await chrome.storage.session.get(key);
    return res ? res[key] : undefined;
  } catch (_) {
    return undefined;
  }
}

function pushTabResponse(map, prefix, tabId, url, body) {
  if (!tabId || tabId <= 0 || typeof body !== "string" || !body) return;
  const trimmedBody = body.length > CAPTURE_MAX_BODY_BYTES ? null : body;
  const list = map.get(tabId) || [];
  if (list.some(item => item.body === body)) return;
  list.push({ url: String(url || ""), body, ts: Date.now() });
  const sliced = list.slice(-CAPTURE_LIMIT_PER_TAB);
  map.set(tabId, sliced);

  if (trimmedBody !== null) {
    const persistable = sliced
      .filter(item => item.body.length <= CAPTURE_MAX_BODY_BYTES)
      .slice(-6);
    saveSessionSafe(sessionKey(prefix, tabId), persistable);
  }
}

async function getTabResponses(map, prefix, tabId) {
  if (!tabId || tabId <= 0) return [];
  const inMem = map.get(tabId);
  if (inMem && inMem.length > 0) return inMem;
  const fromSession = await readSessionSafe(sessionKey(prefix, tabId));
  if (Array.isArray(fromSession) && fromSession.length > 0) {
    map.set(tabId, fromSession);
    return fromSession;
  }
  return [];
}

function saveYouTubeTabStreams(tabId, tabData) {
  tabYouTubeStreams.set(tabId, tabData);
  const serialized = {
    videoId: tabData.videoId || "",
    streams: Array.from(tabData.streams.entries()).slice(-16)
  };
  saveSessionSafe(sessionKey("yt", tabId), serialized);
}

async function getYouTubeTabStreams(tabId) {
  if (!tabId || tabId <= 0) return null;
  if (tabYouTubeStreams.has(tabId)) return tabYouTubeStreams.get(tabId);
  const stored = await readSessionSafe(sessionKey("yt", tabId));
  if (stored && Array.isArray(stored.streams)) {
    const hydrated = {
      videoId: stored.videoId || "",
      streams: new Map(stored.streams)
    };
    tabYouTubeStreams.set(tabId, hydrated);
    return hydrated;
  }
  return null;
}

function clearAllTabCaches(tabId) {
  if (!tabId || tabId <= 0) return;
  tabYouTubeStreams.delete(tabId);
  tabInstagramResponses.delete(tabId);
  tabXhsFeedResponses.delete(tabId);
  tabXResponses.delete(tabId);
  tabOrigins.delete(tabId);
  if (chrome.storage?.session) {
    chrome.storage.session.remove([
      sessionKey("yt", tabId),
      sessionKey("ig", tabId),
      sessionKey("xhs", tabId),
      sessionKey("x", tabId)
    ]).catch(() => {});
  }
}

chrome.tabs.onRemoved?.addListener((tabId) => {
  clearAllTabCaches(tabId);
});

chrome.tabs.onUpdated?.addListener((tabId, changeInfo) => {
  if (!changeInfo.url) return;
  let newOrigin = "";
  try {
    newOrigin = new URL(changeInfo.url).origin;
  } catch (_) {}

  const prevOrigin = tabOrigins.get(tabId);
  tabOrigins.set(tabId, newOrigin);

  // 跨站导航清空该标签页全部缓存
  if (prevOrigin && newOrigin && prevOrigin !== newOrigin) {
    clearAllTabCaches(tabId);
    tabOrigins.set(tabId, newOrigin);
    return;
  }

  // YouTube 切换视频时清空旧视频的流缓存
  const newYtId = extractYouTubeVideoId(changeInfo.url);
  const ytData = tabYouTubeStreams.get(tabId);
  if (ytData && (!newYtId || (ytData.videoId && ytData.videoId !== newYtId))) {
    tabYouTubeStreams.delete(tabId);
    chrome.storage?.session?.remove(sessionKey("yt", tabId)).catch(() => {});
  }
});

// ── YouTube webRequest 真实播放流拦截（过滤 UMP，诚实标注无声 DASH） ──────
const YOUTUBE_MUXED_ITAGS = {
  "22": { label: "含音轨 MP4 (720p)", ext: "mp4", type: "video", videoOnly: false },
  "18": { label: "含音轨 MP4 (360p)", ext: "mp4", type: "video", videoOnly: false }
};

const YOUTUBE_VIDEO_ONLY_ITAGS = {
  "313": { label: "仅画面(无声) 2160p (WebM)", ext: "webm" },
  "315": { label: "仅画面(无声) 2160p60 (WebM)", ext: "webm" },
  "401": { label: "仅画面(无声) 2160p (AV1 MP4)", ext: "mp4" },
  "271": { label: "仅画面(无声) 1440p (WebM)", ext: "webm" },
  "308": { label: "仅画面(无声) 1440p60 (WebM)", ext: "webm" },
  "400": { label: "仅画面(无声) 1440p (AV1 MP4)", ext: "mp4" },
  "299": { label: "仅画面(无声) 1080p60 (MP4)", ext: "mp4" },
  "303": { label: "仅画面(无声) 1080p60 (WebM)", ext: "webm" },
  "137": { label: "仅画面(无声) 1080p (MP4)", ext: "mp4" },
  "248": { label: "仅画面(无声) 1080p (WebM)", ext: "webm" },
  "399": { label: "仅画面(无声) 1080p (AV1 MP4)", ext: "mp4" },
  "298": { label: "仅画面(无声) 720p60 (MP4)", ext: "mp4" },
  "302": { label: "仅画面(无声) 720p60 (WebM)", ext: "webm" },
  "136": { label: "仅画面(无声) 720p (MP4)", ext: "mp4" },
  "247": { label: "仅画面(无声) 720p (WebM)", ext: "webm" },
  "398": { label: "仅画面(无声) 720p (AV1 MP4)", ext: "mp4" },
  "135": { label: "仅画面(无声) 480p (MP4)", ext: "mp4" },
  "244": { label: "仅画面(无声) 480p (WebM)", ext: "webm" },
  "397": { label: "仅画面(无声) 480p (AV1 MP4)", ext: "mp4" },
  "134": { label: "仅画面(无声) 360p (MP4)", ext: "mp4" },
  "243": { label: "仅画面(无声) 360p (WebM)", ext: "webm" },
  "396": { label: "仅画面(无声) 360p (AV1 MP4)", ext: "mp4" },
  "133": { label: "仅画面(无声) 240p (MP4)", ext: "mp4" },
  "160": { label: "仅画面(无声) 144p (MP4)", ext: "mp4" }
};

const YOUTUBE_AUDIO_ITAGS = {
  "140": { label: "纯音频 128kbps (M4A)", ext: "m4a" },
  "141": { label: "纯音频 256kbps (M4A)", ext: "m4a" },
  "139": { label: "纯音频 48kbps (M4A)", ext: "m4a" },
  "251": { label: "纯音频 高码率 (Opus/WebM)", ext: "webm" },
  "250": { label: "纯音频 标准 (Opus/WebM)", ext: "webm" },
  "249": { label: "纯音频 低码率 (Opus/WebM)", ext: "webm" }
};

try {
  if (chrome.webRequest?.onBeforeRequest) {
    chrome.webRequest.onBeforeRequest.addListener(
      (details) => {
        const url = details.url;
        if (!url || !url.includes("googlevideo.com/videoplayback")) return;

        try {
          const urlObj = new URL(url);
          // 跳过 YouTube UMP 二进制分片协议（剥离 range 落盘也无法直接播放）
          if (urlObj.searchParams.get("ump") === "1") return;

          const itag = urlObj.searchParams.get("itag") || "";
          const mime = (urlObj.searchParams.get("mime") || "").toLowerCase();
          const docid = urlObj.searchParams.get("id") || urlObj.searchParams.get("docid") || "";

          urlObj.searchParams.delete("range");
          urlObj.searchParams.delete("rn");
          urlObj.searchParams.delete("rbuf");
          const fullStreamUrl = urlObj.toString();

          const tabId = details.tabId;
          if (!tabId || tabId <= 0) return;

          let tabData = tabYouTubeStreams.get(tabId);
          if (!tabData) {
            tabData = { videoId: docid, streams: new Map() };
          } else if (docid && tabData.videoId && tabData.videoId !== docid) {
            tabData.streams.clear();
            tabData.videoId = docid;
          }

          let entry;
          if (YOUTUBE_MUXED_ITAGS[itag]) {
            entry = { ...YOUTUBE_MUXED_ITAGS[itag] };
          } else if (YOUTUBE_VIDEO_ONLY_ITAGS[itag]) {
            entry = { ...YOUTUBE_VIDEO_ONLY_ITAGS[itag], type: "video", videoOnly: true };
          } else if (YOUTUBE_AUDIO_ITAGS[itag]) {
            entry = { ...YOUTUBE_AUDIO_ITAGS[itag], type: "audio", videoOnly: false };
          } else if (mime.startsWith("audio/")) {
            const ext = mime.includes("webm") ? "webm" : "m4a";
            entry = { label: `纯音频流 (${ext.toUpperCase()})`, ext, type: "audio", videoOnly: false };
          } else if (mime.startsWith("video/")) {
            const ext = mime.includes("webm") ? "webm" : "mp4";
            entry = { label: `仅画面(无声) 自适应流 (${ext.toUpperCase()})`, ext, type: "video", videoOnly: true };
          } else {
            return;
          }

          tabData.streams.set(itag || fullStreamUrl, {
            url: fullStreamUrl,
            itag,
            label: entry.label,
            ext: entry.ext,
            type: entry.type,
            videoOnly: !!entry.videoOnly
          });
          saveYouTubeTabStreams(tabId, tabData);
        } catch (_) {}
      },
      { urls: ["*://*.googlevideo.com/videoplayback*"] }
    );
  }
} catch (e) {
  console.warn("webRequest listener registration failed:", e);
}

// ── Cookie 检测与精准过滤 ────────────────────────────────────────────────────
async function getCookieMapForDomains(domains) {
  const cookieMap = new Map();
  const nowSec = Date.now() / 1000;
  for (const domain of domains) {
    try {
      const cookies = await chrome.cookies.getAll({ domain });
      for (const c of cookies) {
        if (!c || !c.name) continue;
        if (typeof c.expirationDate === "number" && c.expirationDate <= nowSec) continue;
        const val = String(c.value || "").trim();
        if (!val) continue;
        cookieMap.set(c.name, val);
      }
    } catch (e) {
      console.warn("getAll cookies failed for domain:", domain, e);
    }
  }
  return cookieMap;
}

function serializeCookieMap(cookieMap, allowList = null) {
  const pairs = [];
  if (Array.isArray(allowList) && allowList.length > 0) {
    for (const name of allowList) {
      const val = cookieMap.get(name);
      if (val) pairs.push(`${name}=${val}`);
    }
  } else {
    for (const [k, v] of cookieMap.entries()) {
      if (v) pairs.push(`${k}=${v}`);
    }
  }
  return pairs.join("; ");
}

async function checkPlatformCookie(platformKey) {
  const cfg = PLATFORMS[platformKey];
  if (!cfg) return { platform: platformKey, name: platformKey, loggedIn: false, cookie: "" };

  const cookieMap = await getCookieMapForDomains(cfg.domains);
  const reqNames = cfg.requiredCookieNames || [];
  const hasToken = (name) => {
    const val = cookieMap.get(name);
    return typeof val === "string" && val.trim().length > 0;
  };
  const loggedIn = reqNames.length > 0
    ? (cfg.requireAll ? reqNames.every(hasToken) : reqNames.some(hasToken))
    : false;

  return {
    platform: platformKey,
    name: cfg.name,
    loggedIn,
    cookie: serializeCookieMap(cookieMap)
  };
}

async function getEssentialCookiesForQr(platformKey) {
  const cfg = PLATFORMS[platformKey];
  if (!cfg) return { platform: platformKey, name: platformKey, loggedIn: false, cookie: "" };

  const cookieMap = await getCookieMapForDomains(cfg.domains);
  const reqNames = cfg.requiredCookieNames || [];
  const hasToken = (name) => {
    const val = cookieMap.get(name);
    return typeof val === "string" && val.trim().length > 0;
  };
  const loggedIn = reqNames.length > 0
    ? (cfg.requireAll ? reqNames.every(hasToken) : reqNames.some(hasToken))
    : false;

  const essentialStr = serializeCookieMap(cookieMap, cfg.essentialCookieNames || reqNames);
  return {
    platform: platformKey,
    name: cfg.name,
    loggedIn,
    cookie: loggedIn ? essentialStr : ""
  };
}

async function checkAllPlatformCookies() {
  const result = {};
  for (const key of Object.keys(PLATFORMS)) {
    result[key] = await checkPlatformCookie(key);
  }
  return result;
}

// ── 配对配置 & 局域网同步通信 ────────────────────────────────────────────────
async function getPairingConfig() {
  const data = await chrome.storage.local.get([
    "phone_url",
    "phone_pin",
    "phoneUrl",
    "phonePin"
  ]);
  const rawUrl = data.phone_url || data.phoneUrl || "";
  const rawPin = data.phone_pin || data.phonePin || "";
  const cleanUrl = sanitizePhoneUrl(rawUrl);
  const cleanPin = String(rawPin).trim().replace(/\D/g, "");
  return {
    phoneUrl: cleanUrl,
    phonePin: cleanPin
  };
}

async function savePairingConfig(phoneUrl, phonePin) {
  const cleanUrl = sanitizePhoneUrl(phoneUrl);
  const cleanPin = String(phonePin || "").trim().replace(/\D/g, "").slice(0, 6);
  const payload = {};
  if (cleanUrl) payload.phone_url = cleanUrl;
  if (cleanPin) payload.phone_pin = cleanPin;
  if (Object.keys(payload).length > 0) {
    await chrome.storage.local.set(payload);
  }
  return { phoneUrl: cleanUrl, phonePin: cleanPin };
}

async function fetchFromPhone(endpoint, options = {}, overrideConfig = null) {
  const { phoneUrl, phonePin } = overrideConfig || await getPairingConfig();
  if (!phoneUrl) {
    throw new Error("尚未连接手机：请先打开手机「设置 → 连接电脑」，再用电脑扫码或手动配置");
  }
  if (!/^\d{6}$/.test(phonePin)) {
    throw new Error("手机连接码不完整：请先扫码配对或输入完整 6 位 PIN");
  }
  const safeEndpoint = endpoint.startsWith("/") ? endpoint : `/${endpoint}`;
  const url = `${phoneUrl}${safeEndpoint}`;

  const headers = {
    "Content-Type": "application/json",
    "X-ClipDown-Pin": phonePin,
    ...(options.headers || {})
  };

  try {
    const resp = await fetch(url, {
      ...options,
      headers,
      signal: AbortSignal.timeout(options.timeoutMs || 8000)
    });

    let json = null;
    try {
      json = await resp.json();
    } catch (_) {}

    if (!resp.ok) {
      const errMsg = (json && json.message) ? json.message : connectionErrorForStatus(resp.status);
      throw new Error(errMsg);
    }

    if (json && json.success === false) {
      throw new Error(json.message || "手机端处理失败");
    }

    return json || {};
  } catch (err) {
    let errStr = err?.message || (err?.name ? `${err.name}` : String(err));
    if (err?.name === "TimeoutError" || String(err).includes("TimeoutError") || errStr.includes("aborted")) {
      errStr = "请求超时：手机未开启局域网同步服务，或电脑与手机不在同一 Wi-Fi";
    } else if (errStr.includes("Failed to fetch") || errStr.includes("NetworkError")) {
      errStr = "连接失败：请确认手机 ClipDown 已开启同步、IP 地址正确且处于同一局域网";
    } else if (errStr.includes("Failed to parse URL")) {
      errStr = `服务地址格式有误: ${url}`;
    } else if (errStr === "[object DOMException]") {
      errStr = "请求被中止或超时，请检查手机 ClipDown 服务是否启动";
    }
    throw new Error(errStr);
  }
}

// ── LAN 自动发现 & Option B Challenge 配对引擎 ───────────────────────────────
function parseHostPort(rawUrl) {
  const clean = sanitizePhoneUrl(rawUrl);
  if (!clean) return null;
  try {
    const u = new URL(clean);
    const port = u.port ? parseInt(u.port, 10) : (u.protocol === "https:" ? 443 : 8765);
    return { protocol: u.protocol, hostname: u.hostname, port, origin: u.origin };
  } catch (_) {
    return null;
  }
}

async function probeSyncHost(origin, timeoutMs = 1200) {
  const ctrl = new AbortController();
  const tid = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const resp = await fetch(`${origin}/api/status`, {
      method: "GET",
      signal: ctrl.signal
    });
    clearTimeout(tid);
    if (!resp.ok) return null;
    const data = await resp.json();
    // 严格校验 ClipDown SyncServer 响应结构（不以未鉴权状态误报已配对）
    if (data && typeof data.port === "number" && typeof data.paired === "boolean") {
      return {
        url: origin,
        port: data.port,
        deviceName: data.deviceName || "ClipDown 手机",
        appVersion: typeof data.appVersion === "string" ? data.appVersion : "",
        paired: false
      };
    }
  } catch (_) {
    clearTimeout(tid);
  }
  return null;
}

async function discoverPhoneOnLan(hintUrl = "", signal = null) {
  const saved = await getPairingConfig();
  const candidateRaw = hintUrl || saved.phoneUrl || "";
  const parsedHint = parseHostPort(candidateRaw);
  const preferredPort = parsedHint?.port || 8765;
  const preferredProto = parsedHint?.protocol || "http:";

  const probed = new Set();

  // 1. 先探测已保存 / 提示的完整地址（保留自定义端口）
  if (parsedHint) {
    probed.add(parsedHint.origin);
    const direct = await probeSyncHost(parsedHint.origin, 1500);
    if (direct) return direct;
  }

  // 2. 构建扫描候选：若有历史网段先扫 ±20，再回退到全部常见局域网网段
  const targets = [];
  const addTarget = (origin) => {
    if (!probed.has(origin)) {
      probed.add(origin);
      targets.push(origin);
    }
  };

  const ipMatch = parsedHint?.hostname?.match(/^(\d+\.\d+\.\d+)\.(\d+)$/);
  if (ipMatch) {
    const subnet = ipMatch[1];
    const last = parseInt(ipMatch[2], 10);
    for (let diff = 1; diff <= 20; diff++) {
      if (last + diff <= 254) addTarget(`${preferredProto}//${subnet}.${last + diff}:${preferredPort}`);
      if (last - diff >= 1) addTarget(`${preferredProto}//${subnet}.${last - diff}:${preferredPort}`);
    }
  }

  for (const subnet of COMMON_LAN_SUBNETS) {
    for (let i = 1; i <= 254; i++) {
      addTarget(`http://${subnet}.${i}:8765`);
    }
  }

  const batchSize = 48;
  for (let i = 0; i < targets.length; i += batchSize) {
    if (signal?.aborted) return null;
    const batch = targets.slice(i, i + batchSize);
    const results = await Promise.all(batch.map(origin => probeSyncHost(origin, 1100)));
    const found = results.find(Boolean);
    if (found) return found;
  }
  return null;
}

let pairingState = {
  status: "idle", // idle | waiting | paired | expired | error
  challenge: "",
  payload: "",
  phoneUrl: "",
  deviceName: "",
  appVersion: "",
  startedAt: 0,
  expiresAt: 0,
  message: "",
  error: ""
};
let pairingAbortController = null;
let pairingPollTimer = null;

function stopChallengePairing(resetState = true) {
  if (pairingPollTimer) {
    clearTimeout(pairingPollTimer);
    pairingPollTimer = null;
  }
  if (pairingAbortController) {
    pairingAbortController.abort();
    pairingAbortController = null;
  }
  if (resetState) {
    pairingState = {
      status: "idle",
      challenge: "",
      payload: "",
      phoneUrl: "",
      deviceName: "",
      appVersion: "",
      startedAt: 0,
      expiresAt: 0,
      message: "",
      error: ""
    };
  }
}

async function claimChallengeOnce(phoneUrl, challenge, signal) {
  const resp = await fetch(`${phoneUrl}/api/pair/claim`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ challenge }),
    signal: signal || AbortSignal.timeout(3000)
  });
  let data = null;
  try {
    data = await resp.json();
  } catch (_) {}
  return { status: resp.status, data };
}

function startChallengePairing(hintUrl = "") {
  stopChallengePairing(false);

  const challenge = generateChallenge();
  const payload = buildChallengePayload(challenge);
  const now = Date.now();
  const expiresAt = now + 5 * 60 * 1000;

  pairingAbortController = new AbortController();
  const signal = pairingAbortController.signal;

  pairingState = {
    status: "waiting",
    challenge,
    payload,
    phoneUrl: sanitizePhoneUrl(hintUrl),
    deviceName: "",
    appVersion: "",
    startedAt: now,
    expiresAt,
    message: "请用手机「设置 → 连接电脑 · 扫描电脑二维码」扫此码",
    error: ""
  };

  let discoveryPromise = null;
  let lastDiscoveryAt = 0;

  async function tick() {
    if (signal.aborted || pairingState.status !== "waiting") return;
    if (Date.now() >= pairingState.expiresAt) {
      pairingState = {
        ...pairingState,
        status: "expired",
        message: "二维码已过期（5 分钟），请点击重新生成",
        error: "二维码已过期"
      };
      stopChallengePairing(false);
      return;
    }

    let delayMs = 1500;
    try {
      // 确保已定位局域网中的手机服务地址
      if (!pairingState.phoneUrl) {
        const saved = await getPairingConfig();
        if (saved.phoneUrl) {
          const direct = await probeSyncHost(saved.phoneUrl, 1200);
          if (direct) {
            pairingState.phoneUrl = direct.url;
            pairingState.message = `已发现手机 (${direct.url})，等待扫码确认…`;
          }
        }
      }

      if (!pairingState.phoneUrl && !discoveryPromise && Date.now() - lastDiscoveryAt > 6000) {
        lastDiscoveryAt = Date.now();
        pairingState.message = "正在扫描局域网并等待手机扫码…";
        discoveryPromise = discoverPhoneOnLan(hintUrl, signal)
          .then((found) => {
            if (found && !signal.aborted && pairingState.status === "waiting") {
              pairingState.phoneUrl = found.url;
              pairingState.message = `已发现手机 (${found.url})，等待扫码确认…`;
            }
          })
          .catch(() => {})
          .finally(() => {
            discoveryPromise = null;
          });
      }

      if (pairingState.phoneUrl) {
        try {
          const { status, data } = await claimChallengeOnce(pairingState.phoneUrl, challenge, AbortSignal.timeout(2500));
          if (signal.aborted) return;

          if (status === 200 && data && data.success === true && /^\d{6}$/.test(String(data.pin || ""))) {
            const finalUrl = pairingState.phoneUrl;
            const finalPin = String(data.pin).trim();
            await savePairingConfig(finalUrl, finalPin);

            // 立即用新 PIN 验证 /api/status，确保真正配对通过
            const statusResp = await fetchFromPhone("/api/status", { method: "GET" }, {
              phoneUrl: finalUrl,
              phonePin: finalPin
            });
            const verified = requirePairedStatus(statusResp);

            pairingState = {
              ...pairingState,
              status: "paired",
              phoneUrl: finalUrl,
              deviceName: verified.deviceName || data.deviceName || "手机",
              appVersion: verified.appVersion || data.appVersion || "",
              message: `配对成功！已连接 ${verified.deviceName || data.deviceName || "手机"}`,
              error: ""
            };
            stopChallengePairing(false);
            return;
          } else if (status === 202) {
            pairingState.message = `已连通手机 (${pairingState.phoneUrl})，请在手机扫码确认…`;
          } else if (status === 429) {
            pairingState.message = "请求过于频繁，稍后自动重试…";
            delayMs = 5000;
          }
        } catch (_) {
          // 当前地址不可达时清空以便下次自动重新发现
          pairingState.phoneUrl = "";
        }
      }
    } catch (_) {}

    if (!signal.aborted && pairingState.status === "waiting") {
      pairingPollTimer = setTimeout(tick, delayMs);
    }
  }

  pairingPollTimer = setTimeout(tick, 300);
  return { ...pairingState };
}

// ── PC 本地下载路径规整、防弹窗轰炸与任务记录 ────────────────────────────────
function sanitizeSegment(raw, fallback = "", maxLen = 80) {
  let s = String(raw || "")
    .replace(/[\r\n\t\x00-\x1f\\/:*?"<>|]+/g, "_")
    .replace(/\s+/g, " ")
    .replace(/_+/g, "_")
    .trim()
    .replace(/^[.\s_]+|[.\s]+$/g, "");

  if (!s) return fallback;
  if (s.length > maxLen) {
    s = s.slice(0, maxLen).replace(/[.\s]+$/g, "");
  }
  if (!s) return fallback;
  if (WINDOWS_RESERVED_NAMES.test(s)) {
    s = `_${s}`;
  }
  return s;
}

function sanitizeFilename(rawFilename, defaultExt = "") {
  const raw = String(rawFilename || "").trim();
  const lastDot = raw.lastIndexOf(".");
  let base = raw;
  let ext = defaultExt;

  if (lastDot > 0 && lastDot < raw.length - 1) {
    const candidateExt = raw.slice(lastDot + 1).replace(/[^a-zA-Z0-9]/g, "").toLowerCase();
    if (candidateExt.length >= 1 && candidateExt.length <= 6) {
      base = raw.slice(0, lastDot);
      ext = candidateExt;
    }
  }

  const cleanBase = sanitizeSegment(base, "ClipDown_Media", 80);
  const cleanExt = String(ext || "").replace(/[^a-zA-Z0-9]/g, "").toLowerCase();
  return cleanExt ? `${cleanBase}.${cleanExt}` : cleanBase;
}

function sanitizeSubfolder(rawSubfolder) {
  const normalized = String(rawSubfolder || "").replace(/\\/g, "/");
  const segments = normalized
    .split("/")
    .map(seg => seg.trim())
    .filter(seg => seg && seg !== "." && seg !== "..")
    .map(seg => sanitizeSegment(seg, "", 60))
    .filter(Boolean);
  return segments.join("/");
}

async function getDownloadConfig() {
  const data = await chrome.storage.local.get([
    "downloadSubfolder",
    "groupByPlatform",
    "promptSaveAs"
  ]);

  const subfolder = data.downloadSubfolder !== undefined
    ? sanitizeSubfolder(data.downloadSubfolder)
    : "ClipDown";

  return {
    downloadSubfolder: subfolder,
    groupByPlatform: data.groupByPlatform !== false,
    promptSaveAs: !!data.promptSaveAs
  };
}

async function computeDownloadTarget(filename, platform, saveAsOverride = null) {
  const cfg = await getDownloadConfig();
  const cleanName = sanitizeFilename(filename);

  const parts = [];
  if (cfg.downloadSubfolder) {
    parts.push(cfg.downloadSubfolder);
  }
  if (cfg.groupByPlatform && platform) {
    const rawPlatFolder = PLATFORMS[platform]?.name || platform;
    const platformFolder = sanitizeSegment(rawPlatFolder, "", 40);
    if (platformFolder) parts.push(platformFolder);
  }
  parts.push(cleanName);

  const fullPath = parts.join("/");
  const folder = parts.slice(0, -1).join("/");
  // 显式布尔值优先（批量下载传 false 强制覆盖 cfg.promptSaveAs，避免弹窗轰炸）
  const shouldPrompt = typeof saveAsOverride === "boolean" ? saveAsOverride : cfg.promptSaveAs;

  return {
    fullPath,
    folder,
    saveAs: shouldPrompt,
    cleanName
  };
}

async function recordPcDownloadTask({ title, url, filename, platform, coverUrl = "", sourceUrl = "" }) {
  try {
    const stored = await chrome.storage.local.get(["cached_tasks"]);
    const list = Array.isArray(stored.cached_tasks) ? stored.cached_tasks : [];
    const ext = filename.includes(".") ? filename.split(".").pop().toLowerCase() : "";
    const kind = ["jpg", "jpeg", "png", "webp", "gif"].includes(ext)
      ? "IMAGE"
      : (["mp3", "m4a", "opus", "wav"].includes(ext) ? "AUDIO" : "VIDEO");

    const entry = {
      id: `pc_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
      title: String(title || filename || "电脑下载媒体").slice(0, 120),
      url: String(url || ""),
      fileName: filename,
      container: ext || "mp4",
      kind,
      platformId: platform || "generic",
      coverUrl: String(coverUrl || ""),
      sourceUrl: String(sourceUrl || url || ""),
      status: "COMPLETED",
      source: "pc",
      createdAt: Date.now()
    };

    const next = [entry, ...list].slice(0, MAX_CACHED_TASKS);
    await chrome.storage.local.set({ cached_tasks: next });
  } catch (e) {
    console.warn("recordPcDownloadTask failed:", e);
  }
}

async function downloadToPc(url, filename, platform = "", saveAsOverride = null, meta = {}) {
  if (!url || !/^https?:\/\//i.test(String(url))) {
    throw new Error("无效的媒体下载链接");
  }
  const target = await computeDownloadTarget(filename, platform, saveAsOverride);

  const result = await new Promise((resolve, reject) => {
    chrome.downloads.download({
      url,
      filename: target.fullPath,
      saveAs: target.saveAs,
      conflictAction: "uniquify"
    }, (downloadId) => {
      if (chrome.runtime.lastError) {
        reject(new Error(chrome.runtime.lastError.message));
      } else if (typeof downloadId !== "number") {
        reject(new Error("浏览器未创建下载任务"));
      } else {
        resolve({
          downloadId,
          filename: target.fullPath,
          folder: target.folder,
          saveAs: target.saveAs
        });
      }
    });
  });

  recordPcDownloadTask({
    title: meta.title || target.cleanName,
    url,
    filename: target.cleanName,
    platform,
    coverUrl: meta.coverUrl || "",
    sourceUrl: meta.sourceUrl || ""
  });

  return result;
}

// ── Instagram 媒体解析（支持会话响应 + 带 Cookie 的均衡括号 HTML 回退） ───────
function parseInstagramMediaObj(media) {
  if (!media || typeof media !== "object") return null;
  const author = media.owner?.username || media.user?.username || "";
  const title = media.edge_media_to_caption?.edges?.[0]?.node?.text || media.caption?.text || "";
  const items = [];

  if (media.edge_sidecar_to_children?.edges?.length > 0) {
    media.edge_sidecar_to_children.edges.forEach((edge, idx) => {
      const node = edge?.node;
      if (!node) return;
      if (node.is_video && node.video_url) {
        items.push({ url: node.video_url, type: "video", label: `Reel 视频 ${idx + 1} (MP4)`, ext: "mp4" });
      } else {
        const resList = node.display_resources || [];
        const url = resList[resList.length - 1]?.src || node.display_url;
        if (url) items.push({ url, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
      }
    });
  } else if (media.carousel_media?.length > 0) {
    media.carousel_media.forEach((it, idx) => {
      if (it.video_versions?.length > 0) {
        const bestVid = it.video_versions.reduce((b, cur) => ((cur.width || 0) > (b?.width || 0) ? cur : b), it.video_versions[0]);
        items.push({ url: bestVid.url, type: "video", label: `Reel 视频 ${idx + 1} (MP4)`, ext: "mp4" });
      } else {
        const cands = it.image_versions2?.candidates || [];
        const bestImg = cands.reduce((b, cur) => ((cur.width || 0) > (b?.width || 0) ? cur : b), cands[0]);
        if (bestImg?.url) items.push({ url: bestImg.url, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
      }
    });
  } else if (media.is_video || media.video_versions?.length > 0 || media.video_url) {
    const bestVid = media.video_versions?.length
      ? media.video_versions.reduce((b, cur) => ((cur.width || 0) > (b?.width || 0) ? cur : b), media.video_versions[0])?.url
      : media.video_url;
    if (bestVid) items.push({ url: bestVid, type: "video", label: "Reel 视频 (MP4)", ext: "mp4" });
  } else if (media.display_url || media.image_versions2?.candidates?.length > 0) {
    const cands = media.image_versions2?.candidates || [];
    const bestImg = cands.reduce((b, cur) => ((cur.width || 0) > (b?.width || 0) ? cur : b), cands[0])?.url || media.display_url;
    if (bestImg) items.push({ url: bestImg, type: "image", label: "无水印原图", ext: "jpg" });
  }

  if (!items.length) return null;
  return {
    author,
    title: (author ? `@${author}: ` : "") + (title ? title.substring(0, 60) : "Instagram 帖子"),
    cover: items[0]?.url || "",
    items
  };
}

function extractBalancedJsonAt(text, startIdx) {
  const open = text[startIdx];
  const close = open === "{" ? "}" : (open === "[" ? "]" : "");
  if (!close) return null;

  let depth = 0;
  let inString = false;
  let escaped = false;

  for (let i = startIdx; i < text.length; i++) {
    const ch = text[i];
    if (inString) {
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === "\"") {
        inString = false;
      }
      continue;
    }
    if (ch === "\"") {
      inString = true;
    } else if (ch === open) {
      depth++;
    } else if (ch === close) {
      depth--;
      if (depth === 0) return text.slice(startIdx, i + 1);
    }
  }
  return null;
}

function parseInstagramFromHtml(html, shortcode) {
  if (!html) return null;

  // 1. 解析页面内嵌 <script type="application/json"> 数据块，交给 ClipDownInstagram 精确按 shortcode 匹配
  const scriptRe = /<script[^>]*type=["']application\/json["'][^>]*>([\s\S]*?)<\/script>/gi;
  let m;
  while ((m = scriptRe.exec(html)) !== null) {
    const block = (m[1] || "").trim();
    if (block.length < 30) continue;
    if (shortcode && !block.includes(shortcode)) continue;
    const parsed = ClipDownInstagram.parseResponse(block, shortcode);
    if (parsed?.items?.length) return parsed;
  }

  // 2. 均衡括号提取 xdt_shortcode_media / shortcode_media 对象（杜绝惰性正则截断与全页 display_url 误抓）
  for (const key of ["\"xdt_shortcode_media\"", "\"shortcode_media\""]) {
    let idx = html.indexOf(key);
    while (idx !== -1) {
      const colonIdx = html.indexOf(":", idx + key.length);
      if (colonIdx !== -1) {
        let objStart = colonIdx + 1;
        while (objStart < html.length && /\s/.test(html[objStart])) objStart++;
        if (html[objStart] === "{") {
          const jsonStr = extractBalancedJsonAt(html, objStart);
          if (jsonStr) {
            try {
              const obj = JSON.parse(jsonStr);
              const code = obj.shortcode || obj.code;
              if (!shortcode || !code || code === shortcode) {
                const parsed = parseInstagramMediaObj(obj);
                if (parsed?.items?.length) return parsed;
              }
            } catch (_) {}
          }
        }
      }
      idx = html.indexOf(key, idx + key.length);
    }
  }

  return null;
}

function parseInstagramEmbedHtml(html, shortcode) {
  if (!html) return null;

  // 1. 优先解析 embed 内嵌 gql_data / shortcode_media（支持完整图集与 Reel 视频）
  const jsonCandidates = [];
  for (const key of ["\"gql_data\":", "\"shortcode_media\":"]) {
    let idx = html.indexOf(key);
    while (idx !== -1) {
      let start = idx + key.length;
      while (start < html.length && /\s/.test(html[start])) start++;
      if (html[start] === "{") {
        const raw = extractBalancedJsonAt(html, start);
        if (raw) jsonCandidates.push(raw);
      }
      idx = html.indexOf(key, idx + key.length);
    }
  }
  const ctxRe = /"contextJSON"\s*:\s*"((?:[^"\\]|\\.)*)"/g;
  let cm;
  while ((cm = ctxRe.exec(html)) !== null) {
    try {
      const unescaped = JSON.parse(`"${cm[1]}"`);
      if (unescaped.includes("shortcode_media") || unescaped.includes("gql_data")) {
        jsonCandidates.push(unescaped);
      }
    } catch (_) {}
  }

  for (const raw of jsonCandidates) {
    try {
      const parsedObj = JSON.parse(raw);
      const node = parsedObj?.gql_data?.shortcode_media
        || parsedObj?.shortcode_media
        || parsedObj?.xdt_shortcode_media
        || ((parsedObj?.video_url || parsedObj?.edge_sidecar_to_children || parsedObj?.display_url) ? parsedObj : null);
      if (node) {
        const code = node.shortcode || node.code;
        if (!shortcode || !code || code === shortcode) {
          const parsed = parseInstagramMediaObj(node);
          if (parsed?.items?.length) return parsed;
        }
      }
    } catch (_) {}
  }

  // 2. 兜底正则提取 video_url / EmbeddedMediaImage
  const items = [];
  const videoMatch = html.match(/"video_url"\s*:\s*"((?:[^"\\]|\\.)+)"/);
  if (videoMatch) {
    try {
      const url = JSON.parse(`"${videoMatch[1]}"`);
      if (/^https?:\/\//i.test(url)) {
        items.push({ url, type: "video", label: "Reel 视频 (MP4)", ext: "mp4" });
      }
    } catch (_) {}
  }
  if (!items.length) {
    const imgRe = /<img[^>]+class="[^"]*EmbeddedMediaImage[^"]*"[^>]+src=["']([^"']+)["']/gi;
    let im;
    while ((im = imgRe.exec(html)) !== null) {
      const url = im[1].replace(/&amp;/g, "&");
      if (/^https?:\/\//i.test(url)) {
        items.push({ url, type: "image", label: items.length === 0 ? "无水印原图" : `无水印原图 ${items.length + 1}`, ext: "jpg" });
      }
    }
  }
  if (!items.length) return null;
  const authorMatch = html.match(/"username"\s*:\s*"([^"]+)"/) || html.match(/instagram\.com\/([A-Za-z0-9_.]+)\//);
  const author = authorMatch ? authorMatch[1] : "";
  return {
    author,
    title: author ? `@${author}: Instagram 帖子` : "Instagram 帖子",
    cover: items[0].url,
    items
  };
}

async function queryInstagramAnonGraphql(shortcode, html, setCookieCsrf = "") {
  const lsdMatch = html.match(/"LSD",\[\],\{"token":"([^"]+)"/)
    || html.match(/"lsd":"([^"]+)"/)
    || html.match(/\["LSD",\[\],\{"token":"([^"]+)"\]/);
  const lsd = lsdMatch?.[1];
  if (!lsd) return null;
  const csrfMatch = html.match(/"(?:csrf_token|csrftoken)":"([^"]+)"/);
  const csrf = csrfMatch?.[1] || setCookieCsrf || "";
  const variables = JSON.stringify({
    shortcode,
    fetch_tagged_user_count: null,
    hoisted_comment_id: null,
    hoisted_reply_id: null
  });
  const headers = {
    "Content-Type": "application/x-www-form-urlencoded",
    "X-IG-App-ID": "936619743392459",
    "X-FB-LSD": lsd,
    "X-ASBD-ID": "129477",
    "X-FB-Friendly-Name": "PolarisPostActionLoadPostQueryQuery",
    "X-Requested-With": "XMLHttpRequest",
    "Accept": "*/*"
  };
  if (csrf) {
    headers["X-CSRFToken"] = csrf;
    headers["X-CSRF-Token"] = csrf;
  }

  const docIds = ["8845758582119845", "10015901848480474", "7950326061742207"];
  for (const docId of docIds) {
    const body = `lsd=${encodeURIComponent(lsd)}&fb_api_caller_class=RelayModern&fb_api_req_friendly_name=PolarisPostActionLoadPostQueryQuery&variables=${encodeURIComponent(variables)}&doc_id=${docId}&server_timestamps=true`;
    for (const endpoint of ["https://www.instagram.com/graphql/query", "https://www.instagram.com/api/graphql"]) {
      try {
        const resp = await fetch(endpoint, {
          method: "POST",
          credentials: "omit",
          headers,
          body,
          signal: AbortSignal.timeout(6000)
        });
        if (!resp.ok) continue;
        const text = await resp.text();
        const parsed = ClipDownInstagram.parseResponse(text, shortcode);
        if (parsed?.items?.length) return parsed;
        try {
          const root = JSON.parse(text.replace(/^\s*for\s*\(;;\);\s*/, ""));
          const node = root?.data?.xdt_shortcode_media
            || root?.data?.shortcode_media
            || root?.data?.xig_polaris_media?.if_not_gated_logged_out
            || root?.data?.xig_polaris_media?.if_not_gated
            || root?.items?.[0];
          const fromObj = parseInstagramMediaObj(node);
          if (fromObj?.items?.length) return fromObj;
        } catch (_) {}
      } catch (_) {}
    }
  }
  return null;
}

async function resolveInstagramPost(shortcode, inpageItems = [], tabId = null, sourceUrl = "") {
  if (!shortcode) {
    return { items: Array.isArray(inpageItems) ? inpageItems : [] };
  }

  // 1. 优先使用当前标签页 MAIN hook 捕获的真实 GraphQL / REST 响应
  const cachedResponses = await getTabResponses(tabInstagramResponses, "ig", tabId);
  for (let i = cachedResponses.length - 1; i >= 0; i--) {
    const parsed = ClipDownInstagram.parseResponse(cachedResponses[i].body, shortcode);
    if (parsed?.items?.length) return parsed;
  }

  // 2. 兼容旧接口（带 credentials: "include"）
  try {
    const apiUrl = `https://www.instagram.com/p/${shortcode}/?__a=1&__d=dis`;
    const resp = await fetch(apiUrl, {
      credentials: "include",
      headers: {
        "X-IG-App-ID": "936619743392459",
        "X-Requested-With": "XMLHttpRequest",
        "Accept": "*/*"
      },
      signal: AbortSignal.timeout(6000)
    });
    if (resp.ok) {
      const text = await resp.text();
      const parsedViaShared = ClipDownInstagram.parseResponse(text, shortcode);
      if (parsedViaShared?.items?.length) return parsedViaShared;
      try {
        const json = JSON.parse(text.replace(/^\s*for\s*\(;;\);\s*/, ""));
        const media = json.graphql?.shortcode_media || json.items?.[0];
        const parsed = parseInstagramMediaObj(media);
        if (parsed?.items?.length) return parsed;
      } catch (_) {}
    }
  } catch (e) {
    console.warn("Instagram __a=1 fetch failed:", e?.message || e);
  }

  // 3. 带用户 Cookie 请求帖子页面 HTML 并做均衡括号 JSON 提取
  try {
    const pageUrl = `https://www.instagram.com/p/${shortcode}/`;
    const resp = await fetch(pageUrl, {
      credentials: "include",
      headers: { "Accept": "text/html,application/xhtml+xml" },
      signal: AbortSignal.timeout(7000)
    });
    if (resp.ok) {
      const html = await resp.text();
      const parsed = parseInstagramFromHtml(html, shortcode);
      if (parsed?.items?.length) return parsed;
    }
  } catch (e) {
    console.warn("Instagram HTML fetch failed:", e?.message || e);
  }

  // 4. 免登录匿名 HTML (data-sjs) + 匿名 GraphQL（不携带 Cookie）
  const isReel = /\/reels?\//i.test(sourceUrl || "");
  const pagePaths = isReel ? ["reel", "p"] : ["p", "reel"];
  for (const path of pagePaths) {
    try {
      const resp = await fetch(`https://www.instagram.com/${path}/${shortcode}/`, {
        credentials: "omit",
        headers: { "Accept": "text/html,application/xhtml+xml" },
        signal: AbortSignal.timeout(7000)
      });
      if (!resp.ok) continue;
      const html = await resp.text();
      const parsedHtml = parseInstagramFromHtml(html, shortcode);
      if (parsedHtml?.items?.length && (!isReel || parsedHtml.items.some(it => it.type === "video"))) {
        return parsedHtml;
      }
      const parsedGql = await queryInstagramAnonGraphql(shortcode, html);
      if (parsedGql?.items?.length && (!isReel || parsedGql.items.some(it => it.type === "video"))) {
        return parsedGql;
      }
    } catch (_) {}
  }

  // 5. 免登录公开 embed/captioned/（支持 gql_data 图集与 Reel 视频）
  let embedFallback = null;
  for (const path of pagePaths) {
    try {
      const resp = await fetch(`https://www.instagram.com/${path}/${shortcode}/embed/captioned/`, {
        credentials: "omit",
        headers: { "Accept": "text/html,application/xhtml+xml" },
        signal: AbortSignal.timeout(6000)
      });
      if (!resp.ok) continue;
      const html = await resp.text();
      const parsed = parseInstagramEmbedHtml(html, shortcode);
      if (parsed?.items?.length) {
        if (parsed.items.some(it => it.type === "video")) return parsed;
        if (!embedFallback && !isReel) embedFallback = parsed;
      }
    } catch (_) {}
  }
  if (embedFallback) return embedFallback;

  // 6. 自建远端 Cobalt v10/v7 兜底（若用户已配置 custom_remote_api）
  const remoteTarget = sourceUrl || `https://www.instagram.com/${isReel ? "reel" : "p"}/${shortcode}/`;
  const remoteItems = await fetchCustomRemoteStreams(remoteTarget);
  if (remoteItems.length > 0) {
    return {
      author: "Instagram",
      title: `Instagram_${shortcode}`,
      cover: remoteItems.find(x => x.type === "image")?.url || remoteItems[0]?.url || "",
      items: remoteItems
    };
  }

  return { items: Array.isArray(inpageItems) ? inpageItems : [] };
}

// ── 小红书免登录 HTML 回退（/explore -> /discovery/item 保留 rawQuery xsec_token）─
function buildXhsDiscoveryUrl(url) {
  const noteId = extractXhsNoteId(url);
  if (!noteId || /\/discovery\/item\//i.test(String(url))) return null;
  try {
    const u = new URL(url);
    const rawQuery = u.search || "";
    return `https://www.xiaohongshu.com/discovery/item/${noteId}${rawQuery}`;
  } catch (_) {
    return `https://www.xiaohongshu.com/discovery/item/${noteId}`;
  }
}

function parseXhsInitialStateHtml(html, noteId) {
  if (!html) return null;
  const marker = html.indexOf("__INITIAL_STATE__");
  if (marker === -1) return null;
  const eq = html.indexOf("=", marker);
  if (eq === -1) return null;
  let start = html.indexOf("{", eq);
  if (start === -1) return null;
  const rawState = extractBalancedJsonAt(html, start);
  if (!rawState) return null;

  const normalized = rawState.replace(/:\s*undefined\b/g, ":null");
  let state;
  try {
    state = JSON.parse(normalized);
  } catch (_) {
    return null;
  }

  let note = state?.noteData?.data?.noteData;
  if (!note && state?.note?.noteId) note = state.note;
  if (!note && state?.note?.noteDetailMap) {
    const map = state.note.noteDetailMap;
    note = (noteId && map[noteId]?.note) || Object.values(map)[0]?.note;
  }
  if (!note && state?.noteDetailMap) {
    const map = state.noteDetailMap;
    note = (noteId && map[noteId]?.note) || Object.values(map)[0]?.note;
  }
  if (!note) return null;

  const items = [];
  const originKey = note?.video?.consumer?.originVideoKey;
  if (originKey) {
    items.push({
      url: `https://sns-video-bd.xhscdn.com/${String(originKey).replace(/^\/+/, "")}`,
      type: "video",
      label: "无水印原画视频 (MP4)",
      ext: "mp4"
    });
  } else {
    const stream = note?.video?.media?.stream || {};
    for (const codec of ["h264", "h265", "av1", "hevc"]) {
      const arr = stream[codec];
      if (Array.isArray(arr) && arr[0]) {
        const vUrl = arr[0].backupUrls?.[0] || arr[0].masterUrl;
        if (vUrl && /^https?:\/\//i.test(vUrl)) {
          items.push({ url: vUrl, type: "video", label: `视频 (${codec.toUpperCase()} MP4)`, ext: "mp4" });
          break;
        }
      }
    }
  }

  const imageList = Array.isArray(note.imageList) ? note.imageList : [];
  if (!(note.type === "video" && items.length > 0 && imageList.length <= 1)) {
    imageList.forEach((img, idx) => {
      const fileId = String(img?.fileId || "").trim().replace(/^\/+/, "");
      let imgUrl = "";
      if (fileId) {
        imgUrl = `https://ci.xiaohongshu.com/${fileId}?imageView2/format/jpeg`;
      } else {
        imgUrl = img?.urlDefault || img?.url || img?.urlPre || "";
      }
      if (imgUrl && /^https?:\/\//i.test(imgUrl)) {
        items.push({
          url: imgUrl.replace(/^http:\/\//i, "https://"),
          type: "image",
          label: imageList.length === 1 ? "无水印原图" : `无水印原图 ${idx + 1}`,
          ext: "jpg"
        });
      }
    });
  }

  if (!items.length) return null;
  return {
    platform: "xiaohongshu",
    platformName: "小红书",
    title: note.title || note.displayTitle || note.desc?.slice(0, 60) || "小红书笔记",
    author: note.user?.nickName || note.user?.nickname || "小红书博主",
    cover: items.find(x => x.type === "image")?.url || items[0].url,
    items
  };
}

async function resolveXhsPostAnonymous(url) {
  const noteId = extractXhsNoteId(url);
  const discoveryUrl = buildXhsDiscoveryUrl(url);
  const candidates = [discoveryUrl, url].filter(Boolean);
  for (const target of candidates) {
    try {
      const resp = await fetch(target, {
        credentials: "omit",
        headers: { "Accept": "text/html,application/xhtml+xml" },
        signal: AbortSignal.timeout(7000)
      });
      if (!resp.ok) continue;
      if (resp.url && (/\/login/i.test(resp.url) || /\/404\//i.test(resp.url))) continue;
      const html = await resp.text();
      if (/你访问的页面不见了|你的生活兴趣社区/.test(html.slice(0, 8000))) continue;
      const parsed = parseXhsInitialStateHtml(html, noteId);
      if (parsed?.items?.length) return parsed;
    } catch (_) {}
  }
  return null;
}

// ── 抖音免登录解析（iesdouyin.com/share/{video|note}/{id}/ -> _ROUTER_DATA） ──
function extractDouyinAwemeId(url) {
  if (!url) return null;
  const s = String(url);
  const m = s.match(/\/(?:video|note|slides)\/(\d{6,25})/) || s.match(/[?&]modal_id=(\d{6,25})/);
  return m ? m[1] : null;
}

function findDouyinAwemeItem(node) {
  if (!node || typeof node !== "object") return null;
  if (Array.isArray(node)) {
    for (const child of node) {
      const found = findDouyinAwemeItem(child);
      if (found) return found;
    }
    return null;
  }
  const infoList = node.videoInfoRes?.item_list;
  if (Array.isArray(infoList) && infoList[0]) return infoList[0];
  if (Array.isArray(node.item_list) && node.item_list[0] && (node.item_list[0].video || node.item_list[0].images)) {
    return node.item_list[0];
  }
  if (node.loaderData) {
    const found = findDouyinAwemeItem(node.loaderData);
    if (found) return found;
  }
  for (const [k, v] of Object.entries(node)) {
    if (k === "loaderData") continue;
    const found = findDouyinAwemeItem(v);
    if (found) return found;
  }
  return null;
}

async function resolveDouyinPost(targetUrl) {
  let awemeId = extractDouyinAwemeId(targetUrl);
  if (!awemeId) {
    try {
      const exp = await fetch(targetUrl, {
        credentials: "omit",
        redirect: "follow",
        signal: AbortSignal.timeout(6000)
      });
      awemeId = extractDouyinAwemeId(exp.url);
    } catch (_) {}
  }
  if (!awemeId) return null;

  const preferNote = /\/(?:note|slides)\//i.test(String(targetUrl));
  const routes = preferNote ? ["note", "video"] : ["video", "note"];
  for (const route of routes) {
    try {
      const resp = await fetch(`https://www.iesdouyin.com/share/${route}/${awemeId}/`, {
        credentials: "omit",
        headers: { "Accept": "text/html,application/xhtml+xml" },
        signal: AbortSignal.timeout(7000)
      });
      if (!resp.ok) continue;
      const html = await resp.text();
      const idx = html.indexOf("_ROUTER_DATA");
      if (idx === -1) continue;
      const jsonStart = html.indexOf("{", idx);
      if (jsonStart === -1) continue;
      const raw = extractBalancedJsonAt(html, jsonStart);
      if (!raw) continue;
      const root = JSON.parse(raw);
      const item = findDouyinAwemeItem(root);
      if (!item) continue;

      const items = [];
      const images = Array.isArray(item.images) ? item.images : [];
      if (images.length > 0) {
        images.forEach((img, i) => {
          const u = img?.url_list?.find(x => /^https?:\/\//i.test(x));
          if (u) items.push({ url: u, type: "image", label: `无水印原图 ${i + 1}`, ext: "jpg" });
          const live = img?.video?.play_addr?.url_list?.find(x => /^https?:\/\//i.test(x));
          if (live) items.push({ url: live.replace(/playwm/g, "play"), type: "video", label: `实况动图 ${i + 1} (MP4)`, ext: "mp4" });
        });
      } else {
        const bitRates = Array.isArray(item.video?.bit_rate) ? [...item.video.bit_rate] : [];
        bitRates.sort((a, b) => Number(b.bit_rate || 0) - Number(a.bit_rate || 0));
        const seen = new Set();
        for (const br of bitRates) {
          const u = br?.play_addr?.url_list?.find(x => /^https?:\/\//i.test(x));
          if (!u) continue;
          const clean = u.replace(/\/playwm\//g, "/play/").replace(/playwm/g, "play");
          if (!seen.has(clean)) {
            seen.add(clean);
            items.push({ url: clean, type: "video", label: items.length === 0 ? "无水印原画 (MP4)" : `备选 ${items.length + 1} (MP4)`, ext: "mp4" });
          }
        }
        const fallback = item.video?.play_addr?.url_list?.find(x => /^https?:\/\//i.test(x));
        if (fallback) {
          const clean = fallback.replace(/\/playwm\//g, "/play/").replace(/playwm/g, "play");
          if (!seen.has(clean)) items.push({ url: clean, type: "video", label: items.length === 0 ? "无水印 (MP4)" : "备选 (MP4)", ext: "mp4" });
        }
      }

      if (items.length > 0) {
        return {
          platform: "douyin",
          platformName: "抖音",
          title: item.desc || `Douyin_${awemeId}`,
          author: item.author?.nickname || "抖音作者",
          cover: item.video?.cover?.url_list?.[0] || items.find(x => x.type === "image")?.url || null,
          items
        };
      }
    } catch (_) {}
  }
  return null;
}

// ── 小红书 & X 捕获响应辅助解析 ──────────────────────────────────────────────
function extractXhsNoteId(url) {
  if (!url) return null;
  const m = String(url).match(/\/(?:explore|discovery\/item|user\/profile\/[^/]+)\/([a-f0-9]{20,32})/i);
  return m ? m[1] : null;
}

function parseXhsFeedResponse(body, noteId) {
  try {
    const root = JSON.parse(body);
    const itemsList = root?.data?.items;
    if (!Array.isArray(itemsList)) return null;
    const entry = itemsList.find(it => (it?.id === noteId) || (it?.note_card?.note_id === noteId))
      || (!noteId && itemsList.length === 1 ? itemsList[0] : null);
    const card = entry?.note_card;
    if (!card) return null;

    const items = [];
    const originKey = card?.video?.consumer?.origin_video_key;
    if (originKey) {
      items.push({
        url: `https://sns-video-bd.xhscdn.com/${originKey}`,
        type: "video",
        label: "无水印原画视频 (MP4)",
        ext: "mp4"
      });
    } else {
      const streams = card?.video?.media?.stream || {};
      for (const codec of ["h264", "h265", "av1"]) {
        const arr = streams[codec];
        if (Array.isArray(arr) && arr[0]?.master_url) {
          items.push({
            url: arr[0].master_url,
            type: "video",
            label: `视频 (${codec.toUpperCase()} MP4)`,
            ext: "mp4"
          });
          break;
        }
      }
    }

    if (Array.isArray(card.image_list)) {
      card.image_list.forEach((img, idx) => {
        const url = img?.url_default || img?.info_list?.[img.info_list.length - 1]?.url || img?.url;
        if (url) {
          items.push({
            url: url.startsWith("http://") ? url.replace(/^http:\/\//i, "https://") : url,
            type: "image",
            label: `无水印原图 ${idx + 1}`,
            ext: "jpg"
          });
        }
      });
    }

    if (!items.length) return null;
    return {
      platform: "xiaohongshu",
      platformName: "小红书",
      title: card.title || card.desc?.slice(0, 60) || "小红书笔记",
      author: card.user?.nickname || "小红书博主",
      cover: items.find(x => x.type === "image")?.url || items[0].url,
      items
    };
  } catch (_) {
    return null;
  }
}

function parseXGraphqlResponse(body, tweetId) {
  if (!tweetId) return null;
  try {
    const root = JSON.parse(body);
    let matchedTweet = null;

    function walk(node) {
      if (!node || typeof node !== "object" || matchedTweet) return;
      if (Array.isArray(node)) {
        for (const el of node) walk(el);
        return;
      }
      const id = node.rest_id || node.id_str;
      const legacy = node.legacy || (node.extended_entities ? node : null);
      if (String(id || "") === String(tweetId) && legacy && (legacy.extended_entities?.media || legacy.entities?.media)) {
        matchedTweet = { legacy, core: node.core };
        return;
      }
      for (const val of Object.values(node)) walk(val);
    }

    walk(root);
    if (!matchedTweet) return null;

    const mediaList = matchedTweet.legacy.extended_entities?.media || matchedTweet.legacy.entities?.media || [];
    const items = [];
    const seen = new Set();

    for (const m of mediaList) {
      if (!m) continue;
      if (m.type === "video" || m.type === "animated_gif") {
        const variants = (m.video_info?.variants || [])
          .filter(v => v?.url && (v.content_type === "video/mp4" || /\.mp4(\?|$)/i.test(v.url)))
          .sort((a, b) => Number(b.bitrate || 0) - Number(a.bitrate || 0));
        if (variants[0]?.url && !seen.has(variants[0].url)) {
          seen.add(variants[0].url);
          const isGif = m.type === "animated_gif";
          items.push({
            url: variants[0].url,
            type: "video",
            label: isGif ? "动图 (MP4)" : (variants[0].bitrate ? `视频 ${Math.round(variants[0].bitrate / 1000)} kbps` : "视频 (MP4)"),
            ext: "mp4"
          });
        }
      } else if (m.media_url_https) {
        let origUrl = m.media_url_https;
        try {
          const u = new URL(origUrl);
          u.searchParams.set("name", "orig");
          origUrl = u.toString();
        } catch (_) {}
        if (!seen.has(origUrl)) {
          seen.add(origUrl);
          items.push({ url: origUrl, type: "image", label: "原图", ext: "jpg" });
        }
      }
    }

    if (!items.length) return null;
    const author = matchedTweet.core?.user_results?.result?.legacy?.name
      || matchedTweet.core?.user_results?.result?.legacy?.screen_name
      || "";
    return {
      platform: "x",
      platformName: "X (Twitter)",
      title: matchedTweet.legacy.full_text ? String(matchedTweet.legacy.full_text).slice(0, 60) : "X_Tweet",
      author,
      cover: mediaList[0]?.media_url_https || items[0]?.url || null,
      items
    };
  } catch (_) {
    return null;
  }
}

// ── YouTube Decision 2 Option A（自建远端解析优先 + 诚实流标注 + 并行竞速 Piped）─
const PIPED_INSTANCES = [
  "https://api.piped.private.coffee",
  "https://pipedapi.tokhmi.xyz",
  "https://pipedapi.reallyaweso.me",
  "https://pipedapi.adminforge.de"
];

function extractYouTubeVideoId(url) {
  if (!url) return null;
  const s = String(url);
  const m = s.match(/(?:v=|\/shorts\/|\/embed\/|\/live\/|youtu\.be\/|\/v\/)([a-zA-Z0-9_-]{6,15})/);
  return m ? m[1] : null;
}

function buildRemoteAuthHeader(token) {
  const clean = String(token || "").trim();
  if (!clean) return null;
  if (/^(Bearer|Api-Key)\s+/i.test(clean)) return clean;
  return clean.split(".").length === 3 ? `Bearer ${clean}` : `Api-Key ${clean}`;
}

async function fetchCustomRemoteStreams(targetUrl) {
  const store = await chrome.storage.local.get([
    "custom_remote_api",
    "custom_remote_token",
    "custom_remote_jwt"
  ]);
  const rawApi = (store.custom_remote_api || "").trim().replace(/\/+$/, "");
  if (!rawApi || !/^https?:\/\//i.test(rawApi)) return [];

  const token = (store.custom_remote_token || store.custom_remote_jwt || "").trim();
  const headers = { "Accept": "application/json", "Content-Type": "application/json" };
  const authHeader = buildRemoteAuthHeader(token);
  if (authHeader) headers["Authorization"] = authHeader;

  const parseCobaltJson = (cJson, sourceTag) => {
    const out = [];
    if (!cJson || typeof cJson !== "object") return out;
    if ((cJson.status === "tunnel" || cJson.status === "redirect" || cJson.status === "stream") && cJson.url) {
      out.push({
        url: cJson.url,
        type: "video",
        videoOnly: false,
        label: `含音轨 MP4 (${sourceTag})`,
        ext: "mp4"
      });
    } else if (cJson.status === "picker" && Array.isArray(cJson.picker)) {
      cJson.picker.forEach((p, idx) => {
        if (!p?.url) return;
        const isImg = p.type === "photo";
        out.push({
          url: p.url,
          type: isImg ? "image" : "video",
          videoOnly: false,
          label: `${isImg ? "原图" : "含音轨视频"} ${idx + 1} (${sourceTag})`,
          ext: isImg ? "jpg" : "mp4"
        });
      });
    } else if (cJson.url && cJson.status !== "error") {
      out.push({
        url: cJson.url,
        type: "video",
        videoOnly: false,
        label: `含音轨 MP4 (${sourceTag})`,
        ext: "mp4"
      });
    }
    return out;
  };

  // 1. Cobalt v10: POST /
  try {
    const resp = await fetch(rawApi, {
      method: "POST",
      headers,
      body: JSON.stringify({ url: targetUrl, videoQuality: "1080" }),
      signal: AbortSignal.timeout(6000)
    });
    if (resp.ok) {
      const items = parseCobaltJson(await resp.json(), "自建服务");
      if (items.length > 0) return items;
    }
  } catch (err) {
    console.warn("Custom remote API (v10) failed:", err?.message || err);
  }

  // 2. Cobalt v7 fallback: POST /api/json
  if (!rawApi.endsWith("/api/json")) {
    try {
      const resp = await fetch(`${rawApi}/api/json`, {
        method: "POST",
        headers,
        body: JSON.stringify({ url: targetUrl, vQuality: "1080" }),
        signal: AbortSignal.timeout(6000)
      });
      if (resp.ok) {
        const items = parseCobaltJson(await resp.json(), "自建服务 v7");
        if (items.length > 0) return items;
      }
    } catch (err) {
      console.warn("Custom remote API (v7) failed:", err?.message || err);
    }
  }

  return [];
}

async function racePipedStreams(videoId) {
  if (!videoId) return [];
  const controllers = PIPED_INSTANCES.map(() => new AbortController());
  const tasks = PIPED_INSTANCES.map(async (base, idx) => {
    const timer = setTimeout(() => controllers[idx].abort(), 2500);
    try {
      const resp = await fetch(`${base}/streams/${videoId}`, {
        headers: { "Accept": "application/json" },
        signal: controllers[idx].signal
      });
      clearTimeout(timer);
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const data = await resp.json();
      const out = [];
      const videoStreams = Array.isArray(data.videoStreams) ? data.videoStreams : [];
      const audioStreams = Array.isArray(data.audioStreams) ? data.audioStreams : [];

      videoStreams.forEach((v) => {
        if (!v?.url) return;
        const q = v.quality || "默认画质";
        const ext = v.format === "MPEG_4" || v.mimeType?.includes("mp4") ? "mp4" : (v.format?.toLowerCase() || "mp4");
        const isVideoOnly = !!v.videoOnly;
        out.push({
          url: v.url,
          type: "video",
          videoOnly: isVideoOnly,
          label: isVideoOnly
            ? `仅画面(无声) ${q} (${ext.toUpperCase()})`
            : `含音轨 ${q} (${ext.toUpperCase()})`,
          ext
        });
      });

      audioStreams.slice(0, 2).forEach((a) => {
        if (!a?.url) return;
        const q = a.quality || "标准";
        const ext = a.mimeType?.includes("mp4") || a.format?.includes("m4a") ? "m4a" : "webm";
        out.push({
          url: a.url,
          type: "audio",
          videoOnly: false,
          label: `纯音频 ${q} (${ext.toUpperCase()})`,
          ext
        });
      });

      if (!out.some(x => x.type === "video")) throw new Error("no video streams");
      return out;
    } catch (err) {
      clearTimeout(timer);
      throw err;
    }
  });

  try {
    const winner = await Promise.any(tasks);
    controllers.forEach(c => c.abort());
    return winner;
  } catch (_) {
    return [];
  }
}

async function resolveYouTubeVideo(targetUrl, inpageData, senderTabId = null) {
  const videoId = extractYouTubeVideoId(targetUrl) || inpageData?.id;
  const rawTitle = inpageData?.title ? inpageData.title.replace(/ - YouTube$/, "").trim() : "";
  const title = rawTitle || "YouTube_Video";
  const author = inpageData?.author || "YouTube";
  const cover = videoId ? `https://i.ytimg.com/vi/${videoId}/maxresdefault.jpg` : (inpageData?.thumbnail || null);

  const items = [];
  const seenUrls = new Set();

  function addItem(item) {
    if (!item || !item.url || seenUrls.has(item.url)) return;
    seenUrls.add(item.url);
    items.push(item);
  }

  // 1. 自建远端解析服务（Cobalt v10 / v7）最高优先：提供完整音画合一 1080p MP4
  const remoteItems = await fetchCustomRemoteStreams(targetUrl);
  remoteItems.forEach(addItem);

  // 2. 当前标签页 webRequest 捕获的真实流（已过滤 UMP，诚实标注含音轨 / 仅画面(无声) / 纯音频）
  const ytTabData = await getYouTubeTabStreams(senderTabId);
  if (ytTabData && ytTabData.streams && (!videoId || !ytTabData.videoId || ytTabData.videoId === videoId)) {
    const streams = Array.from(ytTabData.streams.values());
    // 排序：含音轨 MP4 最前 -> 纯音频 -> 仅画面(无声) DASH
    streams.sort((a, b) => {
      const rank = (s) => (s.type === "video" && !s.videoOnly ? 0 : s.type === "audio" ? 1 : 2);
      return rank(a) - rank(b);
    });
    for (const stream of streams) {
      addItem({
        url: stream.url,
        type: stream.type,
        videoOnly: !!stream.videoOnly,
        label: stream.label,
        ext: stream.ext
      });
    }
  }

  // 3. 仅当无远端/含音轨直链时，才并行竞速 Piped（总耗时 ≤ 2.5s）
  const hasMuxedVideo = items.some(x => x.type === "video" && !x.videoOnly);
  if (!hasMuxedVideo && videoId) {
    const pipedItems = await racePipedStreams(videoId);
    pipedItems
      .sort((a, b) => Number(!!a.videoOnly) - Number(!!b.videoOnly))
      .forEach(addItem);
  }

  // 4. 页面上报的直出视频流
  if (Array.isArray(inpageData?.videos) && inpageData.videos.length > 0) {
    inpageData.videos.forEach((v, idx) => {
      addItem({
        url: v,
        type: "video",
        videoOnly: false,
        label: `页面直出视频 ${idx + 1} (MP4)`,
        ext: "mp4"
      });
    });
  }

  // 5. 高清封面保底
  if (cover) {
    addItem({
      url: cover,
      type: "image",
      label: "4K 视频封面原图 (JPG)",
      ext: "jpg"
    });
  }
  if (videoId) {
    addItem({
      url: `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
      type: "image",
      label: "高清视频封面 (JPG)",
      ext: "jpg"
    });
  }

  return {
    platform: "youtube",
    platformName: "YouTube",
    title,
    author,
    cover,
    items
  };
}

// ── 四大平台统一解析调度 ─────────────────────────────────────────────────────
async function resolveMediaForPlatform(targetUrl, inpageData, senderTabId = null) {
  const safeUrl = String(targetUrl || "");
  const urlLower = safeUrl.toLowerCase();

  // 1. X (Twitter)
  if (urlLower.includes("x.com") || urlLower.includes("twitter.com")) {
    const match = safeUrl.match(/\/status\/(\d+)/);
    if (match) {
      const tweetId = match[1];
      // 优先检查当前标签页捕获的 X GraphQL 响应（支持受保护/敏感推文）
      const xResponses = await getTabResponses(tabXResponses, "x", senderTabId);
      for (let i = xResponses.length - 1; i >= 0; i--) {
        const parsed = parseXGraphqlResponse(xResponses[i].body, tweetId);
        if (parsed?.items?.length) return parsed;
      }
      const resolved = await globalThis.ClipDownX.parseTweet(tweetId);
      if (resolved) return resolved;
    }
  }

  // 2. YouTube
  if (urlLower.includes("youtube.com") || urlLower.includes("youtu.be")) {
    return await resolveYouTubeVideo(safeUrl, inpageData, senderTabId);
  }

  // 3. Instagram
  if (urlLower.includes("instagram.com")) {
    const match = safeUrl.match(/\/(p|reel|reels|tv)\/([a-zA-Z0-9_-]+)/);
    const shortcode = match ? match[2] : (inpageData?.id || inpageData?.shortcode || null);
    if (shortcode) {
      const igRes = await resolveInstagramPost(shortcode, inpageData?.items || [], senderTabId, safeUrl);
      if (igRes?.items?.length > 0) {
        return {
          platform: "instagram",
          platformName: "Instagram",
          title: igRes.title || inpageData?.title || "Instagram 作品",
          author: igRes.author || inpageData?.author || "Instagram",
          cover: igRes.cover || inpageData?.cover || igRes.items[0]?.url,
          items: igRes.items
        };
      }
    }
  }

  // 4. 小红书（优先使用 MAIN hook 捕获的 /api/sns/web/v1/feed 响应，其次免登录 discovery/item 回退）
  if (urlLower.includes("xiaohongshu.com") || urlLower.includes("xhslink.")) {
    const noteId = extractXhsNoteId(safeUrl);
    const xhsResponses = await getTabResponses(tabXhsFeedResponses, "xhs", senderTabId);
    for (let i = xhsResponses.length - 1; i >= 0; i--) {
      const parsed = parseXhsFeedResponse(xhsResponses[i].body, noteId);
      if (parsed?.items?.length) return parsed;
    }
    const anonXhs = await resolveXhsPostAnonymous(safeUrl);
    if (anonXhs?.items?.length) return anonXhs;
  }

  // 5. 抖音（免登录 iesdouyin.com/share/{video|note}/{id}/ -> _ROUTER_DATA）
  if (urlLower.includes("douyin.com") || urlLower.includes("iesdouyin.com")) {
    const dyRes = await resolveDouyinPost(safeUrl);
    if (dyRes?.items?.length) return dyRes;
  }

  // 5. 通用 / 页面采集数据兜底（严格数组防空）
  const hasInpageItems = Array.isArray(inpageData?.items) && inpageData.items.length > 0;
  const hasInpageVideos = Array.isArray(inpageData?.videos) && inpageData.videos.length > 0;
  const hasInpageImages = Array.isArray(inpageData?.images) && inpageData.images.length > 0;

  if (inpageData && (hasInpageItems || hasInpageVideos || hasInpageImages)) {
    const items = hasInpageItems ? [...inpageData.items] : [];
    if (!hasInpageItems) {
      if (hasInpageVideos) {
        inpageData.videos.forEach((v, idx) => {
          items.push({ url: v, type: "video", label: `视频 ${idx + 1} (MP4)`, ext: "mp4" });
        });
      }
      if (hasInpageImages) {
        inpageData.images.forEach((img, idx) => {
          items.push({ url: img, type: "image", label: `无水印原图 ${idx + 1}`, ext: "jpg" });
        });
      }
    }
    return {
      platform: inpageData.platform || "generic",
      platformName: inpageData.platformName || inpageData.name || "网页媒体",
      title: inpageData.title || `${inpageData.name || "ClipDown"}_Media`,
      author: inpageData.author || "",
      cover: inpageData.cover || inpageData.images?.[0] || items[0]?.url || null,
      items
    };
  }

  return null;
}

// ── 统一消息调度中心（单监听器：捕获型同步 return false，动作型异步 return true）─
chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  if (!msg || typeof msg !== "object") return false;

  // 1. 网络响应捕获消息（无 action 字段，同步入缓存，绝不返回未知操作）
  if (msg.type === "CLIPDOWN_INSTAGRAM_RESPONSE") {
    if (sender.tab?.id) pushTabResponse(tabInstagramResponses, "ig", sender.tab.id, msg.url, msg.body);
    return false;
  }
  if (msg.type === "CLIPDOWN_XHS_FEED_RESPONSE") {
    if (sender.tab?.id) pushTabResponse(tabXhsFeedResponses, "xhs", sender.tab.id, msg.url, msg.body);
    return false;
  }
  if (msg.type === "CLIPDOWN_X_GRAPHQL_RESPONSE") {
    if (sender.tab?.id) pushTabResponse(tabXResponses, "x", sender.tab.id, msg.url, msg.body);
    return false;
  }

  if (!msg.action) return false;

  (async () => {
    try {
      switch (msg.action) {
        case "CHECK_COOKIES": {
          const res = await checkAllPlatformCookies();
          sendResponse({ success: true, data: res });
          break;
        }

        case "GET_ESSENTIAL_COOKIES_FOR_QR": {
          const res = await getEssentialCookiesForQr(msg.platform);
          sendResponse({ success: true, data: res });
          break;
        }

        case "SYNC_COOKIES_TO_PHONE": {
          const cookies = await checkAllPlatformCookies();
          const payload = {};
          for (const [k, v] of Object.entries(cookies)) {
            if (v.loggedIn && v.cookie) {
              payload[k] = v.cookie;
            }
          }
          if (Object.keys(payload).length === 0) {
            throw new Error("电脑浏览器尚未检测到 Instagram/小红书/X/YouTube/Facebook 有效登录态");
          }
          const res = await fetchFromPhone("/api/cookies", {
            method: "POST",
            body: JSON.stringify({ cookies: payload })
          });
          sendResponse({ success: true, data: res });
          break;
        }

        case "SYNC_SINGLE_COOKIE": {
          const { platform } = msg;
          const info = await checkPlatformCookie(platform);
          if (!info.loggedIn || !info.cookie) {
            throw new Error(`${info.name} 在当前电脑浏览器中未检测到有效登录态`);
          }
          const res = await fetchFromPhone("/api/cookies", {
            method: "POST",
            body: JSON.stringify({ platform, cookie: info.cookie })
          });
          sendResponse({ success: true, data: res });
          break;
        }

        case "RESOLVE_MEDIA": {
          const targetTabId = msg.tabId ?? sender.tab?.id ?? null;
          const media = await resolveMediaForPlatform(msg.url, msg.inpageData, targetTabId);
          sendResponse({ success: true, data: media });
          break;
        }

        case "RESOLVE_INSTAGRAM_POST": {
          const targetTabId = msg.tabId ?? sender.tab?.id ?? null;
          const res = await resolveInstagramPost(msg.shortcode, msg.inpageItems || [], targetTabId);
          sendResponse({ success: true, data: res });
          break;
        }

        case "GET_DOWNLOAD_CONFIG": {
          const cfg = await getDownloadConfig();
          sendResponse({ success: true, data: cfg });
          break;
        }

        case "DOWNLOAD_MEDIA_PC": {
          const { url, filename, platform, forceSaveAs, title, coverUrl, sourceUrl } = msg;
          const saveAsOverride = typeof forceSaveAs === "boolean" ? forceSaveAs : null;
          const res = await downloadToPc(url, filename, platform, saveAsOverride, { title, coverUrl, sourceUrl });
          sendResponse({ success: true, data: res });
          break;
        }

        case "DOWNLOAD_BATCH_PC": {
          const { items = [], baseTitle = "ClipDown_Media", platform = "", sourceUrl = "" } = msg;
          const safeBase = sanitizeSegment(baseTitle, "ClipDown_Media", 60);
          let succeeded = 0;
          let failedCount = 0;
          let savedFolder = "";
          const errors = [];

          for (let i = 0; i < items.length; i++) {
            const item = items[i];
            const ext = item?.ext || (item?.type === "video" ? "mp4" : "jpg");
            const name = `${safeBase}_${i + 1}.${ext}`;
            try {
              // 批量下载显式传 false，强制关闭另存为弹窗，避免弹窗轰炸
              const r = await downloadToPc(item.url, name, platform, false, {
                title: `${safeBase}_${i + 1}`,
                coverUrl: item.type === "image" ? item.url : "",
                sourceUrl
              });
              savedFolder = r.folder;
              succeeded++;
            } catch (e) {
              failedCount++;
              if (errors.length < 5) errors.push(e?.message || String(e));
              console.warn("Batch item download failed:", item?.url, e);
            }
          }
          sendResponse({
            success: succeeded > 0,
            count: succeeded,
            failedCount,
            folder: savedFolder,
            errors,
            error: succeeded === 0 ? (errors[0] || "批量下载全部失败") : undefined
          });
          break;
        }

        case "DOWNLOAD_CURRENT_TAB_PC": {
          const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
          if (!tab || !tab.url) throw new Error("未检测到当前网页标签");
          const media = await resolveMediaForPlatform(tab.url, msg.inpageData, tab.id);
          if (!media || !media.items || media.items.length === 0) {
            throw new Error("当前网页未检测到可直接下载的媒体流");
          }
          const item = media.items[0];
          const filename = `${sanitizeSegment(media.title, "ClipDown_Media", 60)}.${item.ext || "mp4"}`;
          const res = await downloadToPc(item.url, filename, media.platform, null, {
            title: media.title,
            coverUrl: media.cover || "",
            sourceUrl: tab.url
          });
          sendResponse({ success: true, data: res });
          break;
        }

        case "TEST_CONNECTION": {
          const res = await fetchFromPhone("/api/status", { method: "GET" });
          sendResponse({ success: true, data: requirePairedStatus(res) });
          break;
        }

        case "AUTO_DISCOVER_PHONE": {
          const found = await discoverPhoneOnLan(msg.hintUrl || "");
          if (!found) {
            sendResponse({ success: false, error: "未能自动发现局域网中的手机 ClipDown，请确认手机已开启同步服务并处于同一 Wi-Fi" });
          } else {
            await savePairingConfig(found.url, "");
            sendResponse({ success: true, data: found });
          }
          break;
        }

        case "START_CHALLENGE_PAIRING": {
          const state = startChallengePairing(msg.hintUrl || "");
          sendResponse({ success: true, data: state });
          break;
        }

        case "STOP_CHALLENGE_PAIRING": {
          stopChallengePairing(true);
          sendResponse({ success: true, data: { ...pairingState } });
          break;
        }

        case "GET_PAIRING_STATE": {
          sendResponse({ success: true, data: { ...pairingState } });
          break;
        }

        case "PULL_TASKS": {
          const res = await fetchFromPhone("/api/tasks", { method: "GET" });
          sendResponse({ success: true, data: res });
          break;
        }

        case "PUSH_TASKS": {
          const res = await fetchFromPhone("/api/tasks", {
            method: "POST",
            body: JSON.stringify({ tasks: Array.isArray(msg.tasks) ? msg.tasks : [] })
          });
          sendResponse({ success: true, data: res });
          break;
        }

        case "ENQUEUE_URL": {
          const res = await fetchFromPhone("/api/enqueue", {
            method: "POST",
            body: JSON.stringify({ url: msg.url })
          });
          sendResponse({ success: true, data: res });
          break;
        }

        case "PUSH_BATCH_TO_PHONE": {
          const posts = Array.isArray(msg.posts) ? msg.posts : [];
          const res = await fetchFromPhone("/api/enqueue_batch", {
            method: "POST",
            body: JSON.stringify({
              urls: posts.map(p => p.url).filter(Boolean),
              items: posts.map(p => ({
                url: p.url,
                title: p.title || p.text || p.author || "",
                coverUrl: p.coverUrl || p.cover || ""
              }))
            })
          });
          sendResponse({ success: true, data: res });
          break;
        }

        case "DOWNLOAD_PAGE_BATCH": {
          const { posts = [], platform = "Batch", subfolderName } = msg;
          const targetTabId = msg.tabId ?? sender.tab?.id ?? null;
          let succeeded = 0;
          let failedCount = 0;
          let savedFolder = "";
          const errors = [];

          for (let i = 0; i < posts.length; i++) {
            const post = posts[i];
            const authorPrefix = sanitizeSegment(post.author || "media", "media", 20);
            const postId = sanitizeSegment(post.shortcode || post.id || String(i + 1), String(i + 1), 30);
            let postItems = Array.isArray(post.items) ? post.items : [];

            // 若未提取出直链或标记 needsResolve，先走平台解析器拿到真实媒体流
            if ((post.needsResolve || postItems.length === 0) && post.url) {
              try {
                const resolved = await resolveMediaForPlatform(post.url, null, targetTabId);
                if (resolved?.items?.length > 0) {
                  postItems = resolved.items;
                }
              } catch (e) {
                console.warn("Batch post resolve failed:", post.url, e);
              }
            }

            if (postItems.length > 0) {
              for (let j = 0; j < postItems.length; j++) {
                const it = postItems[j];
                if (!it?.url) continue;
                // 杜绝把封面 JPG 错存为 .mp4
                const isCoverImg = /\.(jpe?g|png|webp)(\?|$)/i.test(it.url);
                const ext = isCoverImg
                  ? (it.url.match(/\.(jpe?g|png|webp)(?=\?|$)/i)?.[1]?.toLowerCase() === "png" ? "png" : "jpg")
                  : (it.ext || (it.type === "video" ? "mp4" : "jpg"));
                const filename = `${authorPrefix}_${postId}_${j + 1}.${ext}`;
                try {
                  const r = await downloadToPc(it.url, filename, subfolderName || platform, false, {
                    title: post.title || `${authorPrefix}_${postId}`,
                    coverUrl: post.coverUrl || post.cover || "",
                    sourceUrl: post.url || ""
                  });
                  savedFolder = r.folder;
                  succeeded++;
                } catch (e) {
                  failedCount++;
                  if (errors.length < 5) errors.push(e?.message || String(e));
                }
              }
            } else {
              const coverFallback = post.coverUrl || post.cover || "";
              if (coverFallback) {
                const filename = `${authorPrefix}_${postId}_cover.jpg`;
                try {
                  const r = await downloadToPc(coverFallback, filename, subfolderName || platform, false, {
                    title: post.title || `${authorPrefix}_${postId}`,
                    coverUrl: coverFallback,
                    sourceUrl: post.url || ""
                  });
                  savedFolder = r.folder;
                  succeeded++;
                } catch (e) {
                  failedCount++;
                  if (errors.length < 5) errors.push(e?.message || String(e));
                }
              } else {
                failedCount++;
                if (errors.length < 5) errors.push(`未解析到可下载资源: ${post.url || postId}`);
              }
            }
          }

          sendResponse({
            success: succeeded > 0,
            count: succeeded,
            failedCount,
            folder: savedFolder,
            errors,
            error: succeeded === 0 ? (errors[0] || "页面批量下载全部失败") : undefined
          });
          break;
        }

        default:
          sendResponse({ success: false, error: `未知操作: ${msg.action}` });
      }
    } catch (err) {
      const errMsg = err?.message || (err?.name ? `${err.name}` : String(err));
      if (msg.action === "TEST_CONNECTION" || msg.action === "PULL_TASKS" || msg.action === "RESOLVE_MEDIA") {
        console.warn(`[ClipDown] ${msg.action} probe notice:`, errMsg);
      } else {
        console.error("Action error:", msg.action, err);
      }
      sendResponse({ success: false, error: errMsg });
    }
  })();

  return true;
});
