/* task.html 内联脚本（2612 行，原样外置；仍是单个 IIFE，后续按命名空间化再拆） */
(function () {
  /* T4.38：被站内抽屉 iframe 内嵌时藏导航/页脚（深链 task.html?id= 直接访问不受影响） */
  if (window.self !== window.top) document.documentElement.classList.add('mn-embedded');
  var card = document.getElementById('card');
  var id = new URLSearchParams(location.search).get('id');
  if (!id || !/^\d+$/.test(id)) {
    card.innerHTML = '<h1>任务不存在</h1><p class="hint">请从<a href="tasks.html">任务列表</a>进入。</p>';
    return;
  }

  function errorTextOf(code) {
    return ERROR_TEXT[code] || ('未知错误码：' + code);
  }

  /* ===== T4.95/C5：失败可视——「为什么失败」块（DEAD/RETRYING 才渲染） =====
     人话优先接口 error_message（dead_letter.reason）；无则用前端码→文案映射（与后端
     FailureReason.java 同文案，两处必须同步改）；未知码原样显示不编造。全部 escapeHtml/escapeAttr。 */
  var FAILURE_TEXT = {
    STORAGE_ERROR: { title: '文件读取失败', hint: '检查对象存储是否可用、文件是否被移动或删除；重新提交即可重试。' },
    ASR_ERROR: { title: '语音识别失败', hint: '检查 ASR 容器是否健康（`/api/v1/admin/storage` 页或 `docker logs`）；换一种音频格式再试。' },
    WORKER_CRASH: { title: '处理进程异常中断', hint: '该任务连续中断已达上限；查看 `docker logs` 中 `taskId` 对应的 ERROR，必要时重启服务。' },
    QUEUE_UNAVAILABLE: { title: '队列不可用', hint: 'Redis 可能不可用；恢复后点「重试」即可。' },
    UNKNOWN_ERROR: { title: '未知错误', hint: '把这段错误码复制给开发者，或查看容器日志。' }
  };

  function failureHintOf(code) {
    if (!code) return FAILURE_TEXT.UNKNOWN_ERROR;
    return FAILURE_TEXT[code] || { title: code, hint: FAILURE_TEXT.UNKNOWN_ERROR.hint };
  }

  function failureHtml(data) {
    var h = failureHintOf(data.error_code);
    var reason = data.error_message || h.title;
    var attempts = (data.attempts === null || data.attempts === undefined) ? '—' : data.attempts;
    var diag = '任务 #' + data.task_id + '｜状态 ' + data.status +
      '｜错误码 ' + (data.error_code || '—') +
      '｜原因 ' + (data.error_message || h.title) +
      '｜已尝试 ' + attempts + ' 次';
    return '<div class="section" id="failBox"><h2>为什么失败</h2>' +
      '<dl class="facts">' +
      '<dt>原因</dt><dd>' + escapeHtml(reason) + '</dd>' +
      '<dt>建议</dt><dd>' + escapeHtml(h.hint) + '</dd>' +
      '<dt>已尝试</dt><dd>' + attempts + ' 次</dd>' +
      '</dl>' +
      '<button type="button" class="btn-secondary js-copy-diag" data-diag="' + escapeAttr(diag) + '"' +
      ' aria-label="复制诊断信息">复制诊断信息</button>' +
      '</div>';
  }

  /* 复制诊断信息：clipboard API 优先，textarea + execCommand 兜底；结果用 mnToast 提示（禁 alert，M-13）。 */
  function bindCopyDiag(data) {
    var btn = card.querySelector('.js-copy-diag');
    if (!btn) return;
    btn.addEventListener('click', function () {
      var text = btn.getAttribute('data-diag');
      var done = function () { mnToast('已复制诊断信息'); };
      var fallback = function () {
        var ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        try { document.execCommand('copy'); done(); }
        catch (e) { mnToast('复制失败，请手动选择文本'); }
        document.body.removeChild(ta);
      };
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).then(done, fallback);
      } else {
        fallback();
      }
    });
  }

  var transcript = ''; /* T4.15⑧：详情逐字稿缓存（供关键词/依据定位）；T4.18 起为**展示文本**（有 AI 标点则用标点文本），只读不回写 */
  var displayText = ''; /* T4.18：页面实际展示文本（句子按行拼接），「复制全文」以它为准（复制==页面文本） */

  var TEMPLATE_TEXT = {
    content: '内容总结',
    meeting: '会议纪要', course: '课程纪要', interview: '访谈纪要',
    podcast: '播客纪要', shortvideo: '短视频纪要'
  };
  var TIER_TEXT = { CLOUD: '云端 AI', LOCAL: '本地 AI', EXTRACTIVE: '提取式' };
  var TIER_CLS = { CLOUD: 'busy', LOCAL: 'done', EXTRACTIVE: '' };

  /* ===== P3-C3：场景徽标 + 场景专属区块 + 按需自测题 =====
     D-268：短视频只做理解，不渲染「值得/不值得收藏」类结论（生成字段已由后端清洗）；
     D-269：课程/所有任务默认无题，用户点「生成自测题」后才有 3 题。 */
  var SCENE_TEXT = { meeting: '会议', course: '课程', shortvideo: '短视频', generic: '通用' };
  var SCENE_OPTIONS = ['meeting', 'course', 'shortvideo', 'generic'];
  var SCENE_SECTIONS = {
    course: [
      { key: 'outline', label: '课程大纲' },
      { key: 'keypoints', label: '课程要点' },
      { key: 'definitions', label: '定义' },
      { key: 'examples', label: '例子' },
      { key: 'glossary', label: '术语表' }
    ],
    shortvideo: [
      { key: 'core_viewpoints', label: '核心观点' },
      { key: 'arguments', label: '论据' },
      { key: 'actions', label: '可执行动作' },
      { key: 'one_line_summary', label: '一句话摘要' }
    ]
  };

  function sceneText(scene) {
    return SCENE_TEXT[scene] || '通用';
  }

  /* 徽标三态：有 scene + 置信度 →「判定为 课程（95%）」；有 scene 无置信度（人工改判）→「人工指定」；
     scene 缺失（旧任务/识别失败）→「通用」——不因 scene_output 为 null 而空白。 */
  function sceneBadgeHtml(data) {
    /* 首次内容总结不套场景模板：不再显示“判定为会议（98%）”，避免与 content 冲突 */
    if (data && data.template === 'content') return '';
    var scene = data.scene || null;
    var conf = data.scene_confidence;
    var text;
    if (!scene) {
      text = '判定为 通用';
    } else if (conf === null || conf === undefined) {
      text = '判定为 ' + sceneText(scene) + '（人工指定）';
    } else {
      var pct = Math.round(Number(conf) * 100);
      if (!isFinite(pct)) pct = 0;
      text = '判定为 ' + sceneText(scene) + '（' + pct + '%）';
    }
    return '<span class="badge scene-badge js-scene-badge" data-scene="' + escapeAttr(scene || 'generic') +
      '" title="任务场景">' + escapeHtml(text) + '</span>';
  }

  /* course/shortvideo 的 scene_output 分区：只渲染非空字段（无则隐藏该区），全部 escapeHtml。 */
  function sceneSectionsHtml(data) {
    var defs = data.template === 'content' ? null : SCENE_SECTIONS[data.scene];
    var out = data.scene_output;
    if (!defs || !out || typeof out !== 'object' || Array.isArray(out)) return '';
    var html = '';
    defs.forEach(function (def) {
      var value = out[def.key];
      if (def.key === 'one_line_summary') {
        if (typeof value !== 'string' || !value.trim()) return;
        html += '<div class="section scene-section"><h2>' + def.label + '</h2>' +
          '<p class="scene-summary">' + escapeHtml(value) + '</p></div>';
        return;
      }
      if (!Array.isArray(value)) return;
      var items = value.filter(function (v) { return typeof v === 'string' && v.trim(); });
      if (!items.length) return;
      html += '<div class="section scene-section"><h2>' + def.label + '</h2><ul class="scene-list">' +
        items.map(function (v) { return '<li>' + escapeHtml(v) + '</li>'; }).join('') + '</ul></div>';
    });
    return html;
  }

  /* ===== P6-UI：原文证据 =====
     只渲染详情真实返回的 segments：音频任务（LINK/UPLOAD）有句子级分段 → 显示；
     PASTE 任务详情当前 segments=null（后端派生只在 /internal/agent/materials）→ 整段隐藏，
     不从前端 transcript 猜说话人/行号（不编）。字段兼容后端后续补齐：段内有 speaker/line 优先用，
     否则写回退句子序号「第 N 句」，不冒充原文行号；说话人无标注就隐藏（不写"未知"）。 */
  var EVIDENCE_INITIAL = 20;

  function evidenceSpeaker(data, seg, index) {
    var speaker = typeof seg.speaker === 'string' ? seg.speaker.trim() : '';
    if (speaker) return speaker;
    var map = data.speaker_map || {};
    var label = map[String(index)];
    return typeof label === 'string' && label.trim() ? label.trim() : '';
  }

  function evidenceLineLabel(seg, index) {
    var line = Number(seg.line);
    if (isFinite(line) && line > 0) return '第 ' + line + ' 行';
    return '第 ' + (index + 1) + ' 句';
  }

  function evidenceRows(data) {
    var segs = Array.isArray(data.segments) ? data.segments : [];
    var rows = [];
    for (var i = 0; i < segs.length; i++) {
      var seg = segs[i] || {};
      var text = typeof seg.text === 'string' ? seg.text.trim() : '';
      if (!text) continue;
      rows.push({
        speaker: evidenceSpeaker(data, seg, i),
        line: evidenceLineLabel(seg, i),
        truncated: seg.truncated === true,
        text: text
      });
    }
    return rows;
  }

  function evidenceItemHtml(row) {
    return '<li class="evidence-item"><div class="evidence-meta">' +
      (row.speaker ? '<span class="evidence-speaker">' + escapeHtml(row.speaker) + '</span>' : '') +
      '<span class="evidence-line">' + escapeHtml(row.line) + '</span>' +
      (row.truncated ? '<span class="evidence-trunc">已截断</span>' : '') +
      '</div><p class="evidence-text">' + escapeHtml(row.text) + '</p></li>';
  }

  function evidenceHtml(data) {
    var rows = evidenceRows(data);
    if (!rows.length) return ''; /* 无 segments / 结构不符：整段隐藏，不编造 */
    var visible = rows.slice(0, EVIDENCE_INITIAL);
    return '<div class="section" id="evidenceBox"><div class="section-head"><h2>原文证据</h2>' +
      '<span class="hint">' + rows.length + ' 条</span></div>' +
      '<p class="hint" style="margin:8px 0 0">来自本任务转写分段；说话人只显示已标注内容，未标注不显示。</p>' +
      '<ol class="evidence-list" id="evidenceList">' + visible.map(evidenceItemHtml).join('') + '</ol>' +
      (rows.length > visible.length
        ? '<p style="margin:12px 0 0"><button type="button" class="btn-secondary" id="evidenceMoreBtn">显示全部 ' +
          rows.length + ' 条</button></p>'
        : '') +
      '</div>';
  }

  function bindEvidence(data) {
    var btn = document.getElementById('evidenceMoreBtn');
    var list = document.getElementById('evidenceList');
    if (!btn || !list) return;
    btn.addEventListener('click', function () {
      var rows = evidenceRows(data);
      list.innerHTML = rows.map(evidenceItemHtml).join('');
      if (btn.parentNode) btn.parentNode.removeChild(btn);
    });
  }

  function quizQuestions(data) {
    var quiz = data.quiz;
    return quiz && Array.isArray(quiz.questions) ? quiz.questions : [];
  }

  /* 默认无题：quiz 为空时只显示按钮与说明；纯离线禁用按钮并固定提示（D-269）。 */
  function quizHtml(data) {
    if (data.status !== 'DONE') return '';
    var questions = quizQuestions(data);
    var offline = !data.llm_model;
    var html = '<div class="section" id="quizBox"><h2>自测题</h2>';
    if (questions.length) {
      html += '<ol class="quiz-list">' + questions.map(function (q, i) {
        var question = q && typeof q.question === 'string' ? q.question : '';
        var answer = q && typeof q.answer === 'string' ? q.answer : '';
        var explanation = q && typeof q.explanation === 'string' ? q.explanation : '';
        return '<li class="quiz-item"><p class="quiz-q"><span class="quiz-index">' + (i + 1) + '.</span> ' +
          escapeHtml(question) + '</p><p class="quiz-a"><strong>答案：</strong>' + escapeHtml(answer) + '</p>' +
          (explanation ? '<p class="quiz-e"><strong>解析：</strong>' + escapeHtml(explanation) + '</p>' : '') + '</li>';
      }).join('') + '</ol>';
    } else {
      html += '<p class="hint" style="margin:0 0 10px">默认不出题；点击按钮后由 AI 根据本任务内容生成 3 道题（单独计量）。</p>';
    }
    if (offline) {
      html += '<p style="margin:0"><button type="button" class="btn-secondary" id="quizBtn" disabled>生成自测题</button></p>' +
        '<p class="hint" id="quizMsg" style="margin:8px 0 0">纯离线任务无法生成自测题</p>';
    } else {
      html += '<p style="margin:0"><button type="button" class="btn-secondary" id="quizBtn">' +
        (questions.length ? '重新生成自测题' : '生成自测题') + '</button>' +
        '<span class="hint" id="quizMsg" style="margin-left:8px"></span></p>';
    }
    return html + '</div>';
  }

  function badge(text, cls) {
    return '<span class="badge' + (cls ? ' ' + cls : '') + '">' + escapeHtml(text) + '</span>';
  }

  /* 模板中文文案：content（内容总结）是 P6 新任务默认；旧任务按落库值显示原模板。 */
  function templateText(template) {
    return template ? (TEMPLATE_TEXT[template] || template) : '—';
  }

  function headHtml(data) {
    var badges = badge(statusText(data.status), data.status === 'DONE' ? 'done' : (data.status === 'DEAD' ? 'dead' : 'busy'));
    badges += ' ' + sceneBadgeHtml(data);
    if (data.template) {
      badges += ' ' + badge(templateText(data.template));
    }
    if (data.ai_tier) {
      badges += ' ' + badge(TIER_TEXT[data.ai_tier] || data.ai_tier, TIER_CLS[data.ai_tier] || '');
    }
  /* T4.41：详情刊头 = mn-detail-head（左：衬线大标题 + 状态徽章行；右：meta 表），对齐定稿稿刊头语汇。
     T4.43：标题旁展示 display_name（用户展示名，null=未命名只显示编号）+「重命名」入口（药丸按钮）。 */
    var namePart = data.display_name
      ? '<span class="mn-task-name"> · ' + escapeHtml(data.display_name) + '</span>' : '';
    return '<div class="mn-detail-head">' +
      '<div><h1>任务 <span class="num">#' + data.task_id + '</span>' + namePart +
      '<button type="button" class="btn-secondary js-rename-btn" id="renameBtn" ' +
      'aria-label="重命名任务 #' + data.task_id + '">重命名</button></h1>' +
      '<div class="task-sub" style="margin-top:10px">' + badges + '</div></div>' +
      '<dl class="meta">' +
      '<div><dt>时长</dt><dd>' + fmtDuration(data.duration_sec) + '</dd></div>' +
      '<div><dt>大小</dt><dd>' + fmtBytes(data.size_bytes) + '</dd></div>' +
      '<div><dt>提交时间</dt><dd>' + fmtDate(data.created_at) + '</dd></div>' +
      '</dl>' +
      /* P6 v7：次要操作收进「更多」菜单（仅 DONE 有导出/分享/删除等写读入口）；
         P6 内容优先：内容总结任务的「选择模板重新生成」从「更多」露出来，作为独立可见入口。 */
      (data.status === 'DONE' ? '<div class="mn-detail-actions">' +
      '<button type="button" class="btn-secondary" id="restructureEntryBtn" title="用已保存的转写重新生成，不重跑转写">选择模板重新生成</button>' +
      '<button type="button" class="mn-more-btn" id="moreBtn" aria-haspopup="true" aria-expanded="false">更多</button>' +
      '<div class="mn-more-menu" id="moreMenu" hidden role="menu" aria-label="更多操作">' +
      '<button type="button" role="menuitem" data-sheet="export">导出 Markdown</button>' +
      '<button type="button" role="menuitem" data-sheet="share">分享</button>' +
      '<button type="button" role="menuitem" data-sheet="meta">标签与收藏</button>' +
      '<button type="button" role="menuitem" data-sheet="restructure">选择模板重新生成</button>' +
      '<button type="button" role="menuitem" data-sheet="quiz">自测题</button>' +
      '<button type="button" role="menuitem" data-sheet="cost">模型与费用</button>' +
      '<button type="button" role="menuitem" data-sheet="facts">转写口径</button>' +
      '<hr>' +
      '<button type="button" role="menuitem" data-sheet="delete" class="danger">删除任务</button>' +
      '</div></div>' : '') +
      '</div>';
  }

  /* ===== T4.43：重命名（PATCH /api/v1/tasks/{id}）——回车保存 / ESC 取消 / 失焦保存；
     K-80：成功后回读详情重绘整卡（标题/导出文案以服务端落库值为准）；失败 toast + 还原。
     display_name 是独立展示列，原文件名与溯源不动 ===== */
  var lastDetail = null;
  var renameActive = false; /* 编辑中：3s 轮询不重绘防输入被吞；finish 时先清标记再 render（防自锁） */

  /* 轻提示 toast（墨底 pill，复用 .mn-drawer-toast 样式；2.2s 自动消失） */
  function mnToast(text) {
    var old = document.querySelector('.mn-page-toast');
    if (old && old.parentNode) old.parentNode.removeChild(old);
    var el = document.createElement('div');
    el.className = 'mn-drawer-toast mn-page-toast';
    el.textContent = text;
    document.body.appendChild(el);
    requestAnimationFrame(function () {
      requestAnimationFrame(function () { el.classList.add('show'); });
    });
    setTimeout(function () { el.classList.remove('show'); }, 2200);
    setTimeout(function () { if (el.parentNode) el.parentNode.removeChild(el); }, 2600);
  }

  /* 导出文件名优先展示名（安全化同服务端口径：非法字符 → _，空则回退 meeting-notes-<id>） */
  function exportDownloadName(data) {
    var base = data.display_name
      ? String(data.display_name).replace(/[\\/:*?"<>|\r\n\t]/g, '_').trim() : '';
    if (!base) base = 'meeting-notes-' + data.task_id;
    return base + '.md';
  }

  function startDetailRename(data) {
    var h1 = card.querySelector('.mn-detail-head h1');
    if (!h1 || h1.querySelector('.rename-input')) return;
    renameActive = true;
    var current = data.display_name || '';
    var wrap = document.createElement('span');
    wrap.className = 'rename-wrap';
    wrap.innerHTML = '<input type="text" class="rename-input" maxlength="120" value="' +
      escapeAttr(current) + '" aria-label="重命名任务（回车保存，ESC 取消）">' +
      '<button type="button" class="btn-secondary js-rename-save">保存</button>' +
      '<button type="button" class="btn-secondary js-rename-cancel">取消</button>';
    h1.innerHTML = '任务 <span class="num">#' + data.task_id + '</span> ';
    h1.appendChild(wrap);
    var input = wrap.querySelector('.rename-input');
    var settled = false;
    input.focus();
    input.select();
    function finish(mode) {
      if (settled) return;
      settled = true;
      renameActive = false; /* 先清编辑标记，render 才能重绘（保存/取消共用） */
      if (mode === 'cancel') { render(lastDetail); return; }
      saveDetailRename(data.task_id, input.value, current);
    }
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { e.preventDefault(); finish('save'); }
      else if (e.key === 'Escape') { finish('cancel'); }
    });
    input.addEventListener('blur', function (e) {
      if (e.relatedTarget && wrap.contains(e.relatedTarget)) return;
      finish('save');
    });
    wrap.querySelector('.js-rename-save').addEventListener('click', function () { finish('save'); });
    wrap.querySelector('.js-rename-cancel').addEventListener('click', function () { finish('cancel'); });
  }

  function saveDetailRename(id, value, original) {
    var v = String(value == null ? '' : value).trim();
    if (v === original) { render(lastDetail); return; } /* 无变化 = 直接还原（不发请求） */
    sendJson('api/v1/tasks/' + id, 'PATCH', { display_name: v }).then(function (resp) {
      if (resp.__httpStatus !== 200) {
        mnToast('重命名失败：' + (resp.message || ('HTTP ' + resp.__httpStatus)));
        render(lastDetail); /* 失败还原（K-80：以服务端为准，本地未动） */
        return;
      }
      /* K-80：PATCH 成功后回读详情重绘整卡（标题/导出文案同步新名） */
      getJson('api/v1/tasks/' + id).then(function (detail) {
        if (detail && detail.__httpStatus === 200) {
          render(detail);
        } else {
          render(lastDetail);
        }
        mnToast('已重命名');
      }, function () {
        render(lastDetail); /* 回读失败保持现值（已落库） */
        mnToast('已重命名');
      });
    }, function () {
      mnToast('重命名失败：服务暂时不可用');
      render(lastDetail);
    });
  }

  function bindDetailRename(data) {
    var btn = document.getElementById('renameBtn');
    if (!btn) return;
    btn.addEventListener('click', function () { startDetailRename(data); });
  }

  /* D-072 语义：null = AI 未启用或生成失败；[] = 确实没有内容。两者文案必须区分 */
  function nullHint() {
    return '<p class="hint">AI 未启用或本次未生成，暂无内容。</p>';
  }

  /* T4.15c：区分"没识别到语音"与"AI 没跑成"两种真实原因——
     transcript===''（静音/纯音乐）时优先显示无语音文案，避免误导用户以为 AI 坏了（D-048：空转写仍是 DONE） */
  function noSpeechHint(text) {
    return '<p class="hint">' + text + '</p>';
  }
  var NO_SPEECH_SUMMARY = '这段音频未识别到语音（可能是纯音乐、静音或无人声），所以没有摘要、关键词和待办。';
  var NO_SPEECH_TODOS = '这段音频未识别到语音，没有待办。';

  /* T4.23（D-121）：摘要依据——逐摘要句在原文里按连续 2–3 句窗口找依据（口径复用 mnGroundSummaryWindow）；
     T4.120：三档文案抽常量——摘要常是跨句压缩改写，0 命中是正常现象，话术不再用待办那套「直接依据」措辞；
     待办依据（todo-ground）句短常直接抄原文、口径不同，保持原样不动。绝不声称是模型给出的依据 */
  var SUMMARY_GROUND_TITLE = '摘要依据 · 逐句对齐 '; /* 后接 'k/N' */
  var SUMMARY_GROUND_MISS  = '改写表述，未逐句对上原文';
  var SUMMARY_GROUND_ZERO  = '摘要经压缩改写，未逐句对上原文；可点右栏关键词核查原文。';
  function summaryGroundHtml(data) {
    if (!data.summary || transcript === '') return '';
    var grounds = mnGroundSummaryWindow(data.summary, transcript);
    if (!grounds.length) return '';
    var hitCount = 0;
    var rows = grounds.map(function (g) {
      var n = g.sumIndex + 1;
      if (!g.hit) {
        return '<li>第 ' + n + ' 句 · <span class="ground-miss">' + SUMMARY_GROUND_MISS + '</span></li>';
      }
      hitCount++;
      var frag = g.fragment.length > 60 ? g.fragment.slice(0, 60) + '…' : g.fragment;
      return '<li>第 ' + n + ' 句 ↔ 原文：<button type="button" class="ground-link" data-sent="' +
        g.sentIdx + '" title="定位到原文">「' + escapeHtml(frag) + '」</button></li>';
    }).join('');
    var title = '<div class="summary-ground-title">' + SUMMARY_GROUND_TITLE + hitCount + '/' +
      grounds.length + '（在原文中匹配到的句子，浏览器内重算）</div>';
    if (hitCount === 0) { /* 全未命中：不渲染逐句列表，只留标题 + 说明（K-297 话术诚实） */
      return '<div class="summary-ground">' + title + '<p class="hint">' + SUMMARY_GROUND_ZERO + '</p></div>';
    }
    return '<div class="summary-ground">' + title + '<ul>' + rows + '</ul></div>';
  }

  /* T4.15⑧：关键词 chip 可定位（命中有依据句才可点，点它跳到逐字稿高亮；未命中保持不可点）。
     T4.41：关键词独立成块（定稿稿骨架：右栏 待办/关键词/模板/转写口径/导出） */
  function keywordsHtml(data) {
    if (!data.keywords || !data.keywords.length) {
      return data.keywords ? '<div class="section"><h2>关键词</h2><p class="hint" style="margin:0">没有关键词。</p></div>' : '';
    }
    var html = '<div class="section"><h2>关键词</h2>';
    html += '<div class="chips">' + data.keywords.map(function (k) {
      var hit = transcript ? mnGroundKeyword(k, transcript) : null;
      return '<button type="button" class="chip ' + (hit ? 'linkable' : 'plain') + '"' +
        (hit ? ' data-keyword="' + escapeHtml(k) + '" title="定位到原文"' : ' disabled') + '>' +
        escapeHtml(k) + '</button>';
    }).join('') + '</div>' +
      '<p class="hint" style="margin:4px 0 0">点关键词可跳到逐字稿中匹配到的句子。</p>';
    return html + '</div>';
  }

  /* T4.41：转写口径（右栏 facts；全部取自详情已有字段，不造数据） */
  function factsHtml(data) {
    var segCount = Array.isArray(data.segments) ? data.segments.length : null;
    return '<div class="section"><h2>转写口径</h2><dl class="facts">' +
      '<dt>模板</dt><dd>' + escapeHtml(templateText(data.template)) + '</dd>' +
      '<dt>档位</dt><dd>' + escapeHtml(data.ai_tier ? (TIER_TEXT[data.ai_tier] || data.ai_tier) : '—') + '</dd>' +
      '<dt>分段</dt><dd>' + (segCount === null ? '—' : segCount) + '</dd>' +
      '<dt>字数</dt><dd>' + (transcript ? transcript.length : 0) + '</dd>' +
      '</dl></div>';
  }

  /* P2-C2：本任务模型与费用（模型创建后锁定；费用只读 usage_record 的写入时快照，不按现价重算） */
  function modelCostHtml(data) {
    var hasSelection = !!data.model_selection;
    var asrText = data.asr_model || '未记录';
    var llmText = data.llm_model
      ? data.llm_model
      : ((data.asr_model || hasSelection) ? '纯离线（抽取式，不调用 LLM）' : '未记录');
    var sourceText = '旧任务未记录（模型选型上线前创建）';
    var priceText = null;
    if (hasSelection) {
      var sourceMap = { user: '用户选择', preset: '预设', default: '默认配置' };
      var sel = data.model_selection;
      sourceText = (sourceMap[sel.source] || sel.source || '未记录') +
        (sel.preset_id ? '（' + sel.preset_id + '）' : '');
      var parts = [];
      if (sel.price_per_audio_hour !== null && sel.price_per_audio_hour !== undefined) {
        parts.push('转写 ¥' + sel.price_per_audio_hour + '/音频小时');
      }
      if (sel.price_in_per_m !== null && sel.price_in_per_m !== undefined) {
        parts.push('纪要入 ¥' + sel.price_in_per_m + '/百万 token');
      }
      if (sel.price_out_per_m !== null && sel.price_out_per_m !== undefined) {
        parts.push('出 ¥' + sel.price_out_per_m + '/百万 token');
      }
      if (parts.length) priceText = parts.join('；');
    }
    var costText;
    if (data.cost_state === 'settled' && data.cost_cny !== null && data.cost_cny !== undefined) {
      costText = '≈ ¥' + Number(data.cost_cny).toFixed(4) +
        (data.cost_estimated ? '（估算：含按公式折算的用量行）' : '（实际：按写入时单价快照）');
    } else {
      costText = '计费中（任务未完成或尚无用量记录）';
    }
    return '<div class="section" id="modelCostBox"><h2>本任务模型与费用</h2><dl class="facts">' +
      '<dt>转写模型</dt><dd>' + escapeHtml(asrText) + '</dd>' +
      '<dt>纪要模型</dt><dd>' + escapeHtml(llmText) + '</dd>' +
      '<dt>选型来源</dt><dd>' + escapeHtml(sourceText) + '</dd>' +
      (priceText ? '<dt>单价快照</dt><dd>' + escapeHtml(priceText) + '</dd>' : '') +
      '<dt>费用合计</dt><dd>' + escapeHtml(costText) + '</dd>' +
      '</dl><p class="hint" style="margin:8px 0 0">任务已锁定本次模型与价格快照；要改模型请新建任务。</p></div>';
  }

  function summaryHtml(data) {
    if (!data.summary) {
      return '<div class="section"><h2>摘要</h2>' +
        (transcript === '' ? noSpeechHint(NO_SPEECH_SUMMARY) : nullHint()) + '</div>';
    }
    return '<div class="section"><h2>摘要</h2>' +
      '<p class="drop" style="margin:0 0 8px">' + escapeHtml(data.summary) + '</p>' + summaryGroundHtml(data) + '</div>';
  }

  /* T4.17：音频要点（编号 + 加粗小标题 + ：说明）。null/空 = AI 未启用或本次未生成（历史任务同语义，D-109） */
  function keypointsHtml(data) {
    var html = '<div class="section"><h2>要点</h2>';
    if (!data.keypoints || !data.keypoints.length) {
      html += '<p class="hint" style="margin:0">AI 未启用或本次未生成，暂无要点。</p>';
    } else {
      html += '<ol class="keypoints">' + data.keypoints.map(function (kp) {
        return '<li><strong>' + escapeHtml(kp.title) + '</strong>：' + escapeHtml(kp.detail) + '</li>';
      }).join('') + '</ol>';
    }
    return html + '</div>';
  }

  /* P5-C6：候选行动项（B 产物，只展示；用户勾选并点「确认写入待办」后才写，未勾选不调用） */
  function agentCandidatesHtml(data) {
    var items = Array.isArray(data.agent_candidates) ? data.agent_candidates : [];
    if (!items.length) return '';
    var rows = items.map(function (item) {
      var meta = [];
      meta.push('负责人：' + todoOwnerText(item.who));
      meta.push('时间：' + (item.when || '未指定'));
      if (item.source_task_id) {
        meta.push('来自任务 #' + item.source_task_id);
      } else if (item.source_turn !== null && item.source_turn !== undefined && item.source_turn !== '') {
        meta.push('来源：第 ' + item.source_turn + ' 轮');
      }
      if (typeof item.confidence === 'number') {
        meta.push('置信度 ' + Math.round(item.confidence * 100) + '%');
      }
      return '<div class="todo-item">' +
        '<div class="todo-row">' +
        '<input type="checkbox" class="agent-cand-check" data-id="' + escapeAttr(item.agent_item_id) + '"' +
        ' aria-label="选择候选行动项">' +
        '<div class="todo-main">' +
        '<div class="todo-action-text">' + escapeHtml(item.what || '') + '</div>' +
        '<div class="todo-meta">' + escapeHtml(meta.join(' · ')) + '</div>' +
        '</div></div></div>';
    }).join('');
    return '<div class="section" id="agentCandidatesBox"><div class="section-head"><h2>候选行动项</h2>' +
      '<span class="hint" id="agentCandMsg" hidden></span></div>' +
      '<p class="hint" style="margin:0 0 8px">Agent 生成的建议，勾选后才会写入待办；不勾选不写入。</p>' +
      '<div class="agent-cand-list">' + rows + '</div>' +
      '<button type="button" class="btn-secondary" id="agentCandWriteBtn" style="margin-top:10px">确认写入待办</button>' +
      '</div>';
  }

  /* ===== P6-RELATED：相关材料（只读参考） =====
   * 数据来自 GET /api/v1/tasks/{id}/related?limit=3（同用户/同场景/已完成，最多 3 条）；
   * 只展示标题 / 摘要一行 / 更新时间，点击跳详情。没有 → 「暂无相关材料」；
   * 请求失败 → 如实说暂时无法加载，不编造。不自动复制待办、不写库、不调用 LLM。 */
  var relatedLoadedFor = null;

  function relatedHtml() {
    return '<div class="section" id="relatedSection">' +
      '<div class="section-head"><h2>相关材料</h2></div>' +
      '<div class="mn-related-list" id="relatedList">' +
      '<p class="hint mn-related-empty">加载中…</p></div>' +
      '</div>';
  }

  function relatedItemsHtml(items) {
    if (!Array.isArray(items) || !items.length) {
      return '<p class="hint mn-related-empty">暂无相关材料</p>';
    }
    return items.slice(0, 3).map(function (item) {
      var title = item.display_title || ('任务 ' + item.task_id);
      var updated = item.updated_at ? '更新于 ' + fmtDate(item.updated_at) : '';
      return '<a class="mn-related-item" href="task.html?id=' + encodeURIComponent(item.task_id) + '">' +
        '<span class="mn-related-title">' + escapeHtml(title) + '</span>' +
        (item.summary_head
          ? '<span class="mn-related-summary">' + escapeHtml(item.summary_head) + '</span>' : '') +
        (updated ? '<span class="mn-related-meta">' + escapeHtml(updated) + '</span>' : '') +
        '</a>';
    }).join('');
  }

  function loadRelated(taskId) {
    if (relatedLoadedFor === taskId) return; /* 同一任务只请求一次（DONE 后不再轮询） */
    relatedLoadedFor = taskId;
    var box = document.getElementById('relatedList');
    if (!box) return;
    apiFetch('api/v1/tasks/' + taskId + '/related?limit=3').then(function (resp) {
      if (!resp.ok) throw new Error('HTTP ' + resp.status);
      return resp.json();
    }).then(function (items) {
      var el = document.getElementById('relatedList');
      if (el) el.innerHTML = relatedItemsHtml(items);
    }).catch(function () {
      var el = document.getElementById('relatedList');
      if (el) el.innerHTML = '<p class="hint mn-related-empty">相关材料暂时无法加载</p>';
    });
  }

  /* T4.15⑨：待办可勾选（PATCH）/ 可删除（DELETE）/ 依据定位⑧；D-104 口径：匹配不到就写未命中话术（待办措辞保持 T4.120 改动前原样，与摘要依据口径不同） */
  function todosHtml(data) {
    var html = '<div class="section"><div class="section-head"><h2>待办</h2>' +
      '<span class="hint" id="todoMsg" hidden></span></div><div id="todoList">';
    if (data.todos === null || data.todos === undefined) {
      html += transcript === '' ? noSpeechHint(NO_SPEECH_TODOS) : nullHint();
    } else if (!data.todos.length) {
      html += '<p class="hint" style="margin:0">本段内容没有待办事项。</p>';
    }
    return html + '</div></div>';
  }

  /* T4.18：转写优先用 AI 标点文本（transcript_punctuated），一句一行；无标点回退原始转写（旧渲染口径）。
     展示文本 = mnSplitSentences(transcript)，定位/复制/依据都以它为准（normalize+bigram 口径不变） */
  function transcriptHtml(data) {
    var html = '<div class="section"><div class="section-head"><h2>转写</h2>' +
      '<span class="batch-actions"><button type="button" class="btn-secondary" id="copyTranscriptBtn">复制全文</button>' +
      '<span class="copied-text" id="copiedHint" hidden>已复制</span></span></div>';
    if (data.transcript === '') {
      html += '<p class="empty-tip">未识别到语音内容：这段音频里没有可识别的人声（可能是纯音乐、静音或无人声）。</p>';
    } else {
      var sents = mnSplitSentences(transcript);
      displayText = sents.join('\n');
      html += '<div class="transcript">' + sents.map(function (s, i) {
        return '<span class="sent-target" data-sent="' + i + '">' + escapeHtml(s) + '</span>';
      }).join('\n') + '</div>';
    }
    return html + '</div>';
  }

  /* T4.18：导出勾选（摘要/关键词/要点/转写/待办 + 全选）。默认不含待办（观察期，D-109）；至少勾 1 项才能下载 */
  var EXPORT_SECTIONS = [
    { key: 'summary', label: '摘要' },
    { key: 'keywords', label: '关键词' },
    { key: 'keypoints', label: '要点' },
    { key: 'transcript', label: '转写' },
    { key: 'todos', label: '待办' }
  ];
  var exportSel = { summary: true, keywords: true, keypoints: true, transcript: true, todos: false };

  function exportHtml(data) {
    var boxes = EXPORT_SECTIONS.map(function (s) {
      return '<label class="export-opt"><input type="checkbox" class="export-check" data-key="' + s.key + '"' +
        (exportSel[s.key] ? ' checked' : '') + '> ' + s.label + '</label>';
    }).join('');
    return '<div class="section"><h2>导出</h2>' +
      '<div class="export-opts">' + boxes +
      '<button type="button" class="btn-secondary export-all" id="exportAllBtn">全选</button></div>' +
      '<button type="button" class="btn-secondary" id="exportBtn">下载 Markdown</button>' +
      '<p class="hint" id="exportMsg" style="margin-top:8px">当前模板：' + escapeHtml(templateText(data.template)) +
        '。至少勾选一项；默认不含待办（观察期）。导出内容为 Markdown 纪要文件。</p></div>';
  }

  /* T4.21（D-115）：详情页删除入口（二次确认文案含"不可恢复/配额不退还"；成功跳回列表） */
  function deleteHtml(data) {
    return '<div class="section"><h2>删除</h2>' +
      '<button type="button" class="btn-danger" id="deleteTaskBtn">删除此任务</button>' +
      '<p class="hint" id="deleteMsg" style="margin-top:8px">删除后不可恢复，已用配额不退还。进行中（排队/转写/重试）的任务不能删除。</p></div>';
  }

  /* T4.29（D-137）：标签与收藏——GET /meta 取初值，PATCH 更新（labels <=10 个 1-20 字去重、favorite 布尔）；
     详情 14 键不动，meta 走独立端点 */
  var meta = { labels: [], favorite: false };

  function metaHtml() {
    return '<div class="section"><h2>标签与收藏</h2>' +
      '<p style="margin:0 0 8px"><button type="button" class="btn-secondary" id="favToggleBtn"></button>' +
      '<span id="metaMsg" class="hint" style="margin-left:8px"></span></p>' +
      '<div id="labelChips"></div>' +
      '<div class="tpl-pick"><input type="text" id="labelInput" maxlength="20" ' +
      'placeholder="添加标签（1-20 字）" aria-label="新标签">' +
      '<button type="button" class="btn-secondary" id="labelAddBtn">添加</button></div></div>';
  }

  function renderMeta() {
    document.getElementById('favToggleBtn').textContent =
      meta.favorite ? '★ 已收藏（点击取消）' : '☆ 收藏';
    var chips = document.getElementById('labelChips');
    chips.innerHTML = meta.labels.length
      ? meta.labels.map(function (l) {
          return '<span class="chip plain">' + escapeHtml(l) +
            '<button type="button" class="chip-x" data-label="' + escapeHtml(l) +
            '" aria-label="删除标签"> ×</button></span>';
        }).join('')
      : '<p class="hint" style="margin:0">暂无标签。</p>';
    chips.querySelectorAll('.chip-x').forEach(function (x) {
      x.addEventListener('click', function () {
        var label = x.getAttribute('data-label');
        updateMeta({ labels: meta.labels.filter(function (l) { return l !== label; }) });
      });
    });
  }

  function updateMeta(patch) {
    var msg = document.getElementById('metaMsg');
    var addBtn = document.getElementById('labelAddBtn');
    var favBtn = document.getElementById('favToggleBtn');
    addBtn.disabled = true;
    favBtn.disabled = true;
    /* K-80：端点是 PATCH，postJson 写死 method:'POST' 会 405——必须 sendJson 指定方法 */
    sendJson('api/v1/tasks/' + id + '/meta', 'PATCH', patch).then(function (resp) {
      addBtn.disabled = false;
      favBtn.disabled = false;
      if (resp.__httpStatus === 200) {
        meta = { labels: resp.labels || [], favorite: !!resp.favorite };
        renderMeta();
        msg.textContent = '已保存。';
      } else {
        msg.textContent = '保存失败（' + (resp.code || resp.__httpStatus) + '）：' + (resp.message || '未知错误');
      }
    }, function () {
      addBtn.disabled = false;
      favBtn.disabled = false;
      msg.textContent = '保存失败：服务暂时不可用。';
    });
  }

  function initMeta(data) {
    meta = { labels: [], favorite: false };
    renderMeta();
    getJson('api/v1/tasks/' + data.task_id + '/meta').then(function (resp) {
      if (resp.__httpStatus === 200) {
        meta = { labels: resp.labels || [], favorite: !!resp.favorite };
        renderMeta();
      }
    }, function () { /* meta 读取失败不打扰主内容 */ });
    document.getElementById('favToggleBtn').addEventListener('click', function () {
      updateMeta({ favorite: !meta.favorite });
    });
    document.getElementById('labelAddBtn').addEventListener('click', function () {
      var input = document.getElementById('labelInput');
      var value = input.value.trim();
      if (!value || meta.labels.indexOf(value) >= 0) { input.value = ''; return; }
      updateMeta({ labels: meta.labels.concat([value]) });
      input.value = '';
    });
  }

  /* T4.26（F-17）：换模板重跑——只用已存转写重跑结构化；二次确认覆盖语义，成功后整页刷新。
     P6 内容优先：重新生成只接受 5 个场景模板；content 任务（首次默认）当前值不在列表里，
     必须先选一个场景模板（占位项），不静默拿 meeting 顶替。 */
  var TEMPLATE_NAMES = { meeting: '会议', course: '课程', interview: '访谈', podcast: '播客', shortvideo: '短视频' };

  function restructureHtml(data) {
    var current = data.template && TEMPLATE_NAMES[data.template] ? data.template : '';
    var options = (current ? '' : '<option value="" selected>请选择要重新生成的模板</option>') +
      Object.keys(TEMPLATE_NAMES).map(function (k) {
        return '<option value="' + k + '"' + (k === current ? ' selected' : '') + '>' + TEMPLATE_NAMES[k] + '</option>';
      }).join('');
    return '<div class="section"><h2>选择模板重新生成</h2>' +
      '<div class="tpl-pick">' +
      '<label for="restructureTemplate">摘要模板</label>' +
      '<select id="restructureTemplate" aria-label="选择重新生成使用的模板">' + options + '</select>' +
      '<button type="button" class="btn-secondary" id="restructureBtn">重新生成</button></div>' +
      '<p class="hint" id="restructureMsg" style="margin-top:8px">只用已保存的转写重跑摘要/关键词/待办/要点：不重跑转写、不新建任务、不消耗配额；但会<b>覆盖</b>当前结果与模板。「内容总结」只用于首次生成，重新生成需选择会议/课程/访谈/播客/短视频之一。</p></div>';
  }

  function bindRestructure(data) {
    var btn = document.getElementById('restructureBtn');
    var sel = document.getElementById('restructureTemplate');
    var msg = document.getElementById('restructureMsg');
    if (!btn || !sel || !msg) return;
    btn.addEventListener('click', async function () {
      var template = sel.value;
      if (!template) {
        msg.textContent = '请先选择要重新生成的模板（会议/课程/访谈/播客/短视频）。';
        return;
      }
      /* T4.57：站内确认弹窗（共享 confirm.js）——焦点落「取消」，Esc/遮罩=取消 */
      if (!(await confirmDialog({
        title: '重新生成确认',
        desc: '按「' + TEMPLATE_NAMES[template] + '」模板重新生成？将覆盖当前摘要/关键词/待办/要点与模板（不重跑转写、不消耗配额）。',
        okText: '重新生成'
      }))) return;
      btn.disabled = true;
      msg.textContent = '重新生成中…（AI 调用可能需要一点时间）';
      postJson('api/v1/tasks/' + data.task_id + '/restructure', { template: template }).then(function (resp) {
        if (resp.__httpStatus === 200) {
          window.location.reload(); /* 成功后整页刷新：新摘要/关键词/待办/要点/模板全量可见 */
          return;
        }
        btn.disabled = false;
        msg.textContent = '重新生成失败（' + (resp.code || resp.__httpStatus) + '）：' +
          (resp.message || '未知错误') + '。原结果未被修改。';
      }, function () {
        btn.disabled = false;
        msg.textContent = '重新生成失败：服务暂时不可用，请稍后重试。';
      });
    });
  }

  /* ===== P6-UI：换角度（会议/课程/短视频/通用，4 选 1）=====
     复用既有 POST /api/v1/tasks/{id}/scene（body {scene}，202 后重读详情，不整页 reload 丢滚动位置）；
     失败/网络错误一律在 #sceneMsg 可见提示，不静默。 */
  function sceneChipHtml(scene, current) {
    return '<button type="button" class="chip scene-chip" data-scene="' + scene + '" aria-pressed="' +
      (scene === current) + '">' + SCENE_TEXT[scene] + '</button>';
  }

  function scenePickerHtml(data) {
    if (data.status !== 'DONE') return '';
    var current = data.scene || 'generic';
    return '<div class="section" id="sceneBox"><h2>换角度</h2>' +
      '<p class="hint" style="margin:8px 0 0">按另一种用途重看这份材料（会议 / 课程 / 短视频 / 通用）。' +
      '只重跑结构化，不重跑转写、不消耗配额；会覆盖当前摘要/要点等结果。</p>' +
      '<div class="chips" id="sceneChips" role="group" aria-label="换角度">' +
      SCENE_OPTIONS.map(function (k) { return sceneChipHtml(k, current); }).join('') + '</div>' +
      '<p class="hint" id="sceneMsg" style="margin-top:8px" hidden></p></div>';
  }

  /* 成功 202（后端同步重跑）后立即重读详情；极端竞态下按 1.5s 重试，最多 10 秒内收敛。 */
  function refreshDetail(taskId, expectedScene, attempt) {
    attempt = attempt || 0;
    return getJson('api/v1/tasks/' + taskId).then(function (detail) {
      if (detail.__httpStatus !== 200) return detail;
      render(detail);
      if (expectedScene && detail.scene !== expectedScene && attempt < 6) {
        setTimeout(function () { refreshDetail(taskId, expectedScene, attempt + 1); }, 1500);
      }
      return detail;
    });
  }

  function bindScenePicker(data) {
    var box = document.getElementById('sceneChips');
    if (!box) return;
    var msg = document.getElementById('sceneMsg');
    var current = data.scene || 'generic';
    function show(text, isError) {
      if (!msg) return;
      msg.textContent = text;
      msg.hidden = false;
      msg.classList.toggle('error-text', !!isError);
    }
    function setBusy(busy) {
      /* 只切换后端支持的 4 个场景胶囊；「需后端支持」的禁用胶囊永远保持禁用 */
      box.querySelectorAll('.scene-chip[data-scene]').forEach(function (chip) { chip.disabled = busy; });
    }
    box.querySelectorAll('.scene-chip').forEach(function (chip) {
      chip.addEventListener('click', function () {
        if (chip.disabled) return;
        var scene = chip.getAttribute('data-scene');
        if (scene === current) {
          show('当前已是「' + sceneText(scene) + '」角度。', false);
          return;
        }
        setBusy(true);
        show('正在按「' + sceneText(scene) + '」重新生成，请稍候…', false);
        postJson('api/v1/tasks/' + data.task_id + '/scene', { scene: scene }).then(function (resp) {
          if (resp.__httpStatus === 202) {
            closeV7Modal('scene'); /* v7：成功后关闭抽屉，详情重绘后按新角度展示 */
            refreshDetail(data.task_id, scene);
            return;
          }
          setBusy(false);
          if (resp.__httpStatus === 0) {
            show('换角度失败：服务暂时不可用，请稍后重试。', true);
            return;
          }
          show('换角度失败（' + (resp.code || resp.__httpStatus) + '）：' +
            (resp.message || '未知错误') + '。', true);
        }, function () {
          setBusy(false);
          show('换角度失败：服务暂时不可用，请稍后重试。', true);
        });
      });
    });
  }

  /* ===== P3-C3：按需自测题（点击 → loading + 防连点；成功就地渲染 3 题，失败显示后端 message） ===== */
  function bindQuiz(data) {
    var btn = document.getElementById('quizBtn');
    if (!btn || btn.disabled) return; /* 纯离线：禁用 + 固定提示，无点击 */
    btn.addEventListener('click', function () {
      if (btn.getAttribute('data-busy') === '1') return;
      btn.setAttribute('data-busy', '1');
      btn.disabled = true;
      btn.textContent = '生成中…';
      var msg = document.getElementById('quizMsg');
      if (msg) msg.textContent = 'AI 正在出题，可能需要十几秒…';
      postJson('api/v1/tasks/' + data.task_id + '/quiz', {}).then(function (resp) {
        if (resp.__httpStatus === 200 && resp.questions && resp.questions.length) {
          var next = Object.assign({}, data, { quiz: { questions: resp.questions } });
          var box = document.getElementById('quizBox');
          if (box) box.outerHTML = quizHtml(next);
          bindQuiz(next);
          var doneMsg = document.getElementById('quizMsg');
          if (doneMsg) doneMsg.textContent = '已生成 ' + resp.questions.length + ' 题。';
          return;
        }
        btn.disabled = false;
        btn.removeAttribute('data-busy');
        btn.textContent = quizQuestions(data).length ? '重新生成自测题' : '生成自测题';
        if (msg) msg.textContent = '生成失败（' + (resp.code || resp.__httpStatus) + '）：' +
          (resp.message || '未知错误') + '。';
      }, function () {
        btn.disabled = false;
        btn.removeAttribute('data-busy');
        btn.textContent = quizQuestions(data).length ? '重新生成自测题' : '生成自测题';
        if (msg) msg.textContent = '生成失败：服务暂时不可用，请稍后重试。';
      });
    });
  }

  /* T4.28（K-46）+ T4.113 生命周期：生成（token 明文只出现一次）+ 复制 + 链接列表
     （状态徽标/剩余有效期/访问次数/最近访问）+ 行内单条撤销（就地改本行，不整表重绘）+ 撤销全部。
     列表数据渲染一律 textContent（卡面禁止项 7）；share.html 匿名页保持只读无管理入口。 */
  function shareShortTime(iso) {
    var d = new Date(iso);
    if (isNaN(d.getTime())) return '';
    function p(n) { return n < 10 ? '0' + n : String(n); }
    return p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
  }

  function shareHtml(data) {
    return '<div class="section"><h2>分享</h2>' +
      '<button type="button" class="btn-secondary" id="shareCreateBtn">生成只读分享链接</button>' +
      '<div id="shareResult" hidden style="margin-top:8px">' +
      '<p style="margin:0 0 4px"><span class="num" id="shareUrl"></span></p>' +
      '<p style="margin:0"><button type="button" class="btn-secondary" id="shareCopyBtn">复制链接</button></p>' +
      '<p class="hint" id="shareMsg" style="margin:4px 0 0"></p></div>' +
      '<div id="shareList" class="share-list" style="margin-top:10px"></div>' +
      '<p style="margin-top:10px"><button type="button" class="btn-danger" id="shareRevokeAllBtn">撤销全部链接</button></p>' +
      '<p class="hint" style="margin-top:8px">拿到链接的人无需登录，只能只读查看这一条任务（摘要/关键词/待办/要点/转写），' +
      '不能编辑或删除；链接默认 7 天有效，撤销后立即失效。</p></div>';
  }

  function shareRow(item, taskId) {
    var row = document.createElement('div');
    row.className = 'share-row js-share-row';
    row.setAttribute('data-share-id', item.share_id);
    var badge = document.createElement('span');
    badge.className = 'badge js-share-status' + (item.status === 'active' ? ' done'
      : (item.status === 'expired' ? ' busy' : ''));
    badge.textContent = item.status === 'active' ? '有效' : (item.status === 'revoked' ? '已撤销' : '已过期');
    row.appendChild(badge);
    var meta = document.createElement('span');
    meta.className = 'js-share-meta';
    meta.textContent = shareMetaText(item);
    row.appendChild(meta);
    if (item.status === 'active') {
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'linkish js-share-revoke';
      btn.textContent = '撤销';
      btn.addEventListener('click', function () {
        var msg = document.getElementById('shareMsg');
        sendJson('api/v1/tasks/' + taskId + '/shares/' + item.share_id, 'DELETE').then(function (resp) {
          if (resp.__httpStatus !== 200) {
            msg.textContent = '撤销失败（' + (resp.code || resp.__httpStatus) + '）：' + (resp.message || '未知错误');
            return;
          }
          item.status = 'revoked'; /* 就地改本行：徽标/文案/按钮，不整表重绘（卡面 C4） */
          badge.className = 'badge js-share-status';
          badge.textContent = '已撤销';
          meta.textContent = shareMetaText(item);
          btn.remove();
          msg.textContent = '已撤销该链接，对方打开即 404。';
        }, function () {
          msg.textContent = '撤销失败：服务暂时不可用。';
        });
      });
      row.appendChild(btn);
    }
    return row;
  }

  function shareMetaText(item) {
    var parts = ['生成 ' + shareShortTime(item.created_at)];
    if (item.status === 'active') {
      var days = Math.ceil((new Date(item.expires_at).getTime() - Date.now()) / 86400000);
      parts.push(days > 0 ? '还剩 ' + days + ' 天' : '今天到期');
    } else if (item.status === 'expired') {
      parts.push('已过期');
    }
    parts.push('访问 ' + (item.view_count || 0) + ' 次');
    if (item.last_viewed_at) parts.push('最近访问 ' + shareShortTime(item.last_viewed_at));
    return parts.join(' · ');
  }

  function bindShare(data) {
    var createBtn = document.getElementById('shareCreateBtn');
    var result = document.getElementById('shareResult');
    var urlEl = document.getElementById('shareUrl');
    var msg = document.getElementById('shareMsg');
    var listEl = document.getElementById('shareList');
    var fullUrl = null;
    function loadList() {
      getJson('api/v1/tasks/' + data.task_id + '/shares').then(function (resp) {
        if (resp.__httpStatus !== 200 || !resp.items || !listEl) return;
        listEl.textContent = '';
        if (!resp.items.length) {
          var empty = document.createElement('p');
          empty.className = 'hint';
          empty.textContent = '还没有分享链接，点「生成只读分享链接」创建。';
          listEl.appendChild(empty);
          return;
        }
        resp.items.forEach(function (item) { listEl.appendChild(shareRow(item, data.task_id)); });
      }, function () { /* 列表拉取失败不打扰页面（主内容不受影响） */ });
    }
    loadList(); /* T4.113：打开详情即拉列表 */
    createBtn.addEventListener('click', function () {
      createBtn.disabled = true;
      postJson('api/v1/tasks/' + data.task_id + '/share', {}).then(function (resp) {
        createBtn.disabled = false;
        result.hidden = false;
        if (resp.__httpStatus === 200) {
          fullUrl = window.location.origin + resp.url;
          urlEl.textContent = fullUrl;
          /* T4.113：生成即自动复制，并重拉列表（新链接出现在列表顶部） */
          mnCopyText(fullUrl, function () {
            msg.textContent = '链接只显示这一次，已复制。';
          }, function () {
            msg.textContent = '链接只显示这一次，请立即复制保存。';
          });
          loadList();
        } else {
          msg.textContent = '生成失败（' + (resp.code || resp.__httpStatus) + '）：' + (resp.message || '未知错误');
        }
      }, function () {
        createBtn.disabled = false;
        result.hidden = false;
        msg.textContent = '生成失败：服务暂时不可用，请稍后重试。';
      });
    });
    document.getElementById('shareCopyBtn').addEventListener('click', function () {
      mnCopyText(fullUrl || '', function () { msg.textContent = '已复制链接。'; },
        function () { msg.textContent = '复制失败，请手动选择链接复制。'; });
    });
    document.getElementById('shareRevokeAllBtn').addEventListener('click', async function () {
      /* T4.57：站内确认弹窗（共享 confirm.js）——破坏性操作，焦点落「取消」 */
      if (!(await confirmDialog({
        title: '撤销分享确认',
        desc: '撤销该任务的全部分享链接？撤销后所有已分享出去的链接立即失效。',
        okText: '撤销'
      }))) return;
      sendJson('api/v1/tasks/' + data.task_id + '/share', 'DELETE').then(function (resp) {
        if (resp.__httpStatus === 200) {
          msg.textContent = '已撤销 ' + (resp.revoked || 0) + ' 条链接。';
          result.hidden = true;
          loadList(); /* T4.113：整批撤销后刷新列表（全部变已撤销） */
        } else {
          msg.textContent = '撤销失败（' + (resp.code || resp.__httpStatus) + '）：' + (resp.message || '未知错误');
        }
      }, function () { msg.textContent = '撤销失败：服务暂时不可用。'; });
    });
  }

  function bindDelete(data) {
    var btn = document.getElementById('deleteTaskBtn');
    var msgEl = document.getElementById('deleteMsg');
    btn.addEventListener('click', async function () {
      /* T4.57：站内确认弹窗（共享 confirm.js）——焦点落「取消」，Esc/遮罩=取消 */
      if (!(await confirmDialog({
        title: '删除确认',
        desc: '删除任务 #' + data.task_id + '？删除后不可恢复，已用配额不退还。',
        okText: '删除'
      }))) return;
      btn.disabled = true;
      sendJson('api/v1/tasks/' + data.task_id, 'DELETE').then(function (resp) {
        /* T4.58：sendJson 返回「已解析数据 + __httpStatus」，不是 Response——旧代码当 Response 用，
           删除后永不跳转还抛 TypeError（服务端其实已删，K-118） */
        if (resp.__httpStatus === 200) {
          window.location.href = 'tasks.html'; /* 删除成功跳回列表 */
          return;
        }
        btn.disabled = false;
        msgEl.textContent = '删除失败（' + (resp.code || resp.__httpStatus) + '）：' + (resp.message || '未知错误');
      }, function () {
        btn.disabled = false;
        msgEl.textContent = '删除失败：服务暂时不可用，请稍后重试。';
      });
    });
  }

  function selectedInclude() {
    return EXPORT_SECTIONS.filter(function (s) { return exportSel[s.key]; })
      .map(function (s) { return s.key; }).join(',');
  }

  function refreshExportBtn() {
    var btn = document.getElementById('exportBtn');
    if (!btn) return;
    btn.disabled = selectedInclude() === '';
  }

  function bindExport(data) {
    card.querySelectorAll('.export-check').forEach(function (box) {
      box.addEventListener('change', function () {
        exportSel[box.getAttribute('data-key')] = box.checked;
        refreshExportBtn();
      });
    });
    var allBtn = document.getElementById('exportAllBtn');
    allBtn.addEventListener('click', function () {
      card.querySelectorAll('.export-check').forEach(function (box) {
        box.checked = true;
        exportSel[box.getAttribute('data-key')] = true;
      });
      refreshExportBtn();
    });
    var btn = document.getElementById('exportBtn');
    var msgEl = document.getElementById('exportMsg');
    btn.disabled = selectedInclude() === '';
    btn.addEventListener('click', function () {
      var include = selectedInclude();
      if (!include) {
        msgEl.textContent = '至少勾选一项才能导出。';
        return;
      }
      btn.disabled = true;
      apiFetch('api/v1/tasks/' + data.task_id + '/export?format=md&include=' + encodeURIComponent(include)).then(function (resp) {
        if (resp.status !== 200) {
          return resp.json().then(function (err) {
            msgEl.textContent = '导出失败（' + (err.code || resp.status) + '）：' + (err.message || '未知错误');
            btn.disabled = false;
          }, function () {
            msgEl.textContent = '导出失败（HTTP ' + resp.status + '）';
            btn.disabled = false;
          });
        }
        return resp.text().then(function (text) {
          var blob = new Blob([text], { type: 'text/markdown;charset=utf-8' });
          var dlName = exportDownloadName(data); /* T4.43：优先展示名 */
          var a = document.createElement('a');
          a.href = URL.createObjectURL(blob);
          a.download = dlName;
          document.body.appendChild(a);
          a.click();
          a.remove();
          URL.revokeObjectURL(a.href);
          msgEl.textContent = '已开始下载 ' + dlName + '。';
          btn.disabled = false;
        });
      }, function () {
        msgEl.textContent = '导出失败：服务暂时不可用，请稍后重试。';
        btn.disabled = false;
      });
    });
  }

  /* escapeHtml/escapeAttr 已收敛到共享 escape.js（T4.59）；属性上下文一律 escapeAttr（含引号，同 tasks.html 口径） */

  /* ===== T4.112：排队可见——PENDING/RUNNING 文案带数字 =====
     /tasks/queue 快照缓存：plain fetch + Bearer（不走 apiFetch，401 静默不跳转）；
     任何异常保持上次缓存/初始 null → 回退现有文案，绝不出现空白或 undefined（K-250：只认 body，
     queue_depth=-1 / ahead=null 都算「拿不到数字」）。 */
  var queueInfo = null;
  function fetchQueueInfo() {
    var token = ''; try { token = mnGetToken() || ''; } catch (e) { token = ''; }
    return fetch('api/v1/tasks/queue', { headers: { 'Authorization': 'Bearer ' + token } })
      .then(function (resp) { return resp.ok ? resp.json() : null; })
      .then(function (data) {
        if (data && typeof data.queue_depth === 'number') { queueInfo = data; }
        return queueInfo;
      })
      .catch(function () { return null; });
  }
  function queueWaitText(seconds) {
    var minutes = Math.ceil(seconds / 60);
    return minutes <= 0 ? '不到 1 分钟' : ('约 ' + minutes + ' 分钟');
  }
  function myQueueItem(taskId) {
    var items = (queueInfo && queueInfo.items) || [];
    for (var i = 0; i < items.length; i++) {
      if (items[i] && items[i].task_id === taskId) return items[i];
    }
    return null;
  }
  function pendingHintText(data) {
    var q = myQueueItem(data.task_id);
    if (!q || typeof q.ahead !== 'number' || typeof q.est_wait_seconds !== 'number') {
      return '排队中，正在等待空闲的转写线程…（每 3 秒自动刷新）'; /* 拿不到数字：退回原文案 */
    }
    return '排队中，前面还有 ' + q.ahead + ' 个任务，预计'
      + (q.est_wait_seconds <= 0 ? '不到 1 分钟' : queueWaitText(q.est_wait_seconds))
      + '后开始…（每 3 秒自动刷新）';
  }
  function runningHintText(data) {
    /* T4.114：库里无 started_at（卡面 C2-A 降级路径），elapsed 只能从 created_at 起算——
       那包含排队等待，不许再冒充「已转写」，改为如实说「已等待（含排队）」；
       「预计还需」需要 started_at，降级路径不显示（卡面：取不到起点则不显示该句）。 */
    var submittedAt = data.created_at ? new Date(data.created_at).getTime() : NaN;
    if (!queueInfo || typeof queueInfo.avg_seconds !== 'number' || isNaN(submittedAt)) {
      return '转写中，请稍候…（每 3 秒自动刷新）'; /* 拿不到 avg/提交时刻：退回原文案 */
    }
    var usedMinutes = Math.max(0, Math.floor((Date.now() - submittedAt) / 60000));
    var estMinutes = Math.max(1, Math.round(queueInfo.avg_seconds / 60));
    return '转写中，已等待 ' + usedMinutes + ' 分钟（含排队），同类任务中位数约 ' + estMinutes + ' 分钟…（每 3 秒自动刷新）';
  }

  /* T4.115/C5：分段进度——仅 RUNNING 且 slice_total >= 2 时有值（后端口径），单片段不显示 */
  function sliceProgressHtml(data) {
    if (data.slice_total === null || data.slice_total === undefined || data.slice_total < 2) {
      return '';
    }
    var done = data.slice_done === null || data.slice_done === undefined ? 0 : data.slice_done;
    return '<p class="hint">已转写 ' + done + '/' + data.slice_total + ' 段（长音频已自动切片）…</p>';
  }

  /* ===== P6 v7：右侧 AI 总结 =====
   * 只用真实 summary + keypoints（+ course/shortvideo 已有的 scene_output）组织：
   * 01 核心结论 → 02… 编号小标题（加粗）→ 说明按分号拆成项目符号；不追加任何 AI 未生成的话。
   * 目录下拉由这些小标题生成；字号三档真改正文。 */
  function summarySections(data) {
    var secs = [];
    if (data.summary) {
      secs.push({
        title: '核心结论',
        plain: data.summary,
        html: '<p>' + escapeHtml(data.summary) + '</p>' + summaryGroundHtml(data)
      });
    }
    var kps = Array.isArray(data.keypoints) ? data.keypoints : [];
    kps.forEach(function (kp) {
      if (!kp) return;
      var title = typeof kp.title === 'string' && kp.title.trim() ? kp.title.trim() : '要点';
      var detail = typeof kp.detail === 'string' ? kp.detail.trim() : '';
      if (!detail) return;
      var parts = detail.split(/[；;]/).map(function (x) { return x.trim(); }).filter(function (x) { return !!x; });
      var html = parts.length > 1
        ? '<ul>' + parts.map(function (x) { return '<li>' + escapeHtml(x) + '</li>'; }).join('') + '</ul>'
        : '<p>' + escapeHtml(detail) + '</p>';
      secs.push({ title: title, plain: detail, html: html });
    });
    var defs = data.template === 'content' ? null : SCENE_SECTIONS[data.scene];
    var out = data.scene_output;
    if (defs && out && typeof out === 'object' && !Array.isArray(out)) {
      defs.forEach(function (def) {
        var value = out[def.key];
        if (def.key === 'one_line_summary') {
          if (typeof value !== 'string' || !value.trim()) return;
          secs.push({ title: def.label, plain: value.trim(), html: '<p>' + escapeHtml(value) + '</p>' });
          return;
        }
        if (!Array.isArray(value)) return;
        var items = value.filter(function (v) { return typeof v === 'string' && v.trim(); });
        if (!items.length) return;
        secs.push({
          title: def.label,
          plain: items.join('\n'),
          html: '<ul>' + items.map(function (v) { return '<li>' + escapeHtml(v) + '</li>'; }).join('') + '</ul>'
        });
      });
    }
    return secs;
  }

  function v7SummaryPaneHtml(data) {
    var secs = summarySections(data);
    if (!secs.length) {
      return '<div class="mn-v7-pane mn-v7-summary fs-m" id="summaryPane" role="tabpanel" aria-labelledby="v7TabSummary">' +
        (transcript === '' ? noSpeechHint(NO_SPEECH_SUMMARY) : nullHint()) + '</div>';
    }
    var html = '<div class="mn-v7-pane mn-v7-summary fs-m" id="summaryPane" role="tabpanel" aria-labelledby="v7TabSummary">';
    secs.forEach(function (s, i) {
      var num = i + 1 < 10 ? '0' + (i + 1) : String(i + 1);
      html += '<section id="v7sec' + i + '"><h3><span class="mn-v7-num">' + num + '</span><strong>' +
        escapeHtml(s.title) + '</strong></h3>' + s.html + '</section>';
    });
    /* 真实产出的关键词/待办/候选行动项收在总结 tab 底部：可操作、不伪造，也不占满页面 */
    html += keywordsHtml(data) + todosHtml(data) + agentCandidatesHtml(data) + relatedHtml();
    return html + '</div>';
  }

  function v7OriginPaneHtml(data) {
    var evidenceRowsCount = evidenceRows(data).length;
    return '<div class="mn-v7-pane mn-v7-origin-tab" id="originPane" role="tabpanel" aria-labelledby="v7TabOrigin" hidden>' +
      transcriptHtml(data) +
      (evidenceRowsCount
        ? '<details class="mn-v7-fold"><summary>原文证据（' + evidenceRowsCount + ' 条）</summary>' + evidenceHtml(data) + '</details>'
        : '') +
      (player.segs
        ? '<details class="mn-v7-fold"><summary>逐句播放与说话人标注</summary>' + playerSegListHtml() + '</details>'
        : '') +
      '</div>';
  }

  function v7RightCardHtml(data) {
    var secs = summarySections(data);
    var toc = secs.map(function (s, i) {
      return '<option value="v7sec' + i + '">' + (i + 1) + '. ' + escapeHtml(s.title) + '</option>';
    }).join('');
    return '<div class="mn-v7-card mn-v7-summary-card" id="v7Right">' +
      '<div class="mn-v7-right-head">' +
      '<div class="mn-v7-tabs" role="tablist">' +
      '<button type="button" class="mn-v7-tab" role="tab" aria-selected="true" data-v7tab="summary" id="v7TabSummary" aria-controls="summaryPane">AI 总结</button>' +
      '<button type="button" class="mn-v7-tab" role="tab" aria-selected="false" data-v7tab="origin" id="v7TabOrigin" aria-controls="originPane">原文</button>' +
      '</div>' +
      (secs.length
        ? '<select class="mn-v7-toc" id="summaryToc" aria-label="总结目录"><option value="">目录</option>' + toc + '</select>'
        : '') +
      '</div>' +
      v7SummaryPaneHtml(data) +
      v7OriginPaneHtml(data) +
      '</div>';
  }

  /* 「更多」弹层：把不再平铺的次要功能收进来，原 id/事件/失败提示全部保留。 */
  function v7MoreSheetHtml(data) {
    var panes = [
      ['export', exportHtml(data)],
      ['share', shareHtml(data)],
      ['meta', metaHtml()],
      ['restructure', restructureHtml(data)],
      ['quiz', quizHtml(data)],
      ['cost', modelCostHtml(data)],
      ['facts', factsHtml(data)],
      ['delete', deleteHtml(data)]
    ];
    return '<div class="mn-v7-modal" id="moreSheet" hidden>' +
      '<div class="mn-v7-modal-mask" data-v7close="more"></div>' +
      '<div class="mn-v7-sheet-panel" role="dialog" aria-modal="true" aria-labelledby="moreSheetTitle">' +
      '<header class="mn-v7-sheet-head"><h2 id="moreSheetTitle">更多</h2>' +
      '<button type="button" class="mn-v7-sheet-close" id="moreSheetClose" aria-label="关闭更多面板">×</button></header>' +
      '<div class="mn-v7-sheet-body">' +
      panes.map(function (p, i) {
        return '<div class="mn-v7-sheet-pane" data-pane="' + p[0] + '"' + (i === 0 ? '' : ' hidden') + '>' + p[1] + '</div>';
      }).join('') +
      '</div></div></div>';
  }

  /* 换角度抽屉：内置场景/我的场景 + 搜索 + 14 个胶囊。
   * 后端当前只支持 会议/课程/短视频/通用 —— 只有这 4 个可点，其余明确标「需后端支持」并禁用。 */
  var V7_SCENES = [
    { key: 'meeting', label: '会议', supported: true },
    { key: 'course', label: '课程', supported: true },
    { key: 'shortvideo', label: '短视频', supported: true },
    { key: 'generic', label: '通用', supported: true },
    { key: 'interview', label: '访谈', supported: false },
    { key: 'podcast', label: '播客', supported: false },
    { key: 'sales', label: '销售复盘', supported: false },
    { key: 'client', label: '客户沟通', supported: false },
    { key: 'interview_review', label: '面试复盘', supported: false },
    { key: 'training', label: '培训', supported: false },
    { key: 'live', label: '直播', supported: false },
    { key: 'reading', label: '读书笔记', supported: false },
    { key: 'project_review', label: '项目复盘', supported: false },
    { key: 'idea', label: '灵感记录', supported: false }
  ];

  function v7SceneDrawerHtml(data) {
    var current = data.scene || 'generic';
    var chips = V7_SCENES.map(function (s) {
      if (s.supported) return sceneChipHtml(s.key, current);
      return '<button type="button" class="scene-chip is-off" disabled title="需后端支持">' +
        escapeHtml(s.label) + '<span class="mn-v7-need">需后端支持</span></button>';
    }).join('');
    return '<div class="mn-v7-modal" id="sceneDrawer" hidden>' +
      '<div class="mn-v7-modal-mask" data-v7close="scene"></div>' +
      '<div class="mn-v7-sheet-panel mn-v7-scene-panel" role="dialog" aria-modal="true" aria-labelledby="sceneDrawerTitle">' +
      '<header class="mn-v7-sheet-head"><h2 id="sceneDrawerTitle">换角度总结</h2>' +
      '<button type="button" class="mn-v7-sheet-close" id="sceneDrawerClose" aria-label="关闭换角度面板">×</button></header>' +
      '<div class="mn-v7-sheet-body">' +
      '<div class="mn-v7-scene-tabs">' +
      '<button type="button" class="mn-v7-scene-tab on" id="sceneTabBuiltin">内置场景</button>' +
      '<button type="button" class="mn-v7-scene-tab" id="sceneTabMine" disabled title="自定义场景需要后端支持，当前不可用">我的场景</button>' +
      '</div>' +
      '<div class="mn-v7-scene-search"><input type="search" id="sceneSearch" placeholder="搜索场景（如 会议 / 课程）" aria-label="搜索场景"></div>' +
      '<p class="mn-v7-scene-note">按另一种用途重看这份材料。只重跑结构化，不重跑转写、不消耗配额；会覆盖当前摘要/要点等结果。</p>' +
      '<div class="chips mn-v7-scene-chips" id="sceneChips" role="group" aria-label="换角度">' + chips + '</div>' +
      '<p class="mn-v7-scene-note">当前后端只支持 会议 / 课程 / 短视频 / 通用；其余场景需后端支持，暂不可点击。「我的场景」为自定义提示词，当前同样不可用。</p>' +
      '<p class="hint mn-v7-scene-msg" id="sceneMineMsg" hidden>「我的场景」需要后端支持自定义提示词，当前不可用。</p>' +
      '<p class="hint mn-v7-scene-msg" id="sceneMsg" hidden></p>' +
      '</div></div></div>';
  }

  function v7ToolbarHtml() {
    return '<div class="mn-v7-toolbar" id="v7Toolbar">' +
      '<div class="mn-v7-font" role="group" aria-label="总结字号">字号' +
      '<button type="button" data-font="s" aria-pressed="false">小</button>' +
      '<button type="button" data-font="m" aria-pressed="true">中</button>' +
      '<button type="button" data-font="l" aria-pressed="false">大</button></div>' +
      '<button type="button" class="mn-v7-tool" id="v7EditBtn">编辑</button>' +
      '<button type="button" class="mn-v7-tool primary" id="v7SceneBtn">换角度总结</button>' +
      '<button type="button" class="mn-v7-tool" id="v7AskBtn" aria-disabled="true" title="追问需要 Agent 接入，当前不可用">追问</button>' +
      '<button type="button" class="mn-v7-tool" id="v7CopyBtn">复制</button>' +
      '</div>';
  }

  function v7BodyHtml(data) {
    player.segs = null;
    var media = playerMediaHtml(data);
    var left = '<section class="mn-v7-left" aria-label="媒体与原文">' + media + originCardHtml(data) + '</section>';
    var right = '<section class="mn-v7-right" aria-label="AI 总结与原文">' + v7RightCardHtml(data) + '</section>';
    return '<div class="mn-v7">' +
      '<div class="mn-v7-cols" id="v7Cols">' + left + right + '</div>' +
      v7ToolbarHtml() +
      '</div>' +
      v7MoreSheetHtml(data) +
      v7SceneDrawerHtml(data);
  }

  /* 右侧 tab 切换；跳到原文句子前必须先切到「原文」，否则隐藏元素滚不动。 */
  function switchV7Tab(name) {
    var sum = document.getElementById('summaryPane');
    var org = document.getElementById('originPane');
    if (!sum || !org) return;
    var isSum = name !== 'origin';
    sum.hidden = !isSum;
    org.hidden = isSum;
    document.querySelectorAll('.mn-v7-tab').forEach(function (b) {
      var on = (b.getAttribute('data-v7tab') === 'origin') ? !isSum : isSum;
      b.setAttribute('aria-selected', on ? 'true' : 'false');
    });
    var toc = document.getElementById('summaryToc');
    if (toc) toc.hidden = !isSum;
  }

  function openV7Modal(which) {
    var el = document.getElementById(which === 'more' ? 'moreSheet' : 'sceneDrawer');
    if (!el) return;
    el.hidden = false;
    document.body.style.overflow = 'hidden';
    var close = document.getElementById(which === 'more' ? 'moreSheetClose' : 'sceneDrawerClose');
    if (close) close.focus();
  }

  function closeV7Modal(which) {
    var el = document.getElementById(which === 'more' ? 'moreSheet' : 'sceneDrawer');
    if (el && !el.hidden) {
      el.hidden = true;
      document.body.style.overflow = '';
    }
  }

  function openMoreSheet(key) {
    var sheet = document.getElementById('moreSheet');
    if (!sheet) return;
    var titles = { export: '导出', share: '分享', meta: '标签与收藏', restructure: '选择模板重新生成', quiz: '自测题', cost: '模型与费用', facts: '转写口径', delete: '删除任务' };
    var title = document.getElementById('moreSheetTitle');
    if (title) title.textContent = titles[key] || '更多';
    sheet.querySelectorAll('.mn-v7-sheet-pane').forEach(function (p) {
      p.hidden = p.getAttribute('data-pane') !== key;
    });
    openV7Modal('more');
  }

  /* 桌面用视口高度算两栏高度，保证左右各自内滚、页面不整体滚；≤1080 交给 CSS 单列堆叠。 */
  function fitV7() {
    var cols = document.getElementById('v7Cols');
    if (!cols || !document.body.contains(cols)) return;
    if (!window.matchMedia('(min-width: 1081px)').matches) { cols.style.height = ''; return; }
    var rect = cols.getBoundingClientRect();
    var scrollTop = window.pageYOffset || document.documentElement.scrollTop || 0;
    var absTop = rect.top + scrollTop;
    var toolbar = document.getElementById('v7Toolbar');
    var toolbarH = toolbar ? toolbar.getBoundingClientRect().height : 0;
    var avail = window.innerHeight - absTop - toolbarH - 30;
    var h = Math.max(360, Math.round(avail));
    cols.style.height = h + 'px';
    /* 主区底部 padding 等叠加可能多出几像素：再校正一次，保证桌面不出现整页滚动条 */
    var overflow = document.documentElement.scrollHeight - window.innerHeight;
    if (overflow > 0) {
      cols.style.height = Math.max(360, h - overflow - 2) + 'px';
    }
  }

  function applySummaryFont(level) {
    var pane = document.getElementById('summaryPane');
    if (!pane) return;
    pane.classList.remove('fs-s', 'fs-m', 'fs-l');
    pane.classList.add('fs-' + level);
    document.querySelectorAll('.mn-v7-font button').forEach(function (b) {
      b.setAttribute('aria-pressed', b.getAttribute('data-font') === level ? 'true' : 'false');
    });
    try { localStorage.setItem('mn_detail_font', level); } catch (e) { /* 隐私模式忽略 */ }
  }

  function v7SummaryPlainText(data) {
    var lines = ['AI 总结'];
    var secs = summarySections(data);
    secs.forEach(function (s, i) {
      lines.push('');
      lines.push((i + 1) + '. ' + s.title);
      (s.plain || '').split('\n').forEach(function (line) { if (line.trim()) lines.push(line); });
    });
    return lines.join('\n');
  }

  function bindV7(data) {
    /* P6 内容优先：独立可见入口 → 打开「更多」弹层里的 restructure 面板（复用原接口与二次确认） */
    var restructureEntry = document.getElementById('restructureEntryBtn');
    if (restructureEntry) {
      restructureEntry.addEventListener('click', function () { openMoreSheet('restructure'); });
    }
    var moreBtn = document.getElementById('moreBtn');
    var moreMenu = document.getElementById('moreMenu');
    if (moreBtn && moreMenu) {
      moreBtn.addEventListener('click', function (e) {
        e.stopPropagation();
        moreMenu.hidden = !moreMenu.hidden;
        moreBtn.setAttribute('aria-expanded', moreMenu.hidden ? 'false' : 'true');
      });
      moreMenu.querySelectorAll('button[data-sheet]').forEach(function (b) {
        b.addEventListener('click', function () {
          moreMenu.hidden = true;
          moreBtn.setAttribute('aria-expanded', 'false');
          openMoreSheet(b.getAttribute('data-sheet'));
        });
      });
    }

    document.querySelectorAll('.mn-v7-tab').forEach(function (tab) {
      tab.addEventListener('click', function () { switchV7Tab(tab.getAttribute('data-v7tab')); });
    });
    var openOrigin = document.getElementById('openOriginTab');
    if (openOrigin) {
      openOrigin.addEventListener('click', function () {
        switchV7Tab('origin');
        if (window.matchMedia('(max-width: 1080px)').matches) {
          var right = document.getElementById('v7Right');
          if (right) right.scrollIntoView({ behavior: 'smooth', block: 'start' });
        }
      });
    }

    var toc = document.getElementById('summaryToc');
    if (toc) {
      toc.addEventListener('change', function () {
        var pane = document.getElementById('summaryPane');
        var el = toc.value ? document.getElementById(toc.value) : null;
        if (pane && el) {
          var top = el.getBoundingClientRect().top - pane.getBoundingClientRect().top + pane.scrollTop - 8;
          pane.scrollTo({ top: Math.max(0, top), behavior: 'smooth' });
        }
        toc.value = '';
      });
    }

    var fontLevel = 'm';
    try {
      var saved = localStorage.getItem('mn_detail_font');
      if (saved === 's' || saved === 'l') fontLevel = saved;
    } catch (e) { /* 忽略 */ }
    document.querySelectorAll('.mn-v7-font button').forEach(function (b) {
      b.addEventListener('click', function () { applySummaryFont(b.getAttribute('data-font')); });
    });
    applySummaryFont(fontLevel);

    var editBtn = document.getElementById('v7EditBtn');
    if (editBtn) editBtn.addEventListener('click', function () { startDetailRename(lastDetail || data); });

    var copyBtn = document.getElementById('v7CopyBtn');
    if (copyBtn) {
      copyBtn.addEventListener('click', function () {
        mnCopyText(v7SummaryPlainText(lastDetail || data), function () {
          mnToast('已复制总结');
        }, function () {
          mnToast('复制失败，请手动选择文本');
        });
      });
    }

    var askBtn = document.getElementById('v7AskBtn');
    if (askBtn) {
      askBtn.addEventListener('click', function () {
        mnToast('追问需要 Agent 接入，当前入口不可用（Agent 仍是原型）。');
      });
    }

    var sceneBtn = document.getElementById('v7SceneBtn');
    if (sceneBtn) sceneBtn.addEventListener('click', function () { openV7Modal('scene'); });
    var sceneClose = document.getElementById('sceneDrawerClose');
    if (sceneClose) sceneClose.addEventListener('click', function () { closeV7Modal('scene'); });
    var moreClose = document.getElementById('moreSheetClose');
    if (moreClose) moreClose.addEventListener('click', function () { closeV7Modal('more'); });
    document.querySelectorAll('[data-v7close]').forEach(function (mask) {
      mask.addEventListener('click', function () { closeV7Modal(mask.getAttribute('data-v7close')); });
    });

    var search = document.getElementById('sceneSearch');
    if (search) {
      search.addEventListener('input', function () {
        var q = search.value.trim().toLowerCase();
        document.querySelectorAll('#sceneChips .scene-chip').forEach(function (chip) {
          var hit = !q || chip.textContent.toLowerCase().indexOf(q) >= 0;
          chip.classList.toggle('hidden', !hit);
        });
      });
    }
    var mineTab = document.getElementById('sceneTabMine');
    if (mineTab) {
      mineTab.addEventListener('click', function () {
        var msg = document.getElementById('sceneMineMsg');
        if (msg) msg.hidden = false;
      });
    }

    bindScenePicker(data);
    loadRelated(data.task_id); /* P6-RELATED：AI 总结下方「相关材料」只读卡 */

    fitV7();
    if (!bindV7._global) {
      bindV7._global = true;
      document.addEventListener('click', function (e) {
        var menu = document.getElementById('moreMenu');
        var btn = document.getElementById('moreBtn');
        if (menu && !menu.hidden && btn && !btn.parentNode.contains(e.target)) {
          menu.hidden = true;
          btn.setAttribute('aria-expanded', 'false');
        }
      });
      document.addEventListener('keydown', function (e) {
        if (e.key !== 'Escape') return;
        var scene = document.getElementById('sceneDrawer');
        var sheet = document.getElementById('moreSheet');
        var menu = document.getElementById('moreMenu');
        if (scene && !scene.hidden) { closeV7Modal('scene'); return; }
        if (sheet && !sheet.hidden) { closeV7Modal('more'); return; }
        if (menu && !menu.hidden) {
          menu.hidden = true;
          var btn = document.getElementById('moreBtn');
          if (btn) btn.setAttribute('aria-expanded', 'false');
        }
      });
      window.addEventListener('resize', fitV7);
    }
  }

  function render(data) {
    lastDetail = data;
    if (renameActive) return false; /* T4.43：改名编辑中轮询不重绘（finish 先清 renameActive 再 render） */
    if (data.__httpStatus === 404) {
      card.innerHTML = '<h1>任务不存在</h1>' +
        '<p class="hint">任务 #' + escapeHtml(id) + ' 不存在或不可见（404 TASK_NOT_FOUND）。' +
        '请从<a href="tasks.html">任务列表</a>进入。</p>';
      return true;
    }
    if (data.__httpStatus === 0) {
      card.innerHTML = '<h1>服务暂时不可用</h1><p class="hint">正在自动重试…</p>';
      return false; /* 网络抖动继续轮询 */
    }
    var status = data.status;
    /* T4.18：展示/定位统一用标点文本（无则原始转写）；空转写仍以 data.transcript 为准判无语音 */
    transcript = data.transcript_punctuated || data.transcript || '';
    var head = headHtml(data);
    var body = '';
    if (status === 'PENDING') {
      body = '<div class="section"><p class="hint js-queue-hint">' + pendingHintText(data) + '</p>' +
        '<div class="skeleton skeleton-block" style="width:100%"></div></div>';
    } else if (status === 'RUNNING') {
      body = '<div class="section"><p class="hint js-queue-hint">' + runningHintText(data) + '</p>' +
        sliceProgressHtml(data) +
        '<div class="skeleton skeleton-block" style="width:100%"></div>' +
        '<div class="skeleton skeleton-block" style="width:92%"></div></div>';
    } else if (status === 'RETRYING') {
      /* T4.95：结构化原因/建议/已尝试前置（原「原因：」行并入 failureHtml，避免重复展示） */
      body = failureHtml(data) +
        '<div class="section"><p class="error-text">转写遇到问题，正在自动重试，请稍候（每 3 秒自动刷新）。</p>' +
        '</div>';
    } else if (status === 'DEAD') {
      /* T4.95：同上；「原因：」行并入 failureHtml */
      body = failureHtml(data) +
        '<div class="section"><p class="error-text">转写失败。</p>' +
        '<p class="hint">请检查 ASR 服务是否正常后，可在<a href="tasks.html">任务列表</a>按"失败"筛选并批量重试。</p></div>';
    } else if (status === 'DONE') {
      /* P6 详情 v7：左（16:9 媒体 + 原文卡）/ 右（AI 总结 + 原文 tab），底部工具条横跨；
         次要功能（导出/分享/标签/模板/自测题/模型费用/转写口径/删除）收进顶部「更多」。 */
      body = v7BodyHtml(data);
    } else {
      body = '<p class="hint">未知状态：' + escapeHtml(status) + '</p>';
    }
    card.innerHTML = head + body;
    if (status === 'PENDING' || status === 'RUNNING') {
      /* T4.112：数字晚一拍到位——本轮渲染用上一轮缓存，拉到新快照后就地刷新提示行（拿不到保持原文案） */
      fetchQueueInfo().then(function () {
        var el = card.querySelector('.js-queue-hint');
        if (!el || !lastDetail || lastDetail.task_id !== data.task_id) return;
        if (lastDetail.status === 'PENDING') { el.textContent = pendingHintText(lastDetail); }
        else if (lastDetail.status === 'RUNNING') { el.textContent = runningHintText(lastDetail); }
      });
    }
    bindDetailRename(data); /* T4.43：重命名入口随刊头重建 */
    if (status === 'RETRYING' || status === 'DEAD') {
      bindCopyDiag(data); /* T4.95：复制诊断信息按钮随失败块重建 */
    }
    if (status === 'DONE') {
      bindExport(data);
      bindDelete(data);
      initTodos(data);
      bindAgentCandidates(data);
      bindKeywordChips(data);
      bindSummaryGround(data);
      initMeta(data);
      bindRestructure(data);
      bindQuiz(data);
      bindShare(data);
      bindCopyTranscript(data);
      bindEvidence(data);
      initPlayer(data);
      bindV7(data);
    }
    return status === 'DONE' || status === 'DEAD';
  }

  /* ===== T4.15⑧：定位高亮——滚到对应句 + 黄 tint 短暂闪烁；只读，不改任何存储 ===== */
  function jumpToSentence(idx) {
    switchV7Tab('origin'); /* v7：全文在右侧「原文」tab，先切过去再滚（隐藏元素滚不动） */
    var el = card.querySelector('.sent-target[data-sent="' + idx + '"]');
    if (!el) return;
    card.querySelectorAll('.sent-highlight').forEach(function (n) { n.classList.remove('sent-highlight'); });
    el.classList.add('sent-highlight');
    el.scrollIntoView({ block: 'center', behavior: 'smooth' });
    setTimeout(function () { el.classList.remove('sent-highlight'); }, 2000);
  }

  /* ===== T4.35c：播放器——<audio> + 点句 seek + 当前句高亮 =====
   * 只读：src 走 POST /tasks/{id}/audio-token 短时签名（绝不拿 API_TOKEN 拼 src，K-46）；
   * 同一任务只签发一次，失败/过期重签一次（卡面）；segments 为 null 或 [] → 不渲染播放器（双降级，
   * 原文区与今天完全一致）；audio-token 失败 → 播放卡内可读错误，不阻塞原文/摘要渲染。 */
  var player = { segs: null, audio: null, issueCount: 0, curIdx: -1 };
  var speaker = { map: null, grouped: false, menuIdx: -1, prevMap: null }; /* T4.36：说话人标注状态 */

  /* T4.38：播放器内联 SVG 图标（stroke 继承 currentColor，零外部资源） */
  var PL_ICON = {
    play: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M8 5.5v13a.6.6 0 0 0 .9.5l10.2-6.5a.6.6 0 0 0 0-1L8.9 5a.6.6 0 0 0-.9.5z"/></svg>',
    pause: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><rect x="6" y="5" width="4" height="14" rx="1"/><rect x="14" y="5" width="4" height="14" rx="1"/></svg>',
    back: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M14 12H2"/><path d="M8 6l-6 6 6 6"/><text x="15" y="15" font-size="9" fill="currentColor" stroke="none" font-weight="600">10</text></svg>',
    fwd: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M10 12h12"/><path d="M16 6l6 6-6 6"/><text x="0" y="15" font-size="9" fill="currentColor" stroke="none" font-weight="600">10</text></svg>',
    vol: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M11 5L6 9H3v6h3l5 4V5z"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/><path d="M18 6a8.5 8.5 0 0 1 0 12"/></svg>',
    mute: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M11 5L6 9H3v6h3l5 4V5z"/><path d="M16 9l6 6M22 9l-6 6"/></svg>'
  };

  function fmtTs(sec) {
    var s = Math.floor(sec);
    var m = Math.floor(s / 60);
    function pad(n) { return n < 10 ? '0' + n : String(n); }
    return pad(m) + ':' + pad(s % 60);
  }

  /* ===== P6 v7：媒体区 =====
   * 音频任务（segments 带 start/end）→ 深色面板 + 底部播放条（沿用 T4.38 全部控件与 id）；
   * PASTE/旧任务/空音频（segments=null、[] 或只有 speaker/line）→ 不渲染媒体区；
   * 视频任务只认详情真实返回的视频地址（当前接口没有该字段，因此不会伪造封面/播放器）。 */
  function hasAudioTime(data) {
    var segs = data.segments;
    if (!segs || !segs.length) return false;
    for (var i = 0; i < segs.length; i++) {
      if (segs[i] && typeof segs[i].start === 'number' && typeof segs[i].end === 'number') return true;
    }
    return false;
  }

  function videoUrlOf(data) {
    var keys = ['video_url', 'videoUrl', 'media_url'];
    for (var i = 0; i < keys.length; i++) {
      var v = data[keys[i]];
      if (typeof v === 'string' && /^(https?:)?\/\//.test(v)) return v;
      if (typeof v === 'string' && v.charAt(0) === '/') return v;
    }
    return '';
  }

  /* 自绘播放器控制条（T4.38）：播放/±10s/拖动进度/竖向音量/倍速，图标内联 SVG。 */
  function playerChromeHtml() {
    var rates = [0.75, 1, 1.25, 1.5].map(function (r) {
      return '<button type="button" role="menuitemradio" aria-checked="' + (r === 1) +
        '" class="' + (r === 1 ? 'on' : '') + '" data-rate="' + r + '">' + r + '×</button>';
    }).join('');
    return '<div class="player" id="playerBar">' +
      '<div class="player-main">' +
      '<button type="button" class="pl-btn pl-play" id="plPlay" aria-label="播放">' + PL_ICON.play + '</button>' +
      '<button type="button" class="pl-btn btn-secondary" id="plBack" aria-label="后退 10 秒">' + PL_ICON.back + '</button>' +
      '<button type="button" class="pl-btn btn-secondary" id="plFwd" aria-label="前进 10 秒">' + PL_ICON.fwd + '</button>' +
      '<div class="pl-progress" id="plProgress" role="slider" tabindex="0" aria-label="播放进度"' +
      ' aria-valuemin="0" aria-valuemax="100" aria-valuenow="0" aria-valuetext="00:00">' +
      '<div class="pl-track"><div class="pl-buf" id="plBuf"></div><div class="pl-fill" id="plFill"></div>' +
      '<div class="pl-knob" id="plKnob"></div></div>' +
      '<div class="pl-bubble" id="plBubble" hidden>00:00</div>' +
      '</div>' +
      '<span class="pl-time num" id="plTime">00:00 / 00:00</span>' +
      '<div class="pl-volume" id="plVolume">' +
      '<button type="button" class="pl-btn btn-secondary" id="plMute" aria-label="静音" aria-pressed="false">' + PL_ICON.vol + '</button>' +
      '<div class="pl-vol-pop" id="plVolPop">' +
      '<div class="pl-vol-track" id="plVolTrack" role="slider" tabindex="0" aria-label="音量（竖向）"' +
      ' aria-orientation="vertical" aria-valuemin="0" aria-valuemax="100" aria-valuenow="100">' +
      '<div class="pl-vol-fill" id="plVolFill"></div><div class="pl-vol-knob" id="plVolKnob"></div>' +
      '</div></div></div>' +
      '<div class="pl-speed" id="plSpeed">' +
      '<button type="button" class="pl-btn btn-secondary pl-speed-btn" id="plSpeedBtn" aria-haspopup="true"' +
      ' aria-expanded="false" aria-label="播放倍速">1×</button>' +
      '<div class="pl-speed-menu" id="plSpeedMenu" role="menu">' + rates + '</div>' +
      '</div>' +
      '</div>' +
      '<audio id="taskAudio" preload="metadata"></audio>' +
      '</div>';
  }

  function playerMediaHtml(data) {
    var video = videoUrlOf(data);
    if (video) {
      return '<div class="mn-v7-media mn-v7-video" id="playerCard">' +
        '<video controls preload="metadata" src="' + escapeAttr(video) + '"></video></div>';
    }
    if (!hasAudioTime(data)) return '';
    player.segs = data.segments;
    speaker.map = data.speaker_map || null;
    return '<div class="mn-v7-media" id="playerCard">' +
      '<div class="mn-v7-media-center"><span>音频任务 · 无视频画面</span></div>' +
      '<p id="playerMsg" class="hint mn-v7-player-msg" hidden></p>' +
      '<div id="playerBody" class="mn-v7-player-body" hidden>' + playerChromeHtml() + '</div>' +
      '</div>';
  }

  /* 逐句台账 + 说话人标注（保留 #segList / #speakerMenu 等全部 id 与事件） */
  function playerSegListHtml() {
    if (!player.segs) return '';
    return '<div class="mn-v7-segwrap"><p class="hint" style="margin:0 0 8px">点任意句子跳到该句；播放时当前句自动高亮。点行尾「＋标注」给句子打说话人标签。</p>' +
      '<p style="margin:0 0 8px"><button type="button" class="btn-secondary" id="speakerGroupBtn" hidden></button></p>' +
      '<div id="speakerMenu" class="speaker-menu" hidden>' +
      '<div class="speaker-menu-title" id="speakerMenuTitle"></div>' +
      '<div id="speakerMenuLabels" class="speaker-menu-labels"></div>' +
      '<div class="speaker-menu-row"><input type="text" id="speakerNewInput" maxlength="20" ' +
      'placeholder="新建标签（1–20 字）" aria-label="新建说话人标签">' +
      '<button type="button" class="btn-secondary" id="speakerNewBtn">新建</button></div>' +
      '<div class="speaker-menu-actions"><button type="button" class="btn-secondary" id="speakerClearBtn">清除本句</button>' +
      '<button type="button" class="btn-secondary" id="speakerCloseBtn">关闭</button></div>' +
      '<p id="speakerMsg" class="hint" hidden></p></div>' +
      '<ol class="seg-list" id="segList"></ol></div>';
  }

  /* ===== P6 v7：左侧原文卡 =====
   * 有 speaker/speaker_map → 优先按发言人分组；否则按时间分块（每块取首段 start 显示 mm:ss）。
   * 全部来自详情 segments；没有 segments 时退回转写句子，不编造时间/说话人。 */
  function fmtClock(sec) {
    var n = Number(sec);
    if (!isFinite(n) || n < 0) return '';
    var s = Math.floor(n);
    var p = function (x) { return x < 10 ? '0' + x : String(x); };
    return p(Math.floor(s / 60)) + ':' + p(s % 60);
  }

  function originSegments(data) {
    var segs = Array.isArray(data.segments) ? data.segments : [];
    var rows = [];
    for (var i = 0; i < segs.length; i++) {
      var seg = segs[i] || {};
      var text = typeof seg.text === 'string' ? seg.text.trim() : '';
      if (!text) continue;
      rows.push({
        text: text,
        start: typeof seg.start === 'number' && isFinite(seg.start) ? seg.start : null,
        speaker: evidenceSpeaker(data, seg, i)
      });
    }
    return rows;
  }

  function originBlocks(data) {
    var rows = originSegments(data);
    var blocks = [];
    if (!rows.length) {
      var sents = mnSplitSentences(data.transcript_punctuated || data.transcript || '');
      for (var i = 0; i < sents.length; i += 8) {
        blocks.push({ time: '', speaker: '', text: sents.slice(i, i + 8).join(' ') });
      }
      return blocks;
    }
    var anySpeaker = false;
    for (var s = 0; s < rows.length; s++) { if (rows[s].speaker) { anySpeaker = true; break; } }
    if (anySpeaker) {
      var order = [], groups = {}, seen = {};
      rows.forEach(function (r) {
        var label = r.speaker || '未标注';
        if (!groups[label]) { groups[label] = []; order.push(label); seen[label] = false; }
        groups[label].push(r);
      });
      order.forEach(function (label) {
        var list = groups[label];
        for (var j = 0; j < list.length; j += 10) {
          var part = list.slice(j, j + 10);
          blocks.push({
            time: part[0].start !== null ? fmtClock(part[0].start) : '',
            speaker: label,
            text: part.map(function (r) { return r.text; }).join(' ')
          });
        }
      });
      return blocks;
    }
    /* 无说话人：按时间/顺序分块，每块 10 段，时间取块首段 */
    for (var k = 0; k < rows.length; k += 10) {
      var chunk = rows.slice(k, k + 10);
      blocks.push({
        time: chunk[0].start !== null ? fmtClock(chunk[0].start) : '',
        speaker: '',
        text: chunk.map(function (r) { return r.text; }).join(' ')
      });
    }
    return blocks;
  }

  function originCardHtml(data) {
    var blocks = originBlocks(data);
    var sub = '';
    if (Array.isArray(data.segments) && data.segments.length) {
      var anySpeaker = false;
      for (var i = 0; i < data.segments.length; i++) {
        if (evidenceSpeaker(data, data.segments[i] || {}, i)) { anySpeaker = true; break; }
      }
      sub = anySpeaker ? ('按发言人分组 · ' + blocks.length + ' 段') : ('按时间分段 · ' + blocks.length + ' 段');
    }
    var body = blocks.length
      ? blocks.map(function (b) {
          return '<div class="mn-v7-block">' +
            (b.time || b.speaker
              ? '<div class="mn-v7-block-head">' +
                (b.time ? '<span class="mn-v7-block-time">' + escapeHtml(b.time) + '</span>' : '') +
                (b.speaker ? '<span class="mn-v7-block-speaker">' + escapeHtml(b.speaker) + '</span>' : '') +
                '</div>'
              : '') +
            '<p>' + escapeHtml(b.text) + '</p></div>';
        }).join('')
      : '<p class="mn-v7-empty">这段音频未识别到语音内容，没有可展示的原文。</p>';
    return '<div class="mn-v7-card mn-v7-origin" id="originCard">' +
      '<div class="mn-v7-card-head"><b>原文</b>' +
      (sub ? '<span class="mn-v7-card-sub">' + escapeHtml(sub) + '</span>' : '') +
      '<button type="button" class="mn-v7-link" id="openOriginTab">查看原文 &gt;</button></div>' +
      '<div class="mn-v7-origin-scroll">' + body + '</div></div>';
  }

  /** 单个句子行（顺序视图与分组视图共用）：seg-line（点→seek）+ seg-chip（点→说话人菜单）。 */
  function segItemHtml(i) {
    var s = player.segs[i];
    return '<li class="seg-item">' +
      '<button type="button" class="seg-line" data-idx="' + i + '" data-start="' + s.start +
      '" aria-label="跳到第 ' + (i + 1) + ' 句">' +
      '<span class="seg-ts">' + fmtTs(s.start) + '</span>' +
      '<span class="seg-text">' + escapeHtml(s.text) + '</span></button>' +
      '<button type="button" class="seg-chip" data-idx="' + i + '" aria-label="标注第 ' + (i + 1) + ' 句说话人"></button>' +
      '</li>';
  }

  function speakerLabels() {
    var seen = [], map = speaker.map || {};
    for (var k in map) {
      if (map[k] && seen.indexOf(map[k]) < 0) seen.push(map[k]);
    }
    return seen;
  }

  /** 顺序视图 ↔ 分组视图（有映射才允许分组；组序=标签首次出现序，未标注组在最后）。 */
  function renderSegList() {
    var list = document.getElementById('segList');
    if (!list) return;
    var hasMap = speaker.map && Object.keys(speaker.map).length > 0;
    if (speaker.grouped && hasMap) {
      var groups = {}, unlabeled = [], order = [], seen = {};
      for (var i = 0; i < player.segs.length; i++) {
        var lab = speaker.map[String(i)];
        if (lab) {
          if (!groups[lab]) { groups[lab] = []; order.push(lab); }
          groups[lab].push(i);
        } else {
          unlabeled.push(i);
        }
      }
      var html = '';
      order.forEach(function (l) {
        html += '<div class="seg-group"><div class="seg-group-title">' + escapeHtml(l) +
          '（' + groups[l].length + ' 句）</div>' + groups[l].map(segItemHtml).join('') + '</div>';
      });
      if (unlabeled.length) {
        html += '<div class="seg-group"><div class="seg-group-title seg-group-unlabeled">未标注（' +
          unlabeled.length + ' 句）</div>' + unlabeled.map(segItemHtml).join('') + '</div>';
      }
      list.innerHTML = html;
    } else {
      list.innerHTML = player.segs.map(function (s, i2) { return segItemHtml(i2); }).join('');
    }
    renderChips();
    updateGroupBtn();
  }

  function renderChips() {
    var list = document.getElementById('segList');
    if (!list) return;
    var map = speaker.map || {};
    list.querySelectorAll('.seg-chip').forEach(function (c) {
      var label = map[c.getAttribute('data-idx')];
      c.textContent = label || '＋标注';
      c.classList.toggle('seg-chip-active', !!label);
    });
  }

  function updateGroupBtn() {
    var btn = document.getElementById('speakerGroupBtn');
    if (!btn) return;
    var hasMap = speaker.map && Object.keys(speaker.map).length > 0;
    btn.hidden = !hasMap;
    btn.textContent = speaker.grouped ? '恢复原顺序' : '按说话人分组';
  }

  function showPlayerMsg(text) {
    var msg = document.getElementById('playerMsg');
    if (!msg) return;
    msg.hidden = !text;
    msg.className = 'error-text';
    msg.textContent = text;
  }

  function issueAudioToken() {
    player.issueCount += 1;
    postJson('api/v1/tasks/' + id + '/audio-token', {}).then(function (resp) {
      if (resp.__httpStatus === 200 && resp.url) {
        var audio = document.getElementById('taskAudio');
        audio.src = resp.url;
        player.audio = audio;
        document.getElementById('playerBody').hidden = false;
        showPlayerMsg('');
      } else if (player.issueCount < 2) {
        issueAudioToken(); /* 失败/过期重签一次（卡面） */
      } else {
        showPlayerMsg('播放不可用（' + (resp.code || resp.__httpStatus) + '）：' +
          (resp.message || '未知错误') + '。原文、摘要与导出不受影响。');
      }
    }, function () {
      if (player.issueCount < 2) {
        issueAudioToken();
      } else {
        showPlayerMsg('网络异常，播放暂时不可用。原文、摘要与导出不受影响。');
      }
    });
  }

  /** 当前句：start<=t<end 命中即返回；句间隙取最近前一句（卡面口径）；t 在首句之前 → -1。 */
  function currentSegIndex(t) {
    var cur = -1;
    for (var i = 0; i < player.segs.length; i++) {
      if (player.segs[i].start <= t) {
        cur = i;
        if (t < player.segs[i].end) return i;
      } else {
        break;
      }
    }
    return cur;
  }

  function highlightSeg(idx, force) {
    if (!force && idx === player.curIdx) return;
    player.curIdx = idx;
    var list = document.getElementById('segList');
    if (!list) return;
    list.querySelectorAll('.seg-current').forEach(function (n) { n.classList.remove('seg-current'); });
    if (idx < 0) return;
    var line = list.querySelector('.seg-line[data-idx="' + idx + '"]');
    if (line) {
      line.classList.add('seg-current');
      line.scrollIntoView({ block: 'nearest' }); /* 不抢用户滚动：nearest 只在出视野时贴边 */
    }
  }

  function initPlayer(data) {
    if (!player.segs) return; /* null/[]：双降级，页面无 <audio> 元素，也无说话人 UI（T4.36） */
    renderSegList();
    bindSpeakerMenu();
    issueAudioToken();
    var audio = document.getElementById('taskAudio');
    initPlayerChrome(audio); /* T4.38：自绘播放器（播放/±10s/拖动进度/竖音量/倍速） */
    /* 播放中签名过期（audio 加载 404）→ 重签一次 */
    audio.addEventListener('error', function () {
      if (player.issueCount < 2) {
        var wasPlaying = !audio.paused;
        issueAudioToken();
        var timer = setInterval(function () {
          var fresh = document.getElementById('taskAudio');
          if (fresh && fresh.readyState >= 1) {
            clearInterval(timer);
            if (wasPlaying) fresh.play();
          }
        }, 300);
      }
    });
    /* 点句 → seek（用户手势内同时 play）；K-80 写路径口径：真点真读 audio.currentTime。
     * 事件委托绑在 segList 元素上（innerHTML 重渲染不丢）；seg-chip 与 seg-line 是兄弟节点，
     * chip 点击不会触发 seek。 */
    document.getElementById('segList').addEventListener('click', function (ev) {
      var line = ev.target.closest('.seg-line');
      if (!line || !player.audio) return;
      var start = parseFloat(line.getAttribute('data-start'));
      if (isNaN(start)) return;
      player.audio.currentTime = start;
      player.audio.play();
    });
    /* timeupdate → 当前句高亮跟随（间隙用最近前一句）；只在句切换时滚动，不抢用户滚动 */
    audio.addEventListener('timeupdate', function () {
      highlightSeg(currentSegIndex(audio.currentTime));
    });
    audio.addEventListener('seeked', function () {
      highlightSeg(currentSegIndex(audio.currentTime), true);
    });
  }

  /* ===== T4.38：自绘播放器 UI（替换原生 controls；保留 T4.35c 全部行为） =====
   * 播放/暂停、±10s、可拖进度条（缓冲 + hover 时间气泡）、tabular-nums 时间、
   * 竖向音量（hover/点击弹出，拖动实时 audio.volume，静音切换、键盘可调）、倍速 0.75/1/1.25/1.5。
   * ARIA role=slider + aria-valuenow；键盘：进度 ←/→ ±5s、音量 ↑/↓ ±0.1。 */
  function initPlayerChrome(audio) {
    var playBtn = document.getElementById('plPlay');
    var backBtn = document.getElementById('plBack');
    var fwdBtn = document.getElementById('plFwd');
    var progress = document.getElementById('plProgress');
    var track = progress ? progress.querySelector('.pl-track') : null;
    var fill = document.getElementById('plFill');
    var buf = document.getElementById('plBuf');
    var knob = document.getElementById('plKnob');
    var bubble = document.getElementById('plBubble');
    var timeEl = document.getElementById('plTime');
    var volWrap = document.getElementById('plVolume');
    var muteBtn = document.getElementById('plMute');
    var volTrack = document.getElementById('plVolTrack');
    var volFill = document.getElementById('plVolFill');
    var volKnob = document.getElementById('plVolKnob');
    var speedWrap = document.getElementById('plSpeed');
    var speedBtn = document.getElementById('plSpeedBtn');
    var speedMenu = document.getElementById('plSpeedMenu');
    if (!progress || !track) return;
    var dur = 0;
    var RATES = [0.75, 1, 1.25, 1.5];

    function clamp(x, lo, hi) { return Math.max(lo, Math.min(hi, x)); }

    function renderTime() {
      timeEl.textContent = fmtTs(audio.currentTime || 0) + ' / ' + fmtTs(dur || 0);
    }
    function renderProgress() {
      var pct = dur ? clamp((audio.currentTime || 0) / dur * 100, 0, 100) : 0;
      fill.style.width = pct + '%';
      knob.style.left = pct + '%';
      progress.setAttribute('aria-valuenow', String(Math.round(pct)));
      progress.setAttribute('aria-valuetext', fmtTs(audio.currentTime || 0));
      renderTime();
    }
    function renderBuf() {
      try {
        if (audio.buffered.length && dur) {
          var end = audio.buffered.end(audio.buffered.length - 1);
          buf.style.width = clamp(end / dur * 100, 0, 100) + '%';
        }
      } catch (e) { /* buffered 不可用忽略 */ }
    }
    function renderVolume() {
      var v = audio.muted ? 0 : audio.volume;
      volFill.style.height = (v * 100) + '%';
      volKnob.style.bottom = (v * 100) + '%';
      volTrack.setAttribute('aria-valuenow', String(Math.round(v * 100)));
      var muted = audio.muted || audio.volume === 0;
      muteBtn.setAttribute('aria-pressed', muted ? 'true' : 'false');
      muteBtn.setAttribute('aria-label', muted ? '取消静音' : '静音');
      muteBtn.innerHTML = muted ? PL_ICON.mute : PL_ICON.vol;
    }
    function renderSpeed() {
      speedMenu.querySelectorAll('button[data-rate]').forEach(function (b) {
        var on = Math.abs(audio.playbackRate - parseFloat(b.getAttribute('data-rate'))) < 0.01;
        b.classList.toggle('on', on);
        b.setAttribute('aria-checked', on ? 'true' : 'false');
      });
      speedBtn.textContent = audio.playbackRate + '×';
    }

    playBtn.addEventListener('click', function () {
      if (audio.paused) audio.play(); else audio.pause();
    });
    audio.addEventListener('play', function () {
      playBtn.innerHTML = PL_ICON.pause;
      playBtn.setAttribute('aria-label', '暂停');
    });
    audio.addEventListener('pause', function () {
      playBtn.innerHTML = PL_ICON.play;
      playBtn.setAttribute('aria-label', '播放');
    });
    backBtn.addEventListener('click', function () {
      audio.currentTime = clamp((audio.currentTime || 0) - 10, 0, dur || audio.duration || 0);
    });
    fwdBtn.addEventListener('click', function () {
      audio.currentTime = clamp((audio.currentTime || 0) + 10, 0, dur || audio.duration || 1e9);
    });

    audio.addEventListener('timeupdate', renderProgress);
    audio.addEventListener('progress', renderBuf);
    function onMeta() { dur = isFinite(audio.duration) ? audio.duration : 0; progress.setAttribute('aria-valuemax', String(Math.round(dur || 0))); renderProgress(); renderBuf(); }
    audio.addEventListener('loadedmetadata', onMeta);
    audio.addEventListener('durationchange', onMeta);

    /* 进度拖动（pointer events 统一鼠标/触控） */
    var seeking = false;
    function seekFromClientX(clientX) {
      if (!dur) return;
      var rect = track.getBoundingClientRect();
      var x = clamp((clientX - rect.left) / rect.width, 0, 1);
      audio.currentTime = x * dur;
    }
    progress.addEventListener('pointerdown', function (e) {
      if (!dur) return;
      seeking = true;
      try { progress.setPointerCapture(e.pointerId); } catch (err) { /* 旧浏览器忽略 */ }
      seekFromClientX(e.clientX);
      e.preventDefault();
    });
    progress.addEventListener('pointermove', function (e) { if (seeking) seekFromClientX(e.clientX); });
    function endSeek() { seeking = false; }
    progress.addEventListener('pointerup', endSeek);
    progress.addEventListener('pointercancel', endSeek);
    progress.addEventListener('lostpointercapture', endSeek);
    /* hover 时间气泡 */
    progress.addEventListener('mousemove', function (e) {
      if (!dur) return;
      var rect = track.getBoundingClientRect();
      var x = clamp((e.clientX - rect.left) / rect.width, 0, 1);
      bubble.hidden = false;
      bubble.style.left = (x * 100) + '%';
      bubble.textContent = fmtTs(x * dur);
    });
    progress.addEventListener('mouseleave', function () { bubble.hidden = true; });
    progress.addEventListener('keydown', function (e) {
      if (e.key === 'ArrowLeft') { audio.currentTime = clamp((audio.currentTime || 0) - 5, 0, dur || 0); e.preventDefault(); }
      else if (e.key === 'ArrowRight') { audio.currentTime = clamp((audio.currentTime || 0) + 5, 0, dur || 1e9); e.preventDefault(); }
    });

    /* 竖向音量：hover（桌面）/点击（含 390 触屏）弹出；拖动实时改 audio.volume */
    var volDragging = false;
    function volFromClientY(clientY) {
      var rect = volTrack.getBoundingClientRect();
      var y = 1 - (clientY - rect.top) / rect.height;
      audio.volume = clamp(y, 0, 1);
      audio.muted = false;
      if (audio.volume > 0) player.lastVol = audio.volume;
    }
    volTrack.addEventListener('pointerdown', function (e) {
      volDragging = true;
      try { volTrack.setPointerCapture(e.pointerId); } catch (err) { /* 忽略 */ }
      volFromClientY(e.clientY);
      e.preventDefault();
    });
    volTrack.addEventListener('pointermove', function (e) { if (volDragging) volFromClientY(e.clientY); });
    function endVolDrag() { volDragging = false; }
    volTrack.addEventListener('pointerup', endVolDrag);
    volTrack.addEventListener('pointercancel', endVolDrag);
    volTrack.addEventListener('lostpointercapture', endVolDrag);
    volTrack.addEventListener('keydown', function (e) {
      if (e.key === 'ArrowUp') { audio.muted = false; audio.volume = clamp(audio.volume + 0.1, 0, 1); e.preventDefault(); }
      else if (e.key === 'ArrowDown') { audio.volume = clamp(audio.volume - 0.1, 0, 1); e.preventDefault(); }
    });
    muteBtn.addEventListener('click', function () {
      if (audio.muted || audio.volume === 0) {
        audio.muted = false;
        if (audio.volume === 0) audio.volume = player.lastVol || 1;
      } else {
        player.lastVol = audio.volume;
        audio.muted = true;
      }
      /* Chromium 对 muted 变更不派发 volumechange：显式同步 UI（aria-pressed/图标/填充条） */
      renderVolume();
      /* 390 触屏无 hover：点静音钮同时弹出竖向音量（用户可直接拖），外点收起 */
      volWrap.classList.add('open');
    });
    /* 点击音量容器（非按钮）钉住弹层；鼠标移出/点外收起 */
    volWrap.addEventListener('click', function (e) {
      if (e.target.closest('#plMute') || e.target.closest('#plVolTrack')) return;
      volWrap.classList.toggle('open');
    });
    document.addEventListener('click', function (e) {
      if (!volWrap.contains(e.target)) volWrap.classList.remove('open');
    });
    volWrap.addEventListener('mouseleave', function () { volWrap.classList.remove('open'); });

    /* 倍速菜单 */
    audio.addEventListener('ratechange', renderSpeed); /* T4.41：速率变化（含菜单外途径）同步按钮文案与菜单选中态 */
    speedBtn.addEventListener('click', function () {
      var open = speedWrap.classList.toggle('open');
      speedBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
    });
    speedMenu.addEventListener('click', function (e) {
      var b = e.target.closest('button[data-rate]');
      if (!b) return;
      audio.playbackRate = parseFloat(b.getAttribute('data-rate'));
      speedWrap.classList.remove('open');
      speedBtn.setAttribute('aria-expanded', 'false');
    });
    /* ESC 先收播放器弹层（抽屉的 ESC 关闭由父页处理） */
    document.addEventListener('keydown', function (e) {
      if (e.key !== 'Escape') return;
      if (speedWrap.classList.contains('open')) {
        speedWrap.classList.remove('open');
        speedBtn.setAttribute('aria-expanded', 'false');
      } else if (volWrap.classList.contains('open')) {
        volWrap.classList.remove('open');
      }
    });

    renderProgress();
    renderVolume();
    renderSpeed();
  }

  /* ===== T4.36：说话人标注菜单（选已有 / 新建 / 清除 → PATCH → 回读详情，K-80；失败就地提示回滚） ===== */

  function bindSpeakerMenu() {
    var menu = document.getElementById('speakerMenu');
    if (!menu) return;
    menu.addEventListener('click', function (ev) { ev.stopPropagation(); });
    document.getElementById('speakerCloseBtn').addEventListener('click', closeSpeakerMenu);
    document.getElementById('speakerGroupBtn').addEventListener('click', function () {
      speaker.grouped = !speaker.grouped;
      renderSegList();
    });
    document.getElementById('segList').addEventListener('click', function (ev) {
      var chip = ev.target.closest('.seg-chip');
      if (!chip) return;
      openSpeakerMenu(Number(chip.getAttribute('data-idx')));
    });
    document.getElementById('speakerNewBtn').addEventListener('click', function () {
      var input = document.getElementById('speakerNewInput');
      var label = input.value.trim();
      if (!label) { showSpeakerMsg('请输入 1–20 字的标签'); return; }
      applyLabel(label);
    });
    document.getElementById('speakerNewInput').addEventListener('keydown', function (ev) {
      if (ev.key === 'Enter') document.getElementById('speakerNewBtn').click();
    });
    document.getElementById('speakerClearBtn').addEventListener('click', function () {
      applyLabel(null);
    });
  }

  function openSpeakerMenu(idx) {
    speaker.menuIdx = idx;
    speaker.prevMap = speaker.map ? JSON.parse(JSON.stringify(speaker.map)) : null; /* 失败回滚基准 */
    var menu = document.getElementById('speakerMenu');
    var map = speaker.map || {};
    document.getElementById('speakerMenuTitle').textContent =
      '第 ' + (idx + 1) + ' 句说话人 · 当前：' + (map[String(idx)] || '未标注');
    var labels = speakerLabels();
    var box = document.getElementById('speakerMenuLabels');
    box.innerHTML = labels.length
      ? labels.map(function (l) {
          return '<button type="button" class="btn-secondary speaker-pick' +
            (map[String(idx)] === l ? ' speaker-pick-on' : '') + '" data-label="' +
            escapeHtml(l).replace(/"/g, '&quot;') + '">' + escapeHtml(l) + '</button>';
        }).join('')
      : '<span class="hint">还没有标签，用下面输入框新建一个</span>';
    box.querySelectorAll('.speaker-pick').forEach(function (b) {
      b.addEventListener('click', function () { applyLabel(b.getAttribute('data-label')); });
    });
    document.getElementById('speakerNewInput').value = '';
    document.getElementById('speakerMsg').hidden = true;
    menu.hidden = false;
    document.getElementById('speakerNewInput').focus();
  }

  function closeSpeakerMenu() {
    var menu = document.getElementById('speakerMenu');
    if (menu) menu.hidden = true;
    speaker.menuIdx = -1;
  }

  function showSpeakerMsg(text) {
    var el = document.getElementById('speakerMsg');
    if (!el) return;
    el.hidden = !text;
    el.className = 'error-text';
    el.textContent = text;
  }

  /** 应用标签（label=null 清除）：构建候选 map → PATCH → 成功后回读详情（K-80）；失败就地提示。 */
  function applyLabel(label) {
    var idx = speaker.menuIdx;
    if (idx < 0) return;
    var candidate = speaker.map ? JSON.parse(JSON.stringify(speaker.map)) : {};
    if (label === null) {
      delete candidate[String(idx)];
    } else {
      candidate[String(idx)] = label;
    }
    sendJson('api/v1/tasks/' + id + '/speaker-map', 'PATCH', { speaker_map: candidate })
      .then(function (resp) {
        if (resp.__httpStatus !== 200) {
          showSpeakerMsg('保存失败（' + (resp.code || resp.__httpStatus) + '）：' +
            (resp.message || '请稍后重试')); /* map 未动 = 自然回滚 */
          return;
        }
        /* K-80：PATCH 成功后回读详情，以服务端为准更新本地状态 */
        getJson('api/v1/tasks/' + id).then(function (detail) {
          speaker.map = detail && detail.speaker_map ? detail.speaker_map : null;
          closeSpeakerMenu();
          renderSegList();
        }, function () {
          /* 回读失败也用响应值兜底（已落库，仅展示层保守） */
          speaker.map = Object.keys(resp.speaker_map || {}).length ? resp.speaker_map : null;
          closeSpeakerMenu();
          renderSegList();
        });
      }, function () {
        showSpeakerMsg('网络异常，保存失败。标签未变更。');
      });
  }


  /* P5-C6：候选行动项写回（用户显式勾选 + 点确认；未勾选不调用；成功后重读详情刷新待办） */
  function bindAgentCandidates(data) {
    var btn = document.getElementById('agentCandWriteBtn');
    if (!btn) return;
    var msg = document.getElementById('agentCandMsg');
    btn.addEventListener('click', function () {
      var checked = Array.prototype.slice.call(
        document.querySelectorAll('#agentCandidatesBox .agent-cand-check:checked')
      ).map(function (box) {
        return box.getAttribute('data-id');
      }).filter(function (v) {
        return !!v;
      });
      if (!checked.length) {
        if (msg) {
          msg.textContent = '请先勾选要写入的候选行动项。';
          msg.hidden = false;
        }
        return; /* 未勾选：不调用写回接口 */
      }
      btn.disabled = true;
      btn.textContent = '写入中…';
      sendJson('api/v1/tasks/' + data.task_id + '/agent-todos', 'POST', { agent_item_ids: checked })
        .then(function (resp) {
          if (resp.__httpStatus !== 200) {
            if (msg) {
              msg.textContent = '写入失败（' + (resp.code || 'HTTP ' + resp.__httpStatus) + '）：' +
                (resp.message || '请稍后重试');
              msg.hidden = false;
            }
            btn.disabled = false;
            btn.textContent = '确认写入待办';
            return;
          }
          var notice = '已写入 ' + (resp.written || 0) + ' 条，跳过 ' + (resp.skipped || 0) +
            ' 条（已写入过的不会重复写入）。';
          refreshDetail(data.task_id).then(function () {
            var fresh = document.getElementById('agentCandMsg');
            if (fresh) {
              fresh.textContent = notice;
              fresh.hidden = false;
            }
          });
        });
    });
  }

  /* T4.15⑨：待办渲染与交互（checkbox → PATCH {done}；删除 → DELETE；乐观更新 + 失败回滚 + 行内错误） */
  var todos = [];

  function todoGroundHtml(action) {
    var hit = mnGroundSentence(action, transcript);
    if (hit) {
      return '<div class="todo-ground">依据 · 在原文中匹配到的句子：<button type="button" class="ground-link" data-sent="' +
        hit.index + '">「' + escapeHtml(hit.sentence.length > 60 ? hit.sentence.slice(0, 60) + '…' : hit.sentence) + '」</button></div>';
    }
    return '<div class="todo-ground">依据 · <span class="ground-miss">未找到直接依据</span></div>';
  }

  /* P6-UI：行动项负责人为空（null/undefined/空白/"null"）→ 显示「待确认」，不显示 null/空白 */
  function todoOwnerText(owner) {
    if (owner === null || owner === undefined) return '待确认';
    var text = String(owner).trim();
    if (!text || text.toLowerCase() === 'null') return '待确认';
    return text;
  }

  function renderTodoList() {
    var listEl = document.getElementById('todoList');
    if (!listEl || !todos.length) return;
    listEl.innerHTML = todos.map(function (t, i) {
      var meta = [];
      meta.push('负责人：' + escapeHtml(todoOwnerText(t.owner)));
      meta.push('截止：' + escapeHtml(t.deadline ? String(t.deadline) : '未指定'));
      return '<div class="todo-item">' +
        '<div class="todo-row">' +
        '<input type="checkbox" class="todo-check" data-index="' + i + '"' + (t.done ? ' checked' : '') +
        ' aria-label="标记待办完成状态">' +
        '<div class="todo-main' + (t.done ? ' done' : '') + '">' +
        '<div class="todo-action-text">' + escapeHtml(t.action || '') + '</div>' +
        '<div class="todo-meta">' + meta.join(' · ') + '</div>' +
        todoGroundHtml(t.action) +
        '</div>' +
        '<div class="todo-actions"><button type="button" class="todo-del" data-index="' + i + '">删除</button></div>' +
        '</div></div>';
    }).join('');
    listEl.querySelectorAll('.todo-check').forEach(function (box) {
      box.addEventListener('change', function () {
        var idx = Number(box.getAttribute('data-index'));
        var prev = todos[idx].done;
        todos[idx].done = box.checked; /* 乐观更新 */
        renderTodoList();
        sendJson('api/v1/tasks/' + id + '/todos/' + idx, 'PATCH', { done: box.checked }).then(function (data) {
          if (data.__httpStatus !== 200) {
            todos[idx] && (todos[idx].done = prev); /* 失败回滚 */
            renderTodoList();
            todoMsgShow('更新失败（' + (data.code || 'HTTP ' + data.__httpStatus) + '）：' + (data.message || '请稍后重试'));
          } else {
            todos[idx] && (todos[idx] = data.todo); /* 以服务端返回为准（幂等写，D-072 口径不动） */
            renderTodoList();
          }
        });
      });
    });
    listEl.querySelectorAll('.todo-del').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var idx = Number(btn.getAttribute('data-index'));
        var removed = todos.splice(idx, 1); /* 乐观移除；DELETE 非幂等（后续 index 移位），本地数组与服务端保持同步 */
        renderTodoList();
        sendJson('api/v1/tasks/' + id + '/todos/' + idx, 'DELETE').then(function (data) {
          if (data.__httpStatus !== 200) {
            todos.splice(idx, 0, removed[0]); /* 失败回滚 */
            renderTodoList();
            todoMsgShow('删除失败（' + (data.code || 'HTTP ' + data.__httpStatus) + '）：' + (data.message || '请稍后重试'));
          }
        });
      });
    });
    listEl.querySelectorAll('.ground-link').forEach(function (a) {
      a.addEventListener('click', function () {
        jumpToSentence(Number(a.getAttribute('data-sent')));
      });
    });
  }

  function todoMsgShow(text) {
    var el = document.getElementById('todoMsg');
    if (!el) return;
    el.textContent = text;
    el.hidden = false;
  }

  function initTodos(data) {
    todos = Array.isArray(data.todos) ? data.todos.map(function (t) {
      return { action: t.action, owner: t.owner, deadline: t.deadline, done: !!t.done };
    }) : [];
    renderTodoList();
  }

  /* T4.15⑧：关键词点击定位（chip 在 summaryHtml 里按命中与否设置 linkable） */
  function bindKeywordChips() {
    card.querySelectorAll('.chip.linkable').forEach(function (chip) {
      chip.addEventListener('click', function () {
        var hit = mnGroundKeyword(chip.getAttribute('data-keyword'), transcript);
        if (hit) jumpToSentence(hit.index);
      });
    });
  }

  /* T4.23：摘要依据行点击 → 滚到逐字稿对应句并高亮（复用 jumpToSentence / data-sent 机制） */
  function bindSummaryGround() {
    card.querySelectorAll('.summary-ground .ground-link').forEach(function (a) {
      a.addEventListener('click', function () {
        jumpToSentence(Number(a.getAttribute('data-sent')));
      });
    });
  }

  /* T4.15⑨：复制全文（clipboard + textarea 兜底 + 「已复制」提示） */
  function bindCopyTranscript() {
    var btn = document.getElementById('copyTranscriptBtn');
    var hint = document.getElementById('copiedHint');
    if (!btn) return;
    btn.addEventListener('click', function () {
      mnCopyText(displayText || transcript, function () {
        hint.hidden = false;
        hint.textContent = '已复制';
        setTimeout(function () { hint.hidden = true; }, 2000);
      }, function () {
        hint.hidden = false;
        hint.textContent = '复制失败';
        setTimeout(function () { hint.hidden = true; }, 2000);
      });
    });
  }

  /* 档案抬头行日期（T4.41） */
  (function () {
    var el = document.getElementById('docketDate');
    if (!el) return;
    var d = new Date();
    var p = function (n) { return n < 10 ? '0' + n : String(n); };
    el.textContent = d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
  })();

  /* PENDING/RUNNING/RETRYING 每 3 秒轮询（D-024），到 DONE/DEAD 或 404 停 */
  pollUntil('api/v1/tasks/' + id, render, render);
})();
