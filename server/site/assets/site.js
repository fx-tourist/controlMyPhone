"use strict";
const endpoint = "https://control.example.invalid/mcp";
const configCode = document.getElementById("config-json");
const tabs = [...document.querySelectorAll("[data-client]")];
let toastTimer;

function announce(message) {
  const toast = document.getElementById("copy-status");
  toast.textContent = message;
  toast.classList.add("visible");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toast.classList.remove("visible"), 2400);
}

async function copy(text) {
  try {
    await navigator.clipboard.writeText(text);
    announce("已复制");
  } catch {
    announce("复制未成功，请选中文本手动复制");
  }
}

function selectClient(tab) {
  const entry = { type: "http", url: endpoint, headers: { Authorization: "Bearer YOUR_MCP_TOKEN" } };
  const config = tab.dataset.client === "vscode" ? { servers: { controlmyphone: entry } } : { mcpServers: { controlmyphone: entry } };
  configCode.textContent = JSON.stringify(config, null, 2);
  document.getElementById("config-code").setAttribute("aria-labelledby", tab.id);
  for (const item of tabs) {
    item.setAttribute("aria-selected", String(item === tab));
    item.tabIndex = item === tab ? 0 : -1;
  }
}

for (const tab of tabs) {
  tab.addEventListener("click", () => selectClient(tab));
  tab.addEventListener("keydown", event => {
    let index = tabs.indexOf(tab);
    if (event.key === "ArrowRight") index = (index + 1) % tabs.length;
    else if (event.key === "ArrowLeft") index = (index - 1 + tabs.length) % tabs.length;
    else if (event.key === "Home") index = 0;
    else if (event.key === "End") index = tabs.length - 1;
    else return;
    event.preventDefault();
    selectClient(tabs[index]);
    tabs[index].focus();
  });
}
document.getElementById("copy-config").addEventListener("click", () => copy(configCode.textContent));
for (const button of document.querySelectorAll("[data-copy]")) {
  button.addEventListener("click", () => copy(document.getElementById(button.dataset.copy).textContent));
}

async function loadRelease() {
  const button = document.getElementById("download-apk");
  const version = document.getElementById("release-version");
  const notes = document.getElementById("release-notes");
  try {
    const response = await fetch("/api/app/latest", { cache: "no-store", signal: AbortSignal.timeout(12000) });
    if (!response.ok) throw new Error("release unavailable");
    const release = await response.json();
    if (!release.available) {
      version.textContent = "版本准备中";
      notes.textContent = "客户端尚未发布。发布后，此处会显示最新版本和下载链接。";
      button.textContent = "等待客户端发布";
      return;
    }
    const url = new URL(release.downloadUrl);
    if (url.origin !== new URL(endpoint).origin || !/^\/downloads\/[A-Za-z0-9][A-Za-z0-9._-]*\.apk$/.test(url.pathname)) {
      throw new Error("invalid download URL");
    }
    version.textContent = `v${release.versionName} · 开发版`;
    notes.textContent = release.releaseNotes || "最新 Android 客户端。";
    button.href = release.downloadUrl;
    button.removeAttribute("aria-disabled");
    button.textContent = `下载 v${release.versionName}`;
    const size = (release.fileSize / 1024 / 1024).toFixed(1);
    const date = new Intl.DateTimeFormat("zh-CN", { timeZone: "Asia/Shanghai", year: "numeric", month: "2-digit", day: "2-digit" }).format(new Date(release.publishedAt));
    document.getElementById("release-details").textContent = `${size} MB · ${date} 发布 · Android 7.0+`;
    document.getElementById("release-sha").textContent = release.sha256;
    document.getElementById("checksum-details").hidden = false;
  } catch {
    version.textContent = "暂时无法读取版本";
    notes.textContent = "请稍后刷新重试。你也可以先查看 MCP 配置与连接步骤。";
    button.textContent = "版本信息暂不可用";
  }
}
loadRelease();
