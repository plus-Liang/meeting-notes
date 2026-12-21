(function () {
  var listEl = document.getElementById('list');
  var filterBar = document.getElementById('filterBar');
  var retryBar = document.getElementById('retryBar');
  var checkAllEl = document.getElementById('checkAll');
  var retryBtn = document.getElementById('batchRetryBtn');
  var retryResult = document.getElementById('retryResult');
  var moreBtn = document.getElementById('moreBtn');
  var exportBtn = document.getElementById('exportBtn'); /* T4.15⑥ */
  var deleteBtn = document.getElementById('deleteBtn'); /* T4.21 */
  var deleteFailedBtn = document.getElementById('deleteFailedBtn'); /* T4.21 */
  var restoreBtn = document.getElementById('restoreBtn'), /* T4.97/C3 回收站操作条三按钮 */
      purgeBtn = document.getElementById('purgeBtn'), purgeAllBtn = document.getElementById('purgeAllBtn');
  var searchInput = document.getElementById('searchInput'); /* T4.15④ */
  var timer = null;
  var lastRenderKey = null;
  var state = { filter: '', cursor: null, items: [], checked: {}, checkedCount: 0, search: '',
    filterFavorite: false, filterLabels: [], range: '', total: null,
    trash: false, /* T4.97/C1：回收站模式（?trash=true；入口切换按钮） */
    selectAll: false, excluded: {} }; /* T4.42：标签/时间范围/total；T4.53 缺陷3：全选=筛选内全部；
    T4.56：全选态下被单独取消的行进 excluded（勾选框表达"排除"，不再写 checked/计数） */
  var trashTotal = null; /* T4.97/C1：回收站徽标计数 = GET /tasks?trash=true&limit=1 的 total（/counts 不含回收站） */

  /* 清空选择（含全选态与排除集）：筛选变化 / 动作完成后的统一入口（T4.53 缺陷3 + T4.56 excluded） */
  function clearSelection() {
    state.checked = {};
    state.checkedCount = 0;
    state.selectAll = false;
    state.excluded = {};
  }

  /* T4.56：按钮禁用判据与 resolveSelectedIds() 同源——"实际可执行集合是否为空"（严格 > 0）。
     全选态用 total - 排除数；非全选态用勾选数。total 拿不到时全选态不视为可选（render 已禁全选框）。 */
  function hasSelection() {
    if (state.selectAll) {
      if (state.total === null) { return false; }
      return state.total - Object.keys(state.excluded).length > 0;
    }
    return state.checkedCount > 0;
  }
  /* T4.24：状态计数改调 GET /tasks/counts（服务端真计数无上限；页面可见时 30s 刷新保留） */
  var countState = { total: null, active: 0, done: 0, dead: 0 };

  /* 筛选状态：'' 全部 / ACTIVE 进行中（前端合并三个状态，后端单值契约不变）/ DONE / DEAD */
  var FILTERS = [
    { key: '', label: '全部' },
    { key: 'ACTIVE', label: '进行中' },
    { key: 'DONE', label: '已完成' },
    { key: 'DEAD', label: '失败' }
  ];

  /* ===== T4.42：时间范围（后端 created_after/created_before，服务端时区半开区间） ===== */
  var RANGES = [
    { key: 'today', label: '今天' },
    { key: '7d', label: '近 7 天' },
    { key: '30d', label: '近 30 天' }
  ];

  function pad2(n) { return n < 10 ? '0' + n : String(n); }
  function dateStr(d) { return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()); }

  /* range → API 参数：今天 = [today, today]（before 解释为次日 00:00 半开）；
     近 7/30 天 = 含今天倒推 N-1 天，只设 after（未来侧不设界） */
  function rangeDates(key) {
    var now = new Date();
    if (key === 'today') return { after: dateStr(now), before: dateStr(now) };
    if (key === '7d' || key === '30d') {
      var d = new Date(now);
      d.setDate(d.getDate() - (key === '7d' ? 6 : 29));
      return { after: dateStr(d), before: '' };
    }
    return { after: '', before: '' };
  }

  /* T4.42：筛选状态 ⇄ URL（range/status/label×N/favorite/q；before_id 游标不写 URL）。
     非法值（未知 range/status）回退默认并标记 invalid → 开场 toast，不白屏 */
  function parseUrlFilters() {
    var sp = new URLSearchParams(location.search);
    var invalid = false;
    var trash = sp.get('trash') === 'true'; /* T4.97/C1：trash 只接受 true（其余回退默认，与后端口径一致） */
    var range = sp.get('range') || '';
    if (range && !RANGES.some(function (r) { return r.key === range; })) { invalid = true; range = ''; }
    var status = sp.get('status') || '';
    if (status && !FILTERS.some(function (f) { return f.key === status; })) { invalid = true; status = ''; }
    var labels = [], labelsInvalid = false;
    sp.getAll('label').map(function (s) { return String(s).trim(); }).forEach(function (s) {
      if (!s) return;
      if (s.length > 20) { labelsInvalid = true; return; } /* T4.42 缺陷修复④：超长不静默丢，走 invalid toast */
      labels.push(s);
    });
    var favorite = sp.get('favorite') === 'true';
    var q = (sp.get('q') || '').trim();
    if (q.length > 100) q = q.slice(0, 100);
    return { range: range, status: status, labels: labels, favorite: favorite, q: q, trash: trash,
      invalid: invalid || labelsInvalid };
  }

  function syncUrl() {
    var sp = new URLSearchParams();
    if (state.trash) { if (state.search) sp.set('q', state.search); sp.set('trash', 'true'); } else { /* T4.97/C1：回收站只写 trash+q */
      if (state.range) sp.set('range', state.range);
      if (state.filter) sp.set('status', state.filter);
      state.filterLabels.forEach(function (l) { sp.append('label', l); });
      if (state.filterFavorite) sp.set('favorite', 'true');
      if (state.search) sp.set('q', state.search);
    }
    var qs = sp.toString();
    history.replaceState(null, '', location.pathname + (qs ? '?' + qs : ''));
  }

  /* localStorage：仅作"上次提交"的名称缓存与服务不可用时的兜底展示 */
  function localName(id) {
    var hit = loadTaskIndex().filter(function (item) { return item.id === id; })[0];
    return hit ? hit.name : null;
  }

  /* P6 卡片：台账行 = 勾选 / 标题（引号）+ 状态 / 关键词前 3 个 / 摘要 / 更新于 / ⋮（详情·重命名）
     数据字段全部保留（勾选、状态、关键词、摘要、updated_at、详情/重命名事件），只是重排展示。 */
  function stDotClass(status) {
    if (status === 'DONE') return 'dot-ok';
    if (status === 'DEAD' || status === 'RETRYING') return 'dot-bad';
    if (status === 'PENDING') return 'dot-wait';
    return 'dot-go';
  }

  /* P6 卡片：标签只显示 AI keywords 前 3 个——不再显示 template / labels / +N
     （template/labels 数据仍在，供筛选与详情使用，前端不再渲染到卡片上） */
  function identityHtml(item) {
    if (!item.keywords || !item.keywords.length) return '';
    return item.keywords.slice(0, 3).map(function (k) {
      return '<span class="chip plain kchip">' + escapeHtml(k) + '</span>';
    }).join('');
  }

  /* P6 卡片：摘要前加「摘要：」；仍用 summary_head（后端 40 字截断），空摘要不出行 */
  function summaryHtml(item) {
    return item.summary_head
      ? '<span class="task-summary">摘要：' + escapeHtml(item.summary_head) + '…</span>'
      : '';
  }

  /* ===== T4.95/C4：失败可视——台账行原因副行 =====
     仅 DEAD/RETRYING 渲染；内容优先接口人话 error_message（dead_letter.reason），
     否则回退 error_code 原码（前端不内置映射）；截 40 字 + title 放全文；全部走转义。 */
  function failureReasonHtml(item) {
    if (item.status !== 'DEAD' && item.status !== 'RETRYING') return '';
    var text = item.error_message || item.error_code;
    if (!text) return '';
    var shown = text.length > 40 ? text.slice(0, 40) + '…' : text;
    return '<span class="st-reason" title="' + escapeAttr(text) + '">' + escapeHtml(shown) + '</span>';
  }

  /* ===== T4.112：排队可见——PENDING 行副行「排队中 · 前面还有 N 个 · 约 X 分钟」 =====
     数据来自 GET /api/v1/tasks/queue（plain fetch + Bearer，不走 apiFetch：401 静默不跳转；
     K-250：只认 body，queue_depth=-1 / ahead=null 都按降级展示）。
     纪律：副行必须在 .task-name 单元格内（7 列 grid，多插一格会把「详情/重命名」挤没——T4.97 B1）；
     就地更新（按 data-id 找节点增/改/撤），绝不整表重绘（否则丢滚动位置）。 */
  var queueSnap = null; /* 最近一次 /tasks/queue 快照缓存；拉取失败保留旧值（数字略旧好过没数字） */
  function fetchQueueSnap() {
    var token = ''; try { token = mnGetToken() || ''; } catch (e) { token = ''; }
    return fetch('api/v1/tasks/queue', { headers: { 'Authorization': 'Bearer ' + token } })
      .then(function (resp) { return resp.ok ? resp.json() : null; })
      .then(function (data) {
        if (data && typeof data.queue_depth === 'number') { queueSnap = data; return data; }
        return null;
      })
      .catch(function () { return null; });
  }
  function queueItemOf(id) {
    var items = (queueSnap && queueSnap.items) || [];
    for (var i = 0; i < items.length; i++) {
      if (items[i] && items[i].task_id === id) return items[i];
    }
    return null;
  }
  function queueWaitText(estSeconds) {
    var minutes = Math.ceil(estSeconds / 60);
    return minutes <= 0 ? '不到 1 分钟' : ('约 ' + minutes + ' 分钟');
  }
  /* 渲染期拼行用：只插静态文案与 typeof 核过的数字（ahead/est 是 number 才拼），无接口字符串 → 无转义面 */
  function queueReasonHtml(item) {
    if (state.trash || item.status !== 'PENDING' || !queueSnap) return '';
    var q = queueItemOf(item.id);
    if (!q) return '';
    if (typeof q.ahead !== 'number' || typeof q.est_wait_seconds !== 'number') {
      return '<span class="st-reason js-queue-line">排队中</span>'; /* ahead=null：只显示「排队中」不编数字 */
    }
    return '<span class="st-reason js-queue-line">排队中 · 前面还有 ' + q.ahead + ' 个 · '
      + queueWaitText(q.est_wait_seconds) + '</span>';
  }
  /* 已在 DOM 的行就地刷新副行；非 PENDING 行撤副行；快照里找不到的行保持现状（20s 后自然对齐） */
  function applyQueueLines() {
    if (!queueSnap) return;
    listEl.querySelectorAll('.task-row[data-id]').forEach(function (row) {
      var id = Number(row.getAttribute('data-id'));
      var cell = row.querySelector('.task-name');
      if (!cell) return;
      var existing = cell.querySelector('.js-queue-line');
      var item = null;
      for (var i = 0; i < state.items.length; i++) {
        if (state.items[i] && state.items[i].id === id) { item = state.items[i]; break; }
      }
      if (!item || item.status !== 'PENDING') { if (existing) existing.remove(); return; }
      var q = queueItemOf(id);
      if (!q) return;
      var text = (typeof q.ahead === 'number' && typeof q.est_wait_seconds === 'number')
        ? '排队中 · 前面还有 ' + q.ahead + ' 个 · ' + queueWaitText(q.est_wait_seconds)
        : '排队中';
      if (existing) {
        existing.textContent = text;
      } else {
        var span = document.createElement('span');
        span.className = 'st-reason js-queue-line';
        span.textContent = text;
        cell.appendChild(span);
      }
    });
  }

  /* ===== T4.43：展示名规则 = display_name || ai_title || 清洗文件名 =====
     清洗 = 去常见音视频/字幕扩展名、>60 字截断加省略号；纯 uuid/hash 名不特殊处理（由用户重命名解决）。
     原文件名与溯源不动（display_name 是 task 表独立展示列，V9；ai_title 是 V29 只写一次的 AI 标题）。 */
  var MEDIA_EXT_RE = /\.(mp3|wav|m4a|m4v|aac|ogg|oga|opus|flac|webm|mp4|mov|mkv|avi|wmv|amr|wma|3gp|srt|ass|ssa|txt|md)(\.(tmp|part|temp))?$/i;
  function cleanFileName(raw) {
    if (!raw) return '';
    var n = String(raw).replace(MEDIA_EXT_RE, '');
    return n.length > 60 ? n.slice(0, 60) + '…' : n;
  }
  function displayTitle(item) {
    return item.display_name || item.ai_title || cleanFileName(item.original_name)
      || localName(item.id) || ('任务 ' + item.id);
  }
  /* P6 卡片：可见标题统一加中文引号（只加引号，不硬加模板后缀） */
  function quotedTitle(name) {
    return '“' + name + '”';
  }

  /* P6 卡片：「更新于 夜间 10:42」——从 updated_at 算时段 + 12 小时制时间；缺失/非法 → 「更新于 —」。
     2026-12-20：日期不再进这一行（分组标题已经把自然日期说清），只保留「更新于 <时段> <h:mm>」，
     三类相对日期前缀（相对天数 / 星期几 / 月-日）全部删掉——同一行里两种日期口径最容易读岔。 */
  function hourPeriod(h) {
    if (h < 6) return '凌晨';
    if (h < 9) return '早上';
    if (h < 12) return '上午';
    if (h < 13) return '中午';
    if (h < 18) return '下午';
    if (h < 23) return '夜间';
    return '深夜';
  }
  function fmtTime12(d) {
    var h = d.getHours() % 12;
    if (h === 0) h = 12;
    return h + ':' + pad2(d.getMinutes());
  }
  function fmtUpdated(iso) {
    if (!iso) return '更新于 —';
    var d = new Date(iso);
    if (isNaN(d.getTime())) return '更新于 —';
    return '更新于 ' + hourPeriod(d.getHours()) + ' ' + fmtTime12(d);
  }

  function renderFilterBar() {
    /* T4.97/C1/C2：右侧「回收站」切换按钮（徽标 = trash=true 的 total，不用 /counts）；回收站模式隐藏 FILTERS/RANGES */
    var trashBtn = '<button class="filter-btn trash-toggle' + (state.trash ? ' active' : '') + '" id="trashToggleBtn" type="button" aria-pressed="' + state.trash + '"' +
      ' title="删除的任务在这里保留 30 天，可恢复">回收站' + (trashTotal === null ? '' : '<span class="count-chip">' + trashTotal + '</span>') + '</button>';
    var picked = state.filterLabels.length;
    var fav = '<button class="filter-btn' + (state.filterFavorite ? ' active' : '') + '" id="favoriteFilterBtn" type="button" aria-pressed="' + state.filterFavorite + '">★ 收藏</button>';
    var labelBtn = '<span class="label-multi"><button class="filter-btn' + (picked || state.range ? ' active' : '') + '" id="labelMultiBtn" type="button" aria-expanded="false" aria-haspopup="true">更多筛选' +
      (picked ? ' · ' + picked : '') + '▾</button><span class="label-pop" id="labelPop" hidden></span></span>';
    if (state.trash) { filterBar.innerHTML = trashBtn + fav + labelBtn; refreshLabelOptions(); return; }
    var statusBtns = FILTERS.map(function (f) {
      var n = countFor(f.key);
      return '<button class="filter-btn' + (state.filter === f.key ? ' active' : '') +
        '" data-status="' + f.key + '" aria-pressed="' + (state.filter === f.key) + '">' + f.label +
        (n === null ? '' : '<span class="count-chip">' + n + '</span>') + '</button>';
    }).join('');
    filterBar.innerHTML = statusBtns + fav + labelBtn + trashBtn;
    refreshLabelOptions();
  }

  /* T4.29b→T4.42（K-81）：标签选项 = 当前已加载行的 labels 并集；筛选中的标签不在当前页时保留占位，
     防「下拉显示全部标签但筛选仍生效」的卡死。多选复选框不重建弹层，选中态即时同步 */
  function refreshLabelOptions() {
    var pop = document.getElementById('labelPop');
    if (!pop) return;
    var rangeHtml = '<div class="label-range">' + RANGES.map(function (r) {
      return '<button type="button" class="filter-btn' + (state.range === r.key ? ' active' : '') +
        '" data-range="' + r.key + '" aria-pressed="' + (state.range === r.key) + '">' + r.label + '</button>';
    }).join('') + '</div>';
    var seen = {}, labels = [];
    state.items.forEach(function (i) {
      (i.labels || []).forEach(function (l) {
        if (!seen[l]) { seen[l] = true; labels.push(l); }
      });
    });
    state.filterLabels.forEach(function (l) {
      if (labels.indexOf(l) < 0) labels.unshift(l);
    });
    if (!labels.length) {
      pop.innerHTML = rangeHtml + '<span class="label-hint">时间范围 / 暂无标签（在详情页可添加）</span>';
      return;
    }
    pop.innerHTML = rangeHtml + labels.map(function (l) {
      var on = state.filterLabels.indexOf(l) >= 0;
      return '<label class="label-opt"><input type="checkbox" class="label-opt-box" value="' +
        escapeAttr(l) + '"' + (on ? ' checked' : '') + '>' + escapeHtml(l) + '</label>';
    }).join('');
  }

  /* T4.24：各状态计数（服务端真计数；计数口径 = /tasks/counts 的 GROUP BY，无 200 上限） */
  function countFor(key) {
    if (countState.total === null) return null;
    if (key === '') return String(countState.total);
    if (key === 'ACTIVE') return String(countState.active);
    if (key === 'DONE') return String(countState.done);
    return String(countState.dead);
  }

  function fillMeta() {
    function set(id, v) { var el = document.getElementById(id); if (el) el.textContent = v; }
    if (countState.total !== null) {
      set('mastTotal', String(countState.total));
      set('mastActive', String(countState.active));
      set('mastDone', String(countState.done));
      set('mastDead', String(countState.dead));
    }
  }

  function fetchCounts() {
    getJson('api/v1/tasks/counts').then(function (data) {
      if (data.__httpStatus !== 200) return;
      countState = { total: data.total, active: data.active, done: data.done, dead: data.dead };
      fillMeta();
      renderFilterBar();
    }, function () { /* 计数失败不打扰主列表 */ });
  }

  function fetchTrashCount() { getJson('api/v1/tasks?trash=true&limit=1').then(function (data) { /* T4.97/C1：total（/counts 不含回收站） */
      if (data.__httpStatus === 200) { trashTotal = typeof data.total === 'number' ? data.total : 0; renderFilterBar(); }
    }, function () { /* 失败不打扰主列表 */ });
  }

  /* 页面可见时每 30 秒刷新计数（D-024 精神：轮询只在可见时进行；T4.97 起连同回收站徽标） */
  setInterval(function () {
    if (document.visibilityState === 'visible') { fetchCounts(); fetchTrashCount(); }
  }, 30000);

  /* T4.112：排队副行数据——加载后立即拉一次；有活跃任务（countState.active>0）且可见时每 20 秒刷新 */
  fetchQueueSnap().then(applyQueueLines);
  setInterval(function () {
    if (document.visibilityState === 'visible' && countState.active > 0) {
      fetchQueueSnap().then(applyQueueLines);
    }
  }, 20000);

  /* 拉一页：ACTIVE 合并三个状态（各自 limit=50 第一页，前端去重排序）；其余走单状态 + 游标。
     T4.24：搜索关键词带 q 参数走服务端（不再本地过滤已加载行）
     T4.42：favorite/多标签/时间范围参数化透传（与 status/q 可组合），total 聚合回传 */
  function filterParams() {
    var p = state.filterFavorite ? '&favorite=true' : '';
    state.filterLabels.forEach(function (l) { p += '&label=' + encodeURIComponent(l); });
    var d = rangeDates(state.range);
    if (d.after) p += '&created_after=' + d.after;
    if (d.before) p += '&created_before=' + d.before;
    return p;
  }

  function fetchPage(cursor) {
    var q = state.search ? '&q=' + encodeURIComponent(state.search) : '';
    /* T4.97/C2：回收站模式 q 与 trash 组合；状态/时间参数不传（该模式已隐藏，进入时也已清空） */
    if (state.trash) return getJson('api/v1/tasks?limit=20&trash=true' + q + (cursor ? '&before_id=' + cursor : ''));
    var meta = filterParams();
    if (state.filter === 'ACTIVE') {
      return Promise.all(['PENDING', 'RUNNING', 'RETRYING'].map(function (s) {
        return getJson('api/v1/tasks?status=' + s + '&limit=50' + q + meta);
      })).then(function (results) {
        var seen = {}, merged = [], total = 0;
        results.forEach(function (r) {
          if (typeof r.total === 'number') total += r.total;
          (r.items || []).forEach(function (item) {
            if (!seen[item.id]) { seen[item.id] = true; merged.push(item); }
          });
        });
        merged.sort(function (a, b) { return b.id - a.id; });
        /* __httpStatus: 200 必须带上——loadFirst 以它判定成功（T4.42 首跑踩过：缺了会误走失败态） */
        return { items: merged, next_before_id: null, total: total, __httpStatus: 200 };
      });
    }
    var url = 'api/v1/tasks?limit=20' +
      (state.filter ? '&status=' + state.filter : '') + q + meta +
      (cursor ? '&before_id=' + cursor : '');
    return getJson(url);
  }

  /* P6 卡片：标题加引号；右侧「详情/重命名」收进 ⋮ 菜单（保留原链接/事件），回收站行仍是恢复/彻底删除。 */
  function rowHtml(item) {
    var name = displayTitle(item);
    var shownName = quotedTitle(name);
    /* T4.29：星标（favorite 为列表接口只增字段）；chips 只显示 keywords 前 3（不再有 template/labels/+N） */
    var star = item.favorite ? '<span class="fav-star" title="已收藏">★</span>' : '';
    var checkbox = '<span class="row-check-cell"><input type="checkbox" class="row-check" data-id="' + item.id + '"' +
      ((state.selectAll ? !state.excluded[item.id] : !!state.checked[item.id]) ? ' checked' : '') +
      ' aria-label="选择任务 #' + item.id + '"></span>'; /* T4.56：全选态勾选框反映操作集合（未排除=勾上）；勾选不再限于 DEAD */
    /* T4.97/C2：回收站行——标题纯文本（详情接口 404，不给详情链接）；task-side 换恢复/彻底删除 */
    var titleHtml = state.trash ? '<span class="task-title" data-task-id="' + item.id + '">' + escapeHtml(shownName) + '</span>'
      : '<span class="task-title"><a href="task.html?id=' + item.id + '" class="task-detail-link" data-task-id="' + item.id +
        '" data-task-name="' + escapeAttr(name) + '" aria-label="查看任务 #' + item.id + ' 详情">' + escapeHtml(shownName) + '</a></span>';
    var sideHtml = state.trash
      ? '<button type="button" class="linkish js-trash-restore" data-id="' + item.id + '" aria-label="恢复任务 #' + item.id + '">恢复</button>' +
        '<button type="button" class="linkish js-trash-purge" data-id="' + item.id + '" aria-label="彻底删除任务 #' + item.id + '">彻底删除</button>'
      : '<span class="row-menu-wrap">' +
        '<button type="button" class="row-menu-btn js-row-menu" data-menu-id="' + item.id + '"' +
        ' aria-haspopup="true" aria-expanded="false" aria-label="任务 #' + item.id + ' 更多操作">⋮</button>' +
        '<span class="row-menu" hidden>' +
        '<a href="task.html?id=' + item.id + '" class="task-detail-link" data-task-id="' + item.id + '" data-task-name="' + escapeAttr(name) +
        '" aria-label="查看任务 #' + item.id + ' 详情">详情</a>' +
        '<button type="button" class="linkish js-rename" data-rename-id="' + item.id + '" aria-label="重命名任务 #' + item.id + '">重命名</button>' +
        '<button type="button" class="linkish danger js-delete" data-delete-id="' + item.id + '" aria-label="删除任务 #' + item.id + '">删除</button>' +
        '</span></span>';
    var subHtml = identityHtml(item);
    /* T4.97/C2 回收站说明行（days_left 缺失不夸口） */
    var trashNote = state.trash ? (typeof item.days_left !== 'number' ? '<span class="trash-note">回收站内</span>'
      : '<span class="trash-note">回收站内 · 剩余 ' + Number(item.days_left) + ' 天自动清理</span>') : '';
    return '<article class="task-row" data-id="' + item.id + '">' + checkbox +
      '<div class="task-main">' +
      '<div class="task-head"><span class="task-name">' + star + titleHtml + queueReasonHtml(item) + '</span>' +
      '<span class="st"><i class="st-dot ' + stDotClass(item.status) + '"></i>' + statusText(item.status) + '</span></div>' +
      (subHtml ? '<div class="task-sub">' + subHtml + '</div>' : '') +
      summaryHtml(item) + failureReasonHtml(item) + trashNote +
      '<div class="task-meta">' +
      '<span class="task-updated">' + fmtUpdated(item.updated_at) + '</span>' +
      '</div></div>' +
      '<span class="task-side">' + sideHtml + '</span></article>';
  }

  var EMPTY_ICON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
    '<path d="M22 8v6a2 2 0 0 1-2 2H8l-4 4V6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/></svg>';

  function emptyHtml() {
    if (state.trash) return '<div class="empty-state">' + EMPTY_ICON + /* T4.97/C2 回收站空态（默认空态不变，C6） */
      '<h2 class="empty-title">回收站是空的</h2><p>删除的任务会在这里保留 30 天，期间可随时恢复</p></div>';
    return '<div class="empty-state">' + EMPTY_ICON +
      '<h2 class="empty-title">这里还没有任务</h2><p>换一个筛选条件，或提交第一个音/视频文件开始转写</p>' +
      '<a class="btn-secondary" href="index.html">去提交文件</a></div>';
  }

  /* T4.42：有筛选但 0 条 → 无结果态（可就地清除筛选）；与「还没有任务」空态区分 */
  function noResultHtml() {
    return '<div class="empty-state">' + EMPTY_ICON +
      '<h2 class="empty-title">没有匹配的结果</h2><p>当前筛选组合下没有任务，试着放宽条件</p>' +
      '<button type="button" class="btn-secondary js-clear-filters">清除筛选</button></div>';
  }

  function emptyOfflineHtml() {
    return '<div class="empty-state">' + EMPTY_ICON +
      '<h2 class="empty-title">服务暂时不可用</h2><p>请确认服务端已启动，然后刷新重试</p>' +
      '<a class="btn-secondary" href="tasks.html">刷新重试</a></div>';
  }

  /* escapeHtml/escapeAttr 已收敛到共享 escape.js（T4.59，五页一份）；
     属性上下文一律 escapeAttr（在 escapeHtml 上再转引号），防 `?label=x" onfocus=alert(1)` 击穿属性 */

  /* ===== 2026-12-20：台账按自然日期分组（替代原来四个相对时间档位的滚动窗口）=====
     分组键 = 本地自然日 'YYYY-MM-DD'；标题 = 「M月D日 星期X」，今天额外加前缀「今天 · 」。
     行数据本身按 id 倒序（接口口径），自然日键随行递减，分组顺序即日期倒序，无需再排序。 */
  var WEEKDAYS = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];

  function dateKeyOf(d) { return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()); }

  function dateGroupOf(iso) {
    if (!iso) return 'unknown';
    var d = new Date(iso);
    if (isNaN(d.getTime())) return 'unknown';
    return dateKeyOf(d);
  }

  function groupTitleOf(key) {
    if (key === 'unknown') return '日期未知';
    var parts = key.split('-');
    var d = new Date(Number(parts[0]), Number(parts[1]) - 1, Number(parts[2]));
    var label = (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + WEEKDAYS[d.getDay()];
    return key === dateKeyOf(new Date()) ? '今天 · ' + label : label;
  }

  function groupedRowsHtml() {
    var html = '', last = null;
    state.items.forEach(function (item) {
      var g = dateGroupOf(item.created_at);
      if (g !== last) { html += '<div class="group-head">' + groupTitleOf(g) + '</div>'; last = g; }
      html += rowHtml(item);
    });
    return html;
  }

  /* 无变化不重绘（避免 3s 轮询整块闪烁）；勾选/重试等本地状态变化仍走 render() */
  function renderKey() {
    return state.trash + '|' + state.filter + '|' + state.filterFavorite + '|' + state.filterLabels.join(',') + '|' +
      state.range + '|' + state.total + '|' + state.search + '|' +
      state.items.map(function (i) { return i.id + ':' + i.status; }).join(',');
  }

  /* T4.42：是否有生效筛选（决定空态/无结果两种呈现） */
  function hasActiveFilters() {
    return !!(state.search || state.filter || state.filterLabels.length || state.range || state.filterFavorite);
  }

  /* ===== T4.42：已选条件胶囊（可单个移除）+ 清除筛选 =====
     缺陷修复③：值走 data-clear-value（escapeAttr），JS 用 dataset 读取——不再用分隔符切割，
     标签含 `:`（如「会议:复盘」）也能正确移除 */
  function chipHtml(kind, arg, text) {
    return '<span class="chip"><span class="chip-text">' + escapeHtml(text) + '</span>' +
      '<button type="button" class="chip-x" data-clear-kind="' + kind + '"' +
      (arg !== null ? ' data-clear-value="' + escapeAttr(arg) + '"' : '') +
      ' aria-label="移除筛选：' + escapeAttr(text) + '">×</button></span>';
  }

  function renderActiveChips() {
    var chips = '';
    if (state.range) {
      var r = RANGES.filter(function (x) { return x.key === state.range; })[0];
      chips += chipHtml('range', null, '时间 · ' + (r ? r.label : state.range));
    }
    if (state.filter) {
      var f = FILTERS.filter(function (x) { return x.key === state.filter; })[0];
      chips += chipHtml('status', null, '状态 · ' + (f ? f.label : state.filter));
    }
    state.filterLabels.forEach(function (l) { chips += chipHtml('label', l, '标签 · ' + l); });
    if (state.filterFavorite) chips += chipHtml('favorite', null, '收藏');
    if (state.search) chips += chipHtml('q', null, '搜索 · ' + state.search);
    var any = !!(state.range || state.filter || state.filterLabels.length || state.filterFavorite || state.search);
    document.getElementById('activeChips').innerHTML =
      chips + (any ? '<button type="button" class="clear-all js-clear-filters">清除筛选</button>' : '');
  }

  function clearAllFilters() {
    state.filter = ''; state.range = ''; state.filterLabels = [];
    state.filterFavorite = false; state.search = '';
    searchInput.value = '';
    clearSelection();
    retryResult.textContent = '';
    applyFilters();
  }

  /* 筛选变化统一入口：重建筛选条/胶囊 → 写 URL → 重拉第一页 */
  function applyFilters() {
    renderFilterBar();
    renderActiveChips();
    syncUrl();
    lastRenderKey = null;
    loadFirst(false);
  }

  function render(force) {
    var count = state.checkedCount;
    var key = renderKey();
    if (!force && key === lastRenderKey) { scheduleRefresh(); return; }
    lastRenderKey = key;
    /* 操作条：DEAD 筛选（重试场景）或存在失败任务（清空场景）或有勾选/全选（导出/删除场景）时出现；
       T4.97/C3：回收站模式换成 恢复所选/彻底删除所选/清空回收站三按钮（有行即显示，清空不依赖勾选） */
    if (state.trash) {
      retryBar.style.display = state.items.length ? 'flex' : 'none';
      retryBtn.style.display = exportBtn.style.display = deleteBtn.style.display = deleteFailedBtn.style.display = 'none';
      restoreBtn.style.display = purgeBtn.style.display = purgeAllBtn.style.display = '';
      restoreBtn.disabled = purgeBtn.disabled = !hasSelection(); purgeAllBtn.disabled = false;
    } else {
      retryBar.style.display = state.items.length &&
        (state.filter === 'DEAD' || count > 0 || countState.dead > 0 || state.selectAll) ? 'flex' : 'none';
      retryBtn.style.display = state.filter === 'DEAD' ? '' : 'none'; /* 重试只对 DEAD 开放（语义不变） */
      deleteFailedBtn.style.display = countState.dead > 0 ? '' : 'none'; /* T4.21：无失败任务时隐藏 */
      restoreBtn.style.display = purgeBtn.style.display = purgeAllBtn.style.display = 'none'; exportBtn.style.display = deleteBtn.style.display = '';
    }
    /* T4.53 缺陷3：全选=当前筛选内全部——total 拿不到就禁用全选（不猜）；勾态 = 全选态 或 已加载全勾 */
    checkAllEl.disabled = state.total === null;
    checkAllEl.checked = state.selectAll || (count > 0 && count === state.items.length);
    retryBtn.disabled = !hasSelection(); /* T4.56：三个批量按钮统一"实际可执行集合是否为空"判据 */
    exportBtn.disabled = !hasSelection();
    deleteBtn.disabled = !hasSelection();
    /* T4.53 缺陷3 + T4.56：全选态在操作条明示数量（N = state.total；有排除时显示 N-M 与排除数） */
    var selHintText = '';
    if (state.selectAll && state.total !== null) {
      var excludedCount = Object.keys(state.excluded).length;
      selHintText = excludedCount > 0
        ? '已选 ' + (state.total - excludedCount) + ' 条（已排除 ' + excludedCount + ' 条）'
        : '已选全部 ' + state.total + ' 条（筛选内）';
    }
    document.getElementById('selHint').textContent = selHintText;
    /* T4.42：计数行「共 N 条 · 已加载 M 条」（N = 当前筛选组合 total；未拿到不显示） */
    var rc = document.getElementById('resultCount');
    if (state.total !== null) {
      rc.textContent = '共 ' + state.total + ' 条 · 已加载 ' + state.items.length + ' 条';
      rc.style.display = '';
    } else {
      rc.style.display = 'none';
    }
    document.getElementById('searchNote').textContent = state.search
      ? '服务端搜索 · 匹配 ' + state.items.length + (state.cursor ? '+' : '') + ' 条。'
      : '';
    if (!state.items.length) {
      listEl.innerHTML = hasActiveFilters() ? noResultHtml() : emptyHtml();
    } else {
      listEl.innerHTML = groupedRowsHtml();
    }
    moreBtn.style.display = state.cursor ? 'inline-flex' : 'none';
    listEl.querySelectorAll('.row-check').forEach(function (box) {
      box.addEventListener('change', function () {
        var id = box.getAttribute('data-id');
        if (state.selectAll) {
          /* T4.56：全选态下勾选框 = "排除"开关——取消勾选→排除该行，重新勾选→恢复包含；不碰 checked/计数 */
          if (box.checked) { delete state.excluded[id]; }
          else { state.excluded[id] = true; }
        } else if (box.checked) {
          state.checked[id] = true; state.checkedCount++;
        } else {
          delete state.checked[id];
          state.checkedCount = Math.max(0, state.checkedCount - 1); /* T4.56：兜底不为负（正常路径递减已配对） */
        }
        render(true); /* 勾选影响操作条状态，强制重绘 */
      });
    });
    listEl.querySelectorAll('.js-clear-filters').forEach(function (btn) {
      btn.addEventListener('click', clearAllFilters);
    });
    refreshLabelOptions(); /* T4.29b：数据到位即刷新标签下拉（不等 30s 计数刷新） */
    applyQueueLines(); /* T4.112：重绘后按缓存就地补排队副行（innerHTML 重建会抹掉，20s 数据节流期间也要显示） */
    scheduleRefresh();
  }

  function loadFirst(isRefresh) {
    state.cursor = null;
    fetchPage(null).then(function (data) {
      if (data.__httpStatus !== 200) { renderFallback(); return; }
      state.items = data.items || [];
      state.cursor = data.next_before_id || null;
      state.total = typeof data.total === 'number' ? data.total : null;
      render(isRefresh !== true);
      scheduleRefresh();
    });
  }

  function loadMore() {
    if (!state.cursor) return;
    moreBtn.disabled = true;
    fetchPage(state.cursor).then(function (data) {
      moreBtn.disabled = false;
      if (data.__httpStatus !== 200) return;
      state.items = state.items.concat(data.items || []);
      state.cursor = data.next_before_id || null;
      if (typeof data.total === 'number') state.total = data.total;
      render(true);
    });
  }

  /* 未完成任务存在时每 3 秒刷新（D-024）；保持当前筛选，勾选状态按 id 保留 */
  function scheduleRefresh() {
    var busy = state.items.some(function (item) {
      return item.status === 'PENDING' || item.status === 'RUNNING' || item.status === 'RETRYING';
    });
    if (busy && !timer) {
      timer = setTimeout(function () { timer = null; loadFirst(true); }, 3000);
    }
  }

  function renderFallback() {
    lastRenderKey = null;
    var index = loadTaskIndex();
    listEl.innerHTML = index.length
      ? '<p class="hint">服务暂时不可用，以下为本浏览器上次提交的缓存：</p>' +
        index.map(function (item) {
          return '<article class="task-row task-row-lite"><div class="task-main">' +
            '<span class="task-name"><span class="task-title"><a href="task.html?id=' + item.id + '" class="task-detail-link" data-task-id="' + item.id +
            '" data-task-name="' + escapeHtml(item.name).replace(/"/g, '&quot;') + '">' + escapeHtml(item.name) + '</a></span></span>' +
            '<div class="task-meta"><span class="task-no">#' + item.id + '</span></div></div>' +
            '<span class="task-side"><a href="task.html?id=' + item.id + '" class="task-detail-link" data-task-id="' + item.id +
            '" data-task-name="' + escapeHtml(item.name).replace(/"/g, '&quot;') + '">详情</a></span></article>';
        }).join('')
      : emptyOfflineHtml();
  }

  function doBatchRetry() {
    if (batchBusy) return;
    setBatchBusy(true);
    retryResult.textContent = '准备中…';
    resolveSelectedIds().then(function (ids) {
      if (!ids.length) { setBatchBusy(false); retryResult.textContent = ''; return; }
      /* 服务端 RetryRequest 限 1..20 个 id：按筛选全集分块 20/批（T4.53 缺陷3） */
      var batches = [];
      for (var i = 0; i < ids.length; i += 20) {
        batches.push(ids.slice(i, i + 20));
      }
      retryResult.textContent = '重试中… 0/' + ids.length;
      var retriedAll = [], skippedAll = [], done = 0;
      function next() {
        if (done >= batches.length) {
          var skipped = skippedAll.map(function (s) {
            return '#' + s.id + ' ' + (s.reason === 'NOT_DEAD' ? '非失败状态' : '不存在');
          }).join('、');
          retryResult.textContent = '已重试 ' + retriedAll.length + ' 个' +
            (skippedAll.length ? '；跳过：' + skipped : '');
          resetSelection();
          setTimeout(function () { loadFirst(false); }, 800);
          return;
        }
        postJson('api/v1/tasks/retry', { ids: batches[done] }).then(function (data) {
          done++;
          if (data.__httpStatus === 200) {
            retriedAll = retriedAll.concat(data.retried || []);
            skippedAll = skippedAll.concat(data.skipped || []);
            retryResult.textContent = '重试中… ' + Math.min(done * 20, ids.length) + '/' + ids.length;
            next();
          } else {
            /* 任一请求失败立即中止，不静默吞掉剩余块 */
            setBatchBusy(false);
            retryResult.textContent = '失败（' + (data.message || ('HTTP ' + data.__httpStatus)) +
              '）· 已中止，剩余任务未重试';
          }
        });
      }
      next();
    }, function (err) {
      setBatchBusy(false);
      retryResult.textContent = '收集失败（' + (err && err.message ? err.message : '未知错误') + '），已中止';
    });
  }

  /* ===== T4.43：行内重命名（PATCH /api/v1/tasks/{id}）——回车保存 / ESC 取消 / 失焦保存；
     K-80：成功后回读详情再更新本地行；失败 toast + 还原。display_name 是独立展示列，
     原文件名与溯源不动 ===== */
  function startRowRename(id) {
    var row = listEl.querySelector('.task-row[data-id="' + id + '"]');
    if (!row || row.querySelector('.rename-input')) return;
    var item = state.items.filter(function (i) { return i.id === id; })[0];
    if (!item) return;
    var title = row.querySelector('.task-title');
    if (!title) return;
    var current = item.display_name || '';
    var wrap = document.createElement('span');
    wrap.className = 'rename-wrap';
    wrap.innerHTML = '<input type="text" class="rename-input" maxlength="120" ' +
      'value="' + escapeAttr(current) + '" aria-label="重命名任务 #' + id + '（回车保存，ESC 取消）">' +
      '<button type="button" class="btn-secondary js-rename-save">保存</button>' +
      '<button type="button" class="btn-secondary js-rename-cancel">取消</button>';
    title.innerHTML = '';
    title.appendChild(wrap);
    var input = wrap.querySelector('.rename-input');
    var settled = false;
    input.focus();
    input.select();
    function finish(mode) {
      if (settled) return;
      settled = true;
      if (mode === 'cancel') { render(true); return; }
      saveRename(id, input.value, current);
    }
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { e.preventDefault(); finish('save'); }
      else if (e.key === 'Escape') { finish('cancel'); }
    });
    input.addEventListener('blur', function (e) {
      /* 焦点移入保存/取消按钮时不抢跑，交给按钮 click（点取消必须真取消） */
      if (e.relatedTarget && wrap.contains(e.relatedTarget)) return;
      finish('save');
    });
    wrap.querySelector('.js-rename-save').addEventListener('click', function () { finish('save'); });
    wrap.querySelector('.js-rename-cancel').addEventListener('click', function () { finish('cancel'); });
  }

  function saveRename(id, value, original) {
    var v = String(value == null ? '' : value).trim();
    if (v === original) { render(true); return; } /* 无变化 = 直接还原（不发请求） */
    sendJson('api/v1/tasks/' + id, 'PATCH', { display_name: v }).then(function (data) {
      if (data.__httpStatus !== 200) {
        mnDrawerToast('重命名失败：' + (data.message || ('HTTP ' + data.__httpStatus)));
        render(true); /* 失败还原（本地未动，行回到旧名） */
        return;
      }
      /* K-80：PATCH 成功后回读详情，以服务端落库值为准更新列表行 */
      getJson('api/v1/tasks/' + id).then(function (detail) {
        var item = state.items.filter(function (i) { return i.id === id; })[0];
        if (item && detail && detail.__httpStatus === 200) {
          item.display_name = detail.display_name || null;
        }
        render(true);
        mnDrawerToast('已重命名');
      }, function () {
        /* 回读失败用 PATCH 响应兜底（已落库，仅展示层保守） */
        var item = state.items.filter(function (i) { return i.id === id; })[0];
        if (item) item.display_name = v || null;
        render(true);
        mnDrawerToast('已重命名');
      });
    }, function () {
      mnDrawerToast('重命名失败：服务暂时不可用');
      render(true);
    });
  }

  /* 重命名入口（事件委托：行随筛选/翻页重建，委托不重绑） */
  listEl.addEventListener('click', function (e) {
    var btn = e.target.closest('.js-rename');
    if (!btn) return;
    e.preventDefault();
    closeRowMenus();
    startRowRename(Number(btn.getAttribute('data-rename-id')));
  });

  /* P6 卡片：⋮ 菜单（详情/重命名收进菜单；事件委托，一次只开一个） */
  /* D-424：⋮ 菜单里的「删除」——确认后软删除到回收站（30 天可恢复） */
  listEl.addEventListener('click', function (e) {
    var btn = e.target.closest('.js-delete');
    if (!btn) return;
    e.preventDefault();
    closeRowMenus();
    var id = Number(btn.getAttribute('data-delete-id'));
    confirmDialog({
      title: '删除任务',
      desc: '删除后进入回收站，保留 30 天，期间可恢复',
      okText: '删除'
    }).then(function (yes) {
      if (!yes) return;
      postJson('api/v1/tasks/delete', { ids: [id] }).then(function (data) {
        if (data.__httpStatus === 200) {
          mnDrawerToast('已移入回收站');
          lastRenderKey = null;
          loadFirst(false);
          fetchTrashCount();
        } else {
          mnDrawerToast('删除失败：' + (data.message || ('HTTP ' + data.__httpStatus)));
        }
      }, function () {
        mnDrawerToast('删除失败：服务暂时不可用');
      });
    });
  });

  function closeRowMenus() {
    listEl.querySelectorAll('.row-menu-wrap .row-menu').forEach(function (menu) {
      menu.hidden = true;
      var btn = menu.parentNode.querySelector('.js-row-menu');
      if (btn) btn.setAttribute('aria-expanded', 'false');
    });
  }
  listEl.addEventListener('click', function (e) {
    var btn = e.target.closest('.js-row-menu');
    if (!btn) return;
    e.preventDefault();
    var menu = btn.parentNode.querySelector('.row-menu');
    if (!menu) return;
    var willOpen = menu.hidden;
    closeRowMenus();
    menu.hidden = !willOpen;
    btn.setAttribute('aria-expanded', String(willOpen));
  });

  /* ===== T4.42：筛选条事件（时间范围 / 状态 / 收藏 / 标签多选弹层） ===== */
  function closeLabelPop() {
    var pop = document.getElementById('labelPop');
    var btn = document.getElementById('labelMultiBtn');
    if (pop && !pop.hidden) { pop.hidden = true; }
    if (btn) btn.setAttribute('aria-expanded', 'false');
  }

  filterBar.addEventListener('click', function (e) {
    var btn = e.target.closest('.filter-btn');
    if (!btn) return;
    if (btn.id === 'labelMultiBtn') { /* 标签多选弹层开关（点外面/ESC 关闭） */
      var pop = document.getElementById('labelPop');
      var opening = pop.hidden;
      pop.hidden = !opening;
      btn.setAttribute('aria-expanded', String(opening));
      return;
    }
    if (btn.id === 'favoriteFilterBtn') { /* T4.29：收藏开关（独立于状态筛选） */
      state.filterFavorite = !state.filterFavorite;
      clearSelection();
      retryResult.textContent = '';
      applyFilters();
      return;
    }
    var range = btn.getAttribute('data-range');
    if (range !== null) {
      state.range = range;
      clearSelection();
      retryResult.textContent = '';
      applyFilters();
      return;
    }
    state.filter = btn.getAttribute('data-status');
    clearSelection();
    retryResult.textContent = '';
    applyFilters();
  });

  /* 标签多选：复选切换走轻路径（不重建弹层，可连续多选） */
  filterBar.addEventListener('change', function (e) {
    if (!e.target.classList.contains('label-opt-box')) return;
    var v = e.target.value;
    var i = state.filterLabels.indexOf(v);
    if (e.target.checked && i < 0) state.filterLabels.push(v);
    if (!e.target.checked && i >= 0) state.filterLabels.splice(i, 1);
    clearSelection();
    var btn = document.getElementById('labelMultiBtn');
    if (btn) {
      var picked = state.filterLabels.length;
      btn.innerHTML = '更多筛选' + (picked ? ' · ' + picked : '') + '▾';
      btn.classList.toggle('active', picked > 0);
      btn.setAttribute('aria-pressed', String(picked > 0));
    }
    syncUrl();
    renderActiveChips();
    lastRenderKey = null;
    loadFirst(false);
  });

  /* 点弹层外关闭（标签下拉 / ⋮ 菜单同口径） */
  document.addEventListener('click', function (e) {
    if (!e.target.closest || !e.target.closest('.label-multi')) closeLabelPop();
    if (!e.target.closest || !e.target.closest('.row-menu-wrap')) closeRowMenus();
  });
  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape') { closeLabelPop(); closeRowMenus(); }
  });

  /* 已选胶囊：单个移除（dataset 读 kind/value，无分隔符歧义）/ 清除筛选（事件委托，胶囊随筛选重建） */
  document.getElementById('activeChips').addEventListener('click', function (e) {
    var clearBtn = e.target.closest('[data-clear-kind]');
    if (clearBtn) {
      var kind = clearBtn.dataset.clearKind, arg = clearBtn.dataset.clearValue;
      if (kind === 'range') state.range = '';
      else if (kind === 'status') state.filter = '';
      else if (kind === 'label') {
        var i = state.filterLabels.indexOf(arg);
        if (i >= 0) state.filterLabels.splice(i, 1);
      } else if (kind === 'favorite') state.filterFavorite = false;
      else if (kind === 'q') { state.search = ''; searchInput.value = ''; }
      clearSelection();
      retryResult.textContent = '';
      applyFilters();
      return;
    }
    if (e.target.closest('.js-clear-filters')) clearAllFilters();
  });
  checkAllEl.addEventListener('change', function () {
    clearSelection();
    /* T4.53 缺陷3：全选=当前筛选内全部（不再只勾已加载行）——实际 id 集合在动作触发时由
       resolveSelectedIds() 按当前筛选翻页收集；total 为 null 时 render() 已禁用本框 */
    state.selectAll = checkAllEl.checked;
    render(true);
  });
  retryBtn.addEventListener('click', doBatchRetry);
  moreBtn.addEventListener('click', loadMore);

  /* ===== T4.21（D-115）+ T4.53：删除所选（≤100/批分批调 POST /tasks/delete）+ 清空失败任务 =====
     二次确认改站内弹窗（缺陷1）；成功后不再报成功条数文案（缺陷2）；全选=当前筛选内全部（缺陷3）。
     批量动作共用 resolveSelectedIds()：selectAll 时按当前筛选翻页收集全部 id，任一页失败立即中止。 */
  var DELETE_CONFIRM_NOTE = '删除后不可恢复，已用配额不退还';
  var batchBusy = false; /* T4.53：收集/删除期间防重入 */

  function setBatchBusy(on) {
    batchBusy = on;
    retryBtn.disabled = on;
    exportBtn.disabled = on;
    deleteBtn.disabled = on;
    deleteFailedBtn.disabled = on;
    restoreBtn.disabled = purgeBtn.disabled = on || !hasSelection(); purgeAllBtn.disabled = on; /* T4.97 busy 判定 */
    checkAllEl.disabled = on || state.total === null;
  }

  function resetSelection() {
    clearSelection();
    document.getElementById('selHint').textContent = '';
  }

  /* confirmDialog 已抽到共享文件 confirm.js（T4.57：两页共用一份实现，R4 不重复）；
     引入顺序见 <head> 的 <script src="confirm.js">，本页所有调用点行为与 T4.53/T4.56 验收版一致。 */

  /* 收集将要操作的 id 集合（T4.53 缺陷3 + T4.56）：手动勾选 → 直接返回；
     全选 → 按当前筛选参数（与 filterParams 同源）以 limit=50 + before_id 游标翻页收集全部，
     ACTIVE 按三状态分别翻页去重，然后剔除 excluded（被单独取消的行）；任一页失败立即 reject。
     服务端 MAX_LIMIT=50 是硬拒绝（400），不是 clamp——错误 limit 走统一失败中止路径（D① 已验证）。 */
  function resolveSelectedIds() {
    if (!state.selectAll) {
      return Promise.resolve(Object.keys(state.checked).map(Number).sort(function (a, b) { return a - b; }));
    }
    var q = state.search ? '&q=' + encodeURIComponent(state.search) : '';
    var meta = state.trash ? '&trash=true' : filterParams(); /* T4.97/C3：回收站全选 = 回收站筛选集合内全部 */
    function collect(status) {
      var ids = [], seen = {}, cursor = null;
      function step() {
        var url = 'api/v1/tasks?limit=50' +
          (status ? '&status=' + status : '') + q + meta +
          (cursor ? '&before_id=' + cursor : '');
        return getJson(url).then(function (data) {
          if (data.__httpStatus !== 200) {
            throw new Error(data.message || ('HTTP ' + data.__httpStatus));
          }
          (data.items || []).forEach(function (item) {
            if (!seen[item.id]) { seen[item.id] = true; ids.push(item.id); }
          });
          retryResult.textContent = '准备中… 已收集 ' + ids.length + '/' +
            (typeof data.total === 'number' ? data.total : '?') + ' 条';
          cursor = data.next_before_id || null;
          if (cursor) { return step(); }
        });
      }
      return step().then(function () { return ids; });
    }
    var exclude = state.excluded;
    function withoutExcluded(list) {
      return list.filter(function (id) { return !exclude[id]; })
        .sort(function (a, b) { return a - b; });
    }
    if (state.filter === 'ACTIVE') {
      return Promise.all(['PENDING', 'RUNNING', 'RETRYING'].map(function (s) { return collect(s); }))
        .then(function (parts) {
          var seen = {}, ids = [];
          parts.forEach(function (part) {
            part.forEach(function (id) { if (!seen[id]) { seen[id] = true; ids.push(id); } });
          });
          return withoutExcluded(ids);
        });
    }
    return collect(state.filter || null).then(withoutExcluded);
  }

  function deleteSelected() {
    if (batchBusy) return;
    setBatchBusy(true);
    retryResult.textContent = '准备中…';
    resolveSelectedIds().then(function (ids) {
      if (!ids.length) { setBatchBusy(false); retryResult.textContent = ''; return; }
      /* 收集数与「total - 排除数」对不上 = 有页没拉全：宁可中止也不删（负向对照 D② 口径，T4.56 计入排除） */
      var expected = (state.selectAll && state.total !== null)
        ? state.total - Object.keys(state.excluded).length : null;
      if (expected !== null && ids.length !== expected) {
        setBatchBusy(false);
        retryResult.textContent = '收集到 ' + ids.length + ' 条与应选 ' + expected +
          ' 条不一致，已中止删除（请刷新后重试）';
        return;
      }
      confirmDialog({
        title: '删除确认',
        desc: '删除所选 ' + ids.length + ' 个任务？' + DELETE_CONFIRM_NOTE,
        okText: '删除'
      }).then(function (yes) {
        if (!yes) { setBatchBusy(false); render(true); return; }
        var all = [], done = 0, batches = [];
        for (var i = 0; i < ids.length; i += 100) {
          batches.push(ids.slice(i, i + 100));
        }
        retryResult.textContent = '删除中… 0/' + ids.length;
        function next() {
          if (done >= batches.length) {
            var skipped = all.filter(function (r) { return !r.deleted; }).map(function (r) {
              return '#' + r.id + ' ' + (r.reason === 'TASK_BUSY' ? '进行中' : '不存在');
            }).join('、');
            /* T4.53 缺陷2：不再出现成功条数文案；全部成功清空提示；确有跳过时才说明 */
            retryResult.textContent = skipped ? '部分未删除：' + skipped : '';
            resetSelection();
            lastRenderKey = null;
            loadFirst(false); fetchTrashCount(); /* 就地刷新 + T4.97 回收站徽标同步 */
            return;
          }
          postJson('api/v1/tasks/delete', { ids: batches[done] }).then(function (data) {
            done++;
            if (data.__httpStatus === 200 && data.results) {
              all = all.concat(data.results);
              retryResult.textContent = '删除中… ' + Math.min(done * 100, ids.length) + '/' + ids.length;
              next();
            } else {
              /* 任一批失败立即中止：已删部分如实保留，不带着缺 id 的清单继续删 */
              setBatchBusy(false);
              retryResult.textContent = '删除失败（' + (data.message || ('HTTP ' + data.__httpStatus)) +
                '）· 已中止，剩余任务未删除';
            }
          });
        }
        next();
      });
    }, function (err) { setBatchBusy(false); retryResult.textContent = '收集失败（' + (err && err.message ? err.message : '未知错误') + '），已中止删除'; });
  }

  function deleteFailedAll() {
    if (batchBusy) return;
    /* 清空失败任务作用于服务端全部 DEAD（/tasks/delete-failed 无 ids 参数），与全选态无关 */
    confirmDialog({
      title: '清空确认',
      desc: '清空全部失败（DEAD）任务？' + DELETE_CONFIRM_NOTE,
      okText: '清空'
    }).then(function (yes) {
      if (!yes) return;
      setBatchBusy(true);
      postJson('api/v1/tasks/delete-failed', {}).then(function (data) {
        setBatchBusy(false);
        if (data.__httpStatus === 200) {
          /* T4.53 缺陷2：不再出现成功条数文案 */
          resetSelection();
          lastRenderKey = null;
          loadFirst(false); fetchTrashCount(); /* T4.97 回收站徽标同步 */
        } else {
          retryResult.textContent = '清空失败（' + (data.message || ('HTTP ' + data.__httpStatus)) + '）';
        }
      });
    });
  }
  deleteBtn.addEventListener('click', deleteSelected);
  deleteFailedBtn.addEventListener('click', deleteFailedAll);

  /* ===== T4.97/C4：回收站动作 ===== 恢复无确认框（可逆）；彻底删/清空走 confirmDialog（文案按卡面含「不可恢复」「已用配额不退还」）；
     批量彻底删 20/批串行、任一批失败立即中止（口径同 deleteSelected） */
  function refreshAfterTrashAction() { /* 动作后统一就地刷新 + 徽标同步（不等 30s） */
    clearSelection(); retryResult.textContent = ''; lastRenderKey = null; loadFirst(false); fetchTrashCount();
  }
  function trashToast(data, okText) { /* 200/404/其它三态提示（恢复与彻底删共用） */
    mnDrawerToast(data.__httpStatus === 200 ? okText : data.__httpStatus === 404 ? '任务已不在这里'
      : (okText === '已恢复' ? '恢复失败：' : '删除失败：') + (data.message || ('HTTP ' + data.__httpStatus)));
  }

  function restoreOne(id) { /* C4：单条恢复无确认框（可逆）；404 = 已被清理或并发恢复 */
    sendJson('api/v1/tasks/' + id + '/restore', 'POST', {}).then(function (data) { trashToast(data, '已恢复'); refreshAfterTrashAction();
    }, function () { mnDrawerToast('恢复失败：服务暂时不可用'); });
  }

  function trashConfirm(desc, okText) { /* 三个不可逆动作共用确认框骨架（文案逐字按卡面） */
    return confirmDialog({ title: okText === '清空' ? '清空回收站确认' : '彻底删除确认', desc: desc, okText: okText }); }

  function purgeOne(id) {
    trashConfirm('彻底删除任务 #' + id + '？删除后不可恢复（转写、纪要、原音频一并删除），已用配额不退还。', '彻底删除').then(function (yes) { if (!yes) return;
      sendJson('api/v1/tasks/' + id + '/purge', 'DELETE').then(function (data) {
        trashToast(data, '已彻底删除'); refreshAfterTrashAction();
      }, function () { mnDrawerToast('删除失败：服务暂时不可用'); });
    });
  }

  function restoreSelected() { /* C4：批量恢复——后端 batch-restore 限 1..100，全选大集合分批；restored=false 聚合一处 */
    if (batchBusy) return;
    setBatchBusy(true); retryResult.textContent = '准备中…';
    resolveSelectedIds().then(function (ids) {
      if (!ids.length) { setBatchBusy(false); retryResult.textContent = ''; return; }
      var batches = [], done = 0, failedAll = []; for (var i = 0; i < ids.length; i += 100) batches.push(ids.slice(i, i + 100));
      function nextRestore() {
        if (done >= batches.length) { setBatchBusy(false); /* 完成：restored=false 聚合成一行提示 */
          retryResult.textContent = failedAll.length ? failedAll.length + ' 条未恢复：已被清理' : ''; refreshAfterTrashAction(); return; }
        sendJson('api/v1/tasks/batch-restore', 'POST', { ids: batches[done] }).then(function (data) {
          done++;
          if (data.__httpStatus === 200 && data.results) {
            (data.results || []).forEach(function (r) { if (!r.restored) failedAll.push(r); });
            retryResult.textContent = '恢复中… ' + Math.min(done * 100, ids.length) + '/' + ids.length;
            nextRestore();
          } else { setBatchBusy(false);
            retryResult.textContent = '恢复失败（' + (data.message || ('HTTP ' + data.__httpStatus)) + '）· 已中止，剩余任务未恢复'; }
        });
      }
      nextRestore();
    }, function (err) { setBatchBusy(false); retryResult.textContent = '收集失败（' + (err && err.message ? err.message : '未知错误') + '），已中止'; });
  }

  function purgeSelected() { /* C4：批量彻底删——20/批串行单条 DELETE（无批量端点）；404=并发清理视为跳过，其余失败立即中止 */
    if (batchBusy) return;
    setBatchBusy(true); retryResult.textContent = '准备中…';
    resolveSelectedIds().then(function (ids) {
      if (!ids.length) { setBatchBusy(false); retryResult.textContent = ''; return; }
      trashConfirm('彻底删除所选 ' + ids.length + ' 个任务？删除后不可恢复（转写、纪要、原音频一并删除），已用配额不退还。', '彻底删除').then(function (yes) {
        if (!yes) { setBatchBusy(false); render(true); return; }
        var batches = [], done = 0; for (var i = 0; i < ids.length; i += 20) batches.push(ids.slice(i, i + 20));
        function nextPurge() {
          if (done >= batches.length) { retryResult.textContent = ''; refreshAfterTrashAction(); return; }
          Promise.all(batches[done].map(function (id) {
            return sendJson('api/v1/tasks/' + id + '/purge', 'DELETE');
          })).then(function (results) {
            var bad = results.filter(function (r) { return r.__httpStatus !== 200 && r.__httpStatus !== 404; })[0];
            if (bad) { setBatchBusy(false); /* 404=并发清理视为跳过；其余失败立即中止 */
              retryResult.textContent = '删除失败（' + (bad.message || ('HTTP ' + bad.__httpStatus)) + '）· 已中止，剩余任务未删除'; return; }
            done++;
            retryResult.textContent = '彻底删除中… ' + Math.min(done * 20, ids.length) + '/' + ids.length;
            nextPurge();
          }, function () { setBatchBusy(false); retryResult.textContent = '删除失败：服务暂时不可用 · 已中止，剩余任务未删除'; });
        }
        retryResult.textContent = '彻底删除中… 0/' + ids.length;
        nextPurge();
      });
    }, function (err) {
      setBatchBusy(false);
      retryResult.textContent = '收集失败（' + (err && err.message ? err.message : '未知错误') + '），已中止删除';
    });
  }

  function purgeAllTrash() { /* C4：清空回收站——N 取当前 trash total（拿不到显示「全部」） */
    if (batchBusy) return;
    var n = state.total !== null ? state.total : trashTotal;
    trashConfirm('彻底删除回收站里的 ' + (n === null ? '全部' : n) + ' 条任务？删除后不可恢复（转写、纪要、原音频一并删除），已用配额不退还。', '清空').then(function (yes) {
      if (!yes) return; setBatchBusy(true);
      sendJson('api/v1/tasks/purge-all', 'POST', {}).then(function (data) {
        setBatchBusy(false);
        if (data.__httpStatus === 200) {
          mnDrawerToast('已彻底删除 ' + (typeof data.purged === 'number' ? data.purged : 0) + ' 条'); refreshAfterTrashAction();
        } else { retryResult.textContent = '清空失败（' + (data.message || ('HTTP ' + data.__httpStatus)) + '）'; }
      }, function () { setBatchBusy(false); retryResult.textContent = '清空失败：服务暂时不可用'; });
    });
  }
  restoreBtn.addEventListener('click', restoreSelected);
  purgeBtn.addEventListener('click', purgeSelected);
  purgeAllBtn.addEventListener('click', purgeAllTrash);

  listEl.addEventListener('click', function (e) { /* 行内恢复/彻底删除（事件委托：行随筛选/翻页重建，委托不重绑） */
    var r = e.target.closest('.js-trash-restore');
    if (r) { e.preventDefault(); restoreOne(Number(r.getAttribute('data-id'))); return; }
    var p = e.target.closest('.js-trash-purge');
    if (p) { e.preventDefault(); purgeOne(Number(p.getAttribute('data-id'))); }
  });

  /* C1：回收站开关——进入时清空状态/标签/时间/收藏（该模式隐藏这些入口），保留搜索（q 与 trash 可组合） */
  filterBar.addEventListener('click', function (e) {
    if (!e.target.closest('#trashToggleBtn')) return;
    state.trash = !state.trash;
    if (state.trash) { state.filter = ''; state.range = ''; state.filterLabels = []; state.filterFavorite = false; }
    if (state.trash) { state.filter = ''; state.range = ''; state.filterLabels = []; state.filterFavorite = false; }
    clearSelection(); retryResult.textContent = ''; applyFilters(); if (state.trash) fetchTrashCount();
  });

  /* T4.24：300ms 防抖 → 带 q 重拉第一页（服务端搜索）；无变化不重复拉。T4.42：q 同步写 URL */
  var searchTimer = null;
  searchInput.addEventListener('input', function () {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(function () {
      var next = searchInput.value.trim();
      if (next === state.search) return;
      state.search = next;
      applyFilters();
    }, 300);
  });

  /* ===== T4.27 + T4.53：多选批量导出 zip——后端 MAX_ZIP_IDS=20（TaskZipExportController，本卡不改 Java）：
     超限中止并提示（含卡面文案「筛选结果过多，请缩小范围后再导出」），不许静默截断 ===== */
  exportBtn.addEventListener('click', function () {
    if (batchBusy) return;
    setBatchBusy(true);
    retryResult.textContent = '准备中…';
    resolveSelectedIds().then(function (ids) {
      if (!ids.length) { setBatchBusy(false); retryResult.textContent = ''; return; }
      if (ids.length > 20) {
        setBatchBusy(false);
        retryResult.textContent = '筛选结果过多，请缩小范围后再导出（导出一次最多 20 个，当前选中 ' +
          ids.length + ' 个）。';
        return;
      }
    exportBtn.disabled = true;
    retryResult.textContent = '打包导出中…（' + ids.length + ' 个任务）';
    apiFetch('api/v1/tasks/export?ids=' + ids.join(',')).then(function (resp) {
      if (resp.status !== 200) {
        return resp.json().then(function (err) {
          setBatchBusy(false);
          retryResult.textContent = '导出失败（' + (err.code || resp.status) + '）：' + (err.message || '未知错误');
        }, function () {
          setBatchBusy(false);
          retryResult.textContent = '导出失败（HTTP ' + resp.status + '）';
        });
      }
      return resp.blob().then(function (blob) {
        var a = document.createElement('a');
        a.href = URL.createObjectURL(blob);
        var stamp = new Date();
        var pad = function (n) { return (n < 10 ? '0' : '') + n; };
        a.download = 'meeting-notes-' + stamp.getFullYear() + pad(stamp.getMonth() + 1) + pad(stamp.getDate()) +
          '-' + pad(stamp.getHours()) + pad(stamp.getMinutes()) + '.zip';
        document.body.appendChild(a);
        a.click();
        a.remove();
        URL.revokeObjectURL(a.href);
        setBatchBusy(false);
        retryResult.textContent = '已下载 zip（' + ids.length + ' 个任务' +
          (ids.length < 20 ? '；不存在的任务会在 zip 内 _errors.txt 说明' : '') + '）。';
      });
    }, function () {
      setBatchBusy(false);
      retryResult.textContent = '导出失败：服务暂时不可用，请稍后重试';
    });
    }); /* T4.53：闭合 resolveSelectedIds().then —— 全选态下导出走同一收集链 */
  });

  /* ===== 启动（T4.42：先还原 URL 筛选，非法参数回退默认 + toast 不白屏） ===== */
  var boot = parseUrlFilters();
  state.trash = boot.trash; if (state.trash) { boot.range = ''; boot.status = ''; boot.labels = []; boot.favorite = false; } /* T4.97/C1：?trash=true 直进回收站；隐藏入口的筛选 URL 即带也回退默认 */
  state.range = boot.range;
  state.filter = boot.status;
  state.filterLabels = boot.labels;
  state.filterFavorite = boot.favorite;
  state.search = boot.q;
  searchInput.value = boot.q;
  renderFilterBar();
  renderActiveChips();
  if (boot.invalid) mnDrawerToast('筛选参数无效，已回退默认视图');
  /* T4.38：详情站内抽屉（列表 URL 不变、不新开标签；ESC/遮罩关闭） */
  mnBindDrawerLinks(listEl);
  fetchCounts(); /* T4.24：状态计数改调 /tasks/counts（真计数无上限，页面可见时 30s 自动刷新保留） */
  fetchTrashCount(); /* T4.97/C1：回收站入口徽标（动作后与 30s 可见刷新同步） */
  getJson('api/v1/tasks?limit=20').then(function (data) {
    if (data.__httpStatus === 200) { loadFirst(false); }
    else { renderFallback(); }
  });
})();
