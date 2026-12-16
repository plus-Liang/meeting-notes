/* settings 页脚本（从 settings.html 内联 <script> 抽出，P6 技术债收尾 2026-12-16）
 * 逐字搬移（含原 IIFE 包装），未改任何逻辑。 */

(function () {
  /* 只读页：全部数字来自后端真实聚合，前端不估算、不伪造（见 settings.js 同口径） */

  function badge(text, cls) {
    return '<span class="badge ' + cls + '">' + text + '</span>';
  }

  function quotaItem(label, unit, used, limit) {
    /* T4.117/C2：进度条全删（K-293），只留数字行；剩余 = limit-used 现算，不出 null 字面量 */
    var right = (limit === null || limit === undefined)
      ? '已用 ' + used + ' ' + unit
      : '<b>' + used + '</b> / ' + limit + ' ' + unit + '（剩 ' + Math.max(0, limit - used) + '）';
    return '<div class="quota-item">' +
      '<div class="quota-head"><span>' + label + '</span><span class="num">' + right + '</span></div></div>';
  }

  function renderQuota(q) {
    document.getElementById('quota').innerHTML =
      quotaItem('转写时长（分钟）', '分钟', q.used_minutes, q.minutes_limit) +
      quotaItem('任务数', '次', q.used_tasks, q.tasks_limit);
  }

  function renderTier(t) {
    var cls = t.preferred === 'CLOUD' ? 'done' : (t.preferred === 'LOCAL' ? 'busy' : '');
    function onoff(v) { return v ? '开' : '关'; }
    document.getElementById('tier').innerHTML =
      '<div class="table-scroll"><table class="kv-table"><tbody>' +
      kvRow('当前首选档', badge(t.preferred, cls)) +
      kvRow('云 LLM 配置（key/base-url/model）', onoff(t.cloud_configured)) +
      kvRow('离线模式（禁出站）', onoff(t.offline_mode)) +
      kvRow('本地 Ollama 可用', onoff(t.local_ready)) +
      '</tbody></table></div>' +
      '<p class="hint note-gap">判定规则：云配置开启且未开离线 → CLOUD；否则本地可用 → LOCAL；否则 EXTRACTIVE（仅提取式摘要，不调 AI）。</p>';
  }

  function renderGlossary(rows) {
    if (!rows.length) {
      document.getElementById('glossary').innerHTML =
        '<div class="empty-state">' +
        '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
        '<path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"/><path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z"/></svg>' +
        '<h3 class="empty-title">术语表还是空的</h3><p>在任务详情里修正转写错词后，词条会自动沉淀到这里，下次转写自动生效。</p></div>';
      return;
    }
    document.getElementById('glossary').innerHTML =
      '<div class="table-scroll"><table class="glossary-table"><thead><tr><th>原文说法</th><th>正确写法</th><th>命中</th><th>优先级</th></tr></thead><tbody>' +
      rows.map(function (r) {
        return '<tr><td>' + escapeHtml(r.wrong_text) + '</td><td>' + escapeHtml(r.right_text) +
          '</td><td>' + r.hits + '</td><td>' + r.priority + '</td></tr>';
      }).join('') + '</tbody></table></div>';
  }

  /* escapeHtml 已收敛到共享 escape.js（T4.59，五页一份） */

  /* T4.15⑦：系统状态——GET /actuator/health（T4.89 起需 token，getJson/apiFetch 已自动带 Bearer）；app=整体 status，
     asr/postgres(minio 的 db 组件)/minio/redis 取 components；任一失败显示「未知」，不弹错。
     T4.102：200 与 503 一视同仁——响应体带 status/components 就按体渲染（依赖不健康时各组件显示 DOWN，
     不再全显「未知」）；仅 401 显示「需要登录（令牌失效）」；体里确实没有任何信息才退回「未知」。 */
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

  getJson('api/v1/settings').then(function (data) {
    if (data.__httpStatus === 200) {
      renderQuota(data.quota);
      renderTier(data.ai_tier);
    } else {
      document.getElementById('quota').innerHTML =
        '<p class="error-text">配额/档位加载失败（HTTP ' + data.__httpStatus + '）。请稍后刷新重试。</p>';
      document.getElementById('tier').innerHTML = '';
    }
  });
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
  getJson('api/v1/glossary').then(function (data) {
    renderGlossary(data.__httpStatus === 200 && Array.isArray(data) ? data : []);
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
      if (data.__httpStatus !== 200) {
        byokListEl.innerHTML = '<p class="error-text">密钥列表加载失败（HTTP ' + data.__httpStatus + '）。请刷新重试。</p>';
        return;
      }
      renderByok(data);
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
        byokShowMessage('已保存：' + resp.key_mask + '（' + byokStatusText(resp.status) + '）', false);
        loadByok();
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
  var mnUser = null;
  try { mnUser = JSON.parse(localStorage.getItem('mn_user') || 'null'); } catch (e) { mnUser = null; }
  if (mnGetToken() && mnUser && mnUser.role === 'ADMIN') {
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
