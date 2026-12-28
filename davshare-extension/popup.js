const $ = (id) => document.getElementById(id);

let serverUrl = "";
let activeTab = null;
let taskPollTimer = null;
let toastTimer = null;
let probeState = null;

function normalizeServerUrl(raw) {
  const s = (raw || "").trim().replace(/\/+$/, "");
  if (!s) return "";
  if (/^https?:\/\//i.test(s)) return s;
  return `http://${s}`;
}

function showToast(msg) {
  const el = $("toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add("hidden"), 2400);
}

function formatBytes(bytes) {
  const n = Number(bytes || 0);
  if (!n || n <= 0) return "";
  const units = ["B", "KB", "MB", "GB"];
  let v = n;
  let i = 0;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return i === 0 ? `${n} B` : `${v.toFixed(1)} ${units[i]}`;
}

function escHtml(s) {
  return String(s || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function sanitizeFileName(raw, fallback = "video.mp4") {
  const cleaned = String(raw || "")
    .replace(/&[a-zA-Z0-9#]{1,16};/g, "")
    .replace(/[;\\/:*?"<>|]/g, "_")
    .replace(/\s+/g, " ")
    .trim();
  return cleaned || fallback;
}

function deriveNameFromUrl(urlStr) {
  try {
    const u = new URL(urlStr);
    const last = decodeURIComponent(u.pathname.split("/").pop() || "").trim();
    if (last) {
      return sanitizeFileName(last.replace(/\.m3u8$/i, ".mp4"), "video.mp4");
    }
  } catch (_) {}
  return "video.mp4";
}

function setConnected(ok, text) {
  $("statusDot").classList.toggle("ok", !!ok);
  $("statusText").textContent = text;
}

async function apiFetch(path, options = {}) {
  if (!serverUrl) throw new Error("Set your DAVShare server URL first");
  const resp = await fetch(`${serverUrl}${path}`, options);
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok) {
    throw new Error(data.error || `HTTP ${resp.status}`);
  }
  return data;
}

async function loadFolders() {
  const select = $("uploadFolderSelect");
  const prev = select.value || "/";
  try {
    const rootData = await apiFetch("/__api/list?path=/");
    const folders = [{ path: "/", label: "/ (Root)" }];
    const queue = (rootData.items || [])
      .filter((i) => i.isDir)
      .map((i) => ({ path: i.path, depth: 1 }));

    // Fetch up to 2 levels deep (cap 20 subfolders) for a clean dropdown
    let fetched = 0;
    while (queue.length > 0 && fetched < 20) {
      const next = queue.shift();
      folders.push({
        path: next.path,
        label: `${"\u00a0\u00a0".repeat(next.depth)}📁 ${next.path}`,
      });
      if (next.depth < 2) {
        try {
          const sub = await apiFetch(`/__api/list?path=${encodeURIComponent(next.path)}`);
          for (const item of sub.items || []) {
            if (item.isDir && fetched + queue.length < 20) {
              queue.push({ path: item.path, depth: next.depth + 1 });
            }
          }
        } catch (_) {}
      }
      fetched++;
    }

    select.innerHTML = "";
    for (const f of folders) {
      const opt = document.createElement("option");
      opt.value = f.path;
      opt.textContent = f.label;
      select.appendChild(opt);
    }
    if ([...select.options].some((o) => o.value === prev)) {
      select.value = prev;
    }
    setConnected(true, rootData.folderLabel || "Connected");
    return true;
  } catch (err) {
    setConnected(false, "Offline");
    showToast(`Connect failed: ${err.message}`);
    return false;
  }
}

async function connectServer() {
  const url = normalizeServerUrl($("serverUrlInput").value);
  if (!url) {
    showToast("Enter server URL, e.g. http://192.168.1.50:6464");
    return;
  }
  serverUrl = url;
  $("serverUrlInput").value = serverUrl;
  await chrome.storage.local.set({ serverUrl });
  const ok = await loadFolders();
  if (ok) {
    showToast("Connected to DAVShare");
    pollTasks();
  }
}

function uploadFiles(fileList) {
  const files = Array.from(fileList || []);
  if (!files.length) return;
  if (!serverUrl) {
    showToast("Connect to DAVShare server first");
    return;
  }
  const targetFolder = $("uploadFolderSelect").value || "/";
  const wrap = $("uploadStatus");
  const nameEl = $("uploadFileName");
  const pctEl = $("uploadPercent");
  const fillEl = $("uploadFill");
  wrap.classList.remove("hidden");

  let index = 0;
  const uploadNext = () => {
    if (index >= files.length) {
      nameEl.textContent = `Uploaded ${files.length} file${files.length > 1 ? "s" : ""}`;
      pctEl.textContent = "100%";
      fillEl.style.width = "100%";
      showToast("Upload complete");
      setTimeout(() => wrap.classList.add("hidden"), 2200);
      return;
    }
    const file = files[index];
    nameEl.textContent = `(${index + 1}/${files.length}) ${file.name}`;
    pctEl.textContent = "0%";
    fillEl.style.width = "0%";

    const xhr = new XMLHttpRequest();
    const qs = `path=${encodeURIComponent(targetFolder)}&name=${encodeURIComponent(file.name)}`;
    xhr.open("POST", `${serverUrl}/__api/upload?${qs}`);
    xhr.upload.onprogress = (ev) => {
      if (ev.lengthComputable) {
        const pct = Math.round((ev.loaded / ev.total) * 100);
        pctEl.textContent = `${pct}%`;
        fillEl.style.width = `${pct}%`;
      }
    };
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300) {
        index++;
        uploadNext();
      } else {
        showToast(`Upload failed (${xhr.status})`);
        wrap.classList.add("hidden");
      }
    };
    xhr.onerror = () => {
      showToast("Upload network error");
      wrap.classList.add("hidden");
    };
    xhr.send(file);
  };
  uploadNext();
}

async function runSearch() {
  const q = $("searchInput").value.trim();
  const list = $("searchResults");
  const countEl = $("searchCount");
  if (!q) {
    list.innerHTML = "";
    countEl.textContent = "";
    return;
  }
  if (!serverUrl) {
    showToast("Connect to DAVShare server first");
    return;
  }
  countEl.textContent = "Searching…";
  try {
    const data = await apiFetch("/__api/search", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ search: q, limit: 40 }),
    });
    const items = data.items || [];
    countEl.textContent = `${items.length} found`;
    if (!items.length) {
      list.innerHTML = `<li class="empty-hint">No matching files found.</li>`;
      return;
    }
    list.innerHTML = "";
    for (const item of items) {
      const li = document.createElement("li");
      li.className = "item";
      const fileUrl = `${serverUrl}${item.href || item.path}`;
      const match = item.matchLabel || (item.matchPercent ? `${item.matchPercent}%` : "");
      const meta = [formatBytes(item.size), item.path].filter(Boolean).join(" • ");
      li.innerHTML = `
        <div class="item-top">
          <span class="item-name" title="${escHtml(item.name)}">${escHtml(item.name)}</span>
          ${match ? `<span class="badge">${escHtml(match)}</span>` : ""}
          <div class="item-actions">
            <button class="mini-btn copy-btn" title="Copy URL">Copy</button>
            <button class="mini-btn accent open-btn" title="Open on server">Open</button>
          </div>
        </div>
        <div class="item-meta">${escHtml(meta)}</div>
      `;
      li.querySelector(".copy-btn").addEventListener("click", () => {
        navigator.clipboard.writeText(fileUrl).then(() => showToast("Link copied"));
      });
      li.querySelector(".open-btn").addEventListener("click", () => {
        chrome.tabs.create({ url: fileUrl });
      });
      list.appendChild(li);
    }
  } catch (err) {
    countEl.textContent = "";
    showToast(`Search failed: ${err.message}`);
  }
}

function renderStreams(streams) {
  const list = $("streamList");
  list.innerHTML = "";
  if (!streams || !streams.length) {
    list.innerHTML = `<li class="empty-hint">Play a video on this tab or click <strong>Scan Page</strong>.</li>`;
    return;
  }
  for (const s of streams) {
    const li = document.createElement("li");
    li.className = "item";
    const badgeCls = s.isMaster ? "badge master" : s.type === "hls" ? "badge hls" : "badge";
    const badgeTxt = s.isMaster ? "MASTER" : s.type === "hls" ? "HLS" : "MP4";
    const shortName = deriveNameFromUrl(s.url);
    const metaParts = [formatBytes(s.sizeBytes), s.url.replace(/^https?:\/\//, "").slice(0, 62)];
    li.innerHTML = `
      <div class="item-top">
        <span class="${badgeCls}">${badgeTxt}</span>
        <span class="item-name" title="${escHtml(s.url)}">${escHtml(shortName)}</span>
        <div class="item-actions">
          <button class="mini-btn use-btn" title="Put in box">Use</button>
          <button class="mini-btn accent dl-btn" title="Download to server">Get</button>
        </div>
      </div>
      <div class="item-meta" title="${escHtml(s.url)}">${escHtml(metaParts.filter(Boolean).join(" • "))}</div>
    `;
    li.querySelector(".use-btn").addEventListener("click", () => {
      $("downloadUrlInput").value = s.url;
      const suggested = activeTab?.title
        ? sanitizeFileName(`${activeTab.title}.mp4`, shortName)
        : shortName;
      $("downloadNameInput").value = suggested;
      probeState = null;
      $("probeResults").classList.add("hidden");
    });
    li.querySelector(".dl-btn").addEventListener("click", () => {
      const suggested = activeTab?.title
        ? sanitizeFileName(`${activeTab.title}.mp4`, shortName)
        : shortName;
      startServerDownload(s.url, suggested, s.type, s.referer || activeTab?.url || "");
    });
    list.appendChild(li);
  }
}

async function scanActivePage() {
  if (!serverUrl) {
    showToast("Connect to DAVShare server first");
    return;
  }
  const url = $("downloadUrlInput").value.trim() || activeTab?.url || "";
  if (!/^https?:\/\//i.test(url)) {
    showToast("No valid page URL to scan");
    return;
  }
  const btn = $("scanPageBtn");
  btn.disabled = true;
  btn.textContent = "Scanning…";
  try {
    const data = await apiFetch("/__api/download?action=probe", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action: "probe", url }),
    });
    probeState = data;
    const opts = data.options || [];
    if (!opts.length) {
      showToast("No streams detected");
      $("probeResults").classList.add("hidden");
      return;
    }
    $("probeTitle").textContent = data.title || "Detected streams";
    const select = $("probeOptionSelect");
    select.innerHTML = "";
    for (const opt of opts) {
      const o = document.createElement("option");
      o.value = opt.url;
      o.dataset.type = opt.type || "auto";
      o.dataset.referer = opt.referer || "";
      o.dataset.ua = opt.userAgent || "";
      o.textContent = opt.label || opt.url;
      select.appendChild(o);
    }
    $("probeResults").classList.remove("hidden");
    $("downloadUrlInput").value = opts[0].url;
    if (data.suggestedFileName) {
      $("downloadNameInput").value = data.suggestedFileName;
    }
    showToast(`Found ${opts.length} stream option${opts.length > 1 ? "s" : ""}`);
  } catch (err) {
    showToast(`Scan failed: ${err.message}`);
  } finally {
    btn.disabled = false;
    btn.textContent = "Scan Page";
  }
}

async function startServerDownload(url, name, streamType = "auto", referer = "", userAgent = "") {
  if (!serverUrl) {
    showToast("Connect to DAVShare server first");
    return;
  }
  const targetFolder = $("uploadFolderSelect").value || "/";
  try {
    await apiFetch("/__api/download", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        action: "start",
        url,
        name: sanitizeFileName(name, deriveNameFromUrl(url)),
        path: targetFolder,
        streamType,
        referer,
        userAgent,
      }),
    });
    showToast("Download started on server");
    pollTasks();
  } catch (err) {
    showToast(`Download error: ${err.message}`);
  }
}

function renderTasks(tasks) {
  const list = $("taskList");
  list.innerHTML = "";
  for (const t of (tasks || []).slice(0, 6)) {
    const li = document.createElement("li");
    li.className = "item";
    const pct = Number(t.percent || 0);
    const isActive = t.status === "downloading" || t.status === "queued";
    const statusText =
      t.status === "done"
        ? t.statusDetail || "Done"
        : t.status === "error"
          ? t.error || "Failed"
          : t.statusDetail || `${pct}%`;
    const badgeCls = t.status === "error" ? "badge error" : "badge";
    li.innerHTML = `
      <div class="item-top">
        <span class="item-name" title="${escHtml(t.fileName)}">${escHtml(t.fileName)}</span>
        <span class="${badgeCls}">${t.status === "done" ? "DONE" : t.status === "error" ? "ERR" : `${pct}%`}</span>
        ${isActive ? `<button class="mini-btn danger cancel-btn">✕</button>` : ""}
      </div>
      <div class="item-meta">${escHtml(statusText)}</div>
      ${isActive ? `<div class="progress-bar"><div class="progress-fill" style="width:${pct}%"></div></div>` : ""}
    `;
    const cancelBtn = li.querySelector(".cancel-btn");
    if (cancelBtn) {
      cancelBtn.addEventListener("click", async () => {
        try {
          await apiFetch("/__api/download", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ action: "cancel", id: t.id }),
          });
          pollTasks();
        } catch (_) {}
      });
    }
    list.appendChild(li);
  }
}

async function pollTasks() {
  if (!serverUrl) return;
  try {
    const data = await apiFetch("/__api/download");
    const tasks = data.tasks || [];
    renderTasks(tasks);
    const hasActive = tasks.some((t) => t.status === "downloading" || t.status === "queued");
    clearTimeout(taskPollTimer);
    if (hasActive) {
      taskPollTimer = setTimeout(pollTasks, 1200);
    }
  } catch (_) {}
}

async function init() {
  const stored = await chrome.storage.local.get({ serverUrl: "", defaultFolder: "/" });
  serverUrl = normalizeServerUrl(stored.serverUrl);
  $("serverUrlInput").value = serverUrl;

  const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
  activeTab = tabs[0] || null;
  if (activeTab?.id != null) {
    chrome.runtime.sendMessage({ type: "GET_TAB_STREAMS", tabId: activeTab.id }, (resp) => {
      renderStreams(resp?.streams || []);
    });
  } else {
    renderStreams([]);
  }

  $("connectBtn").addEventListener("click", connectServer);
  $("serverUrlInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") connectServer();
  });
  $("openWebBtn").addEventListener("click", () => {
    if (serverUrl) chrome.tabs.create({ url: serverUrl });
    else showToast("Enter your server URL first");
  });

  $("refreshFoldersBtn").addEventListener("click", loadFolders);
  $("uploadFolderSelect").addEventListener("change", () => {
    chrome.storage.local.set({ defaultFolder: $("uploadFolderSelect").value || "/" });
  });

  const dropZone = $("dropZone");
  const fileInput = $("fileInput");
  dropZone.addEventListener("click", () => fileInput.click());
  fileInput.addEventListener("change", () => {
    uploadFiles(fileInput.files);
    fileInput.value = "";
  });
  dropZone.addEventListener("dragover", (e) => {
    e.preventDefault();
    dropZone.classList.add("dragover");
  });
  dropZone.addEventListener("dragleave", () => dropZone.classList.remove("dragover"));
  dropZone.addEventListener("drop", (e) => {
    e.preventDefault();
    dropZone.classList.remove("dragover");
    uploadFiles(e.dataTransfer?.files);
  });

  $("searchBtn").addEventListener("click", runSearch);
  $("searchInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") runSearch();
  });

  $("scanPageBtn").addEventListener("click", scanActivePage);
  $("clearStreamsBtn").addEventListener("click", () => {
    if (activeTab?.id != null) {
      chrome.runtime.sendMessage({ type: "CLEAR_TAB_STREAMS", tabId: activeTab.id }, () => {
        renderStreams([]);
      });
    }
  });

  $("probeOptionSelect").addEventListener("change", (e) => {
    const opt = e.target.selectedOptions[0];
    if (opt) $("downloadUrlInput").value = opt.value;
  });

  $("downloadBtn").addEventListener("click", () => {
    const url = $("downloadUrlInput").value.trim();
    const name = $("downloadNameInput").value.trim();
    if (!url) {
      showToast("Enter a video, .m3u8, or page URL");
      return;
    }
    const selOpt = $("probeOptionSelect").selectedOptions?.[0];
    if (selOpt && selOpt.value === url) {
      startServerDownload(
        url,
        name || probeState?.suggestedFileName || deriveNameFromUrl(url),
        selOpt.dataset.type || "auto",
        selOpt.dataset.referer || "",
        selOpt.dataset.ua || ""
      );
    } else if (/\.m3u8(\?|#|$)|\.(mp4|m4v|webm|mkv|mov)(\?|#|$)/i.test(url)) {
      startServerDownload(url, name || deriveNameFromUrl(url), "auto", activeTab?.url || "");
    } else {
      // Looks like a web page URL -> probe it automatically first
      scanActivePage();
    }
  });

  if (serverUrl) {
    const ok = await loadFolders();
    if (ok) {
      if (stored.defaultFolder && [...$("uploadFolderSelect").options].some((o) => o.value === stored.defaultFolder)) {
        $("uploadFolderSelect").value = stored.defaultFolder;
      }
      pollTasks();
    }
  }
}

init();
