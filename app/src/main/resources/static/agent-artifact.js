/* 渲染构件：单材料 / 多选结果、分组、行动项可验证字段、来源与统计（P6 技术债拆分）
 * 从 agent-run.js 原样搬出，逻辑未改。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function bindExportActions() { return AP.bindExportActions.apply(this, arguments); }
  function bindSaveCardAction() { return AP.bindSaveCardAction.apply(this, arguments); }
  function buildExportMarkdown() { return AP.buildExportMarkdown.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function exportBarHtml() { return AP.exportBarHtml.apply(this, arguments); }
  function intText() { return AP.intText.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function openPicker() { return AP.openPicker.apply(this, arguments); }
  function secText() { return AP.secText.apply(this, arguments); }
  function setBody() { return AP.setBody.apply(this, arguments); }
  function summarySaveBarHtml() { return AP.summarySaveBarHtml.apply(this, arguments); }
  var state = AP.state;
  /* P1b：行动项可验证字段。null 不渲染标签；confirmation 恒显示「待确认」，
     即使后端误传 confirmed 也不显示「已确认」。 */
  var PRIORITY_LABELS = { high: '高', medium: '中', low: '低' };

  function renderArtifact(ui, view) {
    var artifact = view.artifact || {};
    var items = Array.isArray(artifact.action_items) ? artifact.action_items : [];
    var html = '';

    html += '<div class="verdict"><div class="verdict-label">结论</div><div class="verdict-text">' +
      esc(artifact.summary || '—') + '</div></div>';

    var notes = Array.isArray(artifact.notes) ? artifact.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    var ids = Array.isArray(view.source_task_ids) ? view.source_task_ids.filter(isNum) : [];
    if (ids.length) {
      html += '<div class="src-row"><span>参考来源</span>';
      ids.forEach(function (id) {
        html += '<a class="src-chip" href="task.html?id=' + encodeURIComponent(id) + '">材料 #' + esc(id) + '</a>';
      });
      html += '</div>';
    }

    /* 默认只留正文 + 来源；行动项/备注/统计/导出收进「更多」 */
    var more = '';
    more += '<div class="cand-head">候选行动项 <b>' + items.length + '</b> 条' +
      '<span class="cand-hint">按负责人分组 · 需你确认后才写入待办</span></div>';
    more += items.length ? renderGroups(items)
      : '<div class="run-note">本次没有可用的候选行动项。</div>';
    if (notes.length) {
      more += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (n) { more += '<li>' + esc(n) + '</li>'; });
      more += '</ul></div>';
    }
    more += '<div class="stats">' + statsText(view.stats) + '</div>';
    more += '<div class="disclaimer">AI 生成，请核对来源；不会自动写入待办。</div>';
    var exportMarkdown = buildExportMarkdown({
      title: 'Agent 结果',
      summary: artifact.summary,
      items: items,
      notes: notes,
      sources: ids
    });
    more += exportBarHtml(!exportMarkdown);
    /* P2b：单条回答可保存为汇总卡（内容由后端从会话快照生成，前端不提交产物） */
    more += summarySaveBarHtml(view.session_id, '');
    if (isNum(view.task_id)) {
      more += '<div class="reply-actions"><a class="btn mini" href="task.html?id=' +
        encodeURIComponent(view.task_id) + '">去材料详情页确认候选</a></div>';
    }
    html += '<details class="more"><summary>更多（行动项 / 备注 / 统计 / 导出）</summary>' +
      more + '</details>';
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
    var notes = Array.isArray(artifact.notes) ? artifact.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    /* 默认只留正文 + 来源；行动项/备注/统计/导出收进「更多」 */
    var more = '';
    if (items.length) {
      more += '<div class="cand-head">顺带整理的行动项 <b>' + items.length + '</b> 条' +
        '<span class="cand-hint">需你确认后才写入待办</span></div>' + renderGroups(items);
    }
    if (notes.length) {
      more += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (n) { more += '<li>' + esc(n) + '</li>'; });
      more += '</ul></div>';
    }
    more += '<div class="stats">' + statsText(view.stats) + '</div>';
    more += '<div class="disclaimer">AI 生成，请核对来源；不会自动写入待办。</div>';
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
    more += exportBarHtml(!exportMarkdown);
    /* P2b：多选结果同样可保存为汇总卡 */
    more += summarySaveBarHtml(view.session_id, '');
    more += '<div class="reply-actions"><button type="button" class="btn mini" data-act="repick">换几篇再问</button></div>';
    html += '<details class="more"><summary>更多（行动项 / 备注 / 统计 / 导出）</summary>' +
      more + '</details>';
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

  AP.renderArtifact = renderArtifact;
  AP.renderMultiArtifact = renderMultiArtifact;
  AP.renderGroups = renderGroups;
  AP.renderItem = renderItem;
  AP.cleanText = cleanText;
  AP.actionFieldHtml = actionFieldHtml;
  AP.sourceText = sourceText;
  AP.statsText = statsText;
  AP.PRIORITY_LABELS = PRIORITY_LABELS;
})(window.AgentPage = window.AgentPage || {});
