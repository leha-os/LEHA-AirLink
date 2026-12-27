(function () {
  if (window.__lehaQuickPatchLoaded) return;
  window.__lehaQuickPatchLoaded = true;

  const style = document.createElement("style");
  style.textContent = `
    #lehaQuickBar {
      position: fixed; right: 18px; bottom: 18px; z-index: 9998;
      display: flex; gap: 8px; align-items: center;
    }
    .leha-fab {
      border: 1px solid rgba(255,255,255,.16); border-radius: 999px; padding: 11px 16px;
      font: 600 13px/1 system-ui, -apple-system, Segoe UI, sans-serif; cursor: pointer;
      color: #fff; box-shadow: 0 10px 28px rgba(15,23,42,.35); transition: transform .15s, filter .15s;
    }
    .leha-fab:hover { filter: brightness(1.08); transform: translateY(-1px); }
    .leha-fab.send { background: linear-gradient(135deg, #0ea5e9, #2563eb); }
    .leha-fab.recv { background: linear-gradient(135deg, #0d9488, #0f766e); }

    #lehaQuickModalBg {
      position: fixed; inset: 0; z-index: 9999; display: none;
      place-items: center; background: rgba(2,6,23,.72); backdrop-filter: blur(5px); padding: 16px;
    }
    #lehaQuickModal {
      width: 100%; max-width: 680px; max-height: 92vh; overflow-y: auto;
      background: #0d1b30; color: #f1f5f9; border: 1px solid rgba(148,163,184,.24);
      border-radius: 20px; padding: 22px; font-family: system-ui, -apple-system, Segoe UI, sans-serif;
      box-shadow: 0 28px 68px rgba(0,0,0,.55);
    }
    .lqm-head { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
    .lqm-head h3 { margin: 0; font-size: 18px; }
    .lqm-tabs { display: flex; gap: 8px; margin: 14px 0 12px; }
    .lqm-tab {
      flex: 1; padding: 10px 12px; border-radius: 12px; border: 1px solid rgba(148,163,184,.22);
      background: rgba(2,10,24,.5); color: #94a3b8; font-weight: 700; font-size: 13px; cursor: pointer;
    }
    .lqm-tab.active {
      background: linear-gradient(135deg, rgba(20,184,166,.22), rgba(14,165,233,.22));
      color: #f8fafc; border-color: #38bdf8;
    }
    #lehaQuickModal p.sub { margin: 0 0 12px; font-size: 13px; color: #94a3b8; line-height: 1.45; }
    #lehaQuickModal label { display: block; font-size: 12px; color: #cbd5e1; margin: 10px 0 4px; }
    #lehaQuickModal input[type="text"], #lehaQuickModal input[type="number"], #lehaQuickModal input[type="password"], #lehaQuickModal select, #lehaQuickModal input[type="file"] {
      width: 100%; padding: 9px 11px; border-radius: 10px;
      border: 1px solid rgba(148,163,184,.25); background: #07111f; color: #f1f5f9; font-size: 13px;
    }
    .lqm-row { display: flex; gap: 10px; align-items: flex-end; margin-top: 8px; flex-wrap: wrap; }
    .lqm-btn {
      background: linear-gradient(135deg, #14b8a6, #0ea5e9); color: #041322; border: none;
      border-radius: 10px; padding: 10px 16px; font-weight: 700; font-size: 13px; cursor: pointer;
    }
    .lqm-btn.sec { background: rgba(255,255,255,.08); color: #e2e8f0; font-weight: 600; }
    .lqm-pill {
      display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 700;
      margin-right: 6px; background: rgba(56,189,248,.16); color: #7dd3fc;
    }
    .lqm-pill.priv { background: rgba(245,158,11,.18); color: #fcd34d; }
    .lqm-pill.burn { background: rgba(244,63,94,.18); color: #fda4af; }
    .lqm-list { margin-top: 14px; display: grid; gap: 10px; }
    .lqm-item {
      display: flex; gap: 12px; align-items: center; justify-content: space-between; flex-wrap: wrap;
      background: rgba(2,10,24,.62); border: 1px solid rgba(148,163,184,.18);
      border-radius: 12px; padding: 12px; font-size: 12.5px;
    }
    .lqm-item-info { flex: 1 1 280px; min-width: 0; }
    .lqm-item a { color: #38bdf8; word-break: break-all; text-decoration: none; }
    .lqm-item a:hover { text-decoration: underline; }
    .lqm-qr { width: 88px; height: 88px; background: #fff; border-radius: 10px; padding: 4px; flex-shrink: 0; }
    .lqm-qr svg { width: 100%; height: 100%; display: block; }
    .lqm-priv-box {
      margin-top: 10px; padding: 10px 12px; border-radius: 12px;
      background: rgba(245,158,11,.08); border: 1px solid rgba(245,158,11,.25);
    }
    #lehaNearbyToastWrap {
      position: fixed; top: 16px; right: 16px; z-index: 10000;
      display: grid; gap: 8px; max-width: 360px; pointer-events: none;
    }
    .leha-nearby-toast {
      pointer-events: auto; background: #0c1b36; color: #f8fafc;
      border: 1px solid #38bdf8; border-radius: 14px; padding: 12px 14px;
      box-shadow: 0 12px 32px rgba(0,0,0,.45); font: 13px/1.45 system-ui, sans-serif;
    }
  `;
  document.head.appendChild(style);

  const toastWrap = document.createElement("div");
  toastWrap.id = "lehaNearbyToastWrap";
  document.body.appendChild(toastWrap);

  function chime(freq = 880) {
    try {
      const ctx = new (window.AudioContext || window.webkitAudioContext)();
      const o = ctx.createOscillator(), g = ctx.createGain();
      o.type = "sine"; o.frequency.value = freq;
      g.gain.setValueAtTime(0.06, ctx.currentTime);
      g.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.22);
      o.connect(g); g.connect(ctx.destination); o.start(); o.stop(ctx.currentTime + 0.24);
    } catch (_) {}
  }

  function showToast(title, body, accent = "#38bdf8") {
    chime(accent === "#10b981" ? 1046 : 880);
    const el = document.createElement("div");
    el.className = "leha-nearby-toast";
    el.style.borderColor = accent;
    el.innerHTML = `<div style="font-weight:700;color:${accent}"></div><div style="margin-top:3px"></div>`;
    el.children[0].textContent = title;
    el.children[1].textContent = body;
    toastWrap.prepend(el);
    setTimeout(() => el.remove(), 6500);
  }

  let activeTab = "send";
  let selectedLocalPaths = [];

  const bar = document.createElement("div");
  bar.id = "lehaQuickBar";
  bar.innerHTML = `
    <button class="leha-fab recv" id="lehaOpenDropzoneBtn">Receive Dropzone</button>
    <button class="leha-fab send" id="lehaOpenSendLinkBtn">Instant / Private Share</button>
  `;
  document.body.appendChild(bar);

  const TTL_OPTIONS = `
    <option value="600">10 minutes</option>
    <option value="1800">30 minutes</option>
    <option value="3600" selected>1 hour</option>
    <option value="21600">6 hours</option>
    <option value="86400">1 day (24 hours)</option>
    <option value="259200">3 days</option>
    <option value="604800">7 days</option>
    <option value="1209600">14 days</option>
    <option value="2592000">30 days</option>
    <option value="custom">Custom time / days...</option>
    <option value="0">No expiration</option>
  `;

  const bg = document.createElement("div");
  bg.id = "lehaQuickModalBg";
  bg.innerHTML = `
    <div id="lehaQuickModal">
      <div class="lqm-head">
        <h3>LEHA Quick &amp; Private Share</h3>
        <button class="lqm-btn sec" id="lqmClose" style="padding:6px 12px">Close</button>
      </div>
      <div class="lqm-tabs">
        <button class="lqm-tab active" id="tabSendBtn">Send Link (Public / Private)</button>
        <button class="lqm-tab" id="tabDropzoneBtn">Receive Dropzone (Inbound)</button>
      </div>

      <div id="panelSend">
        <p class="sub">Share files or folders via direct link &amp; QR with Public/Private lock screen, custom time/day expiry, and optional Burn-After-Read download limits.</p>
        <div class="lqm-row">
          <button class="lqm-btn sec" id="lqmPickFilesBtn">Select PC Files (Zero-Copy)</button>
          <button class="lqm-btn sec" id="lqmPickFolderBtn">Select PC Folder</button>
          <span id="lqmPickedCount" style="font-size:12px;color:#38bdf8"></span>
        </div>
        <label>Or pick a file directly from browser</label>
        <input type="file" id="lqmFile" />

        <div class="lqm-row">
          <div style="flex:1">
            <label>Expiration (Time / Days)</label>
            <select id="lqmTtl">${TTL_OPTIONS}</select>
          </div>
          <div style="flex:1">
            <label>Download Limit (Burn After Read)</label>
            <select id="lqmMaxDl">
              <option value="0" selected>Unlimited downloads</option>
              <option value="1">1 download (Burn after read)</option>
              <option value="3">3 downloads max</option>
              <option value="5">5 downloads max</option>
              <option value="10">10 downloads max</option>
            </select>
          </div>
          <div style="flex:0.9">
            <label>Custom Alias (optional)</label>
            <input type="text" id="lqmSlug" placeholder="e.g. secret-pack" />
          </div>
        </div>

        <div class="lqm-row" id="lqmCustomTtlRow" style="display:none">
          <div style="flex:1">
            <label>Custom Duration</label>
            <input type="number" id="lqmCustomVal" min="1" max="365" value="2" />
          </div>
          <div style="flex:1">
            <label>Unit</label>
            <select id="lqmCustomUnit">
              <option value="60">Minutes</option>
              <option value="3600">Hours</option>
              <option value="86400" selected>Days</option>
            </select>
          </div>
        </div>

        <div class="lqm-priv-box">
          <label style="display:flex;align-items:center;gap:8px;margin:0;cursor:pointer;color:#fde68a;font-weight:700">
            <input type="checkbox" id="lqmPrivate" /> 🔒 Private Share (Hide filename behind passcode lock screen)
          </label>
          <div id="lqmPinWrap" style="display:none;margin-top:8px">
            <input type="text" id="lqmPin" placeholder="Enter passcode (leave blank to auto-generate 6-digit PIN)" />
          </div>
        </div>

        <label style="display:flex;align-items:center;gap:8px;margin-top:10px;cursor:pointer">
          <input type="checkbox" id="lqmTunnel" checked /> Enable public HTTPS tunnel (works over 4G / external Wi-Fi)
        </label>
        <div class="lqm-row">
          <button class="lqm-btn" id="lqmCreateSend">Generate Share Link</button>
          <span id="lqmStatus" style="font-size:12.5px;color:#94a3b8"></span>
        </div>
        <div class="lqm-list" id="lqmSendList"></div>
      </div>

      <div id="panelDropzone" style="display:none">
        <p class="sub">Create a high-speed Dropzone link so anyone can batch-upload large videos, photos, or documents straight into your Downloads folder.</p>
        <div class="lqm-row">
          <div style="flex:1.2">
            <label>Dropzone Title</label>
            <input type="text" id="dzTitle" placeholder="e.g. Client Video Delivery" />
          </div>
          <div style="flex:1">
            <label>Expiration (Time / Days)</label>
            <select id="dzTtl">${TTL_OPTIONS}</select>
          </div>
          <div style="flex:0.7">
            <label>Max Files</label>
            <input type="number" id="dzMaxFiles" min="1" max="2000" value="200" />
          </div>
        </div>

        <div class="lqm-row" id="dzCustomTtlRow" style="display:none">
          <div style="flex:1">
            <label>Custom Duration</label>
            <input type="number" id="dzCustomVal" min="1" max="365" value="2" />
          </div>
          <div style="flex:1">
            <label>Unit</label>
            <select id="dzCustomUnit">
              <option value="60">Minutes</option>
              <option value="3600">Hours</option>
              <option value="86400" selected>Days</option>
            </select>
          </div>
        </div>

        <div class="lqm-priv-box">
          <label style="display:flex;align-items:center;gap:8px;margin:0;cursor:pointer;color:#fde68a;font-weight:700">
            <input type="checkbox" id="dzPrivate" /> 🔒 Private Dropzone (Require passcode to upload)
          </label>
          <div id="dzPinWrap" style="display:none;margin-top:8px">
            <input type="text" id="dzPin" placeholder="Enter passcode (leave blank to auto-generate 6-digit PIN)" />
          </div>
        </div>

        <label style="display:flex;align-items:center;gap:8px;margin-top:10px;cursor:pointer">
          <input type="checkbox" id="dzTunnel" checked /> Enable public HTTPS tunnel (external upload access)
        </label>
        <div class="lqm-row">
          <button class="lqm-btn" id="dzCreateBtn">Create Instant Dropzone</button>
          <span id="dzStatus" style="font-size:12.5px;color:#94a3b8"></span>
        </div>
        <div class="lqm-list" id="lqmDropzoneList"></div>
      </div>
    </div>`;
  document.body.appendChild(bg);

  function resolveTtl(selId, valId, unitId) {
    const raw = document.getElementById(selId).value;
    if (raw === "custom") {
      const n = Math.max(1, parseInt(document.getElementById(valId).value, 10) || 1);
      const u = parseInt(document.getElementById(unitId).value, 10) || 3600;
      return n * u;
    }
    return parseInt(raw, 10) || 0;
  }

  document.getElementById("lqmTtl").onchange = (e) => {
    document.getElementById("lqmCustomTtlRow").style.display = e.target.value === "custom" ? "flex" : "none";
  };
  document.getElementById("dzTtl").onchange = (e) => {
    document.getElementById("dzCustomTtlRow").style.display = e.target.value === "custom" ? "flex" : "none";
  };
  document.getElementById("lqmPrivate").onchange = (e) => {
    document.getElementById("lqmPinWrap").style.display = e.target.checked ? "block" : "none";
  };
  document.getElementById("dzPrivate").onchange = (e) => {
    document.getElementById("dzPinWrap").style.display = e.target.checked ? "block" : "none";
  };

  function setTab(tab) {
    activeTab = tab === "dropzone" ? "dropzone" : "send";
    document.getElementById("tabSendBtn").classList.toggle("active", activeTab === "send");
    document.getElementById("tabDropzoneBtn").classList.toggle("active", activeTab === "dropzone");
    document.getElementById("panelSend").style.display = activeTab === "send" ? "block" : "none";
    document.getElementById("panelDropzone").style.display = activeTab === "dropzone" ? "block" : "none";
    refreshAll();
  }

  function openModal(tab) {
    bg.style.display = "grid";
    setTab(tab);
  }

  document.getElementById("lehaOpenSendLinkBtn").onclick = () => openModal("send");
  document.getElementById("lehaOpenDropzoneBtn").onclick = () => openModal("dropzone");
  document.getElementById("tabSendBtn").onclick = () => setTab("send");
  document.getElementById("tabDropzoneBtn").onclick = () => setTab("dropzone");
  document.getElementById("lqmClose").onclick = () => { bg.style.display = "none"; };
  bg.onclick = (e) => { if (e.target === bg) bg.style.display = "none"; };

  document.getElementById("lqmPickFilesBtn").onclick = async () => {
    const d = await (await fetch("/api/dialog/select-files", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).json();
    const items = d.items || [];
    if (items.length) {
      selectedLocalPaths = items.map((x) => x.path);
      document.getElementById("lqmPickedCount").textContent = `${items.length} file(s) selected (zero-copy)`;
    }
  };
  document.getElementById("lqmPickFolderBtn").onclick = async () => {
    const d = await (await fetch("/api/dialog/select-folder", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" })).json();
    const items = d.items || [];
    if (items.length) {
      selectedLocalPaths = items.map((x) => x.path);
      document.getElementById("lqmPickedCount").textContent = `Folder selected: ${items[0].name}`;
    }
  };

  async function refreshAll() {
    try {
      const d = await (await fetch("/api/quick-share/list")).json();
      const sendList = document.getElementById("lqmSendList");
      const dzList = document.getElementById("lqmDropzoneList");

      sendList.innerHTML = (d.items || []).map((it) => {
        const link = it.url || it.public_url || it.lan_url;
        const badges = [
          it.private ? `<span class="lqm-pill priv">🔒 Private · PIN: ${it.pin_code || "***"}</span>` : `<span class="lqm-pill">🌐 Public</span>`,
          it.max_downloads > 0 ? `<span class="lqm-pill burn">🔥 ${it.downloads}/${it.max_downloads} DL</span>` : "",
        ].join("");
        const copyText = it.private && it.pin_code ? `${link}\nPIN: ${it.pin_code}` : link;
        return `<div class="lqm-item">
          <div class="lqm-item-info">
            <div style="margin-bottom:4px">${badges}</div>
            <div><b>${it.filename}</b> (${it.size_text}) · ${it.expiry_text} · ${it.downloads} downloads</div>
            <div style="margin:6px 0"><a href="${link}" target="_blank">${link}</a></div>
            <div style="display:flex;gap:6px;flex-wrap:wrap">
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-copy="${encodeURIComponent(copyText)}">${it.private ? "Copy Link + PIN" : "Copy Link"}</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-dl-qr="${encodeURIComponent(it.filename)}" data-qr-url="${encodeURIComponent(link)}">Download QR</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-ext-send="${it.id}">+1 Day</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-del-send="${it.id}">Revoke</button>
            </div>
          </div>
          ${it.qr_svg ? `<div class="lqm-qr">${it.qr_svg}</div>` : ""}
        </div>`;
      }).join("") || `<div style="color:#64748b;font-size:12.5px">No active outbound links.</div>`;

      dzList.innerHTML = (d.dropzones || []).map((dz) => {
        const link = dz.url || dz.public_url || dz.lan_url;
        const badge = dz.private
          ? `<span class="lqm-pill priv">🔒 Private · PIN: ${dz.pin_code || "***"}</span>`
          : `<span class="lqm-pill">🌐 Public Dropzone</span>`;
        const copyText = dz.private && dz.pin_code ? `${link}\nPIN: ${dz.pin_code}` : link;
        const recent = (dz.received_files || []).slice(0, 3).map((f) => `${f.filename} (${f.size_text})`).join(", ");
        return `<div class="lqm-item">
          <div class="lqm-item-info">
            <div style="margin-bottom:4px">${badge}</div>
            <div><b>${dz.title}</b> · ${dz.received_count}/${dz.max_files} files (${dz.received_size_text}) · ${dz.expiry_text}</div>
            <div style="margin:6px 0"><a href="${link}" target="_blank">${link}</a></div>
            ${recent ? `<div style="color:#10b981;font-size:12px;margin-bottom:6px">Received: ${recent}</div>` : ""}
            <div style="display:flex;gap:6px;flex-wrap:wrap">
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-copy="${encodeURIComponent(copyText)}">${dz.private ? "Copy Link + PIN" : "Copy Upload Link"}</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-dl-qr="${encodeURIComponent(dz.title)}" data-qr-url="${encodeURIComponent(link)}">Download QR</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-ext-dz="${dz.id}">+1 Day</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-open-dir="${encodeURIComponent(dz.dest_dir)}">Open Folder</button>
              <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-del-dz="${dz.id}">Close</button>
            </div>
          </div>
          ${dz.qr_svg ? `<div class="lqm-qr">${dz.qr_svg}</div>` : ""}
        </div>`;
      }).join("") || `<div style="color:#64748b;font-size:12.5px">No active receive dropzones.</div>`;

      bg.querySelectorAll("[data-copy]").forEach((btn) => {
        btn.onclick = async () => {
          try { await navigator.clipboard.writeText(decodeURIComponent(btn.dataset.copy)); } catch (_) {}
          const old = btn.textContent;
          btn.textContent = "Copied!";
          setTimeout(() => { btn.textContent = old; }, 1200);
        };
      });
      bg.querySelectorAll("[data-dl-qr]").forEach((btn) => {
        btn.onclick = () => {
          const card = btn.closest(".lqm-item");
          const svg = card ? card.querySelector(".lqm-qr svg") : null;
          if (!svg) return;
          const label = decodeURIComponent(btn.dataset.dlQr || "LEHA_AirLink");
          const url = decodeURIComponent(btn.dataset.qrUrl || "");
          const svgStr = new XMLSerializer().serializeToString(svg);
          const blob = new Blob([svgStr], { type: "image/svg+xml;charset=utf-8" });
          const objUrl = URL.createObjectURL(blob);
          const img = new Image();
          img.onload = () => {
            const canvas = document.createElement("canvas");
            canvas.width = 760; canvas.height = 920;
            const ctx = canvas.getContext("2d");
            ctx.fillStyle = "#ffffff";
            ctx.fillRect(0, 0, canvas.width, canvas.height);
            ctx.fillStyle = "#0f766e";
            ctx.font = "bold 26px system-ui, sans-serif";
            ctx.textAlign = "center";
            ctx.fillText("LEHA AirLink · by LEHA", 380, 56);
            ctx.fillStyle = "#0f172a";
            ctx.font = "bold 32px system-ui, sans-serif";
            ctx.fillText(label.slice(0, 32), 380, 102);
            ctx.drawImage(img, 80, 130, 600, 600);
            ctx.fillStyle = "#475569";
            ctx.font = "20px system-ui, sans-serif";
            ctx.fillText(url.slice(0, 54), 380, 790);
            ctx.fillStyle = "#64748b";
            ctx.font = "18px system-ui, sans-serif";
            ctx.fillText("Scan with phone camera · No app required", 380, 836);
            URL.revokeObjectURL(objUrl);
            const a = document.createElement("a");
            a.download = "LEHA_AirLink_QR_" + label.replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 24) + ".png";
            a.href = canvas.toDataURL("image/png");
            a.click();
          };
          img.src = objUrl;
        };
      });
      bg.querySelectorAll("[data-ext-send]").forEach((btn) => {
        btn.onclick = async () => {
          await fetch("/api/quick-share/extend", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id: btn.dataset.extSend, extra_seconds: 86400 }) });
          refreshAll();
        };
      });
      bg.querySelectorAll("[data-ext-dz]").forEach((btn) => {
        btn.onclick = async () => {
          await fetch("/api/dropzone/extend", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id: btn.dataset.extDz, extra_seconds: 86400 }) });
          refreshAll();
        };
      });
      bg.querySelectorAll("[data-del-send]").forEach((btn) => {
        btn.onclick = async () => {
          await fetch("/api/quick-share/delete", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id: btn.dataset.delSend }) });
          refreshAll();
        };
      });
      bg.querySelectorAll("[data-del-dz]").forEach((btn) => {
        btn.onclick = async () => {
          await fetch("/api/dropzone/delete", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id: btn.dataset.delDz }) });
          refreshAll();
        };
      });
      bg.querySelectorAll("[data-open-dir]").forEach((btn) => {
        btn.onclick = async () => {
          await fetch("/api/dropzone/open-folder", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ dest_dir: decodeURIComponent(btn.dataset.openDir) }) });
        };
      });

      if (d.tunnel_status === "starting" || d.tunnel_status === "downloading") {
        const msg = "Initializing public HTTPS tunnel...";
        document.getElementById("lqmStatus").textContent = msg;
        document.getElementById("dzStatus").textContent = msg;
        setTimeout(refreshAll, 2000);
      }
    } catch (_) {}
  }

  document.getElementById("lqmCreateSend").onclick = async () => {
    const st = document.getElementById("lqmStatus");
    const fi = document.getElementById("lqmFile");
    const ttl = resolveTtl("lqmTtl", "lqmCustomVal", "lqmCustomUnit");
    const slug = document.getElementById("lqmSlug").value.trim();
    const isPriv = document.getElementById("lqmPrivate").checked;
    const pin = isPriv ? document.getElementById("lqmPin").value.trim() : "";
    const maxDl = parseInt(document.getElementById("lqmMaxDl").value, 10) || 0;
    const wantTunnel = document.getElementById("lqmTunnel").checked;

    if (selectedLocalPaths.length > 0) {
      st.textContent = "Generating zero-copy link...";
      const d = await (await fetch("/api/quick-share/from-paths", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ paths: selectedLocalPaths, ttl_seconds: ttl, custom_slug: slug, pin, private: isPriv, max_downloads: maxDl, start_tunnel: wantTunnel }),
      })).json();
      if (!d.ok) { st.textContent = "Error: " + (d.error || "Failed"); return; }
      selectedLocalPaths = [];
      document.getElementById("lqmPickedCount").textContent = "";
      const link = d.public_url || d.lan_url;
      const pinCode = d.item && d.item.pin_code ? d.item.pin_code : "";
      try { await navigator.clipboard.writeText(pinCode ? `${link}\nPIN: ${pinCode}` : link); } catch (_) {}
      st.textContent = pinCode ? `Private link + PIN (${pinCode}) copied!` : (d.public_url ? "Public HTTPS link copied!" : "Link ready (starting public HTTPS tunnel...)");
      refreshAll();
      return;
    }

    if (!fi.files || !fi.files[0]) { st.textContent = "Select PC files/folder or choose a browser file first."; return; }
    const f = fi.files[0];
    st.textContent = "Creating link...";
    const d = await (await fetch("/api/quick-share/upload", {
      method: "POST",
      headers: {
        "X-File-Name": encodeURIComponent(f.name),
        "X-TTL-Seconds": String(ttl),
        "X-Custom-Slug": encodeURIComponent(slug),
        "X-Share-Pin": encodeURIComponent(pin),
        "X-Private-Share": isPriv ? "1" : "0",
        "X-Max-Downloads": String(maxDl),
        "X-Start-Tunnel": wantTunnel ? "1" : "0",
      },
      body: f,
    })).json();
    if (!d.ok) { st.textContent = "Error: " + (d.error || "Failed"); return; }
    fi.value = "";
    const link = d.public_url || d.lan_url;
    const pinCode = d.item && d.item.pin_code ? d.item.pin_code : "";
    try { await navigator.clipboard.writeText(pinCode ? `${link}\nPIN: ${pinCode}` : link); } catch (_) {}
    st.textContent = pinCode ? `Private link + PIN (${pinCode}) copied!` : (d.public_url ? "Public HTTPS link copied!" : "Link ready (starting public HTTPS tunnel...)");
    refreshAll();
  };

  document.getElementById("dzCreateBtn").onclick = async () => {
    const st = document.getElementById("dzStatus");
    st.textContent = "Creating Dropzone...";
    const ttl = resolveTtl("dzTtl", "dzCustomVal", "dzCustomUnit");
    const isPriv = document.getElementById("dzPrivate").checked;
    const pin = isPriv ? document.getElementById("dzPin").value.trim() : "";
    const maxFiles = Math.max(1, parseInt(document.getElementById("dzMaxFiles").value, 10) || 200);
    const d = await (await fetch("/api/dropzone/create", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: document.getElementById("dzTitle").value.trim() || "Instant Dropzone",
        ttl_seconds: ttl,
        pin,
        private: isPriv,
        max_files: maxFiles,
        start_tunnel: document.getElementById("dzTunnel").checked,
      }),
    })).json();
    if (!d.ok) { st.textContent = "Error: " + (d.error || "Failed"); return; }
    const link = d.public_url || d.lan_url;
    const pinCode = d.dropzone && d.dropzone.pin_code ? d.dropzone.pin_code : "";
    try { await navigator.clipboard.writeText(pinCode ? `${link}\nPIN: ${pinCode}` : link); } catch (_) {}
    st.textContent = pinCode ? `Private Dropzone + PIN (${pinCode}) copied!` : (d.public_url ? "Dropzone HTTPS link copied!" : "Dropzone ready (starting public HTTPS tunnel...)");
    refreshAll();
  };

  // Subscribe to SSE stream
  try {
    const es = new EventSource("/api/events");
    es.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        const type = msg.type;
        const data = msg.data || {};
        if (type === "peer_nearby_alert") {
          showToast("Nearby Device Detected", `${data.name || "LEHA AirLink"} · ${data.via || "Wi-Fi"}${data.ip ? " (" + data.ip + ")" : ""}`);
        } else if (type === "dropzone_file_received") {
          const f = data.file || {};
          const dz = data.dropzone || {};
          showToast(`Received via ${dz.title || "Dropzone"}`, `${f.filename || "File"} (${f.size_text || ""}) · ${f.speed_mbps || 0} MB/s`, "#10b981");
          if (bg.style.display === "grid") refreshAll();
        } else if (type === "open_quick_share_modal") {
          openModal(data.tab || "send");
        } else if (type === "tunnel_updated" && bg.style.display === "grid") {
          refreshAll();
        }
      } catch (_) {}
    };
  } catch (_) {}
})();
