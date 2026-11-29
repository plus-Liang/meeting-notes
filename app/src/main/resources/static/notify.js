/* 录音纪要平台 · 任务完成/失败通知（T4.111，D-259：站内 + 浏览器桌面通知，不做邮件/SMTP）
 * 纯浏览器 JS、零依赖：每 20s 轮询 counts（不含回收站）。增量用「水位」（返工单 B2）：
 * mn_notify_maxid_<uid> 记已处理的最大任务 id；首轮（快照/水位缺失）拉两份列表只写快照+水位
 * 不提示历史；之后 done/dead 变大时各拉最近 5 条，只提示 id>水位 的真新增，多条合并一条
 * 「N 个任务已完成/失败」。通道：站内 mnToast（复用 .mn-drawer-toast）+ 桌面 Notification。
 * 纪律：自带 Bearer 直接 fetch 不用 apiFetch（401/403 只静默停本轮，绝不登出跳转）；无令牌不轮询；
 * baseline/maxid/seen 按用户 id 分桶，seen 只留 50 个且每轮落盘（B1）；列表拉取失败不推进任何
 * 状态下轮重试（水位+seen 幂等）；所有解析与通知调用吞异常——绝不让页面报错。
 */
(function () {
  'use strict';

  var POLL_MS = 20000; /* 卡面：≥10s；20s 平衡实时性与 counts 日志噪声 */
  var SEEN_CAP = 50;   /* 已提示 id 上限（卡面：只存最近 50 个） */
  var LIST_LIMIT = 5;  /* 计数变大时各拉最近 5 条（卡面） */

  /* ---- 站内 toast：样式复用 .mn-drawer-toast（components.css 墨底 pill，body 级 fixed，2s 消失）。
   * 基线 fa6a4df 没有全局 mnToast（drawer.js 只有 mnDrawerToast 且仅 index/tasks 两页加载）→
   * 在此补全局实现，四个页面统一可用（task.html 原有一处悬空调用顺带修好）。 ---- */
  function mnToast(text) {
    var old = document.querySelector('.mn-drawer-toast');
    if (old) old.remove();
    var el = document.createElement('div');
    el.className = 'mn-drawer-toast';
    el.setAttribute('role', 'status');
    el.textContent = text;
    document.body.appendChild(el);
    requestAnimationFrame(function () { el.classList.add('show'); });
    setTimeout(function () { el.classList.remove('show'); setTimeout(function () { el.remove(); }, 260); }, 2000);
  }
  if (typeof window.mnToast !== 'function') { window.mnToast = mnToast; }

  function lsGet(key) { try { return localStorage.getItem(key); } catch (e) { return null; } }
  function lsSet(key, value) { try { localStorage.setItem(key, value); } catch (e) { /* 隐私模式等：静默降级 */ } }
  /* JSON 读取兜底：坏数据/缺失一律回退 fallback（快照/水位缺失 = 首次运行只写不提示） */
  function readJson(key, fallback) {
    try { var v = JSON.parse(lsGet(key)); return v === null || v === undefined ? fallback : v; }
    catch (e) { return fallback; }
  }
  /* 用户 id：mn_user 由 auth.js 写入；缺失时退 '0'（键仍稳定，不报错） */
  function currentUserId() {
    try {
      var user = typeof mnCurrentUser === 'function' ? mnCurrentUser() : null;
      return user && user.user_id !== undefined ? String(user.user_id) : '0';
    } catch (e) { return '0'; }
  }

  /* 直接 fetch + Bearer（不用 apiFetch：401/403 静默返回 null，不清登录态、不跳登录页） */
  function fetchJson(path) {
    var token = '';
    try { token = mnGetToken() || ''; } catch (e) { token = ''; }
    return fetch(path, { headers: { 'Authorization': 'Bearer ' + token } }).then(function (resp) {
      if (resp.status === 401 || resp.status === 403 || !resp.ok) return null;
      return resp.json().catch(function () { return null; });
    }, function () { return null; }); /* 网络错误：本轮静默跳过 */
  }

  /* 桌面通知：三道闸（浏览器支持 / 已授权 / 开关开启）任一不满足就不发；失败吞掉 */
  function desktopNotify(title, body, tag) {
    try {
      if (typeof window.Notification !== 'function') return;
      if (window.Notification.permission !== 'granted') return;
      if (lsGet('mn_notify_enabled') !== '1') return;
      var n = new window.Notification(title, { body: body, tag: tag });
      setTimeout(function () { try { n.close(); } catch (e) { /* 已自动关闭 */ } }, 8000);
    } catch (e) { /* 桌面通知失败不影响站内提示 */ }
  }

  /* 对一批真新增任务双通道提示（B2）：id≤水位=历史一律跳过；id 全记 seen（落盘在 announce）；多条合并一条 */
  function announceBatch(items, kind, seen, state) {
    var fresh = [], i, item;
    for (i = 0; i < items.length; i++) {
      item = items[i] || {};
      if (typeof item.id !== 'number' || item.id <= state.maxId || seen.indexOf(String(item.id)) >= 0) continue;
      fresh.push(item);
    }
    if (!fresh.length) return;
    for (i = 0; i < fresh.length; i++) seen.push(String(fresh[i].id));
    var topId = fresh[0].id;
    for (i = 1; i < fresh.length; i++) { if (fresh[i].id > topId) topId = fresh[i].id; }
    if (topId > state.maxId) state.maxId = topId; /* 水位推进到本批最大 id（B2-2） */
    if (fresh.length > 1) {
      var label = kind === 'DONE' ? fresh.length + ' 个任务已完成' : fresh.length + ' 个任务失败，可在台账查看原因';
      mnToast(label);
      desktopNotify(kind === 'DONE' ? '转写完成' : '转写失败', label, 'mn-batch-' + kind.toLowerCase() + '-' + topId);
      return;
    }
    var it = fresh[0], name = String(it.display_name || it.original_name || ('任务 ' + it.id));
    if (kind === 'DONE') {
      mnToast('任务「' + name + '」已完成');
      desktopNotify('转写完成', name, 'mn-task-' + it.id);
    } else {
      mnToast('任务「' + name + '」失败，可在台账查看原因');
      desktopNotify('转写失败', '失败：' + (it.error_code ? String(it.error_code) : '查看台账'), 'mn-task-' + it.id);
    }
  }

  /* 计数变大 → 各拉最近 5 条 → 按 id>水位过滤提示 → seen 每轮落盘（B1）；返回两份列表是否都拉成功
   * （失败时不推进快照，下一轮重试，幂等）。 */
  function announce(grewDone, grewDead, uid) {
    var seenKey = 'mn_notify_seen_' + uid;
    var maxKey = 'mn_notify_maxid_' + uid;
    var seen = readJson(seenKey, []);
    if (!Array.isArray(seen)) seen = [];
    var stored = readJson(maxKey, 0);
    var initMax = typeof stored === 'number' && isFinite(stored) ? stored : 0;
    var state = { maxId: initMax };
    function pull(status) {
      return fetchJson('api/v1/tasks?status=' + status + '&limit=' + LIST_LIMIT).then(function (data) {
        if (!data) return false; /* 拉取失败：不提示、不推进水位/seen，下轮重试（B2-4） */
        announceBatch(Array.isArray(data.items) ? data.items : [], status, seen, state);
        return true;
      });
    }
    var jobs = [];
    if (grewDone) jobs.push(pull('DONE'));
    if (grewDead) jobs.push(pull('DEAD'));
    return Promise.all(jobs).then(function (oks) {
      var allOk = oks.length === 0 || oks.every(function (ok) { return ok; });
      if (seen.length > SEEN_CAP) seen = seen.slice(seen.length - SEEN_CAP);
      lsSet(seenKey, JSON.stringify(seen)); /* B1：不受 allOk 影响，每轮都写回（只含提示过的 id） */
      if (state.maxId > initMax) lsSet(maxKey, JSON.stringify(state.maxId));
      return allOk;
    });
  }

  /* 首轮/水位缺失（B2-1）：拉两份列表只为写「当前最大任务 id」水位 + 快照对齐到本轮 counts，不提示历史；
   * 任一列表拉取失败 → 什么都不写，下轮重试（宁可晚提示，也不弹历史）。 */
  function seedMaxId(uid, counts) {
    return Promise.all([
      fetchJson('api/v1/tasks?status=DONE&limit=' + LIST_LIMIT),
      fetchJson('api/v1/tasks?status=DEAD&limit=' + LIST_LIMIT)
    ]).then(function (rs) {
      if (!rs[0] || !rs[1]) return null;
      var top = 0;
      for (var i = 0; i < rs.length; i++) {
        var items = Array.isArray(rs[i].items) ? rs[i].items : [];
        for (var j = 0; j < items.length; j++) {
          var id = items[j] && items[j].id;
          if (typeof id === 'number' && id > top) top = id;
        }
      }
      lsSet('mn_notify_maxid_' + uid, JSON.stringify(top));
      lsSet('mn_notify_baseline_' + uid, JSON.stringify({ done: counts.done, dead: counts.dead }));
      return null;
    });
  }

  var busy = false;
  /* 一轮轮询：counts → 首轮/水位缺失只写不提示 → 比快照变大才拉列表做增量提示；异常全吞 */
  function pollOnce() {
    if (busy) return; /* 上一轮未归：跳过（后台标签页被浏览器限频时防堆积） */
    busy = true;
    var uid = currentUserId();
    fetchJson('api/v1/tasks/counts').then(function (counts) {
      if (!counts || typeof counts.done !== 'number' || typeof counts.dead !== 'number') return null;
      var baseline = readJson('mn_notify_baseline_' + uid, null);
      if (!baseline || typeof baseline.done !== 'number' || typeof baseline.dead !== 'number' ||
          typeof readJson('mn_notify_maxid_' + uid, null) !== 'number') {
        return seedMaxId(uid, counts); /* 首次/升级后首轮：只写快照+水位，不提示（B2-1） */
      }
      var grewDone = counts.done > baseline.done;
      var grewDead = counts.dead > baseline.dead;
      if (!grewDone && !grewDead) return null;
      return announce(grewDone, grewDead, uid).then(function (allOk) {
        /* 两份列表都成功才推进快照；任一失败下一轮重试（水位+seen 保证不重复提示） */
        if (allOk) lsSet('mn_notify_baseline_' + uid, JSON.stringify({ done: counts.done, dead: counts.dead }));
      });
    }).then(function () { busy = false; }, function () { busy = false; });
  }

  /* ---- C2：设置页开关（#notifyToggle / #notifyHint）——仅设置页有这两个元素 ---- */
  function bindSettingsToggle() {
    var btn = document.getElementById('notifyToggle');
    var hint = document.getElementById('notifyHint');
    if (!btn || !hint) return;
    if (typeof window.Notification !== 'function') {
      btn.hidden = true;
      hint.textContent = '当前浏览器不支持桌面通知'; return;
    }
    function render() {
      if (lsGet('mn_notify_enabled') === '1') {
        btn.textContent = '关闭桌面通知';
        hint.textContent = '已开启';
        return;
      }
      btn.textContent = '开启桌面通知';
      var p = window.Notification.permission;
      hint.textContent = p === 'denied' ? '浏览器已拒绝，请在站点设置里允许通知'
                                        : (p === 'granted' ? '已授权' : '未授权');
    }
    render();
    btn.addEventListener('click', function () {
      try {
        if (lsGet('mn_notify_enabled') === '1') { /* 已开启 → 点击关闭（不撤授权，只关开关） */
          lsSet('mn_notify_enabled', '0'); render();
          return;
        }
        window.Notification.requestPermission().then(function (perm) {
          if (perm === 'granted') { lsSet('mn_notify_enabled', '1'); }
          render(); /* denied → 「浏览器已拒绝…」；granted → 「已开启」 */
        }).catch(function () { /* 忽略：通知开关非关键路径 */ });
      } catch (e) { /* 忽略 */ }
    });
  }

  function start() {
    bindSettingsToggle();
    if (!mnGetToken()) return; /* 无令牌：不启动轮询（不跳转、不报错，卡面 C1） */
    pollOnce();
    setInterval(pollOnce, POLL_MS); /* 页面隐藏也继续：后台完成正是通知的用途 */
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start);
  } else {
    start();
  }
})();
