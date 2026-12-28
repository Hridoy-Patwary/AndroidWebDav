// DAVShare Companion background service worker
// Captures HLS (.m3u8) and direct video (.mp4/.webm/.mkv/.mov) requests per tab
// so the popup can offer instant stream detection and downloading.

const MEDIA_EXT_RE = /\.(m3u8|mp4|m4v|webm|mkv|mov)(\?|#|$)/i;
const HLS_RE = /\.m3u8(\?|#|$)|mpegurl/i;
const MASTER_HINT_RE = /(master|playlist|index|manifest|adaptive|abr)[^/]*\.m3u8/i;
const PREVIEW_HINT_RE = /(preview|teaser|trailer|thumb|thumbnail|sprite|hover|storyboard|snippet|bumper|promo|ad[_-]|preroll|_preview|-preview|\/previews?\/|\/thumbs?\/|\/sprites?\/|\/hover\/|\/trailers?\/|\/ads?\/)/i;
const TINY_SEGMENT_RE = /(\.ts|\.m4s|\.aac|\.vtt|\.jpg|\.jpeg|\.png|\.webp|\.gif)(\?|#|$)/i;

const MAX_STREAMS_PER_TAB = 25;
const tabStreams = new Map(); // tabId -> Array<StreamEntry>

function normalizeServerUrl(raw) {
  const s = (raw || "").trim().replace(/\/+$/, "");
  if (!s) return "";
  if (/^https?:\/\//i.test(s)) return s;
  return `http://${s}`;
}

function getHeader(headers, name) {
  if (!Array.isArray(headers)) return "";
  const lower = name.toLowerCase();
  const hit = headers.find((h) => h && h.name && h.name.toLowerCase() === lower);
  return hit ? String(hit.value || "") : "";
}

function isPreviewUrl(url) {
  return PREVIEW_HINT_RE.test(url);
}

function classifyStream(url, contentType = "") {
  const ct = String(contentType || "").toLowerCase();
  const isHls = HLS_RE.test(url) || ct.includes("mpegurl");
  const isDirectVideo =
    /\.(mp4|m4v|webm|mkv|mov)(\?|#|$)/i.test(url) ||
    (ct.startsWith("video/") && !ct.includes("mp2t"));
  if (!isHls && !isDirectVideo) return null;
  if (!isHls && TINY_SEGMENT_RE.test(url)) return null;
  return isHls ? "hls" : "mp4";
}

function recordStream(tabId, entry) {
  if (typeof tabId !== "number" || tabId < 0) return;
  if (!entry || !entry.url || !/^https?:\/\//i.test(entry.url)) return;
  if (isPreviewUrl(entry.url)) return;

  const list = tabStreams.get(tabId) || [];
  const existingIdx = list.findIndex((item) => item.url === entry.url);
  if (existingIdx !== -1) {
    const prev = list[existingIdx];
    list[existingIdx] = {
      ...prev,
      ...entry,
      sizeBytes: entry.sizeBytes || prev.sizeBytes || 0,
      contentType: entry.contentType || prev.contentType || "",
      timestamp: Date.now(),
    };
  } else {
    list.push({ ...entry, timestamp: Date.now() });
  }

  // Filter out tiny direct MP4 clips (< 250 KB) when we know their size
  const filtered = list.filter((item) => {
    if (item.type === "hls") return true;
    if (!item.sizeBytes || item.sizeBytes <= 0) return true;
    return item.sizeBytes >= 250 * 1024;
  });

  // Sort: master m3u8 first, then other m3u8, then largest direct video
  filtered.sort((a, b) => {
    const score = (x) => {
      if (x.type === "hls" && MASTER_HINT_RE.test(x.url)) return 3;
      if (x.type === "hls") return 2;
      return 1;
    };
    const diff = score(b) - score(a);
    if (diff !== 0) return diff;
    if ((b.sizeBytes || 0) !== (a.sizeBytes || 0)) {
      return (b.sizeBytes || 0) - (a.sizeBytes || 0);
    }
    return b.timestamp - a.timestamp;
  });

  const trimmed = filtered.slice(0, MAX_STREAMS_PER_TAB);
  tabStreams.set(tabId, trimmed);
  updateBadge(tabId, trimmed.length);
}

function updateBadge(tabId, count) {
  try {
    chrome.action.setBadgeText({ tabId, text: count > 0 ? String(count) : "" });
    chrome.action.setBadgeBackgroundColor({ tabId, color: "#0284c7" });
  } catch (_) {
    // Tab may have closed
  }
}

chrome.webRequest.onHeadersReceived.addListener(
  (details) => {
    if (details.tabId < 0) return;
    if (!details.url || details.url.includes("/__api/")) return;

    const contentType = getHeader(details.responseHeaders, "content-type");
    const type = classifyStream(details.url, contentType);
    if (!type) return;

    const contentLength = parseInt(getHeader(details.responseHeaders, "content-length"), 10);
    const contentRange = getHeader(details.responseHeaders, "content-range");
    let sizeBytes = Number.isFinite(contentLength) && contentLength > 0 ? contentLength : 0;
    if (contentRange && contentRange.includes("/")) {
      const total = parseInt(contentRange.split("/")[1], 10);
      if (Number.isFinite(total) && total > 0) sizeBytes = total;
    }

    recordStream(details.tabId, {
      url: details.url,
      type,
      isMaster: type === "hls" && MASTER_HINT_RE.test(details.url),
      sizeBytes,
      contentType,
      referer: details.initiator || details.documentUrl || "",
    });
  },
  { urls: ["<all_urls>"] },
  ["responseHeaders"]
);

chrome.webRequest.onBeforeRequest.addListener(
  (details) => {
    if (details.tabId < 0) return;
    if (!details.url || details.url.includes("/__api/")) return;
    if (!MEDIA_EXT_RE.test(details.url)) return;
    const type = classifyStream(details.url, "");
    if (!type) return;

    recordStream(details.tabId, {
      url: details.url,
      type,
      isMaster: type === "hls" && MASTER_HINT_RE.test(details.url),
      sizeBytes: 0,
      contentType: "",
      referer: details.initiator || details.documentUrl || "",
    });
  },
  { urls: ["<all_urls>"] }
);

chrome.tabs.onRemoved.addListener((tabId) => {
  tabStreams.delete(tabId);
});

chrome.tabs.onUpdated.addListener((tabId, changeInfo) => {
  if (changeInfo.status === "loading" && changeInfo.url) {
    tabStreams.delete(tabId);
    updateBadge(tabId, 0);
  }
});

chrome.runtime.onInstalled.addListener(() => {
  try {
    chrome.contextMenus.create({
      id: "davshare-send-url",
      title: "Download to DAVShare server",
      contexts: ["link", "video"],
    });
  } catch (_) {}
});

chrome.contextMenus.onClicked.addListener(async (info, tab) => {
  if (info.menuItemId !== "davshare-send-url") return;
  const targetUrl = info.srcUrl || info.linkUrl;
  if (!targetUrl) return;
  const stored = await chrome.storage.local.get({ serverUrl: "", defaultFolder: "/" });
  const serverUrl = normalizeServerUrl(stored.serverUrl);
  if (!serverUrl) return;
  try {
    await fetch(`${serverUrl}/__api/download`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        action: "start",
        url: targetUrl,
        path: stored.defaultFolder || "/",
        streamType: "auto",
        referer: tab?.url || "",
      }),
    });
  } catch (_) {}
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (!msg || typeof msg !== "object") return false;
  if (msg.type === "GET_TAB_STREAMS") {
    const list = tabStreams.get(msg.tabId) || [];
    sendResponse({ streams: list });
    return false;
  }
  if (msg.type === "CLEAR_TAB_STREAMS") {
    tabStreams.delete(msg.tabId);
    updateBadge(msg.tabId, 0);
    sendResponse({ ok: true });
    return false;
  }
  return false;
});
