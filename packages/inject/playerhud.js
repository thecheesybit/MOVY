// Movy player HUD: a VLC-style touch layer over the main <video> of any frame (phone/tablet shell only).
// Wrapped by CosmeticBridge as (function(){ var MOVY_HUD={enabled, hide:[...], fs:[...]}; <this file> })();
// A single tap on the picture only shows or hides the controls (never play/pause); double tap seeks or toggles;
// horizontal drag scrubs. Brightness (left) and volume (right) vertical swipes are native and arrive as pointercancel;
// they are switched off while a panel, the site's menu or the lock is up. Top right: Subtitles (tracks + size), Servers,
// More (speed, picture, quality); Servers / Quality / "Choose subtitles" press the site's own button for that menu.
// Pure helpers are exported for node --test when loaded as a CommonJS module.
(function (root) {
  'use strict';

  var SLOP = 12;
  var TAP_MS = 300;
  var DOUBLE_MS = 250;

  // ---- pure helpers ----

  /** i = { connected, w, h, vw, vh, sw, sh, duration, loop, muted, inFs, fsIsVideo } */
  function isMainVideo(i) {
    if (!i || !i.connected || i.fsIsVideo) return false; // a fullscreen <video> cannot hold children
    if (!(i.w > 0 && i.h > 0 && i.vw > 0 && i.vh > 0)) return false;
    if (!(i.duration > 60 || i.duration === Infinity)) return false;
    if (i.loop || (i.muted && !i.inFs)) return false;
    if (i.w * i.h < 0.6 * i.vw * i.vh) return false;
    return !!i.inFs || i.vw * i.vh >= 0.6 * (i.sw || 0) * (i.sh || 0);
  }

  function fmt(t) {
    if (t === Infinity) return 'LIVE';
    if (!(t >= 0)) t = 0;
    t = Math.floor(t);
    var h = Math.floor(t / 3600), m = Math.floor((t % 3600) / 60), s = t % 60;
    var ss = (s < 10 ? '0' : '') + s;
    return h ? h + ':' + (m < 10 ? '0' : '') + m + ':' + ss : m + ':' + ss;
  }

  /** 'left' | 'mid' | 'right' third of the width. */
  function zone(x, w) {
    var f = w > 0 ? x / w : 0.5;
    return f < 1 / 3 ? 'left' : f > 2 / 3 ? 'right' : 'mid';
  }

  /** Drag kind from the movement so far: 'scrub' (horizontal), 'vertical' (native swipe, ignored) or ''. */
  function dragKind(dx, dy) {
    var ax = Math.abs(dx), ay = Math.abs(dy);
    if (ax > SLOP && ax > ay * 2) return 'scrub';
    if (ay > SLOP && ay > ax * 1.5) return 'vertical';
    return '';
  }

  function isTap(dx, dy, dt) {
    return dt <= TAP_MS && Math.abs(dx) <= SLOP && Math.abs(dy) <= SLOP;
  }

  /** Seek target of a horizontal drag: the full width is 90 s (or 10% of the duration when that is longer); clamped. */
  function scrubTarget(cur, duration, dx, width) {
    if (!(duration > 0) || duration === Infinity || !(width > 0)) return cur;
    var span = Math.max(90, duration * 0.1);
    return Math.max(0, Math.min(duration, cur + (dx / width) * span));
  }

  var RATES = [0.5, 0.75, 1, 1.25, 1.5, 2];
  function nextRate(r) {
    for (var i = 0; i < RATES.length; i++) if (RATES[i] > r + 0.001) return RATES[i];
    return RATES[0];
  }

  var FITS = ['contain', 'cover', 'fill'];
  function nextFit(f) {
    var i = FITS.indexOf(f);
    return FITS[(i + 1) % FITS.length];
  }

  /** Subtitle size steps (S, M, L): scale with the screen height but stay readable and never huge on a phone. */
  var SUB_SIZES = ['clamp(12px,3.6vh,18px)', 'clamp(14px,4.4vh,22px)', 'clamp(16px,5.6vh,28px)'];
  function subFont(step) {
    return SUB_SIZES[step >= 0 && step < SUB_SIZES.length ? step : 1];
  }

  /** Does a site control's text (aria-label, title, text, class) name this kind of menu? subs | servers | quality */
  var KINDS = {
    subs: /subtit|caption|\bcc\b|\bsubs?\b/i,
    servers: /server|source|mirror|provider/i,
    quality: /quality|resolution|\b(2160|1080|720|480|360)p?\b|\bhd\b|settings|gear|cog/i
  };
  function matchKind(text, kind) {
    var re = KINDS[kind];
    return !!re && typeof text === 'string' && text.length < 200 && re.test(text);
  }

  /** The subtitle tracks the browser itself knows (textTracks), for the Tracks panel: [{ i, label, on }]. */
  function trackRows(tracks) {
    var out = [];
    for (var i = 0; tracks && i < tracks.length; i++) {
      var t = tracks[i];
      if (!t || (t.kind !== 'subtitles' && t.kind !== 'captions')) continue;
      out.push({ i: i, label: t.label || t.language || 'Track ' + (out.length + 1), on: t.mode === 'showing' });
    }
    return out;
  }

  var api = { isMainVideo: isMainVideo, fmt: fmt, zone: zone, dragKind: dragKind, isTap: isTap, scrubTarget: scrubTarget, nextRate: nextRate, nextFit: nextFit,
    subFont: subFont, matchKind: matchKind, trackRows: trackRows, RATES: RATES };
  if (typeof module === 'object' && module && module.exports) { module.exports = api; return; }

  // ---- runtime ----
  var opts = typeof MOVY_HUD !== 'undefined' ? MOVY_HUD : null;
  if (!opts || !opts.enabled || root.__movyHud || !root.document) return;
  try { if (root.MovyAdblock && root.MovyAdblock.hudEnabled && !root.MovyAdblock.hudEnabled()) return; } catch (e) { /* default on */ }
  var doc = root.document;

  var video = null;     // current main video
  var host = null;      // our element
  var shadow = null;
  var ui = {};
  var visible = false;
  var locked = false;
  var siteMode = false;
  var siteTimer = 0, hideTimer = 0, lockTimer = 0, raf = 0, pollTimer = 0;
  var fit = 'contain';
  var showRemaining = false;
  var subSize = 1; // Medium; the app keeps the choice (MovyAdblock.hudSubSize)
  try { if (root.MovyAdblock && root.MovyAdblock.hudSubSize) subSize = root.MovyAdblock.hudSubSize(); } catch (e) { /* default */ }
  var hideStyle = null;
  var seekAccum = 0, seekAccumAt = 0;

  var ICON = {
    play: 'M8 5v14l11-7z',
    pause: 'M6 5h4v14H6zM14 5h4v14h-4z',
    back10: 'M12 5V1L7 6l5 5V7a6 6 0 1 1-6 6H4a8 8 0 1 0 8-8z',
    fwd10: 'M12 5V1l5 5-5 5V7a6 6 0 1 0 6 6h2a8 8 0 1 1-8-8z',
    lock: 'M17 9h-1V7a4 4 0 0 0-8 0v2H7a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-8a2 2 0 0 0-2-2zM10 7a2 2 0 0 1 4 0v2h-4z',
    fs: 'M5 5h5v2H7v3H5zM14 5h5v5h-2V7h-3zM5 14h2v3h3v2H5zM17 14h2v5h-5v-2h3z',
    cc: 'M19 4H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V6a2 2 0 0 0-2-2zm-8 7H9.5v-.5h-2v3h2V13H11v1a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1v-4a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1zm7 0h-1.5v-.5h-2v3h2V13H18v1a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1v-4a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1z',
    servers: 'M4 4h16v6H4zM4 14h16v6H4zM7 6.5h2v1H7zM7 16.5h2v1H7z',
    more: 'M12 7a2 2 0 1 0 0-4 2 2 0 0 0 0 4zm0 7a2 2 0 1 0 0-4 2 2 0 0 0 0 4zm0 7a2 2 0 1 0 0-4 2 2 0 0 0 0 4z',
    fit: 'M3 5h18v14H3zM5 7v10h14V7zM8 9h2v2H8zM14 13h2v2h-2z'
  };

  function svg(path, size) {
    var s = size || 26;
    return '<svg viewBox="0 0 24 24" width="' + s + '" height="' + s + '" fill="#fff"><path d="' + path + '"/></svg>';
  }

  // Layout after VLC for Android: the picture stays clear; top right holds the few things a viewer picks during a film
  // (subtitles, servers, more), the bottom only the time line with lock (left) and aspect ratio (right). Choices open in a
  // side panel over the picture, one tap away, and close by tapping the picture.
  // Look: the Movie Player design system (Theatre). Chrome is glass over the film (glass-strong + blur + rim light);
  // projector red only on Play, phosphor lime only on progress and focus, marquee white for the chosen option;
  // timecodes in mono, panel headings as tracked uppercase labels; every press sinks to 0.96 and springs back.
  var MP = {
    ink: '#f5f5f7', muted: '#a1a1aa', faint: '#8a8a94', glass: 'rgba(28,28,34,.72)', raised: '#1a1a1f', overlay: '#24242b',
    rim: 'inset 0 1px 0 rgba(255,255,255,.14),inset 0 0 0 1px rgba(255,255,255,.06)', lift: '0 24px 48px -16px rgba(0,0,0,.7)',
    projector: '#e5192e', glowP: '0 8px 32px -4px rgba(229,25,46,.55)', phosphor: '#d6ff3c', glowL: '0 0 28px rgba(214,255,60,.45)',
    line: 'rgba(255,255,255,.14)', spring: 'cubic-bezier(.3,1.5,.5,1)', out: 'cubic-bezier(.2,.8,.2,1)',
    sans: '"Movy Geist","Geist","Helvetica Neue",system-ui,sans-serif', mono: '"Movy Geist Mono","Geist Mono",ui-monospace,"Roboto Mono",monospace'
  };
  var GLASS = 'background:' + MP.glass + ';-webkit-backdrop-filter:blur(40px) saturate(160%);backdrop-filter:blur(40px) saturate(160%);box-shadow:' + MP.rim + ';';
  var CSS = ':host{all:initial}' +
    '.layer{position:fixed;left:0;top:0;right:0;bottom:0;touch-action:none;user-select:none;-webkit-user-select:none;font:600 15px/1.2 ' + MP.sans + ';color:' + MP.ink + ';-webkit-tap-highlight-color:transparent}' +
    '.layer.site{pointer-events:none}' +
    '.fade{opacity:0;transition:opacity .24s ' + MP.out + ';pointer-events:none}.fade.on{opacity:1}.fade.on [data-ctl]{pointer-events:auto}' +
    '.shade{position:absolute;left:0;right:0;bottom:0;height:42%;background:linear-gradient(transparent,rgba(0,0,0,.72))}' +
    '.shadeT{position:absolute;left:0;right:0;top:0;height:30%;background:linear-gradient(rgba(0,0,0,.6),transparent)}' +
    '.top{position:absolute;top:0;right:0;padding:10px 14px;display:flex;gap:8px;align-items:center}' +
    '.center{position:absolute;left:0;right:0;top:50%;transform:translateY(-50%);display:flex;justify-content:center;align-items:center;gap:44px}' +
    'button{all:unset;box-sizing:border-box;min-width:44px;min-height:44px;display:flex;align-items:center;justify-content:center;border-radius:999px;cursor:pointer;padding:6px;color:' + MP.ink + '}' +
    '[data-ctl]{transition:scale .16s ' + MP.spring + ',box-shadow .16s,background-color .16s}[data-ctl]:not(.track):active{scale:.96;transition-duration:.09s}' +
    'button:focus-visible,.opt:focus-visible,.chip:focus-visible{outline:2px solid ' + MP.phosphor + ';outline-offset:2px}' +
    'button.key{width:52px;height:52px;' + GLASS + '}' +
    'button.big{width:72px;height:72px;background:' + MP.projector + ';box-shadow:' + MP.glowP + ',inset 0 1px 0 rgba(255,255,255,.25)}button.big svg{width:36px;height:36px}' +
    'button.pill{height:40px;min-height:40px;padding:0 14px 0 12px;gap:8px;' + GLASS + 'font:600 14px/1 ' + MP.sans + '}' +
    'button.round{width:40px;height:40px;min-height:40px;' + GLASS + '}' +
    '.bottom{position:absolute;left:0;right:0;bottom:0;padding:0 18px 8px}' +
    '.bar{display:flex;align-items:center;gap:12px}' +
    '.bar span{min-width:52px;text-align:center;font:500 13px/16px ' + MP.mono + ';font-variant-numeric:tabular-nums;color:' + MP.muted + '}' +
    '.bar span:first-child{color:' + MP.ink + '}' +
    '.track{position:relative;flex:1;height:40px;touch-action:none}' +
    '.rail{position:absolute;left:0;right:0;top:18px;height:4px;border-radius:999px;background:' + MP.line + ';transition:height .16s ' + MP.out + ',top .16s ' + MP.out + '}' +
    '.track.drag .rail{top:16px;height:8px}' +
    '.buf,.cur{position:absolute;left:0;top:0;bottom:0;border-radius:999px;width:0}.buf{background:rgba(255,255,255,.22)}.cur{background:' + MP.phosphor + ';box-shadow:' + MP.glowL + '}' +
    '.knob{position:absolute;top:12px;width:16px;height:16px;margin-left:-8px;border-radius:50%;background:' + MP.phosphor + ';box-shadow:' + MP.glowL + ';transition:scale .16s ' + MP.spring + '}' +
    '.track.drag .knob{scale:1.3}' +
    '.row{display:flex;justify-content:space-between;align-items:center}' +
    '.label{position:absolute;left:50%;top:20%;transform:translateX(-50%);padding:10px 18px;border-radius:999px;' + GLASS + 'font:600 20px/1 ' + MP.mono + ';font-variant-numeric:tabular-nums;opacity:0;transition:opacity .16s;pointer-events:none}.label.on{opacity:1}' +
    '.unlock{position:absolute;left:50%;bottom:28px;transform:translateX(-50%);border-radius:999px;padding:12px 20px;' + GLASS + 'opacity:0;pointer-events:none;transition:opacity .16s}.unlock.on{opacity:1;pointer-events:auto}' +
    '.done{position:absolute;left:50%;transform:translateX(-50%);top:12px;background:#fff;color:#0b0b0e;border-radius:999px;padding:11px 20px;font:600 15px/1 ' + MP.sans + ';box-shadow:' + MP.lift + ';display:none;pointer-events:auto}.layer.site .done{display:block}' +
    '.sheet{position:absolute;top:10px;right:10px;bottom:10px;width:min(340px,48vw);border-radius:24px;' + GLASS + 'background:rgba(20,20,25,.84);box-shadow:' + MP.rim + ',' + MP.lift + ';transform:translateX(calc(100% + 16px));transition:transform .24s ' + MP.out + ';overflow-y:auto;touch-action:pan-y;padding:16px 16px 20px;box-sizing:border-box}' +
    '.sheet.on{transform:none}.sheet{scrollbar-width:none}.sheet::-webkit-scrollbar{display:none}' +
    '.sheet h3{margin:18px 4px 8px;font:600 11px/14px ' + MP.sans + ';letter-spacing:.08em;text-transform:uppercase;color:' + MP.faint + '}.sheet h3:first-child{margin-top:4px}' +
    '.opt{display:flex;align-items:center;justify-content:space-between;min-height:48px;padding:0 14px;border-radius:16px;font:500 15px/20px ' + MP.sans + '}' +
    '.opt+.opt{margin-top:4px}.opt:active{background:rgba(255,255,255,.06)}' +
    '.opt.on{background:#fff;color:#0b0b0e}.opt.on::after{content:"\\2713";margin-left:8px}.opt.on .sub{color:#3a3a40}' +
    '.opt .sub{display:block;font:400 13px/18px ' + MP.sans + ';color:' + MP.muted + ';margin-top:2px}' +
    '.chips{display:flex;flex-wrap:wrap;gap:8px}' +
    '.chip{min-width:56px;min-height:40px;padding:0 14px;border-radius:999px;background:' + MP.overlay + ';box-shadow:' + MP.rim + ';display:flex;align-items:center;justify-content:center;font:600 14px/1 ' + MP.sans + '}' +
    '.chip.on{background:#fff;color:#0b0b0e;box-shadow:none}';

  function mk(tag, cls, parent, html) {
    var e = doc.createElement(tag);
    if (cls) e.className = cls;
    if (html) e.innerHTML = html;
    if (parent) parent.appendChild(e);
    return e;
  }

  function btn(parent, key, html, cls) {
    var b = mk('button', cls || '', parent, html);
    b.setAttribute('data-ctl', key);
    return b;
  }

  function build() {
    host = doc.createElement('div');
    host.setAttribute('data-movy-hud', '1');
    host.style.cssText = 'all:initial;position:fixed;left:0;top:0;width:0;height:0;z-index:2147483646';
    shadow = host.attachShadow({ mode: 'closed' });
    mk('style', '', shadow).textContent = CSS;
    var layer = ui.layer = mk('div', 'layer', shadow);
    ui.label = mk('div', 'label', layer);
    var fade = ui.fade = mk('div', 'fade layer', layer);
    fade.style.pointerEvents = 'none';
    mk('div', 'shadeT', fade);
    mk('div', 'shade', fade);
    var top = mk('div', 'top', fade);
    btn(top, 'tracks', svg(ICON.cc, 22) + '<span>Subtitles</span>', 'pill');
    btn(top, 'servers', svg(ICON.servers, 20) + '<span>Servers</span>', 'pill');
    btn(top, 'more', svg(ICON.more, 22), 'round');
    var center = mk('div', 'center', fade);
    btn(center, 'back', svg(ICON.back10, 26), 'key');
    ui.play = btn(center, 'play', svg(ICON.play), 'big');
    btn(center, 'fwd', svg(ICON.fwd10, 26), 'key');
    var bottom = mk('div', 'bottom', fade);
    var bar = mk('div', 'bar', bottom);
    ui.cur = mk('span', '', bar, '0:00');
    var track = ui.track = mk('div', 'track', bar);
    track.setAttribute('data-ctl', 'seek');
    mk('div', 'rail', track);
    ui.buf = mk('div', 'buf', track.firstChild);
    ui.fill = mk('div', 'cur', track.firstChild);
    ui.knob = mk('div', 'knob', track);
    ui.dur = mk('span', '', bar, '0:00');
    ui.dur.setAttribute('data-ctl', 'dur');
    var row = mk('div', 'row', bottom);
    btn(row, 'lock', svg(ICON.lock, 20), 'round');
    ui.fit = btn(row, 'fit', svg(ICON.fit, 20), 'round');
    ui.unlock = mk('div', 'unlock', layer, 'Tap to unlock');
    ui.unlock.setAttribute('data-ctl', 'unlock');
    ui.done = mk('div', 'done', layer, '✓ Done');
    ui.done.setAttribute('data-ctl', 'done');
    ui.sheet = mk('div', 'sheet', layer);
    wire(layer);
  }

  // ---- side panel (Subtitles, More) ----
  var sheetKind = '';

  function opt(parent, key, text, sub, on) {
    var o = mk('div', 'opt' + (on ? ' on' : ''), parent);
    o.setAttribute('data-ctl', key);
    var t = mk('span', '', o);
    t.textContent = text;
    if (sub) { var s = mk('span', 'sub', t); s.textContent = sub; }
    return o;
  }

  function chips(parent, keyPrefix, labels, current) {
    var c = mk('div', 'chips', parent);
    for (var i = 0; i < labels.length; i++) {
      var ch = mk('div', 'chip' + (i === current ? ' on' : ''), c);
      ch.setAttribute('data-ctl', keyPrefix + i);
      ch.textContent = labels[i];
    }
  }

  function heading(text) { mk('h3', '', ui.sheet).textContent = text; }

  function fillSheet() {
    var s = ui.sheet;
    s.textContent = '';
    if (sheetKind === 'tracks') {
      heading('Subtitles');
      var rows = trackRows(video && video.textTracks);
      if (rows.length) {
        var anyOn = false;
        for (var i = 0; i < rows.length; i++) anyOn = anyOn || rows[i].on;
        opt(s, 'trk:-1', 'Off', '', !anyOn);
        for (var j = 0; j < rows.length; j++) opt(s, 'trk:' + rows[j].i, rows[j].label, '', rows[j].on);
      }
      opt(s, 'site:subs', rows.length ? 'More subtitles…' : 'Choose subtitles…', 'Opens the player’s own list', false);
      heading('Subtitle size');
      chips(s, 'sz:', ['Small', 'Medium', 'Large'], subSize);
    } else if (sheetKind === 'more') {
      heading('Playback speed');
      var r = video ? video.playbackRate || 1 : 1, cur = -1;
      for (var k = 0; k < RATES.length; k++) if (Math.abs(RATES[k] - r) < 0.01) cur = k;
      chips(s, 'rate:', RATES.map(function (x) { return x + '×'; }), cur);
      heading('Picture');
      chips(s, 'fit:', ['Fit', 'Fill', 'Stretch'], FITS.indexOf(fit));
      heading('Player');
      opt(s, 'site:quality', 'Quality…', 'Opens the player’s own settings', false);
      opt(s, 'site:servers', 'Servers…', 'Switch the video source', false);
      opt(s, 'fs', fsEl() ? 'Exit full screen' : 'Full screen', '', false);
    }
  }

  function openSheet(kind) {
    sheetKind = kind;
    fillSheet();
    ui.sheet.classList.add('on');
    clearTimeout(hideTimer);
    visible = false;
    ui.fade.classList.remove('on'); // like VLC: the controls step back while a panel is open
    doc.documentElement.classList.remove('movy-hud-shown');
    lastTap = null;
    gestures();
  }

  function closeSheet() {
    if (!sheetKind) return false;
    sheetKind = '';
    ui.sheet.classList.remove('on');
    gestures();
    return true;
  }

  // ---- state helpers ----
  function fsEl() { return doc.fullscreenElement || doc.webkitFullscreenElement || null; }

  function placeHost() {
    if (!host) return;
    var p = fsEl() || doc.documentElement;
    if (p && p.tagName !== 'VIDEO' && host.parentNode !== p) p.appendChild(host);
  }

  function setVisible(on) {
    visible = on;
    clearTimeout(hideTimer);
    ui.fade.classList.toggle('on', on && !locked);
    doc.documentElement.classList.toggle('movy-hud-shown', on && !locked); // subtitles step up above the time line
    if (on) {
      draw();
      if (video && !video.paused && !scrubbing) hideTimer = setTimeout(function () { setVisible(false); }, 4000);
    }
  }

  function flash(text) {
    ui.label.textContent = text;
    ui.label.classList.add('on');
    clearTimeout(flash.t);
    flash.t = setTimeout(function () { ui.label.classList.remove('on'); }, 700);
  }

  function draw() {
    if (!video || !visible) return;
    var d = video.duration, c = video.currentTime;
    if (ui.play.__paused !== video.paused) { // only on change: replacing the icon under a finger loses the tap
      ui.play.__paused = video.paused;
      ui.play.firstChild.firstChild.setAttribute('d', video.paused ? ICON.play : ICON.pause);
    }
    ui.cur.textContent = fmt(c);
    ui.dur.textContent = d === Infinity ? 'LIVE' : showRemaining && d > 0 ? '-' + fmt(d - c) : fmt(d);
    var f = d > 0 && d !== Infinity ? Math.min(1, c / d) : 0;
    ui.fill.style.width = f * 100 + '%';
    ui.knob.style.left = f * 100 + '%';
    var b = 0;
    try { for (var i = 0; i < video.buffered.length; i++) if (video.buffered.start(i) <= c && video.buffered.end(i) >= c) b = video.buffered.end(i); } catch (e) { /* none */ }
    ui.buf.style.width = (d > 0 && d !== Infinity ? Math.min(1, b / d) : 0) * 100 + '%';
  }

  function loop() {
    raf = 0;
    if (!visible || !video) return;
    draw();
    raf = root.requestAnimationFrame(loop);
  }
  function kick() { if (!raf && visible) raf = root.requestAnimationFrame(loop); }

  function seekBy(sec) {
    if (!video || !(video.duration > 0)) return;
    video.currentTime = Math.max(0, Math.min(video.duration, video.currentTime + sec));
  }
  function toggle() { if (!video) return; if (video.paused) { var p = video.play(); if (p && p.catch) p.catch(function () {}); } else video.pause(); }

  // ---- gestures ----
  var down = null, scrubbing = false, lastTap = null, tapSeq = 0;

  function ctl(e) {
    var n = e.target;
    while (n && n !== ui.layer) { if (n.getAttribute && n.getAttribute('data-ctl')) return n; n = n.parentNode; }
    return null;
  }

  function setScrub(on) {
    scrubbing = on;
    root.__movyHudScrub = on;
    if (ui.track) ui.track.classList.toggle('drag', on); // the rail thickens and the knob grows while held
  }

  function wire(layer) {
    ['click', 'dblclick', 'contextmenu', 'mousedown', 'touchstart'].forEach(function (t) {
      layer.addEventListener(t, function (e) { if (!siteMode) { e.stopPropagation(); if (t !== 'touchstart') e.preventDefault(); } }, false);
    });
    layer.addEventListener('pointerdown', function (e) {
      if (!video) return;
      e.stopPropagation();
      var c = ctl(e);
      if (locked && !(c && c.getAttribute('data-ctl') === 'unlock')) { showUnlock(); return; }
      // a panel is open (its own touches never get here): a touch anywhere else only closes it
      if (sheetKind) { down = { closeSheet: true, id: e.pointerId }; return; }
      if (c) { down = { ctl: c, id: e.pointerId, x: e.clientX, y: e.clientY }; if (c.getAttribute('data-ctl') === 'seek') { startSeekDrag(e); } return; }
      down = { x: e.clientX, y: e.clientY, t: Date.now(), id: e.pointerId, start: video.currentTime, kind: '' };
    });
    layer.addEventListener('pointermove', function (e) {
      if (!down || down.ctl || e.pointerId !== down.id) return;
      var dx = e.clientX - down.x, dy = e.clientY - down.y;
      if (!down.kind) down.kind = dragKind(dx, dy);
      if (down.kind === 'scrub' && video.duration > 0 && video.duration !== Infinity) {
        setScrub(true);
        setVisible(true);
        var t = scrubTarget(down.start, video.duration, dx, root.innerWidth);
        down.target = t;
        flash(fmt(t) + '  (' + (t >= down.start ? '+' : '-') + fmt(Math.abs(t - down.start)) + ')');
        video.currentTime = t;
      }
    });
    layer.addEventListener('pointerup', function (e) {
      var d = down;
      down = null;
      if (!d || e.pointerId !== d.id) return;
      e.stopPropagation();
      if (d.closeSheet) { closeSheet(); setVisible(true); return; } // back to the controls, as VLC does
      if (d.ctl) {
        // a row is pressed only when the finger did not scroll the panel
        if (Math.abs(e.clientX - d.x) > SLOP || Math.abs(e.clientY - d.y) > SLOP) return;
        press(d.ctl.getAttribute('data-ctl'));
        return;
      }
      if (scrubbing) { setScrub(false); setVisible(true); return; }
      if (d.kind === 'vertical' || !isTap(e.clientX - d.x, e.clientY - d.y, Date.now() - d.t)) return;
      onTap(e.clientX);
    });
    layer.addEventListener('pointercancel', function () { down = null; if (scrubbing) setScrub(false); });
    // the panel scrolls natively (touch-action: pan-y); the browser then cancels the row press, which is what we want
    ui.sheet.addEventListener('pointerdown', function (e) { e.stopPropagation(); }, false);
    ui.sheet.addEventListener('pointerdown', function (e) {
      if (!video) return;
      var c = ctl(e);
      down = c ? { ctl: c, id: e.pointerId, x: e.clientX, y: e.clientY } : null;
    }, true);
    ui.sheet.addEventListener('pointerup', function (e) {
      var d = down;
      down = null;
      e.stopPropagation();
      if (!d || !d.ctl || e.pointerId !== d.id) return;
      if (Math.abs(e.clientX - d.x) > SLOP || Math.abs(e.clientY - d.y) > SLOP) return;
      press(d.ctl.getAttribute('data-ctl'));
    }, false);
  }

  function startSeekDrag(e) {
    var track = ui.track;
    var move = function (ev) {
      var r = track.getBoundingClientRect();
      var f = Math.max(0, Math.min(1, (ev.clientX - r.left) / Math.max(1, r.width)));
      if (video.duration > 0 && video.duration !== Infinity) { setScrub(true); video.currentTime = f * video.duration; flash(fmt(video.currentTime)); draw(); }
    };
    var up = function () {
      root.removeEventListener('pointermove', move, true);
      root.removeEventListener('pointerup', up, true);
      root.removeEventListener('pointercancel', up, true);
      setScrub(false);
      down = null;
      setVisible(true);
    };
    root.addEventListener('pointermove', move, true);
    root.addEventListener('pointerup', up, true);
    root.addEventListener('pointercancel', up, true);
    move(e);
  }

  function onTap(x) {
    var now = Date.now();
    if (lastTap && now - lastTap.t <= DOUBLE_MS) {
      var wasVisible = lastTap.wasVisible;
      lastTap = null;
      setVisible(wasVisible); // the first tap of the pair toggled the HUD: undo it
      var z = zone(x, root.innerWidth);
      if (z === 'mid') { toggle(); setVisible(true); return; }
      if (now - seekAccumAt > 800) seekAccum = 0;
      seekAccumAt = now;
      seekAccum += z === 'left' ? -10 : 10;
      seekBy(z === 'left' ? -10 : 10);
      flash((seekAccum > 0 ? '+' : '') + seekAccum + ' s');
      return;
    }
    lastTap = { t: now, wasVisible: visible };
    setVisible(!visible);
  }

  function showUnlock() {
    ui.unlock.classList.add('on');
    clearTimeout(lockTimer);
    lockTimer = setTimeout(function () { ui.unlock.classList.remove('on'); }, 2000);
  }

  function setLocked(on) {
    locked = on;
    ui.unlock.classList.remove('on');
    closeSheet();
    if (on) { setVisible(false); showUnlock(); } else setVisible(true);
    gestures();
  }

  function press(k) {
    if (!video) return;
    var arg = k.indexOf(':') > 0 ? k.slice(k.indexOf(':') + 1) : '';
    var key = arg ? k.slice(0, k.indexOf(':')) : k;
    if (key === 'play') toggle();
    else if (key === 'back') seekBy(-10);
    else if (key === 'fwd') seekBy(10);
    else if (key === 'lock') { setLocked(true); return; }
    else if (key === 'unlock') { setLocked(false); return; }
    else if (key === 'fit' && !arg) { fit = nextFit(fit); applyFit(); flash(fit === 'contain' ? 'Fit' : fit === 'cover' ? 'Fill' : 'Stretch'); }
    else if (key === 'dur') showRemaining = !showRemaining;
    else if (key === 'fs') { closeSheet(); toggleFullscreen(); }
    else if (key === 'tracks' || key === 'more') { openSheet(key); return; }
    else if (key === 'servers') { enterSite('servers'); return; }
    else if (key === 'site') { closeSheet(); enterSite(arg); return; }
    else if (key === 'done') { exitSite(); return; }
    else if (key === 'trk') { pickTrack(+arg); fillSheet(); return; }
    else if (key === 'sz') { setSubSize(+arg); fillSheet(); return; }
    else if (key === 'rate') { video.playbackRate = RATES[+arg] || 1; fillSheet(); return; }
    else if (key === 'fit') { fit = FITS[+arg] || 'contain'; applyFit(); fillSheet(); return; }
    setVisible(true);
  }

  function pickTrack(i) {
    var tt = video.textTracks;
    for (var j = 0; tt && j < tt.length; j++) {
      if (tt[j].kind === 'subtitles' || tt[j].kind === 'captions') tt[j].mode = j === i ? 'showing' : 'disabled';
    }
  }

  // ---- subtitle size: the browser's captions (::cue) and the site's own subtitle box ----
  var SUBMARK = 'data-movy-sub';
  var subStyle = null;

  function setSubSize(step) {
    subSize = step;
    try { if (root.MovyAdblock && root.MovyAdblock.setHudSubSize) root.MovyAdblock.setHudSubSize(step); } catch (e) { /* not kept */ }
    applySubSize();
    flash(['Small', 'Medium', 'Large'][step] + ' subtitles');
  }

  function applySubSize() {
    if (!subStyle) {
      subStyle = doc.createElement('style');
      (doc.head || doc.documentElement).appendChild(subStyle);
    }
    var f = subFont(subSize);
    subStyle.textContent = '::cue{font-size:' + f + '!important;line-height:1.25!important}\n' +
      '[' + SUBMARK + '],[' + SUBMARK + '] *{font-size:' + f + '!important;line-height:1.25!important}\n' +
      '[' + SUBMARK + ']{transition:translate .24s cubic-bezier(.2,.8,.2,1)}\n' +
      'html.movy-hud-shown [' + SUBMARK + ']{translate:0 -72px!important}';
  }

  /** Marks the site's subtitle boxes drawn over the picture (text only, no controls) so the size applies to them. */
  function markSubs(target) {
    if (!target || !target.isConnected) return;
    var tr = target.getBoundingClientRect();
    var subs = subtitleEls();
    for (var i = 0; i < subs.length; i++) {
      var r = subs[i].getBoundingClientRect();
      var over = r.right > tr.left && r.left < tr.right && r.bottom > tr.top && r.top < tr.bottom + 4;
      if (over && !subs[i].hasAttribute(SUBMARK) && !subs[i].closest('[' + SUBMARK + ']')) subs[i].setAttribute(SUBMARK, '1');
    }
  }

  // ---- brightness / volume swipes (native) stay off while a panel, the site's menu or the lock is up ----
  var gestTimer = 0;
  function gestures() {
    var block = !!(video && (sheetKind || siteMode || locked));
    clearInterval(gestTimer); gestTimer = 0;
    var tell = function () { try { if (root.MovyAdblock && root.MovyAdblock.hudGestures) root.MovyAdblock.hudGestures(block); } catch (e) { /* old app */ } };
    tell();
    if (block) gestTimer = setInterval(tell, 5000); // the app lets a block lapse after 15 s unless it is renewed
  }

  function applyFit() { if (video) video.style.setProperty('object-fit', fit, 'important'); }

  // ---- fullscreen ----
  function pointerClick(el) {
    ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function (t) {
      var Ctor = t.indexOf('pointer') === 0 && root.PointerEvent ? root.PointerEvent : root.MouseEvent;
      el.dispatchEvent(new Ctor(t, { bubbles: true, cancelable: true, view: root, button: 0 }));
    });
  }

  function toggleFullscreen() {
    if (fsEl()) { (doc.exitFullscreen || doc.webkitExitFullscreen).call(doc); return; }
    var sels = opts.fs || [];
    for (var i = 0; i < sels.length; i++) {
      var b = null;
      try { b = doc.querySelector(sels[i]); } catch (e) { /* bad selector */ }
      if (b) { pointerClick(b); return; }
    }
    var r = video.getBoundingClientRect(), el = video, p = video.parentElement;
    while (p && p !== doc.body && p !== doc.documentElement) {
      var pr = p.getBoundingClientRect();
      if (Math.abs(pr.width - r.width) > 2 || Math.abs(pr.height - r.height) > 2) break;
      el = p; p = p.parentElement;
    }
    if (el === video) el = doc.documentElement; // a fullscreen <video> cannot show our layer
    var req = el.requestFullscreen || el.webkitRequestFullscreen;
    if (req) { try { var pr2 = req.call(el); if (pr2 && pr2.catch) pr2.catch(function () {}); } catch (e) { /* refused */ } }
  }

  // ---- hide the site's own controls while ours are up ----
  // Two HUDs on one picture is the failure this avoids. Profile selectors (opts.hide) cover known bars; everything else is
  // found generically: any interactive element drawn over the picture (and the wrapper it sits in) and any touch-catching
  // cover at the picture's centre is marked and hidden. Subtitle displays are spared. A site menu frame above a player
  // iframe has no <video> of its own, so the video frame asks its ancestors (postMessage) to hide their covers too.
  var MARK = 'data-movy-hid';
  var INTERACTIVE = 'button,[role=button],[role=slider],input,select,a[href],[aria-label],[tabindex]';
  var SUBSEL = '[class*="sub" i],[class*="caption" i],[class*="cue" i],[id*="sub" i],[id*="caption" i]';
  var hideTarget = null;   // the <video> (video frame) or the player <iframe> (ancestor frame)
  var relayFrame = null;   // ancestor frame: the iframe that asked
  var scanTimer = 0;

  function installHide() {
    if (hideStyle) return;
    var rules = ['html.movy-hud-on [' + MARK + ']'];
    var list = opts.hide || [];
    for (var i = 0; i < list.length; i++) {
      try { doc.querySelector(list[i]); rules.push('html.movy-hud-on ' + list[i]); } catch (e) { /* skip */ }
    }
    hideStyle = doc.createElement('style');
    hideStyle.textContent = rules.join(',\n') + '{opacity:0!important;pointer-events:none!important}';
    (doc.head || doc.documentElement).appendChild(hideStyle);
  }

  function subtitleEls() {
    var out = [], all;
    try { all = doc.querySelectorAll(SUBSEL); } catch (e) { return out; }
    for (var i = 0; i < all.length; i++) {
      var e = all[i];
      // a subtitle display holds text only; a subtitles button or menu is a control
      if (e.matches(INTERACTIVE) || e.closest('button,[role=button],a') || e.querySelector(INTERACTIVE)) continue;
      out.push(e);
    }
    return out;
  }

  function scanHide() {
    var target = hideTarget;
    if (!target || !target.isConnected) return;
    markSubs(target);
    var tr = target.getBoundingClientRect();
    if (!(tr.width > 0 && tr.height > 0)) return;
    var subs = subtitleEls();
    var holdsSubs = function (el) { for (var i = 0; i < subs.length; i++) if (el === subs[i] || el.contains(subs[i])) return true; return false; };
    var spare = function (el) { return el === host || el === target || el.contains(target) || el === doc.body || el === doc.documentElement; };
    var mark = function (el) {
      if (spare(el) || el.hasAttribute('data-movy-hud') || el.closest('[' + MARK + ']')) return;
      var top = el; // the whole bar, not just the button: climb while the wrapper holds neither the picture nor subtitles
      // (and is not a page-sized wrapper: only things the size of the player are bars)
      while (top.parentElement && !spare(top.parentElement) && !holdsSubs(top.parentElement)
          && top.parentElement.getBoundingClientRect().height <= root.innerHeight * 1.5) top = top.parentElement;
      top.setAttribute(MARK, '1');
    };
    var list = doc.querySelectorAll(INTERACTIVE);
    for (var i = 0; i < list.length; i++) {
      var r = list[i].getBoundingClientRect();
      if (r.width > 0 && r.height > 0 && r.right > tr.left && r.left < tr.right && r.bottom > tr.top && r.top < tr.bottom) mark(list[i]);
    }
    // covers that would eat the touch before it reaches the picture
    var stack = doc.elementsFromPoint ? doc.elementsFromPoint(tr.left + tr.width / 2, tr.top + tr.height / 2) : [];
    for (var j = 0; j < stack.length; j++) {
      if (stack[j] === target || stack[j].contains(target)) break;
      if (stack[j] !== host && !holdsSubs(stack[j])) mark(stack[j]);
    }
  }

  function unmark() {
    var m = doc.querySelectorAll('[' + MARK + ']');
    for (var i = 0; i < m.length; i++) m[i].removeAttribute(MARK);
  }

  function tellParent(what) {
    if (root.parent !== root) { try { root.parent.postMessage({ __movyHud: what }, '*'); } catch (e) { /* detached */ } }
  }

  function hideLocal(on, target) {
    clearInterval(scanTimer); scanTimer = 0;
    if (on) {
      hideTarget = target;
      installHide();
      scanHide();
      scanTimer = setInterval(scanHide, 1000); // frameworks re-render their bars
    } else {
      hideTarget = null;
      unmark();
    }
    doc.documentElement.classList.toggle('movy-hud-on', on);
  }

  // Same recipe as the TV adapter: a synthetic mouse move on a neutral spot of the picture (centre, 38% down). Sites hide
  // their bars (and close their menus) after a second or two without one, so it repeats while the site menu is wanted.
  var wakeTimer = 0;
  function wakeSite() {
    var t0 = video || relayFrame;
    var r = t0 && t0.isConnected ? t0.getBoundingClientRect() : { left: 0, top: 0, width: root.innerWidth, height: root.innerHeight };
    var x = r.left + r.width / 2, y = r.top + r.height * 0.38;
    var t = doc.elementFromPoint(x, y) || t0;
    if (!t) return;
    ['mouseover', 'mousemove', 'pointermove'].forEach(function (n, i) {
      var Ctor = n === 'pointermove' && root.PointerEvent ? root.PointerEvent : root.MouseEvent;
      try { t.dispatchEvent(new Ctor(n, { bubbles: true, cancelable: true, view: root, clientX: x + (i % 2), clientY: y })); } catch (e) { /* ignore */ }
    });
  }
  function keepAwake(on) {
    clearInterval(wakeTimer); wakeTimer = 0;
    if (on) { wakeSite(); wakeTimer = setInterval(wakeSite, 1500); }
  }

  /** what: 'on' (our controls), 'site' (site menu: show and wake the site's bars), 'off' (no main video). */
  function setHide(what) {
    hideLocal(what === 'on', video);
    keepAwake(what === 'site');
    tellParent(what);
  }

  // ancestor frames: a player frame below asks for the same treatment of whatever this document draws over it
  root.addEventListener('message', function (e) {
    var what = e.data && e.data.__movyHud;
    if (!what || !e.source) return;
    if (what === 'touch') { touchSite(); return; }
    if (what === 'open') { if (!video && !openSiteMenu(String(e.data.kind || ''))) tellParentOpen(e.data.kind); return; }
    var frames = doc.querySelectorAll('iframe'), f = null;
    for (var i = 0; i < frames.length; i++) if (frames[i].contentWindow === e.source) f = frames[i];
    if (!f || video) return;
    relayFrame = what === 'off' ? null : f;
    if (what !== 'off') { applySubSize(); markSubs(f); }
    hideLocal(what === 'on', f);
    keepAwake(what === 'site');
    tellParent(what);
  });
  root.addEventListener('pointerdown', function (e) {
    if (relayFrame && relayFrame.contentWindow) { try { relayFrame.contentWindow.postMessage({ __movyHud: 'touch' }, '*'); } catch (x) { /* gone */ } }
    if (siteMode && !(e.composedPath && e.composedPath()[0] === ui.done)) touchSite();
  }, true);

  // ---- site mode ----
  // Our controls step aside and the site's own bars come back. With a kind (subs, servers, quality) the site's matching
  // button is pressed for the viewer, so its list opens straight away instead of hunting for it in two overlapping bars.
  function enterSite(kind) {
    siteMode = true;
    closeSheet();
    setVisible(false);
    ui.layer.classList.add('site');
    setHide('site');
    touchSite();
    gestures();
    if (kind) setTimeout(function () { if (siteMode && !openSiteMenu(kind)) tellParentOpen(kind); }, 350);
  }
  function touchSite() { clearTimeout(siteTimer); if (siteMode) siteTimer = setTimeout(exitSite, 10000); }
  function exitSite() {
    siteMode = false;
    clearTimeout(siteTimer);
    ui.layer.classList.remove('site');
    setHide('on');
    setVisible(true);
    gestures();
  }

  function tellParentOpen(kind) {
    if (root.parent !== root) { try { root.parent.postMessage({ __movyHud: 'open', kind: String(kind) }, '*'); } catch (e) { /* detached */ } }
  }

  /** Presses the site's own control for this kind of menu in this document; false when there is none on screen. */
  function openSiteMenu(kind) {
    var area = video || relayFrame;
    var ar = area && area.isConnected ? area.getBoundingClientRect() : null;
    var list = doc.querySelectorAll(INTERACTIVE), best = null, bestOver = false;
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (el === host || el.closest('[data-movy-hud]')) continue;
      var r = el.getBoundingClientRect();
      if (!(r.width > 0 && r.height > 0)) continue;
      var txt = [el.getAttribute('aria-label'), el.getAttribute('title'), el.getAttribute('data-tooltip'),
        (el.textContent || '').trim().slice(0, 40), typeof el.className === 'string' ? el.className : '', el.id].join(' ');
      if (!matchKind(txt, kind)) continue;
      var over = !!ar && r.right > ar.left && r.left < ar.right && r.bottom > ar.top && r.top < ar.bottom;
      if (!best || (over && !bestOver)) { best = el; bestOver = over; }
    }
    if (best) pointerClick(best);
    return !!best;
  }

  // ---- candidate tracking ----
  function infoOf(v) {
    var r = v.getBoundingClientRect(), f = fsEl();
    return { connected: v.isConnected, w: r.width, h: r.height, vw: root.innerWidth, vh: root.innerHeight,
      sw: root.screen.width, sh: root.screen.height, duration: v.duration, loop: v.loop, muted: v.muted,
      inFs: !!(f && (f === v || f.contains(v))), fsIsVideo: !!(f && f.tagName === 'VIDEO') };
  }

  function pick() {
    var vs = doc.querySelectorAll('video');
    for (var i = 0; i < vs.length; i++) if (isMainVideo(infoOf(vs[i]))) return vs[i];
    return null;
  }

  function detach() {
    if (!video) return;
    video = null;
    siteMode = false; locked = false;
    setScrub(false);
    clearTimeout(siteTimer); clearTimeout(hideTimer);
    if (host && host.parentNode) host.parentNode.removeChild(host);
    sheetKind = '';
    if (ui.sheet) ui.sheet.classList.remove('on');
    setHide('off');
    gestures(); // no video: swipes are free again
    stopPoll();
  }

  // The app answers this address itself with the bundled Geist files (AdblockWebViewClient.FONT_HOST); nothing goes to the
  // network. @font-face does not work inside a shadow root, so the faces are declared on the page under our own names.
  var FONT_URL = 'https://fonts.movy.invalid/';
  function installFonts() {
    if (doc.getElementById('__movy_fonts')) return;
    var s = doc.createElement('style');
    s.id = '__movy_fonts';
    s.textContent = '@font-face{font-family:"Movy Geist";src:url(' + FONT_URL + 'Geist.ttf) format("truetype");font-weight:100 900;font-display:swap}' +
      '@font-face{font-family:"Movy Geist Mono";src:url(' + FONT_URL + 'GeistMono.ttf) format("truetype");font-weight:100 900;font-display:swap}';
    (doc.head || doc.documentElement).appendChild(s);
  }

  function attach(v) {
    installFonts();
    if (!host) build();
    video = v;
    fit = 'contain';
    placeHost();
    setHide('on');
    ui.layer.classList.remove('site');
    applySubSize();
    setVisible(false);
  }

  function evaluate() {
    var v = pick();
    if (v === video) {
      if (v) { placeHost(); if (siteMode) markSubs(v); } // the hide scan (which marks subtitles) pauses in site mode
      return;
    }
    if (video) detach();
    if (v) { attach(v); startPoll(); }
  }

  function startPoll() { if (!pollTimer) pollTimer = setInterval(evaluate, 1000); }
  function stopPoll() { clearInterval(pollTimer); pollTimer = 0; }

  ['play', 'playing', 'loadedmetadata', 'durationchange', 'emptied'].forEach(function (t) { doc.addEventListener(t, evaluate, true); });
  ['pause', 'play', 'timeupdate', 'seeked', 'ratechange', 'volumechange'].forEach(function (t) {
    doc.addEventListener(t, function (e) {
      if (e.target !== video) return;
      if (t === 'play' || t === 'pause') setVisible(visible);
      kick();
    }, true);
  });
  doc.addEventListener('fullscreenchange', function () { placeHost(); evaluate(); }, false);
  doc.addEventListener('webkitfullscreenchange', function () { placeHost(); evaluate(); }, false);
  root.addEventListener('resize', evaluate);
  // videos are usually created after document start: look again while the page settles
  var warm = setInterval(function () { evaluate(); }, 1500);
  setTimeout(function () { clearInterval(warm); }, 30000);

  /** For MainActivity's BACK key: true when the key was consumed (unlock / leave site mode). */
  root.__movyHud = {
    back: function () {
      if (closeSheet()) { setVisible(true); return true; }
      if (locked) { setLocked(false); return true; }
      if (siteMode) { exitSite(); return true; }
      return false;
    }
  };
})(typeof window !== 'undefined' ? window : {});
