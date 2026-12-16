/* LEHA AirLink v1.0.0 Desktop Controller */

(() => {
  "use strict";

  const state = {
    config: {},
    diagnostics: {},
    peers: [],
    selectedPeerId: null,
    lanQueue: [],
    transfers: [],
    notifiedDoneIds: new Set(),
    mobile: {
      enabled: true,
      url: "",
      qr_svg: "",
      receive_folder: "",
      media_folder: "",
      separate_mobile_media: false,
      staged_files: [],
      phones: [],
    },
    chatMode: "lan",
    chatLanChannels: { __lan_room__: [] },
    activeLanChannel: "__lan_room__",
    chatRemote: {
      enabled: false,
      relay_url: "",
      room_code: "leha-vault",
      peers: [],
      channels: { __remote_room__: [] },
    },
    activeRemoteChannel: "__remote_room__",
    phoneFsDevices: [],
    activePhoneFsId: null,
    activePhoneFsPath: "",
    phoneFsEntries: [],
    clipboardItems: [],
    tunnel: { status: "stopped", active: false, url: "", qr_svg: "", error: "" },
    previewTarget: null,
    pendingOfferId: null,
  };

  const $ = (id) => document.getElementById(id);

  function esc(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function fmtBytes(n) {
    let val = Math.max(0, Number(n) || 0);
    const units = ["B", "KB", "MB", "GB", "TB"];
    let i = 0;
    while (val >= 1024 && i < units.length - 1) {
      val /= 1024;
      i += 1;
    }
    return i === 0 ? `${Math.round(val)} B` : `${val.toFixed(1)} ${units[i]}`;
  }

  function fmtTime(ts) {
    const d = new Date((ts || Date.now() / 1000) * 1000);
    return d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  }

  function toast(text) {
    const stack = $("toastStack");
    const el = document.createElement("div");
    el.className = "toast";
    el.textContent = text;
    stack.appendChild(el);
    setTimeout(() => {
      el.style.opacity = "0";
      el.style.transition = "opacity 0.25s ease";
      setTimeout(() => el.remove(), 260);
    }, 3200);
  }

  function playCue(kind) {
    try {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (!Ctx) return;
      const ctx = new Ctx();
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.connect(gain);
      gain.connect(ctx.destination);
      const t = ctx.currentTime;
      osc.type = kind === "chat" ? "sine" : "triangle";
      osc.frequency.setValueAtTime(kind === "chat" ? 920 : 560, t);
      osc.frequency.exponentialRampToValueAtTime(kind === "chat" ? 1240 : 740, t + 0.09);
      gain.gain.setValueAtTime(0.07, t);
      gain.gain.exponentialRampToValueAtTime(0.001, t + 0.24);
      osc.start(t);
      osc.stop(t + 0.26);
      setTimeout(() => ctx.close().catch(() => {}), 400);
    } catch (_) {
      // Ignore audio blocks prior to user gesture
    }
  }

  async function apiGet(url) {
    const res = await fetch(url, { cache: "no-store" });
    return res.json();
  }

  async function apiPost(url, payload = {}) {
    const res = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    return res.json();
  }

  /* Client-side AES-256-GCM encryption for Remote Relay */
  async function deriveKey(secret) {
    const enc = new TextEncoder();
    const base = await crypto.subtle.importKey(
      "raw",
      enc.encode(secret || "leha-vault"),
      { name: "PBKDF2" },
      false,
      ["deriveKey"]
    );
    return crypto.subtle.deriveKey(
      {
        name: "PBKDF2",
        salt: enc.encode("leha-airlink-v1-kdf"),
        iterations: 100000,
        hash: "SHA-256",
      },
      base,
      { name: "AES-GCM", length: 256 },
      false,
      ["encrypt", "decrypt"]
    );
  }

  function toB64(bytes) {
    let bin = "";
    bytes.forEach((b) => { bin += String.fromCharCode(b); });
    return btoa(bin);
  }

  function fromB64(b64) {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
    return out;
  }

  async function encryptMsg(plain, room) {
    if (!window.crypto || !crypto.subtle) {
      return { ciphertext: btoa(unescape(encodeURIComponent(plain))), iv: "plain" };
    }
    const key = await deriveKey(room);
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const buf = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, new TextEncoder().encode(plain));
    return { ciphertext: toB64(new Uint8Array(buf)), iv: toB64(iv) };
  }

  async function decryptMsg(cipher, ivB64, room) {
    if (!cipher) return "";
    if (ivB64 === "plain" || !window.crypto || !crypto.subtle) {
      try { return decodeURIComponent(escape(atob(cipher))); } catch (_) { return "[Encrypted]"; }
    }
    try {
      const key = await deriveKey(room);
      const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: fromB64(ivB64) }, key, fromB64(cipher));
      return new TextDecoder().decode(plain);
    } catch (_) {
      return "[Không thể giải mã — mã phòng không khớp]";
    }
  }

  function switchView(name) {
    document.querySelectorAll(".nav-item").forEach((b) => b.classList.toggle("active", b.dataset.view === name));
    document.querySelectorAll(".view").forEach((v) => v.classList.toggle("active", v.id === `view-${name}`));
    if (name === "settings") refreshDiagnostics();
  }

  function applyTheme(theme) {
    const dark = theme === "dark";
    document.documentElement.setAttribute("data-theme", dark ? "dark" : "light");
    $("sunSvg").classList.toggle("hidden", dark);
    $("moonSvg").classList.toggle("hidden", !dark);
  }

  async function saveConfig(patch) {
    const res = await apiPost("/api/config", patch);
    if (res.ok && res.config) {
      state.config = res.config;
      syncConfigUI();
      $("saveStatePill").textContent = "✓ Đã lưu cấu hình";
    }
  }

  function syncConfigUI() {
    const c = state.config;
    const ip = (state.diagnostics.system && state.diagnostics.system.ip) || "127.0.0.1";
    $("sidebarDeviceName").textContent = c.device_name || "LEHA-Node";
    $("sidebarDeviceIp").textContent = ip;
    applyTheme(c.theme || "light");

    $("cfgDeviceName").value = c.device_name || "";
    $("cfgStartWindows").checked = Boolean(c.start_with_windows);
    $("cfgWinShareMenu").checked = Boolean(state.diagnostics.windows_share_installed);
    $("cfgKeepBg").checked = Boolean(c.keep_background_service);
    $("cfgSound").checked = Boolean(c.sound_transfer);

    $("cfgSeparateMedia").checked = Boolean(c.separate_mobile_media);
    $("cfgReceiveDir").value = c.receive_dir || "";
    $("cfgMediaDir").value = c.media_sync_dir || "";
    document.querySelectorAll('input[name="dupPolicy"]').forEach((r) => {
      r.checked = r.value === (c.duplicate_policy || "rename");
    });

    $("cfgPairPin").value = c.pair_pin || "";
    $("cfgConfirmIncoming").checked = Boolean(c.confirm_incoming);
    $("cfgAutoAcceptPin").checked = Boolean(c.auto_accept_pin);
    $("mobileBridgeToggle").checked = Boolean(c.mobile_bridge_enabled);
    $("cfgClipAutoSync").checked = Boolean(c.clipboard_auto_sync);
    $("cfgRemoteControl").checked = c.remote_control_enabled !== false;
    $("mobilePcBrowseToggle").checked = c.pc_browse_enabled !== false;
    $("cfgPcBrowseEnabled").checked = c.pc_browse_enabled !== false;
    document.querySelectorAll('input[name="pcBrowseScope"]').forEach((r) => {
      r.checked = r.value === (c.pc_browse_scope || "full");
    });
    renderPcSharedRoots();

    $("chatLanToggle").checked = Boolean(c.chat_lan_enabled);
    $("chatRemoteToggle").checked = Boolean(c.chat_remote_enabled);
    $("chatRemoteBadge").textContent = c.chat_remote_enabled ? "Đang hoạt động" : "Đang tắt";
    $("relayUrlInput").value = c.remote_relay_url || "";
    $("relayRoomInput").value = c.remote_room_code || "leha-vault";
  }

  function renderDiagnostics() {
    const d = state.diagnostics || {};
    const fwOpen = Boolean(d.firewall_open);
    $("fwStateLabel").textContent = fwOpen
      ? "✓ Đã cấp phép tường lửa cho LEHA AirLink"
      : "Chưa phát hiện rule tường lửa Windows";

    const shareInstalled = Boolean(d.windows_share_installed);
    $("cfgWinShareMenu").checked = shareInstalled;
    $("winShareStatusSub").textContent = shareInstalled
      ? "✓ Đã gắn vào chuột phải Explorer & mục Send to (Gửi tới)"
      : "Bật để chuột phải tệp/thư mục bất kỳ → Gửi nhanh qua LEHA AirLink";

    const rows = [
      { label: "Radar phát hiện LAN (UDP)", port: d.udp_discovery?.port || 53410, ok: d.udp_discovery?.active },
      { label: "Kênh truyền tệp tốc độ cao (TCP)", port: d.tcp_transfer?.port || 53411, ok: d.tcp_transfer?.active },
      { label: "Cầu nối Di động QR (HTTP)", port: d.mobile_http?.port || 53412, ok: d.mobile_http?.active },
      { label: "Máy chủ điều khiển cục bộ", port: d.local_ui?.port || 53419, ok: d.local_ui?.active },
    ];
    $("diagGrid").innerHTML =
      rows
        .map(
          (r) => `
          <div class="diag-item">
            <div>
              <strong>${esc(r.label)}</strong>
              <div class="row-sub">Cổng ${r.port}</div>
            </div>
            <span class="${r.ok ? "pill-ok" : "pill-muted"}">${r.ok ? "Đang lắng nghe" : "Tạm dừng"}</span>
          </div>`
        )
        .join("") +
      `<div class="diag-item">
        <div>
          <strong>Môi trường thực thi</strong>
          <div class="row-sub">${esc(d.system?.os || "")} ${esc(d.system?.os_release || "")} · Python ${esc(d.system?.python || "")}</div>
        </div>
        <span class="pill-teal">${esc(d.system?.ip || "127.0.0.1")}</span>
      </div>`;
  }

  async function refreshDiagnostics() {
    state.diagnostics = await apiGet("/api/diagnostics");
    syncConfigUI();
    renderDiagnostics();
  }

  function renderPeers() {
    const online = state.peers.filter((p) => p.online);
    const badge = $("navPeerBadge");
    badge.textContent = String(online.length);
    badge.classList.toggle("hidden", online.length === 0);

    const list = $("lanPeerList");
    if (state.peers.length === 0) {
      list.innerHTML = `
        <div class="empty-box">
          <div class="spinner"></div>
          <div><strong>Đang quét thiết bị cùng mạng LAN...</strong></div>
          <div>Mở LEHA AirLink trên máy tính khác cùng WiFi hoặc thêm thủ công theo IP bên dưới.</div>
        </div>`;
    } else {
      list.innerHTML = state.peers
        .map((p) => {
          const sel = p.device_id === state.selectedPeerId ? "selected" : "";
          const pin = p.pin_required ? '<span class="pill-muted">PIN</span>' : "";
          const st = p.online ? '<span class="pill-ok">Online</span>' : '<span class="pill-muted">Offline</span>';
          return `
            <div class="peer-card ${sel}" data-peer-id="${esc(p.device_id)}">
              <div>
                <div class="peer-name">${esc(p.name)}</div>
                <div class="peer-ip">${esc(p.ip)} · ${esc(p.os || "PC")}</div>
              </div>
              <div class="btn-row">${pin}${st}</div>
            </div>`;
        })
        .join("");
    }
    updateSendButton();
    renderChatChannels();
  }

  function renderLanQueue() {
    const chips = $("lanQueueChips");
    const meta = $("lanQueueMeta");
    const clearBtn = $("lanClearQueueBtn");

    if (state.lanQueue.length === 0) {
      chips.innerHTML = "";
      meta.textContent = "Chưa chọn dữ liệu gửi";
      clearBtn.classList.add("hidden");
    } else {
      const total = state.lanQueue.reduce((sum, x) => sum + (x.size || 0), 0);
      meta.textContent = `Đã chọn ${state.lanQueue.length} mục · Tổng ${fmtBytes(total)}`;
      clearBtn.classList.remove("hidden");
      chips.innerHTML = state.lanQueue
        .map(
          (item, idx) => `
          <div class="chip">
            <span class="chip-name" title="${esc(item.name)}">${esc(item.name)}</span>
            <span class="chip-size">${fmtBytes(item.size)}</span>
            <button class="chip-x" data-rm-queue="${idx}">&times;</button>
          </div>`
        )
        .join("");
    }
    updateSendButton();
  }

  function updateSendButton() {
    const btn = $("lanSendBtn");
    const peer = state.peers.find((p) => p.device_id === state.selectedPeerId);
    if (!peer) {
      btn.disabled = true;
      btn.textContent = "Chọn máy đích bên phải";
      return;
    }
    if (state.lanQueue.length === 0) {
      btn.disabled = true;
      btn.textContent = `Gửi tới ${peer.name}`;
      return;
    }
    btn.disabled = false;
    btn.textContent = `Gửi ${state.lanQueue.length} mục tới ${peer.name}`;
  }

  function renderMobile() {
    const m = state.mobile;
    $("mobileQrBox").innerHTML = m.qr_svg || "";
    $("mobileUrlInput").value = m.url || "";
    $("mobileRecvFolderInput").value = m.receive_folder || "";
    $("mobileMediaFolderInput").value = m.media_folder || "";
    $("mobileBridgeToggle").checked = Boolean(m.enabled);

    const phones = m.phones || [];
    const pBadge = $("navPhoneBadge");
    pBadge.textContent = String(phones.length);
    pBadge.classList.toggle("hidden", phones.length === 0);

    const phonesBox = $("connectedPhonesBox");
    if (phones.length === 0) {
      phonesBox.innerHTML = '<span class="muted">Chưa có thiết bị nào quét mã QR phiên này.</span>';
    } else {
      phonesBox.innerHTML = phones
        .map((p) => `<span class="pill-ok">${esc(p.device_type)} · ${esc(p.ip)}</span>`)
        .join("");
    }

    const chips = $("mobileStagedChips");
    const files = m.staged_files || [];
    if (files.length === 0) {
      chips.innerHTML = "";
    } else {
      chips.innerHTML = files
        .map(
          (f) => `
          <div class="chip">
            <span class="chip-name" title="${esc(f.name)}">${esc(f.name)}</span>
            <span class="chip-size">${fmtBytes(f.size)}</span>
            <button class="chip-x" data-unstage="${esc(f.id)}">&times;</button>
          </div>`
        )
        .join("");
    }

    renderMobileReceivedGallery();
  }

  function renderMobileReceivedGallery() {
    const grid = $("mobileReceivedGrid");
    const items = state.transfers.filter((t) => t.scope === "mobile" && t.direction === "receive");
    if (items.length === 0) {
      grid.innerHTML =
        '<div class="empty-box" style="grid-column:1/-1;">Chưa có ảnh hay tệp nào được gửi từ điện thoại trong phiên này. Quét mã QR bên trên và chọn ảnh để gửi ngay.</div>';
      return;
    }

    grid.innerHTML = items
      .map((t) => {
        const ext = (t.label || "").split(".").pop().slice(0, 6) || "FILE";
        const thumb =
          t.is_image && t.status === "completed"
            ? `<img src="/api/preview/${esc(t.id)}" alt="${esc(t.label)}" loading="lazy" />`
            : `<span class="media-file-icon">${esc(ext)}</span>`;
        const statusTxt =
          t.status === "completed"
            ? `${fmtBytes(t.total_bytes)} · ${fmtTime(t.created_at)}`
            : t.status === "active"
            ? `Đang nhận ${t.progress || 0}%`
            : t.status === "skipped"
            ? "Đã có sẵn (bỏ qua)"
            : `Lỗi: ${t.error || ""}`;

        const openBtns =
          t.status === "completed" && t.saved_path
            ? `<div class="media-actions">
                 <button class="btn btn-outline btn-sm" data-open-file="${esc(t.saved_path)}">Mở tệp</button>
                 <button class="btn btn-ghost btn-sm" data-open-dir="${esc(t.saved_dir || "")}">Thư mục</button>
               </div>`
            : "";

        return `
          <div class="media-card">
            <div class="media-thumb" ${t.saved_path ? `data-open-file="${esc(t.saved_path)}"` : ""}>${thumb}</div>
            <div class="media-info">
              <div class="media-name" title="${esc(t.label)}">${esc(t.label)}</div>
              <div class="media-sub">${esc(statusTxt)}</div>
              ${openBtns}
            </div>
          </div>`;
      })
      .join("");
  }

  function renderTransferListHtml(items, emptyText) {
    if (!items || items.length === 0) {
      return `<div class="empty-box">${emptyText}</div>`;
    }
    return items
      .map((t) => {
        const verb = t.direction === "send" ? "Gửi tới" : "Nhận từ";
        const tag = t.scope === "mobile" ? "Di động" : "LAN";
        let stateTxt = `${t.progress || 0}%`;
        let cls = "";
        if (t.status === "waiting") stateTxt = "Đang chờ xác nhận...";
        else if (t.status === "completed") { stateTxt = "Hoàn tất"; cls = "done"; }
        else if (t.status === "skipped") { stateTxt = "Bỏ qua (trùng tên)"; cls = "done"; }
        else if (t.status === "rejected") { stateTxt = `Bị từ chối (${t.error || ""})`; cls = "err"; }
        else if (t.status === "error") { stateTxt = `Lỗi: ${t.error || ""}`; cls = "err"; }
        else if (t.speed_bps > 0) stateTxt = `${t.progress}% · ${fmtBytes(t.speed_bps)}/s`;

        const actionBtns =
          t.status === "completed" && (t.saved_path || t.saved_dir)
            ? `<div class="tx-actions">
                 ${t.saved_path ? `<button class="btn btn-outline btn-sm" data-open-file="${esc(t.saved_path)}">Mở</button>` : ""}
                 ${t.saved_dir ? `<button class="btn btn-ghost btn-sm" data-open-dir="${esc(t.saved_dir)}">Thư mục</button>` : ""}
               </div>`
            : "";

        return `
          <div class="tx-row">
            <div class="tx-head">
              <div>
                <div class="tx-title">${esc(t.label)} <span class="pill-muted">${tag}</span></div>
                <div class="tx-meta">${verb} ${esc(t.peer_name)} · ${fmtBytes(t.transferred_bytes)} / ${fmtBytes(t.total_bytes)}</div>
              </div>
              <div class="btn-row">
                <div class="tx-meta"><strong>${esc(stateTxt)}</strong></div>
                ${actionBtns}
              </div>
            </div>
            <div class="bar-bg"><div class="bar-fg ${cls}" style="width:${Math.min(100, t.progress || 0)}%"></div></div>
          </div>`;
      })
      .join("");
  }

  function renderTransfers() {
    const activeCount = state.transfers.filter((t) => t.status === "active" || t.status === "waiting").length;
    const badge = $("navActiveBadge");
    badge.textContent = String(activeCount);
    badge.classList.toggle("hidden", activeCount === 0);

    const recentItems = state.transfers.slice(0, 8);
    $("lanTransferList").innerHTML = renderTransferListHtml(
      recentItems,
      "Chưa có phiên truyền tải nào. Gửi tệp từ máy tính hoặc quét mã QR trên điện thoại để bắt đầu."
    );
    $("allTransferList").innerHTML = renderTransferListHtml(
      state.transfers,
      "Lịch sử truyền tải trống. Mọi lượt gửi/nhận từ máy tính và điện thoại sẽ xuất hiện tại đây."
    );
    renderMobileReceivedGallery();
  }

  function handleSharedIncoming(items) {
    if (!items || items.length === 0) return;
    state.lanQueue.push(...items);
    renderLanQueue();
    switchView("lan");
    toast(`Đã nhận ${items.length} mục từ menu Chia sẻ Windows — sẵn sàng gửi LAN & tải sang điện thoại!`);
  }



  function renderTunnel() {
    const t = state.tunnel || {};
    const toggle = $("remoteTunnelToggle");
    const statusEl = $("tunnelStatusText");
    const activeBox = $("tunnelActivePanel");
    if (!toggle || !statusEl || !activeBox) return;

    const busyOrOn = ["downloading", "starting", "running"].includes(t.status);
    toggle.checked = busyOrOn;

    if (t.status === "downloading") {
      statusEl.textContent = "⏳ Đang tự động tải công cụ đường hầm HTTPS (chỉ 1 lần đầu)...";
      activeBox.classList.add("hidden");
    } else if (t.status === "starting") {
      statusEl.textContent = "⏳ Đang khởi tạo đường hầm HTTPS bảo mật qua Internet...";
      activeBox.classList.add("hidden");
    } else if (t.status === "running" && t.url) {
      statusEl.textContent = "✓ Đã mở đường hầm HTTPS từ xa — dùng được qua 4G/5G mọi nơi";
      $("remoteTunnelQrBox").innerHTML = t.qr_svg || "";
      $("remoteTunnelUrlInput").value = t.url;
      activeBox.classList.remove("hidden");
    } else if (t.status === "error") {
      statusEl.textContent = `⚠ ${t.error || "Không khởi tạo được đường hầm từ xa"}`;
      activeBox.classList.add("hidden");
    } else {
      statusEl.textContent = "Bật để tạo link HTTPS & QR từ xa không cần chung WiFi";
      activeBox.classList.add("hidden");
    }
  }

  function renderClipboard() {
    const list = $("clipboardHistoryList");
    if (!list) return;
    const items = state.clipboardItems || [];
    if (items.length === 0) {
      list.innerHTML = '<div class="empty-box">Chưa có nội dung Clipboard nào. Copy trên máy tính hoặc gửi từ điện thoại để đồng bộ tức thì.</div>';
      return;
    }
    list.innerHTML = items
      .map(
        (it, idx) => `
        <div class="clip-card">
          <div style="min-width:0;flex:1;">
            <div class="tx-meta" style="margin-bottom:3px;"><strong>${esc(it.source)}</strong> · ${fmtTime(it.timestamp)}</div>
            <div class="clip-text">${esc(it.text)}</div>
          </div>
          <button class="btn btn-outline btn-sm" data-copy-clip="${idx}">Chép</button>
        </div>`
      )
      .join("");
  }


  function renderPcSharedRoots() {
    const box = $("pcSharedRootsChips");
    if (!box) return;
    const roots = state.config.pc_shared_roots || [];
    if (roots.length === 0) {
      box.innerHTML = '<span class="muted">Chưa thêm thư mục tùy chỉnh nào (mặc định luôn có sẵn Thư mục nhận LEHA_AirLink).</span>';
      return;
    }
    box.innerHTML = roots
      .map(
        (r) => `
        <div class="chip">
          <span class="chip-name" title="${esc(r)}">${esc(r)}</span>
          <button class="chip-x" data-rm-shared-root="${esc(r)}">&times;</button>
        </div>`
      )
      .join("");
  }

  /* --- PC -> Phone File Explorer --- */
  function renderPhoneFsDevices() {
    const devs = state.phoneFsDevices || [];
    const badge = $("navPhoneFsBadge");
    if (badge) {
      badge.textContent = String(devs.length);
      badge.classList.toggle("hidden", devs.length === 0);
    }

    const bar = $("phoneFsDeviceBar");
    if (!bar) return;

    if (devs.length === 0) {
      state.activePhoneFsId = null;
      bar.innerHTML = '<span class="muted">Chưa có điện thoại nào mở chia sẻ thư mục.</span>';
      $("phoneFsControls").classList.add("hidden");
      $("phoneFsList").innerHTML = `
        <div class="empty-box">
          <div><strong>Cách xem thư mục &amp; tệp trên điện thoại từ máy tính:</strong></div>
          <div>1. Quét mã QR trong mục <strong>Cầu nối Di động</strong> bằng điện thoại (iPhone / Android).</div>
          <div>2. Trên trình duyệt điện thoại, chuyển sang tab <strong>Chia sẻ ĐT</strong> và bấm <strong>Chọn thư mục điện thoại cho PC duyệt</strong> (ví dụ: DCIM, Download, Documents).</div>
          <div>3. Toàn bộ thư mục con và tệp trên điện thoại sẽ xuất hiện ngay tại đây để bạn xem nhanh hoặc tải về máy tính!</div>
          <div style="margin-top:4px;"><em>Hoặc nếu đã cài app Android LEHA AirLink, bật công tắc chia sẻ bộ nhớ trong app để kết nối tự động qua cổng 53413.</em></div>
        </div>`;
      return;
    }

    if (!state.activePhoneFsId || !devs.some((d) => d.id === state.activePhoneFsId)) {
      state.activePhoneFsId = devs[0].id;
      state.activePhoneFsPath = "";
    }

    bar.innerHTML = devs
      .map((d) => {
        const act = d.id === state.activePhoneFsId ? "active" : "";
        const tag = d.kind === "agent" ? "Android App" : `${d.file_count} tệp`;
        return `
          <button class="device-tab ${act}" data-pfs-dev="${esc(d.id)}">
            <span>📱 ${esc(d.name)}</span>
            <span class="pill-muted">${esc(tag)}</span>
          </button>`;
      })
      .join("");

    loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath, $("phoneFsSearch")?.value.trim() || "");
  }

  async function loadPhoneFsDir(phoneId, subPath = "", query = "") {
    if (!phoneId) return;
    state.activePhoneFsId = phoneId;
    state.activePhoneFsPath = subPath;
    $("phoneFsControls").classList.remove("hidden");

    const listEl = $("phoneFsList");
    try {
      const url = `/api/phone-fs/list?phone_id=${encodeURIComponent(phoneId)}&path=${encodeURIComponent(subPath)}&q=${encodeURIComponent(query)}`;
      const data = await apiGet(url);
      if (!data.ok) {
        listEl.innerHTML = `<div class="empty-box">${esc(data.error || "Không thể đọc thư mục điện thoại.")}</div>`;
        return;
      }

      // Breadcrumbs
      const crumbs = data.breadcrumbs || [{ name: "Điện thoại", path: "" }];
      $("phoneFsCrumbs").innerHTML = crumbs
        .map((c, idx) => `${idx > 0 ? '<span class="muted">/</span>' : ""}<button class="crumb-btn" data-pfs-nav="${esc(c.path)}">${esc(c.name)}</button>`)
        .join("");

      const entries = data.entries || [];
      state.phoneFsEntries = entries;
      if (entries.length === 0) {
        listEl.innerHTML = '<div class="empty-box">Thư mục trống hoặc không có tệp khớp từ khóa.</div>';
        return;
      }

      listEl.innerHTML = entries
        .map((e, idx) => {
          if (e.is_dir) {
            const subTxt = e.item_count ? `${e.item_count} tệp bên trong` : "Thư mục";
            return `
              <div class="fs-row">
                <div class="fs-left" data-pfs-nav="${esc(e.path)}">
                  <div class="fs-badge folder">DIR</div>
                  <div style="min-width:0;">
                    <div class="fs-name">${esc(e.name)}</div>
                    <div class="fs-sub">${esc(subTxt)}</div>
                  </div>
                </div>
                <button class="btn btn-outline btn-sm" data-pfs-nav="${esc(e.path)}">Mở</button>
              </div>`;
          }
          const ext = (e.name.split(".").pop() || "FILE").slice(0, 4).toUpperCase();
          const canPreview = ["image", "video", "audio", "pdf", "text"].includes(e.category);
          return `
            <div class="fs-row">
              <div class="fs-left" ${canPreview ? `data-pfs-preview="${idx}"` : ""}>
                <div class="fs-badge">${esc(ext)}</div>
                <div style="min-width:0;">
                  <div class="fs-name" title="${esc(e.name)}">${esc(e.name)}</div>
                  <div class="fs-sub">${fmtBytes(e.size)}${e.mtime ? ` · ${fmtTime(e.mtime)}` : ""}</div>
                </div>
              </div>
              <div class="btn-row">
                ${canPreview ? `<button class="btn btn-outline btn-sm" data-pfs-preview="${idx}">Xem nhanh</button>` : ""}
                <button class="btn btn-primary btn-sm" data-pfs-dl="${idx}">Tải về PC</button>
              </div>
            </div>`;
        })
        .join("");
    } catch (_) {
      listEl.innerHTML = '<div class="empty-box">Không thể kết nối lấy danh sách tệp từ điện thoại.</div>';
    }
  }

  async function openPhoneFilePreview(entry) {
    if (!state.activePhoneFsId || !entry) return;
    state.previewTarget = { phone_id: state.activePhoneFsId, entry };
    $("filePreviewTitle").textContent = `${entry.name} (${fmtBytes(entry.size)})`;
    const body = $("filePreviewBody");
    body.innerHTML = '<div style="color:#e2e8f0;">Đang lấy dữ liệu xem trước từ điện thoại...</div>';
    $("filePreviewModal").classList.remove("hidden");

    const previewUrl = `/api/phone-fs/preview?phone_id=${encodeURIComponent(state.activePhoneFsId)}&path=${encodeURIComponent(entry.path)}`;
    if (entry.category === "image") {
      body.innerHTML = `<img src="${previewUrl}" alt="${esc(entry.name)}" />`;
    } else if (entry.category === "video") {
      body.innerHTML = `<video src="${previewUrl}" controls autoplay></video>`;
    } else if (entry.category === "audio") {
      body.innerHTML = `<audio src="${previewUrl}" controls autoplay style="width:90%;"></audio>`;
    } else if (entry.category === "pdf") {
      body.innerHTML = `<iframe src="${previewUrl}"></iframe>`;
    } else if (entry.category === "text") {
      try {
        const res = await fetch(previewUrl);
        const text = (await res.text()).slice(0, 120000);
        const pre = document.createElement("pre");
        pre.textContent = text;
        body.innerHTML = "";
        body.appendChild(pre);
      } catch (_) {
        body.innerHTML = '<div style="color:#fda4af;">Không thể tải nội dung tệp văn bản từ điện thoại.</div>';
      }
    }
  }

  async function downloadPhoneEntries(paths) {
    if (!state.activePhoneFsId || !paths || paths.length === 0) return;
    const res = await apiPost("/api/phone-fs/download", {
      phone_id: state.activePhoneFsId,
      paths,
    });
    if (res.ok) {
      toast(`Đang tải ${paths.length} tệp từ điện thoại về máy tính...`);
    } else {
      toast(res.error || "Không thể yêu cầu tải tệp từ điện thoại");
    }
  }


  /* Unified Messaging Renderers */
  function renderChatChannels() {
    const lanItems = [
      { id: "__lan_room__", name: "Phòng chung LAN", sub: "Tất cả máy tính cùng mạng" },
      ...state.peers.map((p) => ({ id: p.device_id, name: p.name, sub: p.ip })),
    ];
    $("chatLanList").innerHTML = lanItems
      .map((c) => {
        const act = c.id === state.activeLanChannel ? "active" : "";
        return `
          <button class="chan-btn ${act}" data-lan-ch="${esc(c.id)}">
            <div class="chan-name">${esc(c.name)}</div>
            <div class="chan-sub">${esc(c.sub)}</div>
          </button>`;
      })
      .join("");

    const remoteItems = [
      { id: "__remote_room__", name: `Phòng: ${state.config.remote_room_code || "leha-vault"}`, sub: "Mã hóa AES-256-GCM" },
      ...(state.chatRemote.peers || []).map((p) => ({ id: p.device_id, name: p.name, sub: "Đang trực tuyến" })),
    ];
    $("chatRemoteList").innerHTML = remoteItems
      .map((c) => {
        const act = c.id === state.activeRemoteChannel ? "active" : "";
        return `
          <button class="chan-btn ${act}" data-rem-ch="${esc(c.id)}">
            <div class="chan-name">${esc(c.name)}</div>
            <div class="chan-sub">${esc(c.sub)}</div>
          </button>`;
      })
      .join("");
  }

  async function renderChatStream() {
    const box = $("chatStream");
    if (state.chatMode === "lan") {
      const ch = state.activeLanChannel;
      const peer = state.peers.find((p) => p.device_id === ch);
      $("chatRoomTitle").textContent = ch === "__lan_room__" ? "Phòng chung LAN" : (peer ? peer.name : "Thiết bị LAN");
      $("chatRoomSub").textContent = ch === "__lan_room__"
        ? "Tin nhắn truyền trực tiếp giữa các thiết bị cùng WiFi"
        : `Kênh trò chuyện 1-1 qua TCP (${peer ? peer.ip : ""})`;
      $("chatModeTag").textContent = "LAN Direct";

      const msgs = state.chatLanChannels[ch] || [];
      if (msgs.length === 0) {
        box.innerHTML = '<div class="empty-box">Chưa có tin nhắn nào trong kênh này.</div>';
        return;
      }
      box.innerHTML = msgs
        .map(
          (m) => `
          <div class="bubble ${m.incoming ? "" : "mine"}">
            <div class="bubble-meta"><strong>${esc(m.sender_name || "Bạn")}</strong><span>${fmtTime(m.timestamp)}</span></div>
            <div class="bubble-body">${esc(m.text)}</div>
          </div>`
        )
        .join("");
      box.scrollTop = box.scrollHeight;
      return;
    }

    const ch = state.activeRemoteChannel;
    const room = state.config.remote_room_code || "leha-vault";
    $("chatRoomTitle").textContent = `Phòng bảo mật: ${room}`;
    $("chatRoomSub").textContent = state.config.remote_relay_url
      ? `Đang kết nối tới relay ${state.config.remote_relay_url}`
      : "Nhập địa chỉ relay server và bật công tắc bên trái để kết nối từ xa";
    $("chatModeTag").textContent = "AES-256-GCM";

    if (!state.config.chat_remote_enabled) {
      box.innerHTML = '<div class="empty-box">Kênh nhắn tin từ xa E2EE đang tắt. Bật công tắc ở cột bên trái để kích hoạt.</div>';
      return;
    }

    const msgs = (state.chatRemote.channels && state.chatRemote.channels[ch]) || [];
    if (msgs.length === 0) {
      box.innerHTML = '<div class="empty-box">Phòng bảo mật đã sẵn sàng. Tin nhắn được mã hóa đầu cuối trên thiết bị của bạn.</div>';
      return;
    }

    const htmlParts = [];
    for (const m of msgs) {
      const text = m.text || (await decryptMsg(m.ciphertext, m.iv, room));
      htmlParts.push(`
        <div class="bubble ${m.incoming ? "" : "mine"}">
          <div class="bubble-meta"><strong>${esc(m.sender_name || "Bạn")}</strong><span>${fmtTime(m.timestamp)}</span></div>
          <div class="bubble-body">${esc(text)}</div>
        </div>`);
    }
    box.innerHTML = htmlParts.join("");
    box.scrollTop = box.scrollHeight;
  }

  /* Drag & drop and HTML5 fallback picker helper */
  async function uploadBrowserDroppedFiles(fileList) {
    const out = [];
    const batch = Math.random().toString(36).slice(2, 10);
    for (const file of Array.from(fileList)) {
      const rel = file.webkitRelativePath ? `&rel_path=${encodeURIComponent(file.webkitRelativePath)}` : "";
      const res = await fetch(`/api/drop-upload?name=${encodeURIComponent(file.name)}&batch=${batch}${rel}`, {
        method: "POST",
        body: file,
      });
      const data = await res.json();
      if (data.ok && data.item) out.push(data.item);
    }
    return out;
  }

  let fallbackResolver = null;
  function openBrowserFallbackPicker(kind) {
    return new Promise((resolve) => {
      const input = kind === "folder" ? $("fallbackFolderInput") : $("fallbackFileInput");
      if (!input) { resolve([]); return; }
      input.value = "";
      fallbackResolver = async () => {
        const files = input.files;
        if (!files || files.length === 0) { resolve([]); return; }
        toast(`Đang nạp ${files.length} tệp...`);
        const items = await uploadBrowserDroppedFiles(files);
        input.value = "";
        resolve(items);
      };
      input.onchange = () => {
        if (fallbackResolver) {
          const fn = fallbackResolver;
          fallbackResolver = null;
          fn();
        }
      };
      input.click();
    });
  }

  async function pickLocalItems(kind, btnEl) {
    const endpoint = kind === "folder" ? "/api/dialog/select-folder" : "/api/dialog/select-files";
    const origText = btnEl ? btnEl.textContent : "";
    if (btnEl) {
      btnEl.disabled = true;
      btnEl.textContent = "Đang mở...";
    }
    try {
      const r = await apiPost(endpoint);
      if (r && r.ok && r.dialog_ok !== false) {
        return r.items || [];
      }
      // Native OS dialog unavailable -> fall back seamlessly to browser picker
      return await openBrowserFallbackPicker(kind);
    } catch (_) {
      return await openBrowserFallbackPicker(kind);
    } finally {
      if (btnEl) {
        btnEl.disabled = false;
        btnEl.textContent = origText;
      }
    }
  }

  function bindDropZone(id, onItems) {
    const el = $(id);
    ["dragenter", "dragover"].forEach((ev) => {
      el.addEventListener(ev, (e) => {
        e.preventDefault();
        el.classList.add("drag-over");
      });
    });
    ["dragleave", "drop"].forEach((ev) => {
      el.addEventListener(ev, (e) => {
        e.preventDefault();
        el.classList.remove("drag-over");
      });
    });
    el.addEventListener("drop", async (e) => {
      const files = e.dataTransfer && e.dataTransfer.files;
      if (!files || files.length === 0) return;
      toast(`Đang nạp ${files.length} tệp...`);
      const items = await uploadBrowserDroppedFiles(files);
      if (items.length > 0) onItems(items);
    });
  }

  /* Global Ctrl+V clipboard support */
  document.addEventListener("paste", async (e) => {
    const tag = (document.activeElement?.tagName || "").toLowerCase();
    if (tag === "input" || tag === "textarea") return;

    const active = document.querySelector(".view.active")?.id;
    if (active !== "view-lan" && active !== "view-mobile") return;

    const clip = await apiPost("/api/clipboard/files");
    let items = clip.ok && clip.items ? clip.items : [];
    if (items.length === 0 && e.clipboardData?.files?.length > 0) {
      items = await uploadBrowserDroppedFiles(e.clipboardData.files);
    }
    if (items.length === 0) return;

    if (active === "view-lan") {
      state.lanQueue.push(...items);
      renderLanQueue();
      toast(`Đã dán ${items.length} mục vào danh sách gửi LAN`);
    } else {
      const res = await apiPost("/api/mobile/stage", { paths: items.map((x) => x.path) });
      if (res.ok) {
        state.mobile.staged_files = res.staged_files;
        renderMobile();
    renderPhoneFsDevices();
    renderTunnel();
    renderClipboard();
        toast(`Đã đưa ${items.length} mục vào kho tải cho điện thoại`);
      }
    }
  });

  /* Delegated click handler for opening received files & folders anywhere in the UI */
  document.addEventListener("click", (e) => {
    const fileTarget = e.target.closest("[data-open-file]");
    if (fileTarget) {
      apiPost("/api/system/open-file", { path: fileTarget.dataset.openFile });
      return;
    }
    const dirTarget = e.target.closest("[data-open-dir]");
    if (dirTarget) {
      apiPost("/api/system/open-folder", { path: dirTarget.dataset.openDir });
    }
  });

  function notifyCompletedTransfer(t) {
    if (t.status !== "completed" || state.notifiedDoneIds.has(t.id)) return;
    state.notifiedDoneIds.add(t.id);
    if (state.config.sound_transfer) playCue("transfer");
    if (t.direction === "receive") {
      toast(`Đã nhận: ${t.label} (${fmtBytes(t.total_bytes)})`);
    }
  }

  /* SSE Real-Time Stream + Resilient Polling Fallback */
  function connectSSE() {
    const es = new EventSource("/api/events");
    es.onmessage = async (ev) => {
      try {
        const { type, data } = JSON.parse(ev.data);
        if (type === "peers_updated") {
          state.peers = data.peers || [];
          renderPeers();
        } else if (type === "config_updated") {
          state.config = data.config || state.config;
          syncConfigUI();
        } else if (type === "mobile_info_updated") {
          state.mobile = data;
          renderMobile();
        } else if (type === "phones_updated") {
          state.mobile.phones = data.phones || [];
          renderMobile();
        } else if (type === "phone_fs_updated") {
          state.phoneFsDevices = data.devices || [];
          renderPhoneFsDevices();
        } else if (type === "tunnel_updated") {
          state.tunnel = data;
          renderTunnel();
        } else if (type === "clipboard_updated") {
          state.clipboardItems = data.items || [];
          renderClipboard();
        } else if (type === "staged_files_updated") {
          state.mobile.staged_files = data.staged_files || [];
          renderMobile();
        } else if (type === "share_enqueued") {
          handleSharedIncoming(data.items || []);
        } else if (type === "transfer_updated") {
          const t = data.transfer;
          const idx = state.transfers.findIndex((x) => x.id === t.id);
          if (idx >= 0) state.transfers[idx] = t;
          else state.transfers.unshift(t);
          renderTransfers();
          notifyCompletedTransfer(t);
        } else if (type === "transfers_cleared") {
          state.transfers = state.transfers.filter(
            (t) => !(["completed", "rejected", "error", "skipped"].includes(t.status) && (!data.scope || t.scope === data.scope))
          );
          renderTransfers();
        } else if (type === "incoming_offer_prompt") {
          state.pendingOfferId = data.request_id;
          $("incomingMeta").textContent = `Từ ${data.sender_name} (${data.sender_ip}) · ${data.file_count} mục · ${fmtBytes(data.total_size)}`;
          $("incomingFiles").innerHTML = (data.preview_names || [])
            .map((n) => `<div class="chip"><span class="chip-name">${esc(n)}</span></div>`)
            .join("");
          $("incomingModal").classList.remove("hidden");
          if (state.config.sound_transfer) playCue("transfer");
        } else if (type === "chat_lan_message") {
          const ch = data.channel_id;
          const arr = state.chatLanChannels[ch] || [];
          if (!arr.some((m) => m.id === data.message.id)) {
            arr.push(data.message);
            state.chatLanChannels[ch] = arr;
          }
          if (state.chatMode === "lan" && ch === state.activeLanChannel) await renderChatStream();
          if (data.message.incoming && state.config.sound_chat) playCue("chat");
        } else if (type === "chat_remote_message") {
          const ch = data.channel_id;
          state.chatRemote.channels = state.chatRemote.channels || {};
          const arr = state.chatRemote.channels[ch] || [];
          if (!arr.some((m) => m.id === data.message.id)) {
            arr.push(data.message);
            state.chatRemote.channels[ch] = arr;
          }
          if (state.chatMode === "remote" && ch === state.activeRemoteChannel) await renderChatStream();
          if (data.message.incoming && state.config.sound_chat) playCue("chat");
        } else if (type === "remote_peers_updated") {
          state.chatRemote.peers = data.peers || [];
          renderChatChannels();
        }
      } catch (_) {
        // Ignore malformed SSE packets
      }
    };
  }

  function startSyncHeartbeat() {
    setInterval(async () => {
      try {
        const snap = await apiGet("/api/state");
        const prevTxSig = state.transfers.map((t) => `${t.id}:${t.status}:${t.progress}`).join("|");
        const nextTxSig = (snap.transfers || []).map((t) => `${t.id}:${t.status}:${t.progress}`).join("|");
        if (prevTxSig !== nextTxSig) {
          state.transfers = snap.transfers || [];
          renderTransfers();
          state.transfers.forEach(notifyCompletedTransfer);
        }
        const prevPhones = (state.mobile.phones || []).map((p) => p.ip).join(",");
        const nextPhones = (snap.mobile?.phones || []).map((p) => p.ip).join(",");
        if (prevPhones !== nextPhones) {
          state.mobile.phones = snap.mobile?.phones || [];
          renderMobile();
        }
        const prevPfs = (state.phoneFsDevices || []).map((d) => `${d.id}:${d.file_count}`).join(",");
        const nextPfs = (snap.phone_fs_devices || []).map((d) => `${d.id}:${d.file_count}`).join(",");
        if (prevPfs !== nextPfs) {
          state.phoneFsDevices = snap.phone_fs_devices || [];
          renderPhoneFsDevices();
        }
        if (snap.shared_items && snap.shared_items.length > 0) {
          handleSharedIncoming(snap.shared_items);
        }
      } catch (_) {
        // Ignore transient loopback errors
      }
    }, 2500);
  }

  function bindUI() {
    document.querySelectorAll(".nav-item").forEach((b) => {
      b.addEventListener("click", () => switchView(b.dataset.view));
    });

    $("copyNodeIpBtn").addEventListener("click", () => {
      const ip = $("sidebarDeviceIp").textContent;
      navigator.clipboard?.writeText(ip);
      toast(`Đã sao chép IP LAN: ${ip}`);
    });

    $("openFolderQuickBtn").addEventListener("click", () => apiPost("/api/system/open-folder", { path: state.config.receive_dir }));
    $("lanOpenRecvBtn").addEventListener("click", () => apiPost("/api/system/open-folder", { path: state.config.receive_dir }));
    $("actOpenRecvBtn").addEventListener("click", () => apiPost("/api/system/open-folder", { path: state.config.receive_dir }));

    $("themeBtn").addEventListener("click", () => {
      saveConfig({ theme: state.config.theme === "dark" ? "light" : "dark" });
    });

    $("troubleshootBtn").addEventListener("click", () => $("troubleshootModal").classList.remove("hidden"));
    $("aboutBtn").addEventListener("click", () => $("aboutModal").classList.remove("hidden"));
    $("quitBtn").addEventListener("click", async () => {
      await apiPost("/api/system/shutdown");
      window.close();
    });

    document.querySelectorAll("[data-close]").forEach((btn) => {
      btn.addEventListener("click", () => $(btn.dataset.close).classList.add("hidden"));
    });

    // LAN View
    $("lanPickFilesBtn").addEventListener("click", async () => {
      const items = await pickLocalItems("files", $("lanPickFilesBtn"));
      if (items.length) { state.lanQueue.push(...items); renderLanQueue(); toast(`Đã chọn ${items.length} mục`); }
    });
    $("lanPickFolderBtn").addEventListener("click", async () => {
      const items = await pickLocalItems("folder", $("lanPickFolderBtn"));
      if (items.length) { state.lanQueue.push(...items); renderLanQueue(); toast(`Đã chọn ${items.length} thư mục`); }
    });
    $("lanDropZone").addEventListener("click", async () => {
      const items = await pickLocalItems("files", $("lanPickFilesBtn"));
      if (items.length) { state.lanQueue.push(...items); renderLanQueue(); toast(`Đã chọn ${items.length} mục`); }
    });
    $("lanQueueChips").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-rm-queue]");
      if (!btn) return;
      state.lanQueue.splice(Number(btn.dataset.rmQueue), 1);
      renderLanQueue();
    });
    $("lanClearQueueBtn").addEventListener("click", () => { state.lanQueue = []; renderLanQueue(); });
    bindDropZone("lanDropZone", (items) => { state.lanQueue.push(...items); renderLanQueue(); });

    $("lanPeerList").addEventListener("click", (e) => {
      const card = e.target.closest("[data-peer-id]");
      if (!card) return;
      state.selectedPeerId = card.dataset.peerId;
      renderPeers();
    });

    $("addManualIpBtn").addEventListener("click", async () => {
      const ip = $("manualIpInput").value.trim();
      if (!ip) return;
      toast(`Đang kết nối tới ${ip}...`);
      const res = await apiPost("/api/peers/add", { ip });
      if (res.ok) {
        $("manualIpInput").value = "";
        toast(`Đã kết nối tới ${res.peer?.name || ip}`);
      } else {
        toast(res.error || "Không thể kết nối tới IP này");
      }
    });

    $("lanSendBtn").addEventListener("click", async () => {
      if (!state.selectedPeerId || state.lanQueue.length === 0) return;
      const res = await apiPost("/api/transfer/send", {
        peer_id: state.selectedPeerId,
        paths: state.lanQueue.map((x) => x.path),
      });
      if (res.ok) {
        state.lanQueue = [];
        renderLanQueue();
        toast("Đã khởi tạo luồng truyền tệp LAN");
      } else {
        toast(res.error || "Không thể bắt đầu truyền tải");
      }
    });

    $("lanClearDoneBtn").addEventListener("click", () => apiPost("/api/transfer/clear", {}));
    $("actClearAllBtn").addEventListener("click", () => apiPost("/api/transfer/clear", {}));

    // Mobile Bridge View
    $("mobileBridgeToggle").addEventListener("change", (e) => saveConfig({ mobile_bridge_enabled: e.target.checked }));
    $("rotateQrBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/mobile/rotate-qr");
      if (res.ok && res.mobile) {
        state.mobile = res.mobile;
        if (res.tunnel) state.tunnel = res.tunnel;
        renderMobile();
        renderTunnel();
        toast("Đã cấp mã QR phiên mới");
      }
    });
    $("copyMobileUrlBtn").addEventListener("click", () => {
      navigator.clipboard?.writeText($("mobileUrlInput").value);
      toast("Đã sao chép địa chỉ Cầu nối Di động");
    });
    $("openMobileRecvBtn").addEventListener("click", () => apiPost("/api/system/open-folder", { path: state.mobile.receive_folder }));
    $("openMobileRecvTopBtn").addEventListener("click", () => {
      const target = state.config.separate_mobile_media ? state.mobile.media_folder : state.mobile.receive_folder;
      apiPost("/api/system/open-folder", { path: target });
    });
    $("clearMobileDoneBtn").addEventListener("click", () => apiPost("/api/transfer/clear", { scope: "mobile" }));
    $("openMobileMediaBtn").addEventListener("click", () => apiPost("/api/system/open-folder", { path: state.mobile.media_folder }));

    $("mobilePickFilesBtn").addEventListener("click", async () => {
      const items = await pickLocalItems("files", $("mobilePickFilesBtn"));
      if (items.length) {
        const s = await apiPost("/api/mobile/stage", { paths: items.map((x) => x.path) });
        if (s.ok) { state.mobile.staged_files = s.staged_files; renderMobile(); toast(`Đã thêm ${items.length} tệp cho điện thoại`); }
      }
    });
    $("mobilePickFolderBtn").addEventListener("click", async () => {
      const items = await pickLocalItems("folder", $("mobilePickFolderBtn"));
      if (items.length) {
        const s = await apiPost("/api/mobile/stage", { paths: items.map((x) => x.path) });
        if (s.ok) { state.mobile.staged_files = s.staged_files; renderMobile(); toast(`Đã thêm thư mục cho điện thoại`); }
      }
    });
    $("mobileDropZone").addEventListener("click", async () => {
      const items = await pickLocalItems("files", $("mobilePickFilesBtn"));
      if (items.length) {
        const s = await apiPost("/api/mobile/stage", { paths: items.map((x) => x.path) });
        if (s.ok) { state.mobile.staged_files = s.staged_files; renderMobile(); toast(`Đã thêm ${items.length} tệp cho điện thoại`); }
      }
    });
    $("mobileStagedChips").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-unstage]");
      if (!btn) return;
      const s = await apiPost("/api/mobile/unstage", { file_id: btn.dataset.unstage });
      if (s.ok) { state.mobile.staged_files = s.staged_files; renderMobile(); }
    });
    bindDropZone("mobileDropZone", async (items) => {
      const s = await apiPost("/api/mobile/stage", { paths: items.map((x) => x.path) });
      if (s.ok) { state.mobile.staged_files = s.staged_files; renderMobile(); toast(`Đã sẵn sàng ${items.length} tệp cho điện thoại`); }
    });

    // Messaging View
    document.querySelectorAll("[data-chat-mode]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        state.chatMode = btn.dataset.chatMode;
        document.querySelectorAll("[data-chat-mode]").forEach((b) => b.classList.toggle("active", b.dataset.chatMode === state.chatMode));
        $("chatRailLan").classList.toggle("hidden", state.chatMode !== "lan");
        $("chatRailRemote").classList.toggle("hidden", state.chatMode !== "remote");
        await renderChatStream();
      });
    });

    $("chatLanToggle").addEventListener("change", (e) => saveConfig({ chat_lan_enabled: e.target.checked }));
    $("chatRemoteToggle").addEventListener("change", async (e) => {
      await saveConfig({ chat_remote_enabled: e.target.checked });
      await renderChatStream();
    });
    $("saveRelayBtn").addEventListener("click", async () => {
      await saveConfig({
        remote_relay_url: $("relayUrlInput").value.trim(),
        remote_room_code: $("relayRoomInput").value.trim() || "leha-vault",
      });
      renderChatChannels();
      await renderChatStream();
      toast("Đã cập nhật kết nối phòng E2EE");
    });

    $("chatLanList").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-lan-ch]");
      if (!btn) return;
      state.activeLanChannel = btn.dataset.lanCh;
      renderChatChannels();
      await renderChatStream();
    });

    $("chatRemoteList").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-rem-ch]");
      if (!btn) return;
      state.activeRemoteChannel = btn.dataset.remCh;
      renderChatChannels();
      await renderChatStream();
    });

    $("chatForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const input = $("chatInput");
      const text = input.value.trim();
      if (!text) return;

      if (state.chatMode === "lan") {
        input.value = "";
        const res = await apiPost("/api/chat/lan/send", { channel_id: state.activeLanChannel, text });
        if (!res.ok) toast(res.error || "Gửi tin LAN thất bại");
      } else {
        if (!state.config.chat_remote_enabled) {
          toast("Hãy bật phòng từ xa E2EE trước khi gửi tin");
          return;
        }
        input.value = "";
        const room = state.config.remote_room_code || "leha-vault";
        const enc = await encryptMsg(text, room);
        const res = await apiPost("/api/chat/remote/send", {
          channel_id: state.activeRemoteChannel,
          ciphertext: enc.ciphertext,
          iv: enc.iv,
          preview: text,
        });
        if (!res.ok) toast(res.error || "Không thể gửi tin qua máy chủ relay");
      }
    });

    // Settings View
    const commitName = () => {
      const v = $("cfgDeviceName").value.trim();
      if (v && v !== state.config.device_name) saveConfig({ device_name: v });
    };
    $("cfgDeviceName").addEventListener("blur", commitName);
    $("cfgDeviceName").addEventListener("keydown", (e) => { if (e.key === "Enter") commitName(); });

    $("cfgStartWindows").addEventListener("change", (e) => saveConfig({ start_with_windows: e.target.checked }));
    $("cfgWinShareMenu").addEventListener("change", async (e) => {
      const res = await apiPost("/api/system/windows-share", { enabled: e.target.checked });
      toast(res.ok ? (e.target.checked ? "Đã thêm LEHA AirLink vào menu chuột phải & Send to Windows" : "Đã gỡ khỏi menu chuột phải Windows") : (res.message || "Lỗi cấu hình menu Windows"));
      await refreshDiagnostics();
    });
    $("cfgKeepBg").addEventListener("change", (e) => saveConfig({ keep_background_service: e.target.checked }));
    $("cfgSound").addEventListener("change", (e) => saveConfig({ sound_transfer: e.target.checked, sound_chat: e.target.checked }));
    $("cfgSeparateMedia").addEventListener("change", (e) => saveConfig({ separate_mobile_media: e.target.checked }));

    $("cfgBrowseRecvBtn").addEventListener("click", async () => {
      const r = await apiPost("/api/dialog/browse-dir", { initial_dir: state.config.receive_dir });
      if (r.ok && r.path) saveConfig({ receive_dir: r.path });
    });
    $("cfgBrowseMediaBtn").addEventListener("click", async () => {
      const r = await apiPost("/api/dialog/browse-dir", { initial_dir: state.config.media_sync_dir });
      if (r.ok && r.path) saveConfig({ media_sync_dir: r.path });
    });

    document.querySelectorAll('input[name="dupPolicy"]').forEach((r) => {
      r.addEventListener("change", () => { if (r.checked) saveConfig({ duplicate_policy: r.value }); });
    });

    const commitPin = () => saveConfig({ pair_pin: $("cfgPairPin").value.trim() });
    $("cfgPairPin").addEventListener("blur", commitPin);
    $("cfgPairPin").addEventListener("keydown", (e) => { if (e.key === "Enter") commitPin(); });
    $("cfgConfirmIncoming").addEventListener("change", (e) => saveConfig({ confirm_incoming: e.target.checked }));
    $("cfgAutoAcceptPin").addEventListener("change", (e) => saveConfig({ auto_accept_pin: e.target.checked }));

    $("openFirewallBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/system/open-firewall");
      toast(res.ok ? "Đã gửi yêu cầu mở tường lửa Windows" : `Không thể cấu hình tường lửa: ${res.message}`);
      setTimeout(refreshDiagnostics, 2000);
    });
    $("refreshDiagBtn").addEventListener("click", async () => {
      await refreshDiagnostics();
      toast("Đã làm mới trạng thái cổng mạng thực tế");
    });

    // Phone File Explorer & PC Browse Permission Bindings
    $("mobilePcBrowseToggle").addEventListener("change", (e) => saveConfig({ pc_browse_enabled: e.target.checked }));
    $("cfgPcBrowseEnabled").addEventListener("change", (e) => saveConfig({ pc_browse_enabled: e.target.checked }));
    document.querySelectorAll('input[name="pcBrowseScope"]').forEach((r) => {
      r.addEventListener("change", () => { if (r.checked) saveConfig({ pc_browse_scope: r.value }); });
    });
    $("cfgAddSharedRootBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/pc-fs/add-shared-root");
      if (res.ok && res.config) {
        state.config = res.config;
        syncConfigUI();
        toast("Đã thêm thư mục chia sẻ cho điện thoại");
      }
    });
    $("pcSharedRootsChips").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-rm-shared-root]");
      if (!btn) return;
      const res = await apiPost("/api/pc-fs/remove-shared-root", { path: btn.dataset.rmSharedRoot });
      if (res.ok && res.config) {
        state.config = res.config;
        syncConfigUI();
      }
    });

    $("phoneFsRefreshBtn").addEventListener("click", async () => {
      const d = await apiGet("/api/phone-fs/devices");
      state.phoneFsDevices = d.devices || [];
      renderPhoneFsDevices();
      toast("Đã làm mới danh sách điện thoại");
    });
    $("phoneFsOpenRecvBtn").addEventListener("click", () => apiPost("/api/system/open-folder", { path: state.config.receive_dir }));
    $("connectPhoneAgentBtn").addEventListener("click", async () => {
      const ip = $("phoneAgentIpInput").value.trim();
      if (!ip) return;
      toast(`Đang kết nối tới bộ nhớ Android tại ${ip}:53413...`);
      const res = await apiPost("/api/phone-fs/probe-agent", { ip });
      if (res.ok) {
        $("phoneAgentIpInput").value = "";
        const d = await apiGet("/api/phone-fs/devices");
        state.phoneFsDevices = d.devices || [];
        state.activePhoneFsId = res.device_id;
        state.activePhoneFsPath = "";
        renderPhoneFsDevices();
        toast(`Đã kết nối tới ${res.name}`);
      } else {
        toast(res.error || "Không kết nối được tới Android Agent");
      }
    });

    $("phoneFsDeviceBar").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-pfs-dev]");
      if (!btn) return;
      state.activePhoneFsId = btn.dataset.pfsDev;
      state.activePhoneFsPath = "";
      $("phoneFsSearch").value = "";
      renderPhoneFsDevices();
    });

    $("phoneFsCrumbs").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-pfs-nav]");
      if (!btn) return;
      $("phoneFsSearch").value = "";
      loadPhoneFsDir(state.activePhoneFsId, btn.dataset.pfsNav);
    });

    let pfsSearchTimer = null;
    $("phoneFsSearch").addEventListener("input", () => {
      clearTimeout(pfsSearchTimer);
      pfsSearchTimer = setTimeout(() => {
        if (state.activePhoneFsId) {
          loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath, $("phoneFsSearch").value.trim());
        }
      }, 250);
    });

    $("phoneFsDownloadFolderBtn").addEventListener("click", () => {
      const filePaths = (state.phoneFsEntries || []).filter((e) => !e.is_dir).map((e) => e.path);
      if (filePaths.length === 0) {
        toast("Thư mục hiện tại không có tệp trực tiếp nào để tải.");
        return;
      }
      downloadPhoneEntries(filePaths);
    });

    $("phoneFsList").addEventListener("click", (e) => {
      const nav = e.target.closest("[data-pfs-nav]");
      if (nav) {
        $("phoneFsSearch").value = "";
        loadPhoneFsDir(state.activePhoneFsId, nav.dataset.pfsNav);
        return;
      }
      const prev = e.target.closest("[data-pfs-preview]");
      if (prev) {
        const entry = state.phoneFsEntries[Number(prev.dataset.pfsPreview)];
        if (entry) openPhoneFilePreview(entry);
        return;
      }
      const dl = e.target.closest("[data-pfs-dl]");
      if (dl) {
        const entry = state.phoneFsEntries[Number(dl.dataset.pfsDl)];
        if (entry) downloadPhoneEntries([entry.path]);
      }
    });

    $("filePreviewCloseBtn").addEventListener("click", () => {
      $("filePreviewBody").innerHTML = "";
      $("filePreviewModal").classList.add("hidden");
    });
    $("filePreviewDlBtn").addEventListener("click", () => {
      if (state.previewTarget) {
        downloadPhoneEntries([state.previewTarget.entry.path]);
      }
    });

    // Remote HTTPS Tunnel & Screenshot Bindings
    $("remoteTunnelToggle").addEventListener("change", async (e) => {
      if (e.target.checked) {
        const res = await apiPost("/api/tunnel/start");
        if (res.tunnel) { state.tunnel = res.tunnel; renderTunnel(); }
      } else {
        const res = await apiPost("/api/tunnel/stop");
        if (res.tunnel) { state.tunnel = res.tunnel; renderTunnel(); }
      }
    });
    $("copyTunnelUrlBtn").addEventListener("click", () => {
      navigator.clipboard?.writeText($("remoteTunnelUrlInput").value);
      toast("Đã sao chép đường dẫn từ xa HTTPS!");
    });

    const triggerScreenshot = async (btnEl) => {
      const orig = btnEl.textContent;
      btnEl.disabled = true;
      btnEl.textContent = "Đang chụp...";
      try {
        const res = await apiPost("/api/system/screenshot");
        if (res.ok) {
          state.mobile.staged_files = res.staged_files || state.mobile.staged_files;
          renderMobile();
          toast(`Đã chụp "${res.name}" và để sẵn cho điện thoại tải về!`);
        } else {
          toast(res.error || "Không thể chụp màn hình");
        }
      } finally {
        btnEl.disabled = false;
        btnEl.textContent = orig;
      }
    };
    $("mobileScreenshotBtn").addEventListener("click", () => triggerScreenshot($("mobileScreenshotBtn")));
    $("toolsScreenshotBtn").addEventListener("click", () => triggerScreenshot($("toolsScreenshotBtn")));

    // Pro Tools: Clipboard Sync & Remote Control
    $("cfgClipAutoSync").addEventListener("change", (e) => saveConfig({ clipboard_auto_sync: e.target.checked }));
    $("cfgRemoteControl").addEventListener("change", (e) => saveConfig({ remote_control_enabled: e.target.checked }));

    $("clipCapturePcBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/clipboard/capture-pc");
      if (res.ok) {
        state.clipboardItems = res.items || [];
        renderClipboard();
        toast("Đã lấy nội dung Clipboard máy tính!");
      } else {
        toast(res.message || "Clipboard PC đang trống");
      }
    });
    $("clipClearBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/clipboard/clear");
      if (res.ok) { state.clipboardItems = []; renderClipboard(); }
    });
    $("clipPushForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const input = $("clipPushInput");
      const text = input.value.trim();
      if (!text) return;
      input.value = "";
      const res = await apiPost("/api/clipboard/push", { text });
      if (res.ok) {
        state.clipboardItems = res.items || [];
        renderClipboard();
        toast("Đã gửi văn bản sang Clipboard điện thoại!");
      }
    });
    $("clipboardHistoryList").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-copy-clip]");
      if (!btn) return;
      const item = state.clipboardItems[Number(btn.dataset.copyClip)];
      if (item) {
        navigator.clipboard?.writeText(item.text);
        apiPost("/api/clipboard/push", { text: item.text });
        toast("Đã sao chép vào Clipboard!");
      }
    });

    // Offer Dialog
    $("acceptOfferBtn").addEventListener("click", async () => {
      if (state.pendingOfferId) {
        await apiPost("/api/transfer/decide", { request_id: state.pendingOfferId, accept: true });
        state.pendingOfferId = null;
      }
      $("incomingModal").classList.add("hidden");
    });
    $("rejectOfferBtn").addEventListener("click", async () => {
      if (state.pendingOfferId) {
        await apiPost("/api/transfer/decide", { request_id: state.pendingOfferId, accept: false });
        state.pendingOfferId = null;
      }
      $("incomingModal").classList.add("hidden");
    });
  }

  async function init() {
    bindUI();
    const boot = await apiGet("/api/bootstrap");
    state.config = boot.config || {};
    state.diagnostics = boot.diagnostics || {};
    state.peers = boot.peers || [];
    state.transfers = boot.transfers || [];
    state.transfers.forEach((t) => { if (t.status === "completed") state.notifiedDoneIds.add(t.id); });
    state.mobile = boot.mobile || state.mobile;
    state.phoneFsDevices = boot.phone_fs_devices || [];
    state.clipboardItems = boot.clipboard || [];
    state.tunnel = boot.tunnel || state.tunnel;
    state.chatLanChannels = boot.chat_lan || { __lan_room__: [] };
    state.chatRemote = boot.chat_remote || state.chatRemote;

    syncConfigUI();
    renderDiagnostics();
    renderPeers();
    renderLanQueue();
    renderMobile();
    renderTransfers();
    renderChatChannels();
    await renderChatStream();
    if (boot.shared_items && boot.shared_items.length > 0) {
      handleSharedIncoming(boot.shared_items);
    }
    connectSSE();
    startSyncHeartbeat();
  }

  init().catch((err) => console.error("Init error:", err));
})();
