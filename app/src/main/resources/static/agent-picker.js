/* 选择层：笔记选择/搜索/筛选/笔记集/已选 chips/composer
 * 由 agent-preview.html 原内联脚本按职责纯机械搬迁（P6 技术债拆分），
 * 未改任何 API/文案/DOM/样式/事件逻辑；跨文件调用统一经 window.AgentPage 挂载。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function cardsErrorText() { return AP.cardsErrorText.apply(this, arguments); }
  function confirmPickerCollection() { return AP.confirmPickerCollection.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function startMulti() { return AP.startMulti.apply(this, arguments); }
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
  var pickerNewColl = $('pickerNewColl');
  var pickerSub = $('pickerSub');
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

  /* ---------- P3a：笔记集（列表 / 选中提问 / 最小管理入口） ---------- */

  function setPickerMode(mode) {
    state.picker.mode = mode === 'collections' ? 'collections' : 'materials';
    var collections = state.picker.mode === 'collections';
    Array.prototype.forEach.call(pickerModes.querySelectorAll('.picker-mode'), function (btn) {
      var on = btn.getAttribute('data-mode') === state.picker.mode;
      btn.classList.toggle('on', on);
      btn.setAttribute('aria-selected', on ? 'true' : 'false');
    });
    pickerTypes.style.display = collections ? 'none' : '';
    pickerNewColl.style.display = collections ? '' : 'none';
    pickerSub.textContent = collections ? '把常看的材料归成一组 · 直接按集合提问' : '1–5 条已完成材料';
    pickerSearch.placeholder = collections ? '搜索笔记集…' : '搜索标题或摘要…';
    pickerSearch.value = collections ? state.picker.collectionQ : state.picker.q;
    showPickerError('');
    if (collections) {
      if (!state.picker.collectionsLoaded && !state.picker.collectionsLoading) loadCollections();
      else if (state.picker.collectionsLoaded) renderCollectionRows();
    } else if (!state.picker.loaded && !state.picker.loading) {
      loadPickerItems();
    } else {
      renderPickerRows();
    }
    updatePickerCount();
  }

  function collFormHtml() {
    var form = state.picker.collForm;
    var editing = form.mode === 'rename';
    return '<div class="coll-form">' +
      '<input id="collName" type="text" maxlength="40" placeholder="笔记集名称（1–40 字）" value="' + esc(form.name) + '">' +
      '<input id="collDesc" type="text" maxlength="200" placeholder="描述（可选，≤200 字）" value="' + esc(form.desc) + '">' +
      '<div class="coll-form-actions">' +
      '<span class="coll-form-hint">' + (editing ? '改名不影响集合里的材料' : '名称必填') + '</span>' +
      '<button type="button" class="coll-act" data-coll-act="form-cancel">取消</button>' +
      '<button type="button" class="coll-act" data-coll-act="form-save">' + (editing ? '保存' : '创建') + '</button>' +
      '</div></div>';
  }

  function collectionRowHtml(collection) {
    var id = Number(collection.id);
    if (!isFinite(id) || id <= 0) return '';
    var on = Number(state.picker.collectionSelected) === id;
    var count = isNum(collection.item_count) ? collection.item_count : 0;
    var name = typeof collection.name === 'string' && collection.name.trim() ? collection.name.trim() : '未命名笔记集';
    var description = typeof collection.description === 'string' ? collection.description.trim() : '';
    var updated = formatTime(collection.updated_at);
    var deleting = Number(state.picker.deleteConfirmId) === id;
    return '<div class="coll-row' + (on ? ' on' : '') + '" role="option" aria-selected="' + on +
      '" tabindex="0" data-coll-id="' + esc(id) + '">' +
      '<span class="coll-check" aria-hidden="true">' + (on ? '✓' : '') + '</span>' +
      '<span class="coll-body"><span class="coll-name">' + esc(name) + '</span>' +
      '<span class="coll-meta"><span>' + count + ' 条材料</span>' +
      (updated ? '<span>更新 ' + esc(updated) + '</span>' : '') + '</span>' +
      (description ? '<span class="coll-desc">' + esc(description) + '</span>' : '') +
      '</span><span class="coll-actions">' +
      '<button type="button" class="coll-act" data-coll-act="add" data-coll-id="' + esc(id) + '">加材料</button>' +
      '<button type="button" class="coll-act" data-coll-act="rename" data-coll-id="' + esc(id) + '">改名</button>' +
      '<button type="button" class="coll-act danger" data-coll-act="delete" data-coll-id="' + esc(id) + '">' +
      (deleting ? '再点一次' : '删除') + '</button>' +
      '</span></div>';
  }

  function renderCollectionRows(emptyHtml) {
    var list = state.picker.collections || [];
    var html = state.picker.collForm.mode ? collFormHtml() : '';
    if (!list.length) {
      html += emptyHtml || ('<div class="picker-empty">还没有笔记集。<br>' +
        '点上方「＋ 新建笔记集」，把常看的已完成材料归成一组。</div>');
    }
    list.forEach(function (collection) { html += collectionRowHtml(collection); });
    pickerList.innerHTML = html;
    updatePickerCount();
  }

  function loadCollections() {
    if (state.picker.collectionsLoading) return;
    state.picker.collectionsLoading = true;
    pickerList.innerHTML = '<div class="picker-empty">正在加载笔记集…</div>';
    var q = state.picker.collectionQ.trim();
    var url = 'api/v1/collections?limit=20' + (q ? '&q=' + encodeURIComponent(q) : '');
    reqJson('GET', url).then(function (data) {
      state.picker.collectionsLoading = false;
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        state.picker.collections = data.items;
        state.picker.collectionsLoaded = true;
        /* 已选中的集合若被改名/加过材料，chip 上的名称与条数跟着刷新 */
        if (state.pickedCollection) {
          var fresh = findCollection(state.pickedCollection.id);
          if (fresh) {
            state.pickedCollection.name = typeof fresh.name === 'string' ? fresh.name : state.pickedCollection.name;
            state.pickedCollection.item_count = isNum(fresh.item_count) ? fresh.item_count : 0;
            updateComposer();
          }
        }
        renderCollectionRows();
      } else if (data.__httpStatus === 401) {
        renderCollectionRows('<div class="picker-empty">登录已失效，请刷新页面重新登录。</div>');
      } else {
        state.picker.collections = [];
        renderCollectionRows('<div class="picker-empty">笔记集加载失败，请稍后重试。</div>');
      }
    });
  }

  function selectCollection(id) {
    if (!findCollection(id)) return;
    state.picker.collectionSelected = Number(id);
    state.picker.deleteConfirmId = null;
    state.picker.collForm = { mode: '', id: null, name: '', desc: '' };
    showPickerError('');
    renderCollectionRows();
  }

  function openCollCreate() {
    state.picker.collForm = { mode: 'create', id: null, name: '', desc: '' };
    state.picker.deleteConfirmId = null;
    renderCollectionRows();
    var nameInput = $('collName');
    if (nameInput) nameInput.focus();
  }

  function openCollRename(id) {
    var collection = findCollection(id);
    if (!collection) return;
    state.picker.collForm = {
      mode: 'rename', id: Number(id),
      name: typeof collection.name === 'string' ? collection.name : '',
      desc: typeof collection.description === 'string' ? collection.description : ''
    };
    state.picker.deleteConfirmId = null;
    renderCollectionRows();
    var nameInput = $('collName');
    if (nameInput) { nameInput.focus(); nameInput.select(); }
  }

  function closeCollForm() {
    state.picker.collForm = { mode: '', id: null, name: '', desc: '' };
  }

  function saveCollectionForm() {
    var form = state.picker.collForm;
    if (!form.mode) return;
    var nameInput = $('collName');
    var descInput = $('collDesc');
    var name = (nameInput ? nameInput.value : form.name || '').trim();
    var description = (descInput ? descInput.value : form.desc || '').trim();
    if (!name) { showPickerError('名称不能为空'); if (nameInput) nameInput.focus(); return; }
    if (name.length > 40) { showPickerError('名称最多 40 字'); return; }
    if (description.length > 200) { showPickerError('描述最多 200 字'); return; }
    var editing = form.mode === 'rename' && form.id;
    var payload = editing ? { name: name, description: description } : { name: name };
    if (!editing && description) payload.description = description;
    var call = editing
      ? reqJson('PATCH', 'api/v1/collections/' + encodeURIComponent(form.id), payload)
      : reqJson('POST', 'api/v1/collections', payload);
    call.then(function (data) {
      if ((editing && data.__httpStatus === 200) || (!editing && data.__httpStatus === 201)) {
        toast(editing ? '已保存笔记集' : '已新建笔记集');
        closeCollForm();
        state.picker.collectionsLoaded = false;
        loadCollections();
      } else if (data.__httpStatus === 404) {
        closeCollForm();
        toast('笔记集不存在或已删除');
        state.picker.collectionsLoaded = false;
        loadCollections();
      } else if (data.__httpStatus === 401) {
        showPickerError('登录已失效，请刷新页面重新登录。');
      } else {
        showPickerError(cardsErrorText(data, editing ? '保存失败，请稍后重试。' : '新建失败，请稍后重试。'));
      }
    });
  }

  function deleteCollection(id) {
    var collection = findCollection(id);
    if (!collection) return;
    if (Number(state.picker.deleteConfirmId) !== Number(id)) {
      state.picker.deleteConfirmId = Number(id);
      clearTimeout(state.picker.deleteTimer);
      state.picker.deleteTimer = setTimeout(function () {
        state.picker.deleteConfirmId = null;
        if (state.picker.mode === 'collections' && !state.picker.add.active && state.picker.open) {
          renderCollectionRows();
        }
      }, 4000);
      renderCollectionRows();
      return;
    }
    state.picker.deleteConfirmId = null;
    clearTimeout(state.picker.deleteTimer);
    reqJson('DELETE', 'api/v1/collections/' + encodeURIComponent(id)).then(function (data) {
      if (data.__httpStatus === 200 && data.deleted === true) {
        toast('已删除笔记集');
        if (Number(state.picker.collectionSelected) === Number(id)) state.picker.collectionSelected = null;
        if (state.pickedCollection && Number(state.pickedCollection.id) === Number(id)) {
          state.pickedCollection = null;
          updateComposer();
        }
        state.picker.collectionsLoaded = false;
        loadCollections();
      } else if (data.__httpStatus === 404) {
        toast('笔记集不存在或已删除');
        state.picker.collectionsLoaded = false;
        loadCollections();
      } else if (data.__httpStatus === 401) {
        showPickerError('登录已失效，请刷新页面重新登录。');
      } else {
        showPickerError(cardsErrorText(data, '删除失败，请稍后重试。'));
        renderCollectionRows();
      }
    });
  }

  function handleCollectionAction(action, id) {
    if (action === 'form-save') { saveCollectionForm(); return; }
    if (action === 'form-cancel') { closeCollForm(); renderCollectionRows(); return; }
    if (action === 'add') { startAddItems(id); return; }
    if (action === 'rename') { openCollRename(id); return; }
    if (action === 'delete') { deleteCollection(id); }
  }

  /* ---------- P3a：加材料子视图（从 DONE 列表多选，复用「选择笔记」同一个弹窗） ---------- */

  function startAddItems(id) {
    var collection = findCollection(id);
    if (!collection) return;
    state.picker.add = {
      active: true, collection: collection, items: null,
      selected: [], loading: false, q: ''
    };
    state.picker.collForm = { mode: '', id: null, name: '', desc: '' };
    state.picker.deleteConfirmId = null;
    pickerModes.style.display = 'none';
    pickerTypes.style.display = 'none';
    pickerNewColl.style.display = 'none';
    pickerSub.textContent = '添加材料到「' + (collection.name || '未命名笔记集') + '」';
    pickerSearch.placeholder = '搜索已完成材料…';
    pickerSearch.value = '';
    showPickerError('');
    loadAddItems();
    updatePickerCount();
  }

  function exitAddItems() {
    state.picker.add = { active: false, collection: null, items: null, selected: [], loading: false, q: '' };
    pickerModes.style.display = '';
    setPickerMode('collections');
  }

  function loadAddItems() {
    if (state.picker.add.loading) return;
    state.picker.add.loading = true;
    pickerList.innerHTML = '<div class="picker-empty">正在加载材料…</div>';
    var q = state.picker.add.q.trim();
    var url = 'api/v1/agent/materials?limit=50&type=all' + (q ? '&q=' + encodeURIComponent(q) : '');
    reqJson('GET', url).then(function (data) {
      state.picker.add.loading = false;
      if (data.__httpStatus === 200 && Array.isArray(data.items)) {
        state.picker.add.items = data.items;
        renderAddRows();
      } else if (data.__httpStatus === 401) {
        renderAddRows('<div class="picker-empty">登录已失效，请刷新页面重新登录。</div>');
      } else {
        state.picker.add.items = [];
        renderAddRows('<div class="picker-empty">材料加载失败，请稍后重试。</div>');
      }
    });
  }

  function renderAddRows(emptyHtml) {
    var items = state.picker.add.items || [];
    if (!items.length) {
      pickerList.innerHTML = emptyHtml || ('<div class="picker-empty">没有符合条件的已完成材料。<br>' +
        '先去工作台处理完一条材料，或换个关键词。</div>');
      updatePickerCount();
      return;
    }
    var html = '';
    items.forEach(function (item) {
      var id = Number(item.id);
      if (!isFinite(id) || id <= 0) return;
      var on = state.picker.add.selected.indexOf(id) >= 0;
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

  function toggleAddItem(id) {
    var value = Number(id);
    if (!isFinite(value) || value <= 0) return;
    var index = state.picker.add.selected.indexOf(value);
    if (index >= 0) state.picker.add.selected.splice(index, 1);
    else state.picker.add.selected.push(value);
    renderAddRows();
  }

  function submitAddItems() {
    var add = state.picker.add;
    if (!add.active || !add.collection || !add.selected.length) return;
    var collectionId = Number(add.collection.id);
    if (!isFinite(collectionId) || collectionId <= 0) return;
    pickerConfirm.disabled = true;
    pickerConfirm.textContent = '添加中…';
    showPickerError('');
    reqJson('POST', 'api/v1/collections/' + encodeURIComponent(collectionId) + '/items',
      { task_ids: add.selected.slice() }).then(function (data) {
      if (data.__httpStatus === 200 && isNum(data.added)) {
        var skipped = isNum(data.skipped) ? data.skipped : 0;
        toast('已添加 ' + data.added + ' 条，跳过 ' + skipped + ' 条（已在集合里）');
        state.picker.collectionsLoaded = false;
        exitAddItems();
        return;
      }
      if (data.__httpStatus === 409 && data.code === 'TASK_NOT_DONE') {
        showPickerError('有材料还没处理完，未添加任何一条。');
      } else if (data.__httpStatus === 404) {
        showPickerError('笔记集不存在或材料无权访问，未添加任何一条。');
      } else if (data.__httpStatus === 401) {
        showPickerError('登录已失效，请刷新页面重新登录。');
      } else {
        showPickerError(cardsErrorText(data, '添加失败，未添加任何一条。'));
      }
      updatePickerCount();
    });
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
    inputEl.disabled = !ready || state.busy;
    if (hasCollection) {
      inputEl.placeholder = '基于笔记集「' + state.pickedCollection.name + '」提问，例如：这些材料的共同点和差异？';
      composerNoteEl.textContent = 'Ctrl/⌘ + Enter 发送 · 集合内最近 5 条已完成材料 · 只读，不会写回待办';
    } else if (hasPick) {
      inputEl.placeholder = '基于已选 ' + state.picked.length + ' 条笔记提问，例如：这些材料的共同点和差异？';
      composerNoteEl.textContent = 'Ctrl/⌘ + Enter 发送 · 只读，不会写回待办';
    } else {
      inputEl.placeholder = '先「选择笔记」再自由提问；或直接选材料 + 上方目标';
      composerNoteEl.textContent = '自由提问需先选择 1–5 条已完成笔记或一个笔记集（不会写回待办）。';
    }
    var canSend = ready && !state.busy && inputEl.value.trim().length > 0;
    sendEl.disabled = !canSend;
    sendEl.setAttribute('aria-label', canSend ? '发送问题' : '发送（需先选择笔记或笔记集并输入问题）');
    renderPickedChips();
  }

  /* 搜索（250ms 防抖）+ 类型筛选：都重新请求服务端，不在本地猜 */
  var pickerSearchTimer = null;
  pickerSearch.addEventListener('input', function () {
    if (state.picker.add.active) {
      state.picker.add.q = pickerSearch.value || '';
      clearTimeout(pickerSearchTimer);
      pickerSearchTimer = setTimeout(loadAddItems, 250);
      return;
    }
    if (state.picker.mode === 'collections') {
      state.picker.collectionQ = pickerSearch.value || '';
      clearTimeout(pickerSearchTimer);
      state.picker.collectionsLoaded = false;
      pickerSearchTimer = setTimeout(loadCollections, 250);
      return;
    }
    state.picker.q = pickerSearch.value || '';
    clearTimeout(pickerSearchTimer);
    pickerSearchTimer = setTimeout(loadPickerItems, 250);
  });
  pickerTypes.addEventListener('click', function (e) {
    var tab = e.target.closest('.type-tab');
    if (!tab) return;
    Array.prototype.forEach.call(pickerTypes.querySelectorAll('.type-tab'), function (el) {
      el.classList.toggle('on', el === tab);
    });
    state.picker.type = tab.getAttribute('data-type') || 'all';
    loadPickerItems();
  });
  pickerModes.addEventListener('click', function (e) {
    var tab = e.target.closest('.picker-mode');
    if (!tab || state.picker.add.active) return;
    setPickerMode(tab.getAttribute('data-mode'));
  });
  pickerNewColl.addEventListener('click', function () {
    if (state.picker.mode !== 'collections' || state.picker.add.active) return;
    openCollCreate();
  });
  pickerList.addEventListener('click', function (e) {
    if (state.picker.add.active) {
      var addRow = e.target.closest('.pick-row');
      if (addRow) toggleAddItem(addRow.getAttribute('data-id'));
      return;
    }
    if (state.picker.mode === 'collections') {
      var actionEl = e.target.closest('[data-coll-act]');
      if (actionEl) {
        handleCollectionAction(actionEl.getAttribute('data-coll-act'),
          Number(actionEl.getAttribute('data-coll-id')));
        return;
      }
      var collRow = e.target.closest('.coll-row');
      if (collRow) selectCollection(Number(collRow.getAttribute('data-coll-id')));
      return;
    }
    var row = e.target.closest('.pick-row');
    if (row) togglePickerItem(row.getAttribute('data-id'));
  });
  pickerList.addEventListener('keydown', function (e) {
    if (e.key !== 'Enter' && e.key !== ' ') return;
    if (state.picker.add.active) {
      var addRow = e.target.closest('.pick-row');
      if (!addRow) return;
      e.preventDefault();
      toggleAddItem(addRow.getAttribute('data-id'));
      return;
    }
    if (state.picker.mode === 'collections') {
      var collRow = e.target.closest('.coll-row');
      if (!collRow) return;
      e.preventDefault();
      selectCollection(Number(collRow.getAttribute('data-coll-id')));
      return;
    }
    var row = e.target.closest('.pick-row');
    if (!row) return;
    e.preventDefault();
    togglePickerItem(row.getAttribute('data-id'));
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
    if ((state.picked.length || state.pickedCollection) && !state.busy) startMulti();
  });

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.MAX_PICK = MAX_PICK;
  AP.TYPE_LABEL = TYPE_LABEL;
  AP.closeCollForm = closeCollForm;
  AP.closePicker = closePicker;
  AP.collFormHtml = collFormHtml;
  AP.collectionRowHtml = collectionRowHtml;
  AP.composerNoteEl = composerNoteEl;
  AP.confirmPicker = confirmPicker;
  AP.deleteCollection = deleteCollection;
  AP.exitAddItems = exitAddItems;
  AP.findCollection = findCollection;
  AP.formatTime = formatTime;
  AP.handleCollectionAction = handleCollectionAction;
  AP.inputEl = inputEl;
  AP.loadAddItems = loadAddItems;
  AP.loadCollections = loadCollections;
  AP.loadPickerItems = loadPickerItems;
  AP.openCollCreate = openCollCreate;
  AP.openCollRename = openCollRename;
  AP.openPicker = openPicker;
  AP.pickBtn = pickBtn;
  AP.pickCountEl = pickCountEl;
  AP.pickedChipsEl = pickedChipsEl;
  AP.pickedNoteEl = pickedNoteEl;
  AP.pickedWrap = pickedWrap;
  AP.pickerBackdrop = pickerBackdrop;
  AP.pickerCancel = pickerCancel;
  AP.pickerClose = pickerClose;
  AP.pickerConfirm = pickerConfirm;
  AP.pickerCount = pickerCount;
  AP.pickerError = pickerError;
  AP.pickerList = pickerList;
  AP.pickerModal = pickerModal;
  AP.pickerModes = pickerModes;
  AP.pickerNewColl = pickerNewColl;
  AP.pickerSearch = pickerSearch;
  AP.pickerSearchTimer = pickerSearchTimer;
  AP.pickerSub = pickerSub;
  AP.pickerTypes = pickerTypes;
  AP.renderAddRows = renderAddRows;
  AP.renderCollectionRows = renderCollectionRows;
  AP.renderPickedChips = renderPickedChips;
  AP.renderPickerRows = renderPickerRows;
  AP.saveCollectionForm = saveCollectionForm;
  AP.selectCollection = selectCollection;
  AP.selectedIndex = selectedIndex;
  AP.sendEl = sendEl;
  AP.setPickerMode = setPickerMode;
  AP.showPickerError = showPickerError;
  AP.startAddItems = startAddItems;
  AP.submitAddItems = submitAddItems;
  AP.toggleAddItem = toggleAddItem;
  AP.togglePickerItem = togglePickerItem;
  AP.updateComposer = updateComposer;
  AP.updatePickerCount = updatePickerCount;
})(window.AgentPage = window.AgentPage || {});
