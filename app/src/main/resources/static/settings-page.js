/* settings 页脚本（从 settings.html 内联 <script> 抽出，P6 技术债收尾 2026-12-16）
 * 本轮设置页精简（2026-12-20）：删两块冗余面板（日用量与词条沉淀）；「AI 档位」改为
 * 「AI 用量与密钥」状态卡（GET /api/v1/quota + GET /api/v1/user/keys，不做档位选择）；
 * 系统状态默认 hidden，仅 ADMIN 展开并请求；BYOK enabled:false 时整卡隐藏。 */

(function () {
  /* 只读页：全部数字来自后端真实聚合，前端不估算、不伪造（见 settings.js 同口径） */

  function badge(text, cls) {
    return '<span class="badge ' + cls + '">' + text + '</span>';
  }

  function numText(value, decimals) {
    var n = Number(value);
    if (value === null || value === undefined || !isFinite(n)) return '—';
    return decimals ? String(Math.round(n * 100) / 100) : String(Math.round(n));
  }

  /* 额度行：used / limit；limit 为 null = 不限（ADMIN / BYOK / 订阅 / 未配置上限） */
  function meterValue(meter, unit, decimals) {
    if (!meter) return '—';
    var used = numText(meter.used, decimals);
    if (meter.limit === null || meter.limit === undefined) {
      return '<b>' + used + '</b> ' + unit + '（不限）';
    }
    var limit = Number(meter.limit);
    var remaining = (meter.remaining === null || meter.remaining === undefined)
      ? Math.max(0, limit - Number(meter.used || 0)) : Number(meter.remaining);
    return '<b>' + used + '</b> / ' + numText(limit, decimals) + ' ' + unit +
      '（剩 ' + numText(remaining, decimals) + '）';
  }

  /* D-423：免费额度（元）——used/limit 由后端 BudgetGate 计算；unlimited 时显示不限 */
  function budgetValue(budget) {
    if (!budget) return '—';
    if (budget.unlimited) return '<b>不限</b>（管理员/无上限）';
    var used = Number(budget.used_cny) || 0;
    var limit = Number(budget.limit_cny);
    if (!isFinite(limit) || limit <= 0) return '<b>不限</b>';
    var remain = Math.max(0, limit - used);
    return '<b>¥' + used.toFixed(4) + '</b> / ¥' + limit.toFixed(2) + '（剩 ¥' + remain.toFixed(4) + '）';
  }

  /* 剩余 < 20% 才算「快用完」；limit 为 null（不限）时永不告警 */
  function meterLow(meter) {
    if (!meter || meter.limit === null || meter.limit === undefined) return false;
    var limit = Number(meter.limit);
    if (!isFinite(limit) || limit <= 0) return false;
    var remaining = (meter.remaining === null || meter.remaining === undefined)
      ? Math.max(0, limit - Number(meter.used || 0)) : Number(meter.remaining);
    return remaining / limit < 0.2;
  }

  function providerName(provider) {
    if (provider === 'deepseek') return '平台同款';
    return String(provider);
  }

  /* ===== AI 用量与密钥：GET /api/v1/quota（月额度/套餐）+ GET /api/v1/user/keys（BYOK 状态/掩码） =====
     口径：额度数字来自后端 QuotaGuard（Asia/Shanghai 自然月实时聚合），Key 只拿掩码与状态；
     前端不估算、不伪造，也不提供任何档位选择控件（按「平台额度 + 自带 Key」自动判定）。 */
  var aiState = {
    quota: null, quotaError: '', quotaDone: false,
    keys: null, keysError: false, keysDone: false
  };

  function aiKeys() { return Array.isArray(aiState.keys) ? aiState.keys : []; }

  function aiHasActiveLlmKey() {
    return aiKeys().some(function (k) {
      return k.provider === 'deepseek' && k.status === 'active';
    });
  }

  function aiFunding() {
    if (aiState.keysError) {
      return { text: '平台额度', cls: '', sub: '密钥状态加载失败，暂按平台额度展示（可刷新重试）' };
    }
    if (!byokEnabled) {
      return {
        text: '平台额度', cls: '',
        sub: '管理员尚未启用自带 Key（缺少 BYOK_MASTER_KEY），可联系管理员'
      };
    }
    if (aiHasActiveLlmKey()) {
      return { text: '我的 Key', cls: 'done', sub: '摘要与 Agent 调用走你自己的 Key（与平台同源）' };
    }
    return { text: '平台额度', cls: '', sub: '尚未配置可用的自有 Key' };
  }

  function aiKeyText() {
    if (!aiState.keysDone) return '—';
    if (aiState.keysError) return '<span class="status-down">密钥状态加载失败</span>';
    if (!byokEnabled) return 'BYOK 未启用（管理员未配置 BYOK_MASTER_KEY）';
    var list = aiKeys();
    if (!list.length) return '未配置';
    return list.map(function (k) {
      return escapeHtml(providerName(k.provider)) + ' ' + escapeHtml(k.key_mask || '—') +
        '（' + escapeHtml(byokStatusText(k.status)) + '）';
    }).join('<br>');
  }

  function renderAiUsage() {
    if (!aiState.quotaDone || !aiState.keysDone) return;
    var el = document.getElementById('aiUsage');
    if (!el) return;
    var planEl = document.getElementById('aiQuotaPlan');
    if (aiState.quota === null) {
      el.innerHTML = '<p class="error-text">用量加载失败（' + escapeHtml(aiState.quotaError) +
        '）。请稍后刷新重试。</p>';
      if (planEl) planEl.textContent = '按自然月 · 套餐 —';
      return;
    }
    var q = aiState.quota;
    var month = q.asr_minutes_month || null;
    var agent = q.agent_calls_month || null;
    var budget = q.free_budget || null;
    var fund = aiFunding();
    var warn = '';
    var budgetLow = false;
    if (budget && budget.unlimited === false && budget.limit_cny) {
      var usedCny = Number(budget.used_cny) || 0;
      var limCny = Number(budget.limit_cny);
      budgetLow = limCny > 0 && Math.max(0, limCny - usedCny) / limCny < 0.2;
    }
    if (budgetLow) {
      warn = '<p class="ai-usage-warn">' + (byokEnabled
        ? '免费额度快用完了：配置自己的 Key 后，摘要和 Agent 都走你的 Key，不受额度限制。'
        : '管理员尚未启用自带 Key（缺少 BYOK_MASTER_KEY），可联系管理员。') + '</p>';
    }
    el.innerHTML = '<div class="table-scroll"><table class="kv-table"><tbody>' +
      kvRow('本月 AI 额度（平台承担）', budgetValue(budget)) +
      kvRow('本月转写（仅统计）', meterValue(month, '分钟', true)) +
      kvRow('本月 Agent 调用（仅统计）', meterValue(agent, '次', false)) +
      kvRow('当前资金来源', '<span class="' + (fund.cls ? 'badge ' + fund.cls : 'badge') + '">' +
        fund.text + '</span>') +
      kvRow('我的密钥', aiKeyText()) +
      '</tbody></table></div>' + warn +
      '<p class="hint note-gap">资金来源说明：' + fund.sub +
      '。免费额度按平台承担的 AI 成本计（Asia/Shanghai 自然月）；用尽后任务继续转写，摘要/要点自动降级抽取式，Agent 需配置自己的 Key 才能继续。</p>';
    if (planEl) planEl.textContent = '按自然月 · 套餐 ' + (q.plan || '—');
  }

  function loadQuota() {
    getJson('api/v1/quota').then(function (data) {
      aiState.quotaDone = true;
      if (data.__httpStatus === 200) {
        aiState.quota = data;
      } else {
        aiState.quotaError = 'HTTP ' + data.__httpStatus;
      }
      renderAiUsage();
    }, function () {
      aiState.quotaDone = true;
      aiState.quotaError = '服务暂时不可用';
      renderAiUsage();
    });
  }

  /* escapeHtml 已收敛到共享 escape.js（T4.59，五页一份） */

  /* 管理员判定（前端隐藏只是第二道；members/storage/invites/costs 的服务端 requireAdmin 才是真闸） */
  var mnUser = null;
  try { mnUser = JSON.parse(localStorage.getItem('mn_user') || 'null'); } catch (e) { mnUser = null; }
  var isAdmin = !!(mnGetToken() && mnUser && mnUser.role === 'ADMIN');

  /* T4.15⑦：系统状态——GET /actuator/health（T4.89 起需 token，getJson/apiFetch 已自动带 Bearer）；app=整体 status，
     asr/postgres(minio 的 db 组件)/minio/redis 取 components；任一失败显示「未知」，不弹错。
     T4.102：200 与 503 一视同仁——响应体带 status/components 就按体渲染（依赖不健康时各组件显示 DOWN，
     不再全显「未知」）；仅 401 显示「需要登录（令牌失效）」；体里确实没有任何信息才退回「未知」。
     本轮：卡片默认 hidden，仅 ADMIN 展开并请求（非管理员不查服务端整体健康）。 */
  function loadHealth() {
    getJson('actuator/health').then(function (data) {
      var el = document.getElementById('health');
      function val(s) {
        if (!s) return '<span class="status-unknown">未知</span>';
        if (s === 'UP') return '<span class="status-up">UP</span>';
        return '<span class="status-down">' + escapeHtml(String(s)) + '</span>';
      }
      if (data.__httpStatus === 401) {
        var tip = '<span class="status-unknown">需要登录（令牌失效）</span>';
        el.innerHTML = '<div class="status-grid">' +
          '<div class="status-item"><span class="status-name">app</span><span class="status-val">' + tip + '</span></div>' +
          '<div class="status-item"><span class="status-name">asr</span><span class="status-val">' + tip + '</span></div>' +
          '<div class="status-item"><span class="status-name">postgres</span><span class="status-val">' + tip + '</span></div>' +
          '<div class="status-item"><span class="status-name">minio</span><span class="status-val">' + tip + '</span></div>' +
          '<div class="status-item"><span class="status-name">redis</span><span class="status-val">' + tip + '</span></div>' +
          '</div>';
        return;
      }
      var comps = data.components || null;
      var appStatus = data.status || null;
      el.innerHTML = '<div class="status-grid">' +
        '<div class="status-item"><span class="status-name">app</span><span class="status-val">' + val(appStatus) + '</span></div>' +
        '<div class="status-item"><span class="status-name">asr</span><span class="status-val">' + val(comps && comps.asr && comps.asr.status) + '</span></div>' +
        '<div class="status-item"><span class="status-name">postgres</span><span class="status-val">' + val(comps && comps.db && comps.db.status) + '</span></div>' +
        '<div class="status-item"><span class="status-name">minio</span><span class="status-val">' + val(comps && comps.minio && comps.minio.status) + '</span></div>' +
        '<div class="status-item"><span class="status-name">redis</span><span class="status-val">' + val(comps && comps.redis && comps.redis.status) + '</span></div>' +
        '</div>';
    });
  }

  if (isAdmin) {
    document.getElementById('healthSection').hidden = false;
    loadHealth();
  }

  /* T4.38：使用/档位信息行表格化（.kv-table 两列表格，列对齐、hover 行提示） */
  function kvRow(label, valueHtml) {
    return '<tr><th scope="row">' + label + '</th><td class="num">' + valueHtml + '</td></tr>';
  }

  function renderUsage(s) {
    var t = s.tasks || { total: 0, active: 0, done: 0, dead: 0 };
    var tierText = '—';
    if (s.tiers && Object.keys(s.tiers).length) {
      tierText = Object.keys(s.tiers).map(function (k) {
        /* T4.116/S9：契约键 "null"/空串 = DONE 但 AI 未参与结构化，不直出键名（后端 /stats 契约不动） */
        var name = (k === 'null' || k === '') ? '未结构化' : k;
        return badge(name, k === 'CLOUD' ? 'done' : (k === 'LOCAL' ? 'busy' : 'plain')) + ' ' + s.tiers[k];
      }).join(' ');
    }
    document.getElementById('usage').innerHTML =
      '<div class="table-scroll"><table class="kv-table"><tbody>' +
      kvRow('总任务（进行中 ' + t.active + '）', t.total) +
      kvRow('总时长', fmtDuration(s.duration_sec_total)) +
      kvRow('成功率（DONE/(DONE+DEAD)）', s.success_rate === null || s.success_rate === undefined
        ? '—' : Math.round(s.success_rate * 1000) / 10 + '%') +
      kvRow('平均处理倍速（含排队，近似值）', s.avg_processing_ratio === null || s.avg_processing_ratio === undefined
        ? '—' : s.avg_processing_ratio.toFixed(2) + '×') +
      kvRow('档位分布（DONE 任务）', tierText) +
      '</tbody></table></div>';
  }

  /* 额度：GET /api/v1/quota（与账单同源；不再请求 /api/v1/settings 的日配额与档位视图） */
  loadQuota();
  getJson('api/v1/stats').then(function (data) {
    if (data.__httpStatus === 200) {
      renderUsage(data);
    } else {
      document.getElementById('usage').innerHTML =
        '<p class="error-text">统计加载失败（HTTP ' + data.__httpStatus + '）。请稍后刷新重试。</p>';
    }
  }, function () {
    document.getElementById('usage').innerHTML =
      '<p class="error-text">统计加载失败：服务暂时不可用。</p>';
  });

  /* ===== P4-C2：BYOK 密钥区（全部用户；只显示掩码/状态，输入框 type=password，提交后清空） =====
     安全口径：前端从不接收、也不渲染 cipher 或完整 Key；BYOK_DISABLED 时整区禁用并显示原因。 */
  var byokMsgEl = document.getElementById('byokMsg');
  var byokListEl = document.getElementById('byokList');
  var byokProviderEl = document.getElementById('byokProvider');
  var byokApiKeyEl = document.getElementById('byokApiKey');
  var byokSaveBtn = document.getElementById('byokSaveBtn');
  var byokEnabled = false;

  function byokStatusText(s) {
    if (s === 'active') return '可用';
    if (s === 'invalid') return '无效';
    return '未校验';
  }

  function byokShowMessage(text, isError) {
    byokMsgEl.textContent = text;
    byokMsgEl.hidden = false;
    byokMsgEl.className = isError ? 'error-text' : 'hint';
  }

  function byokDisable(reason) {
    byokEnabled = false;
    byokProviderEl.disabled = true;
    byokApiKeyEl.disabled = true;
    byokSaveBtn.disabled = true;
    byokListEl.innerHTML = '<p class="hint">' + escapeHtml(reason) + '</p>';
    /* 整卡隐藏：主密钥未配置时 BYOK 区不做半可用状态，也不引导用户填 Key */
    document.getElementById('byokSection').hidden = true;
    renderAiUsage();
  }

  function renderByok(data) {
    if (!data || !data.enabled) {
      byokDisable('BYOK 密钥功能已禁用：服务端未配置有效的 BYOK_MASTER_KEY（Base64 32 字节）。');
      return;
    }
    byokEnabled = true;
    var list = Array.isArray(data.keys) ? data.keys : [];
    if (!list.length) {
      byokListEl.innerHTML = '<p class="hint">还没有保存 Key。保存后这里只显示掩码与状态。</p>';
      return;
    }
    byokListEl.innerHTML =
      '<div class="table-scroll"><table class="glossary-table"><thead><tr><th>Provider</th><th>掩码</th><th>状态</th><th>最近校验</th><th>保存时间</th><th>操作</th></tr></thead><tbody>' +
      list.map(function (k) {
        var provider = escapeAttr(k.provider);
        return '<tr><td>' + escapeHtml(k.provider) + '</td><td>' + escapeHtml(k.key_mask) + '</td><td>' +
          escapeHtml(byokStatusText(k.status)) + '</td><td>' + fmtDate(k.verified_at) + '</td><td>' +
          fmtDate(k.created_at) + '</td><td>' +
          '<button type="button" class="btn ghost sm" data-byok-action="verify" data-provider="' + provider + '">校验</button> ' +
          '<button type="button" class="btn ghost sm" data-byok-action="delete" data-provider="' + provider + '">删除</button>' +
          '</td></tr>';
      }).join('') + '</tbody></table></div>';
  }

  function loadByok() {
    getJson('api/v1/user/keys').then(function (data) {
      aiState.keysDone = true;
      if (data.__httpStatus !== 200) {
        aiState.keys = null;
        aiState.keysError = true;
        byokListEl.innerHTML = '<p class="error-text">密钥列表加载失败（HTTP ' + data.__httpStatus + '）。请刷新重试。</p>';
        renderAiUsage();
        return;
      }
      aiState.keys = Array.isArray(data.keys) ? data.keys : [];
      renderByok(data);
      renderAiUsage();
    }, function () {
      aiState.keysDone = true;
      aiState.keys = null;
      aiState.keysError = true;
      renderAiUsage();
    });
  }

  byokSaveBtn.addEventListener('click', function () {
    if (!byokEnabled) return;
    var provider = byokProviderEl.value;
    var apiKey = byokApiKeyEl.value;
    byokMsgEl.hidden = true;
    byokSaveBtn.disabled = true;
    postJson('api/v1/user/keys', { provider: provider, api_key: apiKey }).then(function (resp) {
      byokSaveBtn.disabled = false;
      if (resp.__httpStatus === 200 || resp.__httpStatus === 201) {
        byokApiKeyEl.value = ''; /* 提交后立即清空输入框 */
        var mask = resp.key_mask;
        var provider = resp.provider;
        /* D-418：保存后自动校验一次，避免用户还得手动点「校验」才生效 */
        postJson('api/v1/user/keys/' + encodeURIComponent(provider) + '/verify', {}).then(function (v) {
          byokSaveBtn.disabled = false;
          if (v.__httpStatus === 200 && v.status === 'active') {
            byokShowMessage('已保存并校验：' + mask + ' · 可用', false);
          } else {
            byokShowMessage('已保存：' + mask + '，但校验未通过（' + (v.message || byokStatusText(v.status)) + '）', true);
          }
          loadByok();
        }, function () {
          byokSaveBtn.disabled = false;
          byokShowMessage('已保存：' + mask + '，校验请求失败，可稍后在列表里点「校验」', true);
          loadByok();
        });
        return;
      }
      if (resp.__httpStatus === 503) {
        byokDisable('BYOK 密钥功能已禁用：服务端未配置有效的 BYOK_MASTER_KEY（Base64 32 字节）。');
        return;
      }
      byokShowMessage(resp.message || ('保存失败（HTTP ' + resp.__httpStatus + '）'), true);
    }, function () {
      byokSaveBtn.disabled = false;
      byokShowMessage('服务暂时不可用，请稍后重试', true);
    });
  });

  byokListEl.addEventListener('click', function (e) {
    var btn = e.target.closest ? e.target.closest('button[data-byok-action]') : null;
    if (!btn || !byokEnabled) return;
    var provider = btn.getAttribute('data-provider');
    var action = btn.getAttribute('data-byok-action');
    var url = 'api/v1/user/keys/' + encodeURIComponent(provider) + (action === 'verify' ? '/verify' : '');
    btn.disabled = true;
    (action === 'verify' ? postJson(url, {}) : sendJson(url, 'DELETE')).then(function (resp) {
      btn.disabled = false;
      if (resp.__httpStatus === 200) {
        byokShowMessage(action === 'verify'
          ? ('校验完成：' + provider + ' 当前状态「' + byokStatusText(resp.status) + '」')
          : ('已删除 ' + provider + ' 的 Key'), false);
        loadByok();
        return;
      }
      if (resp.__httpStatus === 503) {
        byokDisable('BYOK 密钥功能已禁用：服务端未配置有效的 BYOK_MASTER_KEY（Base64 32 字节）。');
        return;
      }
      byokShowMessage(resp.message || ((action === 'verify' ? '校验' : '删除') + '失败（HTTP ' + resp.__httpStatus + '）'), true);
    }, function () {
      btn.disabled = false;
      byokShowMessage('服务暂时不可用，请稍后重试', true);
    });
  });

  loadByok();

  /* ===== T4.70 C3：成员区（仅 ADMIN 渲染——前端隐藏只是第二道，服务端 requireAdmin 为真闸） ===== */
  if (isAdmin) {
    document.getElementById('membersSection').hidden = false;
    var memberListEl = document.getElementById('memberList');
    var memberMsg = document.getElementById('memberMsg');
    function loadMembers() {
      getJson('api/v1/admin/users').then(function (data) {
        if (data.__httpStatus !== 200 || !Array.isArray(data)) {
          memberListEl.innerHTML = '<p class="error-text">成员列表加载失败（HTTP ' + data.__httpStatus +
            (data.__httpStatus === 403 ? '，需要管理员权限' : '') + '）。请稍后刷新重试。</p>';
          return;
        }
        if (!data.length) { memberListEl.innerHTML = '<p class="hint">还没有成员。</p>'; return; }
        memberListEl.innerHTML =
          '<div class="table-scroll"><table class="glossary-table"><thead><tr><th>ID</th><th>用户名</th><th>角色</th></tr></thead><tbody>' +
          data.map(function (u) {
            return '<tr><td>' + u.user_id + '</td><td>' + escapeHtml(u.username) + '</td><td>' +
              escapeHtml(u.role) + '</td></tr>';
          }).join('') + '</tbody></table></div>';
      });
    }
    /* ===== T4.92：存储块（管理员）——占用展示 + 孤儿清理（默认 dryRun，站内确认后真删） ===== */
    var storageSectionEl = document.getElementById('storageSection');
    storageSectionEl.hidden = false;
    var storageBodyEl = document.getElementById('storageBody');
    var storageMsgEl = document.getElementById('storageMsg');
    var orphanBtnEl = document.getElementById('orphanCleanupBtn');
    var fmtMb = function (b) { return (b / (1024 * 1024)).toFixed(1); };
    function loadStorage() {
      getJson('api/v1/admin/storage').then(function (data) {
        if (data.__httpStatus !== 200) {
          storageBodyEl.textContent = '存储信息加载失败（HTTP ' + data.__httpStatus + '）';
          return;
        }
        while (storageBodyEl.firstChild) { storageBodyEl.removeChild(storageBodyEl.firstChild); }
        var mk = function (label) { var p = document.createElement('p'); var s = document.createElement('strong'); s.textContent = label; p.appendChild(s); return p; };
        var pDisk = mk('磁盘'); var spanDisk = document.createElement('span');
        spanDisk.textContent = '剩余 ' + (data.disk.free_bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB / 共 '
          + (data.disk.total_bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB（已用 ' + data.disk.used_pct + '%）';
        pDisk.appendChild(spanDisk);
        var pAudio = mk('音频'); var spanAudio = document.createElement('span');
        spanAudio.textContent = '对象 ' + data.audio.objects + ' 个 / ' + fmtMb(data.audio.bytes) + ' MB'
          + (data.audio.truncated ? '（已达统计上限）' : '') + (data.audio.available ? '' : '（暂不可统计）');
        pAudio.appendChild(spanAudio);
        var pOrphan = mk('孤儿对象'); var spanOrphan = document.createElement('span');
        spanOrphan.textContent = data.orphans.objects + ' 个 / ' + fmtMb(data.orphans.bytes) + ' MB';
        pOrphan.appendChild(spanOrphan);
        var pTh = mk('护栏阈值'); var spanTh = document.createElement('span');
        spanTh.textContent = '上传前置 ' + data.thresholds.headroom_mb + ' MB / 启动告警 ' + data.thresholds.min_free_mb + ' MB';
        pTh.appendChild(spanTh);
        storageBodyEl.appendChild(pDisk);
        storageBodyEl.appendChild(pAudio);
        storageBodyEl.appendChild(pOrphan);
        storageBodyEl.appendChild(pTh);
        orphanBtnEl.hidden = data.orphans.objects === 0;
      });
      storageMsgEl.hidden = true;
    }
    loadStorage();
    orphanBtnEl.addEventListener('click', function () {
      orphanBtnEl.disabled = true;
      sendJson('api/v1/admin/storage/cleanup?dryRun=true', 'POST', {}).then(function (preview) {
        orphanBtnEl.disabled = false;
        if (preview.__httpStatus !== 200 || preview.deleted_objects === 0) {
          storageMsgEl.textContent = '当前没有可清理的孤儿对象。';
          storageMsgEl.hidden = false;
          return;
        }
        document.getElementById('storageConfirmText').textContent =
          '将删除 ' + preview.deleted_objects + ' 个孤儿对象（' + fmtMb(preview.deleted_bytes) + ' MB），'
          + '例如：' + preview.sample.join('、') + '。确认执行？';
        document.getElementById('storageConfirmOverlay').hidden = false;
      }).catch(function () { orphanBtnEl.disabled = false; });
    });
    document.getElementById('storageConfirmCancel').addEventListener('click', function () {
      document.getElementById('storageConfirmOverlay').hidden = true;
    });
    document.getElementById('storageConfirmOk').addEventListener('click', function () {
      document.getElementById('storageConfirmOverlay').hidden = true;
      sendJson('api/v1/admin/storage/cleanup?dryRun=false', 'POST', {}).then(function (r) {
        storageMsgEl.textContent = '已删除 ' + r.deleted_objects + ' 个对象（' + fmtMb(r.deleted_bytes) + ' MB）';
        storageMsgEl.hidden = false;
        loadStorage();
      });
    });

    loadMembers();
    document.getElementById('memberCreateBtn').addEventListener('click', function () {
      var btn = this;
      var username = document.getElementById('memberUsername').value.trim();
      var password = document.getElementById('memberPassword').value;
      memberMsg.hidden = true;
      btn.disabled = true;
      sendJson('api/v1/admin/users', 'POST', { username: username, password: password, role: 'USER' })
        .then(function (resp) {
          btn.disabled = false;
          if (resp.__httpStatus === 200 || resp.__httpStatus === 201) {
            document.getElementById('memberUsername').value = '';
            document.getElementById('memberPassword').value = '';
            memberMsg.textContent = '成员 ' + resp.username + '（ID ' + resp.user_id + '）已创建，可用该账号登录。';
            memberMsg.hidden = false;
            loadMembers();
            return;
          }
          memberMsg.textContent = resp.message || ('创建失败（HTTP ' + resp.__httpStatus + '）');
          memberMsg.hidden = false;
        }, function () {
          btn.disabled = false;
          memberMsg.textContent = '服务暂时不可用，请稍后重试';
          memberMsg.hidden = false;
        });
    });
  }
})();
