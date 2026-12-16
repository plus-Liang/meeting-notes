/* 历史与合并：回答历史列表、恢复、勾选合并两条会话及事件绑定（P6 技术债拆分）
 * 从 agent-run.js 原样搬出，逻辑未改。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function actionFieldHtml() { return AP.actionFieldHtml.apply(this, arguments); }
  function addAgentBubble() { return AP.addAgentBubble.apply(this, arguments); }
  function bindExportActions() { return AP.bindExportActions.apply(this, arguments); }
  function buildExportMarkdown() { return AP.buildExportMarkdown.apply(this, arguments); }
  function defaultErrorText() { return AP.defaultErrorText.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function exportBarHtml() { return AP.exportBarHtml.apply(this, arguments); }
  function finishBusy() { return AP.finishBusy.apply(this, arguments); }
  function formatTime() { return AP.formatTime.apply(this, arguments); }
  function goalLabel() { return AP.goalLabel.apply(this, arguments); }
  function historyCount() { return AP.historyCount.apply(this, arguments); }
  function historyCountTop() { return AP.historyCountTop.apply(this, arguments); }
  function historyList() { return AP.historyList.apply(this, arguments); }
  function historyRefresh() { return AP.historyRefresh.apply(this, arguments); }
  function historySelected() { return AP.historySelected.apply(this, arguments); }
  function intText() { return AP.intText.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function loadQuota() { return AP.loadQuota.apply(this, arguments); }
  function loadingBody() { return AP.loadingBody.apply(this, arguments); }
  function mergeBtn() { return AP.mergeBtn.apply(this, arguments); }
  function renderRequestError() { return AP.renderRequestError.apply(this, arguments); }
  function renderSession() { return AP.renderSession.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function setBody() { return AP.setBody.apply(this, arguments); }
  function setChip() { return AP.setChip.apply(this, arguments); }
  function setGoalEnabled() { return AP.setGoalEnabled.apply(this, arguments); }
  function setMeta() { return AP.setMeta.apply(this, arguments); }
  function setMode() { return AP.setMode.apply(this, arguments); }
  function sourceText() { return AP.sourceText.apply(this, arguments); }
  function stopPolling() { return AP.stopPolling.apply(this, arguments); }
  function summarySaveBarHtml() { return AP.summarySaveBarHtml.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  function updateComposer() { return AP.updateComposer.apply(this, arguments); }
  var POLL_TIMEOUT_MS = AP.POLL_TIMEOUT_MS;
  var chatEl = AP.chatEl;
  var emptyEl = AP.emptyEl;
  var goalNoteTextEl = AP.goalNoteTextEl;
  var reloadEl = AP.reloadEl;
  var state = AP.state;
  /* P1a：回答历史元素与文案 */
  var historyToggle = $('historyToggle');
  var historyPane = $('historyPane');
  var historyList = $('historyList');
  var historyCount = $('historyCount');
  var historyCountTop = $('historyCountTop');
  var historyRefresh = $('historyRefresh');
  var historySelected = $('historySelected');
  var mergeBtn = $('mergeBtn');

  function historyItemById(id) {
    for (var i = 0; i < state.history.items.length; i++) {
      if (String(state.history.items[i].session_id) === String(id)) return state.history.items[i];
    }
    return null;
  }

  function renderHistory() {
    var items = state.history.items || [];
    var selected = state.history.selected || [];
    if (historyCount) historyCount.textContent = String(items.length);
    if (historyCountTop) historyCountTop.textContent = String(items.length);
    if (historySelected) historySelected.innerHTML = '已选 <b>' + selected.length + '</b> / 2';
    if (mergeBtn) mergeBtn.disabled = selected.length !== 2 || state.busy || state.merging;
    if (!historyList) return;

    if (state.history.loading && !items.length) {
      historyList.innerHTML = '<div class="history-empty">正在加载历史回答…</div>';
      return;
    }
    if (state.history.error && !items.length) {
      historyList.innerHTML = '<div class="history-empty">' + esc(state.history.error) +
        '<br><button type="button" class="link-btn" data-act="reload-history">重新加载</button></div>';
      bindHistoryReload();
      return;
    }
    if (!items.length) {
      historyList.innerHTML = '<div class="history-empty">还没有历史回答。<br>完成一次 Agent 分析后会出现在这里。</div>';
      return;
    }

    var html = '';
    items.forEach(function (item) {
      var id = String(item.session_id || '');
      if (!id) return;
      var on = selected.indexOf(id) >= 0;
      var disabled = item.status !== 'succeeded';
      var summary = typeof item.summary === 'string' && item.summary.trim()
        ? item.summary.trim() : (disabled ? '本次没有完成，没有可恢复的回答。' : '（无摘要）');
      var sources = Array.isArray(item.source_task_ids) ? item.source_task_ids : [];
      var sourceText = sources.length
        ? '<span>来源 ' + sources.map(function (sid) { return '#' + esc(sid); }).join('、') + '</span>' : '';
      var time = formatTime(item.created_at);
      html += '<div class="history-card' + (on ? ' sel' : '') + (disabled ? ' disabled' : '') +
        '" role="button" tabindex="0" aria-pressed="' + on + '" data-session="' + esc(id) +
        '" data-status="' + esc(item.status || '') + '">' +
        '<span class="history-check" role="checkbox" aria-checked="' + on + '" aria-label="勾选这条回答">' +
        (on ? '✓' : '') + '</span>' +
        '<span class="history-body"><span class="history-goal">' + esc(goalLabel(item.goal)) + '</span>' +
        '<span class="history-summary">' + esc(summary) + '</span>' +
        '<span class="history-meta">' + (time ? '<span>' + esc(time) + '</span>' : '') +
        (item.has_action_items ? '<span>含行动项</span>' : '') + sourceText +
        (disabled ? '<span class="bad">未完成</span>' : '') +
        '</span></span></div>';
    });
    historyList.innerHTML = html;
  }

  function bindHistoryReload() {
    var btn = historyList.querySelector('[data-act="reload-history"]');
    if (btn) {
      btn.addEventListener('click', function () {
        state.history.error = '';
        loadHistory();
      });
    }
  }

  function loadHistory() {
    if (state.history.loading) return;
    state.history.loading = true;
    if (historyRefresh) historyRefresh.disabled = true;
    renderHistory();
    return reqJson('GET', 'api/v1/agent/sessions?limit=20').then(function (data) {
      state.history.loading = false;
      if (historyRefresh) historyRefresh.disabled = false;
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        state.history.items = data.items;
        state.history.error = '';
        /* 只保留仍然存在的 succeeded 勾选，避免刷新后合并到已消失的会话 */
        var alive = {};
        data.items.forEach(function (item) {
          if (item && item.session_id && item.status === 'succeeded') alive[String(item.session_id)] = true;
        });
        state.history.selected = state.history.selected.filter(function (id) {
          return alive[String(id)];
        }).slice(0, 2);
      } else if (data.__httpStatus === 401) {
        state.history.error = '登录已失效，请刷新页面重新登录。';
      } else {
        state.history.error = typeof data.message === 'string' && data.message.trim()
          ? data.message : '历史回答加载失败，请稍后重试。';
      }
      renderHistory();
    });
  }

  function toggleHistorySelection(id) {
    var item = historyItemById(id);
    if (!item) return;
    if (item.status !== 'succeeded') {
      toast('这条回答没有完成，不能合并');
      return;
    }
    var index = state.history.selected.indexOf(String(id));
    if (index >= 0) {
      state.history.selected.splice(index, 1);
    } else {
      if (state.history.selected.length >= 2) {
        toast('最多勾选两条回答，请先取消一条');
        return;
      }
      state.history.selected.push(String(id));
    }
    renderHistory();
  }

  function addHistoryBubble(label, item) {
    var el = document.createElement('div');
    el.className = 'msg user';
    var time = formatTime(item.created_at);
    var meta = '历史回答' + (time ? ' · ' + esc(time) : '');
    el.innerHTML = '<div class="msg-avatar">你</div><div class="bubble">恢复历史回答：' +
      esc(label) + '<div class="ask-meta">' + meta + '</div></div>';
    chatEl.appendChild(el);
  }

  function restoreHistory(id) {
    if (state.busy || state.merging) {
      toast('本次分析还在进行，完成后可再打开历史回答');
      return;
    }
    var item = historyItemById(id);
    if (!item) return;
    if (item.status !== 'succeeded') {
      toast('这条会话没有完成，没有可恢复的回答');
      return;
    }
    setMode('materials');
    stopPolling();
    state.active = null;
    state.busy = true;
    setGoalEnabled(false);
    reloadEl.hidden = true;
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    goalNoteTextEl.textContent = '正在恢复历史回答…';
    updateComposer();
    renderHistory();

    var label = goalLabel(item.goal);
    addHistoryBubble(label, item);
    var ui = addAgentBubble();
    ui.dataset.mode = item.goal === 'ask' ? 'multi' : 'single';
    ui.dataset.goal = item.goal || '';
    ui.dataset.label = label;
    ui.dataset.taskId = '';
    setMeta(ui, '历史回答 · ' + label);
    setBody(ui, loadingBody('正在读取历史回答…'));

    reqJson('GET', 'api/v1/agent/sessions/' + encodeURIComponent(item.session_id)).then(function (data) {
      if (data.__httpStatus === 200 && data.session_id) {
        var goal = data.goal || item.goal;
        var multi = goal === 'ask';
        state.active = {
          id: data.session_id,
          taskId: isNum(data.task_id) ? data.task_id : null,
          goal: goal,
          label: label,
          mode: multi ? 'multi' : 'single',
          question: '',
          materialIds: Array.isArray(data.source_task_ids) ? data.source_task_ids.slice() : [],
          attempt: isNum(data.attempt) ? data.attempt : 1,
          deadline: Date.now() + POLL_TIMEOUT_MS,
          timer: null
        };
        renderSession(ui, data);
        finishBusy();
        loadQuota();
      } else {
        renderRequestError(ui, data, null, null, label);
        finishBusy();
      }
    });
  }

  function addMergeBubble(ids) {
    var el = document.createElement('div');
    el.className = 'msg user';
    el.innerHTML = '<div class="msg-avatar">你</div><div class="bubble">合并这两条回答' +
      '<div class="ask-meta">已选 2 条历史回答：' + ids.map(function (id) {
        return '会话 ' + esc(String(id).slice(0, 8));
      }).join('、') + '</div></div>';
    chatEl.appendChild(el);
  }

  function mergeSelectedHistory() {
    if (state.merging || state.busy) {
      toast('本次分析还在进行，完成后可再合并');
      return;
    }
    var ids = state.history.selected.slice(0, 2);
    if (ids.length !== 2) {
      toast('请先勾选两条已完成的回答');
      return;
    }
    state.merging = true;
    state.busy = true;
    stopPolling();
    state.active = null;
    setGoalEnabled(false);
    reloadEl.hidden = true;
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    goalNoteTextEl.textContent = '正在合并两条历史回答…';
    updateComposer();
    renderHistory();

    addMergeBubble(ids);
    var ui = addAgentBubble();
    ui.dataset.mode = 'merge';
    ui.dataset.goal = 'merge';
    ui.dataset.label = '合并两条回答';
    ui.dataset.taskId = '';
    setMeta(ui, '合并 2 条历史回答 · 只读');
    setBody(ui, loadingBody('正在合并摘要、行动项与来源…'));

    reqJson('POST', 'api/v1/agent/sessions/merge', { session_ids: ids }).then(function (data) {
      state.merging = false;
      if (data.__httpStatus === 200 && typeof data.summary === 'string') {
        state.history.selected = [];
        /* 合并结果没有自己的 session_id：文件名取第一条被合并会话的前 8 位；
           来源只保留这两条历史回答已选材料，避免带进未选中的材料。 */
        var mergedSessionId = ids[0];
        var allowedIds = [];
        ids.forEach(function (id) {
          var item = historyItemById(id);
          if (item && Array.isArray(item.source_task_ids)) {
            allowedIds = allowedIds.concat(item.source_task_ids.filter(isNum));
          }
        });
        renderMergeResult(ui, data, mergedSessionId, allowedIds);
        finishBusy();
        loadQuota();
      } else {
        renderMergeError(ui, data);
        finishBusy();
      }
    });
  }

  function mergeItemSource(item) {
    var parts = [];
    var tid = item && item.source_task_id !== null && item.source_task_id !== undefined
      ? String(item.source_task_id).trim() : '';
    if (/^\d+$/.test(tid)) {
      parts.push('<a href="task.html?id=' + encodeURIComponent(tid) + '">材料 #' + esc(tid) + '</a>');
    } else if (tid) {
      parts.push('材料 ' + esc(tid));
    }
    if (item && isNum(item.source_turn)) parts.push('第 ' + intText(item.source_turn) + ' 段');
    return parts.length ? parts.join(' · ') : '来源 —';
  }

  function renderMergeResult(ui, view, mergedSessionId, allowedIds) {
    setChip(ui, 'succeeded', '已合并');
    setMeta(ui, '合并 2 条历史回答 · 只读 · 不写回待办');
    var summary = typeof view.summary === 'string' ? view.summary.trim() : '';
    var items = Array.isArray(view.action_items) ? view.action_items : [];
    var sources = Array.isArray(view.sources) ? view.sources : [];
    var notes = Array.isArray(view.notes) ? view.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    var conflicts = items.filter(function (item) { return item && item.conflict === true; }).length;
    var stats = view.stats && typeof view.stats === 'object' ? view.stats : {};

    var html = '';
    html += '<div class="verdict"><div class="verdict-label">合并摘要</div>' +
      '<div class="verdict-text merge-summary">' + esc(summary || '—') + '</div></div>';

    html += '<div class="merge-head">行动项 <b>' + items.length + '</b> 条' +
      (conflicts
        ? '<span class="merge-hint">其中 ' + conflicts + ' 个存在冲突（同一事项但负责人或时间不同），已保留双方并标注</span>'
        : '<span class="merge-hint">按 who + what + when 去重</span>') + '</div>';
    if (!items.length) {
      html += '<div class="run-note">两条回答都没有可用的行动项。</div>';
    } else {
      html += '<div class="merge-list">';
      items.forEach(function (item) {
        if (!item || typeof item.what !== 'string' || !item.what.trim()) return;
        var conflict = item.conflict === true;
        html += '<div class="merge-item' + (conflict ? ' conflict' : '') + '">' +
          '<div class="merge-what">' + esc(item.what.trim()) +
          (conflict ? '<span class="merge-badge">冲突</span>' : '') + '</div>' +
          '<div class="merge-fields">' + actionFieldHtml(item, mergeItemSource(item)) + '</div></div>';
      });
      html += '</div>';
    }

    var sourceLines = [];
    sources.forEach(function (source) {
      if (!source || !isNum(source.task_id)) return;
      var turn = isNum(source.turn) ? source.turn : null;
      var label = '材料 #' + esc(source.task_id) + (turn ? ' · 第 ' + esc(turn) + ' 段' : '');
      var quote = typeof source.quote === 'string' && source.quote.trim()
        ? '<span class="src-quote">“' + esc(source.quote.trim()) + '”</span>' : '';
      sourceLines.push('<div class="src-line"><a href="task.html?id=' +
        encodeURIComponent(source.task_id) + '">' + label + '</a>' + quote + '</div>');
    });
    html += '<div class="multi-src"><div class="src-label">来源</div>' +
      (sourceLines.length ? sourceLines.join('') : '<div class="src-line">本次没有可引用的来源。</div>') + '</div>';

    if (notes.length) {
      html += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (note) { html += '<li>' + esc(note) + '</li>'; });
      html += '</ul></div>';
    }

    var sessions = isNum(stats.sessions) ? stats.sessions : 2;
    var totalItems = isNum(stats.action_items) ? stats.action_items : items.length;
    var totalConflicts = isNum(stats.conflicts) ? stats.conflicts : conflicts;
    var totalSources = isNum(stats.sources) ? stats.sources : sources.length;
    html += '<div class="stats">合并 <b>' + intText(sessions) + '</b> 条回答 · 行动项 <b>' +
      intText(totalItems) + '</b> 条 · 冲突 <b>' + intText(totalConflicts) +
      '</b> 个 · 来源 <b>' + intText(totalSources) + '</b> 条</div>';
    html += '<div class="disclaimer">AI 生成，请核对来源；合并结果只读，不会自动写入待办。</div>';
    var exportMarkdown = buildExportMarkdown({
      title: 'Agent 合并结果',
      summary: summary,
      items: items,
      notes: notes,
      sources: sources,
      allowedIds: allowedIds
    });
    html += exportBarHtml(!exportMarkdown);
    /* P2b：合并结果没有 session_id，明确禁用并提示（不静默失败） */
    html += summarySaveBarHtml(null, '合并结果暂不支持保存');
    html += '<div class="reply-actions"><button type="button" class="btn mini" data-act="merge-reset">重新选择</button></div>';
    setBody(ui, html);

    var reset = ui.querySelector('[data-act="merge-reset"]');
    if (reset) {
      reset.addEventListener('click', function () {
        state.history.selected = [];
        renderHistory();
        toast('已清空合并选择');
      });
    }
    bindExportActions(ui, exportMarkdown,
      typeof view.session_id === 'string' && view.session_id ? view.session_id : mergedSessionId);
  }

  function renderMergeError(ui, data) {
    var status = data.__httpStatus || 0;
    setChip(ui, 'failed', status === 0 ? '连接失败' : '未合并');
    var code = typeof data.code === 'string' && data.code.trim() ? data.code : (status === 0 ? 'NETWORK' : '');
    var msg = typeof data.message === 'string' && data.message.trim()
      ? data.message : defaultErrorText(status, code);
    var retryable = status === 0 || status === 502 || status === 503 || status === 504;

    var html = '<div class="run-fail"><div class="fail-msg">' + esc(msg) + '</div>';
    if (code) html += '<div class="fail-code">错误码：' + esc(code) + '</div>';
    if (data.__retryAfter) html += '<div class="run-note">可在约 ' + esc(data.__retryAfter) + ' 秒后重试。</div>';
    html += '<div class="stats">合并 <b>2</b> 条回答 · 本次未生成结果</div>';
    html += '<div class="reply-actions">';
    if (retryable) html += '<button type="button" class="btn mini primary" data-act="merge-retry">重试合并</button>';
    html += '<button type="button" class="btn mini" data-act="merge-reset">重新选择</button></div></div>';
    setBody(ui, html);

    var retry = ui.querySelector('[data-act="merge-retry"]');
    if (retry) {
      retry.addEventListener('click', function () { mergeSelectedHistory(); });
    }
    var reset = ui.querySelector('[data-act="merge-reset"]');
    if (reset) {
      reset.addEventListener('click', function () {
        state.history.selected = [];
        renderHistory();
        toast('已清空合并选择');
      });
    }
  }

  /* ---------- P1a：回答历史事件 ---------- */
  if (historyRefresh) historyRefresh.addEventListener('click', loadHistory);

  if (mergeBtn) mergeBtn.addEventListener('click', mergeSelectedHistory);

  if (historyToggle) {
    historyToggle.addEventListener('click', function () {
      state.history.open = !state.history.open;
      if (historyPane) historyPane.hidden = !state.history.open;
      historyToggle.setAttribute('aria-expanded', state.history.open ? 'true' : 'false');
      if (state.history.open && !state.history.loading && !state.history.items.length) loadHistory();
    });
  }

  if (historyList) {
    historyList.addEventListener('click', function (e) {
      var card = e.target.closest('.history-card');
      if (!card) return;
      var id = card.getAttribute('data-session');
      if (e.target.closest('.history-check')) {
        e.preventDefault();
        toggleHistorySelection(id);
        return;
      }
      restoreHistory(id);
    });
    historyList.addEventListener('keydown', function (e) {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      var card = e.target.closest('.history-card');
      if (!card) return;
      e.preventDefault();
      var id = card.getAttribute('data-session');
      if (e.target.closest('.history-check')) toggleHistorySelection(id);
      else restoreHistory(id);
    });
  }

  AP.historyItemById = historyItemById;
  AP.renderHistory = renderHistory;
  AP.bindHistoryReload = bindHistoryReload;
  AP.loadHistory = loadHistory;
  AP.toggleHistorySelection = toggleHistorySelection;
  AP.addHistoryBubble = addHistoryBubble;
  AP.restoreHistory = restoreHistory;
  AP.addMergeBubble = addMergeBubble;
  AP.mergeSelectedHistory = mergeSelectedHistory;
  AP.mergeItemSource = mergeItemSource;
  AP.renderMergeResult = renderMergeResult;
  AP.renderMergeError = renderMergeError;
  AP.historyToggle = historyToggle;
  AP.historyPane = historyPane;
  AP.historyList = historyList;
  AP.historyCount = historyCount;
  AP.historyCountTop = historyCountTop;
  AP.historyRefresh = historyRefresh;
  AP.historySelected = historySelected;
  AP.mergeBtn = mergeBtn;
})(window.AgentPage = window.AgentPage || {});
