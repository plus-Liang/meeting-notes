/* 核心层：DOM 引用、工具函数、认证/额度/材料加载、提示、气泡骨架、页面壳装配与启动
 * 由 agent-preview.html 原内联脚本按职责纯机械搬迁（P6 技术债拆分），
 * 未改任何 API/文案/DOM/样式/事件逻辑；跨文件调用统一经 window.AgentPage 挂载。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function loadHistory() { return AP.loadHistory.apply(this, arguments); }
  function newChat() { return AP.newChat.apply(this, arguments); }
  function updateComposer() { return AP.updateComposer.apply(this, arguments); }

/* P6-C2（t4）：Agent 页接真实数据。
 * 数据来源只有 A 的三个代理端点（POST/GET/retry /api/v1/agent/sessions）+ 既有只读端点：
 *   GET api/v1/tasks?status=DONE&limit=20（材料列表）、GET api/v1/quota（侧栏额度，首屏由 shell-app.js 取数）。
 * 纪律：不调任何写接口；所有数字取自接口，取不到一律「—」，不回落演示数据；
 *       轮询 3 秒、终态即停、超过 150 秒停止自动轮询（契约 §5.3）；失败文案逐字用接口返回的 message。
 */

  var STATUS_LABEL = { queued: '排队中', running: '分析中', succeeded: '已完成', failed: '未完成' };
  var POLL_MS = 3000;
  var POLL_TIMEOUT_MS = 150000;
  /* 这些请求层错误再点一次也不会成功（契约 §5.1「可重试」列为否的项） */
  var NO_RETRY_CODES = {
    INVALID_PARAM: 1, TASK_NOT_FOUND: 1,
    SESSION_NOT_FOUND: 1, AGENT_QUOTA_EXCEEDED: 1
  };

  var state = {
    materials: [],
    busy: false,
    active: null,
    /* P1a：回答历史（列表 / 勾选两条合并） */
  history: { items: [], loading: false, error: '', selected: [], open: false },
    merging: false,
    /* P0 多选：已选笔记（{id,title,type}）+ 弹窗临时状态 */
    picked: [],
    /* P3a：已选笔记集（{id,name,item_count}）；与 picked 互斥 */
    pickedCollection: null,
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

  /* D-424：脚本拆分后 setMode 丢失，恢复/新对话调用会抛错；保留单一 materials 模式 */
  function setMode(mode) {
    state.mode = mode || 'materials';
  }
  var stageEl = $('stage');
  var toastEl = $('toast');
  var materialHintEl = $('materialHint');
  var materialNoteTextEl = $('materialNoteText');
  var reloadEl = $('reloadMaterials');
  var emptyTipEl = $('emptyTip');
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
  /* 统一错误文案：401 先提示重新登录；其余优先用服务端 message，网络失败给固定话术。 */
  function apiErrorText(data, fallback) {
    var status = data && data.__httpStatus ? data.__httpStatus : 0;
    if (status === 401) return '登录已失效，请刷新页面重新登录';
    if (data && typeof data.message === 'string' && data.message.trim()) return data.message.trim();
    if (status === 0) return '无法连接服务，请检查网络后重试';
    return fallback;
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

  /* ---------- 配额 ----------
   * 首屏取数与展示统一由 shell-app.js 负责（GET api/v1/quota → agentQuota* 六个 id）；
   * 本页只把「会话返回的 quota」写回同一批 id，不再复刻用户/角色/侧栏逻辑。 */
  function renderQuota(meter) {
    /* D-423：额度口径改为平台 AI 成本，交给 shell-app 统一刷新 */
    if (window.mnRefreshAgentQuota) { window.mnRefreshAgentQuota(); return; }
    var usedEl = $('agentQuotaUsed');
    if (!usedEl) return;
    var limitEl = $('agentQuotaLimit');
    var leftEl = $('agentQuotaLeft');
    var barEl = $('agentQuotaBar');
    var noteEl = $('agentQuotaNote');
    var barWrap = barEl ? barEl.parentElement : null;
    function setText(el, text) { if (el) el.textContent = text; }
    if (!meter || !isNum(meter.used)) {
      setText(usedEl, '—');
      setText(limitEl, '/ — 次');
      setText(leftEl, '—');
      setText(noteEl, '配额暂不可用（显示 —，不估算）');
      if (barEl) barEl.style.width = '0%';
      if (barWrap) barWrap.hidden = true;
      return;
    }
    var used = Math.max(0, Number(meter.used));
    setText(usedEl, intText(used));
    var limit = (meter.limit === null || meter.limit === undefined) ? null : Number(meter.limit);
    /* 与 shell-app.js 同口径：limit 为 null / 0 / 非数字都算「不限」 */
    if (limit === null || !isFinite(limit) || limit <= 0) {
      setText(limitEl, '次 · 不限');
      setText(leftEl, '不限');
      if (barEl) barEl.style.width = '0%';
      if (barWrap) barWrap.hidden = true;
      setText(noteEl, '不限（0=不限；管理员账号不限）');
      return;
    }
    var remain = (meter.remaining === null || meter.remaining === undefined) ? null : Number(meter.remaining);
    setText(limitEl, '/ ' + intText(limit) + ' 次');
    setText(leftEl, remain !== null && isFinite(remain) ? intText(remain) + ' 次' : '—');
    if (barWrap) barWrap.hidden = false;
    if (barEl) barEl.style.width = (limit > 0 ? Math.min(100, Math.round(used * 100 / limit)) : 0) + '%';
    setText(noteEl, '免费额度 · 任务与对话合计');
  }

  /* 历史恢复 / 合并完成后仍会调用 loadQuota() 刷新额度（旧调用点，见 agent-history.js）。
   * 配额取数已归 shell-app.js，这里保留同名入口做兼容，不再重复取数（避免两套配额来源打架）。 */
  function loadQuota() {
    if (window.mnRefreshAgentQuota) { window.mnRefreshAgentQuota(); }
    return Promise.resolve();
  }

  /* ---------- 材料列表：既有 GET api/v1/tasks?status=DONE（下拉已删，选材走弹窗） ---------- */
  function materialName(id) {
    for (var i = 0; i < state.materials.length; i++) {
      if (Number(state.materials[i].id) === Number(id)) {
        var m = state.materials[i];
        return String(m.display_name || m.ai_title || m.original_name || ('材料 #' + m.id));
      }
    }
    return '材料 #' + id;
  }

  function renderMaterials(items) {
    state.materials = items;
    materialHintEl.textContent = '共 ' + items.length + ' 条已完成材料';
    emptyTipEl.hidden = true;
    reloadEl.hidden = true;
    materialNoteTextEl.textContent = '点「＋ 选材料」挑 1–5 条笔记后提问';
  }

  function materialsEmpty() {
    state.materials = [];
    materialHintEl.textContent = '没有处理完成的材料';
    emptyTipEl.hidden = false;
    reloadEl.hidden = true;
    materialNoteTextEl.textContent = '还没有可用的材料';
  }

  function materialsFailed() {
    state.materials = [];
    materialHintEl.textContent = '材料加载失败（显示 —，不估算）';
    emptyTipEl.hidden = true;
    reloadEl.hidden = false;
    materialNoteTextEl.textContent = '材料列表加载失败';
  }

  function loadMaterials() {
    emptyTipEl.hidden = true;
    reloadEl.hidden = true;
    materialNoteTextEl.textContent = '正在加载材料…';
    materialHintEl.textContent = '正在加载材料…';
    return reqJson('GET', 'api/v1/tasks?status=DONE&limit=20').then(function (data) {
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        if (data.items.length) renderMaterials(data.items);
        else materialsEmpty();
      } else if (data.__httpStatus === 401) {
        materialNoteTextEl.textContent = '登录已失效，正在返回登录页…';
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
   * 因此事件绑定顺序与原脚本一致。 */
  function bindShell() {
    /* ---------- 事件 ---------- */
    reloadEl.addEventListener('click', loadMaterials);
    $('newChat').addEventListener('click', function () {
      newChat();
      toast('已开始新对话');
    });
    /* 移动端侧栏开合、用户区渲染、配额取数、401 跳登录统一由 shell-app.js / auth.js 负责，本页不再重复绑定 */
  }

  function boot() {
    bindShell();

    /* ---------- 启动 ---------- */
    loadMaterials();
    loadHistory();
    updateComposer();
  }

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.$ = $;
  AP.NO_RETRY_CODES = NO_RETRY_CODES;
  AP.POLL_MS = POLL_MS;
  AP.POLL_TIMEOUT_MS = POLL_TIMEOUT_MS;
  AP.STATUS_LABEL = STATUS_LABEL;
  AP.addAgentBubble = addAgentBubble;
  AP.addUserBubble = addUserBubble;
  AP.apiErrorText = apiErrorText;
  AP.bindShell = bindShell;
  AP.boot = boot;
  AP.chatEl = chatEl;
  AP.emptyEl = emptyEl;
  AP.emptyTipEl = emptyTipEl;
  AP.esc = esc;
  AP.materialNoteTextEl = materialNoteTextEl;
  AP.intText = intText;
  AP.isNum = isNum;
  AP.loadMaterials = loadMaterials;
  AP.loadQuota = loadQuota;
  AP.loadingBody = loadingBody;
  AP.materialHintEl = materialHintEl;
  AP.materialName = materialName;
  AP.materialsEmpty = materialsEmpty;
  AP.materialsFailed = materialsFailed;
  AP.part = part;
  AP.reloadEl = reloadEl;
  AP.renderMaterials = renderMaterials;
  AP.renderQuota = renderQuota;
  AP.reqJson = reqJson;
  AP.scrollStage = scrollStage;
  AP.setMode = setMode;
  AP.secText = secText;
  AP.setBody = setBody;
  AP.setChip = setChip;
  AP.setMeta = setMeta;
  AP.stageEl = stageEl;
  AP.state = state;
  AP.terminal = terminal;
  AP.toast = toast;
  AP.toastEl = toastEl;
  AP.toastTimer = toastTimer;
})(window.AgentPage = window.AgentPage || {});
