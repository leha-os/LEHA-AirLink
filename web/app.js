/* LEHA AirLink v1.5.0 Desktop Controller */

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
    chatMode: "flow",
    flowMessages: [],
    phoneFsClip: null,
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
    mirror: { ready: false, install_status: "idle", install_error: "", devices: [], active_mirrors: [] },
    activeMirrorSerial: "",
    telemetry: {},
    wolHosts: [],
    meshDevices: [],
    offlineQueue: [],
    extendStatus: { monitors: [], monitor_count: 1, has_extended_display: false },
    activeAndroidRemoteId: "",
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
    if (name === "mirror") refreshMirrorState();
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
      $("saveStatePill").textContent = "Đã lưu";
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
  if ($("cfgFlowAutoSave")) $("cfgFlowAutoSave").checked = c.flow_auto_save_downloads !== false;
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
    $("cfgRemoteFullControl").checked = c.remote_full_control !== false;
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
      ? "Đã cấp phép tường lửa Windows"
      : "Chưa phát hiện rule tường lửa Windows";

    const isAdmin = Boolean(d.is_admin);
    const adminLbl = $("adminModeLabel");
    const adminBtn = $("elevateAdminBtn");
    if (adminLbl) adminLbl.textContent = isAdmin ? "Đang chạy quyền Quản trị viên (Admin)" : "Đang chạy quyền người dùng thường";
    if (adminBtn) { adminBtn.disabled = isAdmin; adminBtn.textContent = isAdmin ? "Đã có quyền Admin" : "Chạy quyền Admin"; }
    const shareInstalled = Boolean(d.windows_share_installed);
    $("cfgWinShareMenu").checked = shareInstalled;
    $("winShareStatusSub").textContent = shareInstalled
      ? "Đã tích hợp menu chuột phải Explorer"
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

  function getUnifiedRadarDevices() {
    const byId = new Map();

    // 1. Persisted Mesh nodes (keeps Z Fold 7, Tab S9, other PCs selectable even while Offline!)
    (state.meshDevices || []).forEach((m) => {
      if (m.is_self) return;
      byId.set(m.device_id, {
        id: m.device_id,
        meshId: m.device_id,
        phoneFsId: m.device_type !== "pc" ? m.device_id : null,
        kind: m.device_type === "pc" ? "pc" : "mesh_mobile",
        deviceType: m.device_type || "phone",
        name: m.name || m.ip || m.device_id,
        ip: m.ip || "",
        os: m.os || (m.device_type === "tablet" ? "Android Tablet" : m.device_type === "phone" ? "Android" : "PC"),
        online: Boolean(m.online),
        pin_required: false,
        remote_screen_active: Boolean(m.remote_screen_active),
      });
    });

    // 2. Live LAN PC peers
    (state.peers || []).forEach((p) => {
      byId.set(p.device_id, {
        id: p.device_id,
        meshId: p.device_id,
        kind: "pc",
        deviceType: "pc",
        name: p.name,
        ip: p.ip,
        os: p.os || "PC",
        online: Boolean(p.online),
        pin_required: Boolean(p.pin_required),
        remote_screen_active: false,
      });
    });

    // 3. Live Phone Explorer agents / browser bridges
    (state.phoneFsDevices || []).forEach((d) => {
      const existing = byId.get(d.id);
      byId.set(d.id, {
        id: existing ? existing.id : `phonefs:${d.id}`,
        meshId: d.id,
        phoneFsId: d.id,
        kind: "phone_fs",
        deviceType: existing ? existing.deviceType : (String(d.name || "").toLowerCase().includes("tab") ? "tablet" : "phone"),
        name: d.name || `Di động (${d.ip})`,
        ip: d.ip || "",
        os: d.kind === "agent" ? "Android App" : "Di động (QR)",
        online: true,
        pin_required: false,
        remote_screen_active: existing ? existing.remote_screen_active : false,
      });
    });

    // 4. Connected QR browsers not yet in list
    const existingIps = new Set(Array.from(byId.values()).map((x) => x.ip).filter(Boolean));
    (state.mobile?.phones || []).forEach((p) => {
      if (!existingIps.has(p.ip)) {
        const qid = `phoneqr:${p.ip}`;
        byId.set(qid, {
          id: qid,
          meshId: qid,
          kind: "phone_qr",
          deviceType: "phone",
          name: `${p.device_type || "Di động"} (${p.ip})`,
          ip: p.ip,
          os: "Di động (QR)",
          online: true,
          pin_required: false,
          remote_screen_active: false,
        });
      }
    });

    return Array.from(byId.values()).sort((a, b) => Number(b.online) - Number(a.online));
  }

  function renderPeers() {
    const unified = getUnifiedRadarDevices();
    const onlineCount = unified.filter((d) => d.online).length;
    const badge = $("navPeerBadge");
    badge.textContent = String(onlineCount);
    badge.classList.toggle("hidden", onlineCount === 0);

    const list = $("lanPeerList");
    if (unified.length === 0) {
      list.innerHTML = `
        <div class="empty-box">
          <div class="spinner"></div>
          <div><strong>Đang quét máy tính &amp; điện thoại cùng WiFi...</strong></div>
          <div>Đảm bảo các thiết bị cùng mạng nội bộ hoặc kết nối qua IP.</div>
        </div>`;
    } else {
      list.innerHTML = unified
        .map((d) => {
          const sel = d.id === state.selectedPeerId ? "selected" : "";
          const pin = d.pin_required ? '<span class="pill-muted">PIN</span>' : "";
          const kindLabel = d.deviceType === "pc" ? "PC" : d.deviceType === "tablet" ? "Tab" : "ĐT";
          const kindTag = d.deviceType === "pc" ? '<span class="pill-muted">PC</span>' : `<span class="pill-teal">${kindLabel}</span>`;
          const st = d.online ? '<span class="pill-ok">Online</span>' : '<span class="pill-muted">Offline</span>';
          return `
            <div class="peer-card ${sel}" data-peer-id="${esc(d.id)}">
              <div>
                <div class="peer-name">${esc(d.name)}</div>
                <div class="peer-ip">${esc(d.ip)} · ${esc(d.os)}</div>
              </div>
              <div class="btn-row">${kindTag}${pin}${st}</div>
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
    const target = getUnifiedRadarDevices().find((d) => d.id === state.selectedPeerId);
    if (!target) {
      btn.disabled = true;
      btn.textContent = "Chọn thiết bị đích bên phải";
      return;
    }
    if (state.lanQueue.length === 0) {
      btn.disabled = true;
      btn.textContent = `Gửi tới ${target.name}`;
      return;
    }
    btn.disabled = false;
    btn.textContent = target.online
      ? `Gửi ${state.lanQueue.length} mục tới ${target.name}`
      : `Gửi Offline ${state.lanQueue.length} mục tới ${target.name}`;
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
        '<div class="empty-box" style="grid-column:1/-1;">Chưa có tệp nhận từ điện thoại.</div>';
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
                <div class="tx-meta">${verb} ${esc(t.peer_name)} · ${fmtBytes(t.transferred_bytes)}/${fmtBytes(t.total_bytes)}</div>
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
    toast(`Đã thêm ${items.length} mục từ menu chia sẻ.`);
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
      statusEl.textContent = "Đang tải thành phần kết nối HTTPS...";
      activeBox.classList.add("hidden");
    } else if (t.status === "starting") {
      statusEl.textContent = "Đang khởi tạo liên kết HTTPS...";
      activeBox.classList.add("hidden");
    } else if (t.status === "running" && t.url) {
      statusEl.textContent = "Liên kết HTTPS đang hoạt động";
      $("remoteTunnelQrBox").innerHTML = t.qr_svg || "";
      $("remoteTunnelUrlInput").value = t.url;
      activeBox.classList.remove("hidden");
    } else if (t.status === "error") {
      statusEl.textContent = `${t.error || "Không thể tạo liên kết HTTPS"}`;
      activeBox.classList.add("hidden");
    } else {
      statusEl.textContent = "Tạo liên kết HTTPS và mã QR truy cập ngoài mạng LAN";
      activeBox.classList.add("hidden");
    }
  }



  function renderOfflineQueue() {
    const panel = $("offlineQueuePanel");
    const list = $("offlineQueueList");
    const badge = $("offlineQueueCount");
    if (!panel || !list) return;
    const items = state.offlineQueue || [];
    panel.classList.toggle("hidden", items.length === 0);
    if (badge) badge.textContent = `${items.length} tệp chờ`;
    if (items.length === 0) return;

    list.innerHTML = items
      .map(
        (it) => `
        <div class="tx-row">
          <div class="tx-head">
            <div>
              <div class="tx-title">${esc(it.filename)} <span class="pill-teal">Chờ giao Offline</span></div>
              <div class="tx-meta">Từ ${esc(it.sender_name)} → ${esc(it.target_name)} · ${fmtBytes(it.size)}</div>
            </div>
            <button class="btn btn-outline btn-sm" data-cancel-offline="${esc(it.id)}">Hủy</button>
          </div>
        </div>`
      )
      .join("");
  }

  function renderExtendStatus() {
    const st = state.extendStatus || {};
    const badge = $("extendMonitorBadge");
    const info = $("extendMonitorsInfo");
    if (badge) {
      badge.textContent = `${st.monitor_count || 1} màn hình`;
      badge.className = st.has_extended_display ? "pill-ok" : "pill-muted";
    }
    if (info) {
      const names = (st.monitors || []).filter((m) => m.id >= 0).map((m) => `${m.name} (${m.width}x${m.height})`).join(" · ");
      info.textContent = st.has_extended_display
        ? `Phát hiện: ${names}. Mở chế độ Màn hình phụ trên Tab S9 và chọn Màn hình 2.`
        : `Hiện có: ${names || "Màn hình chính"}. Cài màn hình ảo thứ 2 để kéo cửa sổ PC độc lập sang Samsung Tab S9.`;
    }
  }

  function renderMeshRemoteAndroid() {
    const box = $("meshRemoteAndroidList");
    if (!box) return;
    const active = (state.meshDevices || []).filter((d) => !d.is_self && d.device_type !== "pc" && d.online && d.remote_screen_active);
    if (active.length === 0) {
      box.innerHTML = '<span class="muted">Chưa có điện thoại/máy tính bảng nào bật chia sẻ màn hình qua WiFi trong ứng dụng LEHA AirLink.</span>';
      return;
    }
    box.innerHTML = active
      .map(
        (d) => `
        <button class="device-tab active" data-open-android-remote="${esc(d.device_id)}" data-ar-name="${esc(d.name)}">
          <span>${esc(d.name)}</span>
          <span class="pill-ok">Xem &amp; Điều khiển</span>
        </button>`
      )
      .join("");
  }


  function renderWolHosts() {
    const macPill = $("hostMacPill");
    if (macPill) {
      macPill.textContent = state.telemetry?.mac ? `MAC: ${state.telemetry.mac}` : "MAC: --";
    }
    const list = $("wolHostsList");
    if (!list) return;
    const hosts = state.wolHosts || [];
    if (hosts.length === 0) {
      list.innerHTML = '<div class="empty-box">Chưa có thiết bị Wake-on-LAN nào. Các máy tính LAN phát hiện được sẽ tự lưu địa chỉ MAC tại đây.</div>';
      return;
    }
    list.innerHTML = hosts
      .map(
        (h) => `
        <div class="clip-card" style="align-items:center;">
          <div style="min-width:0;flex:1;">
            <div class="row-title">${esc(h.name || h.mac)}</div>
            <div class="row-sub">${esc(h.mac)}${h.ip ? ` · ${esc(h.ip)}` : ""}</div>
          </div>
          <div class="btn-row">
            <button class="btn btn-primary btn-sm" data-wol-wake="${esc(h.mac)}">Bật máy</button>
            <button class="btn btn-outline btn-sm" data-wol-del="${esc(h.mac)}">Xóa</button>
          </div>
        </div>`
      )
      .join("");
  }


  function renderClipboard() {
    const list = $("clipboardHistoryList");
    if (!list) return;
    const items = state.clipboardItems || [];
    if (items.length === 0) {
      list.innerHTML = '<div class="empty-box">Lịch sử Clipboard trống.</div>';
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



  async function refreshMirrorState() {
    try {
      state.mirror = await apiGet("/api/mirror/state");
      renderMirror();
    renderWolHosts();
    renderOfflineQueue();
    renderExtendStatus();
    renderMeshRemoteAndroid();
    } catch (_) {
      // Ignore transient loopback errors
    }
  }

  function renderMirror() {
    const m = state.mirror || {};
    const badge = $("mirrorEngineBadge");
    const banner = $("mirrorInstallBanner");
    const sub = $("mirrorInstallSub");
    const instBtn = $("mirrorInstallBtn");
    const list = $("mirrorDevicesList");
    if (!badge || !list) return;

    if (m.ready) {
      badge.textContent = "Sẵn sàng (scrcpy+ADB)";
      badge.className = "pill-ok";
      banner.classList.add("hidden");
    } else if (m.install_status === "downloading") {
      badge.textContent = "Đang tải công cụ...";
      badge.className = "pill-teal";
      banner.classList.remove("hidden");
      sub.textContent = "Đang tải thành phần scrcpy và ADB...";
      instBtn.disabled = true;
      instBtn.textContent = "Đang tải...";
    } else {
      badge.textContent = "Chưa cài công cụ";
      badge.className = "pill-muted";
      banner.classList.remove("hidden");
      sub.textContent = m.install_error
        ? `${m.install_error}`
        : "Tải bộ công cụ phản chiếu scrcpy và ADB.";
      instBtn.disabled = false;
      instBtn.textContent = "Cài đặt (1 chạm)";
    }

    const devs = m.devices || [];
    if (devs.length === 0) {
      state.activeMirrorSerial = "";
      list.innerHTML = `
        <div class="empty-box">
          <div><strong>Chưa phát hiện điện thoại Android nào qua ADB</strong></div>
          <div>Kết nối qua cáp USB (bật Gỡ lỗi USB) hoặc ghép đôi không dây bên phải.</div>
          <div>Hỗ trợ Android 11 trở lên không cần dây cáp.</div>
        </div>`;
      return;
    }

    if (!state.activeMirrorSerial || !devs.some((d) => d.serial === state.activeMirrorSerial)) {
      state.activeMirrorSerial = devs[0].serial;
    }

    list.innerHTML = devs
      .map((d) => {
        const sel = d.serial === state.activeMirrorSerial ? "selected" : "";
        const authTag = d.authorized
          ? '<span class="pill-ok">Đã cấp quyền</span>'
          : '<span class="pill-muted">Chờ bấm Cho phép trên ĐT</span>';
        const wifiBtn =
          d.connection === "USB" && d.authorized
            ? `<button class="btn btn-outline btn-sm" data-mirror-wifi="${esc(d.serial)}">Chuyển sang WiFi</button>`
            : "";
        return `
          <div class="peer-card ${sel}" data-mirror-sel="${esc(d.serial)}">
            <div>
              <div class="peer-name">${esc(d.model)} <span class="pill-teal">${esc(d.connection)}</span></div>
              <div class="peer-ip">${esc(d.serial)}</div>
            </div>
            <div class="btn-row">
              ${authTag}
              ${wifiBtn}
              <button class="btn btn-primary btn-sm" data-mirror-start="${esc(d.serial)}" ${d.authorized ? "" : "disabled"}>Điều khiển ngay</button>
            </div>
          </div>`;
      })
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
          <div><strong>Chưa có điện thoại kết nối bộ nhớ</strong></div>
          <div>Mở chia sẻ bộ nhớ trên ứng dụng LEHA AirLink Android hoặc tab Chia sẻ ĐT sau khi quét mã QR.</div>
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
            <span>${esc(d.name)}</span>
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

      renderPhoneFsClipBar();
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
                <div class="fs-actions-wrap">
                  <button class="btn btn-outline btn-sm" data-pfs-nav="${esc(e.path)}">Mở</button>
                  <button class="btn btn-outline btn-sm" data-pfs-rename="${idx}">Đổi tên</button>
                  <button class="btn btn-outline btn-sm" data-pfs-cut="${idx}">Cắt</button>
                  <button class="btn btn-outline btn-sm" data-pfs-copy="${idx}">Chép</button>
                  <button class="btn btn-danger-outline btn-sm" data-pfs-del="${idx}">Xóa</button>
                </div>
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
              <div class="fs-actions-wrap">
                ${canPreview ? `<button class="btn btn-outline btn-sm" data-pfs-preview="${idx}">Xem</button>` : ""}
                <button class="btn btn-primary btn-sm" data-pfs-dl="${idx}">Tải</button>
                <button class="btn btn-outline btn-sm" data-pfs-rename="${idx}">Đổi tên</button>
                <button class="btn btn-outline btn-sm" data-pfs-cut="${idx}">Cắt</button>
                <button class="btn btn-outline btn-sm" data-pfs-copy="${idx}">Chép</button>
                <button class="btn btn-danger-outline btn-sm" data-pfs-del="${idx}">Xóa</button>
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



  function renderPhoneFsClipBar() {
    const bar = $("phoneFsClipBar");
    const lbl = $("phoneFsClipLabel");
    if (!bar || !lbl) return;
    if (!state.phoneFsClip || state.phoneFsClip.phoneId !== state.activePhoneFsId) {
      bar.classList.add("hidden");
      return;
    }
    const modeLabel = state.phoneFsClip.mode === "move" ? "Di chuyển (Cắt)" : "Sao chép";
    lbl.textContent = `${modeLabel}: ${state.phoneFsClip.name}`;
    bar.classList.remove("hidden");
  }

  function renderFlowParticipants() {
    const box = $("flowParticipantsList");
    if (!box) return;
    const devs = state.meshDevices || [];
    if (devs.length === 0) {
      box.innerHTML = `<div class="chan-btn active"><div class="chan-name">${esc(state.config.device_name || "PC")}</div><div class="chan-sub">Đang hoạt động</div></div>`;
      return;
    }
    box.innerHTML = devs
      .map((d) => {
        const typeTag = d.device_type === "pc" ? "PC" : d.device_type === "tablet" ? "Tab" : "ĐT";
        const st = d.online ? "Online" : "Offline (tự đồng bộ khi mở)";
        return `
          <div class="chan-btn ${d.online ? "active" : ""}">
            <div class="chan-name">${esc(d.name)} <span class="pill-muted">${typeTag}</span></div>
            <div class="chan-sub">${esc(st)}</div>
          </div>`;
      })
      .join("");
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
    const attachBtn = $("flowAttachBtn");
    if (attachBtn) attachBtn.classList.toggle("hidden", state.chatMode !== "flow");

    if (state.chatMode === "flow") {
      $("chatRoomTitle").textContent = "Flow chung (Tất cả thiết bị)";
      $("chatRoomSub").textContent = "Đồng bộ tin nhắn, liên kết, ảnh và tệp trực tiếp giữa PC, điện thoại và máy tính bảng";
      $("chatModeTag").textContent = "Flow Sync";
      renderFlowParticipants();

      const msgs = state.flowMessages || [];
      if (msgs.length === 0) {
        box.innerHTML = '<div class="empty-box">Chưa có nội dung Flow. Nhắn tin hoặc chọn "+ Ảnh/Tệp" để chia sẻ chung cho cả 3 thiết bị.</div>';
        return;
      }

      const myId = state.config.device_id || "";
      box.innerHTML = msgs
        .map((m) => {
          const mine = m.sender_id === myId;
          const fileUrl = `/api/flow/file/${esc(m.id)}?inline=0`;
          const inlineUrl = `/api/flow/file/${esc(m.id)}?inline=1`;
          let mediaHtml = "";
          if (m.has_file) {
            if (m.kind === "image") {
              mediaHtml = `<a href="${inlineUrl}" target="_blank"><img class="flow-thumb" src="${inlineUrl}" alt="${esc(m.file_name)}" loading="lazy" /></a>`;
            }
            mediaHtml += `
              <div class="flow-file-card">
                <div style="min-width:0;">
                  <div class="fs-name" style="font-size:12.5px;">${esc(m.file_name)}</div>
                  <div class="fs-sub">${fmtBytes(m.file_size)}</div>
                </div>
                <a class="btn btn-primary btn-sm" href="${fileUrl}" download="${esc(m.file_name)}">Tải về</a>
              </div>`;
          }
          const textHtml = m.text
            ? (m.is_url
                ? `<div class="bubble-body"><a href="${esc(m.text)}" target="_blank" style="color:inherit;text-decoration:underline;">${esc(m.text)}</a></div>`
                : `<div class="bubble-body">${esc(m.text)}</div>`)
            : "";

          return `
            <div class="bubble ${mine ? "mine" : ""}">
              <div class="bubble-meta">
                <strong>${esc(m.sender_name || "Thiết bị")}</strong>
                <span>${fmtTime(m.timestamp)}</span>
              </div>
              ${textHtml}
              ${mediaHtml}
              <div class="flow-msg-actions">
                ${m.text ? `<button class="flow-act-btn" data-flow-copy="${esc(m.id)}">Sao chép</button>` : ""}
                <button class="flow-act-btn" data-flow-del="${esc(m.id)}">Xóa</button>
              </div>
            </div>`;
        })
        .join("");
      box.scrollTop = box.scrollHeight;
      return;
    }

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

  let activeDialogBusy = false;
  async function pickLocalItems(kind, btnEl) {
    if (activeDialogBusy) return [];
    activeDialogBusy = true;
    const endpoint = kind === "folder" ? "/api/dialog/select-folder" : "/api/dialog/select-files";
    const origText = btnEl ? btnEl.textContent : "";
    if (btnEl) {
      btnEl.disabled = true;
      btnEl.textContent = "Đang mở...";
    }
    try {
      const r = await apiPost(endpoint);
      if (r && r.ok && r.dialog_ok === true) {
        return r.items || [];
      }
      // Native OS dialog unavailable -> fall back seamlessly to browser picker
      return await openBrowserFallbackPicker(kind);
    } catch (_) {
      return await openBrowserFallbackPicker(kind);
    } finally {
      activeDialogBusy = false;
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
    renderMirror();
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
          state.wolHosts = state.config.known_wol_hosts || state.wolHosts;
          syncConfigUI();
          renderWolHosts();
        } else if (type === "mobile_info_updated") {
          state.mobile = data;
          renderMobile();
        } else if (type === "phones_updated") {
          state.mobile.phones = data.phones || [];
          renderMobile();
          renderPeers();
        } else if (type === "phone_fs_updated") {
          state.phoneFsDevices = data.devices || [];
          renderPhoneFsDevices();
          renderPeers();
        } else if (type === "mirror_updated") {
          state.mirror = data;
          renderMirror();
        } else if (type === "mesh_updated") {
          state.meshDevices = data.devices || [];
          renderPeers();
          renderMeshRemoteAndroid();
          renderFlowParticipants();
        } else if (type === "flow_updated") {
          state.flowMessages = data.messages || state.flowMessages;
          if (state.chatMode === "flow") await renderChatStream();
          if (data.latest && data.latest.sender_id !== state.config.device_id && state.config.sound_chat) playCue("chat");
        } else if (type === "offline_queue_updated") {
          state.offlineQueue = data.items || [];
          renderOfflineQueue();
        } else if (type === "offline_delivered") {
          toast(`Đã giao tự động "${data.filename}" tới ${data.target_name}!`);
          if (state.config.sound_transfer) playCue("transfer");
        } else if (type === "offline_received") {
          toast(`Đã tự động nhận tệp Offline từ ${data.sender_name}: ${data.label}`);
          if (state.config.sound_transfer) playCue("transfer");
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

    $("lanScanSubnetBtn").addEventListener("click", async () => {
      const btn = $("lanScanSubnetBtn");
      const orig = btn.textContent;
      btn.disabled = true;
      btn.textContent = "Đang quét...";
      try {
        const res = await apiPost("/api/network/scan");
        if (res.ok) {
          state.peers = res.peers || state.peers;
          state.phoneFsDevices = res.phone_fs_devices || state.phoneFsDevices;
          renderPeers();
          renderPhoneFsDevices();
          toast(`Quét xong mạng WiFi: thấy ${getUnifiedRadarDevices().length} thiết bị.`);
        }
      } finally {
        btn.disabled = false;
        btn.textContent = orig;
      }
    });

    $("lanSendBtn").addEventListener("click", async () => {
      if (!state.selectedPeerId || state.lanQueue.length === 0) return;
      const target = getUnifiedRadarDevices().find((d) => d.id === state.selectedPeerId);
      if (!target) return;
      const paths = state.lanQueue.map((x) => x.path);

      if (!target.online) {
        const res = await apiPost("/api/offline/enqueue", {
          target_device_id: target.meshId || target.id,
          target_name: target.name,
          paths,
        });
        if (res.ok) {
          state.lanQueue = [];
          renderLanQueue();
          toast(`Đã xếp hàng Offline ${res.queued} tệp cho ${target.name} — tự động giao khi máy bật.`);
        } else {
          toast(res.error || "Không thể xếp hàng gửi offline");
        }
        return;
      }

      if (target.kind === "mesh_mobile") {
        // Online Android app node registered via mesh -> enqueue into offline inbox so Android auto-downloads to Gallery immediately!
        const res = await apiPost("/api/offline/enqueue", {
          target_device_id: target.meshId,
          target_name: target.name,
          paths,
        });
        if (res.ok) {
          state.lanQueue = [];
          renderLanQueue();
          toast(`Đã gửi ${res.queued} tệp tới ${target.name} (tự động tải vào Bộ sưu tập).`);
        } else {
          toast(res.error || "Không thể gửi tới thiết bị");
        }
        return;
      }

      if (target.kind === "phone_fs") {
        const res = await apiPost("/api/phone-fs/upload", {
          phone_id: target.phoneFsId,
          target_dir: "",
          paths,
        });
        if (res.ok) {
          state.lanQueue = [];
          renderLanQueue();
          toast(`Đã gửi ${res.queued} tệp trực tiếp sang ${target.name}!`);
        } else {
          toast(res.error || "Không thể gửi sang điện thoại");
        }
        return;
      }

      if (target.kind === "phone_qr") {
        const s = await apiPost("/api/mobile/stage", { paths });
        if (s.ok) {
          state.mobile.staged_files = s.staged_files;
          state.lanQueue = [];
          renderLanQueue();
          renderMobile();
          toast(`Đã chuyển ${paths.length} mục sang điện thoại.`);
        }
        return;
      }

      const res = await apiPost("/api/transfer/send", {
        peer_id: state.selectedPeerId,
        paths,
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
        $("chatRailFlow").classList.toggle("hidden", state.chatMode !== "flow");
        $("chatRailLan").classList.toggle("hidden", state.chatMode !== "lan");
        $("chatRailRemote").classList.toggle("hidden", state.chatMode !== "remote");
        await renderChatStream();
      });
    });

    $("flowAttachBtn").addEventListener("click", async () => {
      const items = await pickLocalItems("files", $("flowAttachBtn"));
      if (!items.length) return;
      const cap = $("chatInput").value.trim();
      $("chatInput").value = "";
      const res = await apiPost("/api/flow/files", { paths: items.map((x) => x.path), caption: cap });
      if (res.ok) {
        state.flowMessages = res.messages || state.flowMessages;
        await renderChatStream();
        toast(`Đã chia sẻ ${res.count} tệp lên Flow chung`);
      }
    });

    $("flowClearBtn").addEventListener("click", async () => {
      if (!window.confirm("Xóa toàn bộ lịch sử Flow 3 thiết bị?")) return;
      const res = await apiPost("/api/flow/clear");
      if (res.ok) {
        state.flowMessages = [];
        await renderChatStream();
      }
    });

    $("chatStream").addEventListener("click", async (e) => {
      const copyBtn = e.target.closest("[data-flow-copy]");
      if (copyBtn) {
        const msg = (state.flowMessages || []).find((m) => m.id === copyBtn.dataset.flowCopy);
        if (msg && msg.text) {
          navigator.clipboard?.writeText(msg.text);
          toast("Đã sao chép nội dung");
        }
        return;
      }
      const delBtn = e.target.closest("[data-flow-del]");
      if (delBtn) {
        const res = await apiPost("/api/flow/delete", { id: delBtn.dataset.flowDel });
        if (res.ok) {
          state.flowMessages = res.messages || [];
          await renderChatStream();
        }
      }
    });

    bindDropZone("chatStream", async (items) => {
      if (state.chatMode !== "flow") return;
      const res = await apiPost("/api/flow/files", { paths: items.map((x) => x.path) });
      if (res.ok) {
        state.flowMessages = res.messages || state.flowMessages;
        await renderChatStream();
        toast(`Đã gửi ${res.count} tệp lên Flow chung`);
      }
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

      if (state.chatMode === "flow") {
        input.value = "";
        const res = await apiPost("/api/flow/text", { text });
        if (res.ok) {
          state.flowMessages = res.messages || state.flowMessages;
          await renderChatStream();
        } else {
          toast(res.error || "Không thể gửi tin nhắn Flow");
        }
      } else if (state.chatMode === "lan") {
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

    $("cfgStartWindows").addEventListener("change", (e) => saveConfig({ start_with_windows: e.target.checked, start_minimized: e.target.checked }));
    $("cfgWinShareMenu").addEventListener("change", async (e) => {
      const res = await apiPost("/api/system/windows-share", { enabled: e.target.checked });
      toast(res.ok ? (e.target.checked ? "Đã thêm LEHA AirLink vào menu chuột phải & Send to Windows" : "Đã gỡ khỏi menu chuột phải Windows") : (res.message || "Lỗi cấu hình menu Windows"));
      await refreshDiagnostics();
    });
    $("cfgKeepBg").addEventListener("change", (e) => saveConfig({ keep_background_service: e.target.checked }));
    $("cfgSound").addEventListener("change", (e) => saveConfig({ sound_transfer: e.target.checked, sound_chat: e.target.checked }));
    $("cfgSeparateMedia").addEventListener("change", (e) => saveConfig({ separate_mobile_media: e.target.checked }));
  if ($("cfgFlowAutoSave")) $("cfgFlowAutoSave").addEventListener("change", (e) => saveConfig({ flow_auto_save_downloads: e.target.checked }));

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

    $("phoneFsScanBtn").addEventListener("click", async () => {
      const btn = $("phoneFsScanBtn");
      const orig = btn.textContent;
      btn.disabled = true;
      btn.textContent = "Đang quét...";
      try {
        const res = await apiPost("/api/network/scan");
        if (res.ok) {
          state.peers = res.peers || state.peers;
          state.phoneFsDevices = res.phone_fs_devices || [];
          renderPhoneFsDevices();
          renderPeers();
          toast(`Quét xong: phát hiện ${state.phoneFsDevices.length} điện thoại đang mở bộ nhớ.`);
        }
      } finally {
        btn.disabled = false;
        btn.textContent = orig;
      }
    });

    $("phoneFsRefreshBtn").addEventListener("click", async () => {
      const d = await apiGet("/api/phone-fs/devices");
      state.phoneFsDevices = d.devices || [];
      renderPhoneFsDevices();
      toast("Đã làm mới danh sách điện thoại");
    });

    async function pushItemsIntoCurrentPhoneFolder(items) {
      if (!state.activePhoneFsId) {
        toast("Hãy chọn một điện thoại đang kết nối trước khi gửi tệp vào.");
        return;
      }
      if (!items || items.length === 0) return;
      const res = await apiPost("/api/phone-fs/upload", {
        phone_id: state.activePhoneFsId,
        target_dir: state.activePhoneFsPath || "",
        paths: items.map((x) => x.path),
      });
      if (res.ok) {
        toast(`Đang chép ${res.queued} tệp trực tiếp vào thư mục trên điện thoại!`);
        setTimeout(() => {
          if (state.activePhoneFsId) loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath);
        }, 1200);
      } else {
        toast(res.error || "Không thể gửi tệp vào thư mục điện thoại");
      }
    }

    $("phoneFsUploadBtn").addEventListener("click", async () => {
      const items = await pickLocalItems("files", $("phoneFsUploadBtn"));
      if (items.length) await pushItemsIntoCurrentPhoneFolder(items);
    });

    $("phoneFsMkdirBtn").addEventListener("click", async () => {
      if (!state.activePhoneFsId) return;
      const name = window.prompt("Nhập tên thư mục mới muốn tạo trên điện thoại:");
      if (!name || !name.trim()) return;
      const res = await apiPost("/api/phone-fs/mkdir", {
        phone_id: state.activePhoneFsId,
        parent_dir: state.activePhoneFsPath || "",
        name: name.trim(),
      });
      if (res.ok) {
        toast(`Đã tạo thư mục "${res.name}" trên điện thoại!`);
        loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath);
      } else {
        toast(res.error || "Không tạo được thư mục mới");
      }
    });

    bindDropZone("phoneFsDropWrap", async (items) => {
      await pushItemsIntoCurrentPhoneFolder(items);
    });

    // Mirror & Direct Phone Screen Control Bindings
    $("mirrorRefreshBtn").addEventListener("click", async () => {
      await refreshMirrorState();
      toast(`Đang kết nối ${(state.mirror.devices || []).length} thiết bị Android.`);
    });
    $("mirrorStopAllBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/mirror/stop");
      if (res.mirror) { state.mirror = res.mirror; renderMirror(); }
      toast("Đã đóng các cửa sổ phản chiếu điện thoại.");
    });
    $("mirrorInstallBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/mirror/install");
      if (res.mirror) { state.mirror = res.mirror; renderMirror(); }
      toast(res.message || "Đang cài đặt công cụ điều khiển...");
    });

    $("mirrorDevicesList").addEventListener("click", async (e) => {
      const startBtn = e.target.closest("[data-mirror-start]");
      if (startBtn) {
        const serial = startBtn.dataset.mirrorStart;
        state.activeMirrorSerial = serial;
        const res = await apiPost("/api/mirror/start", {
          serial,
          turn_screen_off: $("mirrorScreenOff").checked,
          stay_awake: $("mirrorStayAwake").checked,
          max_size: Number($("mirrorMaxSize").value || 1280),
        });
        toast(res.message || (res.ok ? "Đang mở màn hình ĐT..." : "Không thể mở"));
        return;
      }
      const wifiBtn = e.target.closest("[data-mirror-wifi]");
      if (wifiBtn) {
        const serial = wifiBtn.dataset.mirrorWifi;
        toast("Đang chuyển điện thoại sang chế độ WiFi không dây (cổng 5555)...");
        const res = await apiPost("/api/mirror/wifi-switch", { serial });
        if (res.mirror) { state.mirror = res.mirror; renderMirror(); }
        toast(res.message || (res.ok ? "Đã chuyển sang WiFi!" : "Chuyển WiFi thất bại"));
        return;
      }
      const card = e.target.closest("[data-mirror-sel]");
      if (card) {
        state.activeMirrorSerial = card.dataset.mirrorSel;
        renderMirror();
      }
    });

    $("mirrorPairBtn").addEventListener("click", async () => {
      const ep = $("mirrorPairEp").value.trim();
      const code = $("mirrorPairCode").value.trim();
      toast("Đang ghép đôi Wireless Debugging...");
      const res = await apiPost("/api/mirror/pair", { ip_port: ep, code });
      toast(res.message || (res.ok ? "Ghép đôi thành công!" : "Ghép đôi thất bại"));
    });

    $("mirrorConnBtn").addEventListener("click", async () => {
      const ep = $("mirrorConnEp").value.trim();
      toast(`Đang kết nối WiFi ADB tới ${ep}...`);
      const res = await apiPost("/api/mirror/connect", { ip_port: ep });
      if (res.mirror) { state.mirror = res.mirror; renderMirror(); }
      toast(res.message || (res.ok ? "Đã kết nối!" : "Kết nối thất bại"));
    });

    document.querySelectorAll("[data-mkey]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const res = await apiPost("/api/mirror/control", {
          serial: state.activeMirrorSerial,
          action: btn.dataset.mkey,
        });
        if (!res.ok) toast(res.message || "Chưa kết nối thiết bị Android");
      });
    });

    $("mirrorTextForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const inp = $("mirrorTextInput");
      const txt = inp.value.trim();
      if (!txt) return;
      inp.value = "";
      const res = await apiPost("/api/mirror/control", {
        serial: state.activeMirrorSerial,
        action: "input_text",
        text: txt,
      });
      toast(res.ok ? "Đã gửi chữ sang điện thoại!" : (res.message || "Lỗi gửi chữ"));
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
        return;
      }
      const ren = e.target.closest("[data-pfs-rename]");
      if (ren) {
        const entry = state.phoneFsEntries[Number(ren.dataset.pfsRename)];
        if (!entry) return;
        const nextName = window.prompt("Nhập tên mới:", entry.name);
        if (!nextName || !nextName.trim() || nextName.trim() === entry.name) return;
        apiPost("/api/phone-fs/rename", {
          phone_id: state.activePhoneFsId,
          path: entry.path,
          new_name: nextName.trim(),
        }).then((res) => {
          toast(res.ok ? `Đã đổi tên thành "${res.name}"` : (res.error || "Không thể đổi tên"));
          if (res.ok) loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath);
        });
        return;
      }
      const cut = e.target.closest("[data-pfs-cut]");
      if (cut) {
        const entry = state.phoneFsEntries[Number(cut.dataset.pfsCut)];
        if (!entry) return;
        state.phoneFsClip = { phoneId: state.activePhoneFsId, mode: "move", path: entry.path, name: entry.name };
        renderPhoneFsClipBar();
        toast(`Đã cắt "${entry.name}" — mở thư mục đích và bấm Dán vào đây`);
        return;
      }
      const cp = e.target.closest("[data-pfs-copy]");
      if (cp) {
        const entry = state.phoneFsEntries[Number(cp.dataset.pfsCopy)];
        if (!entry) return;
        state.phoneFsClip = { phoneId: state.activePhoneFsId, mode: "copy", path: entry.path, name: entry.name };
        renderPhoneFsClipBar();
        toast(`Đã sao chép "${entry.name}" — mở thư mục đích và bấm Dán vào đây`);
        return;
      }
      const del = e.target.closest("[data-pfs-del]");
      if (del) {
        const entry = state.phoneFsEntries[Number(del.dataset.pfsDel)];
        if (!entry) return;
        if (!window.confirm(`Xóa "${entry.name}" khỏi bộ nhớ điện thoại?`)) return;
        apiPost("/api/phone-fs/delete", {
          phone_id: state.activePhoneFsId,
          path: entry.path,
        }).then((res) => {
          toast(res.ok ? `Đã xóa "${entry.name}"` : (res.error || "Không thể xóa mục này"));
          if (res.ok) loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath);
        });
      }
    });

    $("phoneFsPasteBtn").addEventListener("click", async () => {
      if (!state.phoneFsClip || state.phoneFsClip.phoneId !== state.activePhoneFsId) return;
      const ep = state.phoneFsClip.mode === "move" ? "/api/phone-fs/move" : "/api/phone-fs/copy";
      const res = await apiPost(ep, {
        phone_id: state.activePhoneFsId,
        src: state.phoneFsClip.path,
        dest_dir: state.activePhoneFsPath || "",
      });
      if (res.ok) {
        toast(state.phoneFsClip.mode === "move" ? `Đã di chuyển "${res.name}"` : `Đã sao chép "${res.name}"`);
        if (state.phoneFsClip.mode === "move") state.phoneFsClip = null;
        renderPhoneFsClipBar();
        loadPhoneFsDir(state.activePhoneFsId, state.activePhoneFsPath);
      } else {
        toast(res.error || "Không thể dán vào thư mục này");
      }
    });

    $("phoneFsClipCancelBtn").addEventListener("click", () => {
      state.phoneFsClip = null;
      renderPhoneFsClipBar();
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
    $("cfgRemoteFullControl").addEventListener("change", (e) => saveConfig({ remote_full_control: e.target.checked }));
    $("elevateAdminBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/system/elevate-admin");
      toast(res.message || (res.ok ? "Đang khởi động lại với quyền Admin..." : "Đã hủy nâng quyền"));
    });
    $("wolAddForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const name = $("wolNameInput").value.trim();
      const mac = $("wolMacInput").value.trim();
      if (!mac) return;
      const res = await apiPost("/api/wol/add", { name, mac });
      if (res.ok) {
        $("wolNameInput").value = "";
        $("wolMacInput").value = "";
        state.wolHosts = res.wol_hosts || [];
        renderWolHosts();
        toast("Đã lưu thiết bị Wake-on-LAN");
      } else {
        toast(res.error || "Địa chỉ MAC không hợp lệ");
      }
    });
    $("wolHostsList").addEventListener("click", async (e) => {
      const wakeBtn = e.target.closest("[data-wol-wake]");
      if (wakeBtn) {
        const res = await apiPost("/api/wol/wake", { mac: wakeBtn.dataset.wolWake });
        toast(res.message || (res.ok ? "Đã gửi lệnh bật máy" : "Không thể gửi gói WOL"));
        return;
      }
      const delBtn = e.target.closest("[data-wol-del]");
      if (delBtn) {
        const res = await apiPost("/api/wol/remove", { mac: delBtn.dataset.wolDel });
        if (res.ok) { state.wolHosts = res.wol_hosts || []; renderWolHosts(); }
      }
    });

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

    // Offline Queue, Extend Screen, and Direct Android Remote Bindings
    $("offlineQueueList").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-cancel-offline]");
      if (!btn) return;
      const res = await apiPost("/api/offline/cancel", { id: btn.dataset.cancelOffline });
      if (res.ok) { state.offlineQueue = res.items || []; renderOfflineQueue(); }
    });

    document.querySelectorAll("[data-extend-mode]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const res = await apiPost("/api/extend/mode", { mode: btn.dataset.extendMode });
        if (res.extend) { state.extendStatus = res.extend; renderExtendStatus(); }
        toast(res.message || "Đã chuyển chế độ hiển thị");
      });
    });
    $("installVirtualDisplayBtn").addEventListener("click", async () => {
      const res = await apiPost("/api/extend/install-driver");
      toast(res.message || "Đang mở trình cài màn hình ảo");
    });

    $("meshRemoteAndroidList").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-open-android-remote]");
      if (!btn) return;
      const did = btn.dataset.openAndroidRemote;
      state.activeAndroidRemoteId = did;
      $("androidRemoteTitle").textContent = `Điều khiển trực tiếp: ${btn.dataset.arName || did}`;
      $("androidRemoteImg").src = `/api/android-remote/mjpeg?device_id=${encodeURIComponent(did)}&ts=${Date.now()}`;
      $("androidRemoteModal").classList.remove("hidden");
    });
    $("androidRemoteCloseBtn").addEventListener("click", () => {
      $("androidRemoteImg").src = "";
      state.activeAndroidRemoteId = "";
      $("androidRemoteModal").classList.add("hidden");
    });
    $("androidRemoteImg").addEventListener("click", (ev) => {
      if (!state.activeAndroidRemoteId) return;
      const rect = $("androidRemoteImg").getBoundingClientRect();
      if (!rect.width || !rect.height) return;
      const nx = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
      const ny = Math.max(0, Math.min(1, (ev.clientY - rect.top) / rect.height));
      apiPost("/api/android-remote/input", {
        device_id: state.activeAndroidRemoteId,
        kind: "tap",
        nx,
        ny,
      });
    });
    document.querySelectorAll("[data-ar-key]").forEach((btn) => {
      btn.addEventListener("click", () => {
        if (!state.activeAndroidRemoteId) return;
        apiPost("/api/android-remote/input", {
          device_id: state.activeAndroidRemoteId,
          kind: "key",
          key: btn.dataset.arKey,
        });
      });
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
    if (boot && boot.version) { document.title = "LEHA AirLink v" + boot.version; const bv = document.getElementById("brandVerText"); if (bv) bv.textContent = "Version " + boot.version; const av = document.getElementById("aboutVerText"); if (av) av.textContent = "Version " + boot.version + " · by LEHA"; }
    state.config = boot.config || {};
    state.diagnostics = boot.diagnostics || {};
    state.peers = boot.peers || [];
    state.transfers = boot.transfers || [];
    state.transfers.forEach((t) => { if (t.status === "completed") state.notifiedDoneIds.add(t.id); });
    state.mobile = boot.mobile || state.mobile;
    state.phoneFsDevices = boot.phone_fs_devices || [];
    state.clipboardItems = boot.clipboard || [];
    state.tunnel = boot.tunnel || state.tunnel;
    state.mirror = boot.mirror || state.mirror;
    state.telemetry = boot.telemetry || {};
    state.wolHosts = boot.wol_hosts || [];
    state.meshDevices = boot.mesh_devices || [];
    state.offlineQueue = boot.offline_queue || [];
    state.extendStatus = boot.extend || state.extendStatus;
    state.flowMessages = boot.flow_messages || [];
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
