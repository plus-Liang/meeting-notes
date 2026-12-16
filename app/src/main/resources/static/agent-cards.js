/* 汇总卡层：汇总卡保存/列表/详情/删除、写回待办
 * 由 agent-preview.html 原内联脚本按职责纯机械搬迁（P6 技术债拆分），
 * 未改任何 API/文案/DOM/样式/事件逻辑；跨文件调用统一经 window.AgentPage 挂载。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function actionFieldHtml() { return AP.actionFieldHtml.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function formatTime() { return AP.formatTime.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function sourceText() { return AP.sourceText.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  var state = AP.state;

  /* P2b：汇总卡元素 */
  var cardsList = $('cardsList');
  var cardsCount = $('cardsCount');
  var cardsRefresh = $('cardsRefresh');
  var cardModal = $('cardModal');
  var cardModalBackdrop = $('cardModalBackdrop');
  var cardModalClose = $('cardModalClose');
  var cardModalSub = $('cardModalSub');
  var cardDetail = $('cardDetail');
  var cardDeleteBtn = $('cardDeleteBtn');
  var cardDoneBtn = $('cardDoneBtn');
  var cardFootMsg = $('cardFootMsg');

  /* P6-WRITEBACK：写回待办元素 */
  var cardWritebackBtn = $('cardWritebackBtn');
  var wbModal = $('wbModal');
  var wbBackdrop = $('wbBackdrop');
  var wbClose = $('wbClose');
  var wbCancel = $('wbCancel');
  var wbSearch = $('wbSearch');
  var wbTaskList = $('wbTaskList');
  var wbItemList = $('wbItemList');
  var wbError = $('wbError');
  var wbOk = $('wbOk');
  var wbConfirm = $('wbConfirm');
  var wbConfirmText = $('wbConfirmText');
  var wbConfirmBtn = $('wbConfirmBtn');
  var wbBack = $('wbBack');
  var wbNext = $('wbNext');
  var wbCount = $('wbCount');
  var wbSub = $('wbSub');

  /* ---------- P2b：汇总卡（保存 / 列表 / 详情 / 软删） ----------
   * 只调用本卡新增的 /api/v1/agent/summaries 四个端点；卡内容由后端从会话快照生成，
   * 前端只出示「保存 / 查看 / 删除」，不提交 summary/action_items。
   * 历史回答与合并的列表/勾选/恢复逻辑不动，保存按钮是结果区末尾独立一行。 */

  function summarySaveBarHtml(sessionId, disabledHint) {
    var id = typeof sessionId === 'string' ? sessionId.trim() : '';
    var valid = /^[0-9a-fA-F]{32}$/.test(id);
    if (!valid) {
      return '<div class="save-bar">' +
        '<button type="button" class="btn mini" disabled>保存为汇总卡</button>' +
        '<span class="save-hint">' + esc(disabledHint || '本次回答没有会话 id，暂不能保存') + '</span></div>';
    }
    return '<div class="save-bar">' +
      '<button type="button" class="btn mini primary" data-act="save-card">保存为汇总卡</button>' +
      '<span class="save-hint">只保存摘要 / 行动项 / 来源 / 备注，不写回待办</span></div>';
  }

  function bindSaveCardAction(ui, sessionId) {
    var btn = ui.querySelector('[data-act="save-card"]');
    if (!btn) return;
    var id = String(sessionId || '').trim();
    btn.addEventListener('click', function () {
      if (btn.disabled) return;
      btn.disabled = true;
      btn.textContent = '保存中…';
      reqJson('POST', 'api/v1/agent/summaries', { session_id: id }).then(function (data) {
        if (data.__httpStatus === 201 && isNum(data.id)) {
          btn.textContent = '已保存';
          toast('已保存为汇总卡');
          loadCards();
          return;
        }
        btn.disabled = false;
        btn.textContent = '保存为汇总卡';
        toast(cardsErrorText(data, '保存失败，请稍后重试'));
      });
    });
  }

  function cardsErrorText(data, fallback) {
    var status = data && data.__httpStatus ? data.__httpStatus : 0;
    if (status === 401) return '登录已失效，请刷新页面重新登录。';
    if (data && typeof data.message === 'string' && data.message.trim()) return data.message.trim();
    if (status === 0) return '无法连接服务，请检查网络后重试';
    return fallback;
  }

  function renderCards() {
    var cards = state.cards;
    var items = cards.items || [];
    if (cardsCount) cardsCount.textContent = String(items.length);
    if (!cardsList) return;
    if (cards.loading && !items.length) {
      cardsList.innerHTML = '<div class="cards-empty">正在加载汇总卡…</div>';
      return;
    }
    if (cards.error && !items.length) {
      cardsList.innerHTML = '<div class="cards-empty">' + esc(cards.error) +
        '<br><button type="button" class="link-btn" data-act="reload-cards">重新加载</button></div>';
      bindCardsReload();
      return;
    }
    if (!items.length) {
      cardsList.innerHTML = '<div class="cards-empty">还没有保存的汇总卡。<br>在回答下方点「保存为汇总卡」。</div>';
      return;
    }
    var html = '';
    items.forEach(function (card) {
      if (!card || !isNum(card.id)) return;
      var title = typeof card.title === 'string' && card.title.trim() ? card.title.trim() : '未命名汇总卡';
      var summary = typeof card.summary === 'string' ? card.summary.trim() : '';
      var sources = Array.isArray(card.source_task_ids) ? card.source_task_ids.filter(isNum) : [];
      var sourceText = sources.length
        ? '<span>来源 ' + sources.map(function (sid) { return '#' + esc(sid); }).join('、') + '</span>' : '';
      var time = formatTime(card.created_at);
      html += '<button type="button" class="card-item" data-card-id="' + esc(String(card.id)) + '">' +
        '<span class="card-item-title">' + esc(title) + '</span>' +
        (summary ? '<span class="card-item-summary">' + esc(summary) + '</span>' : '') +
        '<span class="card-item-meta">' + (time ? '<span>' + esc(time) + '</span>' : '') + sourceText + '</span>' +
        '</button>';
    });
    cardsList.innerHTML = html;
  }

  function bindCardsReload() {
    var btn = cardsList ? cardsList.querySelector('[data-act="reload-cards"]') : null;
    if (btn) {
      btn.addEventListener('click', function () {
        state.cards.error = '';
        loadCards();
      });
    }
  }

  function loadCards() {
    if (!state.cards || state.cards.loading) return;
    state.cards.loading = true;
    if (cardsRefresh) cardsRefresh.disabled = true;
    renderCards();
    return reqJson('GET', 'api/v1/agent/summaries?limit=20').then(function (data) {
      state.cards.loading = false;
      if (cardsRefresh) cardsRefresh.disabled = false;
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        state.cards.items = data.items;
        state.cards.error = '';
      } else {
        state.cards.error = cardsErrorText(data, '汇总卡加载失败，请稍后重试。');
      }
      renderCards();
    });
  }

  function openCardModal(id) {
    if (!cardModal) return;
    state.cards.openId = String(id);
    state.cards.detail = null;
    state.cards.deleting = false;
    if (cardFootMsg) cardFootMsg.textContent = '';
    if (cardWritebackBtn) {
      cardWritebackBtn.disabled = true;
      cardWritebackBtn.textContent = '写回待办';
      cardWritebackBtn.title = '';
    }
    if (cardDeleteBtn) {
      cardDeleteBtn.disabled = false;
      cardDeleteBtn.textContent = '删除这张卡';
      cardDeleteBtn.dataset.confirm = '';
    }
    if (cardDetail) cardDetail.innerHTML = '<div class="cards-empty">正在加载卡片…</div>';
    if (cardModalSub) cardModalSub.textContent = '';
    cardModal.hidden = false;
    document.body.classList.add('modal-open');
    if (cardModalClose) cardModalClose.focus();
    reqJson('GET', 'api/v1/agent/summaries/' + encodeURIComponent(id)).then(function (data) {
      if (data.__httpStatus === 200 && isNum(data.id)) {
        renderCardDetail(data);
        return;
      }
      if (cardDetail) {
        cardDetail.innerHTML = '<div class="cards-empty">' +
          esc(cardsErrorText(data, '卡片加载失败，请稍后重试。')) +
          '<br><button type="button" class="link-btn" data-act="reload-card">重新加载</button></div>';
        var retry = cardDetail.querySelector('[data-act="reload-card"]');
        if (retry) retry.addEventListener('click', function () { openCardModal(id); });
      }
      if (cardDeleteBtn) cardDeleteBtn.disabled = true;
      if (data.__httpStatus === 404) loadCards();
    });
  }

  function renderCardDetail(card) {
    state.cards.detail = card;
    var wbItems = wbCardItems(card);
    if (cardWritebackBtn) {
      cardWritebackBtn.disabled = wbItems.length === 0;
      cardWritebackBtn.textContent = '写回待办';
      cardWritebackBtn.title = wbItems.length
        ? '把勾选的行动项追加到某个已完成材料的待办末尾'
        : '这张卡没有可写回的行动项';
    }
    var items = Array.isArray(card.action_items) ? card.action_items : [];
    var sources = Array.isArray(card.sources) ? card.sources : [];
    var notes = Array.isArray(card.notes) ? card.notes.filter(function (n) {
      return typeof n === 'string' && n.trim();
    }) : [];
    var sourceIds = Array.isArray(card.source_task_ids) ? card.source_task_ids.filter(isNum) : [];
    var time = formatTime(card.created_at);
    var updated = formatTime(card.updated_at);
    if (cardModalSub) cardModalSub.textContent = time ? '保存于 ' + time : '';

    var html = '<div class="card-detail-title">' + esc(card.title || '未命名汇总卡') + '</div>';
    html += '<div class="card-detail-meta">' +
      (time ? '<span>保存于 ' + esc(time) + '</span>' : '') +
      (updated && updated !== time ? '<span>更新于 ' + esc(updated) + '</span>' : '') +
      (sourceIds.length
        ? '<span>来源 ' + sourceIds.map(function (sid) { return '#' + esc(sid); }).join('、') + '</span>' : '') +
      '</div>';
    html += '<div class="verdict"><div class="verdict-label">摘要</div><div class="verdict-text">' +
      esc(card.summary || '—') + '</div></div>';

    html += '<div class="cand-head">行动项 <b>' + items.length + '</b> 条' +
      '<span class="cand-hint">保存自 Agent 回答 · 仍是候选，需到材料详情页确认</span></div>';
    if (!items.length) {
      html += '<div class="run-note">这张卡没有行动项。</div>';
    } else {
      html += '<div class="cand-list">';
      items.forEach(function (item) {
        if (!item || typeof item.what !== 'string' || !item.what.trim()) return;
        html += '<div class="cand"><div class="cand-main"><div class="what">' + esc(item.what.trim()) +
          '</div>' + actionFieldHtml(item, '') + '<div class="src">' + sourceText(item) + '</div></div></div>';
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
    if (!sourceLines.length && sourceIds.length) {
      sourceIds.forEach(function (sid) {
        sourceLines.push('<div class="src-line"><a href="task.html?id=' + encodeURIComponent(sid) +
          '">材料 #' + esc(sid) + '</a></div>');
      });
    }
    html += '<div class="multi-src"><div class="src-label">来源</div>' +
      (sourceLines.length ? sourceLines.join('') : '<div class="src-line">这张卡没有记录来源。</div>') + '</div>';

    if (notes.length) {
      html += '<div class="notes"><div class="notes-label">备注</div><ul>';
      notes.forEach(function (note) { html += '<li>' + esc(note) + '</li>'; });
      html += '</ul></div>';
    }
    html += '<div class="wb-bar"><span class="wb-hint">写回只会把勾选的行动项追加到目标材料待办末尾，' +
      '不覆盖原待办；写入后仍需在材料详情页确认。</span></div>';
    if (cardDetail) cardDetail.innerHTML = html;
  }

  function closeCardModal() {
    if (!cardModal) return;
    if (state.wb.open) closeWriteback();
    cardModal.hidden = true;
    document.body.classList.remove('modal-open');
    state.cards.openId = null;
    state.cards.detail = null;
    state.cards.deleting = false;
  }

  function requestDeleteCard() {
    var id = state.cards.openId;
    if (!id || !cardDeleteBtn || state.cards.deleting) return;
    if (cardDeleteBtn.dataset.confirm !== '1') {
      cardDeleteBtn.dataset.confirm = '1';
      cardDeleteBtn.textContent = '再点一次确认删除';
      if (cardFootMsg) cardFootMsg.textContent = '删除后不再出现在列表里（软删，可在数据库层恢复）。';
      clearTimeout(state.cards.confirmTimer);
      state.cards.confirmTimer = setTimeout(function () {
        if (!cardDeleteBtn || state.cards.openId !== id) return;
        cardDeleteBtn.dataset.confirm = '';
        cardDeleteBtn.textContent = '删除这张卡';
        if (cardFootMsg) cardFootMsg.textContent = '';
      }, 4000);
      return;
    }
    state.cards.deleting = true;
    cardDeleteBtn.disabled = true;
    cardDeleteBtn.textContent = '删除中…';
    if (cardFootMsg) cardFootMsg.textContent = '';
    reqJson('DELETE', 'api/v1/agent/summaries/' + encodeURIComponent(id)).then(function (data) {
      if (data.__httpStatus === 200 && data.deleted === true) {
        closeCardModal();
        toast('已删除这张汇总卡');
        loadCards();
        return;
      }
      state.cards.deleting = false;
      cardDeleteBtn.disabled = false;
      cardDeleteBtn.dataset.confirm = '';
      cardDeleteBtn.textContent = '删除这张卡';
      if (data.__httpStatus === 404) {
        closeCardModal();
        toast('这张卡已不存在');
        loadCards();
        return;
      }
      if (cardFootMsg) cardFootMsg.textContent = cardsErrorText(data, '删除失败，请稍后重试。');
    });
  }

  /* ---------- P6-WRITEBACK：汇总卡 → 指定任务待办（只追加） ----------
   * 目标材料只用既有只读接口 GET api/v1/tasks?status=DONE（当前用户，服务端过滤）；
   * 写回只调用本卡新增的 POST api/v1/agent/summaries/{id}/writeback；
   * 不打开 task.html、不走 P5-C6 的 /tasks/{id}/agent-todos（其行为一字不改）。 */

  function wbCardItems(card) {
    var items = card && Array.isArray(card.action_items) ? card.action_items : [];
    return items.filter(function (item) {
      return item && typeof item.id === 'string' && item.id.trim() &&
        typeof item.what === 'string' && item.what.trim();
    });
  }

  function wbTaskTitle(task) {
    if (!task) return '材料';
    var name = String(task.display_name || task.ai_title || task.original_name || '').trim();
    return name || ('材料 #' + task.id);
  }

  function openWriteback() {
    var card = state.cards.detail;
    if (!card || !isNum(card.id)) { toast('卡片还没加载完成'); return; }
    if (!cardWritebackBtn || cardWritebackBtn.disabled) {
      toast('这张卡没有可写回的行动项');
      return;
    }
    state.wb.open = true;
    state.wb.card = card;
    state.wb.items = wbCardItems(card);
    state.wb.selected = [];
    state.wb.taskId = null;
    state.wb.tasks = [];
    state.wb.loading = true;
    state.wb.submitting = false;
    state.wb.step = 'pick';
    state.wb.q = '';
    if (wbSearch) wbSearch.value = '';
    if (wbConfirm) wbConfirm.hidden = true;
    showWbError('');
    showWbOk('');
    renderWbItems();
    renderWbTasks('<div class="wb-empty">正在加载已完成材料…</div>');
    updateWbFooter();
    if (wbNext) wbNext.textContent = '下一步：确认写入';
    if (wbModal) wbModal.hidden = false;
    document.body.classList.add('modal-open');
    if (wbNext) wbNext.style.display = '';
    if (wbCancel) wbCancel.textContent = '取消';
    if (wbSearch) wbSearch.focus();
    loadWbTasks();
  }

  function loadWbTasks() {
    return reqJson('GET', 'api/v1/tasks?status=DONE&limit=50').then(function (data) {
      state.wb.loading = false;
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        state.wb.tasks = data.items;
        renderWbTasks();
      } else {
        state.wb.tasks = [];
        renderWbTasks('<div class="wb-empty">' +
          esc(cardsErrorText(data, '已完成材料加载失败，请稍后重试。')) + '</div>');
      }
      updateWbFooter();
    });
  }

  function renderWbTasks(emptyHtml) {
    if (!wbTaskList) return;
    var items = state.wb.tasks || [];
    var q = state.wb.q.trim().toLowerCase();
    var visible = items.filter(function (task) {
      if (!task || !isNum(task.id)) return false;
      if (!q) return true;
      return wbTaskTitle(task).toLowerCase().indexOf(q) >= 0;
    });
    if (!items.length && state.wb.loading) return; // 已渲染「正在加载…」占位
    if (!visible.length) {
      wbTaskList.innerHTML = emptyHtml || ('<div class="wb-empty">' +
        (q ? '没有标题匹配的已完成材料。' : '还没有已完成材料，先去工作台处理完一条。') + '</div>');
      return;
    }
    var html = '';
    visible.forEach(function (task) {
      var on = Number(state.wb.taskId) === Number(task.id);
      var meta = formatTime(task.updated_at);
      html += '<button type="button" class="wb-task' + (on ? ' on' : '') + '"' +
        ' data-wb-task="' + esc(String(task.id)) + '" role="option" aria-selected="' + on + '">' +
        '<span class="wb-radio" aria-hidden="true"></span>' +
        '<span class="wb-task-title">' + esc(wbTaskTitle(task)) + '</span>' +
        '<span class="wb-task-meta">#' + esc(String(task.id)) +
        (meta ? ' · ' + esc(meta) : '') + '</span></button>';
    });
    wbTaskList.innerHTML = html;
  }

  function renderWbItems() {
    if (!wbItemList) return;
    var items = state.wb.items || [];
    if (!items.length) {
      wbItemList.innerHTML = '<div class="wb-empty">这张卡没有可写回的行动项。</div>';
      return;
    }
    var html = '';
    items.forEach(function (item) {
      var id = item.id.trim();
      var on = state.wb.selected.indexOf(id) >= 0;
      var who = typeof item.who === 'string' && item.who.trim() ? item.who.trim() : '待确认';
      var when = typeof item.when === 'string' && item.when.trim() ? ' · ' + item.when.trim() : '';
      html += '<button type="button" class="wb-item' + (on ? ' on' : '') + '"' +
        ' data-wb-item="' + esc(id) + '" role="checkbox" aria-checked="' + on + '">' +
        '<span class="wb-check" aria-hidden="true">' + (on ? '✓' : '') + '</span>' +
        '<span class="wb-item-body"><span class="wb-item-what">' + esc(item.what.trim()) + '</span>' +
        '<span class="wb-item-who">' + esc(who) + esc(when) + '</span></span></button>';
    });
    wbItemList.innerHTML = html;
  }

  function selectWbTask(id) {
    if (state.wb.submitting || state.wb.step !== 'pick') return;
    var value = Number(id);
    /* 最多 1 个：同一条再点一次取消，点别的替换 */
    state.wb.taskId = Number(state.wb.taskId) === value ? null : value;
    showWbError('');
    renderWbTasks();
    updateWbFooter();
  }

  function toggleWbItem(id) {
    if (state.wb.submitting || state.wb.step !== 'pick') return;
    var index = state.wb.selected.indexOf(id);
    if (index >= 0) state.wb.selected.splice(index, 1);
    else state.wb.selected.push(id);
    showWbError('');
    renderWbItems();
    updateWbFooter();
  }

  function wbSelectedTask() {
    for (var i = 0; i < state.wb.tasks.length; i++) {
      if (Number(state.wb.tasks[i].id) === Number(state.wb.taskId)) return state.wb.tasks[i];
    }
    return null;
  }

  function updateWbFooter() {
    var task = wbSelectedTask();
    var n = state.wb.selected.length;
    if (wbCount) {
      wbCount.textContent = task
        ? ('已选《' + wbTaskTitle(task) + '》 · ' + n + ' 条行动项')
        : '未选目标材料';
    }
    if (wbSub) wbSub.textContent = task ? ('追加到《' + wbTaskTitle(task) + '》') : '只追加，不覆盖原待办';
    var ready = !!task && n > 0 && !state.wb.submitting && state.wb.step === 'pick';
    if (wbNext) wbNext.disabled = !ready;
  }

  function showWbError(text) {
    state.wb.error = text || '';
    if (!wbError) return;
    wbError.textContent = state.wb.error;
    wbError.hidden = !state.wb.error;
  }

  function showWbOk(text) {
    state.wb.ok = text || '';
    if (!wbOk) return;
    wbOk.textContent = state.wb.ok;
    wbOk.hidden = !state.wb.ok;
  }

  function startWbConfirm() {
    var task = wbSelectedTask();
    if (!task || !state.wb.selected.length || state.wb.submitting) return;
    state.wb.step = 'confirm';
    showWbError('');
    if (wbConfirmText) {
      wbConfirmText.innerHTML = '将把 <b>' + state.wb.selected.length + '</b> 条行动项追加到《<b>' +
        esc(wbTaskTitle(task)) + '</b>》的待办末尾，<b>不覆盖原待办</b>；写入后仍需在材料详情页确认。';
    }
    if (wbConfirm) {
      wbConfirm.hidden = false;
      if (wbConfirm.scrollIntoView) wbConfirm.scrollIntoView({ block: 'nearest' });
    }
    /* 确认阶段把底部「下一步」收起，避免和确认块里的「确认追加」重复 */
    if (wbNext) { wbNext.style.display = 'none'; wbNext.disabled = true; }
    if (wbCancel) wbCancel.textContent = '关闭';
    updateWbFooter();
  }

  function backWbConfirm() {
    if (state.wb.submitting) return;
    state.wb.step = 'pick';
    if (wbConfirm) wbConfirm.hidden = true;
    if (wbNext) wbNext.style.display = '';
    if (wbCancel) wbCancel.textContent = '取消';
    updateWbFooter();
  }

  function submitWb() {
    if (state.wb.submitting) return;
    var card = state.wb.card;
    var task = wbSelectedTask();
    if (!card || !isNum(card.id) || !task || !state.wb.selected.length) return;
    state.wb.submitting = true;
    showWbError('');
    showWbOk('');
    if (wbConfirmBtn) { wbConfirmBtn.disabled = true; wbConfirmBtn.textContent = '写入中…'; }
    var payload = { task_id: Number(task.id), action_ids: state.wb.selected.slice() };
    /* 列表里的 updated_at 原样回传：目标材料在选择后被改过 → 服务端 409，一个字节都不写。 */
    if (typeof task.updated_at === 'string' && task.updated_at.trim()) {
      payload.expected_updated_at = task.updated_at.trim();
    }
    reqJson('POST', 'api/v1/agent/summaries/' + encodeURIComponent(card.id) + '/writeback', payload)
      .then(function (data) {
        state.wb.submitting = false;
        if (wbConfirmBtn) { wbConfirmBtn.disabled = false; wbConfirmBtn.textContent = '确认追加'; }
        if (data.__httpStatus === 200 && isNum(data.added)) {
          var skipped = isNum(data.skipped) ? data.skipped : 0;
          showWbOk('已追加 ' + data.added + ' 条，跳过 ' + skipped +
            ' 条（重复或已存在）。到材料详情页确认后才会生效为正式待办。');
          toast('已追加 ' + data.added + ' 条待办，跳过 ' + skipped + ' 条');
          state.wb.step = 'done';
          if (wbConfirm) wbConfirm.hidden = true;
          if (wbNext) { wbNext.disabled = true; wbNext.textContent = '已写入'; }
          return;
        }
        if (data.__httpStatus === 409 && data.code === 'VERSION_CONFLICT') {
          showWbError('目标材料已被修改（版本冲突），未写入。请关闭后重新打开写回，或刷新材料列表再试。');
        } else if (data.__httpStatus === 409 && data.code === 'TASK_NOT_DONE') {
          showWbError('目标材料已不在「已完成」状态，未写入。请刷新材料列表后重试。');
        } else if (data.__httpStatus === 404) {
          showWbError(cardsErrorText(data, '汇总卡或目标材料不存在，未写入。'));
        } else {
          showWbError(cardsErrorText(data, '写回失败，未写入任何待办。'));
        }
        updateWbFooter();
      });
  }

  function closeWriteback() {
    if (!state.wb.open) return;
    state.wb.open = false;
    state.wb.card = null;
    state.wb.items = [];
    state.wb.selected = [];
    state.wb.tasks = [];
    state.wb.taskId = null;
    state.wb.submitting = false;
    state.wb.step = 'pick';
    state.wb.q = '';
    if (wbModal) wbModal.hidden = true;
    if (wbConfirm) wbConfirm.hidden = true;
    showWbError('');
    showWbOk('');
    if (wbNext) {
      wbNext.disabled = true;
      wbNext.textContent = '下一步：确认写入';
      wbNext.style.display = '';
    }
    if (wbCancel) wbCancel.textContent = '取消';
    /* 卡片详情弹窗还开着时继续保持 modal-open，避免底层页面滚动 */
    if (!cardModal || cardModal.hidden) document.body.classList.remove('modal-open');
    if (cardWritebackBtn && !cardWritebackBtn.disabled) cardWritebackBtn.focus();
  }

  /* ---------- P2b：汇总卡事件（独立绑定，不改历史回答的勾选/合并） ---------- */
  if (cardsRefresh) cardsRefresh.addEventListener('click', loadCards);
  if (cardsList) {
    cardsList.addEventListener('click', function (e) {
      var item = e.target.closest('.card-item');
      if (!item) return;
      var id = item.getAttribute('data-card-id');
      if (id) openCardModal(id);
    });
  }
  if (cardModalClose) cardModalClose.addEventListener('click', closeCardModal);
  if (cardDoneBtn) cardDoneBtn.addEventListener('click', closeCardModal);
  if (cardModalBackdrop) cardModalBackdrop.addEventListener('click', closeCardModal);
  if (cardDeleteBtn) cardDeleteBtn.addEventListener('click', requestDeleteCard);
  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape' && cardModal && !cardModal.hidden) {
      e.stopPropagation();
      closeCardModal();
    }
  });

  /* ---------- P6-WRITEBACK：写回待办事件（独立绑定；不改卡片/历史/合并） ---------- */
  if (cardWritebackBtn) cardWritebackBtn.addEventListener('click', openWriteback);
  if (wbClose) wbClose.addEventListener('click', closeWriteback);
  if (wbCancel) wbCancel.addEventListener('click', closeWriteback);
  if (wbBackdrop) wbBackdrop.addEventListener('click', closeWriteback);
  if (wbBack) wbBack.addEventListener('click', backWbConfirm);
  if (wbNext) wbNext.addEventListener('click', startWbConfirm);
  if (wbConfirmBtn) wbConfirmBtn.addEventListener('click', submitWb);
  if (wbTaskList) {
    wbTaskList.addEventListener('click', function (e) {
      var row = e.target.closest('[data-wb-task]');
      if (row) selectWbTask(row.getAttribute('data-wb-task'));
    });
  }
  if (wbItemList) {
    wbItemList.addEventListener('click', function (e) {
      var row = e.target.closest('[data-wb-item]');
      if (row) toggleWbItem(row.getAttribute('data-wb-item'));
    });
  }
  if (wbSearch) {
    wbSearch.addEventListener('input', function () {
      state.wb.q = wbSearch.value || '';
      renderWbTasks();
    });
  }
  /* 捕获阶段先关最上层写回弹窗：Escape 不会连带关掉底下的卡片详情 */
  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape' && wbModal && !wbModal.hidden) {
      e.stopPropagation();
      closeWriteback();
    }
  }, true);

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.backWbConfirm = backWbConfirm;
  AP.bindCardsReload = bindCardsReload;
  AP.bindSaveCardAction = bindSaveCardAction;
  AP.cardDeleteBtn = cardDeleteBtn;
  AP.cardDetail = cardDetail;
  AP.cardDoneBtn = cardDoneBtn;
  AP.cardFootMsg = cardFootMsg;
  AP.cardModal = cardModal;
  AP.cardModalBackdrop = cardModalBackdrop;
  AP.cardModalClose = cardModalClose;
  AP.cardModalSub = cardModalSub;
  AP.cardWritebackBtn = cardWritebackBtn;
  AP.cardsCount = cardsCount;
  AP.cardsErrorText = cardsErrorText;
  AP.cardsList = cardsList;
  AP.cardsRefresh = cardsRefresh;
  AP.closeCardModal = closeCardModal;
  AP.closeWriteback = closeWriteback;
  AP.loadCards = loadCards;
  AP.loadWbTasks = loadWbTasks;
  AP.openCardModal = openCardModal;
  AP.openWriteback = openWriteback;
  AP.renderCardDetail = renderCardDetail;
  AP.renderCards = renderCards;
  AP.renderWbItems = renderWbItems;
  AP.renderWbTasks = renderWbTasks;
  AP.requestDeleteCard = requestDeleteCard;
  AP.selectWbTask = selectWbTask;
  AP.showWbError = showWbError;
  AP.showWbOk = showWbOk;
  AP.startWbConfirm = startWbConfirm;
  AP.submitWb = submitWb;
  AP.summarySaveBarHtml = summarySaveBarHtml;
  AP.toggleWbItem = toggleWbItem;
  AP.updateWbFooter = updateWbFooter;
  AP.wbBack = wbBack;
  AP.wbBackdrop = wbBackdrop;
  AP.wbCancel = wbCancel;
  AP.wbCardItems = wbCardItems;
  AP.wbClose = wbClose;
  AP.wbConfirm = wbConfirm;
  AP.wbConfirmBtn = wbConfirmBtn;
  AP.wbConfirmText = wbConfirmText;
  AP.wbCount = wbCount;
  AP.wbError = wbError;
  AP.wbItemList = wbItemList;
  AP.wbModal = wbModal;
  AP.wbNext = wbNext;
  AP.wbOk = wbOk;
  AP.wbSearch = wbSearch;
  AP.wbSelectedTask = wbSelectedTask;
  AP.wbSub = wbSub;
  AP.wbTaskList = wbTaskList;
  AP.wbTaskTitle = wbTaskTitle;
})(window.AgentPage = window.AgentPage || {});
