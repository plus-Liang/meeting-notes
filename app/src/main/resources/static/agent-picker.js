/* 选择笔记弹窗：多选材料 + 自由提问 + 已选 chips（P6 技术债拆分，2026-12-16）
 * 笔记集管理与加材料子视图已拆到 agent-collections.js；逻辑未改。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function confirmPickerCollection() { return AP.confirmPickerCollection.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function exitAddItems() { return AP.exitAddItems.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function setPickerMode() { return AP.setPickerMode.apply(this, arguments); }
  function startMulti() { return AP.startMulti.apply(this, arguments); }
  function submitAddItems() { return AP.submitAddItems.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  var state = AP.state;
  /* P0 多选：元素与常量 */
  var pickBtn = $('pickBtn');
  var pickCountEl = $('pickCount');
  var pickedWrap = $('pickedWrap');
  var pickedChipsEl = $('pickedChips');
  var pickedNoteEl = $('pickedNote');
  var inputEl = $('input');
  var sendEl = $('send');
  var composerNoteEl = $('composerNote');
  var pickerModal = $('pickerModal');
  var pickerBackdrop = $('pickerBackdrop');
  var pickerClose = $('pickerClose');
  var pickerCancel = $('pickerCancel');
  var pickerConfirm = $('pickerConfirm');
  var pickerList = $('pickerList');
  var pickerCount = $('pickerCount');
  var pickerError = $('pickerError');
  var pickerSearch = $('pickerSearch');
  var pickerTypes = $('pickerTypes');
  var pickerModes = $('pickerModes');
  var MAX_PICK = 5;
  var TYPE_LABEL = { audio: '录音', image: '图片', document: '文档', link: '链接', text: '文字', all: '全部' };

  /* ---------- P0 多选：选择笔记弹窗 + 自由提问 ---------- */
  function formatTime(value) {
    if (typeof value !== 'string' || !value) return '';
    var date = new Date(value);
    if (isNaN(date.getTime())) return '';
    function pad(n) { return n < 10 ? '0' + n : '' + n; }
    return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate()) +
      ' ' + pad(date.getHours()) + ':' + pad(date.getMinutes());
  }

  function selectedIndex(list, id) {
    for (var i = 0; i < list.length; i++) {
      if (Number(list[i].id) === Number(id)) return i;
    }
    return -1;
  }

  function findCollection(id) {
    var list = state.picker.collections || [];
    for (var i = 0; i < list.length; i++) {
      if (Number(list[i].id) === Number(id)) return list[i];
    }
    return null;
  }

  function updatePickerCount() {
    /* P3a：加材料子视图复用同一个 footer（取消 = 返回，确定 = 添加） */
    if (state.picker.add.active) {
      var addCount = state.picker.add.selected.length;
      pickerCount.innerHTML = '已选 <b>' + addCount + '</b> 条材料';
      pickerConfirm.disabled = addCount === 0;
      pickerConfirm.textContent = addCount ? '添加（' + addCount + '）' : '添加';
      pickerCancel.textContent = '返回';
      return;
    }
    if (state.picker.mode === 'collections') {
      var selected = findCollection(state.picker.collectionSelected);
      pickerCount.innerHTML = selected
        ? '已选 <b>1</b> 个笔记集 · ' + (isNum(selected.item_count) ? selected.item_count : 0) + ' 条材料'
        : '未选笔记集';
      pickerConfirm.disabled = !selected;
      pickerConfirm.textContent = '提问';
      pickerCancel.textContent = '取消';
      return;
    }
    var n = state.picker.selected.length;
    pickerCount.innerHTML = '已选 <b>' + n + '</b> / ' + MAX_PICK;
    pickerConfirm.disabled = n === 0;
    pickerConfirm.textContent = n ? '确定（' + n + '）' : '确定';
    pickerCancel.textContent = '取消';
  }

  function showPickerError(text) {
    pickerError.textContent = text;
    pickerError.hidden = !text;
  }

  function renderPickerRows(emptyHtml) {
    var items = state.picker.items || [];
    if (!items.length) {
      pickerList.innerHTML = emptyHtml || ('<div class="picker-empty">没有符合条件的已完成材料。<br>' +
        '先去工作台处理完一条材料，或换个关键词/类型。</div>');
      updatePickerCount();
      return;
    }
    var html = '';
    items.forEach(function (item) {
      var id = Number(item.id);
      if (!isFinite(id) || id <= 0) return;
      var on = selectedIndex(state.picker.selected, id) >= 0;
      var title = typeof item.title === 'string' && item.title.trim() ? item.title.trim() : ('材料 #' + id);
      var summary = typeof item.summary === 'string' ? item.summary.trim() : '';
      var type = TYPE_LABEL[item.type] || '材料';
      var time = formatTime(item.created_at);
      html += '<div class="pick-row' + (on ? ' on' : '') + '" role="option" aria-selected="' + on +
        '" tabindex="0" data-id="' + esc(id) + '">' +
        '<span class="pick-check" aria-hidden="true">' + (on ? '✓' : '') + '</span>' +
        '<span class="pick-body"><span class="pick-title">' + esc(title) + '</span>' +
        (summary ? '<span class="pick-summary">' + esc(summary) + '</span>' : '') +
        '<span class="pick-meta"><span class="pick-type">' + esc(type) + '</span>' +
        '<span>材料 #' + esc(id) + '</span>' + (time ? '<span>' + esc(time) + '</span>' : '') +
        '</span></span></div>';
    });
    pickerList.innerHTML = html;
    updatePickerCount();
  }

  function loadPickerItems() {
    if (state.picker.loading) return;
    state.picker.loading = true;
    pickerList.innerHTML = '<div class="picker-empty">正在加载材料…</div>';
    var q = state.picker.q.trim();
    var url = 'api/v1/agent/materials?limit=50&type=' + encodeURIComponent(state.picker.type) +
      (q ? '&q=' + encodeURIComponent(q) : '');
    reqJson('GET', url).then(function (data) {
      state.picker.loading = false;
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        state.picker.items = data.items;
        state.picker.loaded = true;
        renderPickerRows();
      } else if (data.__httpStatus === 401) {
        renderPickerRows('<div class="picker-empty">登录已失效，请刷新页面重新登录。</div>');
      } else {
        state.picker.items = [];
        renderPickerRows('<div class="picker-empty">材料加载失败，请稍后重试。</div>');
      }
    });
  }

  function togglePickerItem(id) {
    var items = state.picker.items || [];
    var item = null;
    for (var i = 0; i < items.length; i++) {
      if (Number(items[i].id) === Number(id)) { item = items[i]; break; }
    }
    if (!item) return;
    var index = selectedIndex(state.picker.selected, id);
    if (index >= 0) {
      state.picker.selected.splice(index, 1);
      showPickerError('');
    } else {
      if (state.picker.selected.length >= MAX_PICK) {
        showPickerError('最多选择 ' + MAX_PICK + ' 条笔记，请先取消一条');
        return;
      }
      state.picker.selected.push({
        id: Number(item.id),
        title: typeof item.title === 'string' && item.title.trim() ? item.title.trim() : ('材料 #' + item.id),
        type: item.type || 'document'
      });
      showPickerError('');
    }
    renderPickerRows();
  }

  function openPicker() {
    state.picker.open = true;
    state.picker.selected = state.picked.map(function (p) { return { id: p.id, title: p.title, type: p.type }; });
    state.picker.collectionSelected = state.pickedCollection
      ? Number(state.pickedCollection.id) : null;
    state.picker.collForm = { mode: '', id: null, name: '', desc: '' };
    state.picker.deleteConfirmId = null;
    state.picker.add = { active: false, collection: null, items: null, selected: [], loading: false, q: '' };
    pickerModes.style.display = '';
    showPickerError('');
    pickerModal.hidden = false;
    document.body.classList.add('modal-open');
    setPickerMode(state.pickedCollection ? 'collections' : 'materials');
    pickerSearch.focus();
    updatePickerCount();
  }

  function closePicker() {
    state.picker.open = false;
    state.picker.add = { active: false, collection: null, items: null, selected: [], loading: false, q: '' };
    state.picker.collForm = { mode: '', id: null, name: '', desc: '' };
    state.picker.deleteConfirmId = null;
    clearTimeout(state.picker.deleteTimer);
    pickerModes.style.display = '';
    pickerModal.hidden = true;
    document.body.classList.remove('modal-open');
    if (pickBtn) pickBtn.focus();
  }

  function confirmPicker() {
    if (!state.picker.selected.length) return;
    state.picked = state.picker.selected.map(function (p) { return { id: p.id, title: p.title, type: p.type }; });
    state.pickedCollection = null;
    closePicker();
    updateComposer();
    toast('已选 ' + state.picked.length + ' 条笔记');
  }

  function renderPickedChips() {
    pickedChipsEl.innerHTML = '';
    /* P3a：笔记集与材料互斥；集合只显示一个 chip，提问按集合内最近 5 条回答 */
    if (state.pickedCollection) {
      var pc = state.pickedCollection;
      var cchip = document.createElement('span');
      cchip.className = 'picked-chip';
      var cname = document.createElement('span');
      cname.className = 'picked-name';
      cname.textContent = '笔记集：' + pc.name + ' · ' + pc.item_count + ' 条';
      cname.title = pc.name;
      var cremove = document.createElement('button');
      cremove.type = 'button';
      cremove.setAttribute('aria-label', '取消笔记集 ' + pc.name);
      cremove.textContent = '×';
      cremove.addEventListener('click', function () {
        state.pickedCollection = null;
        updateComposer();
        toast('已取消笔记集');
      });
      cchip.appendChild(cname);
      cchip.appendChild(cremove);
      pickedChipsEl.appendChild(cchip);
    }
    state.picked.forEach(function (p) {
      var chip = document.createElement('span');
      chip.className = 'picked-chip';
      var name = document.createElement('span');
      name.className = 'picked-name';
      name.textContent = p.title + ' · #' + p.id;
      name.title = p.title;
      var remove = document.createElement('button');
      remove.type = 'button';
      remove.setAttribute('aria-label', '移除 ' + p.title);
      remove.textContent = '×';
      remove.addEventListener('click', function () {
        state.picked = state.picked.filter(function (q) { return Number(q.id) !== Number(p.id); });
        updateComposer();
        if (!state.picked.length) toast('已清空所选笔记');
      });
      chip.appendChild(name);
      chip.appendChild(remove);
      pickedChipsEl.appendChild(chip);
    });
    pickedWrap.hidden = !state.pickedCollection && state.picked.length === 0;
    pickedNoteEl.textContent = state.pickedCollection
      ? '按集合里最近 5 条已完成材料回答 · 只读'
      : (state.picked.length ? '最多 ' + MAX_PICK + ' 条 · 问题会基于这些笔记回答' : '');
    pickCountEl.textContent = state.pickedCollection ? '笔记集' : state.picked.length + '/' + MAX_PICK;
  }

  function updateComposer() {
  var hasCollection = !!state.pickedCollection;
  var hasPick = state.picked.length > 0;
  var ready = hasPick || hasCollection;
  // D-381：不选材料也能直接提问（B 自动检索候选材料）；只是选中材料时更精确
  inputEl.disabled = state.busy;
    if (hasCollection) {
      inputEl.placeholder = '基于笔记集「' + state.pickedCollection.name + '」提问，例如：这些材料的共同点和差异？';
    composerNoteEl.textContent = 'Ctrl/⌘ + Enter 发送 · 集合内最近 5 条已完成材料 · 只读';
    } else if (hasPick) {
      inputEl.placeholder = '基于已选 ' + state.picked.length + ' 条笔记提问，例如：这些材料的共同点和差异？';
    composerNoteEl.textContent = 'Ctrl/⌘ + Enter 发送 · 只读';
  } else if (state.materialId) {
    inputEl.placeholder = '基于所选材料提问，例如：这条材料的核心结论是什么？';
    composerNoteEl.textContent = 'Ctrl/⌘ + Enter 发送 · 只读';
  } else {
    inputEl.placeholder = '直接提问（自动检索你的材料），例如：上次复盘会的结论是什么？';
    composerNoteEl.textContent = '不选材料 = 自动检索最近材料；选 1–5 条更精确（只读）。';
  }
  var canSend = !state.busy && inputEl.value.trim().length > 0;
  sendEl.disabled = !canSend;
  sendEl.setAttribute('aria-label', canSend ? '发送问题' : '发送（先输入问题）');
    renderPickedChips();
  }

  pickerTypes.addEventListener('click', function (e) {
    var tab = e.target.closest('.type-tab');
    if (!tab) return;
    Array.prototype.forEach.call(pickerTypes.querySelectorAll('.type-tab'), function (el) {
      el.classList.toggle('on', el === tab);
    });
    state.picker.type = tab.getAttribute('data-type') || 'all';
    loadPickerItems();
  });

  pickBtn.addEventListener('click', function () {
    if (state.busy) { toast('本次分析还在进行，完成后可再选'); return; }
    openPicker();
  });

  pickerClose.addEventListener('click', closePicker);

  pickerCancel.addEventListener('click', function () {
    if (state.picker.add.active) { exitAddItems(); return; }
    closePicker();
  });

  pickerBackdrop.addEventListener('click', closePicker);

  pickerConfirm.addEventListener('click', function () {
    if (state.picker.add.active) { submitAddItems(); return; }
    if (state.picker.mode === 'collections') { confirmPickerCollection(); return; }
    confirmPicker();
  });

  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape' && state.picker.open) closePicker();
  });

  inputEl.addEventListener('input', updateComposer);

  inputEl.addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
      e.preventDefault();
      startMulti();
    }
  });

  sendEl.addEventListener('click', function () {
    if (!state.busy) startMulti();
  });

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.formatTime = formatTime;
  AP.selectedIndex = selectedIndex;
  AP.findCollection = findCollection;
  AP.updatePickerCount = updatePickerCount;
  AP.showPickerError = showPickerError;
  AP.renderPickerRows = renderPickerRows;
  AP.loadPickerItems = loadPickerItems;
  AP.togglePickerItem = togglePickerItem;
  AP.openPicker = openPicker;
  AP.closePicker = closePicker;
  AP.confirmPicker = confirmPicker;
  AP.renderPickedChips = renderPickedChips;
  AP.updateComposer = updateComposer;
  AP.pickBtn = pickBtn;
  AP.pickCountEl = pickCountEl;
  AP.pickedWrap = pickedWrap;
  AP.pickedChipsEl = pickedChipsEl;
  AP.pickedNoteEl = pickedNoteEl;
  AP.inputEl = inputEl;
  AP.sendEl = sendEl;
  AP.composerNoteEl = composerNoteEl;
  AP.pickerModal = pickerModal;
  AP.pickerBackdrop = pickerBackdrop;
  AP.pickerClose = pickerClose;
  AP.pickerCancel = pickerCancel;
  AP.pickerConfirm = pickerConfirm;
  AP.pickerList = pickerList;
  AP.pickerCount = pickerCount;
  AP.pickerError = pickerError;
  AP.pickerSearch = pickerSearch;
  AP.pickerTypes = pickerTypes;
  AP.pickerModes = pickerModes;
  AP.MAX_PICK = MAX_PICK;
  AP.TYPE_LABEL = TYPE_LABEL;
})(window.AgentPage = window.AgentPage || {});
