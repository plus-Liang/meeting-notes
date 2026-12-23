/* 渲染构件：单材料 / 多选结果、来源与统计（P6 技术债拆分）
 * 从 agent-run.js 原样搬出，逻辑未改。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function bindExportActions() { return AP.bindExportActions.apply(this, arguments); }
  function buildExportMarkdown() { return AP.buildExportMarkdown.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function exportBarHtml() { return AP.exportBarHtml.apply(this, arguments); }
  function intText() { return AP.intText.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function openPicker() { return AP.openPicker.apply(this, arguments); }
  function secText() { return AP.secText.apply(this, arguments); }
  function setBody() { return AP.setBody.apply(this, arguments); }
  var state = AP.state;

  /* D-427：把查询理解的时间/范围显示给用户；只显示用户可见槽位，不显示 prompt/confidence。 */
  function planBarHtml(view) {
    var plan = view && view.query_plan;
    if (!plan || (plan.intent !== 'answer' && plan.intent !== 'list')) return '';
    var time = plan.time_label || '全部时间';
    var scope = '自动检索';
    if (plan.scope_mode === 'selected') {
      var picked = Array.isArray(plan.material_ids) ? plan.material_ids.length : 0;
      scope = '仅勾选 ' + picked + ' 份';
    } else if (plan.scope_mode === 'explicit') {
      scope = '按问题点名的材料';
    }
    var question = plan.rewritten_query || plan.original_question || '';
    var html = '<div class="plan-bar" data-plan-question="' + esc(question) +
      '" data-plan-intent="' + esc(plan.intent || '') + '">';
    html += '<span class="plan-chip">时间：' + esc(time) + '</span>';
    html += '<span class="plan-chip">材料：' + esc(scope) + '</span>';
    html += '<select class="plan-time" aria-label="改时间">' +
      '<option value="">改时间…</option>' +
      '<option value="今天">今天</option>' +
      '<option value="最近一周">最近一周</option>' +
      '<option value="上个月">上个月</option>' +
      '<option value="__all__">全部时间</option></select>';
    html += '<button type="button" class="plan-btn" data-plan-act="materials">改材料</button>';
    html += '</div>';
    return html;
  }

  function bindPlanActions(ui, view) {
    var bar = ui && ui.querySelector ? ui.querySelector('.plan-bar') : null;
    if (!bar) return;
    var question = bar.getAttribute('data-plan-question') || '';
    var select = bar.querySelector('.plan-time');
    if (select) {
      select.addEventListener('change', function () {
        var phrase = select.value;
        if (!phrase) return;
        AP.replanTime(question, phrase === '__all__' ? '' : phrase,
          bar.getAttribute('data-plan-intent') || '');
      });
    }
    var btn = bar.querySelector('[data-plan-act="materials"]');
    if (btn) {
      btn.addEventListener('click', function () { AP.replanMaterials(question); });
    }
  }

  function renderArtifact(ui, view) {
    var artifact = view.artifact || {};
    var html = planBarHtml(view);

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

    /* 默认只留正文 + 来源；备注/统计/导出收进「更多」 */
    var more = '';
    if (notes.length) {
      more += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (n) { more += '<li>' + esc(n) + '</li>'; });
      more += '</ul></div>';
    }
    more += '<div class="stats">' + statsText(view.stats) + '</div>';
    more += '<div class="disclaimer">AI 生成，请核对来源</div>';
    var exportMarkdown = buildExportMarkdown({
      title: 'Agent 结果',
      summary: artifact.summary,
      notes: notes,
      sources: ids
    });
    more += exportBarHtml(!exportMarkdown);
    html += '<details class="more"><summary>更多（备注 / 统计 / 导出）</summary>' +
      more + '</details>';
    setBody(ui, html);
    bindExportActions(ui, exportMarkdown, view.session_id);
    bindPlanActions(ui, view);
  }

  /* P0 多选：回答 + 每条来源「材料 #N · 第 N 段」（页面不渲染模型自评 confidence） */
  function renderMultiArtifact(ui, view) {
    var artifact = view.artifact || {};
    var answer = typeof artifact.summary === 'string' ? artifact.summary.trim() : '';
    var html = planBarHtml(view);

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
    if (lines.length) {
      html += '<div class="multi-src"><div class="src-label">来源</div>' +
        lines.join('') + '</div>';
    }

    var notes = Array.isArray(artifact.notes) ? artifact.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    /* 默认只留正文 + 来源；备注/统计/导出收进「更多」 */
    var more = '';
    if (notes.length) {
      more += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (n) { more += '<li>' + esc(n) + '</li>'; });
      more += '</ul></div>';
    }
    more += '<div class="stats">' + statsText(view.stats) + '</div>';
    more += '<div class="disclaimer">AI 生成，请核对来源</div>';
    var allowedIds = state.active && Array.isArray(state.active.materialIds)
      ? state.active.materialIds.filter(isNum) : [];
    if (!allowedIds.length) {
      allowedIds = Array.isArray(view.source_task_ids) ? view.source_task_ids.filter(isNum) : [];
    }
    var exportMarkdown = buildExportMarkdown({
      title: 'Agent 结果',
      summary: answer,
      notes: notes,
      sources: sources.length ? sources : allowedIds,
      allowedIds: allowedIds
    });
    more += exportBarHtml(!exportMarkdown);
    more += '<div class="reply-actions"><button type="button" class="btn mini" data-act="repick">换几篇再问</button></div>';
    html += '<details class="more"><summary>更多（备注 / 统计 / 导出）</summary>' +
      more + '</details>';
    setBody(ui, html);
    var btn = ui.querySelector('[data-act="repick"]');
    if (btn) btn.addEventListener('click', openPicker);
    bindExportActions(ui, exportMarkdown, view.session_id);
    bindPlanActions(ui, view);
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
  AP.statsText = statsText;
})(window.AgentPage = window.AgentPage || {});
