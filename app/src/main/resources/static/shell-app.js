/* shell-app.js —— P6 UI S2/S3/S4a：工作区壳交互（index.html / tasks.html 共用）
 * 职责：移动端侧栏开合、真实用户名问候、本月 Agent 配额取数、提交材料弹层（快捷卡按 tab 打开）。
 *       页面没有对应节点时各段自动跳过（tasks 页只用侧栏开合，不渲染问候/配额/弹层）。
 * 纪律：不新增依赖；不伪造数据（取不到一律「—」）；不改其他页；不接管任何提交/筛选逻辑。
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

  /* ===== 4) 提交材料弹层（S3）：快捷卡按 tab 打开；焦点进弹层；Esc / 遮罩关闭；关闭回触发按钮 ===== */
  (function () {
    var modal = document.getElementById('submitModal');
    if (!modal) return;
    var dialog = document.getElementById('submitDialog');
    var closeBtn = document.getElementById('submitClose');
    var triggers = Array.prototype.slice.call(document.querySelectorAll('[data-jump]'));
    var tabs = Array.prototype.slice.call(modal.querySelectorAll('[data-submit-tab]'));
    var panelByTab = {};
    tabs.forEach(function (tab) {
      var panel = document.getElementById(tab.getAttribute('aria-controls'));
      if (panel) panelByTab[tab.getAttribute('data-submit-tab')] = panel;
    });
    /* 打开后焦点落点：文件/直链/录音/粘贴各自第一个可操作控件 */
    var focusIdByTab = { file: 'dropZone', link: 'linkUrl', rec: 'recBtn', paste: 'pasteText' };
    var reduced = window.matchMedia('(prefers-reduced-motion: reduce)');
    var openTab = null;
    var lastTrigger = null;

    function focusEl(el) {
      if (!el) return;
      try { el.focus({ preventScroll: true }); } catch (e) { try { el.focus(); } catch (e2) { /* 忽略 */ } }
    }

    function setTab(name) {
      if (!panelByTab[name]) name = 'file';
      tabs.forEach(function (tab) {
        var on = tab.getAttribute('data-submit-tab') === name;
        tab.setAttribute('aria-selected', on ? 'true' : 'false');
        tab.setAttribute('tabindex', on ? '0' : '-1');
        tab.classList.toggle('on', on);
      });
      Object.keys(panelByTab).forEach(function (key) {
        panelByTab[key].hidden = key !== name;
      });
    }

    function focusInitial(name) {
      var target = document.getElementById(focusIdByTab[name] || '');
      if (!target || !target.getClientRects().length) target = dialog;
      focusEl(target);
    }

    function open(name, trigger) {
      if (!panelByTab[name]) name = 'file';
      openTab = name;
      lastTrigger = trigger || document.activeElement;
      setTab(name);
      modal.hidden = false;
      document.body.classList.add('submit-modal-open');
      window.requestAnimationFrame(function () { modal.classList.add('is-open'); });
      setTimeout(function () {
        if (openTab !== name) return; /* 期间已关闭/换 tab：不再抢焦点 */
        focusInitial(name);
      }, reduced.matches ? 0 : 40);
    }

    function close(restoreFocus) {
      if (!openTab) return;
      openTab = null;
      modal.classList.remove('is-open');
      modal.hidden = true;
      document.body.classList.remove('submit-modal-open');
      if (restoreFocus && lastTrigger) focusEl(lastTrigger);
      lastTrigger = null;
    }

    function visibleFocusables() {
      var nodes = dialog.querySelectorAll('a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])');
      return Array.prototype.filter.call(nodes, function (el) {
        return el.tabIndex >= 0 && !el.closest('[hidden]') && el.getClientRects().length > 0;
      });
    }

    function trapTab(e) {
      var list = visibleFocusables();
      if (!list.length) return;
      var first = list[0];
      var last = list[list.length - 1];
      if (e.shiftKey) {
        if (document.activeElement === first || document.activeElement === dialog) {
          e.preventDefault();
          focusEl(last);
        }
      } else if (document.activeElement === last) {
        e.preventDefault();
        focusEl(first);
      }
    }

    triggers.forEach(function (btn) {
      btn.addEventListener('click', function () {
        open(btn.getAttribute('data-jump'), btn);
      });
    });

    /* ARIA tabs：点击切换；左右/上下方向键 + Home/End 在 tab 间移动（焦点跟随） */
    tabs.forEach(function (tab, idx) {
      tab.addEventListener('click', function () {
        setTab(tab.getAttribute('data-submit-tab'));
      });
      tab.addEventListener('keydown', function (e) {
        var next = null;
        if (e.key === 'ArrowRight' || e.key === 'ArrowDown') next = tabs[(idx + 1) % tabs.length];
        else if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') next = tabs[(idx - 1 + tabs.length) % tabs.length];
        else if (e.key === 'Home') next = tabs[0];
        else if (e.key === 'End') next = tabs[tabs.length - 1];
        if (!next) return;
        e.preventDefault();
        setTab(next.getAttribute('data-submit-tab'));
        focusEl(next);
      });
    });

    if (closeBtn) closeBtn.addEventListener('click', function () { close(true); });
    modal.addEventListener('click', function (e) {
      if (e.target.closest('[data-submit-close]')) close(true);
    });

    document.addEventListener('keydown', function (e) {
      if (!openTab) return;
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(true); return; }
      if (e.key === 'Tab') trapTab(e);
    });
  })();
})();