// Parity of the batched label / control bridge (InteractiveElements.BRIDGE_FACTS_JS, one script) with the element-by-element path it
// replaced (InteractiveElements.bridgeSequential: tag, descendant / label[for] target, its type, aria-labelledby control, nearest
// ancestor label, label[for=id]). The oracle below re-reads every fact the way the WebDriver calls of the old path did (CSS / XPath
// queries, not the script's own DOM shortcuts) and both are compared on adversarial pages, element by element, by identity.
// The script is read straight from the Java source, so the test always runs the shipped code.
//
// Run (CPU only, no browser):  JSDOM_DIR=<folder holding node_modules/jsdom> node src/test/js/bridge.test.cjs
'use strict';
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { JSDOM } = require(path.join(process.env.JSDOM_DIR || '.', 'node_modules', 'jsdom'));

const SRC = fs.readFileSync(path.resolve(__dirname, '..', '..', 'main', 'java', 'Ellithium', 'core', 'ai', 'dom', 'InteractiveElements.java'),
    'utf8').split(String.fromCharCode(13)).join('');

/** Content of a Java text block assigned to {@code name} (incidental indentation stripped, escapes processed). */
function textBlock(src, name) {
  const start = src.indexOf(name + ' = ');
  assert(start >= 0, name + ' not found');
  const open = src.indexOf('"""\n', start) + 4;
  const close = src.indexOf('"""', open);
  const lines = src.substring(open, close).split('\n');
  const closingIndent = lines[lines.length - 1].length;
  const indent = Math.min(closingIndent, ...lines.filter(l => l.trim()).map(l => l.match(/^ */)[0].length));
  return lines.map(l => l.substring(Math.min(indent, l.length)).replace(/[ \t]+$/, '')).join('\n').replace(/\\(.)/g, (m, c) => c === 'n' ? '\n' : c);
}

/** A Java string-set constant: Set.of("a", "b", ...). */
function javaSet(src, name) {
  const start = src.indexOf(name + ' =');
  const body = src.substring(start, src.indexOf(';', start));
  return new Set([...body.matchAll(/"([^"]*)"/g)].map(m => m[1]));
}

/** A Java Pattern.compile("...") constant, as a JS RegExp anchored for String.matches(). */
function javaPattern(src, name) {
  const start = src.indexOf(name + ' =');
  const m = /compile\("((?:[^"\\]|\\.)*)"\)/.exec(src.substring(start));
  return new RegExp('^(?:' + m[1].replace(/\\\\/g, '\\') + ')$');
}

const BRIDGE = textBlock(SRC, 'BRIDGE_FACTS_JS');
const SAFE_ID = javaPattern(SRC, 'SAFE_ID');
const LABELLED_ROLES = javaSet(SRC, 'LABELLED_ROLES');

function page(html) {
  const dom = new JSDOM('<!doctype html><html><body>' + html + '</body></html>', { runScripts: 'outside-only' });
  dom.window.eval('window.__bridge = function(){\n' + BRIDGE + '\n};');
  return dom.window;
}

/** The facts as the element-by-element WebDriver path read them. */
function oracle(w, e) {
  const d = w.document;
  const tag = e.tagName.toLowerCase();                                            // element.getTagName()
  const out = { tag };
  if (tag === 'label') {
    let t = e.querySelectorAll('input, select, textarea')[0] || null;            // element.findElements(css)
    if (!t) {
      const f = e.getAttribute('for');                                            // element.getAttribute("for")
      if (f != null && f.trim()) t = [...d.querySelectorAll('[id]')].find(x => x.getAttribute('id') === f) || null;   // By.id
    }
    out.target = t;
    out.targetType = t && t.type != null ? String(t.type) : null;                 // target.getAttribute("type") = the property
  }
  const id = e.getAttribute('id');
  if (id != null && SAFE_ID.test(id)) {                                           // labelledControl(): SAFE_ID guard
    let only = null, many = false;
    for (const r of d.querySelectorAll("[aria-labelledby~='" + id + "']")) {      // driver.findElements(css)
      const t = r.tagName.toLowerCase(), role = r.getAttribute('role');
      const control = t === 'input' || t === 'textarea' || t === 'select' || (role != null && LABELLED_ROLES.has(role.trim().toLowerCase()));
      if (!control) continue;
      if (only) { many = true; break; }
      only = r;
    }
    out.labelled = many ? null : only;
  }
  if (tag === 'input') {
    out.ancestorLabel = d.evaluate('./ancestor::label[1]', e, null, w.XPathResult.FIRST_ORDERED_NODE_TYPE, null).singleNodeValue;
    out.forLabel = null;
    if (id != null && id.trim()) {                                                // label[for='id'] with the old path's escaping
      const esc = id.split('\\').join('\\\\').split("'").join("\\'");
      out.forLabel = d.querySelector("label[for='" + esc + "']");
    }
  }
  return out;
}

const FIELDS = ['tag', 'target', 'targetType', 'labelled', 'ancestorLabel', 'forLabel'];
let checked = 0, passed = 0;

function parity(title, html) {
  try {
    const w = page(html);
    for (const e of w.document.body.querySelectorAll('*')) {
      const got = w.__bridge(e), want = oracle(w, e);
      for (const f of FIELDS) {
        const g = got[f] === undefined ? undefined : got[f], o = want[f] === undefined ? undefined : want[f];
        assert.strictEqual(g, o, title + ': <' + e.tagName.toLowerCase() + (e.id ? '#' + e.id : '') + '> ' + f
            + ' script=' + (g && g.outerHTML || g) + ' oracle=' + (o && o.outerHTML || o));
      }
      checked++;
    }
    passed++;
  } catch (err) {
    console.error('FAIL ' + err.message);
    process.exitCode = 1;
  }
}

parity('label wrapping its control', '<label id="l1">Email <input id="e1" type="email"></label>');
parity('label[for] target outside the label', '<label for="pw">Password</label><div><input id="pw" type="password"></div>');
parity('descendant wins over for', '<label for="other">A <select id="s1"><option>x</option></select></label><input id="other">');
parity('for pointing at a missing id', '<label for="nope">Ghost</label><input id="real">');
parity('for that is blank or spaces', '<label for="  ">Blank</label><label for="">Empty</label><input id="x1">');
parity('first of duplicate ids', '<label for="dup">D</label><input id="dup" type="checkbox"><input id="dup" type="radio">');
parity('checkbox and radio types', '<label><input type="CheckBox" id="c1"> c</label><label for="r1">r</label><input type="radio" id="r1">');
parity('input without a type attribute', '<label>Name <input id="n1"></label><label>Notes <textarea id="t1"></textarea></label>');
parity('aria-labelledby: one control', '<span id="cap">Card</span><input aria-labelledby="cap other" id="cc">');
parity('aria-labelledby: two controls are ambiguous', '<span id="amb">Amb</span><input aria-labelledby="amb"><textarea aria-labelledby="amb"></textarea>');
parity('aria-labelledby: role widgets count, buttons do not',
    '<span id="w1">W</span><div role="textbox" aria-labelledby="w1"></div><button aria-labelledby="w1">b</button>'
    + '<span id="w2">W2</span><div role=" Combobox " aria-labelledby="w2"></div><div role="button" aria-labelledby="w2"></div>');
parity('aria-labelledby: ids with : and . and -', '<span id="a:b.c-d">X</span><input aria-labelledby="a:b.c-d">');
parity('ids the guard rejects', '<span id="has space">S</span><input aria-labelledby="has space"><span id="q\'uote">Q</span>'
    + '<input aria-labelledby="q\'uote"><span id="' + 'x'.repeat(81) + '">L</span>');
parity('nearest ancestor label', '<label id="outer">O <span><label id="inner">I <input id="deep"></label></span></label>');
parity('input with label[for] and quotes in its id', '<label for="a\'b">Q</label><input id="a\'b"><label for="c\\d">B</label><input id="c\\d">');
parity('input with neither', '<form><input id="lonely" type="text"><input type="hidden" value="z"></form>');
parity('several labels for one id: first wins', '<label for="m">one</label><label for="m">two</label><input id="m">');

console.log(passed + ' bridge parity pages passed (' + checked + ' elements compared)' + (process.exitCode ? ' (with failures above)' : ''));
