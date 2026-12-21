/* shell-app.js —— P6 UI S2/S3/S4a：工作区壳交互（index.html / tasks.html 共用）
 * 职责：移动端侧栏开合、真实用户名问候、本月 Agent 配额取数、提交材料弹层（快捷卡按 tab 打开）。
 *       页面没有对应节点时各段自动跳过（tasks 页只用侧栏开合，不渲染问候/配额/弹层）。
 * 纪律：不新增依赖；不伪造数据（取不到一律「—」）；不改其他页；不接管任何提交/筛选逻辑。
 */
(function () {
  'use strict';

  /* ===== 0) 全站弹层锁滚动（2026-12-20 弹窗统一约定） =====
   * 单例 + 引用计数：多层弹层（提交弹层 / 确认框 / v7 面板）叠加时只锁一次，关到最外层才还原；
   * 还原的是锁之前的行内值，不硬写空串，避免覆盖别处样式；
   * 打开时按「视口宽 - 文档 clientWidth」补 padding-right（tokens.css 已 scrollbar-gutter: stable，
   * 常驻滚动条槽时该差值为 0，补偿自动不生效——两处都留着做双保险，页面不会横向跳）。 */
  (function () {
    if (window.mnScrollLock || !document.body) return;
    var depth = 0;
    var savedOverflow = '';
    var savedPad = '';
    function scrollbarGap() {
      var root = document.documentElement;
      return Math.max(0, window.innerWidth - root.clientWidth);
    }
    window.mnScrollLock = function () {
      if (depth++ > 0) return;
      savedOverflow = document.body.style.overflow;
      savedPad = document.body.style.paddingRight;
      document.body.style.overflow = 'hidden';
      var gap = scrollbarGap();
      if (gap > 0) {
        var current = parseFloat(window.getComputedStyle(document.body).paddingRight) || 0;
        document.body.style.paddingRight = (current + gap) + 'px';
      }
    };
    window.mnScrollUnlock = function () {
      if (depth === 0) return;
      depth--;
      if (depth > 0) return;
      document.body.style.overflow = savedOverflow;
      document.body.style.paddingRight = savedPad;
    };
  })();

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

  /* ===== 3) 本月 Agent 配额：GET /api/v1/quota（P4-C3 键 agent_calls_month） =====
   * 2026-12-20 统一口径（用户已定：额度提示放「设置页 + 工作台」两处）：
   *   - limit = null / 0 / 非数字（服务端「不限」）→ 明确显示「不限（0=不限；管理员账号不限）」；
   *   - 剩余 < 20% → 卡片高亮 + 一行「免费额度快用完了，可在设置页配置自己的 Key」；
   *     BYOK 未启用（GET /api/v1/user/keys → enabled:false，或接口取不到）→ 追加「联系管理员启用自带 Key」；
   *   - 取数失败 → 固定排查文案（指向 .env 三个配额变量），不再只写「暂不可用」。 */
  function loadAgentQuota() {
    var usedEl = document.getElementById('agentQuotaUsed');
    if (!usedEl) return;
    var limitEl = document.getElementById('agentQuotaLimit');
    var leftEl = document.getElementById('agentQuotaLeft');
    var barEl = document.getElementById('agentQuotaBar');
    var noteEl = document.getElementById('agentQuotaNote');
    var planEl = document.getElementById('agentQuotaPlan');
    var warnEl = document.getElementById('agentQuotaWarn');
    var barWrap = barEl ? barEl.parentElement : null;
    var cardEl = usedEl.closest ? usedEl.closest('.rail-card') : null;
    var QUOTA_FAIL_TEXT = '读取失败：检查 .env 的 QUOTA_MINUTES_PER_DAY/QUOTA_TASKS_PER_DAY 与 FREE_AGENT_CALLS_PER_MONTH';
    var LOW_TEXT = '免费额度快用完了，可在设置页配置自己的 Key';
    var LOW_NEED_BYOK_TEXT = LOW_TEXT + '；联系管理员启用自带 Key';

    function setText(el, text) { if (el) el.textContent = text; }
    function setLow(on) { if (cardEl) cardEl.classList.toggle('is-low', !!on); }
    function setWarn(text) {
      if (!warnEl) return;
      warnEl.textContent = text || '';
      warnEl.hidden = !text;
    }
    function fail() {
      setText(usedEl, '—');
      setText(limitEl, '/ — 次');
      setText(leftEl, '—');
      setText(noteEl, QUOTA_FAIL_TEXT);
      setLow(false);
      setWarn('');
      if (barEl) barEl.style.width = '0%';
      if (barWrap) barWrap.hidden = true;
    }

    /* BYOK 是否可用：只有 enabled === true 才算；接口失败/401 一律按未启用处理（只影响提示文案） */
    function probeByok(cb) {
      getJson('api/v1/user/keys').then(function (data) {
        cb(!!(data && data.__httpStatus === 200 && data.enabled === true));
      }, function () { cb(false); });
    }

    if (typeof getJson !== 'function') { fail(); return; }
    getJson('api/v1/quota').then(function (data) {
      if (!data || data.__httpStatus !== 200 || !data.agent_calls_month) { fail(); return; }
      /* D-423：免费额度按平台 AI 成本（元）计；旧接口无 free_budget 时回退到次数口径 */
      var fb = data.free_budget;
      if (fb && fb.unlimited === false && fb.limit_cny !== null && fb.limit_cny !== undefined) {
        var usedCny = Number(fb.used_cny);
        var limCny = Number(fb.limit_cny);
        usedCny = isFinite(usedCny) ? usedCny : 0;
        var remainCny = Math.max(0, limCny - usedCny);
        setText(usedEl, '¥' + usedCny.toFixed(4));
        setText(limitEl, '/ ¥' + limCny.toFixed(2));
        setText(leftEl, '¥' + remainCny.toFixed(4));
        if (barWrap) barWrap.hidden = false;
        if (barEl) barEl.style.width = Math.min(100, Math.round(usedCny * 100 / limCny)) + '%';
        setText(noteEl, '免费额度 · 平台承担（AI 成本）');
        setLow(false);
        setWarn('');
        if (limCny > 0 && remainCny / limCny < 0.2) {
          setLow(true);
          setWarn(LOW_TEXT);
          probeByok(function (enabled) { if (!enabled) setWarn(LOW_NEED_BYOK_TEXT); });
        }
        if (planEl) planEl.textContent = 'FREE';
        return;
      }
      var a = data.agent_calls_month;
      var used = Number(a.used);
      used = isFinite(used) ? used : 0;
      setText(usedEl, String(used));
      setLow(false);
      setWarn('');

      var rawLimit = a.limit;
      var limit = Number(rawLimit);
      var unlimited = rawLimit === null || rawLimit === undefined || !isFinite(limit) || limit <= 0;
      if (unlimited) {
        setText(limitEl, '次 · 不限');
        setText(leftEl, '不限');
        setText(noteEl, '不限（0=不限；管理员账号不限）');
        if (barEl) barEl.style.width = '0%';
        if (barWrap) barWrap.hidden = true;
      } else {
        var remain = (a.remaining === null || a.remaining === undefined) ? null : Number(a.remaining);
        setText(limitEl, '/ ' + limit + ' 次');
        setText(leftEl, remain !== null && isFinite(remain) ? remain + ' 次' : '—');
        if (barWrap) barWrap.hidden = false;
        if (barEl) {
          var pct = Math.min(100, Math.max(0, Math.round(used * 100 / limit)));
          barEl.style.width = pct + '%';
        }
        setText(noteEl, '免费额度 · 任务与对话合计');
        var left = (remain !== null && isFinite(remain)) ? remain : Math.max(0, limit - used);
        if (left / limit < 0.2) { /* 剩余 < 20%：高亮 + 一行配置提示（BYOK 已启用就只留前半句） */
          setLow(true);
          setWarn(LOW_TEXT);
          probeByok(function (enabled) { if (!enabled) setWarn(LOW_NEED_BYOK_TEXT); });
        }
      }

      if (planEl && data.plan) {
        var plan = String(data.plan).toUpperCase();
        if (plan === 'FREE') planEl.textContent = 'FREE';
        else if (plan === 'SUBSCRIPTION') planEl.textContent = 'PLAN';
        else if (plan === 'BYOK') planEl.textContent = 'BYOK';
        else planEl.textContent = plan;
      }
    }, fail);
  }
  loadAgentQuota();
  window.mnRefreshAgentQuota = loadAgentQuota;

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
      /* 2026-12-20：先定 tab（内容/隐藏态）再显示弹层——反序会先渲染旧 tab 一帧，看起来是「闪一下」 */
      setTab(name);
      modal.hidden = false;
      /* 锁滚动统一走 mnScrollLock（overflow hidden + padding-right 补偿；移动端同样生效） */
      if (window.mnScrollLock) window.mnScrollLock(); else document.body.style.overflow = 'hidden';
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
      if (window.mnScrollUnlock) window.mnScrollUnlock(); else document.body.style.overflow = '';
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
