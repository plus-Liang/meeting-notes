/* 核心层：DOM 引用、工具函数、认证/额度/材料加载、提示、气泡骨架、页面壳装配与启动
 * 由 agent-preview.html 原内联脚本按职责纯机械搬迁（P6 技术债拆分），
 * 未改任何 API/文案/DOM/样式/事件逻辑；跨文件调用统一经 window.AgentPage 挂载。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function loadCards() { return AP.loadCards.apply(this, arguments); }
  function loadHistory() { return AP.loadHistory.apply(this, arguments); }
  function newChat() { return AP.newChat.apply(this, arguments); }
  function start() { return AP.start.apply(this, arguments); }
  function updateComposer() { return AP.updateComposer.apply(this, arguments); }

/* P6-C2（t4）：Agent 页接真实数据。
 * 数据来源只有 A 的三个代理端点（POST/GET/retry /api/v1/agent/sessions）+ 既有只读端点：
 *   GET api/v1/tasks?status=DONE&limit=20（材料下拉）、GET api/v1/quota（侧栏额度）。
 * 纪律：不调任何写接口（不写回待办）；所有数字取自接口，取不到一律「—」，不回落演示数据；
 *       轮询 3 秒、终态即停、超过 150 秒停止自动轮询（契约 §5.3）；失败文案逐字用接口返回的 message。
 */

  var STATUS_LABEL = { queued: '排队中', running: '分析中', succeeded: '已完成', failed: '未完成' };
  var POLL_MS = 3000;
  var POLL_TIMEOUT_MS = 150000;
  /* 这些请求层错误再点一次也不会成功（契约 §5.1「可重试」列为否的项） */
  var NO_RETRY_CODES = {
    INVALID_PARAM: 1, UNSUPPORTED_GOAL: 1, TASK_NOT_FOUND: 1,
    SESSION_NOT_FOUND: 1, AGENT_QUOTA_EXCEEDED: 1
  };

  var state = {
    materials: [],
    materialId: null,
    busy: false,
    active: null,
    /* P1a：回答历史（列表 / 勾选两条合并） */
    history: { items: [], loading: false, error: '', selected: [], open: true },
    merging: false,
    /* P2b：汇总卡（列表 / 详情弹窗 / 软删） */
    cards: { items: [], loading: false, error: '', openId: null, detail: null, deleting: false, confirmTimer: null },
    /* P6-WRITEBACK：汇总卡 → 指定任务待办（默认不勾选；只追加，不覆盖） */
    wb: { open: false, card: null, items: [], selected: [], tasks: [], taskId: null,
          loading: false, submitting: false, step: 'pick', error: '', ok: '', q: '' },
    /* P0 多选：已选笔记（{id,title,type}）+ 弹窗临时状态 */
    picked: [],
    /* P3a：已选笔记集（{id,name,item_count}）；与 picked 互斥 */
    pickedCollection: null,
    /* P3b 知识库问答：模式切换 + 单次问答状态（loading/answer/sources/stats/error） */
    kb: { mode: 'materials', loading: false, answered: false, question: '',
          answer: '', sources: [], stats: null, error: '' },
    picker: { open: false, loaded: false, loading: false, items: null, type: 'all', q: '', selected: [],
              mode: 'materials', collections: null, collectionsLoaded: false, collectionsLoading: false,
              collectionQ: '', collectionSelected: null,
              collForm: { mode: '', id: null, name: '', desc: '' },
              deleteConfirmId: null, deleteTimer: null,
              add: { active: false, collection: null, items: null, selected: [], loading: false, q: '' } }
  };

  function $(id) { return document.getElementById(id); }
  var emptyEl = $('empty');
  var chatEl = $('chat');
  var stageEl = $('stage');
  var toastEl = $('toast');
  var selectEl = $('materialSelect');
  var materialHintEl = $('materialHint');
  var goalNoteTextEl = $('goalNoteText');
  var reloadEl = $('reloadMaterials');
  var emptyTipEl = $('emptyTip');
  var quotaCountEl = $('quotaCount');
  var quotaBarEl = $('quotaBar');
  var quotaNoteEl = $('quotaNote');
  var userNameEl = $('userName');
  var userAvatarEl = $('userAvatar');
  var userRoleEl = $('userRole');
  var goalButtons = Array.prototype.slice.call(document.querySelectorAll('#suggest button'));

  var GOAL_LABEL = {
    action_items: '整理待办', weekly: '本周回顾', study_plan: '复习计划', ask: '多材料提问'
  };

  var toastTimer = null;
  function toast(msg) {
    toastEl.textContent = msg;
    toastEl.classList.add('on');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { toastEl.classList.remove('on'); }, 2100);
  }

  function esc(value) {
    return String(value === null || value === undefined ? '' : value)
      .replace(/[&<>"']/g, function (c) {
        return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
      });
  }
  function isNum(v) { return typeof v === 'number' && isFinite(v); }
  function intText(v) { return isNum(v) ? String(Math.trunc(v)) : '—'; }
  function secText(ms) {
    if (!isNum(ms) || ms < 0) return '—';
    if (ms < 60000) return (ms / 1000).toFixed(1) + ' 秒';
    var m = Math.floor(ms / 60000);
    var s = Math.round((ms % 60000) / 1000);
    return m + ' 分 ' + (s < 10 ? '0' + s : s) + ' 秒';
  }
  function terminal(status) { return status === 'succeeded' || status === 'failed'; }
  function scrollStage() { if (stageEl) stageEl.scrollTop = stageEl.scrollHeight; }

  /* ---------- 统一请求：apiFetch（带登录令牌、401 跳登录） + 状态码 + 解析错误兜底 ---------- */
  function reqJson(method, url, body) {
    var opts = { method: method, headers: {} };
    if (body !== undefined && body !== null) {
      opts.headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(body);
    }
    var call = (typeof apiFetch === 'function') ? apiFetch(url, opts) : fetch(url, opts);
    return call.then(function (resp) {
      return resp.text().then(function (text) {
        var data = {};
        if (text) {
          try {
            data = JSON.parse(text);
          } catch (e) {
            data = {};
          }
        }
        if (!data || typeof data !== 'object') data = {};
        data.__httpStatus = resp.status;
        var retryAfter = resp.headers ? resp.headers.get('Retry-After') : null;
        if (retryAfter) data.__retryAfter = retryAfter;
        return data;
      }, function () {
        return { __httpStatus: resp.status };
      });
    }, function () {
      return { __httpStatus: 0 };
    });
  }

  /* ---------- 侧栏：真实用户与实时额度（GET api/v1/quota） ---------- */
  function paintUser(user) {
    var name = (user && user.username) ? String(user.username).trim() : '';
    userNameEl.textContent = name || '未登录';
    userAvatarEl.textContent = name ? name.slice(0, 1).toUpperCase() : '?';
    userRoleEl.textContent = (user && user.role === 'ADMIN') ? '管理员' : '个人工作区';
  }

  function renderUser() {
    var user = (typeof mnCurrentUser === 'function') ? mnCurrentUser() : null;
    if (user && user.username) { paintUser(user); return; }
    paintUser(null);
    /* 本地只存了令牌（换浏览器/清过 mn_user）时，沿用 auth.js 的兜底：只读一次 /auth/me */
    if (typeof mnGetToken === 'function' && mnGetToken()) {
      reqJson('GET', 'api/v1/auth/me').then(function (me) {
        if (me.__httpStatus === 200 && me.username) paintUser(me);
      });
    }
  }

  function renderQuota(meter) {
    if (!meter || !isNum(meter.used)) { quotaFail(); return; }
    var used = Math.max(0, Number(meter.used));
    var limit = (meter.limit === null || meter.limit === undefined) ? null : Number(meter.limit);
    if (limit === null || !isFinite(limit)) {
      quotaCountEl.textContent = intText(used) + ' / 不限';
      quotaBarEl.style.width = '0%';
      quotaNoteEl.textContent = '当前账号不限额度 · 用量按真实调用累计';
      return;
    }
    quotaCountEl.textContent = intText(used) + ' / ' + intText(limit);
    quotaBarEl.style.width = (limit > 0 ? Math.min(100, Math.round(used * 100 / limit)) : 0) + '%';
    quotaNoteEl.textContent = '免费额度 · 任务与对话合计';
  }

  function quotaFail() {
    quotaCountEl.textContent = '— / —';
    quotaBarEl.style.width = '0%';
    quotaNoteEl.textContent = '配额暂不可用（显示 —，不估算）';
  }

  function loadQuota() {
    return reqJson('GET', 'api/v1/quota').then(function (data) {
      if (data.__httpStatus === 200 && data.agent_calls_month) renderQuota(data.agent_calls_month);
      else quotaFail();
    });
  }

  /* ---------- 材料下拉：既有 GET api/v1/tasks?status=DONE ---------- */
  function materialName(id) {
    for (var i = 0; i < state.materials.length; i++) {
      if (Number(state.materials[i].id) === Number(id)) {
        var m = state.materials[i];
        return String(m.display_name || m.ai_title || m.original_name || ('材料 #' + m.id));
      }
    }
    return '材料 #' + id;
  }

  function setGoalEnabled(on) {
    goalButtons.forEach(function (btn) { btn.disabled = !on; });
  }

  function renderMaterials(items) {
    state.materials = items;
    selectEl.innerHTML = '';
    items.forEach(function (item) {
      var opt = document.createElement('option');
      opt.value = String(item.id);
      opt.textContent = String(item.display_name || item.ai_title || item.original_name || ('材料 #' + item.id)) + ' · #' + item.id;
      selectEl.appendChild(opt);
    });
    selectEl.disabled = false;
    state.materialId = Number(items[0].id);
    selectEl.value = String(state.materialId);
    materialHintEl.textContent = '共 ' + items.length + ' 条已完成材料';
    emptyTipEl.hidden = true;
    reloadEl.hidden = true;
    goalNoteTextEl.textContent = '在底部选材料，再点上面任意目标';
    setGoalEnabled(!state.busy);
  }

  function materialsEmpty() {
    state.materials = [];
    state.materialId = null;
    selectEl.innerHTML = '<option value="">没有已完成的材料</option>';
    selectEl.disabled = true;
    materialHintEl.textContent = '没有处理完成的材料';
    emptyTipEl.hidden = false;
    reloadEl.hidden = true;
    goalNoteTextEl.textContent = '还没有可用的材料';
    setGoalEnabled(false);
  }

  function materialsFailed() {
    state.materials = [];
    state.materialId = null;
    selectEl.innerHTML = '<option value="">材料加载失败</option>';
    selectEl.disabled = true;
    materialHintEl.textContent = '材料加载失败（显示 —，不估算）';
    emptyTipEl.hidden = true;
    reloadEl.hidden = false;
    goalNoteTextEl.textContent = '材料列表加载失败';
    setGoalEnabled(false);
  }

  function loadMaterials() {
    setGoalEnabled(false);
    emptyTipEl.hidden = true;
    reloadEl.hidden = true;
    goalNoteTextEl.textContent = '正在加载材料…';
    materialHintEl.textContent = '材料加载中…';
    return reqJson('GET', 'api/v1/tasks?status=DONE&limit=20').then(function (data) {
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        if (data.items.length) renderMaterials(data.items);
        else materialsEmpty();
      } else if (data.__httpStatus === 401) {
        goalNoteTextEl.textContent = '登录已失效，正在返回登录页…';
      } else {
        materialsFailed();
      }
    });
  }

  /* ---------- 会话气泡 ---------- */
  function addUserBubble(label, taskId) {
    var el = document.createElement('div');
    el.className = 'msg user';
    el.innerHTML = '<div class="msg-avatar">你</div><div class="bubble">' + esc(label) +
      '<div class="ask-meta">材料 #' + esc(taskId) + '</div></div>';
    chatEl.appendChild(el);
  }

  function addAgentBubble() {
    var el = document.createElement('div');
    el.className = 'msg agent';
    el.innerHTML = '<div class="msg-avatar">AI</div><div class="bubble">' +
      '<div class="run-head"><span class="chip queued" data-role="chip">提交中</span>' +
      '<span class="run-meta" data-role="meta"></span></div>' +
      '<div data-role="body"></div></div>';
    chatEl.appendChild(el);
    scrollStage();
    return el;
  }

  function part(ui, role) { return ui.querySelector('[data-role="' + role + '"]'); }
  function setChip(ui, status, text) {
    var chip = part(ui, 'chip');
    chip.className = 'chip ' + status;
    chip.textContent = text;
  }
  function setMeta(ui, text) { part(ui, 'meta').textContent = text; }
  function setBody(ui, html) { part(ui, 'body').innerHTML = html; scrollStage(); }
  function loadingBody(text) {
    return '<div class="typing"><i></i><i></i><i></i></div><div class="run-note">' + esc(text) + '</div>';
  }

  /* ---------- 页面壳事件 + 启动 ----------
   * 原脚本里这些语句位于所有声明之后顺序执行；拆分后仍由最后加载的脚本在末尾调用 boot()，
   * 因此事件绑定顺序（picker → 历史 → 汇总卡/写回 → 知识库 → 页面壳）与原脚本完全一致。 */
  function bindShell() {
    /* ---------- 事件 ---------- */
    goalButtons.forEach(function (btn) {
      btn.addEventListener('click', function () {
        start(btn.getAttribute('data-goal'), btn.getAttribute('data-label'), null, false);
      });
    });
    selectEl.addEventListener('change', function () {
      var value = Number(selectEl.value);
      state.materialId = isFinite(value) && value > 0 ? value : null;
      if (state.materialId) goalNoteTextEl.textContent = '已选：' + materialName(state.materialId) + ' · 再点上面任意目标';
    });
    reloadEl.addEventListener('click', loadMaterials);
    $('newChat').addEventListener('click', function () {
      newChat();
      toast('已开始新对话');
    });

    /* P6 UI S6：移动端汉堡 / 抽屉（≤900 显示按钮；Esc、点遮罩、点导航后关闭） */
    (function initNav() {
      var body = document.body;
      var toggle = $('navToggle');
      var backdrop = $('navBackdrop');
      var sidebar = $('agentSidebar');
      if (!toggle || !backdrop || !sidebar) return;
      function isOpen() { return body.classList.contains('nav-open'); }
      function setOpen(open, focusToggle) {
        body.classList.toggle('nav-open', !!open);
        toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
        if (open) {
          var first = sidebar.querySelector('a');
          if (first) first.focus();
        } else if (focusToggle) {
          toggle.focus();
        }
      }
      toggle.addEventListener('click', function () { setOpen(!isOpen(), true); });
      backdrop.addEventListener('click', function () { setOpen(false, true); });
      document.addEventListener('keydown', function (e) {
        if (e.key === 'Escape' && isOpen()) setOpen(false, true);
      });
      sidebar.addEventListener('click', function (e) {
        if (e.target.closest('a') && isOpen()) setOpen(false, false);
      });
      window.addEventListener('resize', function () {
        if (window.innerWidth > 900 && isOpen()) setOpen(false, false);
      });
    })();
  }

  function boot() {
    bindShell();

    /* ---------- 启动 ---------- */
    renderUser();
    loadQuota();
    loadMaterials();
    loadHistory();
    loadCards();
    updateComposer();
  }

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.$ = $;
  AP.GOAL_LABEL = GOAL_LABEL;
  AP.NO_RETRY_CODES = NO_RETRY_CODES;
  AP.POLL_MS = POLL_MS;
  AP.POLL_TIMEOUT_MS = POLL_TIMEOUT_MS;
  AP.STATUS_LABEL = STATUS_LABEL;
  AP.addAgentBubble = addAgentBubble;
  AP.addUserBubble = addUserBubble;
  AP.bindShell = bindShell;
  AP.boot = boot;
  AP.chatEl = chatEl;
  AP.emptyEl = emptyEl;
  AP.emptyTipEl = emptyTipEl;
  AP.esc = esc;
  AP.goalButtons = goalButtons;
  AP.goalNoteTextEl = goalNoteTextEl;
  AP.intText = intText;
  AP.isNum = isNum;
  AP.loadMaterials = loadMaterials;
  AP.loadQuota = loadQuota;
  AP.loadingBody = loadingBody;
  AP.materialHintEl = materialHintEl;
  AP.materialName = materialName;
  AP.materialsEmpty = materialsEmpty;
  AP.materialsFailed = materialsFailed;
  AP.paintUser = paintUser;
  AP.part = part;
  AP.quotaBarEl = quotaBarEl;
  AP.quotaCountEl = quotaCountEl;
  AP.quotaFail = quotaFail;
  AP.quotaNoteEl = quotaNoteEl;
  AP.reloadEl = reloadEl;
  AP.renderMaterials = renderMaterials;
  AP.renderQuota = renderQuota;
  AP.renderUser = renderUser;
  AP.reqJson = reqJson;
  AP.scrollStage = scrollStage;
  AP.secText = secText;
  AP.selectEl = selectEl;
  AP.setBody = setBody;
  AP.setChip = setChip;
  AP.setGoalEnabled = setGoalEnabled;
  AP.setMeta = setMeta;
  AP.stageEl = stageEl;
  AP.state = state;
  AP.terminal = terminal;
  AP.toast = toast;
  AP.toastEl = toastEl;
  AP.toastTimer = toastTimer;
  AP.userAvatarEl = userAvatarEl;
  AP.userNameEl = userNameEl;
  AP.userRoleEl = userRoleEl;
})(window.AgentPage = window.AgentPage || {});
