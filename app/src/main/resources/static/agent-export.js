/* 导出：会话摘要 → Markdown（只读白名单字段）、复制/下载与按钮绑定（P6 技术债拆分）
 * 从 agent-run.js 原样搬出，逻辑未改。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }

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

  AP.exportInline = exportInline;
  AP.exportSessionShort = exportSessionShort;
  AP.exportFileName = exportFileName;
  AP.exportSourceLine = exportSourceLine;
  AP.exportItemOwner = exportItemOwner;
  AP.exportItemSource = exportItemSource;
  AP.buildExportMarkdown = buildExportMarkdown;
  AP.exportBarHtml = exportBarHtml;
  AP.copyExportText = copyExportText;
  AP.downloadExportText = downloadExportText;
  AP.bindExportActions = bindExportActions;
})(window.AgentPage = window.AgentPage || {});
