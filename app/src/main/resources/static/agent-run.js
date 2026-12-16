/* 运行层：单材料/多选/集合提问、轮询、结果渲染、历史与合并
 * 由 agent-preview.html 原内联脚本按职责纯机械搬迁（P6 技术债拆分），
 * 未改任何 API/文案/DOM/样式/事件逻辑；跨文件调用统一经 window.AgentPage 挂载。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function addAgentBubble() { return AP.addAgentBubble.apply(this, arguments); }
  function addUserBubble() { return AP.addUserBubble.apply(this, arguments); }
  function bindSaveCardAction() { return AP.bindSaveCardAction.apply(this, arguments); }
  function closePicker() { return AP.closePicker.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function findCollection() { return AP.findCollection.apply(this, arguments); }
  function formatTime() { return AP.formatTime.apply(this, arguments); }
  function intText() { return AP.intText.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function loadQuota() { return AP.loadQuota.apply(this, arguments); }
  function loadingBody() { return AP.loadingBody.apply(this, arguments); }
  function materialName() { return AP.materialName.apply(this, arguments); }
  function openPicker() { return AP.openPicker.apply(this, arguments); }
  function renderQuota() { return AP.renderQuota.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function scrollStage() { return AP.scrollStage.apply(this, arguments); }
  function secText() { return AP.secText.apply(this, arguments); }
  function setBody() { return AP.setBody.apply(this, arguments); }
  function setChip() { return AP.setChip.apply(this, arguments); }
  function setGoalEnabled() { return AP.setGoalEnabled.apply(this, arguments); }
  function setMeta() { return AP.setMeta.apply(this, arguments); }
  function setMode() { return AP.setMode.apply(this, arguments); }
  function summarySaveBarHtml() { return AP.summarySaveBarHtml.apply(this, arguments); }
  function terminal() { return AP.terminal.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  function updateComposer() { return AP.updateComposer.apply(this, arguments); }
  var GOAL_LABEL = AP.GOAL_LABEL;
  var NO_RETRY_CODES = AP.NO_RETRY_CODES;
  var POLL_MS = AP.POLL_MS;
  var POLL_TIMEOUT_MS = AP.POLL_TIMEOUT_MS;
  var STATUS_LABEL = AP.STATUS_LABEL;
  var chatEl = AP.chatEl;
  var emptyEl = AP.emptyEl;
  var goalNoteTextEl = AP.goalNoteTextEl;
  var inputEl = AP.inputEl;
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

  /* ---------- 发起 / 轮询 / 重试 / 刷新 ---------- */
  function start(goal, label, taskIdOverride, silent) {
    if (state.busy) { toast('本次分析还在进行，完成后可再发起'); return; }
    var taskId = isNum(taskIdOverride) ? taskIdOverride : state.materialId;
    if (!taskId) { toast('先选一条处理完成的材料'); return; }

    state.busy = true;
    setGoalEnabled(false);
    reloadEl.hidden = true;
    goalNoteTextEl.textContent = '本次分析进行中，完成后可再发起';
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    if (!silent) addUserBubble(label, taskId);

    var ui = addAgentBubble();
    ui.dataset.goal = goal;
    ui.dataset.label = label;
    ui.dataset.mode = 'single';
    ui.dataset.taskId = String(taskId);
    setMeta(ui, materialName(taskId) + ' · ' + label);
    setBody(ui, loadingBody('正在提交…'));

    reqJson('POST', 'api/v1/agent/sessions', { task_id: Number(taskId), goal: goal }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, taskId, goal, label);
      } else {
        renderRequestError(ui, data, taskId, goal, label);
        finishBusy();
      }
    });
  }

  function beginSession(ui, view, taskId, goal, label, extra) {
    stopPolling();
    state.busy = true;
    setGoalEnabled(false);
    var mode = extra && (extra.mode === 'multi' || extra.mode === 'collection') ? 'multi' : 'single';
    state.active = {
      id: view.session_id,
      taskId: taskId,
      goal: goal,
      label: label,
      mode: mode,
      question: extra && typeof extra.question === 'string' ? extra.question : '',
      materialIds: extra && Array.isArray(extra.materialIds) ? extra.materialIds.slice() : [],
      collectionId: extra && isNum(extra.collectionId) ? extra.collectionId : null,
      collectionName: extra && typeof extra.collectionName === 'string' ? extra.collectionName : '',
      collectionCount: extra && isNum(extra.collectionCount) ? extra.collectionCount : 0,
      attempt: isNum(view.attempt) ? view.attempt : 1,
      deadline: Date.now() + POLL_TIMEOUT_MS,
      timer: null
    };
    renderSession(ui, view);
    if (terminal(view.status)) {
      finishBusy();
      loadQuota();
    } else {
      schedulePoll(ui);
    }
  }

  function schedulePoll(ui) {
    if (!state.active) return;
    state.active.timer = setTimeout(function () { pollOnce(ui); }, POLL_MS);
  }

  function stopPolling() {
    if (state.active && state.active.timer) {
      clearTimeout(state.active.timer);
      state.active.timer = null;
    }
  }

  function pollOnce(ui) {
    if (!state.active) return;
    var active = state.active;
    if (Date.now() >= active.deadline) { renderStalled(ui, active); finishBusy(); return; }
    reqJson('GET', 'api/v1/agent/sessions/' + encodeURIComponent(active.id)).then(function (data) {
      if (!state.active || state.active !== active) return;
      if (data.__httpStatus === 200 && data.session_id) {
        renderSession(ui, data);
        if (terminal(data.status)) { finishBusy(); loadQuota(); return; }
        if (Date.now() >= active.deadline) { renderStalled(ui, active); finishBusy(); return; }
        schedulePoll(ui);
        return;
      }
      renderRequestError(ui, data, active.taskId, active.goal, active.label);
      finishBusy();
    });
  }

  function renderSession(ui, view) {
    var status = String(view.status || '');
    setChip(ui, status || 'running', STATUS_LABEL[status] || '处理中');

    var mode = (state.active && state.active.mode) || ui.dataset.mode || 'single';
    var taskId = isNum(view.task_id) ? view.task_id : (state.active ? state.active.taskId : null);
    var attempt = isNum(view.attempt) ? view.attempt : 1;
    var meta;
    if (mode === 'multi') {
      var count = isNum(view.material_total) ? view.material_total
        : (state.active && state.active.materialIds ? state.active.materialIds.length : 0);
      if (state.active && state.active.collectionName) {
        var collectionCount = isNum(view.material_total) ? view.material_total
          : (isNum(state.active.collectionCount) ? state.active.collectionCount : 0);
        meta = '笔记集「' + state.active.collectionName + '」' +
          (collectionCount > 0 ? ' · ' + collectionCount + ' 条材料' : '') + ' · 第 ' + attempt + ' 次';
      } else {
        meta = '已选 ' + count + ' 条笔记 · 第 ' + attempt + ' 次';
      }
      if (view.reused === true) meta += ' · 复用已有会话';
    } else {
      meta = '材料 #' + (taskId === null ? '—' : esc(taskId)) + ' · 第 ' + attempt + ' 次';
      if (view.reused === true) meta += ' · 复用已有会话';
    }
    setMeta(ui, meta);

    if (status === 'succeeded') {
      if (mode === 'multi') renderMultiArtifact(ui, view);
      else renderArtifact(ui, view);
    } else if (status === 'failed') {
      renderFailure(ui, view, mode === 'multi' ? null : taskId);
    } else {
      setBody(ui, loadingBody(status === 'queued' ? '已受理，排队中…' : '正在读取材料并分析…'));
    }
    if (view.quota) renderQuota(view.quota);
  }

  function renderArtifact(ui, view) {
    var artifact = view.artifact || {};
    var items = Array.isArray(artifact.action_items) ? artifact.action_items : [];
    var html = '';

    html += '<div class="verdict"><div class="verdict-label">结论</div><div class="verdict-text">' +
      esc(artifact.summary || '—') + '</div></div>';

    html += '<div class="cand-head">候选行动项 <b>' + items.length + '</b> 条' +
      '<span class="cand-hint">按负责人分组 · 需你确认后才写入待办</span></div>';
    if (!items.length) {
      html += '<div class="run-note">本次没有可用的候选行动项。</div>';
    } else {
      html += renderGroups(items);
    }

    var notes = Array.isArray(artifact.notes) ? artifact.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    if (notes.length) {
      html += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (n) { html += '<li>' + esc(n) + '</li>'; });
      html += '</ul></div>';
    }

    var ids = Array.isArray(view.source_task_ids) ? view.source_task_ids.filter(isNum) : [];
    if (ids.length) {
      html += '<div class="src-row"><span>参考来源</span>';
      ids.forEach(function (id) {
        html += '<a class="src-chip" href="task.html?id=' + encodeURIComponent(id) + '">材料 #' + esc(id) + '</a>';
      });
      html += '</div>';
    }

    html += '<div class="stats">' + statsText(view.stats) + '</div>';
    html += '<div class="disclaimer">AI 生成，请核对来源；不会自动写入待办。</div>';
    var exportMarkdown = buildExportMarkdown({
      title: 'Agent 结果',
      summary: artifact.summary,
      items: items,
      notes: notes,
      sources: ids
    });
    html += exportBarHtml(!exportMarkdown);
    /* P2b：单条回答可保存为汇总卡（内容由后端从会话快照生成，前端不提交产物） */
    html += summarySaveBarHtml(view.session_id, '');
    if (isNum(view.task_id)) {
      html += '<div class="reply-actions"><a class="btn mini" href="task.html?id=' +
        encodeURIComponent(view.task_id) + '">去材料详情页确认候选</a></div>';
    }
    setBody(ui, html);
    bindExportActions(ui, exportMarkdown, view.session_id);
    bindSaveCardAction(ui, view.session_id);
  }

  /* P0 多选：回答 + 每条来源「材料 #N · 第 N 段」（页面不渲染模型自评 confidence） */
  function renderMultiArtifact(ui, view) {
    var artifact = view.artifact || {};
    var answer = typeof artifact.summary === 'string' ? artifact.summary.trim() : '';
    var html = '';

    if (!answer) {
      html += '<div class="run-note">本次没有返回内容。可以换个问法，或减少/更换选择的笔记后重试。</div>';
    } else {
      html += '<div class="verdict"><div class="verdict-label">回答</div><div class="verdict-text">' +
        esc(answer) + '</div></div>';
    }

    var sources = Array.isArray(artifact.sources) ? artifact.sources : [];
    var lines = [];
    sources.forEach(function (source) {
      if (!source || !isNum(source.task_id)) return;
      var tid = source.task_id;
      var turn = isNum(source.turn) ? source.turn : null;
      var label = '材料 #' + esc(tid) + (turn ? ' · 第 ' + esc(turn) + ' 段' : '');
      var quote = typeof source.quote === 'string' && source.quote.trim()
        ? '<span class="src-quote">“' + esc(source.quote.trim()) + '”</span>' : '';
      lines.push('<div class="src-line"><a href="task.html?id=' + encodeURIComponent(tid) + '">' +
        label + '</a>' + quote + '</div>');
    });
    if (!lines.length) {
      /* 产物没给 sources 时，用 source_task_ids 兜底（只标材料，不编段号） */
      var ids = Array.isArray(view.source_task_ids) ? view.source_task_ids.filter(isNum) : [];
      ids.forEach(function (id) {
        lines.push('<div class="src-line"><a href="task.html?id=' + encodeURIComponent(id) +
          '">材料 #' + esc(id) + '</a></div>');
      });
    }
    html += '<div class="multi-src"><div class="src-label">来源</div>' +
      (lines.length ? lines.join('') : '<div class="src-line">本次没有可引用的来源。</div>') + '</div>';

    var items = Array.isArray(artifact.action_items) ? artifact.action_items : [];
    if (items.length) {
      html += '<div class="cand-head">顺带整理的行动项 <b>' + items.length + '</b> 条' +
        '<span class="cand-hint">需你确认后才写入待办</span></div>' + renderGroups(items);
    }

    var notes = Array.isArray(artifact.notes) ? artifact.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    if (notes.length) {
      html += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (n) { html += '<li>' + esc(n) + '</li>'; });
      html += '</ul></div>';
    }

    html += '<div class="stats">' + statsText(view.stats) + '</div>';
    html += '<div class="disclaimer">AI 生成，请核对来源；不会自动写入待办。</div>';
    var allowedIds = state.active && Array.isArray(state.active.materialIds)
      ? state.active.materialIds.filter(isNum) : [];
    if (!allowedIds.length) {
      allowedIds = Array.isArray(view.source_task_ids) ? view.source_task_ids.filter(isNum) : [];
    }
    var exportMarkdown = buildExportMarkdown({
      title: 'Agent 结果',
      summary: answer,
      items: items,
      notes: notes,
      sources: sources.length ? sources : allowedIds,
      allowedIds: allowedIds
    });
    html += exportBarHtml(!exportMarkdown);
    /* P2b：多选结果同样可保存为汇总卡 */
    html += summarySaveBarHtml(view.session_id, '');
    html += '<div class="reply-actions"><button type="button" class="btn mini" data-act="repick">换几篇再问</button></div>';
    setBody(ui, html);
    var btn = ui.querySelector('[data-act="repick"]');
    if (btn) btn.addEventListener('click', openPicker);
    bindExportActions(ui, exportMarkdown, view.session_id);
    bindSaveCardAction(ui, view.session_id);
  }

  function renderGroups(items) {
    var groups = {};
    var order = [];
    items.forEach(function (item) {
      var who = item && typeof item.who === 'string' ? item.who.trim() : '';
      var key = who || '__unknown__';
      if (!groups[key]) { groups[key] = []; order.push(key); }
      groups[key].push(item);
    });
    var keys = order.filter(function (k) { return k !== '__unknown__'; });
    keys.sort(function (a, b) { return a.localeCompare(b, 'zh-Hans-CN'); });
    if (order.indexOf('__unknown__') >= 0) keys.push('__unknown__');

    var html = '';
    keys.forEach(function (key) {
      var list = groups[key];
      var name = key === '__unknown__' ? '待确认' : key;
      html += '<div class="cand-group"><div class="group-name">' + esc(name) +
        ' <span>' + list.length + ' 条</span></div><div class="cand-list">';
      list.forEach(function (item) { html += renderItem(item); });
      html += '</div></div>';
    });
    return html;
  }

  function renderItem(item) {
    var what = item && typeof item.what === 'string' && item.what.trim() ? item.what : '—';
    var html = '<div class="cand"><div class="cand-main"><div class="what">' + esc(what) + '</div>';
    html += actionFieldHtml(item, '');
    html += '<div class="src">' + sourceText(item) + '</div></div></div>';
    return html;
  }

  /* P1b：行动项可验证字段。null 不渲染标签；confirmation 恒显示「待确认」，
     即使后端误传 confirmed 也不显示「已确认」。 */
  var PRIORITY_LABELS = { high: '高', medium: '中', low: '低' };

  function cleanText(value) {
    return typeof value === 'string' ? value.trim() : '';
  }

  function actionFieldHtml(item, sourceHtml) {
    var who = cleanText(item && item.who);
    var ownerStatus = item && typeof item.owner_status === 'string' ? item.owner_status : '';
    var when = cleanText(item && item.when);
    var evidence = cleanText(item && item.evidence);
    var position = cleanText(item && item.time_position);
    var priority = item && typeof item.priority === 'string' ? item.priority : '';
    var dependency = cleanText(item && item.dependency);
    var risk = cleanText(item && item.risk);

    var html = '<div class="meta-row"><span class="pill pending">待确认</span>';
    if (ownerStatus === 'ai_suggested' && who) {
      html += '<span class="pill ai">AI 建议</span><span>负责人：' + esc(who) + '</span>';
    } else if (!who || ownerStatus === 'unconfirmed') {
      html += '<span>负责人：待确认</span>';
    } else {
      html += '<span>负责人：' + esc(who) + '</span>';
    }
    if (when) html += '<span>截止：' + esc(when) + '</span>';
    if (sourceHtml) html += '<span>' + sourceHtml + '</span>';
    html += '</div>';
    if (evidence) html += '<div class="field-line evidence">证据：' + esc(evidence) + '</div>';
    if (position) html += '<div class="field-line">位置：' + esc(position) + '</div>';
    var extras = [];
    if (PRIORITY_LABELS[priority]) extras.push('优先级：' + PRIORITY_LABELS[priority]);
    if (dependency) extras.push('依赖：' + esc(dependency));
    if (risk) extras.push('风险：' + esc(risk));
    if (extras.length) html += '<div class="field-line">' + extras.join(' · ') + '</div>';
    return html;
  }

  function sourceText(item) {
    var tid = item && item.source_task_id !== null && item.source_task_id !== undefined
      ? String(item.source_task_id).trim() : '';
    var parts = [];
    if (/^\d+$/.test(tid)) {
      parts.push('<a href="task.html?id=' + encodeURIComponent(tid) + '">材料 #' + esc(tid) + '</a>');
    } else if (tid) {
      parts.push('材料 ' + esc(tid));
    }
    if (item && isNum(item.source_turn)) parts.push('第 ' + intText(item.source_turn) + ' 段');
    return '来源：' + (parts.length ? parts.join(' · ') : '—');
  }

  function statsText(stats) {
    if (!stats || typeof stats !== 'object') {
      return '本次模型调用 <b>—</b> 次 · <b>—</b> tokens · 步骤 <b>—</b> · 耗时 <b>—</b>';
    }
    return '本次模型调用 <b>' + intText(stats.llm_calls) + '</b> 次 · <b>' +
      intText(stats.total_tokens) + '</b> tokens · 步骤 <b>' + intText(stats.steps) +
      '</b> · 耗时 <b>' + secText(stats.latency_ms) + '</b>';
  }

  /* ---------- P6-EXPORT：复制 / 导出 Markdown（只读取白名单字段） ----------
   * 只从 summary / action_items / notes / sources 重建文本，绝不读取 B 的
   * reason / debug / transcript，也不拼 view 里的其它键；来源按当前结果过滤，
   * 未选中的材料不会进入复制内容或文件。 */
  function exportInline(value) {
    return typeof value === 'string' ? value.replace(/\s+/g, ' ').trim() : '';
  }

  function exportSessionShort(value) {
    var raw = typeof value === 'string' ? value.trim().toLowerCase() : '';
    var shortId = raw.slice(0, 8).replace(/[^a-z0-9-]/g, '');
    return shortId || 'unknown';
  }

  function exportFileName(sessionId) {
    return 'agent-' + exportSessionShort(sessionId) + '.md';
  }

  function exportSourceLine(source, allowedIds) {
    var taskId = null;
    var turn = null;
    var quote = '';
    if (isNum(source)) {
      taskId = Math.trunc(source);
    } else if (source && typeof source === 'object') {
      if (isNum(source.task_id)) {
        taskId = Math.trunc(source.task_id);
      } else if (typeof source.task_id === 'string' && /^\d+$/.test(source.task_id.trim())) {
        taskId = parseInt(source.task_id.trim(), 10);
      }
      if (isNum(source.turn) && source.turn > 0) turn = Math.trunc(source.turn);
      quote = exportInline(source.quote);
    }
    if (taskId === null || taskId <= 0) return '';
    if (allowedIds && allowedIds.length && allowedIds.indexOf(taskId) < 0) return '';
    var line = '材料 #' + taskId;
    if (turn !== null) line += ' · 第 ' + turn + ' 段';
    if (quote) line += ' — “' + quote + '”';
    return line;
  }

  function exportItemOwner(item) {
    var who = exportInline(item && item.who);
    var status = item && typeof item.owner_status === 'string' ? item.owner_status : '';
    if (!who || status === 'unconfirmed') return '待确认';
    return who + (status === 'ai_suggested' ? '（AI 建议）' : '');
  }

  function exportItemSource(item) {
    var tid = item && item.source_task_id !== null && item.source_task_id !== undefined
      ? String(item.source_task_id).trim() : '';
    var line = '';
    if (/^\d+$/.test(tid)) line = '材料 #' + tid;
    else if (tid) line = '材料 ' + exportInline(tid);
    else return '—';
    if (item && isNum(item.source_turn) && item.source_turn > 0) {
      line += ' · 第 ' + Math.trunc(item.source_turn) + ' 段';
    }
    return line;
  }

  function buildExportMarkdown(data) {
    var summary = typeof data.summary === 'string' ? data.summary.trim() : '';
    var items = Array.isArray(data.items) ? data.items.filter(function (item) {
      return item && exportInline(item.what);
    }) : [];
    var notes = Array.isArray(data.notes) ? data.notes.map(exportInline).filter(Boolean) : [];
    var allowedIds = Array.isArray(data.allowedIds) ? data.allowedIds.filter(isNum) : [];
    var sources = [];
    var seen = {};
    (Array.isArray(data.sources) ? data.sources : []).forEach(function (source) {
      var line = exportSourceLine(source, allowedIds);
      if (line && !seen[line]) { seen[line] = true; sources.push(line); }
    });
    if (!summary && !items.length && !notes.length && !sources.length) return '';

    var lines = ['# ' + (data.title || 'Agent 结果'), ''];
    if (summary) lines.push('## 摘要', '', summary, '');
    if (items.length) {
      lines.push('## 行动项', '');
      items.forEach(function (item, index) {
        var what = exportInline(item.what);
        if (item.conflict === true) what += '（冲突）';
        lines.push((index + 1) + '. ' + what);
        lines.push('   - 负责人：' + exportItemOwner(item));
        var when = exportInline(item.when);
        if (when) lines.push('   - 截止：' + when);
        var evidence = exportInline(item.evidence);
        if (evidence) lines.push('   - 证据：' + evidence);
        lines.push('   - 来源：' + exportItemSource(item));
      });
      lines.push('');
    }
    if (notes.length) {
      lines.push('## 备注', '');
      notes.forEach(function (note) { lines.push('- ' + note); });
      lines.push('');
    }
    if (sources.length) {
      lines.push('## 来源', '');
      sources.forEach(function (source) { lines.push('- ' + source); });
      lines.push('');
    }
    return lines.join('\n').replace(/\n{3,}/g, '\n\n').trim() + '\n';
  }

  function exportBarHtml(disabled) {
    var flag = disabled ? ' disabled' : '';
    return '<div class="export-bar">' +
      '<button type="button" class="btn mini" data-act="copy-md"' + flag + '>复制 Markdown</button>' +
      '<button type="button" class="btn mini" data-act="export-md"' + flag + '>导出 .md</button>' +
      (disabled ? '<span class="export-hint">本次结果为空，暂无可复制/导出的内容。</span>' : '') +
      '</div>';
  }

  function copyExportText(text) {
    function fallback() {
      var area = document.createElement('textarea');
      area.value = text;
      area.setAttribute('readonly', 'readonly');
      area.style.position = 'fixed';
      area.style.left = '-9999px';
      area.style.top = '0';
      document.body.appendChild(area);
      area.select();
      var ok = false;
      try { ok = document.execCommand('copy'); } catch (e) { ok = false; }
      document.body.removeChild(area);
      toast(ok ? '已复制 Markdown' : '复制失败，请手动选择文本');
    }
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () {
        toast('已复制 Markdown');
      }, fallback);
    } else {
      fallback();
    }
  }

  function downloadExportText(text, fileName) {
    var blob = new Blob([text], { type: 'text/markdown;charset=utf-8' });
    var url = URL.createObjectURL(blob);
    var link = document.createElement('a');
    link.href = url;
    link.download = fileName;
    link.rel = 'noopener';
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
    toast('已导出 ' + fileName);
  }

  function bindExportActions(ui, markdown, sessionId) {
    var copyBtn = ui.querySelector('[data-act="copy-md"]');
    var exportBtn = ui.querySelector('[data-act="export-md"]');
    if (!markdown) {
      if (copyBtn) copyBtn.addEventListener('click', function () { toast('本次结果为空，暂无可复制的内容'); });
      if (exportBtn) exportBtn.addEventListener('click', function () { toast('本次结果为空，暂无可导出的内容'); });
      return;
    }
    if (copyBtn) copyBtn.addEventListener('click', function () { copyExportText(markdown); });
    if (exportBtn) exportBtn.addEventListener('click', function () {
      downloadExportText(markdown, exportFileName(sessionId));
    });
  }

  function renderFailure(ui, view, taskId) {
    setChip(ui, 'failed', '未完成');
    var msg = typeof view.message === 'string' && view.message.trim()
      ? view.message : '本次会话失败，可稍后重试';
    var code = typeof view.error_code === 'string' && view.error_code.trim() ? view.error_code : '';
    var html = '<div class="run-fail"><div class="fail-msg">' + esc(msg) + '</div>';
    if (code) html += '<div class="fail-code">错误码：' + esc(code) + '</div>';
    html += '<div class="stats">' + statsText(view.stats) + '</div>';
    html += '<div class="reply-actions"><button type="button" class="btn mini primary" data-act="retry">重试</button>';
    if (taskId !== null && taskId !== undefined) {
      html += '<a class="btn mini" href="task.html?id=' + encodeURIComponent(taskId) + '">去材料详情页</a>';
    } else {
      html += '<button type="button" class="btn mini" data-act="repick">换几篇再问</button>';
    }
    html += '</div></div>';
    setBody(ui, html);
    var btn = ui.querySelector('[data-act="retry"]');
    if (btn) {
      btn.addEventListener('click', function () {
        retrySession(ui, view.session_id, taskId, ui.dataset.goal, ui.dataset.label);
      });
    }
    var repick = ui.querySelector('[data-act="repick"]');
    if (repick) repick.addEventListener('click', openPicker);
  }

  /** ui.dataset 上保存多选会话的上下文（问题/材料列表），重试与刷新都原样复用。 */
  function uiExtra(ui) {
    var ids = [];
    try {
      var parsed = JSON.parse(ui.dataset.materialIds || '[]');
      if (Array.isArray(parsed)) ids = parsed.map(Number).filter(function (n) { return isFinite(n) && n > 0; });
    } catch (e) { ids = []; }
    return {
      mode: ui.dataset.mode === 'multi' ? 'multi'
        : (ui.dataset.mode === 'collection' ? 'collection' : 'single'),
      question: ui.dataset.question || '',
      materialIds: ids,
      collectionId: Number(ui.dataset.collectionId) || null,
      collectionName: ui.dataset.collectionName || '',
      collectionCount: Number(ui.dataset.collectionCount) || 0
    };
  }

  function retrySession(ui, sessionId, taskId, goal, label) {
    if (state.busy) { toast('本次分析还在进行，完成后可再重试'); return; }
    state.busy = true;
    setGoalEnabled(false);
    goalNoteTextEl.textContent = '正在重试…';
    setChip(ui, 'queued', '提交中');
    setBody(ui, loadingBody('正在重试…'));
    reqJson('POST', 'api/v1/agent/sessions/' + encodeURIComponent(sessionId) + '/retry').then(function (data) {
      if (data.__httpStatus === 202 && data.session_id) {
        beginSession(ui, data, taskId, goal, label, uiExtra(ui));
      } else {
        renderRequestError(ui, data, taskId, goal, label);
        finishBusy();
      }
    });
  }

  function renderStalled(ui, active) {
    setChip(ui, 'running', '处理中');
    setBody(ui, '<div class="run-note">仍在处理，可稍后刷新。会话可能仍在后台运行；刷新状态不会重复计费。</div>' +
      '<div class="reply-actions"><button type="button" class="btn mini" data-act="refresh">刷新状态</button></div>');
    var btn = ui.querySelector('[data-act="refresh"]');
    if (btn) {
      btn.addEventListener('click', function () {
        btn.disabled = true;
        btn.textContent = '刷新中…';
        refreshSession(ui, active.id, active.taskId, active.goal, active.label);
      });
    }
  }

  function refreshSession(ui, id, taskId, goal, label) {
    setBody(ui, loadingBody('正在刷新状态…'));
    reqJson('GET', 'api/v1/agent/sessions/' + encodeURIComponent(id)).then(function (data) {
      if (data.__httpStatus === 200 && data.session_id) {
        /* 已有别的会话在跟踪时不抢占轮询：只做一次性读取，避免两条会话共用一份定时器 */
        if (state.active && state.active.id !== id) {
          renderSession(ui, data);
          if (!terminal(data.status)) {
            renderStalled(ui, { id: id, taskId: taskId, goal: goal, label: label });
          }
          return;
        }
        if (!state.active) {
          var extra = uiExtra(ui);
          state.active = {
            id: id, taskId: taskId, goal: goal, label: label,
            mode: extra.mode, question: extra.question, materialIds: extra.materialIds,
            attempt: isNum(data.attempt) ? data.attempt : 1,
            deadline: Date.now() + POLL_TIMEOUT_MS, timer: null
          };
          state.busy = true;
          setGoalEnabled(false);
        } else {
          state.active.deadline = Date.now() + POLL_TIMEOUT_MS;
        }
        renderSession(ui, data);
        if (terminal(data.status)) { finishBusy(); loadQuota(); }
        else schedulePoll(ui);
      } else {
        renderRequestError(ui, data, taskId, goal, label);
        finishBusy();
      }
    });
  }

  function defaultErrorText(status, code) {
    if (status === 0) return '无法连接服务，请检查网络后重试';
    if (status === 429) return '请求太频繁或额度已用完，请稍后重试';
    if (status === 503) return 'Agent 服务未启动或暂不可用';
    if (status === 504) return 'Agent 服务响应超时，请稍后重试';
    if (status === 502) return 'Agent 返回异常，请稍后重试';
    if (status === 404) return '会话不存在或无权访问';
    if (status === 409) return '只能合并两条已完成的回答';
    if (code === 'TASK_NOT_DONE') return '这条材料还没处理完，完成后再让 Agent 分析';
    return '请求失败，请稍后重试';
  }

  function renderRequestError(ui, data, taskId, goal, label) {
    var status = data.__httpStatus || 0;
    setChip(ui, 'failed', status === 0 ? '连接失败' : '未发起');
    var code = typeof data.code === 'string' && data.code.trim() ? data.code : (status === 0 ? 'NETWORK' : '');
    var msg = typeof data.message === 'string' && data.message.trim()
      ? data.message : defaultErrorText(status, code);
    var retryable = status === 0 || !NO_RETRY_CODES[code];

    var html = '<div class="run-fail"><div class="fail-msg">' + esc(msg) + '</div>';
    if (code) html += '<div class="fail-code">错误码：' + esc(code) + '</div>';
    if (data.__retryAfter) html += '<div class="run-note">可在约 ' + esc(data.__retryAfter) + ' 秒后重试。</div>';
    html += '<div class="stats">' + statsText(null) + '</div>';
    if (retryable) {
      html += '<div class="reply-actions"><button type="button" class="btn mini primary" data-act="again">重试</button></div>';
    }
    html += '</div>';
    setBody(ui, html);

    var btn = ui.querySelector('[data-act="again"]');
    if (btn) {
      btn.addEventListener('click', function () {
        btn.disabled = true;
        btn.textContent = '已重试';
        var extra = uiExtra(ui);
        if (extra.mode === 'multi') {
          if (!extra.materialIds.length || !extra.question) {
            toast('请重新选择笔记后再问');
            openPicker();
            return;
          }
          state.busy = true;
          setGoalEnabled(false);
          submitMulti(ui, extra.question, extra.materialIds);
          return;
        }
        var tid = Number(ui.dataset.taskId);
        start(goal, label, isFinite(tid) && tid > 0 ? tid : null, true);
      });
    }
  }

  function finishBusy() {
    stopPolling();
    state.active = null;
    state.busy = false;
    setGoalEnabled(state.materials.length > 0);
    goalNoteTextEl.textContent = state.materials.length
      ? '在底部选材料，再点上面任意目标' : '还没有可用的材料';
    updateComposer();
    loadHistory();
  }

  function newChat() {
    setMode('materials');
    stopPolling();
    state.active = null;
    state.busy = false;
    chatEl.innerHTML = '';
    chatEl.classList.remove('on');
    emptyEl.classList.remove('hide');
    setGoalEnabled(state.materials.length > 0);
    goalNoteTextEl.textContent = state.materials.length
      ? '在底部选材料，再点上面任意目标' : '还没有可用的材料';
    inputEl.value = '';
    updateComposer();
    scrollStage();
  }

  /* ---------- P1a：回答历史（列表 / 恢复 / 勾选两条合并） ---------- */

  function goalLabel(goal) {
    return GOAL_LABEL[goal] || '历史回答';
  }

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

  function confirmPickerCollection() {
    var collection = findCollection(state.picker.collectionSelected);
    if (!collection) return;
    state.pickedCollection = {
      id: Number(collection.id),
      name: typeof collection.name === 'string' ? collection.name : '未命名笔记集',
      item_count: isNum(collection.item_count) ? collection.item_count : 0
    };
    state.picked = [];
    closePicker();
    updateComposer();
    toast('已选笔记集「' + state.pickedCollection.name + '」');
  }

  function addUserBubbleCollection(question, collection) {
    var el = document.createElement('div');
    el.className = 'msg user';
    var meta = '笔记集「' + esc(collection.name) + '」· ' + collection.item_count + ' 条材料';
    el.innerHTML = '<div class="msg-avatar">你</div><div class="bubble">' + esc(question) +
      '<div class="ask-meta picked-tag">' + meta + '</div></div>';
    chatEl.appendChild(el);
  }

  function submitCollectionAsk(ui, question, collection) {
    setChip(ui, 'queued', '提交中');
    setMeta(ui, '笔记集「' + collection.name + '」· 第 1 次');
    setBody(ui, loadingBody('正在提交…'));
    reqJson('POST', 'api/v1/agent/sessions', {
      collection_id: Number(collection.id),
      question: question,
      goal: 'ask'
    }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, null, 'ask', '笔记集提问', {
          mode: 'collection',
          collectionId: Number(collection.id),
          collectionName: collection.name,
          collectionCount: Number(collection.item_count) || 0,
          question: question,
          materialIds: []
        });
      } else {
        renderRequestError(ui, data, null, 'ask', '笔记集提问');
        finishBusy();
      }
    });
  }

  function addUserBubbleMulti(question, ids) {
    var el = document.createElement('div');
    el.className = 'msg user';
    var meta = '已选 ' + ids.length + ' 条笔记：' + ids.map(function (id) {
      return '材料 #' + esc(id);
    }).join('、');
    el.innerHTML = '<div class="msg-avatar">你</div><div class="bubble">' + esc(question) +
      '<div class="ask-meta picked-tag">' + meta + '</div></div>';
    chatEl.appendChild(el);
  }

  function submitMulti(ui, question, ids) {
    setChip(ui, 'queued', '提交中');
    setMeta(ui, '已选 ' + ids.length + ' 条笔记 · 第 1 次');
    setBody(ui, loadingBody('正在提交…'));
    reqJson('POST', 'api/v1/agent/sessions', {
      material_ids: ids,
      question: question,
      goal: 'ask'
    }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, null, 'ask', '多材料提问', {
          mode: 'multi', question: question, materialIds: ids
        });
      } else {
        renderRequestError(ui, data, null, 'ask', '多材料提问');
        finishBusy();
      }
    });
  }

  function startMulti() {
    if (state.busy) { toast('本次分析还在进行，完成后可再发起'); return; }
    var question = inputEl.value.trim();
    var collection = state.pickedCollection;
    if (!state.picked.length && !collection) { toast('先选择 1–5 条笔记或一个笔记集'); openPicker(); return; }
    if (!question) { toast('请输入你的问题'); inputEl.focus(); return; }
    if (question.length > 500) { toast('问题最多 500 字'); return; }
    var ids = state.picked.map(function (p) { return Number(p.id); });

    state.busy = true;
    setGoalEnabled(false);
    reloadEl.hidden = true;
    goalNoteTextEl.textContent = collection
      ? '本次笔记集提问进行中，完成后可再发起'
      : '本次多材料提问进行中，完成后可再发起';
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    updateComposer();

    if (collection) addUserBubbleCollection(question, collection);
    else addUserBubbleMulti(question, ids);
    var ui = addAgentBubble();
    ui.dataset.mode = collection ? 'collection' : 'multi';
    ui.dataset.goal = 'ask';
    ui.dataset.label = collection ? '笔记集提问' : '多材料提问';
    ui.dataset.question = question;
    ui.dataset.materialIds = JSON.stringify(ids);
    ui.dataset.collectionId = collection ? String(collection.id) : '';
    ui.dataset.collectionName = collection ? collection.name : '';
    ui.dataset.collectionCount = collection ? String(collection.item_count) : '';
    ui.dataset.taskId = '';
    if (collection) submitCollectionAsk(ui, question, collection);
    else submitMulti(ui, question, ids);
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

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.PRIORITY_LABELS = PRIORITY_LABELS;
  AP.actionFieldHtml = actionFieldHtml;
  AP.addHistoryBubble = addHistoryBubble;
  AP.addMergeBubble = addMergeBubble;
  AP.addUserBubbleCollection = addUserBubbleCollection;
  AP.addUserBubbleMulti = addUserBubbleMulti;
  AP.beginSession = beginSession;
  AP.bindExportActions = bindExportActions;
  AP.bindHistoryReload = bindHistoryReload;
  AP.buildExportMarkdown = buildExportMarkdown;
  AP.cleanText = cleanText;
  AP.confirmPickerCollection = confirmPickerCollection;
  AP.copyExportText = copyExportText;
  AP.defaultErrorText = defaultErrorText;
  AP.downloadExportText = downloadExportText;
  AP.exportBarHtml = exportBarHtml;
  AP.exportFileName = exportFileName;
  AP.exportInline = exportInline;
  AP.exportItemOwner = exportItemOwner;
  AP.exportItemSource = exportItemSource;
  AP.exportSessionShort = exportSessionShort;
  AP.exportSourceLine = exportSourceLine;
  AP.finishBusy = finishBusy;
  AP.goalLabel = goalLabel;
  AP.historyCount = historyCount;
  AP.historyCountTop = historyCountTop;
  AP.historyItemById = historyItemById;
  AP.historyList = historyList;
  AP.historyPane = historyPane;
  AP.historyRefresh = historyRefresh;
  AP.historySelected = historySelected;
  AP.historyToggle = historyToggle;
  AP.loadHistory = loadHistory;
  AP.mergeBtn = mergeBtn;
  AP.mergeItemSource = mergeItemSource;
  AP.mergeSelectedHistory = mergeSelectedHistory;
  AP.newChat = newChat;
  AP.pollOnce = pollOnce;
  AP.refreshSession = refreshSession;
  AP.renderArtifact = renderArtifact;
  AP.renderFailure = renderFailure;
  AP.renderGroups = renderGroups;
  AP.renderHistory = renderHistory;
  AP.renderItem = renderItem;
  AP.renderMergeError = renderMergeError;
  AP.renderMergeResult = renderMergeResult;
  AP.renderMultiArtifact = renderMultiArtifact;
  AP.renderRequestError = renderRequestError;
  AP.renderSession = renderSession;
  AP.renderStalled = renderStalled;
  AP.restoreHistory = restoreHistory;
  AP.retrySession = retrySession;
  AP.schedulePoll = schedulePoll;
  AP.sourceText = sourceText;
  AP.start = start;
  AP.startMulti = startMulti;
  AP.statsText = statsText;
  AP.stopPolling = stopPolling;
  AP.submitCollectionAsk = submitCollectionAsk;
  AP.submitMulti = submitMulti;
  AP.toggleHistorySelection = toggleHistorySelection;
  AP.uiExtra = uiExtra;
})(window.AgentPage = window.AgentPage || {});
