// Редактор .xlsx: рядок формул, введення значень, перерахунок простих формул.
(function () {
  'use strict';
  var A = window.Android || { setDirty: function () {}, onSave: function () {}, toast: function () {} };
  var XL = window.XL || [];
  var editing = false, sel = null, selSheet = 0;
  var edits = {}; // path -> ref -> {k, v, f}

  // модель: sheet.cells[ref] = {text, raw, f, sd, num}
  XL.forEach(function (sh) {
    var m = {};
    Object.keys(sh.cells).forEach(function (r) {
      var c = sh.cells[r];
      m[r] = { text: c[0], raw: c[1], f: c[2], sd: !!c[3], num: !!c[4] };
    });
    sh.m = m;
  });

  var css = document.createElement('style');
  css.textContent =
    '#fb{display:none;position:sticky;top:0;z-index:20;background:#fff;border-bottom:1px solid #bbb;padding:4px;gap:4px;align-items:center}' +
    '.edit #fb{display:flex}.edit .tabs{top:49px}' +
    '#fb .ref{min-width:52px;text-align:center;font:bold 14px Roboto,Arial;color:#107c41}' +
    '#fb input{flex:1;min-width:0;height:38px;font-size:16px;border:1px solid #aaa;border-radius:6px;padding:0 8px}' +
    '#fb button{height:40px;min-width:42px;border:0;border-radius:8px;font-size:18px;background:#e8f0e9}' +
    '#fb button.ok{background:#107c41;color:#fff}' +
    '.edit td{cursor:cell}td.sel{outline:2px solid #107c41;outline-offset:-2px;background:#e8f4ec}' +
    'td.chg{background:#fffbe0}';
  document.head.appendChild(css);

  var fb = document.createElement('div');
  fb.id = 'fb';
  fb.innerHTML = '<span class="ref">—</span><input id="fx" autocomplete="off" autocapitalize="off" ' +
    'placeholder="Значення або =формула"><button class="ok" id="ok">✓</button><button id="fx-sum">Σ</button>' +
    '<button id="clr">⌫</button>';
  document.body.insertBefore(fb, document.body.firstChild);
  var fx = fb.querySelector('#fx'), refLbl = fb.querySelector('.ref'), initial = '';

  function curSheet() {
    var v = document.querySelectorAll('.sheet');
    for (var i = 0; i < v.length; i++) if (v[i].style.display !== 'none') return +v[i].dataset.s;
    return 0;
  }

  function fmtNum(n) {
    if (!isFinite(n)) return '#ЧИСЛО!';
    var s = String(+n.toPrecision(15));
    if (/e/i.test(s)) return s.replace('.', ',');
    return s.replace('.', ',');
  }

  function editText(c) {
    if (!c) return '';
    if (c.f) return '=' + c.f;
    if (c.num && /^-?[\d.]+(e-?\d+)?$/i.test(c.raw) && !/\d\d\.\d\d\.\d{4}/.test(c.text) && !/%$/.test(c.text))
      return fmtNum(+c.raw);
    return c.text;
  }

  function select(td) {
    if (sel) sel.classList.remove('sel');
    sel = td;
    selSheet = curSheet();
    td.classList.add('sel');
    var ref = td.dataset.r;
    refLbl.textContent = ref;
    initial = editText(XL[selSheet] && XL[selSheet].m[ref]);
    fx.value = initial;
  }

  document.addEventListener('click', function (e) {
    if (!editing) return;
    var td = e.target.closest('td[data-r]');
    if (td) { select(td); fx.focus(); }
  });

  fx.addEventListener('keydown', function (e) {
    if (e.key === 'Enter') { e.preventDefault(); commit(true); }
  });
  fb.querySelector('#ok').addEventListener('click', function () { commit(true); });
  fb.querySelector('#clr').addEventListener('click', function () { fx.value = ''; commit(false); });
  fb.querySelector('#fx-sum').addEventListener('click', function () {
    if (!sel) return;
    // =SUM(...) над поточною клітинкою: до першої порожньої
    var m = /^([A-Z]+)(\d+)$/.exec(sel.dataset.r), sh = XL[curSheet()], r = +m[2] - 1, top = r;
    while (top >= 1 && sh.m[m[1] + top] && sh.m[m[1] + top].num) top--;
    fx.value = top < r ? '=SUM(' + m[1] + (top + 1) + ':' + m[1] + r + ')' : '=SUM()';
    fx.focus();
  });

  function moveDown() {
    if (!sel) return;
    var m = /^([A-Z]+)(\d+)$/.exec(sel.dataset.r);
    var next = document.querySelector('#s' + selSheet + ' td[data-r="' + m[1] + (+m[2] + 1) + '"]');
    if (next) { select(next); next.scrollIntoView({ block: 'nearest' }); }
  }

  function setCell(si, ref, cell, edit) {
    var sh = XL[si];
    sh.m[ref] = cell;
    (edits[sh.path] = edits[sh.path] || {})[ref] = edit;
    var td = document.querySelector('#s' + si + ' td[data-r="' + ref + '"]');
    if (td) {
      td.textContent = cell.text;
      td.className = (cell.num ? 'n ' : '') + 'chg' + (td === sel ? ' sel' : '');
    }
  }

  function commit(move) {
    if (!sel) return;
    var val = fx.value;
    if (val === initial) { if (move) moveDown(); return; }
    var ref = sel.dataset.r, si = selSheet, cell;
    var t = val.trim();
    if (t === '') {
      setCell(si, ref, { text: '', raw: '', f: null, num: false }, { k: 'e' });
    } else if (t[0] === '=' && t.length > 1) {
      var f = normFormula(t.slice(1));
      setCell(si, ref, { text: '', raw: '', f: f, num: false }, { k: 'f', f: f });
    } else if (/^[-+]?\d[\d\s ]*([.,]\d+)?%?$/.test(t)) {
      var pct = /%$/.test(t);
      var n = parseFloat(t.replace(/[\s %]/g, '').replace(',', '.'));
      if (pct) n = n / 100;
      setCell(si, ref, { text: pct ? fmtNum(n * 100) + '%' : fmtNum(n), raw: String(n), f: null, num: true },
        { k: 'n', v: String(n) });
    } else {
      setCell(si, ref, { text: val, raw: val, f: null, num: false }, { k: 's', v: val });
    }
    recalc(si);
    initial = editText(XL[si].m[ref]);
    A.setDirty(true);
    if (move) moveDown();
  }

  // ; як роздільник аргументів (укр. Excel) і кома як десятковий знак -> формат файлу
  // локалізовані назви функцій (укр./рос. Excel) -> англійські, як вони зберігаються у файлі
  var FN = {
    'СУМ': 'SUM', 'СУММ': 'SUM', 'СЕРЕДНЄ': 'AVERAGE', 'СРЗНАЧ': 'AVERAGE', 'МАКС': 'MAX', 'МІН': 'MIN', 'МИН': 'MIN',
    'ОКРУГЛ': 'ROUND', 'ЯКЩО': 'IF', 'ЕСЛИ': 'IF', 'РАХУВАТИ': 'COUNT', 'СЧЁТ': 'COUNT', 'СЧЕТ': 'COUNT',
    'РАХУВАТИЗНАЧ': 'COUNTA', 'СЧЁТЗ': 'COUNTA', 'ДОБУТОК': 'PRODUCT', 'ПРОИЗВЕД': 'PRODUCT',
    'КОРІНЬ': 'SQRT', 'КОРЕНЬ': 'SQRT', 'ЦІЛЕ': 'INT', 'ЦЕЛОЕ': 'INT'
  };
  function normFormula(f) {
    f = f.replace(/([А-ЯІЇЄҐЁа-яіїєґё]+)\s*\(/g, function (m, name) {
      var en = FN[name.toUpperCase()];
      return en ? en + '(' : m;
    });
    if (f.indexOf(';') >= 0) {
      f = f.replace(/(\d),(\d)/g, '$1.$2').replace(/;/g, ',');
    }
    return f.replace(/\s+$/, '');
  }

  // ---------- обчислення формул ----------
  function colNum(c) { var n = 0; for (var i = 0; i < c.length; i++) n = n * 26 + c.charCodeAt(i) - 64; return n; }
  function colName(n) { var s = ''; while (n > 0) { var m = (n - 1) % 26; s = String.fromCharCode(65 + m) + s; n = (n - 1 - m) / 26; } return s; }

  function tokenize(s) {
    var t = [], i = 0, m;
    var re = /^(\s+)|^(\d+(?:\.\d+)?(?:[eE][-+]?\d+)?)|^("(?:[^"]|"")*")|^(\$?[A-Za-z]{1,3}\$?\d+(?::\$?[A-Za-z]{1,3}\$?\d+)?)(?![\w(!])|^([A-Za-z][A-Za-z0-9.]*)\s*\(|^(<>|<=|>=|[-+*\/^&=<>(),:%])|^(TRUE|FALSE)\b/i;
    while (i < s.length) {
      m = re.exec(s.slice(i));
      if (!m) throw new Error('syntax');
      if (m[2]) t.push({ k: 'n', v: parseFloat(m[2]) });
      else if (m[3]) t.push({ k: 's', v: m[3].slice(1, -1).replace(/""/g, '"') });
      else if (m[4]) t.push({ k: 'r', v: m[4].replace(/\$/g, '').toUpperCase() });
      else if (m[5]) { t.push({ k: 'fn', v: m[5].toUpperCase() }); i += m[0].length; continue; }
      else if (m[6]) t.push({ k: 'o', v: m[6] });
      else if (m[7]) t.push({ k: 'n', v: m[7].toUpperCase() === 'TRUE' ? 1 : 0 });
      i += m[0].length;
    }
    return t;
  }

  function evaluate(f, sh) {
    var t = tokenize(f), p = 0;
    function peek() { return t[p]; }
    function op(v) { return t[p] && t[p].k === 'o' && t[p].v === v; }
    function cellVal(ref) {
      var c = sh.m[ref];
      if (!c || c.raw === '' && !c.f) return null;
      if (c.f && c.pending) throw new Error('dep');
      if (c.num) return +c.raw;
      if (c.raw === 'TRUE') return 1;
      if (c.raw === 'FALSE') return 0;
      return c.text;
    }
    function range(ref) {
      var a = ref.split(':');
      if (a.length === 1) return [cellVal(a[0])];
      var m1 = /^([A-Z]+)(\d+)$/.exec(a[0]), m2 = /^([A-Z]+)(\d+)$/.exec(a[1]);
      var c1 = colNum(m1[1]), c2 = colNum(m2[1]), r1 = +m1[2], r2 = +m2[2], out = [];
      if (c1 > c2) { var x = c1; c1 = c2; c2 = x; }
      if (r1 > r2) { var y = r1; r1 = r2; r2 = y; }
      if ((c2 - c1 + 1) * (r2 - r1 + 1) > 200000) throw new Error('big');
      for (var r = r1; r <= r2; r++) for (var c = c1; c <= c2; c++) out.push(cellVal(colName(c) + r));
      return out;
    }
    function num(v) {
      if (v === null || v === '') return 0;
      if (typeof v === 'number') return v;
      var n = parseFloat(String(v).replace(',', '.'));
      if (isNaN(n)) throw new Error('value');
      return n;
    }
    function args() {
      var list = [];
      p++; // (
      if (op(')')) { p++; return list; }
      while (true) {
        var tk = peek();
        if (tk && tk.k === 'r' && tk.v.indexOf(':') > 0 && t[p + 1] && t[p + 1].k === 'o' && (t[p + 1].v === ',' || t[p + 1].v === ')')) {
          p++; list.push({ range: range(tk.v) });
        } else list.push({ v: cmp() });
        if (op(',')) { p++; continue; }
        if (op(')')) { p++; return list; }
        throw new Error('args');
      }
    }
    function nums(list) {
      var out = [];
      list.forEach(function (a) {
        if (a.range) a.range.forEach(function (v) { if (typeof v === 'number') out.push(v); });
        else out.push(num(a.v));
      });
      return out;
    }
    function call(name, list) {
      var n;
      switch (name) {
        case 'SUM': return nums(list).reduce(function (s, x) { return s + x; }, 0);
        case 'PRODUCT': return nums(list).reduce(function (s, x) { return s * x; }, 1);
        case 'AVERAGE': n = nums(list); if (!n.length) throw new Error('div0'); return n.reduce(function (s, x) { return s + x; }, 0) / n.length;
        case 'MIN': n = nums(list); return n.length ? Math.min.apply(null, n) : 0;
        case 'MAX': n = nums(list); return n.length ? Math.max.apply(null, n) : 0;
        case 'COUNT': return list.reduce(function (s, a) {
          return s + (a.range ? a.range.filter(function (v) { return typeof v === 'number'; }).length : (typeof a.v === 'number' ? 1 : 0));
        }, 0);
        case 'COUNTA': return list.reduce(function (s, a) { return s + (a.range ? a.range.filter(function (v) { return v !== null && v !== ''; }).length : 1); }, 0);
        case 'ABS': return Math.abs(num(list[0].v));
        case 'SQRT': return Math.sqrt(num(list[0].v));
        case 'INT': return Math.floor(num(list[0].v));
        case 'ROUND': { var d = list[1] ? num(list[1].v) : 0, k = Math.pow(10, d), v = num(list[0].v); return Math.sign(v) * Math.round(Math.abs(v) * k + 1e-9) / k; }
        case 'IF': return num(list[0].v) ? (list[1] ? list[1].v : 1) : (list[2] ? list[2].v : 0);
        default: throw new Error('fn');
      }
    }
    function prim() {
      var tk = t[p++];
      if (!tk) throw new Error('eof');
      if (tk.k === 'n' || tk.k === 's') return tk.v;
      if (tk.k === 'r') { if (tk.v.indexOf(':') > 0) throw new Error('range'); return cellVal(tk.v); }
      if (tk.k === 'fn') return call(tk.v, args());
      if (tk.k === 'o' && tk.v === '(') { var v = cmp(); if (!op(')')) throw new Error(')'); p++; return v; }
      throw new Error('tok');
    }
    function unary() {
      if (op('-')) { p++; return -num(unary()); }
      if (op('+')) { p++; return num(unary()); }
      var v = prim();
      if (op('%')) { p++; return num(v) / 100; }
      return v;
    }
    function pow() { var v = unary(); while (op('^')) { p++; v = Math.pow(num(v), num(unary())); } return v; }
    function mul() {
      var v = pow();
      while (op('*') || op('/')) {
        var o = t[p++].v, r = num(pow());
        if (o === '/' && r === 0) throw new Error('div0');
        v = o === '*' ? num(v) * r : num(v) / r;
      }
      return v;
    }
    function add() {
      var v = mul();
      while (op('+') || op('-') || op('&')) {
        var o = t[p++].v, r = mul();
        if (o === '&') v = (v === null ? '' : typeof v === 'number' ? fmtNum(v) : v) + (r === null ? '' : typeof r === 'number' ? fmtNum(r) : r);
        else v = o === '+' ? num(v) + num(r) : num(v) - num(r);
      }
      return v;
    }
    function cmp() {
      var v = add();
      var ops = ['=', '<>', '<', '>', '<=', '>='];
      for (var i = 0; i < ops.length; i++) if (op(ops[i])) {
        p++;
        var r = add(), a = typeof v === 'number' ? v : v, b = r;
        switch (ops[i]) {
          case '=': return a == b ? 1 : 0;
          case '<>': return a != b ? 1 : 0;
          case '<': return a < b ? 1 : 0;
          case '>': return a > b ? 1 : 0;
          case '<=': return a <= b ? 1 : 0;
          case '>=': return a >= b ? 1 : 0;
        }
      }
      return v;
    }
    // токенайзер «з'їдає» дужку після імені функції — повертаємо її окремим токеном
    var fixed = [];
    t.forEach(function (x) { fixed.push(x); if (x.k === 'fn') fixed.push({ k: 'o', v: '(' }); });
    t = fixed;
    var res = cmp();
    if (p !== t.length) throw new Error('trailing');
    return res === null ? 0 : res;
  }

  function recalc(si) {
    var sh = XL[si], refs = Object.keys(sh.m).filter(function (r) { return sh.m[r].f; });
    refs.forEach(function (r) { sh.m[r].pending = true; });
    for (var pass = 0; pass < 20; pass++) {
      var progress = false;
      refs.forEach(function (r) {
        var c = sh.m[r];
        if (!c.pending) return;
        var v;
        try { v = evaluate(c.f, sh); }
        catch (e) {
          if (e.message === 'dep') return;           // спершу обчислимо залежні
          c.pending = false; progress = true;          // невідома функція: лишаємо як є
          if (c.unknownMark === undefined) c.unknownMark = true;
          return;
        }
        c.pending = false; progress = true;
        var isNum = typeof v === 'number', raw = isNum ? String(v) : String(v);
        if (raw === c.raw && c.num === isNum && !c.fresh) return;
        var text = isNum ? fmtNum(v) : String(v);
        var keepText = isNum && c.num && Math.abs(+c.raw - v) < 1e-12;
        c.raw = raw; c.num = isNum; c.fresh = false;
        if (!keepText) c.text = text;
        if (!keepText) setCell(si, r, c, { k: 'f', f: c.f, v: raw, vt: isNum ? 'n' : 's' });
      });
      if (!progress) break;
    }
    refs.forEach(function (r) {
      var c = sh.m[r];
      if (c.pending) c.pending = false;
      // нова формула, яку не вдалося обчислити: зберігаємо без значення (Excel порахує сам)
      var e = edits[sh.path] && edits[sh.path][r];
      if (e && e.k === 'f' && e.v === undefined && c.unknownMark) {
        var td = document.querySelector('#s' + si + ' td[data-r="' + r + '"]');
        if (td) td.textContent = '=' + c.f;
      }
    });
  }

  window.setEdit = function (on) {
    editing = on;
    document.body.classList.toggle('edit', on);
    if (!on && sel) { sel.classList.remove('sel'); sel = null; }
  };

  window.doSave = function () {
    if (document.activeElement === fx && fx.value !== initial) commit(false);
    A.onSave(JSON.stringify({ edits: edits }));
  };
})();
