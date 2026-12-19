(function () {
  if (window.__lehaQuickPatchLoaded) return;
  window.__lehaQuickPatchLoaded = true;

  const style = document.createElement("style");
  style.textContent = `
    #lehaQuickShareFab {
      position: fixed; right: 18px; bottom: 18px; z-index: 9998;
      background: linear-gradient(135deg, #0ea5e9, #2563eb); color: #fff;
      border: none; border-radius: 999px; padding: 11px 18px;
      font: 600 13px/1 system-ui, sans-serif; cursor: pointer;
      box-shadow: 0 10px 28px rgba(14,165,233,.38);
    }
    #lehaQuickShareFab:hover { filter: brightness(1.08); }
    #lehaQuickModalBg {
      position: fixed; inset: 0; z-index: 9999; display: none;
      place-items: center; background: rgba(2,6,23,.72); backdrop-filter: blur(4px); padding: 16px;
    }
    #lehaQuickModal {
      width: 100%; max-width: 540px; background: #0f1d38; color: #f1f5f9;
      border: 1px solid rgba(148,163,184,.22); border-radius: 18px; padding: 22px;
      font-family: system-ui, sans-serif; box-shadow: 0 24px 60px rgba(0,0,0,.5);
    }
    #lehaQuickModal h3 { margin: 0 0 6px; font-size: 18px; }
    #lehaQuickModal p.sub { margin: 0 0 14px; font-size: 13px; color: #94a3b8; }
    #lehaQuickModal label { display: block; font-size: 12px; color: #cbd5e1; margin: 10px 0 4px; }
    #lehaQuickModal input[type="text"], #lehaQuickModal select, #lehaQuickModal input[type="file"] {
      width: 100%; padding: 9px 11px; border-radius: 10px;
      border: 1px solid rgba(148,163,184,.25); background: #081224; color: #f1f5f9; font-size: 13px;
    }
    .lqm-row { display: flex; gap: 10px; align-items: center; margin-top: 12px; flex-wrap: wrap; }
    .lqm-btn {
      background: #19a7f0; color: #041322; border: none; border-radius: 10px;
      padding: 10px 16px; font-weight: 700; font-size: 13px; cursor: pointer;
    }
    .lqm-btn.sec { background: rgba(255,255,255,.08); color: #e2e8f0; font-weight: 600; }
    .lqm-list { margin-top: 14px; max-height: 210px; overflow: auto; display: grid; gap: 8px; }
    .lqm-item {
      background: rgba(2,10,24,.6); border: 1px solid rgba(148,163,184,.16);
      border-radius: 10px; padding: 10px 12px; font-size: 12.5px;
    }
    .lqm-item a { color: #38bdf8; word-break: break-all; }
    #lehaNearbyToastWrap {
      position: fixed; top: 16px; right: 16px; z-index: 10000;
      display: grid; gap: 8px; max-width: 340px; pointer-events: none;
    }
    .leha-nearby-toast {
      pointer-events: auto; background: #0c1b36; color: #f8fafc;
      border: 1px solid #38bdf8; border-radius: 14px; padding: 12px 14px;
      box-shadow: 0 12px 32px rgba(0,0,0,.45); font: 13px/1.4 system-ui, sans-serif;
    }
  `;
  document.head.appendChild(style);

  const toastWrap = document.createElement("div");
  toastWrap.id = "lehaNearbyToastWrap";
  document.body.appendChild(toastWrap);

  function chime() {
    try {
      const ctx = new (window.AudioContext || window.webkitAudioContext)();
      const o = ctx.createOscillator();
      const g = ctx.createGain();
      o.type = "sine"; o.frequency.value = 880;
      g.gain.setValueAtTime(0.08, ctx.currentTime);
      g.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.25);
      o.connect(g); g.connect(ctx.destination); o.start(); o.stop(ctx.currentTime + 0.26);
    } catch (_) {}
  }

  function showNearbyToast(data) {
    chime();
    const el = document.createElement("div");
    el.className = "leha-nearby-toast";
    el.innerHTML = `<div style="font-weight:700;color:#38bdf8">Phát hiện thiết bị ở gần</div>
      <div style="margin-top:3px"><b>${(data.name || "LEHA AirLink")}</b> • ${data.via || "Wi-Fi"}${data.ip ? " (" + data.ip + ")" : ""}</div>`;
    toastWrap.prepend(el);
    setTimeout(() => el.remove(), 6500);
  }

  try {
    const es = new EventSource("/api/events");
    es.addEventListener("peer_nearby_alert", (ev) => {
      try { showNearbyToast(JSON.parse(ev.data)); } catch (_) {}
    });
  } catch (_) {}

  const fab = document.createElement("button");
  fab.id = "lehaQuickShareFab";
  fab.textContent = "Link gửi gấp (Zalo)";
  document.body.appendChild(fab);

  const bg = document.createElement("div");
  bg.id = "lehaQuickModalBg";
  bg.innerHTML = `
    <div id="lehaQuickModal">
      <div style="display:flex;justify-content:space-between;align-items:center">
        <h3>Tạo link gửi gấp (PC / Android / iOS)</h3>
        <button class="lqm-btn sec" id="lqmClose" style="padding:6px 10px">Đóng</button>
      </div>
      <p class="sub">Người nhận bấm link tải file trực tiếp trên trình duyệt, không cần cài ứng dụng.</p>
      <label>Chọn tệp cần gửi</label>
      <input type="file" id="lqmFile" />
      <div class="lqm-row">
        <div style="flex:1">
          <label>Thời hạn liên kết</label>
          <select id="lqmTtl">
            <option value="900">15 phút</option>
            <option value="3600" selected>1 giờ</option>
            <option value="86400">24 giờ</option>
            <option value="604800">7 ngày</option>
            <option value="0">Không giới hạn</option>
          </select>
        </div>
        <div style="flex:1">
          <label>Tên link tùy chọn (không dấu)</label>
          <input type="text" id="lqmSlug" placeholder="vd: tai-lieu-gap" />
        </div>
      </div>
      <label style="display:flex;align-items:center;gap:8px;margin-top:10px;cursor:pointer">
        <input type="checkbox" id="lqmTunnel" checked /> Tự bật link HTTPS công khai (gửi qua Zalo / 4G)
      </label>
      <div class="lqm-row">
        <button class="lqm-btn" id="lqmCreate">Tạo link ngay</button>
        <span id="lqmStatus" style="font-size:12.5px;color:#94a3b8"></span>
      </div>
      <div class="lqm-list" id="lqmList"></div>
    </div>`;
  document.body.appendChild(bg);

  async function refreshList() {
    const r = await fetch("/api/quick-share/list");
    const d = await r.json();
    const list = document.getElementById("lqmList");
    const pub = d.public_base || "";
    const lan = d.lan_base || "";
    list.innerHTML = (d.items || []).map((it) => {
      const link = pub ? `${pub}/s/${it.id}` : `${lan}/s/${it.id}`;
      return `<div class="lqm-item">
        <div><b>${it.filename}</b> (${it.size_text}) • ${it.expiry_text}</div>
        <div style="margin:5px 0"><a href="${link}" target="_blank">${link}</a></div>
        <div style="display:flex;gap:8px">
          <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" onclick="navigator.clipboard.writeText('${link}')">Copy link Zalo</button>
          <button class="lqm-btn sec" style="padding:5px 10px;font-size:12px" data-del="${it.id}">Thu hồi</button>
        </div>
      </div>`;
    }).join("") || `<div style="color:#64748b;font-size:12.5px">Chưa có link chia sẻ nào đang hoạt động.</div>`;
    list.querySelectorAll("[data-del]").forEach((btn) => {
      btn.onclick = async () => {
        await fetch("/api/quick-share/delete", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id: btn.dataset.del }) });
        refreshList();
      };
    });
    if (d.tunnel_status === "starting" || d.tunnel_status === "downloading") {
      document.getElementById("lqmStatus").textContent = "Đang bật tunnel HTTPS công khai...";
      setTimeout(refreshList, 2000);
    }
  }

  fab.onclick = () => { bg.style.display = "grid"; refreshList(); };
  document.getElementById("lqmClose").onclick = () => { bg.style.display = "none"; };
  bg.onclick = (e) => { if (e.target === bg) bg.style.display = "none"; };

  document.getElementById("lqmCreate").onclick = async () => {
    const fileInput = document.getElementById("lqmFile");
    const st = document.getElementById("lqmStatus");
    if (!fileInput.files || !fileInput.files[0]) { st.textContent = "Vui lòng chọn tệp."; return; }
    const f = fileInput.files[0];
    st.textContent = "Đang tạo link...";
    const res = await fetch("/api/quick-share/upload", {
      method: "POST",
      headers: {
        "X-File-Name": encodeURIComponent(f.name),
        "X-TTL-Seconds": document.getElementById("lqmTtl").value,
        "X-Custom-Slug": encodeURIComponent(document.getElementById("lqmSlug").value.trim()),
        "X-Start-Tunnel": document.getElementById("lqmTunnel").checked ? "1" : "0",
      },
      body: f,
    });
    const d = await res.json();
    if (!d.ok) { st.textContent = "Lỗi: " + (d.error || "Không tạo được link"); return; }
    const link = d.public_url || d.lan_url;
    try { await navigator.clipboard.writeText(link); } catch (_) {}
    st.textContent = d.public_url ? "Đã tạo & copy link công khai!" : "Đã tạo link (đang chờ tunnel HTTPS...)";
    refreshList();
  };
})();
