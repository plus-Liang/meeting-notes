/* 写回待办：汇总卡候选 → 指定任务的 todos（只追加；P6 技术债拆分，2026-12-16）
 * 从 agent-cards.js 原样搬出，逻辑未改。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function cardsErrorText() { return AP.cardsErrorText.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function formatTime() { return AP.formatTime.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  var state = AP.state;
  var cardModal = $('cardModal');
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

  AP.wbCardItems = wbCardItems;
  AP.wbTaskTitle = wbTaskTitle;
  AP.openWriteback = openWriteback;
  AP.loadWbTasks = loadWbTasks;
  AP.renderWbTasks = renderWbTasks;
  AP.renderWbItems = renderWbItems;
  AP.selectWbTask = selectWbTask;
  AP.toggleWbItem = toggleWbItem;
  AP.wbSelectedTask = wbSelectedTask;
  AP.updateWbFooter = updateWbFooter;
  AP.showWbError = showWbError;
  AP.showWbOk = showWbOk;
  AP.startWbConfirm = startWbConfirm;
  AP.backWbConfirm = backWbConfirm;
  AP.submitWb = submitWb;
  AP.closeWriteback = closeWriteback;
  AP.cardModal = cardModal;
  AP.cardWritebackBtn = cardWritebackBtn;
  AP.wbModal = wbModal;
  AP.wbBackdrop = wbBackdrop;
  AP.wbClose = wbClose;
  AP.wbCancel = wbCancel;
  AP.wbSearch = wbSearch;
  AP.wbTaskList = wbTaskList;
  AP.wbItemList = wbItemList;
  AP.wbError = wbError;
  AP.wbOk = wbOk;
  AP.wbConfirm = wbConfirm;
  AP.wbConfirmText = wbConfirmText;
  AP.wbConfirmBtn = wbConfirmBtn;
  AP.wbBack = wbBack;
  AP.wbNext = wbNext;
  AP.wbCount = wbCount;
  AP.wbSub = wbSub;
})(window.AgentPage = window.AgentPage || {});
