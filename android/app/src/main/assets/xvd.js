// X 브라우저 탭(WebView)에 주입되는 스크립트.
// API 응답을 가로채 영상 mp4 / 원본 사진 주소를 모으고, 트윗마다 버튼 + 프로필 일괄 다운로드 패널을 단다.
(function () {
  if (window.__xvdLoaded) return;
  // 로그인/계정 화면에서는 X 원래 코드만 돌도록 아무것도 하지 않음
  if (/^\/(i\/flow\/|login|logout|account\/|i\/oauth2|i\/sso)/.test(location.pathname)) return;
  window.__xvdLoaded = true;

  var tweets = {}; // id -> {id, user, media:[{kind:'video'|'photo', url, gif?, variants?}], rtBy:[]}
  var API_RE = /\/i\/api\/|\/graphql\//;
  var mediaIndex = {}; // 썸네일/사진 주소의 미디어 키 -> 트윗 번호 (넘겨 보는 영상이 어느 게시물인지 찾기용)

  // pbs.twimg.com/ext_tw_video_thumb/123/... → "123", pbs.twimg.com/media/ABC.jpg → "ABC"
  function mediaKey(u) {
    var m = (u || "").match(/pbs\.twimg\.com\/(?:media|[a-z_]+_thumb)\/([^\/.?]+)/);
    return m ? m[1] : null;
  }
  var ICON = '<svg viewBox="0 0 24 24" width="20" height="20" fill="currentColor"><path d="M12 16l-5-5 1.4-1.4 2.6 2.6V3h2v9.2l2.6-2.6L17 11l-5 5zm-7 2h14v2H5v-2z"/></svg>';

  function screenName(node) {
    var u = node.core && node.core.user_results && node.core.user_results.result;
    return (u && ((u.core && u.core.screen_name) || (u.legacy && u.legacy.screen_name))) || "";
  }

  // rtBy: 이 트윗을 리포스트한 계정 (타임라인의 리포스트는 원본 트윗이 retweeted_status_result 안에 들어 있음)
  function collect(node, out, seen, rtBy) {
    if (!node || typeof node !== "object" || seen.has(node)) return;
    seen.add(node);
    if (Array.isArray(node)) { node.forEach(function (n) { collect(n, out, seen, rtBy); }); return; }
    var media = node.legacy && node.legacy.extended_entities && node.legacy.extended_entities.media;
    if (node.rest_id && Array.isArray(media)) {
      var items = [];
      media.forEach(function (m) {
        var key = mediaKey(m.media_url_https);
        if (key) mediaIndex[key] = node.rest_id;
        if (m.type === "photo" && m.media_url_https) {
          items.push({ kind: "photo", url: origPhoto(m.media_url_https) });
          return;
        }
        if (!m.video_info || !Array.isArray(m.video_info.variants)) return;
        var mp4 = m.video_info.variants
          .filter(function (v) { return v.content_type === "video/mp4" && v.url; })
          .sort(function (a, b) { return (b.bitrate || 0) - (a.bitrate || 0); });
        if (mp4.length) items.push({ kind: "video", url: mp4[0].url, gif: m.type === "animated_gif", variants: mp4.map(function (v) { return { url: v.url, bitrate: v.bitrate || 0 }; }) });
      });
      if (items.length) out.push({ id: node.rest_id, user: screenName(node), media: items, rtBy: rtBy ? [rtBy] : [] });
    }
    var isRt = node.legacy && node.legacy.retweeted_status_result;
    var by = isRt ? screenName(node).toLowerCase() : "";
    for (var k in node) collect(node[k], out, seen, k === "legacy" && by ? by : rtBy);
  }

  function handle(text) {
    try {
      var out = [];
      collect(JSON.parse(text), out, new WeakSet(), "");
      if (out.length) {
        out.forEach(function (t) {
          var old = tweets[t.id];
          if (old) t.rtBy = old.rtBy.concat(t.rtBy.filter(function (u) { return old.rtBy.indexOf(u) < 0; }));
          tweets[t.id] = t;
        });
        schedule();
      }
    } catch (e) {}
  }

  var origFetch = window.fetch;
  window.fetch = function () {
    var args = arguments;
    return origFetch.apply(this, args).then(function (res) {
      try {
        var url = typeof args[0] === "string" ? args[0] : (args[0] && args[0].url) || "";
        if (API_RE.test(url)) res.clone().text().then(handle).catch(function () {});
      } catch (e) {}
      return res;
    });
  };
  var origOpen = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method, url) {
    if (API_RE.test(String(url))) {
      this.addEventListener("load", function () { try { handle(this.responseText); } catch (e) {} });
    }
    return origOpen.apply(this, arguments);
  };

  // https://pbs.twimg.com/media/ABC.jpg → https://pbs.twimg.com/media/ABC?format=jpg&name=orig (원본 화질)
  function origPhoto(u) {
    var m = u.match(/^(https:\/\/pbs\.twimg\.com\/media\/[^.?]+)\.(\w+)/);
    return m ? m[1] + "?format=" + m[2] + "&name=orig" : u;
  }
  function extOf(item) {
    if (item.kind !== "photo") return "mp4";
    var m = item.url.match(/format=(\w+)/) || item.url.match(/\.(\w+)(?:\?|$)/);
    return m ? m[1] : "jpg";
  }
  function files(t, noPhotos) {
    var many = t.media.length > 1;
    var out = [];
    t.media.forEach(function (it, i) {
      if (noPhotos && it.kind === "photo") return;
      out.push({
        kind: it.kind, url: it.url, variants: it.variants,
        filename: (t.user || "unknown") + "_" + t.id + (many ? "_" + (i + 1) : "") + "." + extOf(it)
      });
    });
    return out;
  }
  function countKinds(list) {
    var v = 0, p = 0;
    list.forEach(function (t) { t.media.forEach(function (it) { if (it.kind === "photo") p++; else v++; }); });
    return { v: v, p: p };
  }
  function hasMediaDom(a) {
    return a.querySelector('video, [data-testid="tweetPhoto"], img[src*="pbs.twimg.com/media"]');
  }
  function send(items) {
    if (window.XVDBridge) window.XVDBridge.download(JSON.stringify(items));
  }

  // ---- 스타일 ----
  function addStyle() {
    if (document.getElementById("xvd-style")) return;
    var s = document.createElement("style");
    s.id = "xvd-style";
    s.textContent =
      ".xvd-btn{display:inline-flex;align-items:center;justify-content:center;width:36px;height:36px;border:0;border-radius:9999px;background:transparent;color:#8b98a5;}" +
      ".xvd-btn:active{background:rgba(77,163,255,.18);color:#4da3ff;}" +
      "#xvd-pop{position:fixed;z-index:99999;display:flex;align-items:center;justify-content:center;padding:0;border-radius:50%;border:1.5px solid #4da3ff;background:rgba(20,24,29,.9);color:#fff;box-shadow:0 3px 10px rgba(0,0,0,.5);touch-action:none;user-select:none;-webkit-user-select:none;-webkit-tap-highlight-color:transparent;}" +
      "#xvd-pop.drag{opacity:.75;transform:scale(1.12);}" +
      "#xvd-pop.press{background:#4da3ff;}" +
      "#xvd-pop svg{width:55%;height:55%;fill:currentColor;pointer-events:none;}" +
      "#xvd-pop .n{position:absolute;top:-4px;right:-4px;min-width:15px;height:15px;padding:0 3px;border-radius:8px;background:#8b5cf6;color:#fff;font:700 10px/15px system-ui,sans-serif;text-align:center;pointer-events:none;}" +
      "#xvd-tip{position:fixed;z-index:99999;padding:4px 9px;border-radius:9999px;background:rgba(11,13,16,.88);border:1px solid #262c34;color:#e7e9ea;font:600 11px system-ui,sans-serif;white-space:nowrap;pointer-events:none;transition:opacity .25s;}" +
      "#xvd-panel{position:fixed;right:12px;bottom:136px;z-index:99998;display:flex;flex-direction:column;gap:8px;align-items:flex-end;font:600 13px system-ui,sans-serif;-webkit-tap-highlight-color:transparent;}" +
      "#xvd-panel button{margin:0;border:0;color:#fff;font:700 13px system-ui,sans-serif;white-space:nowrap;}" +
      "#xvd-panel .pill{display:flex;align-items:center;gap:5px;height:36px;padding:0 13px 0 10px;border-radius:18px;background:rgba(20,24,29,.94);border:1.5px solid #4da3ff;box-shadow:0 3px 10px rgba(0,0,0,.5);}" +
      "#xvd-panel .pill svg{width:18px;height:18px;}" +
      "#xvd-panel.open .pill{background:#4da3ff;}" +
      "#xvd-panel .sheet{display:none;box-sizing:border-box;width:236px;max-width:calc(100vw - 24px);padding:12px;border-radius:18px;background:#14181d;border:1px solid #262c34;box-shadow:0 8px 24px rgba(0,0,0,.55);color:#e7e9ea;}" +
      "#xvd-panel.open .sheet{display:block;}" +
      "#xvd-panel .who{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:14px;}" +
      "#xvd-panel .cnt{margin-top:2px;color:#8b98a5;font-size:12px;font-weight:500;}" +
      "#xvd-panel .row{display:flex;gap:8px;margin-top:10px;}" +
      "#xvd-panel .row button{flex:1;height:40px;padding:0 8px;border-radius:12px;background:#1c2128;}" +
      "#xvd-panel .row button.opt{height:36px;color:#8b98a5;border:1px solid #262c34;}" +
      "#xvd-panel .row button.opt.on{color:#4da3ff;border-color:#4da3ff;background:rgba(77,163,255,.12);}" +
      "#xvd-panel .row button.go{background:linear-gradient(90deg,#3b82f6,#8b5cf6);}" +
      "#xvd-panel button:active{opacity:.75;}" +
      "#xvd-panel button:disabled{opacity:.45;}";
    (document.head || document.documentElement).appendChild(s);
  }

  // ---- 트윗별 버튼 ----
  function tweetIdOf(article) {
    var t = article.querySelector('a[href*="/status/"] time');
    var link = t && t.closest("a");
    var m = link && link.getAttribute("href").match(/\/status\/(\d+)/);
    return m ? m[1] : null;
  }
  function decorate() {
    document.querySelectorAll('article[data-testid="tweet"]').forEach(function (article) {
      var id = tweetIdOf(article), t = id && tweets[id];
      var bar = article.querySelector('div[role="group"]');
      if (!t || !bar || bar.querySelector(".xvd-btn")) return;
      var btn = document.createElement("button");
      btn.className = "xvd-btn";
      btn.innerHTML = ICON;
      btn.addEventListener("click", function (ev) {
        ev.preventDefault(); ev.stopPropagation();
        send(files(t));
      });
      bar.appendChild(btn);
    });
  }

  // ---- 지금 보고 있는 영상 트윗용 작은 팝업 ----
  function statusInfo(href) {
    var m = (href || "").replace(/^https?:\/\/[^\/]+/, "").match(/^\/([A-Za-z0-9_]+)\/status\/(\d+)/);
    return m ? { user: m[1], id: m[2] } : null;
  }
  function articleInfo(a) {
    var tm = a.querySelector('a[href*="/status/"] time');
    var link = tm && tm.closest("a");
    return link && statusInfo(link.getAttribute("href"));
  }
  function visibleArea(el) {
    var r = el.getBoundingClientRect();
    var w = Math.max(0, Math.min(r.right, window.innerWidth) - Math.max(r.left, 0));
    var h = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
    return w * h;
  }
  // 화면에서 가장 크게 보이는 영상 (재생 중이면 가산점)
  function prominentVideo() {
    var best = null, bestScore = 0, min = window.innerWidth * window.innerHeight * 0.12;
    document.querySelectorAll("video").forEach(function (v) {
      var area = visibleArea(v);
      if (area < min) return;
      var score = area * (v.paused ? 1 : 3);
      if (score > bestScore) { best = v; bestScore = score; }
    });
    return best;
  }
  // 영상이 속한 게시물 찾기: ① 썸네일 번호 ② 감싸는 트윗 ③ 가까운 곳의 게시물 링크(하나뿐일 때만)
  function tweetOfMedia(el) {
    var id = mediaIndex[mediaKey(el.getAttribute("poster") || "")];
    if (id && tweets[id]) return { id: id, user: tweets[id].user };
    var a = el.closest('article[data-testid="tweet"]');
    if (a) return articleInfo(a);
    var p = el.parentElement;
    for (var i = 0; p && i < 12; i++, p = p.parentElement) {
      if (p.querySelector("article")) break; // 뒤에 깔린 다른 게시물까지 감싸는 범위면 중단
      var ids = {}, first = null;
      p.querySelectorAll('a[href*="/status/"]').forEach(function (l) {
        var inf = statusInfo(l.getAttribute("href"));
        if (inf) { ids[inf.id] = 1; first = first || inf; }
      });
      var n = Object.keys(ids).length;
      if (n === 1) return first;
      if (n > 1) break;
    }
    return null;
  }

  function currentTweet() {
    // 1) 지금 크게 보이는 영상 (쇼츠처럼 넘겨 보는 화면 포함)
    var pv = prominentVideo();
    if (pv) return tweetOfMedia(pv); // 못 찾으면 엉뚱한 게시물을 받지 않도록 팝업을 숨김
    // 2) 사진 뷰어: 주소가 /status/번호/photo/N 으로 바뀜
    var pm = location.pathname.match(/^\/([A-Za-z0-9_]+)\/status\/(\d+)\/photo\//);
    if (pm) return { user: pm[1], id: pm[2] };
    var m = location.pathname.match(/^\/([A-Za-z0-9_]+)\/status\/(\d+)/);
    var arts = document.querySelectorAll('article[data-testid="tweet"]');
    var i, a, info;
    if (m) { // 게시물 상세: 주인공 트윗에 영상이 있으면
      for (i = 0; i < arts.length; i++) {
        a = arts[i]; info = articleInfo(a);
        if (info && info.id === m[2] && (hasMediaDom(a) || tweets[m[2]])) return { user: m[1], id: m[2] };
      }
      if (tweets[m[2]]) return { user: m[1], id: m[2] };
    }
    // 타임라인: 화면 가운데에 가장 가까운 영상 트윗
    var best = null, bestD = 1e9, vh = window.innerHeight;
    for (i = 0; i < arts.length; i++) {
      a = arts[i];
      var v = hasMediaDom(a);
      if (!v) continue;
      var r = v.getBoundingClientRect();
      if (r.bottom < 0 || r.top > vh || r.height < 40) continue;
      var d = Math.abs((r.top + r.bottom) / 2 - vh / 2);
      info = articleInfo(a);
      if (info && d < bestD) { best = info; bestD = d; }
    }
    return best;
  }

  // ---- 떠 있는 다운로드 버튼: 작고, 끌어서 원하는 곳에 둘 수 있음 (위치는 저장) ----
  var pop = null, tip = null, tipTimer = 0, lastTarget = "";
  var POS_KEY = "xvd-pop-pos";
  function popSize() {
    try { return (window.XVDBridge && window.XVDBridge.popSize && window.XVDBridge.popSize()) || 36; } catch (e) { return 36; }
  }
  function clampPlace(x, y) {
    var s = pop.offsetWidth || popSize();
    x = Math.max(4, Math.min(window.innerWidth - s - 4, x));
    y = Math.max(4, Math.min(window.innerHeight - s - 4, y));
    pop.style.left = x + "px";
    pop.style.top = y + "px";
  }
  function loadPos() {
    var p = null;
    try { p = JSON.parse(localStorage.getItem(POS_KEY) || "null"); } catch (e) {}
    if (p && typeof p.x === "number") clampPlace(p.x, p.y);
    else clampPlace(12, window.innerHeight - 84 - popSize()); // 기본: 왼쪽 아래
  }
  function savePos() {
    try { localStorage.setItem(POS_KEY, JSON.stringify({ x: pop.offsetLeft, y: pop.offsetTop })); } catch (e) {}
  }
  function applySize(n) {
    if (!pop) return;
    pop.style.width = pop.style.height = n + "px";
    clampPlace(pop.offsetLeft, pop.offsetTop);
  }
  // 앱 설정 화면에서 호출
  window.__xvdResetPos = function () {
    try { localStorage.removeItem(POS_KEY); } catch (e) {}
    if (pop) loadPos();
  };
  window.__xvdSetSize = function (n) { applySize(n); };

  function showTip(text, ms) {
    if (!pop || pop.style.display === "none") return;
    if (!tip) { tip = document.createElement("div"); tip.id = "xvd-tip"; document.body.appendChild(tip); }
    tip.textContent = text;
    tip.style.opacity = "1";
    tip.style.display = "";
    var r = pop.getBoundingClientRect();
    var left = r.right + 6;
    if (left + tip.offsetWidth > window.innerWidth - 4) left = r.left - 6 - tip.offsetWidth; // 오른쪽 끝이면 왼쪽에
    tip.style.left = Math.max(4, left) + "px";
    tip.style.top = (r.top + r.height / 2 - tip.offsetHeight / 2) + "px";
    clearTimeout(tipTimer);
    tipTimer = setTimeout(function () { tip.style.opacity = "0"; }, ms || 1400);
  }

  function doDownload() {
    var c = currentTweet() || pop._cur; // 누르는 순간 보고 있는 것 기준
    if (!c) return;
    var tw = tweets[c.id];
    if (tw) send(files(tw));
    else if (window.XVDBridge) window.XVDBridge.downloadTweet(c.id, c.user); // 가로채기 실패 시 앱이 직접 찾아서 받음
    showTip("@" + c.user + " 받는 중…", 1500);
  }

  function createPop() {
    pop = document.createElement("div");
    pop.id = "xvd-pop";
    pop.innerHTML = ICON + '<span class="n" style="display:none"></span>';
    document.body.appendChild(pop);
    var n = popSize();
    pop.style.width = pop.style.height = n + "px";
    loadPos();

    // 살짝 누르면 다운로드, 끌면 이동
    var drag = null;
    pop.addEventListener("pointerdown", function (e) {
      e.preventDefault(); e.stopPropagation();
      drag = { x: e.clientX, y: e.clientY, l: pop.offsetLeft, t: pop.offsetTop, moved: false };
      pop.classList.add("press");
      try { pop.setPointerCapture(e.pointerId); } catch (err) {}
    });
    pop.addEventListener("pointermove", function (e) {
      if (!drag) return;
      var dx = e.clientX - drag.x, dy = e.clientY - drag.y;
      if (!drag.moved && Math.abs(dx) + Math.abs(dy) < 8) return;
      if (!drag.moved) { drag.moved = true; pop.classList.remove("press"); pop.classList.add("drag"); }
      e.preventDefault();
      clampPlace(drag.l + dx, drag.t + dy);
      if (tip) tip.style.opacity = "0";
    });
    function end(e, cancel) {
      if (!drag) return;
      var moved = drag.moved;
      drag = null;
      pop.classList.remove("press", "drag");
      e.preventDefault(); e.stopPropagation();
      if (moved) savePos();
      else if (!cancel) doDownload();
    }
    pop.addEventListener("pointerup", function (e) { end(e, false); });
    pop.addEventListener("pointercancel", function (e) { end(e, true); });
    // X 화면이 버튼 터치를 가로채지 않도록
    ["click", "touchstart", "touchend", "mousedown", "mouseup"].forEach(function (ev) {
      pop.addEventListener(ev, function (e) { e.stopPropagation(); if (ev === "click") e.preventDefault(); }, { passive: false });
    });
    window.addEventListener("resize", function () { if (pop && !drag) loadPos(); }); // 하단바가 숨거나 나타나도 저장한 자리로
  }

  function renderPop() {
    var cur = currentTweet();
    if (!cur) { if (pop) pop.style.display = "none"; if (tip) tip.style.opacity = "0"; return; }
    if (!document.body) return;
    if (!pop) createPop();
    pop._cur = cur;
    var wasHidden = pop.style.display === "none";
    pop.style.display = "";
    var tw = tweets[cur.id];
    var c = tw ? countKinds([tw]) : null;
    var total = c ? c.v + c.p : 0;
    var badge = pop.querySelector(".n");
    badge.style.display = total > 1 ? "" : "none";
    setText(badge, String(total));
    // 대상이 바뀌면 누구 게시물인지 잠깐 표시
    if (cur.id !== lastTarget || wasHidden) {
      lastTarget = cur.id;
      showTip("@" + cur.user + (c ? " · " + [c.v ? "영상 " + c.v : "", c.p ? "사진 " + c.p : ""].filter(Boolean).join(" · ") : ""));
    }
  }
  var lastScroll = 0;
  window.addEventListener("scroll", function () {
    var n = Date.now();
    if (n - lastScroll > 250) { lastScroll = n; renderPop(); }
  }, { passive: true, capture: true });

  // ---- 프로필 일괄 다운로드 패널 ----
  var RESERVED = ["home", "explore", "notifications", "messages", "i", "search", "settings", "compose", "tos", "privacy"];
  function profileUser() {
    var m = location.pathname.match(/^\/([A-Za-z0-9_]+)(?:\/(?:media|with_replies|highlights))?\/?$/);
    return m && RESERVED.indexOf(m[1].toLowerCase()) < 0 ? m[1] : null;
  }
  function loadOpt(k) { try { return localStorage.getItem(k) !== "0"; } catch (e) { return true; } }
  function saveOpt(k, on) { try { localStorage.setItem(k, on ? "1" : "0"); } catch (e) {} }
  var includeRt = loadOpt("xvd-rt");
  var includePhotos = loadOpt("xvd-ph");
  // 내용이 그대로면 건드리지 않음 (화면 변화 감지가 스스로를 계속 깨우지 않도록)
  function setText(el, text) { if (el.textContent !== text) el.textContent = text; }
  function userVideos(user) {
    var u = user.toLowerCase();
    return Object.keys(tweets).map(function (k) { return tweets[k]; })
      .filter(function (t) { return t.user.toLowerCase() === u || (includeRt && t.rtBy.indexOf(u) >= 0); });
  }

  // 평소에는 작은 버튼 하나만 보이고, 누르면 옵션이 열리고 다시 누르면(또는 바깥을 누르면) 닫힘
  var panel = null, panelUser = "", scrolling = false;
  function setOpen(on) {
    if (!panel) return;
    panel.classList.toggle("open", on);
    panel.querySelector(".pill").setAttribute("aria-expanded", String(on));
  }
  function createPanel() {
    panel = document.createElement("div");
    panel.id = "xvd-panel";
    panel.innerHTML =
      '<div class="sheet"><div class="who"></div><div class="cnt"></div>' +
      '<div class="row"><button class="opt" data-act="rt">리포스트</button><button class="opt" data-act="ph">사진</button></div>' +
      '<div class="row"><button data-act="scan"></button><button class="go" data-act="dl"></button></div></div>' +
      '<button class="pill" data-act="toggle" aria-label="이 계정 한꺼번에 받기" aria-expanded="false">' + ICON + '<span class="t"></span></button>';
    document.body.appendChild(panel);
    panel.addEventListener("click", onPanelClick);
  }
  document.addEventListener("pointerdown", function (e) {
    if (panel && !panel.contains(e.target)) setOpen(false);
  }, true);

  function renderPanel() {
    var user = profileUser();
    if (!user) { if (panel) { panel.remove(); panel = null; } return; }
    if (!document.body) return;
    if (!panel) createPanel();
    if (panelUser !== user) { panelUser = user; setOpen(false); }
    var list = userVideos(user);
    var c = countKinds(list);
    var n = c.v + (includePhotos ? c.p : 0);
    var rt = list.filter(function (t) { return t.user.toLowerCase() !== user.toLowerCase(); }).length;
    setText(panel.querySelector(".who"), "@" + user);
    setText(panel.querySelector(".cnt"), "영상 " + c.v + " · 사진 " + c.p + (rt ? " · 리포스트 " + rt : ""));
    [["rt", includeRt], ["ph", includePhotos]].forEach(function (o) {
      var b = panel.querySelector('[data-act="' + o[0] + '"]');
      b.classList.toggle("on", o[1]);
      b.setAttribute("aria-pressed", String(o[1]));
    });
    setText(panel.querySelector('[data-act="scan"]'), scrolling ? "수집 중지" : "끝까지 수집");
    var dl = panel.querySelector('[data-act="dl"]');
    setText(dl, "받기 " + n);
    dl.disabled = n === 0;
    setText(panel.querySelector(".t"), scrolling ? "수집 중 " + n : String(n));
  }

  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  async function onPanelClick(e) {
    e.stopPropagation();
    var btn = e.target.closest("[data-act]"), user = profileUser();
    if (!btn || !user) return;
    var act = btn.dataset.act;
    if (act === "toggle") return setOpen(!panel.classList.contains("open"));
    if (act === "rt") { includeRt = !includeRt; saveOpt("xvd-rt", includeRt); return renderPanel(); }
    if (act === "ph") { includePhotos = !includePhotos; saveOpt("xvd-ph", includePhotos); return renderPanel(); }
    if (act === "scan") {
      if (scrolling) { scrolling = false; return renderPanel(); }
      scrolling = true; setOpen(false); renderPanel();
      var last = -1, same = 0;
      // 다른 화면으로 넘어가면 멈춤
      while (scrolling && same < 6 && profileUser() === user) {
        window.scrollTo(0, document.body.scrollHeight);
        await sleep(1200);
        var c = Object.keys(tweets).length;
        same = c === last ? same + 1 : 0;
        last = c;
      }
      scrolling = false; renderPanel();
    } else if (act === "dl") {
      var items = [];
      userVideos(user).forEach(function (t) { items = items.concat(files(t, !includePhotos)); });
      send(items);
      setOpen(false);
    }
  }

  var timer;
  function schedule() {
    clearTimeout(timer);
    timer = setTimeout(function () { addStyle(); decorate(); renderPanel(); renderPop(); }, 300);
  }
  function start() {
    new MutationObserver(schedule).observe(document.documentElement, { childList: true, subtree: true });
    setInterval(function () { if (!document.hidden) renderPop(); }, 1000); // 오래된 폰에서도 부담 적게
    schedule();
  }
  if (document.documentElement) start();
  else document.addEventListener("DOMContentLoaded", start);
})();
