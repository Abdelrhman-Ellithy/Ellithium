// AccName / ARIA role / state checks for the shared accessibility module (internal BrowserScripts.AX_CORE_JS), the harvest's
// structural signature that consumes it (CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS -> structSig) and the Tier-3 tree.
// The JavaScript is read straight from the Java sources, so the test always runs the shipped code.
//
// Run (CPU only, no browser):  JSDOM_DIR=<folder holding node_modules/jsdom> node src/test/js/accname.test.cjs
'use strict';
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { JSDOM } = require(path.join(process.env.JSDOM_DIR || '.', 'node_modules', 'jsdom'));

const ROOT = path.resolve(__dirname, '..', '..', 'main', 'java', 'Ellithium', 'core', 'ai');
const extractorSrc = fs.readFileSync(path.join(ROOT, 'sanitizers', 'AccessibilityTreeExtractor.java'), 'utf8').replace(/\r\n/g, '\n');
const scriptsSrc = fs.readFileSync(path.join(ROOT, 'internal', 'BrowserScripts.java'), 'utf8').split(String.fromCharCode(13)).join('');
const batcherSrc = fs.readFileSync(path.join(ROOT, 'dom', 'CandidateAttributeBatcher.java'), 'utf8').replace(/\r\n/g, '\n');

/** Content of a Java text block assigned to {@code name} (incidental indentation stripped, escapes processed). */
function textBlock(src, name) {
  const start = src.indexOf(name + ' = ');
  const open = src.indexOf('"""\n', start) + 4;
  const close = src.indexOf('"""', open);
  const lines = src.substring(open, close).split('\n');
  const closingIndent = lines[lines.length - 1].length;
  const indent = Math.min(closingIndent, ...lines.filter(l => l.trim()).map(l => l.match(/^ */)[0].length));
  return lines.map(l => l.substring(Math.min(indent, l.length)).replace(/[ \t]+$/, '')).join('\n').replace(/\\(.)/g, (m, c) => c === 'n' ? '\n' : c);
}

/** Concatenated Java string literals of a `+`-joined constant (comments between them ignored). */
function javaConcat(src, name, endMarker) {
  const start = src.indexOf(name + ' =');
  const end = src.indexOf(endMarker, start);
  const body = src.substring(start, end).split('\n').filter(l => !l.trim().startsWith('//')).join('\n');
  let out = '';
  for (const m of body.matchAll(/"((?:[^"\\]|\\.)*)"/g)) out += m[1].replace(/\\(.)/g, (x, c) => c === 'n' ? '\n' : c);
  return out;
}

const AX_CORE = textBlock(scriptsSrc, 'AX_CORE_JS');
const TREE = textBlock(extractorSrc, 'AX_TREE_SCRIPT');
const HELPERS_TAIL = javaConcat(batcherSrc, 'SHARED_DOM_HELPERS_JS', ';\n\n    /**');

function page(html) {
  const dom = new JSDOM('<!doctype html><html><head><title>T</title></head><body>' + html + '</body></html>', { runScripts: 'outside-only' });
  dom.window.eval(AX_CORE + '\n' + HELPERS_TAIL + '\nwindow.__ax = {role: __axRole, name: __axName, states: __axStates, struct: structSig};');
  return dom.window;
}
const role = (w, sel) => w.__ax.role(w.document.querySelector(sel));
const name = (w, sel) => w.__ax.name(w.document.querySelector(sel));
const states = (w, sel) => w.__ax.states(w.document.querySelector(sel));

let passed = 0;
function test(title, fn) {
  try { fn(); passed++; } catch (e) { console.error('FAIL ' + title + ': ' + e.message); process.exitCode = 1; }
}

// ── accessible name precedence (AccName 1.2) ──
test('aria-labelledby beats aria-label', () => {
  const w = page('<span id="a">Billing</span><span id="b">address</span><input id="x" aria-labelledby="a b" aria-label="ignored">');
  assert.strictEqual(name(w, '#x'), 'Billing address');
});
test('aria-label beats label[for]', () => {
  const w = page('<label for="x">Label text</label><input id="x" aria-label="Aria name">');
  assert.strictEqual(name(w, '#x'), 'Aria name');
});
test('label[for] beats placeholder and title', () => {
  const w = page('<label for="x">E-mail</label><input id="x" placeholder="you@example.com" title="tip">');
  assert.strictEqual(name(w, '#x'), 'E-mail');
});
test('wrapping label excludes the typed value and the select options', () => {
  const w = page('<label id="l">Country <select id="s"><option>Egypt</option></select></label><label>Card <input id="c"></label>');
  w.document.querySelector('#c').value = '4111111111111111';
  assert.strictEqual(name(w, '#s'), 'Country');
  assert.strictEqual(name(w, '#c'), 'Card');
});
test('typed text never becomes a name (input, textarea, labelledby target)', () => {
  const w = page('<input id="i"><textarea id="t"></textarea><input id="ref"><input id="x" aria-labelledby="ref">');
  w.document.querySelector('#i').value = 'secret';
  w.document.querySelector('#t').value = 'secret';
  w.document.querySelector('#ref').value = 'secret';
  assert.strictEqual(name(w, '#i'), '');
  assert.strictEqual(name(w, '#t'), '');
  assert.strictEqual(name(w, '#x'), '');
});
test('submit / reset value and their defaults', () => {
  const w = page('<input id="a" type="submit" value="Pay now"><input id="b" type="submit"><input id="c" type="reset"><input id="d" type="button" value="Go">');
  assert.strictEqual(name(w, '#a'), 'Pay now');
  assert.strictEqual(name(w, '#b'), 'Submit');
  assert.strictEqual(name(w, '#c'), 'Reset');
  assert.strictEqual(name(w, '#d'), 'Go');
});
test('img alt and input[type=image] alt', () => {
  const w = page('<img id="i" alt="Logo" title="t"><input id="m" type="image" alt="Search">');
  assert.strictEqual(name(w, '#i'), 'Logo');
  assert.strictEqual(name(w, '#m'), 'Search');
});
test('icon-only controls: child img alt, svg title, icon aria-label, icon title', () => {
  const w = page('<button id="a"><img alt="Close"></button><a id="b" href="#"><svg><title>Home</title></svg></a>'
    + '<button id="c"><i aria-label="Delete"></i></button><button id="d"><span title="Edit"></span></button>');
  assert.strictEqual(name(w, '#a'), 'Close');
  assert.strictEqual(name(w, '#b'), 'Home');
  assert.strictEqual(name(w, '#c'), 'Delete');
  assert.strictEqual(name(w, '#d'), 'Edit');
});
test('placeholder before content and title', () => {
  const w = page('<input id="x" placeholder="Search products" title="t">');
  assert.strictEqual(name(w, '#x'), 'Search products');
});
test('content only for name-from-content roles; title last', () => {
  const w = page('<button id="b">  Save\n\tchanges </button><a id="l" href="/x">Docs</a><div id="d" title="Panel">Lots of text</div>');
  assert.strictEqual(name(w, '#b'), 'Save changes');
  assert.strictEqual(name(w, '#l'), 'Docs');
  assert.strictEqual(name(w, '#d'), 'Panel');
});
test('hidden content is not part of a name; a hidden labelledby target still names', () => {
  const w = page('<button id="b">Buy<span hidden>secret</span><span aria-hidden="true">x</span></button><span id="h" hidden>Hidden label</span><input id="x" aria-labelledby="h">');
  assert.strictEqual(name(w, '#b'), 'Buy');
  assert.strictEqual(name(w, '#x'), 'Hidden label');
});
test('fieldset legend, figure figcaption, table caption', () => {
  const w = page('<fieldset id="f"><legend>Shipping</legend></fieldset><figure id="g"><img alt="a"><figcaption>Chart</figcaption></figure><table id="t"><caption>Totals</caption></table>');
  assert.strictEqual(name(w, '#f'), 'Shipping');
  assert.strictEqual(name(w, '#g'), 'Chart');
  assert.strictEqual(name(w, '#t'), 'Totals');
});

// ── roles (ARIA 1.2 / HTML-AAM) ──
test('implicit roles', () => {
  const w = page('<a id="a1" href="/">x</a><a id="a2">x</a><input id="i1"><input id="i2" type="search"><input id="i3" type="email" list="dl">'
    + '<input id="i4" type="range"><input id="i5" type="number"><input id="i6" type="image"><input id="i7" type="hidden"><input id="i8" type="password">'
    + '<select id="s1"></select><select id="s2" multiple></select><select id="s3" size="4"></select><details><summary id="su">More</summary></details>'
    + '<h5 id="h5">x</h5><img id="im" alt=""><img id="im2" alt="x"><textarea id="ta"></textarea><ul><li id="li">x</li></ul><hr id="hr">');
  const want = {a1: 'link', a2: null, i1: 'textbox', i2: 'searchbox', i3: 'combobox', i4: 'slider', i5: 'spinbutton', i6: 'button',
    i7: null, i8: 'textbox', s1: 'combobox', s2: 'listbox', s3: 'listbox', su: 'button', h5: 'heading', im: 'none', im2: 'img', ta: 'textbox',
    li: 'listitem', hr: 'separator'};
  for (const id of Object.keys(want)) assert.strictEqual(role(w, '#' + id), want[id], id);
});
test('landmark roles depend on scope and name', () => {
  const w = page('<header id="h1">x</header><article><header id="h2">x</header><footer id="f2">x</footer></article><footer id="f1">x</footer>'
    + '<section id="s1">x</section><section id="s2" aria-label="News">x</section><form id="fo1"></form><form id="fo2" aria-label="Login"></form><nav id="n">x</nav><aside id="as">x</aside><main id="m">x</main>');
  const want = {h1: 'banner', h2: null, f2: null, f1: 'contentinfo', s1: null, s2: 'region', fo1: null, fo2: 'form', n: 'navigation', as: 'complementary', m: 'main'};
  for (const id of Object.keys(want)) assert.strictEqual(role(w, '#' + id), want[id], id);
});
test('table cells: cell / gridcell / column and row headers', () => {
  const w = page('<table><tr><th id="c">A</th><th id="r" scope="row">B</th><td id="d">1</td></tr></table><table role="grid"><tr><td id="g">1</td></tr></table>');
  assert.strictEqual(role(w, '#c'), 'columnheader');
  assert.strictEqual(role(w, '#r'), 'rowheader');
  assert.strictEqual(role(w, '#d'), 'cell');
  assert.strictEqual(role(w, '#g'), 'gridcell');
});
test('explicit roles: first valid token, image synonym, presentation ignored on focusable elements', () => {
  const w = page('<div id="a" role="foo button">x</div><span id="b" role="image">x</span><button id="c" role="presentation">x</button><div id="d" role="none">x</div><div id="e" role="SWITCH">x</div>');
  assert.strictEqual(role(w, '#a'), 'button');
  assert.strictEqual(role(w, '#b'), 'img');
  assert.strictEqual(role(w, '#c'), 'button');
  assert.strictEqual(role(w, '#d'), 'none');
  assert.strictEqual(role(w, '#e'), 'switch');
});

// ── states ──
test('checked / mixed / unchecked, disabled (fieldset + inherited aria-disabled), readonly, expanded, selected, required, pressed', () => {
  const w = page('<input id="c1" type="checkbox" checked><input id="c2" type="checkbox"><div id="c3" role="checkbox" aria-checked="mixed"></div>'
    + '<fieldset disabled><input id="fd"></fieldset><div aria-disabled="true"><button id="ad">x</button></div><input id="ro" readonly required>'
    + '<details open><summary id="op">x</summary></details><button id="pr" aria-pressed="true">x</button><select><option id="o" selected>x</option></select>');
  w.document.querySelector('#c2').indeterminate = true;
  assert.strictEqual(states(w, '#c1'), 'checked');
  assert.strictEqual(states(w, '#c2'), 'mixed');
  assert.strictEqual(states(w, '#c3'), 'mixed');
  assert.ok(states(w, '#fd').split(' ').includes('disabled'));
  assert.ok(states(w, '#ad').split(' ').includes('disabled'));
  assert.deepStrictEqual(states(w, '#ro').split(' '), ['readonly', 'required']);
  assert.strictEqual(states(w, '#op'), 'expanded');
  assert.strictEqual(states(w, '#pr'), 'pressed');
  assert.strictEqual(states(w, '#o'), 'selected');
});

// ── harvest structural signature consumes the module ──
test('structSig carries axr / axn / axs and the shared disabled / readonly rules', () => {
  const w = page('<label for="e">Email</label><input id="e" readonly><div aria-disabled="true"><button id="b">Pay</button></div><a id="a" href="/x">Docs</a>');
  const se = w.__ax.struct(w.document.querySelector('#e'));
  assert.strictEqual(se.axr, 'textbox');
  assert.strictEqual(se.axn, 'Email');
  assert.strictEqual(se.ro, 1);
  assert.strictEqual(se.axs, 'readonly');
  const sb = w.__ax.struct(w.document.querySelector('#b'));
  assert.strictEqual(sb.dis, 1);
  assert.strictEqual(sb.axn, 'Pay');
  const sa = w.__ax.struct(w.document.querySelector('#a'));
  assert.strictEqual(sa.axr, 'link');
  assert.strictEqual(sa.axs, undefined);
  assert.strictEqual(sa.dis, undefined);
});

// ── Tier-3 tree ──
test('tree: roles, names, states, landmarks; never a typed value; whitespace collapsed', () => {
  const w = page('<nav aria-label="Main"><a href="/home">Home\n\tpage</a></nav><main><form aria-label="Login"><label for="u">User</label><input id="u" name="user">'
    + '<input id="p" type="password"><input type="checkbox" checked aria-label="Remember"><button>Sign in</button></form></main>');
  w.document.querySelector('#u').value = 'alice@example.com';
  w.document.querySelector('#p').value = 'hunter2';
  // jsdom has no layout: report every element as having a box
  Object.defineProperty(w.HTMLElement.prototype, 'offsetWidth', {get() { return 10; }});
  Object.defineProperty(w.HTMLElement.prototype, 'offsetHeight', {get() { return 10; }});
  const tree = w.eval('(function(){' + TREE + '})()');
  assert.ok(!tree.includes('alice@example.com') && !tree.includes('hunter2'), 'typed values leaked: ' + tree);
  assert.ok(tree.includes('[navigation "Main"]'), tree);
  assert.ok(tree.includes('link "Home page" href="/home"'), tree);
  assert.ok(tree.includes('[form "Login"]'), tree);
  assert.ok(tree.includes('textbox "User" id=u name=user type=text'), tree);
  assert.ok(tree.includes('checkbox "Remember" type=checkbox checked'), tree);
  assert.ok(tree.includes('button "Sign in"'), tree);
});

console.log(passed + ' AccName/ARIA checks passed' + (process.exitCode ? ' (with failures above)' : ''));
