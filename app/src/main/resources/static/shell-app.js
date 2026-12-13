/* shell-app.js —— P6 UI S2：工作区壳交互（只服务 index.html）
 * 职责：移动端侧栏开合、真实用户名问候、本月 Agent 配额取数、快捷卡跳到原有表单。
 * 纪律：不新增依赖；不伪造数据（取不到一律「—」）；不改其他页；不接管任何提交逻辑。
 */
(function () {
  'use strict';

  /* ===== 1) 移动端侧栏：汉堡开合 + 遮罩 + Esc + 断点复位 ===== */
  var body = document.body;
  var toggle = document.getElementById('mnNavToggle');
  var sidebar = document.getElementById('mnSidebar');
  var backdrop = document.getElementById('mnSideBackdrop');
  var mobileMq = window.matchMedia('(max-width: 900px)');

  function navOpen() { return body.classList.contains('shell-nav-open'); }

  function setNav(open, restoreFocus) {
    body.classList.toggle('shell-nav-open', !!open);
    if (toggle) {
      toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
      toggle.setAttribute('aria-label', open ? '关闭工作区导航' : '打开工作区导航');
    }
    if (open) {
      var first = sidebar && sidebar.querySelector('.side-item[aria-current="page"], .side-item, a, button');
      if (first) {
        setTimeout(function () { try { first.focus({ preventScroll: true }); } catch (e) { first.focus(); } }, 140);
      }
    } else if (restoreFocus && toggle) {
      try { toggle.focus({ preventScroll: true }); } catch (e) { toggle.focus(); }
    }
  }

  if (toggle && sidebar && backdrop) {
    toggle.addEventListener('click', function () { setNav(!navOpen()); });
    backdrop.addEventListener('click', function () { setNav(false, true); });
    sidebar.addEventListener('click', function (e) {
      if (e.target.closest('a') && mobileMq.matches) setNav(false);
    });
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape' && navOpen()) { e.stopPropagation(); setNav(false, true); }
    });
    var onBreakpoint = function (e) { if (!e.matches && navOpen()) setNav(false); };
    if (mobileMq.addEventListener) mobileMq.addEventListener('change', onBreakpoint);
    else if (mobileMq.addListener) mobileMq.addListener(onBreakpoint);
  }

  /* ===== 2) 问候：用登录态里的真实用户名；取不到写「你好」 ===== */
  (function () {
    var hello = document.getElementById('helloLine');
    if (!hello) return;
    var user = (typeof mnCurrentUser === 'function') ? mnCurrentUser() : null;
    var name = (user && user.username) ? String(user.username).trim() : '';
    var hour = new Date().getHours();
    var word = hour < 6 ? '夜深了' : (hour < 12 ? '早上好' : (hour < 14 ? '中午好' : (hour < 18 ? '下午好' : '晚上好')));
    hello.textContent = name ? (word + '，' + name + '。') : '你好。';

    var avatar = document.querySelector('[data-shell-avatar]');
    if (avatar) {
      var initial = '你';
      if (name) {
        var m = name.match(/[A-Za-z\u4e00-\u9fa5]/);
        initial = m ? m[0].toUpperCase() : '你';
      }
      avatar.textContent = initial;
    }
  })();

  /* ===== 3) 本月 Agent 配额：GET /api/v1/quota（P4-C3 键 agent_calls_month） ===== */
  (function () {
    var usedEl = document.getElementById('agentQuotaUsed');
    if (!usedEl) return;
    var limitEl = document.getElementById('agentQuotaLimit');
    var leftEl = document.getElementById('agentQuotaLeft');
    var barEl = document.getElementById('agentQuotaBar');
    var noteEl = document.getElementById('agentQuotaNote');
    var planEl = document.getElementById('agentQuotaPlan');
    var barWrap = barEl ? barEl.parentElement : null;

    function setText(el, text) { if (el) el.textContent = text; }
    function fail() {
      setText(usedEl, '—');
      setText(limitEl, '/ — 次');
      setText(leftEl, '—');
      setText(noteEl, '配额暂不可用（显示 —，不估算）');
      if (barEl) barEl.style.width = '0%';
      if (barWrap) barWrap.hidden = true;
    }

    if (typeof getJson !== 'function') { fail(); return; }
    getJson('api/v1/quota').then(function (data) {
      if (!data || data.__httpStatus !== 200 || !data.agent_calls_month) { fail(); return; }
      var a = data.agent_calls_month;
      var used = Number(a.used);
      used = isFinite(used) ? used : 0;
      setText(usedEl, String(used));

      if (a.limit === null || a.limit === undefined) {
        setText(limitEl, '次 · 不限');
        setText(leftEl, '不限');
        if (barEl) barEl.style.width = '0%';
        if (barWrap) barWrap.hidden = true;
        setText(noteEl, '当前账号不限额度；用量按真实调用累计。');
      } else {
        var limit = Number(a.limit);
        var remain = (a.remaining === null || a.remaining === undefined) ? null : Number(a.remaining);
        setText(limitEl, '/ ' + (isFinite(limit) ? limit : '—') + ' 次');
        setText(leftEl, remain !== null && isFinite(remain) ? remain + ' 次' : '—');
        if (barWrap) barWrap.hidden = false;
        if (barEl) {
          var pct = (isFinite(limit) && limit > 0) ? Math.min(100, Math.max(0, Math.round(used * 100 / limit))) : 0;
          barEl.style.width = pct + '%';
        }
        setText(noteEl, '免费额度 · 任务与对话合计');
      }

      if (planEl && data.plan) {
        var plan = String(data.plan).toUpperCase();
        if (plan === 'FREE') planEl.textContent = 'FREE';
        else if (plan === 'SUBSCRIPTION') planEl.textContent = 'PLAN';
        else if (plan === 'BYOK') planEl.textContent = 'BYOK';
        else planEl.textContent = plan;
      }
    }, fail);
  })();

  /* ===== 4) 快捷卡：滚到原有表单并聚焦（不新增提交入口，不触发文件选择器） ===== */
  (function () {
    var reduced = window.matchMedia('(prefers-reduced-motion: reduce)');
    var map = {
      file: { id: 'dropZone' },
      paste: { id: 'pasteText', open: 'pasteBox' },
      link: { id: 'linkUrl' }
    };
    Array.prototype.forEach.call(document.querySelectorAll('[data-jump]'), function (btn) {
      btn.addEventListener('click', function () {
        var cfg = map[btn.getAttribute('data-jump')];
        if (!cfg) return;
        var target = document.getElementById(cfg.id);
        if (!target) return;
        if (cfg.open) {
          var box = document.getElementById(cfg.open);
          if (box && box.tagName === 'DETAILS') box.open = true;
        }
        var host = target.closest('.inlet, .example-panel, .panel, .submit-section') || target;
        try {
          host.scrollIntoView({ behavior: reduced.matches ? 'auto' : 'smooth', block: 'center' });
        } catch (e) { host.scrollIntoView(); }
        setTimeout(function () {
          try { target.focus({ preventScroll: true }); } catch (e) { target.focus(); }
        }, reduced.matches ? 0 : 320);
      });
    });
  })();
})();