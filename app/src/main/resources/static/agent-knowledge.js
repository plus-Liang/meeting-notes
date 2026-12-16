/* 知识库层：知识库 tab、问答渲染
 * 由 agent-preview.html 原内联脚本按职责纯机械搬迁（P6 技术债拆分），
 * 未改任何 API/文案/DOM/样式/事件逻辑；跨文件调用统一经 window.AgentPage 挂载。
 */

(function (AP) {
  'use strict';

  /* ---- 跨文件共享符号（拆分用挂载点，逻辑未改） ---- */
  function $() { return AP.$.apply(this, arguments); }
  function esc() { return AP.esc.apply(this, arguments); }
  function isNum() { return AP.isNum.apply(this, arguments); }
  function loadQuota() { return AP.loadQuota.apply(this, arguments); }
  function reqJson() { return AP.reqJson.apply(this, arguments); }
  function scrollStage() { return AP.scrollStage.apply(this, arguments); }
  function statsText() { return AP.statsText.apply(this, arguments); }
  function toast() { return AP.toast.apply(this, arguments); }
  var stageEl = AP.stageEl;
  var state = AP.state;

  /* P3b：知识库元素（独立面板；不影响材料 Agent 的任何现有元素） */
  var kbPanel = $('kbPanel');
  var kbInput = $('kbInput');
  var kbAsk = $('kbAsk');
  var kbHint = $('kbHint');
  var kbExamples = $('kbExamples');
  var kbResult = $('kbResult');
  var modeTabs = $('modeTabs');
  var modeMaterials = $('modeMaterials');
  var modeKnowledge = $('modeKnowledge');
  var composerWrapEl = document.querySelector('.composer-wrap');

  /* ---------- P3b：知识库问答（模式切换 / 提问 / 来源；只读，不写回） ---------- */
  function setMode(mode) {
    var knowledge = mode === 'knowledge';
    state.kb.mode = knowledge ? 'knowledge' : 'materials';
    document.body.classList.toggle('kb-mode', knowledge);
    if (kbPanel) {
      kbPanel.hidden = !knowledge;
      kbPanel.classList.toggle('on', knowledge);
    }
    if (stageEl) stageEl.hidden = knowledge;
    if (composerWrapEl) composerWrapEl.hidden = knowledge;
    if (modeMaterials) {
      modeMaterials.classList.toggle('on', !knowledge);
      modeMaterials.setAttribute('aria-selected', knowledge ? 'false' : 'true');
    }
    if (modeKnowledge) {
      modeKnowledge.classList.toggle('on', knowledge);
      modeKnowledge.setAttribute('aria-selected', knowledge ? 'true' : 'false');
    }
    if (knowledge) {
      renderKb();
      if (kbInput) setTimeout(function () { kbInput.focus(); }, 0);
    } else {
      scrollStage();
    }
  }

  function kbNum(value) { return isNum(value) ? String(Math.trunc(value)) : '—'; }

  function kbErrorMessage(data) {
    var status = data.__httpStatus;
    if (!status) return '网络异常，未能连接知识库，请检查连接后重试。';
    if (status === 401) return '登录已失效，请重新登录后重试。';
    if (status === 400) return data.message || '问题不合法，请检查后重试。';
    if (status === 429) return data.message || '本月 Agent 额度已用完，下月 1 日重置。';
    if (status === 504) return data.message || '知识库响应超时，请稍后重试。';
    if (status === 503) return data.message || '知识库服务暂不可用，请稍后重试。';
    return data.message || '知识库回答失败，请稍后重试。';
  }

  function renderKb() {
    if (!kbResult) return;
    var kb = state.kb;
    if (kb.loading) {
      kbResult.innerHTML = '<div class="kb-state"><div class="typing"><i></i><i></i><i></i></div>' +
        '<div>正在检索知识库并生成回答…</div></div>';
      return;
    }
    if (kb.error) {
      kbResult.innerHTML = '<div class="kb-state error"><b>没有拿到回答</b><br>' + esc(kb.error) + '</div>';
      return;
    }
    if (!kb.answered) {
      kbResult.innerHTML = '<div class="kb-state">还没有提问。输入一个问题后点「提问」；' +
        '答案只依据你已完成的材料，并标出来源。</div>';
      return;
    }
    var stats = kb.stats || {};
    var sourceLines = '';
    var sources = Array.isArray(kb.sources) ? kb.sources : [];
    sources.forEach(function (source) {
      var id = source && (source.task_id !== undefined ? source.task_id : source.taskId);
      if (id === null || id === undefined || id === '') return;
      var quote = source && source.quote ? String(source.quote) : '';
      sourceLines += '<div class="kb-source"><a href="task.html?id=' + encodeURIComponent(id) + '">材料 #' +
        esc(id) + '</a>' + (quote ? '<span class="kb-quote">「' + esc(quote) + '」</span>' : '') + '</div>';
    });
    if (!sourceLines) {
      sourceLines = '<div class="kb-empty-src">这次回答没有引用到具体材料（知识库里可能没有直接依据）。</div>';
    }
    var statsText = '检索 ' + kbNum(stats.materials) + ' 条已完成材料 · 命中 ' + kbNum(stats.matched) +
      ' 条 · 引用 ' + kbNum(stats.cited) + ' 条' + (stats.cached === true ? ' · 复用上次回答' : '');
    kbResult.innerHTML = '<div class="kb-answer">' +
      '<div class="kb-answer-label">回答</div>' +
      '<div class="kb-answer-text">' + esc(kb.answer) + '</div>' +
      '<div class="kb-sources"><div class="kb-answer-label">来源</div>' + sourceLines + '</div>' +
      '<div class="kb-stats">' + esc(statsText) + '</div>' +
      '</div>';
  }

  function askKnowledge() {
    if (state.kb.loading) return;
    var question = kbInput ? kbInput.value.trim() : '';
    if (!question) { toast('请输入问题'); if (kbInput) kbInput.focus(); return; }
    if (question.length > 500) { toast('问题最多 500 字'); return; }
    state.kb.loading = true;
    state.kb.answered = false;
    state.kb.error = '';
    state.kb.answer = '';
    state.kb.sources = [];
    state.kb.stats = null;
    state.kb.question = question;
    if (kbAsk) kbAsk.disabled = true;
    renderKb();
    reqJson('POST', 'api/v1/agent/knowledge/ask', { question: question }).then(function (data) {
      state.kb.loading = false;
      if (kbAsk) kbAsk.disabled = false;
      if (data.__httpStatus === 200 && typeof data.answer === 'string') {
        state.kb.answered = true;
        state.kb.answer = data.answer;
        state.kb.sources = Array.isArray(data.sources) ? data.sources : [];
        state.kb.stats = (data.stats && typeof data.stats === 'object') ? data.stats : null;
        loadQuota();
      } else {
        state.kb.error = kbErrorMessage(data);
      }
      renderKb();
    });
  }

  if (modeTabs) {
    modeTabs.addEventListener('click', function (e) {
      var tab = e.target.closest('.mode-tab');
      if (!tab) return;
      setMode(tab.getAttribute('data-mode') === 'knowledge' ? 'knowledge' : 'materials');
    });
  }
  if (kbAsk) kbAsk.addEventListener('click', askKnowledge);
  if (kbInput) {
    kbInput.addEventListener('input', function () {
      if (!kbHint) return;
      kbHint.textContent = kbInput.value.trim().length + '/500 字 · 只检索已完成材料 · 只读';
    });
    kbInput.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
        e.preventDefault();
        askKnowledge();
      }
    });
  }
  if (kbExamples) {
    kbExamples.addEventListener('click', function (e) {
      var btn = e.target.closest('.kb-example');
      if (!btn) return;
      if (kbInput) {
        kbInput.value = btn.textContent.trim();
        kbInput.focus();
        kbInput.dispatchEvent(new Event('input'));
      }
    });
  }

  /* ---- 挂载点：供其他脚本调用 ---- */
  AP.askKnowledge = askKnowledge;
  AP.composerWrapEl = composerWrapEl;
  AP.kbAsk = kbAsk;
  AP.kbErrorMessage = kbErrorMessage;
  AP.kbExamples = kbExamples;
  AP.kbHint = kbHint;
  AP.kbInput = kbInput;
  AP.kbNum = kbNum;
  AP.kbPanel = kbPanel;
  AP.kbResult = kbResult;
  AP.modeKnowledge = modeKnowledge;
  AP.modeMaterials = modeMaterials;
  AP.modeTabs = modeTabs;
  AP.renderKb = renderKb;
  AP.setMode = setMode;
})(window.AgentPage = window.AgentPage || {});

/* 最后加载的脚本负责启动（与原脚本末尾的 init 调用顺序一致） */
window.AgentPage.boot();
