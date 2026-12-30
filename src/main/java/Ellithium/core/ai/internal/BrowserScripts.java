package Ellithium.core.ai.internal;

/**
 * Browser-side scripts shared by several healing packages. <b>Internal:</b> not part of Ellithium's public API (like the other
 * {@code *.internal} packages); the scripts and their names may change in any release. They are public only because Java has no
 * cross-package visibility short of JPMS.
 */
public final class BrowserScripts {
    private BrowserScripts() {}

    /**
     * The one accessibility computation of the framework (role, accessible name, states), shared by every DOM script that needs it: the
     * Tier-1/2 candidate harvest and the baseline capture (through CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS) and the Tier-3
     * tree below. Plain ES5 functions prefixed {@code __ax} so they never collide with the names of the scripts they are concatenated into.
     *
     * <ul>
     *   <li>{@code __axRole(el)}: the first recognised token of an explicit {@code role} (ARIA 1.2; none / presentation are ignored on a
     *       focusable element), else the implicit role of HTML-AAM (a[href] link, input types, select combobox / listbox, summary button,
     *       th column / row header, td cell / gridcell, header / footer landmarks only when not scoped to a sectioning element, form and
     *       section only when named, contenteditable textbox, ...); null for generic elements.</li>
     *   <li>{@code __axName(el, role)}: the accessible name in the order of W3C AccName 1.2: aria-labelledby, aria-label, native label
     *       (label[for] / wrapping label, legend, figcaption, caption), button value, alt, svg title, the icon of an icon-only control,
     *       placeholder, content for name-from-content roles, title. Text typed into a field never enters a name: embedded form controls
     *       contribute nothing.</li>
     *   <li>{@code __axStates(el)}: checked / unchecked / mixed, disabled (native, :disabled incl. a disabled fieldset, aria-disabled on the
     *       element or an ancestor), readonly, expanded / collapsed, selected, required, pressed, current.</li>
     * </ul>
     * {@code __AX_STYLE} (false by default) adds computed-style visibility to the name walk; the Tier-3 tree turns it on, the harvest keeps
     * it off (one style read per candidate would cost a layout flush on large pages).
     */
    public static final String AX_CORE_JS = """
            var __AX_STYLE = false;
            var __AX_ROLES = {alert:1,alertdialog:1,application:1,article:1,banner:1,blockquote:1,button:1,caption:1,cell:1,checkbox:1,code:1,
              columnheader:1,combobox:1,complementary:1,contentinfo:1,definition:1,deletion:1,dialog:1,directory:1,document:1,emphasis:1,feed:1,
              figure:1,form:1,generic:1,grid:1,gridcell:1,group:1,heading:1,img:1,insertion:1,link:1,list:1,listbox:1,listitem:1,log:1,main:1,
              marquee:1,math:1,menu:1,menubar:1,menuitem:1,menuitemcheckbox:1,menuitemradio:1,meter:1,navigation:1,none:1,note:1,option:1,
              paragraph:1,presentation:1,progressbar:1,radio:1,radiogroup:1,region:1,row:1,rowgroup:1,rowheader:1,scrollbar:1,search:1,
              searchbox:1,separator:1,slider:1,spinbutton:1,status:1,strong:1,subscript:1,superscript:1,'switch':1,tab:1,table:1,tablist:1,
              tabpanel:1,term:1,textbox:1,time:1,timer:1,toolbar:1,tooltip:1,tree:1,treegrid:1,treeitem:1};
            var __AX_FROM_CONTENT = {button:1,cell:1,checkbox:1,columnheader:1,gridcell:1,heading:1,link:1,menuitem:1,menuitemcheckbox:1,
              menuitemradio:1,option:1,radio:1,row:1,rowheader:1,'switch':1,tab:1,tooltip:1,treeitem:1};
            var __AX_SKIP = {script:1,style:1,noscript:1,template:1,head:1,meta:1,link:1,title:1};
            var __AX_BLOCK = {address:1,article:1,aside:1,blockquote:1,br:1,dd:1,div:1,dl:1,dt:1,fieldset:1,figcaption:1,figure:1,footer:1,
              form:1,h1:1,h2:1,h3:1,h4:1,h5:1,h6:1,header:1,hr:1,li:1,main:1,nav:1,ol:1,p:1,pre:1,section:1,table:1,td:1,th:1,tr:1,ul:1};
            function __axAttr(el, n) { var v = el && el.getAttribute ? el.getAttribute(n) : null; return v === null || v === undefined ? null : String(v); }
            function __axTag(el) { return el && el.tagName ? String(el.tagName).toLowerCase() : ''; }
            function __axClean(s, max) { if (!s) return ''; s = String(s).replace(/\\s+/g, ' ').trim(); return s.length > max ? s.substring(0, max) : s; }
            function __axInputType(el) { return (__axAttr(el, 'type') || 'text').trim().toLowerCase(); }
            function __axNamed(el) { return !!(__axClean(__axAttr(el, 'aria-label'), 1) || __axClean(__axAttr(el, 'aria-labelledby'), 1) || __axClean(__axAttr(el, 'title'), 1)); }
            function __axScoped(el) {
              for (var p = el.parentElement, d = 0; p && d < 60; p = p.parentElement, d++) {
                var t = __axTag(p), r = (__axAttr(p, 'role') || '').trim().toLowerCase();
                if (t === 'article' || t === 'aside' || t === 'main' || t === 'nav' || t === 'section'
                    || r === 'article' || r === 'complementary' || r === 'main' || r === 'navigation' || r === 'region') return true;
              }
              return false;
            }
            function __axFocusable(el) {
              var t = __axTag(el);
              if (el.hasAttribute && el.hasAttribute('tabindex')) return true;
              if (t === 'button' || t === 'select' || t === 'textarea' || t === 'summary') return true;
              if (t === 'input') return __axInputType(el) !== 'hidden';
              return (t === 'a' || t === 'area') && el.hasAttribute('href');
            }
            function __axInGrid(el) {
              var tb = el.closest ? el.closest('table') : null;
              var r = tb ? (__axAttr(tb, 'role') || '').trim().toLowerCase() : '';
              return r === 'grid' || r === 'treegrid';
            }
            function __axImplicitRole(el) {
              var t = __axTag(el), ty, list;
              switch (t) {
                case 'a': case 'area': return el.hasAttribute('href') ? 'link' : null;
                case 'article': return 'article';
                case 'aside': return 'complementary';
                case 'blockquote': return 'blockquote';
                case 'button': return 'button';
                case 'caption': return 'caption';
                case 'code': return 'code';
                case 'datalist': return 'listbox';
                case 'dd': return 'definition';
                case 'del': case 's': return 'deletion';
                case 'details': return 'group';
                case 'dialog': return 'dialog';
                case 'dt': return 'term';
                case 'em': return 'emphasis';
                case 'fieldset': case 'optgroup': return 'group';
                case 'figure': return 'figure';
                case 'footer': return __axScoped(el) ? null : 'contentinfo';
                case 'form': return __axNamed(el) ? 'form' : null;
                case 'h1': case 'h2': case 'h3': case 'h4': case 'h5': case 'h6': return 'heading';
                case 'header': return __axScoped(el) ? null : 'banner';
                case 'hr': return 'separator';
                case 'img': return (__axAttr(el, 'alt') === '' && !__axNamed(el)) ? 'none' : 'img';
                case 'input':
                  ty = __axInputType(el); list = el.hasAttribute('list');
                  switch (ty) {
                    case 'button': case 'image': case 'reset': case 'submit': return 'button';
                    case 'checkbox': return 'checkbox';
                    case 'radio': return 'radio';
                    case 'range': return 'slider';
                    case 'number': return 'spinbutton';
                    case 'search': return list ? 'combobox' : 'searchbox';
                    case 'hidden': case 'color': case 'file': case 'date': case 'datetime-local': case 'month': case 'time': case 'week': return null;
                    default: return list ? 'combobox' : 'textbox';
                  }
                case 'ins': return 'insertion';
                case 'li': return 'listitem';
                case 'main': return 'main';
                case 'math': return 'math';
                case 'menu': case 'ol': case 'ul': return 'list';
                case 'meter': return 'meter';
                case 'nav': return 'navigation';
                case 'option': return 'option';
                case 'output': return 'status';
                case 'p': return 'paragraph';
                case 'progress': return 'progressbar';
                case 'search': return 'search';
                case 'section': return __axNamed(el) ? 'region' : null;
                case 'select': return (el.multiple || parseInt(__axAttr(el, 'size') || '0', 10) > 1) ? 'listbox' : 'combobox';
                case 'strong': return 'strong';
                case 'sub': return 'subscript';
                case 'summary': return 'button';
                case 'sup': return 'superscript';
                case 'table': return 'table';
                case 'tbody': case 'tfoot': case 'thead': return 'rowgroup';
                case 'td': return __axInGrid(el) ? 'gridcell' : 'cell';
                case 'textarea': return 'textbox';
                case 'th':
                  var sc = (__axAttr(el, 'scope') || '').trim().toLowerCase();
                  if (sc === 'row' || sc === 'rowgroup') return 'rowheader';
                  return 'columnheader';
                case 'time': return 'time';
                case 'tr': return 'row';
              }
              if (el.isContentEditable === true && el.hasAttribute && el.hasAttribute('contenteditable')) return 'textbox';
              return null;
            }
            function __axRole(el) {
              if (!el || el.nodeType !== 1) return null;
              var r = __axAttr(el, 'role');
              if (r) {
                var tk = r.trim().toLowerCase().split(/\\s+/);
                for (var i = 0; i < tk.length; i++) {
                  var x = tk[i] === 'image' ? 'img' : tk[i];
                  if (!__AX_ROLES[x]) continue;
                  if (x === 'none' || x === 'presentation') { if (__axFocusable(el)) continue; return 'none'; }
                  return x;
                }
              }
              return __axImplicitRole(el);
            }
            function __axHidden(n) {
              if (n.hidden === true || __axAttr(n, 'aria-hidden') === 'true') return true;
              if (__AX_STYLE) { try { var st = window.getComputedStyle(n); if (st && (st.display === 'none' || st.visibility === 'hidden')) return true; } catch (e) {} }
              return false;
            }
            function __axIsControl(t) { return t === 'input' || t === 'select' || t === 'textarea'; }
            function __axText(node, depth, budget, force) {
              if (!node || depth > 10 || budget.n <= 0) return '';
              if (node.nodeType === 3) { var s = node.nodeValue || ''; budget.n -= s.length; return s; }
              if (node.nodeType !== 1) return '';
              var t = __axTag(node);
              if (__AX_SKIP[t]) return '';
              if (!(force && depth === 0) && __axHidden(node)) return '';
              if (depth > 0) {
                if (__axIsControl(t)) return '';
                var al = __axAttr(node, 'aria-label');
                if (al && al.trim()) return ' ' + al + ' ';
                if (t === 'img' || t === 'area') return ' ' + (__axAttr(node, 'alt') || '') + ' ';
                if (t === 'svg') { var ti = node.querySelector ? node.querySelector('title') : null; return ti ? ' ' + ti.textContent + ' ' : ''; }
              }
              var out = '', kids = node.childNodes || [];
              for (var i = 0; i < kids.length && budget.n > 0; i++) out += __axText(kids[i], depth + 1, budget, false);
              if (!out.trim() && node.shadowRoot) {
                kids = node.shadowRoot.childNodes || [];
                for (var j = 0; j < kids.length && budget.n > 0; j++) out += __axText(kids[j], depth + 1, budget, false);
              }
              return __AX_BLOCK[t] ? ' ' + out + ' ' : out;
            }
            function __axContent(el, force) { return __axClean(__axText(el, 0, {n: 600}, force), 120); }
            function __axRefText(ref) {
              var al = __axAttr(ref, 'aria-label');
              if (al && al.trim()) return al;
              if (__axIsControl(__axTag(ref))) return '';
              return __axContent(ref, true);
            }
            function __axIconName(el) {
              if (!el.querySelector) return '';
              var sels = ['img[alt]', 'svg title', '[aria-label]', '[title]'];
              for (var i = 0; i < sels.length; i++) {
                var c = null; try { c = el.querySelector(sels[i]); } catch (e) { c = null; }
                if (!c) continue;
                var v = i === 0 ? __axAttr(c, 'alt') : (i === 1 ? c.textContent : (i === 2 ? __axAttr(c, 'aria-label') : __axAttr(c, 'title')));
                v = __axClean(v, 120);
                if (v) return v;
              }
              return '';
            }
            function __axName(el, role) {
              if (!el || el.nodeType !== 1) return '';
              var t = __axTag(el), v, i, parts;
              var lb = __axAttr(el, 'aria-labelledby');
              if (lb && lb.trim()) {
                var ids = lb.trim().split(/\\s+/), rn = el.getRootNode ? el.getRootNode() : document;
                parts = [];
                for (i = 0; i < ids.length && i < 8; i++) {
                  var ref = (rn && rn.getElementById) ? rn.getElementById(ids[i]) : null;
                  if (!ref) ref = document.getElementById(ids[i]);
                  if (ref && ref !== el) { var rt = __axClean(__axRefText(ref), 120); if (rt) parts.push(rt); }
                }
                v = __axClean(parts.join(' '), 120);
                if (v) return v;
              }
              v = __axClean(__axAttr(el, 'aria-label'), 120);
              if (v) return v;
              var labels = null;
              try { labels = el.labels; } catch (e) { labels = null; }
              if (labels && labels.length) {
                parts = [];
                for (i = 0; i < labels.length && i < 3; i++) { var lt = __axContent(labels[i], true); if (lt) parts.push(lt); }
                v = __axClean(parts.join(' '), 120);
                if (v) return v;
              }
              var own = t === 'fieldset' ? 'legend' : (t === 'figure' ? 'figcaption' : (t === 'table' ? 'caption' : null));
              if (own && el.children) {
                for (i = 0; i < el.children.length; i++) if (__axTag(el.children[i]) === own) { v = __axContent(el.children[i], true); if (v) return v; break; }
              }
              if (t === 'input') {
                var ty = __axInputType(el);
                if (ty === 'submit' || ty === 'reset' || ty === 'button') {
                  v = __axClean(__axAttr(el, 'value'), 120);
                  if (v) return v;
                  if (ty === 'submit') return 'Submit';
                  if (ty === 'reset') return 'Reset';
                }
                if (ty === 'image') { v = __axClean(__axAttr(el, 'alt') || __axAttr(el, 'value'), 120); if (v) return v; }
              }
              if (t === 'img' || t === 'area') { v = __axClean(__axAttr(el, 'alt'), 120); if (v) return v; }
              if (t === 'svg' && el.children) {
                for (i = 0; i < el.children.length; i++) if (__axTag(el.children[i]) === 'title') { v = __axClean(el.children[i].textContent, 120); if (v) return v; break; }
              }
              if (role === undefined) role = __axRole(el);
              var fromContent = !!(role && __AX_FROM_CONTENT[role]) || t === 'label' || t === 'legend' || t === 'caption' || t === 'figcaption';
              var content = fromContent ? __axContent(el, true) : '';
              if (fromContent && !content) { v = __axIconName(el); if (v) return v; }
              if (t === 'input' || t === 'textarea') { v = __axClean(__axAttr(el, 'placeholder'), 120); if (v) return v; }
              v = __axClean(__axAttr(el, 'aria-placeholder'), 120);
              if (v) return v;
              if (content) return content;
              return __axClean(__axAttr(el, 'title'), 120);
            }
            function __axDisabled(el) {
              try { if (el.matches && el.matches(':disabled')) return true; } catch (e) {}
              if (el.disabled === true) return true;
              try { return !!(el.closest && el.closest('[aria-disabled="true"]')); } catch (e2) { return __axAttr(el, 'aria-disabled') === 'true'; }
            }
            function __axReadonly(el) {
              return el.readOnly === true || !!(el.hasAttribute && el.hasAttribute('readonly')) || __axAttr(el, 'aria-readonly') === 'true';
            }
            function __axStates(el) {
              var s = [], t = __axTag(el), v;
              var ty = t === 'input' ? __axInputType(el) : '';
              if (ty === 'checkbox' || ty === 'radio') s.push(el.indeterminate === true ? 'mixed' : (el.checked ? 'checked' : 'unchecked'));
              else if ((v = __axAttr(el, 'aria-checked')) !== null) s.push(v === 'mixed' ? 'mixed' : (v === 'true' ? 'checked' : 'unchecked'));
              if (__axDisabled(el)) s.push('disabled');
              if (__axReadonly(el)) s.push('readonly');
              if (t === 'summary' && el.parentElement && __axTag(el.parentElement) === 'details') s.push(el.parentElement.open ? 'expanded' : 'collapsed');
              else if ((v = __axAttr(el, 'aria-expanded')) === 'true' || v === 'false') s.push(v === 'true' ? 'expanded' : 'collapsed');
              if (t === 'option') { if (el.selected) s.push('selected'); }
              else if (__axAttr(el, 'aria-selected') === 'true') s.push('selected');
              if (el.required === true || __axAttr(el, 'aria-required') === 'true') s.push('required');
              if ((v = __axAttr(el, 'aria-pressed')) === 'true' || v === 'mixed') s.push('pressed');
              if ((v = __axAttr(el, 'aria-current')) && v !== 'false') s.push('current');
              return s.join(' ');
            }
            """;

    /**
     * The native control whose selection state Selenium's isSelected() reports (option, checkbox, radio): the element itself, the control
     * of a label, or the single such control inside a wrapper; null otherwise. One definition for the healer's selection-query resolver
     * and the action layer's state query.
     */
    public static final String SELECTABLE_CONTROL_JS = """
            var e = arguments[0];
            function sel(x) {
              var t = x.tagName ? x.tagName.toLowerCase() : '';
              if (t === 'option') return true;
              if (t === 'input') { var ty = (x.getAttribute('type') || '').toLowerCase(); return ty === 'checkbox' || ty === 'radio'; }
              return false;
            }
            if (sel(e)) return e;
            if (e.tagName && e.tagName.toLowerCase() === 'label' && e.control && sel(e.control)) return e.control;
            var inner = e.querySelectorAll('input[type=checkbox],input[type=radio],option');
            return inner.length === 1 ? inner[0] : null;
                        """;

    /**
     * The control whose enabled state isEnabled() reports (native form controls, a[href], interactive ARIA roles, or an element exposing
     * disabled / aria-disabled): the element itself or the single such control inside a wrapper; null otherwise. Shared like
     * SELECTABLE_CONTROL_JS.
     */
    public static final String ENABLABLE_CONTROL_JS = """
            var e = arguments[0];
            function ctl(x) {
              var t = x.tagName ? x.tagName.toLowerCase() : '';
              if (/^(button|input|select|textarea|option|optgroup|fieldset|summary)$/.test(t) || (t === 'a' && x.hasAttribute('href'))) return true;
              var r = (x.getAttribute('role') || '').trim().toLowerCase();
              if (/^(button|link|checkbox|radio|switch|tab|menuitem|menuitemcheckbox|menuitemradio|option|textbox|searchbox|combobox|slider|spinbutton|treeitem)$/.test(r)) return true;
              return x.hasAttribute('aria-disabled') || x.hasAttribute('disabled');
            }
            if (ctl(e)) return e;
            var inner = e.querySelectorAll('button,input:not([type=hidden]),select,textarea,[role=button],[role=checkbox],[role=switch],[aria-disabled],[disabled]');
            return inner.length === 1 ? inner[0] : null;
                        """;
}
