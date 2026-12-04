import { initializeApp } from "https://www.gstatic.com/firebasejs/10.14.1/firebase-app.js";
import { getAuth, onAuthStateChanged, signInWithEmailAndPassword, signOut } from "https://www.gstatic.com/firebasejs/10.14.1/firebase-auth.js";
import { API_BASE_URL, FIREBASE_CONFIG } from "./config.js";

const auth = getAuth(initializeApp(FIREBASE_CONFIG));
const $ = (id) => document.getElementById(id);
const loginView = $("loginView"), dashboardView = $("dashboardView"), loginError = $("loginError");
const reportsBody = $("reportsBody"), postsBody = $("postsBody"), usersBody = $("usersBody"), legacyBody = $("legacyBody");
const modalBackdrop = $("modalBackdrop"), modalReason = $("modalReason"), modalNote = $("modalNote"), modalError = $("modalError"), modalConfirmBtn = $("modalConfirmBtn");

const TAB_META = {
  overview: ["Tổng quan vận hành", "Thống kê bài đăng, hiệu quả ghép cặp, tài khoản sinh viên và hàng đợi worker.", null],
  reports: ["Hàng chờ báo cáo", "Xử lý báo cáo vi phạm từ ứng dụng sinh viên.", "reportFilter"],
  posts: ["Kiểm duyệt bài đăng", "Ẩn bài vi phạm kèm lý do công khai hoặc khôi phục hiển thị.", "postFilter"],
  users: ["Tài khoản sinh viên", "Quản lý trạng thái tài khoản, khóa/mở khóa tài khoản vi phạm.", "userFilter"],
  legacy: ["Đối soát ảnh cũ (ST37)", "Kiểm tra URL ảnh chưa xác minh sở hữu từ luồng xóa tài khoản.", "legacyFilter"],
};
const state = { tab: "overview", stats: null, reports: [], posts: [], users: [], legacy: [] };
const charts = {};
let pendingModal = null;
let toastTimer = null;

const showToast = (msg) => {
  const toastEl = $("toast");
  toastEl.textContent = msg;
  toastEl.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toastEl.classList.add("hidden"), 3000);
};

const postThumb = (imageUrl, title) => {
  if (!imageUrl) return null;
  const link = el("a", "post-thumb-link");
  link.href = imageUrl;
  link.target = "_blank";
  link.rel = "noopener noreferrer";
  link.title = "Mở ảnh bài viết";
  const img = el("img", "post-thumb");
  img.src = imageUrl;
  img.alt = title || "Ảnh bài viết";
  img.loading = "lazy";
  link.append(img);
  return link;
};

const el = (tag, cls, text) => {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = String(text);
  return n;
};

const emptyRow = (colSpan, text) => {
  const tr = document.createElement("tr");
  const td = el("td", "empty-cell", text);
  td.colSpan = colSpan;
  tr.append(td);
  return tr;
};

async function apiFetch(path, options = {}) {
  const user = auth.currentUser;
  if (!user) throw new Error("Phiên đăng nhập đã hết hạn.");
  const token = await user.getIdToken();
  const res = await fetch(`${API_BASE_URL}${path}`, {
    ...options,
    headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}`, ...(options.headers || {}) },
  });
  const data = await res.json().catch(() => null);
  if (!res.ok) throw new Error((data && data.detail) || `HTTP ${res.status}`);
  return data;
}

function closeModal() {
  pendingModal = null;
  modalBackdrop.classList.add("hidden");
}

function openModal({ title, desc, requireReason, showReason = true, showNote = true, confirmLabel = "Xác nhận", onConfirm }) {
  $("modalTitle").textContent = title;
  $("modalDesc").textContent = desc;
  $("reasonGroup").classList.toggle("hidden", !showReason);
  $("noteGroup").classList.toggle("hidden", !showNote);
  modalReason.value = "";
  modalNote.value = "";
  modalError.classList.add("hidden");
  modalConfirmBtn.textContent = confirmLabel;
  pendingModal = { requireReason, onConfirm };
  modalBackdrop.classList.remove("hidden");
  if (showReason) modalReason.focus();
  else if (showNote) modalNote.focus();
  else modalConfirmBtn.focus();
}

$("modalCancelBtn").onclick = closeModal;
modalBackdrop.onclick = (e) => { if (e.target === modalBackdrop) closeModal(); };
document.addEventListener("keydown", (e) => { if (e.key === "Escape" && !modalBackdrop.classList.contains("hidden")) closeModal(); });

modalConfirmBtn.onclick = async () => {
  if (!pendingModal) return;
  const reason = modalReason.value.trim(), note = modalNote.value.trim();
  if (pendingModal.requireReason && !reason) {
    modalError.textContent = "Vui lòng nhập lý do rõ ràng.";
    return modalError.classList.remove("hidden");
  }
  modalConfirmBtn.disabled = true;
  try {
    await pendingModal.onConfirm({ reason, note });
    closeModal();
  } catch (err) {
    modalError.textContent = err.message || "Thao tác thất bại.";
    modalError.classList.remove("hidden");
  } finally {
    modalConfirmBtn.disabled = false;
  }
};

const queryMatch = (values) => {
  const q = $("searchInput").value.trim().toLowerCase();
  return !q || values.some((v) => String(v || "").toLowerCase().includes(q));
};

function drawChart(id, config) {
  if (typeof Chart === "undefined") return;
  if (charts[id]) charts[id].destroy();
  charts[id] = new Chart($(id), config);
}

function renderOverview() {
  const s = state.stats;
  if (!s) return;
  const cards = [
    ["Tổng bài đăng", s.totalPosts, `Mất: ${s.lostPosts} | Nhặt: ${s.foundPosts} | Đang mở: ${s.openPosts}`],
    ["Tỷ lệ đã tìm thấy / trả", `${s.resolvedRate}%`, `${s.resolvedPosts}/${s.totalPosts} bài hoàn tất | Đang ẩn: ${s.hiddenPosts}`],
    ["Ghép cặp AI", s.totalMatches, `Đã xác nhận: ${s.confirmedMatches} | Chờ phản hồi: ${s.pendingMatches}`],
    ["Tài khoản & Worker", s.totalUsers, `Khóa: ${s.disabledUsers} | Đang xóa: ${s.deletingUsers} | Job lỗi: ${s.failedSearchJobs}`],
  ];
  $("overviewKpis").replaceChildren(...cards.map(([label, val, sub]) => {
    const c = el("div", "kpi-card");
    c.append(el("span", "stat-label", label), el("strong", "kpi-val mono", val), el("span", "kpi-sub", sub));
    return c;
  }));

  const font = { family: "Be Vietnam Pro, sans-serif", size: 12 };
  const baseOpts = { responsive: true, maintainAspectRatio: false, plugins: { legend: { display: false } } };

  drawChart("chartTimeline", {
    type: "bar",
    data: {
      labels: (s.postsByDay || []).map((x) => x.label),
      datasets: [{ label: "Bài đăng", data: (s.postsByDay || []).map((x) => x.count), backgroundColor: "#0b3b24", borderRadius: 4 }],
    },
    options: { ...baseOpts, scales: { y: { beginAtZero: true, ticks: { precision: 0, font } }, x: { ticks: { font } } } },
  });

  drawChart("chartStatus", {
    type: "doughnut",
    data: {
      labels: ["Đang mở", "Đã hoàn tất", "Đang bị ẩn"],
      datasets: [{
        data: [s.openPosts, s.resolvedPosts, s.hiddenPosts],
        backgroundColor: ["#2563eb", "#16a34a", "#b42318"],
        borderWidth: 1,
      }],
    },
    options: { responsive: true, maintainAspectRatio: false, plugins: { legend: { position: "bottom", labels: { font } } } },
  });

  drawChart("chartAreas", {
    type: "bar",
    data: {
      labels: (s.topAreas || []).map((x) => x.label),
      datasets: [{ label: "Số tin", data: (s.topAreas || []).map((x) => x.count), backgroundColor: "#0f5132", borderRadius: 4 }],
    },
    options: { ...baseOpts, indexAxis: "y", scales: { x: { beginAtZero: true, ticks: { precision: 0, font } }, y: { ticks: { font } } } },
  });

  drawChart("chartCategories", {
    type: "bar",
    data: {
      labels: (s.topCategories || []).map((x) => x.label),
      datasets: [{ label: "Số tin", data: (s.topCategories || []).map((x) => x.count), backgroundColor: "#d97706", borderRadius: 4 }],
    },
    options: { ...baseOpts, scales: { y: { beginAtZero: true, ticks: { precision: 0, font } }, x: { ticks: { font } } } },
  });
}

function renderReports() {
  const items = state.reports.filter((r) => queryMatch([r.reportId, r.postId, r.reason, r.description, r.post?.title]));
  if (!items.length) return reportsBody.replaceChildren(emptyRow(4, "Không có báo cáo phù hợp."));
  reportsBody.replaceChildren(...items.map((r) => {
    const tr = document.createElement("tr");
    const tdStatus = el("td"), tdPost = el("td"), tdDesc = el("td"), tdAct = el("td");

    tdStatus.append(el("span", r.status === "PENDING" ? "tag tag-warn" : "tag tag-ok", r.status));
    const postWrap = el("div", "post-cell");
    const thumb = postThumb(r.post?.imageUrl, r.post?.title);
    if (thumb) postWrap.append(thumb);
    const postText = el("div", "post-cell-text");
    postText.append(
      el("div", "cell-title", r.post ? r.post.title : `Bài viết #${r.postId}`),
      el("div", "cell-sub mono", `ID: ${r.reportId}`),
      el("div", "cell-sub", `Lý do báo cáo: ${r.reason}${r.post ? ` | ${pTypeLabel(r.post.type)} (${r.post.moderationStatus})` : ""}`)
    );
    postWrap.append(postText);
    tdPost.append(postWrap);

    if (r.description) tdDesc.append(el("div", "callout", `Mô tả: ${r.description}`));
    if (r.publicNote) tdDesc.append(el("div", "callout", `Xử lý: ${r.publicNote}`));
    if (!tdDesc.childNodes.length) tdDesc.append(el("span", "cell-sub", "Không có mô tả thêm"));

    const actions = el("div", "actions");
    if (r.post && r.post.moderationStatus !== "HIDDEN") {
      const b = el("button", "btn btn-danger btn-sm", "Ẩn bài viết");
      b.onclick = () => openModal({
        title: "Ẩn bài viết vi phạm",
        desc: `Bài "${r.post.title}" sẽ chuyển sang HIDDEN (chủ bài thấy lý do và không tự khôi phục được).`,
        requireReason: true, confirmLabel: "Ẩn bài viết",
        onConfirm: async ({ reason, note }) => {
          await apiFetch(`/api/v1/admin/reports/${encodeURIComponent(r.reportId)}`, {
            method: "PATCH", body: JSON.stringify({ resolution: "HIDE_POST", reason, internalNote: note || null }),
          });
          showToast("Đã ẩn bài viết và chốt báo cáo.");
          await Promise.all([loadStats(), loadReports(), loadPosts()]);
        },
      });
      actions.append(b);
    }
    if (r.status === "PENDING") {
      const b = el("button", "btn btn-outline btn-sm", "Đóng báo cáo");
      b.onclick = () => openModal({
        title: "Đóng báo cáo không vi phạm",
        desc: `Đóng báo cáo #${r.reportId} và giữ nguyên bài đăng.`,
        requireReason: false, confirmLabel: "Đóng báo cáo",
        onConfirm: async ({ reason, note }) => {
          await apiFetch(`/api/v1/admin/reports/${encodeURIComponent(r.reportId)}`, {
            method: "PATCH", body: JSON.stringify({ resolution: "DISMISS", reason: reason || null, internalNote: note || null }),
          });
          showToast("Đã đóng báo cáo.");
          await Promise.all([loadStats(), loadReports()]);
        },
      });
      actions.append(b);
    }
    tdAct.append(actions);
    tr.append(tdStatus, tdPost, tdDesc, tdAct);
    return tr;
  }));
}

const pTypeLabel = (t) => (t === "FOUND" ? "Nhặt được" : "Mất đồ");

function renderPosts() {
  const items = state.posts.filter((p) => queryMatch([p.postId, p.title, p.authorName, p.authorId, p.moderationReason]));
  if (!items.length) return postsBody.replaceChildren(emptyRow(5, "Không có bài đăng phù hợp."));
  postsBody.replaceChildren(...items.map((p) => {
    const tr = document.createElement("tr");
    const tdStatus = el("td"), tdTitle = el("td"), tdAuthor = el("td"), tdMod = el("td"), tdAct = el("td");
    const isVisible = p.moderationStatus === "VISIBLE";

    tdStatus.append(el("span", isVisible ? "tag tag-ok" : "tag tag-danger", p.moderationStatus));
    const titleWrap = el("div", "post-cell");
    const thumb = postThumb(p.imageUrl, p.title);
    if (thumb) titleWrap.append(thumb);
    const titleText = el("div", "post-cell-text");
    titleText.append(el("div", "cell-title", p.title), el("div", "cell-sub mono", p.postId));
    titleWrap.append(titleText);
    tdTitle.append(titleWrap);
    tdAuthor.append(el("div", "", p.authorName || p.authorId), el("div", "cell-sub", `${pTypeLabel(p.type)} | ${p.status} | v${p.version}`));

    if (p.moderationReason) tdMod.append(el("div", "callout callout-danger", `Lý do ẩn: ${p.moderationReason}`));
    if (p.internalNote) tdMod.append(el("div", "callout", `Nội bộ: ${p.internalNote}`));
    if (!tdMod.childNodes.length) tdMod.append(el("span", "cell-sub", "Chưa có ghi chú"));

    const btn = el("button", isVisible ? "btn btn-danger btn-sm" : "btn btn-primary btn-sm", isVisible ? "Ẩn bài" : "Khôi phục");
    btn.onclick = () => openModal({
      title: isVisible ? "Ẩn bài đăng" : "Khôi phục hiển thị",
      desc: isVisible ? `Nhập lý do công khai để chủ bài "${p.title}" nhìn thấy.` : `Khôi phục "${p.title}" về VISIBLE và đồng bộ tìm kiếm/ghép cặp.`,
      requireReason: isVisible, showReason: isVisible, confirmLabel: isVisible ? "Ẩn bài" : "Khôi phục",
      onConfirm: async ({ reason, note }) => {
        await apiFetch(`/api/v1/admin/posts/${encodeURIComponent(p.postId)}/moderate`, {
          method: "PATCH", body: JSON.stringify({ action: isVisible ? "HIDE" : "RESTORE", reason: isVisible ? reason : null, internalNote: note || null }),
        });
        showToast(isVisible ? "Đã ẩn bài và đồng bộ AI." : "Đã khôi phục bài đăng.");
        await Promise.all([loadStats(), loadPosts()]);
      },
    });
    tdAct.append(btn);
    tr.append(tdStatus, tdTitle, tdAuthor, tdMod, tdAct);
    return tr;
  }));
}

function renderUsers() {
  const items = state.users.filter((u) => queryMatch([u.uid, u.email, u.displayName, u.accountState]));
  if (!items.length) return usersBody.replaceChildren(emptyRow(5, "Không có tài khoản sinh viên phù hợp."));
  usersBody.replaceChildren(...items.map((u) => {
    const tr = document.createElement("tr");
    const tdSt = el("td"), tdUser = el("td"), tdPosts = el("td"), tdAuth = el("td"), tdAct = el("td");

    const statusTag = u.disabled
      ? el("span", "tag tag-danger", "ĐÃ KHÓA")
      : u.accountState !== "ACTIVE"
        ? el("span", "tag tag-warn", u.accountState)
        : el("span", "tag tag-ok", "HOẠT ĐỘNG");
    tdSt.append(statusTag);
    tdUser.append(
      el("div", "cell-title", u.email || "(Chưa có email)"),
      el("div", "cell-sub", u.displayName || "Chưa đặt tên"),
      el("div", "cell-sub mono", u.uid)
    );
    tdPosts.append(el("div", "mono", `${u.postCount} bài`), el("div", "cell-sub", `Đang ẩn: ${u.hiddenPostCount}`));
    tdAuth.append(
      el("span", u.emailVerified ? "tag tag-ok" : "tag", u.emailVerified ? "Đã xác thực email" : "Chưa xác thực"),
      el("div", "cell-sub", u.isAdmin ? "Quyền: Admin" : "Quyền: Sinh viên")
    );

    if (u.isAdmin) {
      tdAct.append(el("span", "cell-sub", "Tài khoản quản trị"));
    } else {
      const btn = el("button", u.disabled ? "btn btn-primary btn-sm" : "btn btn-danger btn-sm", u.disabled ? "Mở khóa" : "Khóa tài khoản");
      btn.onclick = () => openModal({
        title: u.disabled ? "Mở khóa tài khoản" : "Khóa tài khoản sinh viên",
        desc: u.disabled ? `Cho phép ${u.email || u.uid} đăng nhập lại.` : `Vô hiệu hóa và thu hồi phiên đăng nhập của ${u.email || u.uid}.`,
        requireReason: false, showReason: false, showNote: false,
        confirmLabel: u.disabled ? "Mở khóa" : "Khóa tài khoản",
        onConfirm: async () => {
          await apiFetch(`/api/v1/admin/users/${encodeURIComponent(u.uid)}/status`, {
            method: "PATCH", body: JSON.stringify({ disabled: !u.disabled }),
          });
          showToast(u.disabled ? "Đã mở khóa tài khoản." : "Đã khóa tài khoản.");
          await Promise.all([loadStats(), loadUsers()]);
        },
      });
      tdAct.append(btn);
    }
    tr.append(tdSt, tdUser, tdPosts, tdAuth, tdAct);
    return tr;
  }));
}

function renderLegacy() {
  const items = state.legacy.filter((it) => queryMatch([it.uid, it.postId, it.imageUrl, it.note]));
  if (!items.length) return legacyBody.replaceChildren(emptyRow(4, "Không có URL ảnh cũ nào cần đối soát."));
  legacyBody.replaceChildren(...items.map((it) => {
    const tr = document.createElement("tr");
    const tdStatus = el("td"), tdUrl = el("td"), tdNote = el("td"), tdAct = el("td");

    tdStatus.append(el("span", it.status === "PENDING" ? "tag tag-warn" : "tag tag-ok", it.status));
    tdUrl.append(el("div", "cell-title mono", it.imageUrl), el("div", "cell-sub mono", `UID: ${it.uid} | Post: ${it.postId}`));
    tdNote.append(it.note ? el("div", "callout", it.note) : el("span", "cell-sub", "Chưa có ghi chú"));

    const actions = el("div", "actions");
    [["REVIEWED", "Đã kiểm tra", "btn-outline"], ["DELETED", "Đã xóa Cloudinary", "btn-primary"], ["IGNORED", "Bỏ qua", "btn-outline"]].forEach(([st, label, cls]) => {
      if (it.status === st) return;
      const b = el("button", `btn btn-sm ${cls}`, label);
      b.onclick = async () => {
        try {
          await apiFetch(`/api/v1/admin/legacy-media/${encodeURIComponent(it.auditId)}`, { method: "PATCH", body: JSON.stringify({ status: st }) });
          showToast(`Đã cập nhật trạng thái: ${st}`);
          await Promise.all([loadStats(), loadLegacyMedia()]);
        } catch (err) {
          showToast(err.message);
        }
      };
      actions.append(b);
    });
    tdAct.append(actions);
    tr.append(tdStatus, tdUrl, tdNote, tdAct);
    return tr;
  }));
}

async function loadStats() {
  try {
    const s = await apiFetch("/api/v1/admin/stats");
    state.stats = s;
    $("statPendingReports").textContent = s.pendingReports;
    $("statHiddenPosts").textContent = s.hiddenPosts;
    $("statPendingLegacy").textContent = s.pendingLegacyMedia;
    renderOverview();
  } catch (err) {
    $("overviewKpis").replaceChildren(el("p", "error-banner", err.message));
  }
}

async function loadReports() {
  reportsBody.replaceChildren(emptyRow(4, "Đang tải danh sách báo cáo..."));
  try {
    const { items = [] } = await apiFetch(`/api/v1/admin/reports?status=${encodeURIComponent($("reportFilter").value)}`);
    state.reports = items;
    $("countReports").textContent = items.length;
    renderReports();
  } catch (err) {
    reportsBody.replaceChildren(emptyRow(4, err.message));
  }
}

async function loadPosts() {
  postsBody.replaceChildren(emptyRow(5, "Đang tải danh sách bài đăng..."));
  try {
    const q = $("postFilter").value ? `?moderationStatus=${encodeURIComponent($("postFilter").value)}` : "";
    const { items = [] } = await apiFetch(`/api/v1/admin/posts${q}`);
    state.posts = items;
    $("countPosts").textContent = items.length;
    renderPosts();
  } catch (err) {
    postsBody.replaceChildren(emptyRow(5, err.message));
  }
}

async function loadUsers() {
  usersBody.replaceChildren(emptyRow(5, "Đang tải danh sách sinh viên..."));
  try {
    const { items = [] } = await apiFetch(`/api/v1/admin/users?status=${encodeURIComponent($("userFilter").value)}`);
    state.users = items;
    $("countUsers").textContent = items.length;
    renderUsers();
  } catch (err) {
    usersBody.replaceChildren(emptyRow(5, err.message));
  }
}

async function loadLegacyMedia() {
  legacyBody.replaceChildren(emptyRow(4, "Đang tải danh sách ảnh cũ..."));
  try {
    const { items = [] } = await apiFetch(`/api/v1/admin/legacy-media?status=${encodeURIComponent($("legacyFilter").value)}`);
    state.legacy = items;
    $("countLegacy").textContent = items.length;
    renderLegacy();
  } catch (err) {
    legacyBody.replaceChildren(emptyRow(4, err.message));
  }
}

document.querySelectorAll(".nav-item").forEach((btn) => {
  btn.onclick = () => {
    state.tab = btn.dataset.tab;
    document.querySelectorAll(".nav-item").forEach((b) => b.classList.toggle("active", b === btn));
    const [title, desc, filterId] = TAB_META[state.tab];
    $("viewTitle").textContent = title;
    $("viewDesc").textContent = desc;
    $("searchInput").classList.toggle("hidden", state.tab === "overview");
    ["overview", "reports", "posts", "users", "legacy"].forEach((t) => $(`tab-${t}`).classList.toggle("hidden", t !== state.tab));
    ["reportFilter", "postFilter", "userFilter", "legacyFilter"].forEach((f) => $(f).classList.toggle("hidden", f !== filterId));
  };
});

$("searchInput").oninput = () => ({ reports: renderReports, posts: renderPosts, users: renderUsers, legacy: renderLegacy }[state.tab]?.());
$("reportFilter").onchange = loadReports;
$("postFilter").onchange = loadPosts;
$("userFilter").onchange = loadUsers;
$("legacyFilter").onchange = loadLegacyMedia;
$("refreshBtn").onclick = () => ({ overview: loadStats, reports: loadReports, posts: loadPosts, users: loadUsers, legacy: loadLegacyMedia }[state.tab]());
$("logoutBtn").onclick = () => signOut(auth);

$("loginForm").onsubmit = async (e) => {
  e.preventDefault();
  loginError.classList.add("hidden");
  const submitBtn = $("loginForm").querySelector('button[type="submit"]');
  const originalText = submitBtn ? submitBtn.textContent : "";
  if (submitBtn) {
    submitBtn.disabled = true;
    submitBtn.textContent = "Đang đăng nhập…";
  }
  try {
    await signInWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passwordInput").value);
  } catch (err) {
    loginError.textContent = err.message || "Đăng nhập thất bại.";
    loginError.classList.remove("hidden");
  } finally {
    if (submitBtn) {
      submitBtn.disabled = false;
      submitBtn.textContent = originalText;
    }
  }
};

onAuthStateChanged(auth, async (user) => {
  if (!user) {
    loginView.classList.remove("hidden");
    dashboardView.classList.add("hidden");
    return;
  }
  const tokenRes = await user.getIdTokenResult(true);
  if (tokenRes.claims?.admin !== true) {
    await signOut(auth);
    loginError.textContent = "Tài khoản này chưa có quyền Admin (custom claim admin=true).";
    return loginError.classList.remove("hidden");
  }
  $("adminEmail").textContent = user.email || user.uid;
  loginView.classList.add("hidden");
  dashboardView.classList.remove("hidden");
  await Promise.all([loadStats(), loadReports(), loadPosts(), loadUsers(), loadLegacyMedia()]);
});
