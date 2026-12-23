/* 运行时层：单材料 / 多选 / 集合提问、轮询、结果渲染（P6 技术债拆分）
 * 2026-12-16 二次拆分：渲染构件 → agent-artifact.js，导出 Markdown → agent-export.js，历史/合并 → agent-history.js。
 * 2026-12-18（B 契约变更）：请求只发 question + material_ids/task_id + conversation_id，不再有 goal；
 * 页面只保留「问材料」（输入问题 + 可选选材），不再有固定目标按钮。
 */

(function (AP) {
  'use strict';

  /* D-376 会话 id：同一个页面会话内的多次提问共享短记忆；刷新页面 = 新会话。 */
  var conversationId = newConversationId();

  function newConversationId() {
    var bytes = new Uint8Array(8);
    if (window.crypto && window.crypto.getRandomValues) {
      window.crypto.getRandomValues(bytes);
    }
    var tail = '';
    for (var i = 0; i < bytes.length; i += 1) {
      tail += ('0' + bytes[i].toString(16)).slice(-2);
    }
    return 'c' + Date.now().toString(36) + tail;
  }

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function addAgentBubble() { return AP.addAgentBubble.apply(this, arguments); }
  function addUserBubble() { return AP.addUserBubble.apply(this, arguments); }
  function closePicker() { return AP.closePicker.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function findCollection() { return AP.findCollection.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function loadHistory() { return AP.loadHistory.apply(this, arguments); }
  function loadQuota() { return AP.loadQuota.apply(this, arguments); }
  function loadingBody() { return AP.loadingBody.apply(this, arguments); }
  function materialName() { return AP.materialName.apply(this, arguments); }
  function openPicker() { return AP.openPicker.apply(this, arguments); }
  function renderArtifact() { return AP.renderArtifact.apply(this, arguments); }
  function renderMultiArtifact() { return AP.renderMultiArtifact.apply(this, arguments); }
  function renderQuota() { return AP.renderQuota.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function scrollStage() { return AP.scrollStage.apply(this, arguments); }
  function setBody() { return AP.setBody.apply(this, arguments); }
  function setChip() { return AP.setChip.apply(this, arguments); }
  function setMeta() { return AP.setMeta.apply(this, arguments); }
  function setMode() { return AP.setMode.apply(this, arguments); }
  function statsText() { return AP.statsText.apply(this, arguments); }
  function terminal() { return AP.terminal.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  function updateComposer() { return AP.updateComposer.apply(this, arguments); }
  var NO_RETRY_CODES = AP.NO_RETRY_CODES;
  var POLL_MS = AP.POLL_MS;
  var POLL_TIMEOUT_MS = AP.POLL_TIMEOUT_MS;
  var STATUS_LABEL = AP.STATUS_LABEL;
  var chatEl = AP.chatEl;
  var emptyEl = AP.emptyEl;
  var noteTextEl = AP.materialNoteTextEl;
  var inputEl = AP.inputEl;
  var reloadEl = AP.reloadEl;
  var state = AP.state;

  /* ---------- 发起 / 轮询 / 重试 / 刷新 ---------- */

  /** 单材料提问：{task_id, question, conversation_id}。 */
  function startSingle(question, taskIdOverride, silent) {
    if (state.busy) { toast('本次提问还在进行，完成后可再发起'); return; }
    var taskId = isNum(taskIdOverride) ? taskIdOverride : null;
    if (!taskId) { toast('先选一条处理完成的材料'); return; }
    if (!question) { toast('请输入你的问题'); if (inputEl) inputEl.focus(); return; }
    if (question.length > 500) { toast('问题最多 500 字'); return; }

    state.busy = true;
    reloadEl.hidden = true;
    noteTextEl.textContent = '本次提问进行中，完成后可再发起';
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    if (!silent) addUserBubble(question, taskId);

    var ui = addAgentBubble();
    ui.dataset.label = '问材料';
    ui.dataset.mode = 'single';
    ui.dataset.question = question;
    ui.dataset.taskId = String(taskId);
    setMeta(ui, materialName(taskId) + ' · 问材料');
    setBody(ui, loadingBody('正在提交…'));

    reqJson('POST', 'api/v1/agent/sessions', {
      task_id: Number(taskId), question: question, conversation_id: conversationId
    }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, taskId, '问材料', { mode: 'single', question: question });
      } else {
        renderRequestError(ui, data, taskId, '问材料');
        finishBusy();
      }
    });
  }

  function beginSession(ui, view, taskId, label, extra) {
    stopPolling();
    state.busy = true;
    var mode = extra && (extra.mode === 'multi' || extra.mode === 'collection') ? 'multi' : 'single';
    state.active = {
      id: view.session_id,
      taskId: taskId,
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
      renderRequestError(ui, data, active.taskId, active.label);
      finishBusy();
    });
  }

  function renderSession(ui, view) {
    var status = String(view.status || '');
    setChip(ui, status || 'running', STATUS_LABEL[status] || '处理中');

    var mode = (state.active && state.active.mode) || ui.dataset.mode || 'single';
    var taskId = isNum(view.task_id) ? view.task_id : (state.active ? state.active.taskId : null);
    /* D-420：自动检索没有单一 task_id 时，用回答来源里的第一条材料 id 兜底，避免显示「材料 #—」 */
    if (!isNum(taskId) && view.artifact && Array.isArray(view.artifact.sources)) {
      for (var si = 0; si < view.artifact.sources.length; si++) {
        var sid = Number(view.artifact.sources[si].task_id);
        if (isNum(sid)) { taskId = sid; break; }
      }
    }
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
        retrySession(ui, view.session_id, taskId, ui.dataset.label);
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

  function retrySession(ui, sessionId, taskId, label) {
    if (state.busy) { toast('本次提问还在进行，完成后可再重试'); return; }
    state.busy = true;
    noteTextEl.textContent = '正在重试…';
    setChip(ui, 'queued', '提交中');
    setBody(ui, loadingBody('正在重试…'));
    reqJson('POST', 'api/v1/agent/sessions/' + encodeURIComponent(sessionId) + '/retry').then(function (data) {
      if (data.__httpStatus === 202 && data.session_id) {
        beginSession(ui, data, taskId, label, uiExtra(ui));
      } else {
        renderRequestError(ui, data, taskId, label);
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
        refreshSession(ui, active.id, active.taskId, active.label);
      });
    }
  }

  function refreshSession(ui, id, taskId, label) {
    setBody(ui, loadingBody('正在刷新状态…'));
    reqJson('GET', 'api/v1/agent/sessions/' + encodeURIComponent(id)).then(function (data) {
      if (data.__httpStatus === 200 && data.session_id) {
        /* 已有别的会话在跟踪时不抢占轮询：只做一次性读取，避免两条会话共用一份定时器 */
        if (state.active && state.active.id !== id) {
          renderSession(ui, data);
          if (!terminal(data.status)) {
            renderStalled(ui, { id: id, taskId: taskId, label: label });
          }
          return;
        }
        if (!state.active) {
          var extra = uiExtra(ui);
          state.active = {
            id: id, taskId: taskId, label: label,
            mode: extra.mode, question: extra.question, materialIds: extra.materialIds,
            attempt: isNum(data.attempt) ? data.attempt : 1,
            deadline: Date.now() + POLL_TIMEOUT_MS, timer: null
          };
          state.busy = true;
        } else {
          state.active.deadline = Date.now() + POLL_TIMEOUT_MS;
        }
        renderSession(ui, data);
        if (terminal(data.status)) { finishBusy(); loadQuota(); }
        else schedulePoll(ui);
      } else {
        renderRequestError(ui, data, taskId, label);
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

  function renderRequestError(ui, data, taskId, label) {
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
          submitMulti(ui, extra.question, extra.materialIds);
          return;
        }
        var tid = Number(ui.dataset.taskId);
        if (isFinite(tid) && tid > 0 && extra.question) {
          startSingle(extra.question, tid, true);
          return;
        }
        if (extra.question) submitAuto(extra.question);
      });
    }
  }

  function finishBusy() {
    stopPolling();
    state.active = null;
    state.busy = false;
    noteTextEl.textContent = state.materials.length
      ? '在底部选材料后，输入问题提问' : '还没有可用的材料';
    updateComposer();
    loadHistory();
  }

  function newChat() {
    setMode('materials');
    stopPolling();
    state.active = null;
    state.busy = false;
    // D-376：新对话 = 新会话记忆；同时清掉上一轮的选材，避免"新对话还带着旧材料"
    conversationId = newConversationId();
    state.picked = [];
    state.pickedCollection = null;
    chatEl.innerHTML = '';
    chatEl.classList.remove('on');
    emptyEl.classList.remove('hide');
    noteTextEl.textContent = state.materials.length
      ? '在底部选材料后，输入问题提问' : '还没有可用的材料';
    inputEl.value = '';
    updateComposer();
    scrollStage();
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
      conversation_id: conversationId
    }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, null, '笔记集提问', {
          mode: 'collection',
          collectionId: Number(collection.id),
          collectionName: collection.name,
          collectionCount: Number(collection.item_count) || 0,
          question: question,
          materialIds: []
        });
      } else {
        renderRequestError(ui, data, null, '笔记集提问');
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

  function addUserBubbleAuto(question) {
    var el = document.createElement('div');
    el.className = 'msg user';
    el.innerHTML = '<div class="msg-avatar">你</div><div class="bubble">' + esc(question) +
      '<div class="ask-meta picked-tag">自动检索材料（未手动选）</div></div>';
    chatEl.appendChild(el);
  }

  function submitAuto(question) {
    if (state.busy) { toast('本次提问还在进行，完成后可再发起'); return; }
    if (question.length > 500) { toast('问题最多 500 字'); return; }
    state.busy = true;
    reloadEl.hidden = true;
    noteTextEl.textContent = '本次自动检索材料并进行中，完成后可再发起';
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    updateComposer();
    addUserBubbleAuto(question);
    var ui = addAgentBubble();
    ui.dataset.mode = 'auto';
    ui.dataset.label = '自动检索提问';
    ui.dataset.question = question;
    ui.dataset.materialIds = '[]';
    ui.dataset.taskId = '';
    reqJson('POST', 'api/v1/agent/sessions', {
      question: question,
      conversation_id: conversationId
    }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, null, '自动检索提问', {
          mode: 'auto', question: question, materialIds: []
        });
      } else {
        renderRequestError(ui, data, null, '自动检索提问');
        finishBusy();
      }
    });
  }

  function submitMulti(ui, question, ids) {
    setChip(ui, 'queued', '提交中');
    setMeta(ui, '已选 ' + ids.length + ' 条笔记 · 第 1 次');
    setBody(ui, loadingBody('正在提交…'));
    reqJson('POST', 'api/v1/agent/sessions', {
      material_ids: ids,
      question: question,
      conversation_id: conversationId
    }).then(function (data) {
      if ((data.__httpStatus === 202 || data.__httpStatus === 200) && data.session_id) {
        beginSession(ui, data, null, '多材料提问', {
          mode: 'multi', question: question, materialIds: ids
        });
      } else {
        renderRequestError(ui, data, null, '多材料提问');
        finishBusy();
      }
    });
  }

  function startMulti() {
    if (state.busy) { toast('本次提问还在进行，完成后可再发起'); return; }
    var question = inputEl.value.trim();
    var collection = state.pickedCollection;
    if (!state.picked.length && !collection) {
      if (!question) { toast('先输入你的问题，或选择 1–5 条笔记'); openPicker(); return; }
      if (question.length > 500) { toast('问题最多 500 字'); return; }
      // 未手动选材料：自动检索
      submitAuto(question);
      return;
    }
    if (!question) { toast('请输入你的问题'); inputEl.focus(); return; }
    if (question.length > 500) { toast('问题最多 500 字'); return; }
    var ids = state.picked.map(function (p) { return Number(p.id); });

    state.busy = true;
    reloadEl.hidden = true;
    noteTextEl.textContent = collection
      ? '本次笔记集提问进行中，完成后可再发起'
      : '本次多材料提问进行中，完成后可再发起';
    emptyEl.classList.add('hide');
    chatEl.classList.add('on');
    updateComposer();

    if (collection) addUserBubbleCollection(question, collection);
    else addUserBubbleMulti(question, ids);
    var ui = addAgentBubble();
    ui.dataset.mode = collection ? 'collection' : 'multi';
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

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.startSingle = startSingle;
  AP.beginSession = beginSession;
  AP.schedulePoll = schedulePoll;
  AP.stopPolling = stopPolling;
  AP.pollOnce = pollOnce;
  AP.renderSession = renderSession;
  AP.renderFailure = renderFailure;
  AP.uiExtra = uiExtra;
  AP.retrySession = retrySession;
  AP.renderStalled = renderStalled;
  AP.refreshSession = refreshSession;
  AP.defaultErrorText = defaultErrorText;
  AP.renderRequestError = renderRequestError;
  AP.finishBusy = finishBusy;
  AP.newChat = newChat;
  AP.confirmPickerCollection = confirmPickerCollection;
  AP.addUserBubbleCollection = addUserBubbleCollection;
  AP.submitCollectionAsk = submitCollectionAsk;
  AP.addUserBubbleMulti = addUserBubbleMulti;
  AP.submitAuto = submitAuto;
  AP.submitMulti = submitMulti;
  AP.startMulti = startMulti;

  /* D-427：范围条“一键改时间/改材料”——把原问题按新条件重新发成新会话，不复用旧答案。 */
  function replanTime(question, phrase, intent) {
    if (state.busy) { toast('本次提问还在进行中，完成后再改'); return; }
    var text = String(question || '').trim();
    if (!text) return;
    if (intent === 'list') {
      var noun = /录音/.test(text) ? '录音' : (/笔记/.test(text) ? '笔记' : '材料');
      text = (phrase ? phrase + ' ' : '') + '有哪些' + noun + '？';
    } else if (phrase) {
      text = text + ' ' + phrase;
    }
    if (inputEl) inputEl.value = '';
    submitAuto(text);
  }

  function replanMaterials(question) {
    if (state.busy) { toast('本次提问还在进行中，完成后再改'); return; }
    var text = String(question || '').trim();
    if (!text) return;
    if (inputEl) inputEl.value = text;
    openPicker();
  }

  AP.replanTime = replanTime;
  AP.replanMaterials = replanMaterials;
})(window.AgentPage = window.AgentPage || {});
