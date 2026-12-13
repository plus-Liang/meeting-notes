/* ===== P4-C4：设置页「用量与账单 / 邀请管理 / 成本看板」 =====
 * 纪律（与 app.js 一致）：不引框架/外链、不用 console.log/原生 alert/confirm/prompt；
 * 只调站内相对路径 API，token 由 apiFetch 走 Authorization 头（绝不进 URL）；
 * 邀请码只在管理员区显示，复制走 mnCopyText，不写日志、不拼 URL。
 *
 * 权限口径：邀请/成本两区在 HTML 里默认 hidden；本文件只在 localStorage.mn_user.role === 'ADMIN'
 * 时才取消 hidden 并请求 admin 端点（服务端 requireAdmin 仍是真闸，前端隐藏只是第二道）。
 */
(function () {
  'use strict';

  function byId(id) { return document.getElementById(id); }

  function fmtCny(value) {
    if (value === null || value === undefined || value === '') return '—';
    var n = Number(value);
    if (!isFinite(n)) return '—';
    return '¥' + n.toFixed(4);
  }

  function fmtMinutes(value) {
    var n = Number(value);
    if (value === null || value === undefined || !isFinite(n)) return '—';
    return String(Math.round(n * 100) / 100);
  }

  function fmtCount(value) {
    var n = Number(value);
    return isFinite(n) ? String(Math.round(n)) : '—';
  }

  function meterText(meter, unit) {
    var used = fmtMinutes(meter && meter.used);
    if (!meter || meter.limit === null || meter.limit === undefined) {
      return '已用 ' + used + ' ' + unit + '（不限）';
    }
    var remaining = meter.remaining === null || meter.remaining === undefined
      ? Math.max(0, Number(meter.limit) - Number(meter.used || 0))
      : meter.remaining;
    return '<b>' + used + '</b> / ' + fmtCount(meter.limit) + ' ' + unit
      + '（剩 ' + fmtMinutes(remaining) + '）';
  }

  function statusBadge(status) {
    var cls = status === 'DONE' ? 'done' : (status === 'DEAD' ? 'dead'
      : (status === 'RUNNING' || status === 'RETRYING' ? 'busy' : ''));
    return '<span class="badge ' + cls + '">' + escapeHtml(statusText(status)) + '</span>';
  }

  function metric(label, valueHtml, subHtml) {
    return '<div class="billing-metric"><div class="billing-metric-label">' + escapeHtml(label) + '</div>'
      + '<div class="billing-metric-value">' + valueHtml + '</div>'
      + (subHtml ? '<div class="billing-metric-sub">' + subHtml + '</div>' : '') + '</div>';
  }

  /* 上海自然月标签，供月份选择器默认值（与后端 BillingWindow 同口径；失败回退本地月） */
  function shanghaiMonth() {
    try {
      var parts = new Intl.DateTimeFormat('en-CA', {
        timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit'
      }).formatToParts(new Date());
      var year = '';
      var month = '';
      for (var i = 0; i < parts.length; i++) {
        if (parts[i].type === 'year') year = parts[i].value;
        if (parts[i].type === 'month') month = parts[i].value;
      }
      if (year && month) return year + '-' + month;
    } catch (e) { /* 老浏览器回退本地月 */ }
    var now = new Date();
    var mm = now.getMonth() + 1;
    return now.getFullYear() + '-' + (mm < 10 ? '0' + mm : String(mm));
  }

  /* ---------------- 用量与账单（所有登录用户） ---------------- */

  function billingError(message) {
    var el = byId('billingMsg');
    if (el.hidden || !el.textContent) {
      el.textContent = message;
    } else if (el.textContent.indexOf(message) < 0) {
      el.textContent += ' ' + message;
    }
    el.hidden = false;
  }

  function renderBudget(budget) {
    var limit = budget && budget.limit_cny;
    var used = budget && budget.used_cny;
    if (limit === null || limit === undefined) {
      return '<p class="hint note-gap">预算：未设上限（本月平台成本 ' + fmtCny(used || 0)
        + '）。管理员可为账号设置 budget_cny。</p>';
    }
    var limitNum = Number(limit);
    var usedNum = Number(used || 0);
    var pct = limitNum > 0 ? Math.min(100, Math.round(usedNum / limitNum * 1000) / 10) : 0;
    var over = usedNum >= limitNum;
    return '<div class="billing-budget">'
      + '<div class="billing-budget-head"><span>本月预算</span><span class="num">'
      + fmtCny(usedNum) + ' / ' + fmtCny(limitNum)
      + '（剩 ' + fmtCny(budget.remaining_cny === null || budget.remaining_cny === undefined
        ? 0 : budget.remaining_cny) + '）</span></div>'
      + '<div class="billing-bar' + (over ? ' over' : '') + '" role="progressbar" aria-label="本月预算使用"'
      + ' aria-valuemin="0" aria-valuemax="100" aria-valuenow="' + pct + '"><span style="width:' + pct + '%"></span></div>'
      + '</div>';
  }

  function renderSummary(data) {
    var asr = data.asr_minutes || {};
    var agent = data.agent_calls || {};
    var cost = data.cost_cny || {};
    byId('billingMonth').textContent = (data.month || '本月') + ' · 套餐 ' + (data.plan || '—');
    byId('billingSummary').innerHTML =
      '<div class="billing-metrics">'
      + metric('本月转写', meterText(asr, '分钟'), '平台 ASR 按秒计费')
      + metric('本月 Agent', meterText(agent, '次'), '按任务去重计数')
      + metric('LLM tokens', '<b>' + fmtCount(data.llm_tokens) + '</b>', '含场景识别/自测题调用')
      + metric('本月成本', '<b>' + fmtCny(cost.total) + '</b>',
        '平台 ' + fmtCny(cost.platform) + ' · 自带 Key ' + fmtCny(cost.user))
      + '</div>' + renderBudget(data.budget);
  }

  /* P6 UI S6：任务明细默认只渲染 10 条，避免 195 条一次铺满整页；
   * 只在渲染层截断（数据来源/SQL/排序/金额统计都不动），「加载全部」只是把同一份 items 全量渲染。
   * 重新进入页面时 state 重置为收起（不写 localStorage）。 */
  var BILLING_TASK_PAGE_SIZE = 10;
  var billingTaskState = { items: [], expanded: false };

  function billingTaskRows(items) {
    return items.map(function (item) {
      var cost = item.cost_cny || {};
      var name = item.name ? item.name : ('任务 #' + item.task_id);
      return '<tr>'
        + '<td class="billing-task-name">' + escapeHtml(name) + '</td>'
        + '<td>' + statusBadge(item.status) + '</td>'
        + '<td>' + escapeHtml(fmtDate(item.created_at)) + '</td>'
        + '<td class="num">' + fmtCny(cost.platform) + '</td>'
        + '<td class="num">' + fmtCny(cost.user) + '</td>'
        + '<td class="num">' + fmtMinutes(item.asr_minutes) + '</td>'
        + '<td class="num">' + fmtCount(item.agent_calls) + '</td>'
        + '<td>' + (item.byok ? '<span class="badge busy">自带 Key</span>' : '—') + '</td>'
        + '</tr>';
    }).join('');
  }

  function renderBillingTasksView() {
    var items = billingTaskState.items;
    if (!items.length) {
      byId('billingTasks').innerHTML = '<p class="hint note-gap">本月还没有任务账单。</p>';
      return;
    }
    var shown = billingTaskState.expanded ? items : items.slice(0, BILLING_TASK_PAGE_SIZE);
    var html = '<div class="table-scroll"><table class="glossary-table billing-table">'
      + '<thead><tr><th>任务</th><th>状态</th><th>创建时间</th><th>平台成本</th><th>自带 Key</th>'
      + '<th>转写分钟</th><th>Agent</th><th>BYOK</th></tr></thead><tbody>'
      + billingTaskRows(shown) + '</tbody></table></div>';
    if (shown.length < items.length) {
      html += '<div class="billing-more"><button type="button" class="btn ghost billing-more-btn"'
        + ' id="billingMoreBtn">加载全部 ' + items.length + ' 条</button></div>';
    }
    byId('billingTasks').innerHTML = html;
    var more = byId('billingMoreBtn');
    if (more) {
      more.addEventListener('click', function () {
        billingTaskState.expanded = true;
        renderBillingTasksView();
      });
    }
  }

  function renderBillingTasks(data) {
    billingTaskState.items = Array.isArray(data.items) ? data.items : [];
    billingTaskState.expanded = false;
    renderBillingTasksView();
  }

  function loadBilling() {
    getJson('api/v1/billing/summary').then(function (data) {
      if (data.__httpStatus !== 200) {
        byId('billingSummary').innerHTML = '';
        billingError('账单加载失败（HTTP ' + data.__httpStatus + '）。请稍后刷新重试。');
        return;
      }
      renderSummary(data);
    }, function () {
      byId('billingSummary').innerHTML = '';
      billingError('账单加载失败：服务暂时不可用。');
    });
    /* P6 UI S6：一次取到页面上限 200 条（后端 limit 1..200），默认仍只渲染 10 条。 */
    getJson('api/v1/billing/tasks?limit=200').then(function (data) {
      if (data.__httpStatus !== 200) {
        billingTaskState.items = [];
        byId('billingTasks').innerHTML = '';
        billingError('最近任务账单加载失败（HTTP ' + data.__httpStatus + '）。请稍后刷新重试。');
        return;
      }
      renderBillingTasks(data);
    }, function () {
      billingTaskState.items = [];
      byId('billingTasks').innerHTML = '';
      billingError('最近任务账单加载失败：服务暂时不可用。');
    });
  }

  /* ---------------- 管理员：邀请管理 / 成本看板 ---------------- */

  function currentUserRole() {
    try {
      var user = JSON.parse(localStorage.getItem('mn_user') || 'null');
      return user && user.role ? user.role : '';
    } catch (e) {
      return '';
    }
  }

  var INVITE_STATUS_TEXT = {
    active: '有效',
    exhausted: '已用尽',
    expired: '已过期',
    revoked: '已撤销'
  };

  function inviteStatusBadge(status) {
    var cls = status === 'active' ? 'done' : (status === 'revoked' ? 'dead' : 'tplain');
    return '<span class="badge ' + (cls === 'tplain' ? '' : cls) + '">'
      + escapeHtml(INVITE_STATUS_TEXT[status] || status) + '</span>';
  }

  function inviteShowMessage(text, isError) {
    var el = byId('inviteMsg');
    el.textContent = text;
    el.hidden = false;
    el.className = isError ? 'error-text' : 'ok-text';
  }

  function renderInvites(rows) {
    var listEl = byId('inviteList');
    if (!rows.length) {
      listEl.innerHTML = '<p class="hint">还没有邀请码。生成一个发给新成员即可注册。</p>';
      return;
    }
    listEl.innerHTML = '<div class="table-scroll"><table class="glossary-table billing-table">'
      + '<thead><tr><th>邀请码</th><th>状态</th><th>已用</th><th>到期</th><th>创建时间</th><th>操作</th></tr></thead><tbody>'
      + rows.map(function (row) {
        var code = row.code || '';
        var expires = row.expires_at ? fmtDate(row.expires_at) : '永不过期';
        var revokeBtn = row.status === 'active'
          ? '<button type="button" class="btn ghost sm" data-invite-id="' + row.id + '" data-invite-code="'
            + escapeAttr(code) + '" aria-label="撤销邀请码">撤销</button>'
          : '—';
        return '<tr>'
          + '<td><code class="invite-code">' + escapeHtml(code) + '</code> '
          + '<button type="button" class="btn ghost sm" data-copy-code="' + escapeAttr(code)
          + '" aria-label="复制邀请码">复制</button></td>'
          + '<td>' + inviteStatusBadge(row.status) + '</td>'
          + '<td class="num">' + fmtCount(row.used_count) + ' / ' + fmtCount(row.max_uses) + '</td>'
          + '<td>' + escapeHtml(expires) + '</td>'
          + '<td>' + escapeHtml(fmtDate(row.created_at)) + '</td>'
          + '<td>' + revokeBtn + '</td>'
          + '</tr>';
      }).join('') + '</tbody></table></div>';
  }

  function loadInvites() {
    getJson('api/v1/admin/invites').then(function (data) {
      if (data.__httpStatus !== 200 || !Array.isArray(data)) {
        byId('inviteList').innerHTML = '';
        inviteShowMessage('邀请码列表加载失败（HTTP ' + data.__httpStatus + '）。请稍后刷新重试。', true);
        return;
      }
      renderInvites(data);
    }, function () {
      byId('inviteList').innerHTML = '';
      inviteShowMessage('邀请码列表加载失败：服务暂时不可用。', true);
    });
  }

  function createInvite() {
    var maxUsesEl = byId('inviteMaxUses');
    var expiresEl = byId('inviteExpiresDays');
    var btn = byId('inviteCreateBtn');
    var maxUses = Number(maxUsesEl.value);
    var daysText = String(expiresEl.value || '').trim();
    var days = daysText === '' ? null : Number(daysText);

    if (!isFinite(maxUses) || Math.floor(maxUses) !== maxUses || maxUses < 1 || maxUses > 1000) {
      inviteShowMessage('max_uses 必须是 1–1000 的整数。', true);
      return;
    }
    if (days !== null && (!isFinite(days) || Math.floor(days) !== days || days < 1 || days > 3650)) {
      inviteShowMessage('有效期必须是 1–3650 天的整数（留空 = 永不过期）。', true);
      return;
    }
    var body = { max_uses: maxUses };
    if (days !== null) body.expires_in_days = days;
    btn.disabled = true;
    btn.textContent = '生成中…';
    postJson('api/v1/admin/invites', body).then(function (resp) {
      btn.disabled = false;
      btn.textContent = '生成邀请码';
      if (resp.__httpStatus === 200 || resp.__httpStatus === 201) {
        byId('inviteResult').hidden = false;
        byId('inviteResult').innerHTML = '<div class="billing-invite-result">'
          + '<span class="hint">新邀请码（只在此处展示，可复制）：</span> '
          + '<code class="invite-code" id="inviteNewCode">' + escapeHtml(resp.code) + '</code> '
          + '<button type="button" class="btn ghost sm" data-copy-code="' + escapeAttr(resp.code)
          + '" aria-label="复制新邀请码">复制</button></div>';
        inviteShowMessage('邀请码已生成：可用 ' + resp.max_uses + ' 次，'
          + (resp.expires_at ? '到期 ' + fmtDate(resp.expires_at) : '永不过期') + '。', false);
        loadInvites();
        return;
      }
      inviteShowMessage(resp.message || ('生成失败（HTTP ' + resp.__httpStatus + '）'), true);
    }, function () {
      btn.disabled = false;
      btn.textContent = '生成邀请码';
      inviteShowMessage('服务暂时不可用，请稍后重试。', true);
    });
  }

  function revokeInvite(id) {
    confirmDialog({
      title: '撤销邀请码',
      desc: '撤销后该邀请码立即不可用于注册（已注册账号不受影响）。确认撤销？',
      okText: '确认撤销'
    }).then(function (ok) {
      if (!ok) return;
      sendJson('api/v1/admin/invites/' + encodeURIComponent(id), 'DELETE').then(function (resp) {
        if (resp.__httpStatus === 200) {
          inviteShowMessage('邀请码已撤销。', false);
          loadInvites();
          return;
        }
        inviteShowMessage(resp.message || ('撤销失败（HTTP ' + resp.__httpStatus + '）'), true);
      }, function () {
        inviteShowMessage('服务暂时不可用，请稍后重试。', true);
      });
    });
  }

  function bindInviteActions() {
    byId('inviteCreateBtn').addEventListener('click', createInvite);
    byId('inviteList').addEventListener('click', function (event) {
      var target = event.target;
      if (!target || !target.closest) return;
      var copyBtn = target.closest('button[data-copy-code]');
      if (copyBtn) {
        mnCopyText(copyBtn.getAttribute('data-copy-code'), function () {
          inviteShowMessage('邀请码已复制到剪贴板。', false);
        }, function () {
          inviteShowMessage('复制失败，请手动选中邀请码复制。', true);
        });
        return;
      }
      var revokeBtn = target.closest('button[data-invite-id]');
      if (revokeBtn) revokeInvite(revokeBtn.getAttribute('data-invite-id'));
    });
    byId('inviteResult').addEventListener('click', function (event) {
      var target = event.target;
      if (!target || !target.closest) return;
      var copyBtn = target.closest('button[data-copy-code]');
      if (!copyBtn) return;
      mnCopyText(copyBtn.getAttribute('data-copy-code'), function () {
        inviteShowMessage('邀请码已复制到剪贴板。', false);
      }, function () {
        inviteShowMessage('复制失败，请手动选中邀请码复制。', true);
      });
    });
  }

  function renderCosts(data) {
    var totals = data.totals || {};
    var users = Array.isArray(data.users) ? data.users : [];
    var totalsEl = byId('costTotals');
    totalsEl.innerHTML = '<div class="billing-metrics">'
      + metric('平台成本', '<b>' + fmtCny(totals.platform_cost_cny) + '</b>', '不含用户自带 Key')
      + metric('用户自带 Key', '<b>' + fmtCny(totals.user_cost_cny) + '</b>', 'BYOK 金额照记、平台成本 0')
      + metric('转写分钟', '<b>' + fmtMinutes(totals.asr_minutes) + '</b>', '本月 ASR 秒数 ÷ 60')
      + metric('Agent 次数', '<b>' + fmtCount(totals.agent_calls) + '</b>', '按任务去重')
      + '</div>';
    var usersEl = byId('costUsers');
    if (!users.length) {
      usersEl.innerHTML = '<div class="empty-state" role="status"><h3 class="empty-title">本月暂无用量</h3>'
        + '<p>该月份没有 usage_record 记录；换个月份或等任务完成后回来查看。</p></div>';
      return;
    }
    var rows = users.map(function (user) {
      return '<tr>'
        + '<td>' + escapeHtml(user.username === null || user.username === undefined
          ? '（用户 #' + user.user_id + '）' : user.username) + '</td>'
        + '<td class="num">' + fmtCount(user.user_id) + '</td>'
        + '<td>' + escapeHtml(user.plan || '—') + '</td>'
        + '<td class="num">' + fmtCny(user.platform_cost_cny) + '</td>'
        + '<td class="num">' + fmtCny(user.user_cost_cny) + '</td>'
        + '<td class="num">' + fmtMinutes(user.asr_minutes) + '</td>'
        + '<td class="num">' + fmtCount(user.agent_calls) + '</td>'
        + '</tr>';
    }).join('');
    usersEl.innerHTML = '<div class="table-scroll"><table class="glossary-table billing-table">'
      + '<thead><tr><th>用户</th><th>ID</th><th>套餐</th><th>平台成本</th><th>自带 Key</th>'
      + '<th>转写分钟</th><th>Agent</th></tr></thead><tbody>' + rows + '</tbody></table></div>';
  }

  function loadCosts() {
    var month = byId('costMonth').value;
    var url = 'api/v1/admin/costs';
    if (month) url += '?month=' + encodeURIComponent(month);
    var btn = byId('costReloadBtn');
    btn.disabled = true;
    getJson(url).then(function (data) {
      btn.disabled = false;
      if (data.__httpStatus !== 200) {
        byId('costTotals').innerHTML = '';
        byId('costUsers').innerHTML = '';
        var msg = byId('costMsg');
        msg.textContent = '成本看板加载失败（HTTP ' + data.__httpStatus + '）。请稍后刷新重试。';
        msg.hidden = false;
        return;
      }
      byId('costMsg').hidden = true;
      renderCosts(data);
    }, function () {
      btn.disabled = false;
      var msg = byId('costMsg');
      msg.textContent = '成本看板加载失败：服务暂时不可用。';
      msg.hidden = false;
    });
  }

  /* ---------------- 启动 ---------------- */

  loadBilling();

  if (mnGetToken() && currentUserRole() === 'ADMIN') {
    byId('invitesSection').hidden = false;
    byId('costsSection').hidden = false;
    byId('costMonth').value = shanghaiMonth();
    bindInviteActions();
    loadInvites();
    loadCosts();
    byId('costMonth').addEventListener('change', loadCosts);
    byId('costReloadBtn').addEventListener('click', loadCosts);
  }
})();