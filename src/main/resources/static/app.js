/* 旅策 TripWise —— 界面结构照搬 TripStar 风格，对接本项目的 Spring Boot 后端 */
if (typeof marked !== "undefined") marked.setOptions({ breaks: true, gfm: true });
const $ = s => document.querySelector(s);
const $$ = s => [...document.querySelectorAll(s)];
let currentPlan = null, pace = "适中", budgetTier = "舒适", chatHistory = [], progressSource = null;
let pendingExportAfterLogin = false;

const tomorrow = new Date(Date.now() + 86400000);
$("#startDate").min = tomorrow.toISOString().slice(0, 10);
$("#startDate").value = tomorrow.toISOString().slice(0, 10);

const esc = value => { const el = document.createElement("div"); el.textContent = value ?? ""; return el.innerHTML; };
const money = n => "¥ " + Number(n || 0).toLocaleString("zh-CN");
async function api(url, options) {
  const response = await fetch(url, options);
  const data = response.status === 204 ? null : await response.json().catch(() => null);
  if (!response.ok) throw new Error(data?.message || data?.error || "请求失败，请稍后重试");
  return data;
}
function showView(id) {
  $$(".view").forEach(v => v.classList.remove("active"));
  $("#" + id).classList.add("active");
  // 首页（hero + 规划表单 + 历史列表）只在 landing 视图出现，
  // 否则进入结果页时首页 2300px 高的内容会把行程顶到首屏之外。
  const onLanding = id === "landing";
  $("#landing").hidden = !onLanding;
  $("#planner").hidden = !onLanding;
  window.scrollTo({ top: 0, behavior: "instant" });
  $(".topbar").style.display = id === "loading" ? "none" : "flex";
}
function toast(text) { const el = $("#toast"); el.textContent = text; el.classList.add("show"); setTimeout(() => el.classList.remove("show"), 3500); }

/* ---------- 用户认证 ---------- */
let currentUser = null;
async function checkAuth() {
  try { currentUser = await api("/api/auth/me"); } catch (_) { currentUser = null; }
  renderAuthArea();
  renderHistoryAccess();
}
function renderAuthArea() {
  const area = $("#auth-area");
  if (!area) return;
  if (currentUser && currentUser.username !== "guest") {
    area.innerHTML = `<div class="auth-user"><span>你好，${esc(currentUser.username)}</span><button class="auth-btn ghost-sm" id="auth-logout">退出</button></div>`;
    $("#auth-logout").onclick = async () => {
      try { await api("/api/auth/logout", { method: "POST" }); currentUser = null; renderAuthArea(); renderHistoryAccess(); await loadHistory(); toast("已退出登录"); }
      catch (e) { toast(e.message); }
    };
  } else {
    area.innerHTML = `<button class="auth-btn ghost" id="auth-login">登录</button><button class="auth-btn primary-sm" id="auth-register">注册</button>`;
    bindAuthButtons();
  }
}
function needLogin() {
  if (!currentUser || currentUser.username === "guest") {
    toast("请先登录账号后再使用此功能");
    openAuthModal("login");
    return false;
  }
  return true;
}
function bindAuthButtons() {
  const loginBtn = $("#auth-login"), registerBtn = $("#auth-register");
  if (loginBtn) loginBtn.onclick = () => openAuthModal("login");
  if (registerBtn) registerBtn.onclick = () => openAuthModal("register");
}
let authMode = "login";
function openAuthModal(mode) {
  authMode = mode;
  const modal = $("#auth-modal");
  modal.hidden = false;
  document.body.style.overflow = "hidden";
  switchAuthMode(mode);
  $("#auth-error").hidden = true;
  $("#auth-username").value = "";
  $("#auth-password").value = "";
  setTimeout(() => $("#auth-username").focus(), 50);
}
function closeAuthModal() {
  $("#auth-modal").hidden = true;
  document.body.style.overflow = "";
  pendingExportAfterLogin = false;
}
function switchAuthMode(mode) {
  authMode = mode;
  $$("#auth-modal .auth-tab").forEach(t => t.classList.toggle("active", t.dataset.tab === mode));
  $("#auth-title").textContent = mode === "login" ? "登录" : "注册";
  $("#auth-submit").childNodes[0].textContent = mode === "login" ? "登录 " : "注册 ";
}
$("#auth-close").onclick = closeAuthModal;
$("#auth-cancel").onclick = closeAuthModal;
$("#auth-modal").onclick = e => { if (e.target.id === "auth-modal") closeAuthModal(); };
document.addEventListener("keydown", e => { if (e.key === "Escape" && !$("#auth-modal").hidden) closeAuthModal(); });
$$("#auth-modal .auth-tab").forEach(t => t.onclick = () => switchAuthMode(t.dataset.tab));
$("#auth-form").onsubmit = async event => {
  event.preventDefault();
  const username = $("#auth-username").value.trim();
  const password = $("#auth-password").value;
  const errorEl = $("#auth-error");
  const submit = $("#auth-submit");
  errorEl.hidden = true;
  try {
    const endpoint = authMode === "login" ? "/api/auth/login" : "/api/auth/register";
    const resumeExport = pendingExportAfterLogin;
    currentUser = await api(endpoint, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ username, password }) });
    renderAuthArea();
    renderHistoryAccess();
    closeAuthModal();
    await loadHistory();
    if (resumeExport && currentPlan?.id) {
      toast("登录成功，攻略已存入你的最近行程，请选择导出格式");
      exportMenu.hidden = false;
    } else {
      toast(authMode === "login" ? "登录成功" : "注册成功，欢迎加入");
    }
  } catch (error) {
    errorEl.textContent = error.message;
    errorEl.hidden = false;
  } finally { submit.disabled = false; }
};
checkAuth();

function renderHistoryAccess() {
  const block = $("#history-block");
  if (!block) return;
  if (!currentUser || currentUser.username === "guest") {
    block.dataset.guest = "1";
  } else {
    delete block.dataset.guest;
  }
}

$$("[data-scroll]").forEach(b => b.onclick = () => $("#" + b.dataset.scroll).scrollIntoView({ behavior: "smooth" }));
$$("[data-action='home']").forEach(b => b.onclick = () => { showView("landing"); setTimeout(() => $("#planner").scrollIntoView(), 50); });
$$("[data-action='history']").forEach(b => b.onclick = () => {
  if (!currentUser || currentUser.username === "guest") {
    toast("登录后可查看你的历史行程");
    openAuthModal("login");
    return;
  }
  showView("landing");
  setTimeout(() => $("#history-block").scrollIntoView({ behavior: "smooth" }), 50);
});
$$("[data-step]").forEach(b => b.onclick = () => { const input = $("#travelDays"); input.value = Math.max(1, Math.min(10, +input.value + +b.dataset.step)); $("#days-output").textContent = input.value + " 天"; });
$$("[data-travelers]").forEach(b => b.onclick = () => { const input = $("#travelers"); input.value = Math.max(1, Math.min(20, +input.value + +b.dataset.travelers)); $("#travelers-output").textContent = input.value + " 人"; });
$$("#pace button").forEach(b => b.onclick = () => { $$("#pace button").forEach(x => x.classList.remove("selected")); b.classList.add("selected"); pace = b.dataset.pace; });
$$("#budget button").forEach(b => b.onclick = () => { $$("#budget button").forEach(x => x.classList.remove("selected")); b.classList.add("selected"); budgetTier = b.dataset.budget; });
$$("[data-jump]").forEach(b => b.onclick = () => $("#" + b.dataset.jump).scrollIntoView({ behavior: "smooth" }));

/* ---------- 生成行程：先开 SSE 进度，再发起同步生成 ---------- */
$("#trip-form").onsubmit = async event => {
  event.preventDefault();
  const submit = $(".submit"); submit.disabled = true;
  const payload = {
    destination: $("#destination").value.trim(),
    startDate: $("#startDate").value,
    days: +$("#travelDays").value,
    travelers: +$("#travelers").value,
    pace,
    accommodationPref: $("#accommodation").value,
    budgetTier,
    interests: $$("#preferences input:checked").map(x => x.value),
    arrivalTransport: $("#arrivalTransport").value,
    localTransport: $("#localTransport").value,
    requirements: $("#requirements").value.trim()
  };
  try {
    const task = await api("/api/plans/progress/new");
    progressSource = new EventSource(`/api/plans/progress/${task.taskId}`);
    progressSource.addEventListener("progress", e => {
      try {
        const p = JSON.parse(e.data);
        if (p.message) $("#progress-message").textContent = p.message;
        if (p.progress != null) { $("#progress-value").textContent = p.progress + "%"; $("#progress-bar").style.width = p.progress + "%"; }
      } catch (_) { /* 忽略心跳等非 JSON 数据 */ }
    });
    showView("loading");
    const detail = await api(`/api/plans?taskId=${task.taskId}`, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(payload) });
    stopProgress();
    currentPlan = detail;
    renderPlan(detail);
    showView("result");
    loadHistory();
  } catch (error) {
    stopProgress();
    toast(error.message);
    showView("landing");
  } finally { submit.disabled = false; }
};
function stopProgress() { if (progressSource) { progressSource.close(); progressSource = null; } $("#progress-bar").style.width = "5%"; }

/* ---------- 行程渲染（TripStar 结构 + 本项目数据） ---------- */
const MODE_ICON = { "步行": "🚶", "公交/地铁": "🚇", "打车/驾车": "🚕" };
const photoUrl = u => `/api/photos?u=${encodeURIComponent(u)}`;
const navUrl = a => `https://uri.amap.com/marker?position=${a.longitude},${a.latitude}&name=${encodeURIComponent(a.placeName || "")}`;

function weatherText(w) { return w ? `${w.dayWeather || ""}${w.nightWeather ? "/" + w.nightWeather : ""} ${w.minTemperature}-${w.maxTemperature}℃` : "天气待定"; }

function transportLeg(t) {
  if (!t) return "";
  const icon = MODE_ICON[t.mode] || "🧭";
  const hasDistance = /\d+(\.\d+)?\s*(公里|米)/.test(t.description || "");
  const distance = t.distanceMeters > 0 && !hasDistance ? ` · ${(t.distanceMeters / 1000).toFixed(1)}公里` : "";
  const cost = t.costMax > t.costMin ? `<em>约 ¥${t.costMin}-${t.costMax}</em>`
    : t.estimatedCost ? `<em>约 ¥${t.estimatedCost}</em>`
    : (t.costMin === 0 && t.mode === "步行" ? "<em>免费</em>" : "");
  return `<div class="transport-leg"><b>${icon} ${esc(t.mode)}</b><span>${esc(t.description)}${distance}</span>${cost}</div>`;
}

function stayNavUrl(hotel) {
  return `https://uri.amap.com/marker?position=${hotel.longitude},${hotel.latitude}&name=${encodeURIComponent(hotel.name || "")}`;
}
function priceLine(hotel) {
  return hotel.pricePerNight > 0
    ? `参考房价 ${money(hotel.pricePerNight)}/晚${hotel.priceEstimated ? "（AI 估算）" : ""}`
    : "房价暂无参考数据，请以酒店渠道报价为准";
}
/* 每日酒店卡：每天时间轴的第一项；最后一天沿用前一晚的酒店并标注「今日退房」 */
function stayCardHtml(hotel) {
  const img = hotel.photoUrl
    ? `<img src="${photoUrl(hotel.photoUrl)}" alt="${esc(hotel.name)}" onerror="this.hidden=true"><b class="stay-rating">${hotel.rating ? "★ " + esc(hotel.rating) : ""}</b>`
    : `<div class="stay-placeholder">⌖</div>`;
  const checkout = /退房/.test(hotel.note || "");
  return `<article class="stay-card day-stay"><div class="stay-photo">${img}</div><div class="stay-info">
    <p class="eyebrow">${checkout ? "昨晚入住 · 今日退房" : "今晚入住"}</p><h3>${esc(hotel.name)}</h3>
    <p class="stay-note">${esc(hotel.note || "")}</p>
    ${hotel.address ? `<p class="stay-address">⌖ 地址：${esc(hotel.address)}</p>` : ""}
    <p class="stay-price">${priceLine(hotel)}</p>
    <a class="nav-link" href="${stayNavUrl(hotel)}" target="_blank" rel="noopener noreferrer">在高德地图中查看 →</a></div></article>`;
}

function renderAccommodation(hotel, nights) {
  const section = $("#stay");
  if (!section) return;
  if (!hotel) { section.hidden = true; return; }
  section.hidden = false;
  const img = $("#stay-img");
  if (hotel.photoUrl) {
    img.src = photoUrl(hotel.photoUrl);
    img.hidden = false;
  } else {
    img.removeAttribute("src");
    img.hidden = true;
  }
  $("#stay-rating").textContent = hotel.rating ? "★ " + hotel.rating : "";
  $("#stay-name").textContent = hotel.name || "";
  $("#stay-note").textContent = hotel.note || "";
  $("#stay-address").textContent = hotel.address ? "⌖ 地址：" + hotel.address : "";
  $("#stay-price").textContent = hotel.pricePerNight > 0
    ? `参考房价 ${money(hotel.pricePerNight)}/晚${hotel.priceEstimated ? "（AI 估算）" : ""}${nights > 0 ? ` · 行程共 ${nights} 晚` : " · 当日往返未计入预算"}`
    : "房价暂无参考数据，请以酒店渠道报价为准";
  $("#stay-link").href = stayNavUrl(hotel);
}

function spotCard(a, index) {
  const img = a.photoUrl
    ? `<img src="${photoUrl(a.photoUrl)}" alt="${esc(a.placeName)}" onerror="this.hidden=true"><span class="source-tag">图片来源：高德地图</span>`
    : `<div class="spot-placeholder">⌖<small>暂无高德实景图</small></div>`;
  return `<article class="spot-card"><header class="spot-card-title">${esc(a.placeName)}</header>
    <div class="spot-photo">${img}${index ? `<b class="spot-index">${index}</b>` : ""}</div>
    <div class="spot-info"><small>${esc(a.type)}${a.estimatedCost ? " · 约 ¥" + a.estimatedCost + "/人" : ""}</small>
    <p class="spot-address">⌖ 地址：${esc(a.address || "地址暂无")}</p>
    ${a.reason ? `<p>${esc(a.reason)}</p>` : ""}
    ${a.tips ? `<p class="tip">◇ ${esc(a.tips)}</p>` : ""}
    <a class="nav-link" href="${navUrl(a)}" target="_blank" rel="noopener noreferrer">在高德地图中查看 →</a></div></article>`;
}

function renderPlan(detail) {
  const plan = detail.plan, request = detail.request || {};
  chatHistory = [];
  $("#chat-messages").innerHTML = '<p class="bot">计划已经准备好了。想调整预算、节奏，或者问问下雨天怎么安排？</p>';
  const endDate = request.startDate ? new Date(new Date(request.startDate).getTime() + ((plan.days.length - 1) * 86400000)).toISOString().slice(0, 10) : "";
  $("#result-city").textContent = request.destination || plan.title || "旅程";
  $("#result-meta").textContent = `${request.startDate || ""} — ${endDate} · ${plan.days.length} 天${request.travelers ? " · " + request.travelers + " 人同行" : ""}${request.pace ? " · " + request.pace + "节奏" : ""}`;
  $("#result-summary").textContent = plan.summary || "";

  let transport = 0, food = 0, tickets = 0;
  plan.days.forEach(day => (day.activities || []).forEach(a => {
    if (a.transportFromPrevious) transport += a.transportFromPrevious.estimatedCost || 0;
    // AI 生成的餐饮类型是 早餐/午餐/晚餐（偶尔 餐饮/下午茶/夜宵/美食），统一按名称归类
    if (/餐|下午茶|夜宵|美食/.test(a.type || "")) food += a.estimatedCost || 0; else tickets += a.estimatedCost || 0;
  }));
  const hotel = plan.accommodation || null;
  // 住宿按「每天一晚」统计：每天安排了酒店就计一晚（含返程退房日），与每日酒店卡数量一致
  const hasDailyHotel = plan.days.some(d => d.accommodation);
  let nights = 0, lodging = 0;
  if (hasDailyHotel) {
    plan.days.forEach(d => { if (d.accommodation) { nights++; lodging += d.accommodation.pricePerNight || 0; } });
  } else if (hotel) { nights = Math.max(0, plan.days.length - 1); lodging = nights * (hotel.pricePerNight || 0); }
  const cats = [["交通", transport], ["游玩·门票", tickets], ["餐饮", food]];
  if (lodging > 0) cats.push([`住宿·${nights}晚`, lodging]);
  const catSum = cats.reduce((s, c) => s + c[1], 0);
  const denom = catSum > 0 ? catSum : (plan.estimatedTotalCost || 1);
  const catIcon = name => ({ "交": "➤", "游": "◈", "餐": "♨", "住": "⌂" }[name[0]] || "◈");
  $("#budget-details").innerHTML = cats.map(x => {
    const pct = Math.max(4, Math.round(x[1] / denom * 100));
    return `<div class="budget-row"><span class="b-ico">${catIcon(x[0])}</span><span class="b-name">${x[0]}</span><span class="b-bar"><span class="b-track"><i style="width:${pct}%"></i></span><small>占比 ${pct}%</small></span><em>${money(x[1])}</em></div>`;
  }).join("");
  const shownTotal = catSum > 0 ? catSum : plan.estimatedTotalCost;
  $("#budget-total").textContent = money(shownTotal);
  const perEl = $("#budget-per");
  if (perEl) perEl.textContent = `人均约 ${money(request.travelers ? Math.round(shownTotal / request.travelers) : shownTotal)}${request.travelers ? " · " + request.travelers + " 人同行" : ""}`;
  // 逐日住宿卡已展示在每天行程里，旧计划（只有整体住宿）才显示单独的住宿卡片
  renderAccommodation(hasDailyHotel ? null : hotel, nights);
  const navStay = $("#nav-stay");
  if (navStay) {
    navStay.hidden = !(hasDailyHotel || hotel);
    navStay.onclick = () => (document.querySelector(".day-stay") || $("#stay")).scrollIntoView({ behavior: "smooth" });
  }

  $("#day-nav").innerHTML = plan.days.map(d => `<button data-day="day-${d.day}">Day ${String(d.day).padStart(2, "0")} · ${esc((d.theme || "").split("·")[0].trim())}</button>`).join("");
  $("#day-nav").onclick = e => { if (e.target.dataset.day) $("#" + e.target.dataset.day).scrollIntoView({ behavior: "smooth" }); };

  $("#days-container").innerHTML = plan.days.map(day => {
    let index = 0;
    const isMeal = a => /餐|下午茶|夜宵|美食/.test(a.type || "");
    // 三餐统一叫 早餐/午餐/晚餐（AI 偶尔写成 餐饮/美食），保证每天标签一致
    const mealLabel = a => {
      const type = a.type || "";
      if (/早/.test(type)) return "早餐";
      if (/晚|夜宵/.test(type)) return "晚餐";
      if (/午/.test(type)) return "午餐";
      const hour = parseInt((a.startTime || "09:00").split(":")[0], 10);
      return hour < 11 ? "早餐" : hour < 16 ? "午餐" : "晚餐";
    };
    const flow = (day.activities || []).map(a => {
      const meal = isMeal(a);
      const label = meal ? esc(mealLabel(a)) : "景点 " + (++index);
      return `<div class="flow-item${meal ? " meal-flow" : ""}"><div class="flow-label">${label}</div><div class="flow-body">${a.transportFromPrevious ? transportLeg(a.transportFromPrevious) : ""}${spotCard(a, meal ? null : index)}</div></div>`;
    }).join("");
    // 每天固定顺序：酒店 → 早餐 → 景点 1 → 午餐 → 景点 2 → 晚餐
    const stay = day.accommodation ? `<div class="flow-item stay-flow"><div class="flow-label">酒店</div><div class="flow-body">${stayCardHtml(day.accommodation)}</div></div>` : "";
    // 每日速览卡：只统计当天——门票餐饮（dailyCost）+ 当天交通 + 当晚住宿
    const dayLodging = day.accommodation ? (day.accommodation.pricePerNight || 0) : 0;
    const dayTransport = (day.activities || []).reduce((sum, a) => sum + ((a.transportFromPrevious && a.transportFromPrevious.estimatedCost) || 0), 0);
    const daySpots = (day.activities || []).filter(a => !isMeal(a)).length;
    const w = day.weather ? `${day.weather.dayWeather || ""} ${day.weather.minTemperature ?? ""}~${day.weather.maxTemperature ?? ""}℃` : "";
    const dayTotal = (day.dailyCost || 0) + dayTransport + dayLodging;
    const glance = `<div class="day-glance"><small>DAY ${String(day.day).padStart(2, "0")}</small><b>${esc(day.theme || "")}</b><span>${daySpots} 个地点${w ? " · " + esc(w) : ""}${dayTransport ? ` · 交通 ${money(dayTransport)}` : ""}${dayLodging ? ` · 住宿 ${money(dayLodging)}` : ""}</span><em>当日约 ${money(dayTotal)}</em></div>`;
    return `${glance}${dayMapHtml(day)}<section class="day-section" id="day-${day.day}"><header class="day-header"><span class="day-number">${String(day.day).padStart(2, "0")}</span>
      <div><p>DAY ${day.day} · ${esc(day.date || "")}</p><h2>${esc(day.theme || "")}</h2></div>
      <span class="weather">☼ ${esc(weatherText(day.weather))}</span></header>
      <h3 class="itinerary-heading">当日安排</h3>
      <div class="day-flow">${stay}${flow}</div></section>`;
  }).join("");

  $("#tips-list").innerHTML = (plan.notes || []).map((x, i) => `<div class="tip-item"><b>${String(i + 1).padStart(2, "0")}</b>${esc(x)}</div>`).join("");
}

/* 每日小地图：只画当天的点位（酒店 ⌂ 单独标出），附当天图例；无坐标时返回空 */
function dayMapHtml(day) {
  const acts = (day.activities || []).map(a => ({ ...a, lng: parseFloat(a.longitude), lat: parseFloat(a.latitude) }))
    .filter(p => Number.isFinite(p.lng) && Number.isFinite(p.lat));
  const h = day.accommodation;
  const hotels = h && Number.isFinite(parseFloat(h.longitude)) && Number.isFinite(parseFloat(h.latitude))
    ? [{ ...h, lng: parseFloat(h.longitude), lat: parseFloat(h.latitude) }] : [];
  if (!acts.length && !hotels.length) return "";
  const points = [...acts, ...hotels];
  const lngs = points.map(p => p.lng), lats = points.map(p => p.lat);
  const minLng = Math.min(...lngs), maxLng = Math.max(...lngs), minLat = Math.min(...lats), maxLat = Math.max(...lats);
  // 留足边距，保证标记圆点完整落在面板内
  const project = p => ({ x: 10 + 80 * (p.lng - minLng) / (maxLng - minLng || 1), y: 14 + 66 * (maxLat - p.lat) / (maxLat - minLat || 1) });
  // 防重叠：新点位与已放置点位过近时向下错开，确保每个标记都能看清
  const placed = [];
  const settle = pt => {
    let { x, y } = pt;
    for (let guard = 0; guard < 14; guard++) {
      const clash = placed.some(q => Math.abs(q.x - x) < 6.5 && Math.abs(q.y - y) < 9);
      if (!clash) break;
      y += 9;
      if (y > 82) { y = 14; x += 7; if (x > 90) x = 10; }
    }
    placed.push({ x, y });
    return { ...pt, x, y };
  };
  const aPts = acts.map(p => settle({ ...p, ...project(p) }));
  const hPts = hotels.map(p => settle({ ...p, ...project(p) }));
  const lines = aPts.slice(1).map((p, i) => {
    const a = aPts[i], dx = p.x - a.x, dy = p.y - a.y, length = Math.sqrt(dx * dx + dy * dy), angle = Math.atan2(dy, dx) * 180 / Math.PI;
    return `<i class="map-route" style="left:${a.x}%;top:${a.y}%;width:${length}%;transform:rotate(${angle}deg)"></i>`;
  }).join("");
  const inner = lines
    + aPts.map((p, i) => `<a class="map-point" style="left:${p.x}%;top:${p.y}%" href="${navUrl(p)}" target="_blank" rel="noopener" title="${esc(p.placeName)}">${i + 1}</a>`).join("")
    + hPts.map(h => `<a class="map-point hotel" style="left:${h.x}%;top:${h.y}%" href="${navUrl(h)}" target="_blank" rel="noopener" title="住宿：${esc(h.name)}">⌂</a>`).join("");
  const legend = `<div class="map-legend">`
    + aPts.map((p, i) => `<span><i>${i + 1}</i>${esc(p.placeName)}</span>`).join("")
    + hPts.map(h => `<span class="lg-hotel"><i>⌂</i>${esc(h.name)}</span>`).join("")
    + `</div>`;
  return `<div class="map-col"><div class="map-panel day-map"><div class="map-points-layer">${inner}</div><b>${esc(day.date || "")}</b><small>基于高德坐标的相对位置概览</small></div>${legend}</div>`;
}

/* ---------- 最近行程 ---------- */
async function loadHistory() {
  if (!currentUser || currentUser.username === "guest") {
    $("#history-list").innerHTML = '<div class="history-login-prompt"><p class="empty">登录后即可查看你的历史行程，并支持收藏置顶。</p><button onclick="openAuthModal(\'login\')">登录 / 注册</button></div>';
    return;
  }
  try {
    const items = await api("/api/plans");
    // 收藏的行程排在最前，其余按生成时间（后端已按时间倒序）
    const sorted = items.slice().sort((a, b) => (b.favourite ? 1 : 0) - (a.favourite ? 1 : 0));
    $("#history-list").innerHTML = sorted.length ? sorted.map(x => `<article class="history-card${x.favourite ? " is-fav" : ""}" data-id="${esc(x.id)}"><button class="history-card-main"><small>${esc((x.createdAt || "").slice(0, 10))} · ${esc(x.destination || "")}</small><h3>${esc(x.title || x.destination || "旅行计划")}</h3><p>点击查看完整行程</p></button><button class="history-fav${x.favourite ? " on" : ""}" title="${x.favourite ? "取消收藏" : "收藏并置顶"}" aria-pressed="${!!x.favourite}" aria-label="收藏行程">${x.favourite ? "★" : "☆"}</button><button class="history-delete" title="删除行程" aria-label="删除行程">×</button></article>`).join("")
      : '<p class="empty">生成第一份行程后，它会出现在这里。</p>';
    $$(".history-card-main").forEach(b => b.onclick = async () => {
      try { currentPlan = await api(`/api/plans/${b.parentElement.dataset.id}`); renderPlan(currentPlan); showView("result"); }
      catch (error) { toast(error.message); }
    });
    $$(".history-fav").forEach(b => b.onclick = async event => {
      event.stopPropagation();
      if (!needLogin()) return;
      const card = b.parentElement;
      b.disabled = true;
      try {
        const detail = await api(`/api/plans/${card.dataset.id}/favourite`, { method: "POST" });
        await loadHistory();
        toast(detail.favourite ? "已收藏，行程已置顶" : "已取消收藏");
      } catch (error) { toast(error.message); b.disabled = false; }
    });
    $$(".history-delete").forEach(b => b.onclick = async () => {
      if (!needLogin()) return;
      if (!confirm("确定删除这份旅行计划吗？")) return;
      try { await api(`/api/plans/${b.parentElement.dataset.id}`, { method: "DELETE" }); loadHistory(); toast("行程已删除"); }
      catch (error) { toast(error.message); }
    });
  } catch (error) { $("#history-list").innerHTML = '<p class="empty">暂时无法读取历史行程。</p>'; }
}
$("#refresh-history").onclick = loadHistory;
loadHistory();

/* ---------- 行程问答 ---------- */
$("#chat-toggle").onclick = () => $("#chat-panel").classList.add("open");
$("#chat-close").onclick = () => $("#chat-panel").classList.remove("open");
$("#chat-form").onsubmit = async event => {
  event.preventDefault();
  if (!currentPlan?.id) { toast("请先生成或打开一份行程"); return; }
  const input = $("#chat-input"), message = input.value.trim(), button = $("#chat-form button");
  if (!message) return;
  $("#chat-messages").insertAdjacentHTML("beforeend", `<p class="user">${esc(message)}</p>`);
  input.value = ""; button.disabled = true;
  try {
    const data = await api(`/api/plans/${currentPlan.id}/ask`, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ question: message, history: chatHistory.slice(-10) }) });
    chatHistory.push({ role: "user", content: message }, { role: "assistant", content: data.answer });
    chatHistory = chatHistory.slice(-10);
    $("#chat-messages").insertAdjacentHTML("beforeend", `<div class="bot markdown">${marked.parse(data.answer)}</div>`);
  } catch (error) { toast(error.message); }
  finally { button.disabled = false; $("#chat-messages").scrollTop = 99999; }
};

/* ---------- 导出 PDF / PNG 行程单 ---------- */
const exportMenu = $("#export-menu");
$("#export-plan").onclick = (e) => {
  e.stopPropagation();
  if (!currentUser || currentUser.username === "guest") {
    pendingExportAfterLogin = true;
    toast("登录或注册后，这份攻略会存入你的最近行程并继续导出");
    openAuthModal("login");
    return;
  }
  exportMenu.hidden = !exportMenu.hidden;
};
document.addEventListener("click", (e) => { if (!exportMenu.contains(e.target)) exportMenu.hidden = true; });
exportMenu.querySelectorAll("button").forEach((btn) => {
  btn.onclick = async () => {
    exportMenu.hidden = true;
    if (!currentPlan) return;
    const fmt = btn.dataset.format;
    toast(`正在生成 ${fmt.toUpperCase()} 行程单…`);
    try {
      const res = await fetch(`/api/plans/${currentPlan.id}/export.${fmt}`);
      if (!res.ok) throw new Error("export failed");
      const blob = new Blob([await res.blob()]);
      const url = URL.createObjectURL(blob), a = document.createElement("a");
      const dest = (currentPlan.request || {}).destination || "plan";
      const start = (currentPlan.request || {}).startDate || "";
      a.href = url; a.download = `行程单-${dest}-${start}.${fmt}`;
      document.body.appendChild(a); a.click(); a.remove();
      URL.revokeObjectURL(url);
      toast(`${fmt.toUpperCase()} 行程单已导出`);
    } catch (e) { toast("导出失败，请稍后重试"); }
  };
});

/* ---------- 不满意？重新生成（走 /api/plans/{id}/regenerate） ---------- */
const refineModal = $("#refine-modal");
function refineOpen() {
  if (!currentPlan?.plan) { toast("请先生成或打开一份行程"); return; }
  const days = currentPlan.plan.days || [];
  $("#refine-days").innerHTML =
    '<button type="button" class="selected" data-day="all">整份重排</button>' +
    days.map(d => '<button type="button" data-day="' + d.day + '">DAY ' + String(d.day).padStart(2, "0") + " · " + esc((d.theme || "").split("·")[0].trim()) + "</button>").join("");
  $$("#refine-days button").forEach(b => b.onclick = () => {
    // 「整份重排」与具体某天互斥；具体某天可多选
    if (b.dataset.day === "all") $$("#refine-days button").forEach(x => x.classList.toggle("selected", x === b));
    else { $('[data-day="all"]').classList.remove("selected"); b.classList.toggle("selected"); }
  });
  $$("#refine-types button").forEach(b => b.classList.remove("selected"));
  $("#refine-text").value = "";
  refineModal.hidden = false;
  document.body.style.overflow = "hidden";
}
function refineClose() { refineModal.hidden = true; document.body.style.overflow = ""; }
$("#refine-plan").onclick = refineOpen;
$("#refine-close").onclick = refineClose;
$("#refine-cancel").onclick = refineClose;
refineModal.onclick = e => { if (e.target === refineModal) refineClose(); };
document.addEventListener("keydown", e => { if (e.key === "Escape" && !refineModal.hidden) refineClose(); });
$$("#refine-types button").forEach(b => b.onclick = () => b.classList.toggle("selected"));

$("#refine-submit").onclick = async () => {
  if (!currentPlan?.id) return;
  const pickedDays = $$("#refine-days button.selected").map(b => b.dataset.day);
  const whole = pickedDays.includes("all") || pickedDays.length === 0;
  const payload = {
    unsatisfiedDays: whole ? [] : pickedDays.map(Number),
    unsatisfiedTypes: $$("#refine-types button.selected").map(b => b.dataset.type),
    feedback: $("#refine-text").value.trim()
  };
  if (whole && !payload.unsatisfiedTypes.length && !payload.feedback) {
    toast("请至少选一个不满意的方面，或写一句说明"); return;
  }
  const submit = $("#refine-submit");
  submit.disabled = true;
  try {
    const task = await api("/api/plans/progress/new");
    progressSource = new EventSource('/api/plans/progress/' + task.taskId);
    progressSource.addEventListener("progress", e => {
      try {
        const p = JSON.parse(e.data);
        if (p.message) $("#progress-message").textContent = p.message;
        if (p.progress != null) { $("#progress-value").textContent = p.progress + "%"; $("#progress-bar").style.width = p.progress + "%"; }
      } catch (_) { /* 忽略心跳 */ }
    });
    refineClose();
    showView("loading");
    const detail = await api('/api/plans/' + currentPlan.id + '/regenerate?taskId=' + task.taskId,
      { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(payload) });
    stopProgress();
    currentPlan = detail;
    renderPlan(detail);
    showView("result");
    loadHistory();
    toast("已按你的反馈调整");
  } catch (error) {
    stopProgress();
    toast(error.message);
    showView("result");
  } finally { submit.disabled = false; }
};