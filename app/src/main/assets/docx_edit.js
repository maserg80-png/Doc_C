// Редактор .docx: панель форматування + збирання змін для збереження у файл.
(function () {
  'use strict';
  var doc = document.getElementById('doc');
  var editing = false, orig = {}, snapDone = false;
  var A = window.Android || { setDirty: function () {}, onSave: function () {}, toast: function () {} };

  var css = document.createElement('style');
  css.textContent =
    '.edit .doc{outline:none;padding-bottom:40vh}' +
    '.edit td{outline:1px dashed rgba(30,111,217,.25)}' +
    '#tb{display:none;position:fixed;left:0;right:0;bottom:0;z-index:50;background:#f7f7f7;border-top:1px solid #bbb;' +
    'box-shadow:0 -2px 6px rgba(0,0,0,.15);font-family:Roboto,Arial,sans-serif}' +
    '.edit #tb{display:block}' +
    '#tb .row{display:flex;overflow-x:auto;padding:4px 2px;gap:2px;white-space:nowrap}' +
    '#tb button,#tb select{flex:none;min-width:40px;height:40px;border:0;border-radius:8px;background:none;font-size:18px;color:#222}' +
    '#tb button:active{background:#dde7f7}#tb button.on{background:#d3e3fd}' +
    '#tb select{font-size:14px;min-width:120px;background:#fff;border:1px solid #ccc}' +
    '#tb .sep{flex:none;width:1px;background:#ccc;margin:6px 3px}' +
    '#pal{display:none;flex-wrap:wrap;gap:6px;padding:6px 8px;border-bottom:1px solid #ddd}' +
    '#pal span{width:32px;height:32px;border-radius:50%;border:2px solid #fff;box-shadow:0 0 0 1px #999}';
  document.head.appendChild(css);

  var tb = document.createElement('div');
  tb.id = 'tb';
  tb.innerHTML =
    '<div id="pal"></div><div class="row">' +
    '<button data-c="undo">↶</button><button data-c="redo">↷</button><span class="sep"></span>' +
    '<select id="st"><option value="0">Звичайний</option><option value="1">Заголовок 1</option>' +
    '<option value="2">Заголовок 2</option><option value="3">Заголовок 3</option></select>' +
    '<button data-c="bold"><b>Ж</b></button><button data-c="italic"><i>К</i></button>' +
    '<button data-c="underline"><u>П</u></button><button data-c="strikeThrough"><s>S</s></button>' +
    '<span class="sep"></span>' +
    '<button data-c="bigger">A+</button><button data-c="smaller">A−</button>' +
    '<button data-c="color" style="color:#c00000;font-weight:bold">A</button>' +
    '<button data-c="mark" style="background:#ffff00">✎</button>' +
    '<span class="sep"></span>' +
    '<button data-c="left">⯇≡</button><button data-c="center">≡</button><button data-c="right">≡⯈</button>' +
    '<button data-c="both">☰</button><span class="sep"></span>' +
    '<button data-c="sup">x²</button><button data-c="sub">x₂</button><button data-c="clear">⌫A</button>' +
    '</div>';
  document.body.appendChild(tb);

  var pal = tb.querySelector('#pal'), palMode = null;
  var COLORS = ['#000000', '#c00000', '#ff0000', '#ffc000', '#00b050', '#0070c0', '#002060', '#7030a0', '#7f7f7f'];
  var MARKS = ['#ffff00', '#00ff00', '#00ffff', '#ff00ff', '#c0c0c0', 'transparent'];

  // Не втрачати виділення при натисканні кнопок
  tb.addEventListener('mousedown', function (e) { if (e.target.tagName !== 'SELECT') e.preventDefault(); });
  tb.addEventListener('touchstart', function (e) {
    if (e.target.tagName !== 'SELECT' && e.target.closest('button,#pal span')) e.preventDefault();
    var b = e.target.closest('button,#pal span');
    if (b) b.click();
  }, { passive: false });

  var savedRange = null;
  document.addEventListener('selectionchange', function () {
    var s = window.getSelection();
    if (s.rangeCount && doc.contains(s.anchorNode)) savedRange = s.getRangeAt(0).cloneRange();
    updateStyleSelect();
  });
  function restoreSel() {
    if (!savedRange) return;
    var s = window.getSelection();
    s.removeAllRanges();
    s.addRange(savedRange);
  }

  function rememberSel() {
    var s = window.getSelection();
    if (s.rangeCount && doc.contains(s.anchorNode)) savedRange = s.getRangeAt(0).cloneRange();
  }

  function exec(c, v) {
    restoreSel();
    document.execCommand('styleWithCSS', false, true);
    document.execCommand(c, false, v);
    rememberSel();
    dirty();
  }

  function showPalette(mode) {
    if (palMode === mode) { pal.style.display = 'none'; palMode = null; return; }
    palMode = mode;
    var list = mode === 'color' ? COLORS : MARKS;
    pal.innerHTML = list.map(function (c) {
      return '<span data-v="' + c + '" style="background:' + (c === 'transparent' ? '#fff;position:relative' : c) + '">' +
        (c === 'transparent' ? '<b style="position:absolute;left:8px;top:2px;color:#c00">✕</b>' : '') + '</span>';
    }).join('');
    pal.style.display = 'flex';
  }
  pal.addEventListener('click', function (e) {
    var sp = e.target.closest('span[data-v]');
    if (!sp) return;
    if (palMode === 'color') exec('foreColor', sp.dataset.v);
    else exec('hiliteColor', sp.dataset.v);
    pal.style.display = 'none';
    palMode = null;
  });

  function parasInSelection() {
    restoreSel();
    var s = window.getSelection(), res = [];
    if (!s.rangeCount) return res;
    var r = s.getRangeAt(0);
    doc.querySelectorAll('div.p').forEach(function (p) {
      if (p.closest('[contenteditable="false"]')) return;
      if (r.intersectsNode(p)) res.push(p);
    });
    if (!res.length) {
      var n = r.startContainer;
      var p = (n.nodeType === 1 ? n : n.parentNode).closest('div.p');
      if (p) res.push(p);
    }
    return res;
  }

  function changeSize(delta) {
    restoreSel();
    var s = window.getSelection();
    if (!s.rangeCount || s.isCollapsed) { A.toast('Виділіть текст'); return; }
    var rg = s.getRangeAt(0), n = rg.startContainer;
    if (n.nodeType === 1 && n.childNodes[rg.startOffset]) n = n.childNodes[rg.startOffset];
    if (n.nodeType !== 1) n = n.parentNode;
    var pt = parseFloat(getComputedStyle(n).fontSize) * 0.75;
    var steps = [8, 9, 10, 11, 12, 14, 16, 18, 20, 24, 28, 32, 36, 48, 72], next = pt;
    if (delta > 0) { for (var i = 0; i < steps.length; i++) if (steps[i] > pt + 0.1) { next = steps[i]; break; } }
    else { for (var j = steps.length - 1; j >= 0; j--) if (steps[j] < pt - 0.1) { next = steps[j]; break; } }
    document.execCommand('styleWithCSS', false, false);
    document.execCommand('fontSize', false, '7');
    var made = [];
    doc.querySelectorAll('font[size="7"]').forEach(function (f) {
      var sp = document.createElement('span');
      made.push(sp);
      sp.style.fontSize = next + 'pt';
      while (f.firstChild) sp.appendChild(f.firstChild);
      f.parentNode.replaceChild(sp, f);
      // вкладені явні розміри всередині теж замінюємо
      sp.querySelectorAll('[style*="font-size"]').forEach(function (x) { x.style.fontSize = ''; });
    });
    if (made.length) { // виділяємо змінений текст знову — щоб можна було натиснути ще раз
      var r = document.createRange();
      r.setStartBefore(made[0]);
      r.setEndAfter(made[made.length - 1]);
      s.removeAllRanges();
      s.addRange(r);
      rememberSel();
    }
    dirty();
  }

  tb.addEventListener('click', function (e) {
    var b = e.target.closest('button');
    if (!b) return;
    var c = b.dataset.c;
    switch (c) {
      case 'undo': case 'redo': exec(c); break;
      case 'bold': case 'italic': case 'underline': case 'strikeThrough': exec(c); break;
      case 'sup': exec('superscript'); break;
      case 'sub': exec('subscript'); break;
      case 'clear': exec('removeFormat'); break;
      case 'bigger': changeSize(1); break;
      case 'smaller': changeSize(-1); break;
      case 'color': case 'mark': showPalette(c); break;
      case 'left': case 'center': case 'right': case 'both':
        parasInSelection().forEach(function (p) {
          p.style.textAlign = c === 'both' ? 'justify' : c;
          p.dataset.align = c;
        });
        dirty();
        break;
    }
  });

  var stSel = tb.querySelector('#st');
  stSel.addEventListener('change', function () {
    var h = stSel.value;
    parasInSelection().forEach(function (p) {
      p.className = h === '0' ? 'p' : 'p h' + h;
      p.dataset.h = h;
    });
    dirty();
  });
  function updateStyleSelect() {
    if (!editing || !savedRange) return;
    var n = savedRange.startContainer;
    var p = (n.nodeType === 1 ? n : n.parentNode).closest && (n.nodeType === 1 ? n : n.parentNode).closest('div.p');
    if (!p) return;
    var m = /\bh(\d)\b/.exec(p.className);
    var v = m ? m[1] : '0';
    if (stSel.querySelector('option[value="' + v + '"]')) stSel.value = v;
  }

  function dirty() { A.setDirty(true); }
  doc.addEventListener('input', dirty);

  // Вставка — лише як простий текст (щоб не тягнути чужу розмітку)
  doc.addEventListener('paste', function (e) {
    if (!editing) return;
    e.preventDefault();
    var t = (e.clipboardData || window.clipboardData).getData('text/plain');
    document.execCommand('insertText', false, t);
  });

  window.setEdit = function (on) {
    editing = on;
    document.body.classList.toggle('edit', on);
    doc.contentEditable = on ? 'true' : 'false';
    doc.querySelectorAll('.tw').forEach(function (t) { if (on) t.contentEditable = 'false'; else t.removeAttribute('contenteditable'); });
    doc.querySelectorAll('td[data-tci]').forEach(function (t) {
      if (t.closest('[data-keep]')) return;
      if (on) t.contentEditable = 'true'; else t.removeAttribute('contenteditable');
    });
    if (on && !snapDone) {
      snapDone = true;
      doc.querySelectorAll('div.p[data-pi]').forEach(function (p) { orig[p.dataset.pi] = p.innerHTML; });
    }
    if (!on) pal.style.display = 'none';
  };

  // ---------- збирання змін ----------
  function hex(c) {
    var m = /rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?/.exec(c);
    if (!m) return null;
    if (m[4] !== undefined && parseFloat(m[4]) === 0) return null;
    return [m[1], m[2], m[3]].map(function (x) { return ('0' + (+x).toString(16)).slice(-2); }).join('').toUpperCase();
  }

  function fmt(el, div, bcs) {
    var cs = getComputedStyle(el), r = {};
    var bw = parseInt(cs.fontWeight, 10) >= 600, bbw = parseInt(bcs.fontWeight, 10) >= 600;
    if (bw !== bbw) r.b = bw ? 1 : 0;
    var it = cs.fontStyle === 'italic', bit = bcs.fontStyle === 'italic';
    if (it !== bit) r.i = it ? 1 : 0;
    var u = false, s = false, va = null, bg = null;
    for (var e = el; e && e !== div; e = e.parentNode) {
      var c = getComputedStyle(e);
      var d = (c.textDecorationLine || c.textDecoration || '');
      if (d.indexOf('underline') >= 0 || e.tagName === 'U') u = true;
      if (d.indexOf('line-through') >= 0 || e.tagName === 'S' || e.tagName === 'STRIKE') s = true;
      if (!bg) bg = hex(c.backgroundColor);
      if (!va && (e.tagName === 'SUP' || c.verticalAlign === 'super')) va = 'sup';
      if (!va && (e.tagName === 'SUB' || c.verticalAlign === 'sub')) va = 'sub';
    }
    if (u) r.u = 1;
    if (s) r.s = 1;
    if (va) r.va = va;
    if (bg) r.bg = bg;
    if (cs.color !== bcs.color) r.col = hex(cs.color);
    if (!va && cs.fontSize !== bcs.fontSize) r.sz = Math.round(parseFloat(cs.fontSize) * 0.75 * 2);
    return r;
  }

  function sameFmt(a, b) {
    var k = ['b', 'i', 'u', 's', 'va', 'bg', 'col', 'sz'];
    for (var i = 0; i < k.length; i++) if (a[k[i]] !== b[k[i]]) return false;
    return true;
  }

  function runsOf(div) {
    var out = [], bcs = getComputedStyle(div);
    function addText(t, el) {
      if (!t) return;
      t = t.replace(/ /g, ' ');
      var f = fmt(el, div, bcs), last = out[out.length - 1];
      if (last && last.t !== undefined && sameFmt(last, f)) { last.t += t; return; }
      f.t = t;
      out.push(f);
    }
    function walk(n) {
      for (var c = n.firstChild; c; c = c.nextSibling) {
        if (c.nodeType === 3) { addText(c.data, c.parentNode); continue; }
        if (c.nodeType !== 1) continue;
        if (c.classList.contains('n')) continue;               // номер списку
        if (c.hasAttribute('data-keep')) { out.push({ keep: +c.dataset.keep }); continue; }
        if (c.tagName === 'BR') {
          if (!c.nextSibling && c.parentNode === div) continue;   // службовий <br> в кінці абзацу
          out.push({ br: 1 });
          continue;
        }
        if (c.tagName === 'IMG') continue;
        if (c.tagName === 'A' && c.dataset.rid) { out.push({ ls: c.dataset.rid }); walk(c); out.push({ le: 1 }); continue; }
        if ((c.tagName === 'DIV' || c.tagName === 'P') && out.length) out.push({ br: 1 });
        walk(c);
      }
    }
    walk(div);
    return out;
  }

  function paraInfo(p) {
    var o = {};
    if (p.dataset.align) o.align = p.dataset.align;
    if (p.dataset.h !== undefined) o.h = +p.dataset.h;
    return o;
  }

  // Обгортаємо «вільний» текст (поза абзацами) у нові абзаци
  function normalize(container) {
    var kids = Array.prototype.slice.call(container.childNodes), group = null;
    kids.forEach(function (k) {
      var isBlock = k.nodeType === 1 && (k.classList.contains('p') || k.classList.contains('tw'));
      if (isBlock) { group = null; return; }
      if (k.nodeType === 1 && (k.tagName === 'DIV' || k.tagName === 'P')) {
        k.classList.add('p');
        group = null;
        return;
      }
      if (k.nodeType === 3 && !k.data.trim() && !group) return;
      if (!group) {
        group = document.createElement('div');
        group.className = 'p';
        container.insertBefore(group, k);
      }
      group.appendChild(k);
    });
  }

  window.doSave = function () {
    try {
      normalize(doc);
      doc.querySelectorAll('td[data-tci]').forEach(normalize);
      var paras = [], seen = {}, tables = [];
      doc.querySelectorAll('.tw[data-ti]').forEach(function (t) { tables.push(+t.dataset.ti); });
      function walkC(el, cid) {
        var lastPi = -1;
        for (var k = el.firstElementChild; k; k = k.nextElementSibling) {
          if (!k.classList.contains('p')) continue;
          var pi = k.dataset.pi;
          var item;
          if (pi === undefined || seen[pi]) {
            item = paraInfo(k);
            item.pi = -1;
            item.ref = pi !== undefined ? +pi : lastPi;
            item.runs = runsOf(k);
          } else {
            seen[pi] = 1;
            item = paraInfo(k);
            item.pi = +pi;
            if (k.innerHTML !== orig[pi]) item.runs = runsOf(k);
            lastPi = +pi;
          }
          item.c = cid;
          paras.push(item);
        }
      }
      walkC(doc, -1);
      doc.querySelectorAll('td[data-tci]').forEach(function (td) {
        if (!td.closest('[data-keep]')) walkC(td, +td.dataset.tci);
      });
      A.onSave(JSON.stringify({ paras: paras, tables: tables }));
    } catch (e) {
      A.toast('Помилка: ' + e.message);
    }
  };
})();
