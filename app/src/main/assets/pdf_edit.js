// Позначки на PDF: ручка, маркер, текст, гумка. Координати зберігаються нормованими (0..1) відносно сторінки.
(function () {
  'use strict';
  var A = window.Android || { setDirty: function () {}, onSave: function () {}, toast: function () {} };
  var editing = false, tool = 'hand', color = '#d32f2f', thick = false;
  var items = {};       // page -> [item]
  var history = [];     // [{page, item}]
  var drawing = null;

  var css = document.createElement('style');
  css.textContent =
    '.pg{position:relative;width:calc(100% - 12px);margin:0 auto 8px;box-shadow:0 1px 4px rgba(0,0,0,.5);background:#fff}' +
    '.pg img{display:block;width:100%;height:auto;margin:0;box-shadow:none}' +
    '.pg canvas{position:absolute;left:0;top:0;width:100%;height:100%;pointer-events:none}' +
    '.draw .pg canvas{pointer-events:auto;touch-action:none}' +
    '#ptb{display:none;position:fixed;left:0;right:0;bottom:0;z-index:50;background:#f7f7f7;border-top:1px solid #bbb;' +
    'box-shadow:0 -2px 6px rgba(0,0,0,.2);font-family:Roboto,Arial,sans-serif}' +
    '.edit #ptb{display:block}.edit{padding-bottom:70px}' +
    '#ptb .row{display:flex;overflow-x:auto;gap:3px;padding:5px 4px;align-items:center;white-space:nowrap}' +
    '#ptb button{flex:none;min-width:44px;height:44px;border:0;border-radius:10px;background:none;font-size:20px}' +
    '#ptb button.on{background:#d3e3fd}' +
    '#ptb .c{flex:none;width:30px;height:30px;border-radius:50%;margin:0 3px;border:3px solid #fff;box-shadow:0 0 0 1px #888}' +
    '#ptb .c.on{box-shadow:0 0 0 3px #1e6fd9}' +
    '#ptb .sep{flex:none;width:1px;height:30px;background:#ccc;margin:0 4px}';
  document.head.appendChild(css);

  var tb = document.createElement('div');
  tb.id = 'ptb';
  var COLORS = ['#000000', '#d32f2f', '#1565c0', '#2e7d32', '#ff9800'];
  tb.innerHTML = '<div class="row">' +
    '<button data-t="hand" class="on" title="Прокрутка">✋</button>' +
    '<button data-t="pen" title="Ручка">✏️</button>' +
    '<button data-t="hl" title="Маркер">🖍️</button>' +
    '<button data-t="text" title="Текст"><b>T</b></button>' +
    '<button data-t="erase" title="Гумка">🧽</button>' +
    '<span class="sep"></span>' +
    COLORS.map(function (c, i) { return '<span class="c' + (i === 1 ? ' on' : '') + '" data-c="' + c + '" style="background:' + c + '"></span>'; }).join('') +
    '<span class="sep"></span><button data-a="thick" title="Товщина">━</button>' +
    '<button data-a="undo" title="Скасувати">↶</button></div>';
  document.body.appendChild(tb);

  function setTool(t) {
    tool = t;
    tb.querySelectorAll('[data-t]').forEach(function (b) { b.classList.toggle('on', b.dataset.t === t); });
    document.body.classList.toggle('draw', editing && t !== 'hand');
  }

  tb.addEventListener('click', function (e) {
    var b = e.target.closest('[data-t],[data-c],[data-a]');
    if (!b) return;
    if (b.dataset.t) setTool(b.dataset.t);
    else if (b.dataset.c) {
      color = b.dataset.c;
      tb.querySelectorAll('.c').forEach(function (x) { x.classList.toggle('on', x === b); });
      if (tool === 'hand' || tool === 'erase') setTool('pen');
    } else if (b.dataset.a === 'thick') {
      thick = !thick;
      b.textContent = thick ? '▬' : '━';
      b.classList.toggle('on', thick);
    } else if (b.dataset.a === 'undo') {
      var h = history.pop();
      if (!h) return;
      var arr = items[h.page], i = arr.indexOf(h.item);
      if (i >= 0) arr.splice(i, 1);
      else if (h.removed) arr.push(h.item);   // скасування гумки
      redraw(h.page);
      A.setDirty(history.length > 0 || anyItems());
    }
  });

  function anyItems() { return Object.keys(items).some(function (k) { return items[k].length; }); }

  function canvasOf(i) { return document.querySelector('.pg[data-i="' + i + '"] canvas'); }

  function fit(cv) {
    var dpr = window.devicePixelRatio || 1, w = Math.round(cv.clientWidth * dpr), h = Math.round(cv.clientHeight * dpr);
    if (cv.width !== w || cv.height !== h) { cv.width = w; cv.height = h; }
  }

  function drawItem(ctx, it, W, H) {
    if (it.type === 'ink') {
      ctx.save();
      ctx.globalAlpha = it.alpha;
      if (it.hl) ctx.globalCompositeOperation = 'multiply';
      ctx.strokeStyle = it.color;
      ctx.lineWidth = Math.max(1, it.width * W);
      ctx.lineCap = 'round';
      ctx.lineJoin = 'round';
      ctx.beginPath();
      it.pts.forEach(function (p, k) { if (k) ctx.lineTo(p[0] * W, p[1] * H); else ctx.moveTo(p[0] * W, p[1] * H); });
      if (it.pts.length === 1) ctx.lineTo(it.pts[0][0] * W + 0.5, it.pts[0][1] * H);
      ctx.stroke();
      ctx.restore();
    } else if (it.type === 'img') {
      if (!it._img) { it._img = new Image(); it._img.onload = function () { redrawAll(); }; it._img.src = it.png; return; }
      if (it._img.complete) ctx.drawImage(it._img, it.x * W, it.y * H, it.w * W, it.h * H);
    }
  }

  function redraw(i) {
    var cv = canvasOf(i);
    if (!cv) return;
    fit(cv);
    var ctx = cv.getContext('2d');
    ctx.clearRect(0, 0, cv.width, cv.height);
    (items[i] || []).forEach(function (it) { drawItem(ctx, it, cv.width, cv.height); });
  }
  function redrawAll() { Object.keys(items).forEach(redraw); }
  window.addEventListener('resize', redrawAll);

  function pos(e, cv) {
    var r = cv.getBoundingClientRect();
    return [Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)), Math.min(1, Math.max(0, (e.clientY - r.top) / r.height))];
  }

  function hitTest(page, p) {
    var arr = items[page] || [], cv = canvasOf(page), ar = cv.clientHeight / cv.clientWidth;
    for (var k = arr.length - 1; k >= 0; k--) {
      var it = arr[k];
      if (it.type === 'img') {
        if (p[0] >= it.x && p[0] <= it.x + it.w && p[1] >= it.y && p[1] <= it.y + it.h) return it;
      } else {
        var tol = Math.max(0.025, it.width);
        for (var j = 0; j < it.pts.length; j++) {
          var a = it.pts[j], b = it.pts[Math.min(j + 1, it.pts.length - 1)];
          // відстань від точки до відрізка (у пропорціях сторінки)
          var ax = a[0], ay = a[1] * ar, bx = b[0], by = b[1] * ar, px = p[0], py = p[1] * ar;
          var vx = bx - ax, vy = by - ay, L = vx * vx + vy * vy;
          var t = L ? Math.max(0, Math.min(1, ((px - ax) * vx + (py - ay) * vy) / L)) : 0;
          var dx = ax + t * vx - px, dy = ay + t * vy - py;
          if (dx * dx + dy * dy < tol * tol) return it;
        }
      }
    }
    return null;
  }

  function addItem(page, it) {
    (items[page] = items[page] || []).push(it);
    history.push({ page: page, item: it });
    A.setDirty(true);
  }

  function makeText(page, p) {
    var t = window.prompt('Текст позначки:', '');
    if (!t) return;
    var cv = canvasOf(page);
    var px = (thick ? 0.045 : 0.03) * cv.clientWidth;       // розмір шрифту відносно ширини сторінки
    var scale = 4, lines = t.split('\n');
    var c = document.createElement('canvas'), ctx = c.getContext('2d');
    var font = 'bold ' + (px * scale) + 'px Roboto, Arial, sans-serif';
    ctx.font = font;
    var w = 0;
    lines.forEach(function (l) { w = Math.max(w, ctx.measureText(l).width); });
    var lh = px * scale * 1.25;
    c.width = Math.ceil(w + 8);
    c.height = Math.ceil(lh * lines.length + 8);
    ctx = c.getContext('2d');
    ctx.font = font;
    ctx.fillStyle = color;
    ctx.textBaseline = 'top';
    lines.forEach(function (l, k) { ctx.fillText(l, 4, 4 + k * lh); });
    var W = cv.clientWidth, H = cv.clientHeight;
    var it = { type: 'img', x: p[0], y: p[1], w: c.width / scale / W, h: c.height / scale / H, png: c.toDataURL('image/png'), text: t };
    if (it.x + it.w > 1) it.x = Math.max(0, 1 - it.w);
    if (it.y + it.h > 1) it.y = Math.max(0, 1 - it.h);
    addItem(page, it);
    redraw(page);
  }

  document.addEventListener('pointerdown', function (e) {
    if (!editing || tool === 'hand') return;
    var cv = e.target.closest && e.target.closest('.pg canvas');
    if (!cv) return;
    e.preventDefault();
    var page = +cv.parentNode.dataset.i, p = pos(e, cv);
    if (tool === 'text') { makeText(page, p); return; }
    if (tool === 'erase') {
      var hit = hitTest(page, p);
      if (hit) {
        items[page].splice(items[page].indexOf(hit), 1);
        history.push({ page: page, item: hit, removed: true });
        redraw(page);
        A.setDirty(true);
      }
      return;
    }
    var hl = tool === 'hl';
    drawing = {
      page: page, cv: cv,
      item: {
        type: 'ink', color: hl ? (color === '#000000' ? '#ffeb3b' : color === '#d32f2f' ? '#ffeb3b' : color) : color,
        alpha: hl ? 0.35 : 1, hl: hl, width: hl ? (thick ? 0.04 : 0.025) : (thick ? 0.007 : 0.003), pts: [p]
      }
    };
    (items[page] = items[page] || []).push(drawing.item);
    try { cv.setPointerCapture(e.pointerId); } catch (x) {}
    redraw(page);
  }, { passive: false });

  document.addEventListener('pointermove', function (e) {
    if (!drawing) return;
    e.preventDefault();
    var pts = drawing.item.pts, p = pos(e, drawing.cv), l = pts[pts.length - 1];
    if (Math.abs(p[0] - l[0]) + Math.abs(p[1] - l[1]) < 0.0015) return;
    pts.push(p);
    redraw(drawing.page);
  }, { passive: false });

  function endDraw() {
    if (!drawing) return;
    history.push({ page: drawing.page, item: drawing.item });
    A.setDirty(true);
    drawing = null;
  }
  document.addEventListener('pointerup', endDraw);
  document.addEventListener('pointercancel', endDraw);

  window.setEdit = function (on) {
    editing = on;
    document.body.classList.toggle('edit', on);
    document.body.classList.toggle('draw', on && tool !== 'hand');
    if (on && tool === 'hand') setTool('pen');
    redrawAll();
  };

  window.doSave = function () {
    var pages = {};
    Object.keys(items).forEach(function (k) {
      if (!items[k].length) return;
      pages[k] = items[k].map(function (it) {
        if (it.type === 'img') return { type: 'img', x: it.x, y: it.y, w: it.w, h: it.h, png: it.png, text: it.text };
        return {
          type: 'ink', color: it.color, alpha: it.alpha, hl: it.hl, width: it.width,
          pts: it.pts.map(function (p) { return [+p[0].toFixed(5), +p[1].toFixed(5)]; })
        };
      });
    });
    if (!Object.keys(pages).length) { A.toast('Немає нових позначок'); return; }
    A.onSave(JSON.stringify({ pages: pages }));
  };
})();
