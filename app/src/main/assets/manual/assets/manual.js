(function () {
  "use strict";

  var root = document.body.dataset.root || "";
  var current = document.body.dataset.page || "";
  var isHome = document.body.classList.contains("home");
  var MOBILE = 1024;

  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }

  function escapeHtml(value) {
    return String(value)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  // ------------------------------------------------------------ 扁平目录
  // 供面包屑与上一篇/下一篇使用：按侧栏展示顺序展开成一条线性序列。
  var flat = [];

  function walk(nodes, trail) {
    (nodes || []).forEach(function (node) {
      var here = trail.concat(node.t ? [node.t] : []);
      if (node.p) flat.push({ p: node.p, t: node.t || node.p, trail: here });
      if (node.c && node.c.length) walk(node.c, here);
    });
  }

  // ------------------------------------------------------------ 侧栏渲染
  function renderTree(nodes, parent) {
    (nodes || []).forEach(function (node) {
      if (node.p) {
        var item = el("div", "nav-item");
        var link = el("a", null, node.t || node.p);
        link.href = root + node.p;
        if (node.p === current) link.className = "active";
        item.appendChild(link);
        parent.appendChild(item);
      }
      if (node.c && node.c.length) {
        var group = el("div", "nav-subgroup");
        if (node.t) group.appendChild(el("div", "nav-subgroup-title", node.t));
        renderTree(node.c, group);
        parent.appendChild(group);
      }
    });
  }

  var chevronSvg =
    '<svg class="chevron" width="16" height="16" viewBox="0 0 24 24" fill="none" ' +
    'stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
    '<path d="M6 9l6 6 6-6"/></svg>';

  var sidebarNav = document.getElementById("sidebar-nav");
  if (sidebarNav && window.MANUAL_NAV) {
    window.MANUAL_NAV.forEach(function (section) {
      walk(section.c || [], [section.t]);

      var box = el("div", "nav-section");
      var bodyId = "nav-body-" + sidebarNav.children.length;
      var btn = el("button", "nav-section-btn");
      btn.type = "button";
      btn.setAttribute("aria-expanded", "true");
      btn.setAttribute("aria-controls", bodyId);
      btn.appendChild(el("span", null, section.t));
      btn.insertAdjacentHTML("beforeend", chevronSvg);
      box.appendChild(btn);

      var body = el("div", "nav-section-body");
      body.id = bodyId;
      (section.c || []).forEach(function (group) {
        var groupBox = el("div", "nav-group");
        if (group.t) groupBox.appendChild(el("div", "nav-group-title", group.t));
        renderTree(group.c || [group], groupBox);
        body.appendChild(groupBox);
      });
      box.appendChild(body);
      sidebarNav.appendChild(box);

      btn.addEventListener("click", function () {
        // 手风琴：展开一项时收起同级的其他项，避免侧栏被拉得很长
        var willOpen = box.classList.contains("collapsed");
        if (willOpen) {
          sidebarNav.querySelectorAll(".nav-section:not(.collapsed)").forEach(function (other) {
            if (other !== box) setCollapsed(other, true);
          });
        }
        setCollapsed(box, !willOpen);
        saveCollapsed();
      });
    });
    var activeLink = null;
    for (var ai = 0; ai < sidebarNav.querySelectorAll("a").length; ai++) {
      var linkEl = sidebarNav.querySelectorAll("a")[ai];
      if (linkEl.classList.contains("active")) { activeLink = linkEl; break; }
    }
    var activeSectionBox = activeLink && activeLink.closest ? activeLink.closest(".nav-section") : null;
    restoreCollapsed();
    // 当前页所在分组始终展开，避免“打开文档却看不到自己”
    if (activeSectionBox) openSection(activeSectionBox);

    // 打开页面时让当前条目处在可视区域内
    var active = sidebarNav.querySelector("a.active");
    if (active && active.scrollIntoView) {
      active.scrollIntoView({ block: "center" });
    }
  }

  function collapsedKey() { return "manual.collapsed"; }

  /** 收起/展开单个分组，同步高度过渡与无障碍状态。 */
  function setCollapsed(box, collapsed) {
    var body = box.querySelector(".nav-section-body");
    var btn = box.querySelector(".nav-section-btn");
    if (!body || !btn) return;
    box.classList.toggle("collapsed", collapsed);
    btn.setAttribute("aria-expanded", collapsed ? "false" : "true");
    if (collapsed) {
      body.style.maxHeight = "0px";
    } else {
      body.style.maxHeight = body.scrollHeight + "px";
      // 过渡结束后放开高度限制，内容变高（如搜索过滤）不会被裁掉
      window.setTimeout(function () {
        if (!box.classList.contains("collapsed")) body.style.maxHeight = "none";
      }, 260);
    }
  }

  function openSection(box) {
    if (box) setCollapsed(box, false);
  }

  function saveCollapsed() {
    var names = [];
    if (!sidebarNav) return;
    sidebarNav.querySelectorAll(".nav-section.collapsed .nav-section-btn span").forEach(function (n) {
      names.push(n.textContent);
    });
    try { localStorage.setItem(collapsedKey(), JSON.stringify(names)); } catch (e) { /* 忽略 */ }
  }

  function restoreCollapsed() {
    var raw = null;
    try { raw = localStorage.getItem(collapsedKey()); } catch (e) { /* 忽略 */ }
    var names = [];
    if (raw) {
      try { names = JSON.parse(raw) || []; } catch (e) { names = []; }
    }
    if (!Array.isArray(names)) names = [];
    if (!sidebarNav) return;
    sidebarNav.querySelectorAll(".nav-section").forEach(function (box) {
      var label = box.querySelector(".nav-section-btn span");
      var collapsed = !!label && names.indexOf(label.textContent) >= 0;
      setCollapsed(box, collapsed);
    });
  }

  // ------------------------------------------------------------ 面包屑
  var doc = document.querySelector(".doc");
  if (!isHome && doc) {
    var hit = null;
    for (var i = 0; i < flat.length; i++) {
      if (flat[i].p === current) { hit = flat[i]; break; }
    }
    if (hit && hit.trail.length) {
      // 面包屑只保留最后两级，避免窄屏换行成一个孤零零的箭头
      var parts = hit.trail.slice(-2);
      var kicker = el("div", "doc-kicker-inline");
      parts.forEach(function (part, index) {
        if (index > 0) kicker.appendChild(el("span", "sep", "›"));
        kicker.appendChild(el("span", null, part));
      });
      doc.insertBefore(kicker, doc.firstChild);

      var topKicker = document.getElementById("doc-kicker");
      if (topKicker) {
        topKicker.textContent = parts.join(" › ");
        topKicker.style.display = "block";
      }
    }
  }

  // ------------------------------------------------------------ 上一篇/下一篇
  var pager = document.getElementById("pager");
  if (pager && !isHome && flat.length) {
    var at = -1;
    for (var j = 0; j < flat.length; j++) {
      if (flat[j].p === current) { at = j; break; }
    }
    if (at >= 0) {
      var prev = at > 0 ? flat[at - 1] : null;
      var next = at < flat.length - 1 ? flat[at + 1] : null;
      if (prev) {
        pager.insertAdjacentHTML(
          "beforeend",
          '<a href="' + root + prev.p + '"><span class="label">上一篇</span>' +
            '<span class="title">' + escapeHtml(prev.t) + "</span></a>"
        );
      } else {
        pager.insertAdjacentHTML("beforeend", '<span class="spacer"></span>');
      }
      if (next) {
        pager.insertAdjacentHTML(
          "beforeend",
          '<a class="next" href="' + root + next.p + '"><span class="label">下一篇</span>' +
            '<span class="title">' + escapeHtml(next.t) + "</span></a>"
        );
      }
    }
  }

  // ------------------------------------------------------------ 表格横向滚动
  if (doc) {
    doc.querySelectorAll("table").forEach(function (table) {
      if (table.parentElement && table.parentElement.classList.contains("table-wrap")) return;
      var wrap = el("div", "table-wrap");
      table.parentNode.insertBefore(wrap, table);
      wrap.appendChild(table);
    });
  }

  // ------------------------------------------------------------ 首页展开
  if (isHome) {
    document.querySelectorAll(".idx-more").forEach(function (btn) {
      var label = (btn.firstChild && btn.firstChild.nodeValue || "").trim();
      btn.addEventListener("click", function () {
        var section = btn.closest(".idx-section");
        var extra = section && section.querySelector(".idx-extra");
        if (!extra) return;
        var open = extra.hidden;
        extra.hidden = !open;
        btn.classList.toggle("open", open);
        if (btn.firstChild) btn.firstChild.nodeValue = open ? "收起" : label;
      });
    });
  }

  // ------------------------------------------------------------ 抽屉
  var sidebar = document.getElementById("sidebar");
  var menuBtn = document.getElementById("menu-btn");
  var drawerClose = document.getElementById("drawer-close");
  var mask = document.getElementById("mask");

  function openDrawer() {
    if (!sidebar) return;
    sidebar.classList.add("open");
    if (mask) mask.classList.add("show");
  }

  function closeDrawer() {
    if (!sidebar) return;
    sidebar.classList.remove("open");
    if (mask) mask.classList.remove("show");
  }

  if (menuBtn) {
    menuBtn.addEventListener("click", function () {
      if (sidebar && sidebar.classList.contains("open")) closeDrawer();
      else openDrawer();
    });
  }
  if (drawerClose) drawerClose.addEventListener("click", closeDrawer);
  if (mask) mask.addEventListener("click", closeDrawer);
  if (sidebar) {
    sidebar.addEventListener("click", function (event) {
      if (event.target.closest("a") && window.innerWidth <= MOBILE) closeDrawer();
    });
  }

  var searchOpen = document.getElementById("search-open");
  if (searchOpen) {
    searchOpen.addEventListener("click", function () {
      if (window.innerWidth <= MOBILE) openDrawer();
      var input = document.getElementById("nav-search-input");
      if (input) input.focus();
    });
  }

  var closeBtn = document.getElementById("manual-close");
  if (closeBtn) {
    closeBtn.addEventListener("click", function () {
      if (window.AndroidManual && window.AndroidManual.closeManual) {
        window.AndroidManual.closeManual();
      } else {
        window.close();
      }
    });
  }

  // ------------------------------------------------------------ 主题
  var themeBtn = document.getElementById("theme-toggle");
  var sunSvg =
    '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" ' +
    'stroke-linecap="round"><circle cx="12" cy="12" r="4.2"/><path d="M12 2.5v2M12 19.5v2M2.5 12h2M19.5 12h2M5.2 5.2l1.4 1.4M17.4 17.4l1.4 1.4M18.8 5.2l-1.4 1.4M6.6 17.4l-1.4 1.4"/></svg>';
  var moonSvg =
    '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" ' +
    'stroke-linecap="round" stroke-linejoin="round"><path d="M20 14.5A8.2 8.2 0 1 1 9.5 4a6.6 6.6 0 0 0 10.5 10.5z"/></svg>';

  function applyTheme(theme) {
    document.documentElement.dataset.theme = theme;
    document.body.dataset.theme = theme;
    if (themeBtn) {
      themeBtn.innerHTML = theme === "dark" ? sunSvg : moonSvg;
      themeBtn.setAttribute("aria-label", theme === "dark" ? "切换到浅色" : "切换到深色");
    }
  }

  var stored = null;
  try { stored = localStorage.getItem("manual.theme"); } catch (e) { /* 忽略 */ }
  if (stored === "dark" || stored === "light") {
    applyTheme(stored);
  } else {
    var prefersDark = window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches;
    applyTheme(prefersDark ? "dark" : "light");
  }
  if (themeBtn) {
    themeBtn.addEventListener("click", function () {
      var next = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
      applyTheme(next);
      try { localStorage.setItem("manual.theme", next); } catch (e) { /* 忽略 */ }
    });
  }

  // ------------------------------------------------------------ 搜索
  var resultsBox = document.getElementById("search-results");
  var indexBody = document.getElementById("index-body");

  function highlight(text, query) {
    var safe = escapeHtml(text);
    if (!query) return safe;
    var lower = safe.toLowerCase();
    var ql = query.toLowerCase();
    var out = "";
    var index = 0;
    while (true) {
      var found = lower.indexOf(ql, index);
      if (found < 0) break;
      out += safe.slice(index, found) + "<mark>" + safe.slice(found, found + ql.length) + "</mark>";
      index = found + ql.length;
    }
    return out + safe.slice(index);
  }

  function runSearch(query) {
    if (!resultsBox || !window.MANUAL_SEARCH) return;
    var q = (query || "").trim();
    if (!q) {
      resultsBox.hidden = true;
      resultsBox.innerHTML = "";
      if (indexBody) indexBody.hidden = false;
      return;
    }
    var ql = q.toLowerCase();
    var hits = [];
    window.MANUAL_SEARCH.forEach(function (row) {
      var title = (row.t || "").toLowerCase();
      var body = (row.x || "").toLowerCase();
      var inTitle = title.indexOf(ql) >= 0;
      var inBody = body.indexOf(ql) >= 0;
      if (!inTitle && !inBody) return;
      var score = (inTitle ? 100 : 0) + (title.indexOf(ql) === 0 ? 20 : 0);
      hits.push({ row: row, score: score });
    });
    hits.sort(function (a, b) { return b.score - a.score; });
    if (indexBody) indexBody.hidden = true;
    resultsBox.hidden = false;
    resultsBox.innerHTML = "";

    resultsBox.appendChild(el("h2", null, "搜索结果 · " + hits.length + " 篇"));

    if (!hits.length) {
      resultsBox.appendChild(el("div", "no-result", "没有找到包含「" + q + "」的内容。"));
      return;
    }

    hits.slice(0, 30).forEach(function (hit) {
      var row = hit.row;
      var link = el("a", "result");
      link.href = root + row.p;

      var titleLine = el("div");
      titleLine.innerHTML =
        '<span class="r-title">' + highlight(row.t, q) + "</span>" +
        '<span class="r-meta">' + escapeHtml(row.s || "") + "</span>";
      link.appendChild(titleLine);

      var body = row.x || "";
      var at = body.toLowerCase().indexOf(ql);
      var snippet = at >= 0 ? body.slice(Math.max(0, at - 50), at + 110) : body.slice(0, 140);
      var snippetNode = el("div", "r-snippet");
      snippetNode.innerHTML = (at > 0 ? "…" : "") +
        highlight(snippet, q) + (snippet.length >= 140 ? "…" : "");
      link.appendChild(snippetNode);
      resultsBox.appendChild(link);
    });
  }

  function handleSearch(input) {
    var q = input.value.trim();
    if (isHome) {
      if (q) history.replaceState(null, "", "?q=" + encodeURIComponent(q));
      else history.replaceState(null, "", "index.html");
      runSearch(q);
      closeDrawer();
    } else {
      location.href = root + "index.html" + (q ? "?q=" + encodeURIComponent(q) : "");
    }
  }

  ["nav-search-form", "search-form"].forEach(function (id) {
    var form = document.getElementById(id);
    if (!form) return;
    form.addEventListener("submit", function (event) {
      event.preventDefault();
      var input = form.querySelector('input[type="search"]');
      if (input) handleSearch(input);
    });
  });

  if (isHome) {
    var initial = new URLSearchParams(location.search).get("q") || "";
    var heroInput = document.getElementById("search-input");
    var navInput = document.getElementById("nav-search-input");
    if (initial) {
      if (heroInput) heroInput.value = initial;
      if (navInput) navInput.value = initial;
      runSearch(initial);
    }
  }
})();
