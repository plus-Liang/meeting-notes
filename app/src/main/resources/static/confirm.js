/* ===== T4.57：站内确认弹窗（共享组件）——替代浏览器原生 confirm 弹窗 =====
 * Promise<boolean>；焦点落「取消」（破坏性操作回车不误删）、Esc/点遮罩=取消、关闭后焦点归还触发元素。
 * 自包含实现：标题/正文用 textContent 注入，不依赖各页的 escapeHtml。
 *
 * 2026-12-20 弹窗统一（用户已定：全站弹窗固定尺寸、先渲染后显示）：
 *   1) 改**单例**——页面加载时只创建一次 DOM 并常驻 body，之后仅切换 hidden；
 *      旧实现每次 confirm 都 new 一套再 remove，尺寸从 0 撑开的那一帧就是「闪」的来源。
 *   2) 尺寸固定：宽 430（窄屏 calc(100vw - 32px)）、max-height 70vh；正文超出时正文区内滚，按钮不上移。
 *   3) 打开顺序：先填标题/正文/按钮文案，再取消 hidden；无入场位移/缩放动画（只有 120ms 透明度可选）。
 *   4) 锁滚动统一走 shell-app.js 的 mnScrollLock（引用计数；页面没加载 shell-app.js 时退回行内 overflow）。
 * 行为契约（Promise 返回值 / 焦点落点 / Esc / 遮罩点击）与 T4.53 验收版逐字一致（tasks.html / task.html / settings.html 共用）。 */
(function () {
  'use strict';
  var mask = null, panel = null, titleEl = null, descEl = null, okBtn = null, cancelBtn = null;
  var isOpen = false, pending = null, prevFocus = null, styled = false;

  function lockScroll() {
    if (window.mnScrollLock) { window.mnScrollLock(); return; }
    document.body.style.overflow = 'hidden';
  }
  function unlockScroll() {
    if (window.mnScrollUnlock) { window.mnScrollUnlock(); return; }
    document.body.style.overflow = '';
  }

  /* 只建一次：createElement 全部在首次 confirm 前完成，之后复用 */
  function build() {
    if (mask) return;
    mask = document.createElement('div');
    mask.className = 'dlg-mask';
    mask.hidden = true;
    panel = document.createElement('div');
    panel.className = 'dlg-panel';
    panel.setAttribute('role', 'dialog');
    panel.setAttribute('aria-modal', 'true');
    panel.setAttribute('aria-labelledby', 'dlgTitle');
    panel.setAttribute('aria-describedby', 'dlgDesc');
    titleEl = document.createElement('h2');
    titleEl.id = 'dlgTitle';
    titleEl.className = 'dlg-title';
    descEl = document.createElement('p');
    descEl.id = 'dlgDesc';
    descEl.className = 'dlg-desc';
    var actions = document.createElement('div');
    actions.className = 'dlg-actions';
    cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.id = 'dlgCancel';
    cancelBtn.className = 'btn-secondary';
    cancelBtn.textContent = '取消';
    okBtn = document.createElement('button');
    okBtn.type = 'button';
    okBtn.id = 'dlgOk';
    okBtn.className = 'btn-danger';
    actions.appendChild(cancelBtn);
    actions.appendChild(okBtn);
    panel.appendChild(titleEl);
    panel.appendChild(descEl);
    panel.appendChild(actions);
    mask.appendChild(panel);
    document.body.appendChild(mask);
    cancelBtn.addEventListener('click', function () { done(false); });
    okBtn.addEventListener('click', function () { done(true); });
    mask.addEventListener('click', function (e) { if (e.target === mask) { done(false); } });
    document.addEventListener('keydown', onKey, true);
  }

  /* T4.68 C2（D-211/K-137）样式表兜底：components-misc.css 缺失/旧缓存（没有 .dlg-* 规则）时，
   * 弹窗会退化成文档流末尾的普通块（实测：面板落到页面左下角、遮罩透明）。插入后读一次 computed position：
   * 不是 fixed ⇒ .dlg-* 没生效，补关键内联样式；样式表正常时一个字节不改。只在首次打开时判一次。 */
  function ensureStyled() {
    if (styled) return;
    styled = true;
    if (getComputedStyle(mask).position !== 'fixed') {
      mask.style.cssText = 'position:fixed; inset:0; z-index:90; background:rgba(20,18,14,0.45);'
        + ' display:flex; align-items:center; justify-content:center;';
      panel.style.cssText = 'position:relative; width:430px; max-width:calc(100vw - 32px); max-height:70vh;'
        + ' display:flex; flex-direction:column; background:#fff; border-radius:12px; padding:20px;';
    }
  }

  function done(val) {
    if (!isOpen) return;
    isOpen = false;
    mask.hidden = true;
    unlockScroll();
    if (prevFocus && document.contains(prevFocus) && prevFocus.focus) {
      try { prevFocus.focus({ preventScroll: true }); } catch (e) { try { prevFocus.focus(); } catch (e2) { /* 忽略 */ } }
    }
    prevFocus = null;
    var fn = pending;
    pending = null;
    if (fn) fn(val);
  }

  function onKey(e) {
    if (!isOpen) return;
    if (e.key === 'Escape') { e.stopPropagation(); done(false); }
  }

  function confirmDialog(opts) {
    return new Promise(function (resolve) {
      if (!document.body) { resolve(false); return; }
      build();
      if (isOpen) done(false); /* 后来者顶掉旧弹窗：旧的按「取消」结账 */
      isOpen = true;
      pending = resolve;
      prevFocus = document.activeElement;
      /* 先渲染内容：标题 / 正文 / 按钮文案全部写好后再取消 hidden（不存在先显示空壳的中间帧） */
      titleEl.textContent = opts && opts.title ? opts.title : '确认';
      descEl.textContent = (opts && opts.desc) || '';
      descEl.hidden = !(opts && opts.desc);
      okBtn.textContent = (opts && opts.okText) || '确定';
      lockScroll();
      ensureStyled();
      mask.hidden = false;
      try { cancelBtn.focus({ preventScroll: true }); } catch (e) { try { cancelBtn.focus(); } catch (e2) { /* 忽略 */ } }
    });
  }

  window.confirmDialog = confirmDialog;
})();