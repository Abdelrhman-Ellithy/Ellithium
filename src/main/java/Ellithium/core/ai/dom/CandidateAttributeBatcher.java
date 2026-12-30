package Ellithium.core.ai.dom;

import Ellithium.core.ai.DriverProfile;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Single-Shot V8 Harvester &amp; Batched Attribute Reader for Ellithium.
 *
 * <p>Provides two extraction modes:
 * <ol>
 *   <li><b>Single-Shot V8 DOM Harvester (Web browsers):</b> Walks the DOM inside Chrome/Edge/Firefox V8,
 *       recursively pierces open Shadow DOMs, extracts accessible names, coordinate-free neighbor_text,
 *       and anchor-relative idxpath, populates {@code window.__ellithiumPool}, and resolves the winning
 *       element in ~1 ms via {@link #getFromPool(WebDriver, int)}. Total browser latency drops from ~16s to &lt;250ms.</li>
 *   <li><b>Legacy Batch Reader (Appium native mobile / non-JS fallback):</b> Preserved via {@link #fetch(WebDriver, List)}
 *       to prevent any mobile regression where JavascriptExecutor has no DOM.</li>
 * </ol>
 */
public final class CandidateAttributeBatcher {

    private CandidateAttributeBatcher() {}

    /**
     * Shared coordinate-free DOM helper definitions reused by {@link #HARVEST_SCRIPT},
     * {@link #BATCH_SCRIPT}, and {@code ElementFingerprint.CAPTURE_BATCH_JS}.
     */
    public static final String SHARED_DOM_HELPERS_JS =
        Ellithium.core.ai.internal.BrowserScripts.AX_CORE_JS
      + "var LANDMARK_SEL = 'form,fieldset,tr,[role=\"row\"],li,[role=\"listitem\"],nav,header,footer,section,article,main,dialog,[role=\"dialog\"]';\n"
      + "function a(el, n){ var v = el && el.getAttribute ? el.getAttribute(n) : null; return v !== null ? v : null; }\n"
      + "function clean(s, max){ if(!s) return ''; s = String(s).replace(/\\s+/g,' ').trim(); return s.length > max ? s.substring(0, max) : s; }\n"
      + "function isStableId(id){ if(!id) return false; var s=String(id).trim(); if(!s||s.length>48) return false; return !/^(ember\\d+|mui-\\d+|cdk-.*-\\d+|:r[a-z0-9]+:|react-aria-\\d+|ng-tns-.*|\\d+|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i.test(s) && !/\\d{4,}/.test(s); }\n"
      + "function upEl(n){ if(!n) return null; if(n.parentElement) return n.parentElement; var r = n.getRootNode ? n.getRootNode() : null; return (r && r.host) ? r.host : null; }\n"
      + "function isNestedSectionChrome(p){ var tg=p.tagName?p.tagName.toLowerCase():''; return (tg==='header'||tg==='footer') && p.parentElement && p.parentElement.closest && p.parentElement.closest('article,aside,main,nav,section'); }\n"
      + "function getLandmark(el){\n"
      + "  var rm={banner:'banner',navigation:'navigation',main:'main',contentinfo:'contentinfo',complementary:'complementary',form:'form',dialog:'dialog',alertdialog:'dialog',search:'search'};\n"
      + "  var tm={header:'banner',nav:'navigation',main:'main',footer:'contentinfo',aside:'complementary',form:'form',dialog:'dialog'};\n"
      + "  var p=el?upEl(el):null, d=0;\n"
      + "  while(p && d++<25){\n"
      + "    var t=p.tagName?p.tagName.toLowerCase():''; if(t==='body'||t==='html') break;\n"
      + "    var r=a(p,'role'); if(r){ var rl=r.trim().toLowerCase(); if(rm[rl]){ if(rm[rl]==='navigation'){ var up=p.parentElement,uh=0; while(up&&uh++<12){ var ut=up.tagName?up.tagName.toLowerCase():''; if(ut==='body'||ut==='html') break; var ur=(a(up,'role')||'').trim().toLowerCase(); if((ut==='footer'||ur==='contentinfo')&&!isNestedSectionChrome(up)) return 'contentinfo'; up=up.parentElement; } } return rm[rl]; } }\n"
      + "    if(tm[t] && !isNestedSectionChrome(p)){ if(tm[t]==='navigation'){ var up2=p.parentElement,uh2=0; while(up2&&uh2++<12){ var ut2=up2.tagName?up2.tagName.toLowerCase():''; if(ut2==='body'||ut2==='html') break; var ur2=(a(up2,'role')||'').trim().toLowerCase(); if((ut2==='footer'||ur2==='contentinfo')&&!isNestedSectionChrome(up2)) return 'contentinfo'; up2=up2.parentElement; } } return tm[t]; }\n"
      + "    p=upEl(p);\n"
      + "  }\n"
      + "  p=el?upEl(el):null; d=0;\n"
      + "  while(p && d++<25){\n"
      + "    var t2=p.tagName?p.tagName.toLowerCase():''; if(t2==='body'||t2==='html') break;\n"
      + "    var pid=p.id?String(p.id).trim():'';\n"
      + "    if(isStableId(pid) && pid.length<=40 && !/^(root|app|__next|wrapper|container|page)$/i.test(pid)) return 'id:'+pid.toLowerCase();\n"
      + "    p=upEl(p);\n"
      + "  }\n"
      + "  return null;\n"
      + "}\n"
      + "function scrubNeighborText(s){\n"
      + "  if(!s) return '';\n"
      + "  return s.replace(/[$€£¥]\\s*\\d[\\d,.]*/g,' ').replace(/\\b\\d{1,4}[-/:]\\d{1,4}(?:[-/:]\\d{1,4})*\\b/g,' ').replace(/(^|[^a-zA-Z])#?\\d+(?:[.,]\\d+)?%?(?=$|[^a-zA-Z])/g,'$1 ').replace(/\\s+/g,' ').trim();\n"
      + "}\n"
      + "var __LBLFOR = null;\n"
      + "function labelForId(id){ if(__LBLFOR === null){ __LBLFOR = new Map(); var ls = document.querySelectorAll('label[for]'); for(var i=0;i<ls.length;i++){ var f = ls[i].getAttribute('for'); if(f !== null && !__LBLFOR.has(f)) __LBLFOR.set(f, ls[i]); } } return __LBLFOR.get(id) || null; }\n"
      + "function getAccName(el){\n"
      + "  var al = a(el,'aria-label'); if(al && al.trim()) return clean(al, 120);\n"
      + "  var alb = a(el,'aria-labelledby');\n"
      + "  if(alb){\n"
      + "    var parts = alb.trim().split(/\\s+/), out = [];\n"
      + "    var rootNode = (el && el.getRootNode) ? el.getRootNode() : document;\n"
      + "    for(var i=0;i<parts.length;i++){\n"
      + "      var ref = (rootNode && rootNode.getElementById) ? rootNode.getElementById(parts[i]) : document.getElementById(parts[i]);\n"
      + "      if(!ref && rootNode !== document) ref = document.getElementById(parts[i]);\n"
      + "      if(ref) out.push(clean(ref.textContent, 80));\n"
      + "    }\n"
      + "    if(out.length) return clean(out.join(' '), 120);\n"
      + "  }\n"
      + "  if(el.tagName !== 'LABEL'){\n"
      + "    if(el.labels && el.labels.length){ var lt = clean(el.labels[0].textContent, 100); if(lt) return lt; }\n"
      + "    var id = el.id;\n"
      + "    if(id){ try{ var fl = labelForId(id); if(fl) return clean(fl.textContent, 100); }catch(e){} }\n"
      + "    var enc = el.closest && el.closest('label'); if(enc && enc !== el){ var et = clean(enc.textContent, 100); if(et) return et; }\n"
      + "    var isCtrl = (el.tagName==='INPUT' || el.tagName==='SELECT' || el.tagName==='TEXTAREA');\n"
      + "    if(isCtrl){\n"
      + "      var pv = el.previousElementSibling;\n"
      + "      if(pv && pv.tagName === 'LABEL'){ var pvt = clean(pv.textContent, 100); if(pvt) return pvt; }\n"
      + "      var pr = el.parentElement;\n"
      + "      if(pr && pr.querySelectorAll){\n"
      + "        var ctrls = pr.querySelectorAll('input:not([type=\"hidden\"]),select,textarea');\n"
      + "        if(ctrls.length <= 1){\n"
      + "          var pl = pr.querySelector(':scope > label');\n"
      + "          if(pl && pl !== el && !pl.contains(el)){ var plt = clean(pl.textContent, 100); if(plt) return plt; }\n"
      + "        }\n"
      + "      }\n"
      + "    }\n"
      + "  }\n"
      + "  var ph = a(el,'placeholder'); if(ph) return clean(ph, 100);\n"
      + "  var alt = a(el,'alt'); if(alt) return clean(alt, 100);\n"
      + "  var ttl = a(el,'title'); if(ttl) return clean(ttl, 100);\n"
      + "  return '';\n"
      + "}\n"
      + "function getNeighborText(el, selfTxt){\n"
      + "  var chunks = [];\n"
      + "  function pushTxt(s){ s = clean(scrubNeighborText(s), 70); if(s && s !== clean(scrubNeighborText(selfTxt), 70) && chunks.indexOf(s) === -1) chunks.push(s); }\n"
      + "  var cur = el.previousElementSibling, hops = 0;\n"
      + "  while(cur && hops < 2){ var t = clean(cur.textContent, 70); if(t){ pushTxt(t); break; } cur = cur.previousElementSibling; hops++; }\n"
      + "  cur = el.nextElementSibling; hops = 0;\n"
      + "  while(cur && hops < 2){ var t = clean(cur.textContent, 70); if(t){ pushTxt(t); break; } cur = cur.nextElementSibling; hops++; }\n"
      + "  var p = el.parentElement;\n"
      + "  if(p){\n"
      + "    var pLbl = p.querySelector && p.querySelector(':scope > label, :scope > legend, :scope > h1, :scope > h2, :scope > h3, :scope > h4');\n"
      + "    if(pLbl && pLbl !== el && !pLbl.contains(el)) pushTxt(pLbl.textContent);\n"
      + "  }\n"
      + "  var lm = el.closest && el.closest(LANDMARK_SEL);\n"
      + "  if(lm && lm !== el){\n"
      + "    var tag = lm.tagName;\n"
      + "    if(tag === 'TR' || lm.getAttribute('role') === 'row'){\n"
      + "      if(lm.children && lm.children.length > 0 && lm.children[0] !== el) pushTxt(lm.children[0].textContent);\n"
      + "    } else if(tag === 'FIELDSET'){\n"
      + "      var leg = lm.querySelector('legend'); if(leg) pushTxt(leg.textContent);\n"
      + "    } else {\n"
      + "      var hd = lm.querySelector('h1,h2,h3,h4,legend,[aria-label]');\n"
      + "      if(hd && hd !== el && !hd.contains(el)) pushTxt(hd.getAttribute('aria-label') || hd.textContent);\n"
      + "    }\n"
      + "  }\n"
      + "  return clean(chunks.join(' | '), 160);\n"
      + "}\n"
      + "function getIdXPath(el){\n"
      + "  var segs = []; var cur = el; var depth = 0;\n"
      + "  while(cur && cur.nodeType === 1 && depth < 12){\n"
      + "    var tag = cur.tagName.toLowerCase();\n"
      + "    if(cur !== el && isStableId(cur.id)){ segs.unshift('//*[@id=\"'+cur.id+'\"]'); return segs.join('/'); }\n"
      + "    var dtid = a(cur,'data-testid');\n"
      + "    if(cur !== el && dtid){ segs.unshift('//*[@data-testid=\"'+dtid+'\"]'); return segs.join('/'); }\n"
      + "    var idx = 1, sameCount = 1;\n"
      + "    var sib = cur.previousElementSibling;\n"
      + "    while(sib){ if(sib.tagName === cur.tagName){ idx++; sameCount++; } sib = sib.previousElementSibling; }\n"
      + "    sib = cur.nextElementSibling;\n"
      + "    while(sib){ if(sib.tagName === cur.tagName){ sameCount++; break; } sib = sib.nextElementSibling; }\n"
      + "    segs.unshift(sameCount > 1 ? (tag + '[' + idx + ']') : tag);\n"
      + "    if(cur !== el && (tag === 'form' || tag === 'main' || ((tag === 'header' || tag === 'footer') && !isNestedSectionChrome(cur)))){ segs[0] = '//' + segs[0]; return segs.join('/'); }\n"
      + "    if(tag === 'body'){ segs[0] = '//body'; return segs.join('/'); }\n"
      + "    cur = upEl(cur); depth++;\n"
      + "  }\n"
      + "  return '//' + segs.join('/');\n"
      + "}\n"
      + "var classFreq = {};\n"
      + "function isSemanticClassTok(tk){\n"
      + "  if(!tk || tk.length < 4 || tk.length > 48) return false;\n"
      + "  if(/^style-scope$/i.test(tk)) return false;\n"
      + "  if(/^(css|sc|jsx)-[a-z0-9]{4,}$/i.test(tk) || /^_[a-z0-9]{5,}$/i.test(tk) || /^(?:mui|ag)[a-z0-9_-]*$/i.test(tk)) return false;\n"
      + "  if(/__[A-Za-z0-9]{5,}$/.test(tk) || /-(?:sc-)?[a-z0-9]*\\d[a-z0-9]*-\\d+$/i.test(tk)) return false;\n"
      + "  if(/^[A-Z][A-Za-z0-9_]*-[a-z0-9]{5,}-\\d+$/.test(tk) || /^[a-z](?=[A-Za-z]{4,7}$)(?:.*[A-Z]{2}|(?:.*[A-Z]){3})/.test(tk)) return false;\n"
      + "  if(/\\d{3,}/.test(tk)) return false;\n"
      + "  if(/^(flex|grid|block|inline|hidden|relative|absolute|fixed|sticky|static|text|font|bg|border|rounded|shadow|opacity|overflow|cursor|pointer|select|transition|duration|ease|p|px|py|pt|pb|pl|pr|m|mx|my|mt|mb|ml|mr|w|h|min|max|gap|space|items|justify|self|col|row|order|z|top|bottom|left|right|inset|d|ms|me|ps|pe|style-scope|ng|mat|mdc|ant|chakra|mui|v|svelte|ember|js|btn|ag)-/i.test(tk)) return false;\n"
      + "  return true;\n"
      + "}\n"
      + "function getRareClasses(el, txt, accName){\n"
      + "  if((txt && String(txt).trim()) || (accName && String(accName).trim())) return null;\n"
      + "  var cn = a(el,'class'); if(!cn) return null;\n"
      + "  var toks = cn.trim().split(/\\s+/), rare = [];\n"
      + "  for(var i = 0; i < toks.length; i++){\n"
      + "    var tk = toks[i];\n"
      + "    if(!isSemanticClassTok(tk)) continue;\n"
      + "    var cnt = classFreq[tk];\n"
      + "    if(cnt === undefined){ try { cnt = document.getElementsByClassName ? document.getElementsByClassName(tk).length : 0; } catch(ex){ cnt = 0; } classFreq[tk] = cnt; }\n"
      + "    if(cnt >= 1 && cnt <= 3 && rare.indexOf(tk) === -1) rare.push(tk);\n"
      + "  }\n"
      + "  return rare.length ? rare.slice(0, 6).join(' ') : null;\n"
      + "}\n"
      // Pixel-free icon signature of a textless control: sprite ids, icon-font classes, image basenames and a hash of the first svg
      // path, read from the element and its shallow icon descendants. Generic naming conventions only; geometry is never read.
      + "var ICON_LIB_RE = /^(fa|fas|far|fab|fal|fad|bi|mdi|glyphicon|icon|icons|ti|ri|la|las|lar|lab|octicon|ion|bx|bxs|bxl|uil|codicon|lucide|feather)-(.+)$/;\n"
      + "var ICON_MOD_RE = /^(\\d*x[sl]|\\d+x|\\d+px|lg|sm|md|xs|xl|fw|li|ul|spin|pulse|border|inverse|stack|stack-\\dx|pull-(left|right)|solid|regular|light|thin|duotone|brands|sharp|dark|inactive|flip-.*|rotate-.*|beat|beat-fade|bounce|fade|shake|spin-pulse|spin-reverse|fixed-width|size-.*|button|btn|wrapper|wrap|container|small|large|medium|left|right|only|text|label|link|primary|secondary)$/;\n"
      + "var ICON_STOP = {icon:1,icons:1,img:1,image:1,sprite:1,svg:1,'default':1,placeholder:1,blank:1,spacer:1,pixel:1,transparent:1,empty:1,'null':1,undefined:1};\n"
      + "function iconHashy(s){ return /(^|[-_.])(?=[0-9a-f]*\\d)[0-9a-f]{6,}(?=$|[-_.])/.test(s); }\n"
      + "function iconSan(s){ return String(s).toLowerCase().replace(/[^a-z0-9._-]+/g,'-').replace(/^[-_.]+|[-_.]+$/g,''); }\n"
      + "function iconSpriteName(h){ if(!h) return null; var k = String(h).lastIndexOf('#'); if(k < 0) return null; var n = iconSan(h.substring(k+1)).replace(/^(icons?|i|svg|ico)[-_]/,''); return (n && !ICON_STOP[n] && !iconHashy(n)) ? n : null; }\n"
      + "function iconClassName(tk){ var m = ICON_LIB_RE.exec(String(tk).toLowerCase()); if(!m) return null; var n = iconSan(m[2]); return (n && !ICON_MOD_RE.test(n) && !ICON_STOP[n] && !iconHashy(n)) ? n : null; }\n"
      + "function iconImgName(src){\n"
      + "  if(!src || /^\\s*data:/i.test(src)) return null;\n"
      + "  var s = String(src).split(/[?#]/)[0]; s = s.substring(s.lastIndexOf('/')+1); try{ s = decodeURIComponent(s); }catch(e){}\n"
      + "  s = s.toLowerCase().replace(/\\.[a-z0-9]{2,5}$/,'').replace(/@\\d+x$/,'');\n"
      + "  var parts = s.split(/[._-]+/), keep = [];\n"
      + "  for(var i = 0; i < parts.length; i++){ var p = parts[i]; if(p && !(p.length >= 6 && /^[0-9a-f]+$/.test(p) && /\\d/.test(p))) keep.push(p); }\n"
      + "  var n = iconSan(keep.join('-')); return (n && !ICON_STOP[n]) ? n : null;\n"
      + "}\n"
      + "function iconPathHash(d){\n"
      + "  if(!d || d.length < 10) return null;\n"
      + "  var s = String(d).substring(0, 4000).replace(/-?(?:\\d+\\.?\\d*|\\.\\d+)(?:e[-+]?\\d+)?/gi, function(m){ var v = Math.round(parseFloat(m) * 10) / 10; if(v === 0) v = 0; return ' ' + v.toFixed(1) + ' '; }).replace(/[\\s,]+/g,' ').trim();\n"
      + "  var h = 0x811c9dc5; for(var i = 0; i < s.length; i++){ h ^= s.charCodeAt(i); h = Math.imul(h, 0x01000193) >>> 0; }\n"
      + "  return ('0000000' + h.toString(16)).slice(-8);\n"
      + "}\n"
      + "function getIconSig(el){\n"
      + "  if(!el || !el.getAttribute) return null;\n"
      + "  if(el.querySelectorAll && el.querySelectorAll('a,button,input,select,textarea,[role=\"button\"],[role=\"link\"]').length > 1) return null;\n"
      + "  var nodes = [el], q = el.querySelectorAll ? el.querySelectorAll('use,i,span,svg,img,image,path') : [];\n"
      + "  for(var i = 0; i < q.length && nodes.length < 25; i++){ var d = 0, p = q[i]; while(p && p !== el && d < 4){ p = p.parentNode; d++; } if(p === el && d <= 3) nodes.push(q[i]); }\n"
      + "  var sp = [], ic = [], im = [], ph = null;\n"
      + "  function add(arr, v){ if(v && arr.indexOf(v) === -1) arr.push(v); }\n"
      + "  for(var j = 0; j < nodes.length; j++){\n"
      + "    var n = nodes[j], tg = n.tagName ? String(n.tagName).toLowerCase() : '';\n"
      + "    var lh = a(n,'href') || a(n,'xlink:href') || (n.getAttributeNS ? n.getAttributeNS('http://www.w3.org/1999/xlink','href') : null);\n"
      + "    if(tg === 'use') add(sp, iconSpriteName(lh));\n"
      + "    else if(tg === 'image') add(im, iconImgName(lh));\n"
      + "    else if(tg === 'img') add(im, iconImgName(a(n,'src')));\n"
      + "    else if(tg === 'path'){ if(ph === null) ph = iconPathHash(a(n,'d')); }\n"
      + "    if(n === el || tg === 'i' || tg === 'span' || tg === 'svg'){\n"
      + "      var cn = a(n,'class'); if(cn){ var tks = String(cn).trim().split(/\\s+/); for(var k = 0; k < tks.length; k++) add(ic, iconClassName(tks[k])); }\n"
      + "    }\n"
      + "  }\n"
      + "  var out = [];\n"
      + "  function put(pfx, arr){ for(var x = 0; x < arr.length && out.length < 6; x++){ var t = (pfx + arr[x]).substring(0, 60); if(out.indexOf(t) === -1) out.push(t); } }\n"
      + "  put('sprite:', sp); put('iconcls:', ic); put('img:', im); if(ph) put('svgpath:', [ph]);\n"
      + "  return out.length ? out.join(' ') : null;\n"
      + "}\n"
      + "function enrichDomMeta(el, txt, accName){\n"
      + "  var tagU = el && el.tagName ? el.tagName.toUpperCase() : '';\n"
      + "  if(tagU === 'SVG' && !accName){ var ti = el.querySelector ? el.querySelector('title') : null; if(ti) accName = clean(ti.textContent, 80); }\n"
      + "  var altVal = a(el,'alt'), hrefVal = a(el,'href');\n"
      + "  var roleL = a(el,'role') ? a(el,'role').trim().toLowerCase() : '';\n"
      + "  if((tagU==='A'||tagU==='BUTTON'||tagU==='LABEL'||tagU==='SUMMARY'||roleL==='button'||roleL==='link') && el.querySelector){\n"
      + "    if(!altVal){ var cImg = el.querySelector('img[alt]'); if(cImg){ var ca = a(cImg,'alt'); if(ca && ca.trim()) altVal = clean(ca, 100); } }\n"
      + "    if(!accName){ if(altVal){ accName = altVal; } else { var cSem = el.querySelector('svg title, [aria-label], [title]'); if(cSem){ accName = clean(cSem.tagName && cSem.tagName.toUpperCase() === 'TITLE' ? cSem.textContent : (a(cSem,'aria-label') || a(cSem,'title') || ''), 100); } } }\n"
      + "  } else if((tagU==='IMG'||tagU==='SVG'||tagU==='SPAN'||tagU==='I'||tagU==='B'||tagU==='STRONG'||tagU==='EM') && el.parentElement){\n"
      + "    var anc = (el.parentElement.tagName==='A') ? el.parentElement : ((el.parentElement.parentElement && el.parentElement.parentElement.tagName==='A') ? el.parentElement.parentElement : null);\n"
      + "    if(anc && (!anc.querySelectorAll || anc.querySelectorAll('a,button,input,select,textarea').length <= 1)){\n"
      + "      if(!hrefVal) hrefVal = a(anc,'href');\n"
      + "      if(!txt && !accName && a(anc,'aria-label')) accName = clean(a(anc,'aria-label'), 100);\n"
      + "    }\n"
      + "  }\n"
      + "  var frm = el.form || (el.closest ? el.closest('form') : null);\n"
      + "  var formId = frm ? ((frm.id && frm.id.trim()) ? frm.id.trim().toLowerCase() : (a(frm,'name') ? a(frm,'name').trim().toLowerCase() : null)) : null;\n"
      + "  var iconSig = null; if(!(txt && String(txt).trim())){ try{ iconSig = getIconSig(el); }catch(e){ iconSig = null; } }\n"
      + "  return { alt: altVal, href: hrefVal, accName: accName, formId: formId, rareCls: getRareClasses(el, txt, accName), iconSig: iconSig };\n"
      + "}\n"
      + "function collectCustomDataAttrs(el){\n"
      + "  var allv = '', at = el.attributes, dm = {};\n"
      + "  for(var k = 0; k < at.length; k++){\n"
      + "    var av = at[k].value; if(av) allv += ' ' + av;\n"
      + "    var an = at[k].name;\n"
      + "    if(an.indexOf('data-') === 0 && an.indexOf('data-ellithium-') !== 0 && an !== 'data-testid' && an !== 'data-test' && an !== 'data-cy' && an !== 'data-qa' && av && av.trim()) dm[an] = av;\n"
      + "  }\n"
      + "  return { allv: allv, dm: dm };\n"
      + "}\n"
      + "var __HM = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;\n"
      + "function headingAmongPrev(node){\n"
      + "  var sib = node.previousElementSibling, seen = 0;\n"
      + "  while(sib && seen++ < 6){\n"
      + "    var h = null;\n"
      + "    if(/^H[1-6]$/.test(sib.tagName) || a(sib,'role') === 'heading') h = sib;\n"
      + "    else if(sib.querySelector){ try { h = sib.querySelector('h1,h2,h3,h4,h5,h6,[role=heading]'); } catch(e){ h = null; } }\n"
      + "    if(h){ var t = clean(h.innerText || h.textContent || '', 60); if(t) return t; }\n"
      + "    sib = sib.previousElementSibling;\n"
      + "  }\n"
      + "  return null;\n"
      + "}\n"
      + "function getNearestHeading(el){\n"
      + "  var cur = el, hops = 0, chain = [];\n"
      + "  var found = null;\n"
      + "  while(cur && cur !== document.body && cur !== document.documentElement && hops++ < 8){\n"
      + "    if(__HM && __HM.has(cur)){ found = __HM.get(cur); break; }\n"
      + "    chain.push(cur);\n"
      + "    var h = headingAmongPrev(cur);\n"
      + "    if(h){ found = h; break; }\n"
      + "    cur = upEl(cur);\n"
      + "  }\n"
      + "  if(__HM){ for(var ci = 0; ci < chain.length; ci++) __HM.set(chain[ci], found); }\n"
      + "  return found;\n"
      + "}\n"
      + "function getAncestorLabel(el){\n"
      + "  var cur = upEl(el), hops = 0;\n"
      + "  while(cur && cur !== document.body && cur !== document.documentElement && hops++ < 8){\n"
      + "    var al = a(cur,'aria-label');\n"
      + "    if(al && al.trim()) return clean(al, 60);\n"
      + "    var lb = a(cur,'aria-labelledby');\n"
      + "    if(lb){ var lr = (cur.getRootNode && cur.getRootNode().getElementById) ? cur.getRootNode() : document; var le = lr.getElementById(lb.trim().split(/\\s+/)[0]); if(le){ var lt = clean(le.innerText || le.textContent || '', 60); if(lt) return lt; } }\n"
      + "    if(cur.tagName === 'FIELDSET'){ var lg = cur.querySelector('legend'); if(lg){ var gt = clean(lg.innerText || lg.textContent || '', 60); if(gt) return gt; } }\n"
      + "    cur = upEl(cur);\n"
      + "  }\n"
      + "  return null;\n"
      + "}\n"
      + "function collectAttrBag(el){\n"
      + "  var at = el.attributes, m = {}, n = 0;\n"
      + "  for(var k = 0; k < at.length && n < 16; k++){\n"
      + "    var an = at[k].name.toLowerCase(), av = at[k].value;\n"
      + "    if(!av || !av.trim() || av.length > 100) continue;\n"
      + "    if(an === 'class' || an === 'style' || an === 'href' || an === 'src' || an === 'srcset' || an.indexOf('data-ellithium-') === 0) continue;\n"
      + "    m[an] = av.trim(); n++;\n"
      + "  }\n"
      + "  return m;\n"
      + "}\n"
      + "function cleanGridTok(s, max){\n"
      + "  if(!s) return null;\n"
      + "  var t = String(s).replace(/\\s+/g,' ').trim();\n"
      + "  if(!t) return null;\n"
      + "  return t.length > max ? t.substring(0, max) : t;\n"
      + "}\n"
      + "function getGridMeta(el){\n"
      + "  if(!el || !el.closest) return { colHeader: null, colIndex: -1, rowKey: null };\n"
      + "  var cell = el.closest('[role=\"gridcell\"],[role=\"cell\"],td,th,[role=\"columnheader\"]');\n"
      + "  if(!cell) return { colHeader: null, colIndex: -1, rowKey: null };\n"
      + "  var row = cell.closest('[role=\"row\"],tr');\n"
      + "  var colIdx = -1;\n"
      + "  var ac = a(cell, 'aria-colindex');\n"
      + "  if(ac && /^\\d+$/.test(ac.trim())) colIdx = parseInt(ac.trim(), 10);\n"
      + "  if(colIdx <= 0 && row){\n"
      + "    var idx = 0, ch = row.children || [];\n"
      + "    for(var i = 0; i < ch.length; i++){\n"
      + "      var c = ch[i], ct = c.tagName ? c.tagName.toUpperCase() : '', cr = (a(c,'role') || '').trim().toLowerCase();\n"
      + "      if(ct==='TD' || ct==='TH' || cr==='gridcell' || cr==='cell' || cr==='columnheader' || cr==='rowheader'){\n"
      + "        if(c === cell){ colIdx = idx + 1; break; }\n"
      + "        var sp = parseInt(a(c,'colspan') || '1', 10);\n"
      + "        idx += (isNaN(sp) || sp < 1) ? 1 : sp;\n"
      + "      }\n"
      + "    }\n"
      + "  }\n"
      + "  var cellRole = (a(cell,'role') || '').trim().toLowerCase();\n"
      + "  var isColHdr = (cellRole === 'columnheader' || (cell.tagName && cell.tagName.toUpperCase() === 'TH' && cell.closest('thead')));\n"
      + "  var colHeader = null;\n"
      + "  if(isColHdr){\n"
      + "    colHeader = cleanGridTok((cell.innerText || cell.textContent || a(cell,'aria-label') || a(cell,'title') || a(cell,'data-id')), 80);\n"
      + "  }\n"
      + "  if(!colHeader){\n"
      + "    var hdrIds = a(cell, 'headers');\n"
      + "    if(hdrIds){\n"
      + "      var hparts = hdrIds.trim().split(/\\s+/), htxt = [];\n"
      + "      for(var hi = 0; hi < hparts.length; hi++){\n"
      + "        var he = document.getElementById(hparts[hi]);\n"
      + "        if(he){ var ht = cleanGridTok(he.innerText || he.textContent, 60); if(ht) htxt.push(ht); }\n"
      + "      }\n"
      + "      if(htxt.length) colHeader = cleanGridTok(htxt.join(' '), 80);\n"
      + "    }\n"
      + "  }\n"
      + "  var grid = (row || cell).closest('[role=\"grid\"],[role=\"treegrid\"],[role=\"table\"],table');\n"
      + "  if(!colHeader && grid && colIdx > 0){\n"
      + "    var allHdrs = grid.querySelectorAll ? grid.querySelectorAll('[role=\"columnheader\"],thead tr:last-child th,tr:first-child th') : [];\n"
      + "    var hdrs = [];\n"
      + "    for(var j = 0; j < allHdrs.length; j++){\n"
      + "      var hj = allHdrs[j];\n"
      + "      if(hj.closest && hj.closest('[role=\"grid\"],[role=\"treegrid\"],[role=\"table\"],table') !== grid) continue;\n"
      + "      var hcs = window.getComputedStyle ? getComputedStyle(hj) : null;\n"
      + "      if(hcs && hcs.display === 'none') continue;\n"
      + "      var hac = a(hj, 'aria-colindex');\n"
      + "      if(hac && /^\\d+$/.test(hac.trim()) && parseInt(hac.trim(), 10) === colIdx){\n"
      + "        colHeader = cleanGridTok((hj.innerText || hj.textContent || a(hj,'aria-label') || a(hj,'title') || a(hj,'data-id')), 80);\n"
      + "        break;\n"
      + "      }\n"
      + "      hdrs.push(hj);\n"
      + "    }\n"
      + "    if(!colHeader && colIdx <= hdrs.length){\n"
      + "      var th0 = hdrs[colIdx - 1];\n"
      + "      colHeader = cleanGridTok((th0.innerText || th0.textContent || a(th0,'aria-label') || a(th0,'title') || a(th0,'data-id')), 80);\n"
      + "    }\n"
      + "  }\n"
      + "  var rowKey = null;\n"
      + "  if(row && !isColHdr){\n"
      + "    var rowAttrId = a(row,'data-row-id') || a(row,'data-row-key') || a(row,'data-key') || a(row,'data-id');\n"
      + "    if(rowAttrId && rowAttrId.trim()) rowKey = cleanGridTok(rowAttrId, 80);\n"
      + "    else if(row.id && isStableId(row.id)) rowKey = cleanGridTok(row.id, 80);\n"
      + "    var cellTexts = [], rch = row.children || [];\n"
      + "    for(var rci = 0; rci < rch.length && cellTexts.length < 2; rci++){\n"
      + "      var rc = rch[rci], rct = rc.tagName ? rc.tagName.toUpperCase() : '', rcr = (a(rc,'role') || '').trim().toLowerCase();\n"
      + "      if(!(rct==='TD' || rct==='TH' || rcr==='gridcell' || rcr==='cell' || rcr==='rowheader')) continue;\n"
      + "      var rt = cleanGridTok(rc.innerText || rc.textContent, 55);\n"
      + "      if(!rt) continue;\n"
      + "      if(cellTexts.length === 0){\n"
      + "        cellTexts.push(rt);\n"
      + "        if(!/^\\d+$/.test(rt) && rt.length >= 2) break;\n"
      + "      } else if(rt !== cellTexts[0]){\n"
      + "        cellTexts.push(rt);\n"
      + "      }\n"
      + "    }\n"
      + "    if(cellTexts.length){\n"
      + "      var joinedCells = cleanGridTok(cellTexts.join(' | '), 100);\n"
      + "      rowKey = rowKey ? cleanGridTok(rowKey + ' | ' + joinedCells, 100) : joinedCells;\n"
      + "    } else if(!rowKey){\n"
      + "      var ar = a(row, 'aria-rowindex');\n"
      + "      if(ar && ar.trim()) rowKey = 'row:' + ar.trim();\n"
      + "    }\n"
      + "  }\n"
      + "  return { colHeader: colHeader, colIndex: colIdx, rowKey: rowKey };\n"
      + "}\n"
      // Structural signature (one nested 'struct' value; no scorer reads unknown keys): own text (direct text nodes only), element
      // child count, DOM depth, interactive descendants, the parent's child-tag skeleton, explicit label text (label[for] /
      // aria-labelledby), and size-normalised geometry (document / viewport / landmark ratios, never raw pixels).
      + "var __S_DOC = null, __S_IA = null;\n"
      + "var __S_IA_SEL = 'a,button,input,select,textarea,summary,[role=\"button\"],[role=\"link\"],[role=\"checkbox\"],[role=\"radio\"],[role=\"switch\"],[role=\"tab\"],[role=\"menuitem\"],[onclick]';\n"
      + "function __sRound(v){ return Math.round(v * 10000) / 10000; }\n"
      + "function __sDoc(){ if(__S_DOC) return __S_DOC; var de = document.documentElement || {}, bd = document.body || {};\n"
      + "  var vw = Math.max(1, window.innerWidth || de.clientWidth || 1), vh = Math.max(1, window.innerHeight || de.clientHeight || 1);\n"
      + "  __S_DOC = { vw: vw, vh: vh, dw: Math.max(vw, de.scrollWidth || 0, bd.scrollWidth || 0), dh: Math.max(vh, de.scrollHeight || 0, bd.scrollHeight || 0),\n"
      + "    sx: window.scrollX || window.pageXOffset || 0, sy: window.scrollY || window.pageYOffset || 0 }; return __S_DOC; }\n"
      + "function __sIaCount(el){\n"
      + "  if(__S_IA === null){ __S_IA = typeof Map !== 'undefined' ? new Map() : null;\n"
      + "    if(__S_IA){ var all = document.querySelectorAll(__S_IA_SEL); for(var i = 0; i < all.length; i++){ var p = all[i].parentElement, h = 0;\n"
      + "      while(p && h++ < 60){ __S_IA.set(p, (__S_IA.get(p) || 0) + 1); p = p.parentElement; } } } }\n"
      + "  var rn = el.getRootNode ? el.getRootNode() : document;\n"
      + "  if(__S_IA && rn === document) return __S_IA.get(el) || 0;\n"
      + "  try { return el.querySelectorAll ? el.querySelectorAll(__S_IA_SEL).length : 0; } catch(e){ return 0; }\n"
      + "}\n"
      + "function __sLabel(el){ var t = [];\n"
      + "  try { var lb = a(el, 'aria-labelledby'); if(lb){ var ps = lb.trim().split(/\\s+/); var rn = el.getRootNode ? el.getRootNode() : document;\n"
      + "      for(var i = 0; i < ps.length && i < 4; i++){ var x = (rn && rn.getElementById) ? rn.getElementById(ps[i]) : null; if(!x) x = document.getElementById(ps[i]); if(x) t.push(clean(x.textContent, 80)); } }\n"
      + "    if(el.labels && el.labels.length){ for(var j = 0; j < el.labels.length && j < 3; j++) t.push(clean(el.labels[j].textContent, 80)); }\n"
      + "  } catch(e){}\n"
      + "  return clean(t.join(' '), 120);\n"
      + "}\n"
      + "function structSig(el){ var o = {};\n"
      + "  try {\n"
      + "    var own = ''; for(var n = el.firstChild; n; n = n.nextSibling){ if(n.nodeType === 3) own += ' ' + n.nodeValue; }\n"
      + "    o.own = clean(own, 120);\n"
      + "    o.cc = el.children ? el.children.length : 0;\n"
      + "    var d = 0, q = el; while(q && d < 200){ q = upEl(q); if(q) d++; } o.dep = d;\n"
      + "    o.ia = Math.min(99, __sIaCount(el));\n"
      + "    var par = el.parentElement, sk = [];\n"
      + "    if(par && par.children){ for(var k = 0; k < par.children.length && k < 24; k++) sk.push(par.children[k].tagName.toLowerCase()); }\n"
      + "    o.sk = sk.join(',');\n"
      + "    o.lbl = __sLabel(el);\n"
      + "    if (__axReadonly(el)) o.ro = 1;\n"
      + "    if (el.isContentEditable === true && !(el.hasAttribute && el.hasAttribute('contenteditable'))) o.ce = 1;\n"
      + "    if (__axDisabled(el)) o.dis = 1;\n"
      // the shared accessibility computation (AccessibilityTreeExtractor.AX_CORE_JS): computed role, accessible name, live states
      + "    var axr = __axRole(el); if (axr) o.axr = axr;\n"
      + "    var axn = __axName(el, axr); if (axn) o.axn = axn;\n"
      + "    var axs = __axStates(el); if (axs) o.axs = axs;\n"
      + "    var sx = el.tagName === 'SELECT' ? el : null;\n"
      + "    if (!sx && el.getElementsByTagName) { var ins = el.getElementsByTagName('select'); o.isel = Math.min(9, ins.length); if (ins.length === 1) sx = ins[0]; }\n"
      + "    if (sx && sx.options) { var ot = [], ov = [];\n"
      + "      for (var oi = 0; oi < sx.options.length && oi < 80; oi++) { ot.push(clean(sx.options[oi].text, 80)); ov.push(clean(sx.options[oi].value, 80)); }\n"
      + "      o.opts = ot.join('\\n'); o.optv = ov.join('\\n'); }\n"
      + "    var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;\n"
      + "    if(r && (r.width > 0 || r.height > 0)){ var D = __sDoc();\n"
      + "      o.gx = __sRound((r.left + D.sx) / D.dw); o.gy = __sRound((r.top + D.sy) / D.dh);\n"
      + "      o.gw = __sRound(r.width / D.vw); o.gh = __sRound(r.height / D.vh);\n"
      + "      var lm = el.closest ? el.closest('header,nav,main,aside,footer,[role=\"banner\"],[role=\"navigation\"],[role=\"main\"],[role=\"complementary\"],[role=\"contentinfo\"]') : null;\n"
      + "      if(lm && lm !== el){ var lr = lm.getBoundingClientRect(); if(lr.width > 0 && lr.height > 0){ o.lx = __sRound((r.left - lr.left) / lr.width); o.ly = __sRound((r.top - lr.top) / lr.height); } }\n"
      + "    }\n"
      + "  } catch(e){}\n"
      + "  return o;\n"
      + "}\n";

    /**
     * Single-Shot V8 DOM Harvester.
     * arguments[0] = String actionCategory ("CLICK", "TYPE", "SELECT", "CHECK", "READ", "WAIT", "ANY")
     * arguments[1] = Integer hardLimit (e.g. 800 for ANY/READ, 350 for interactive)
     */
    private static final String HARVEST_SCRIPT =
        "var cat = (arguments[0] || 'ANY').toUpperCase();\n"
      + "var limit = arguments[1] || (cat === 'ANY' || cat === 'READ' ? 800 : 350);\n"
      + "var INTERACTIVE_SEL = 'a,button,input,select,textarea,summary,label,[role=\"button\"],[role=\"link\"],[role=\"menuitem\"],[role=\"menuitemcheckbox\"],[role=\"menuitemradio\"],[role=\"treeitem\"],[role=\"tab\"],[role=\"checkbox\"],[role=\"radio\"],[role=\"switch\"],[role=\"option\"],[aria-haspopup],[aria-expanded],[onclick],[tabindex],[data-testid],[data-test],[data-cy],[data-qa]';\n"
      + "var TYPE_SEL = 'input:not([type=\"hidden\"]):not([type=\"submit\"]):not([type=\"button\"]):not([type=\"checkbox\"]):not([type=\"radio\"]):not([type=\"reset\"]):not([type=\"image\"]),textarea,[contenteditable=\"true\"],[role=\"textbox\"],[role=\"searchbox\"],[role=\"combobox\"],[role=\"gridcell\"],[role=\"cell\"]';\n"
      + "var SELECT_SEL = 'select,[role=\"combobox\"],[role=\"listbox\"],[role=\"option\"],[role=\"menuitem\"],[aria-haspopup],[aria-expanded],label,summary';\n"
      + "var CHECK_SEL = 'input[type=\"checkbox\"],input[type=\"radio\"],[role=\"checkbox\"],[role=\"radio\"],[role=\"switch\"],label';\n"
      + "var SKIP_TAGS = {SCRIPT:1,STYLE:1,NOSCRIPT:1,META:1,LINK:1,HEAD:1,HTML:1,BODY:1,BR:1,HR:1,PATH:1,DEFS:1,CLIPPATH:1};\n"
      + "var INLINE_WRAPPERS = {SPAN:1,I:1,B:1,STRONG:1,EM:1,SMALL:1,SVG:1,IMG:1,P:1,ICON:1};\n"
      + SHARED_DOM_HELPERS_JS

      // Multi-Root Collection: Discovers nested shadow roots via BFS without starving Light DOM
      // the document's shadow-root list is the same for every collectNodes call of one (synchronous) script: found once
      + "var __DOC_ROOTS = null;\n"
      + "function shadowRootsOf(root){\n"
      + "  if(root === document && __DOC_ROOTS !== null) return __DOC_ROOTS;\n"
      + "  var roots = [root];\n"
      + "  try {\n"
      + "    for(var qi = 0; qi < roots.length; qi++){\n"
      + "      var curR = roots[qi];\n"
      + "      var allWithShadow = curR.querySelectorAll ? curR.querySelectorAll('*') : [];\n"
      + "      for(var k = 0; k < allWithShadow.length; k++){\n"
      + "        if(allWithShadow[k].shadowRoot) roots.push(allWithShadow[k].shadowRoot);\n"
      + "      }\n"
      + "    }\n"
      + "  } catch(e) {}\n"
      + "  if(root === document) __DOC_ROOTS = roots;\n"
      + "  return roots;\n"
      + "}\n"
      + "function collectNodes(root, sel, out, max){\n"
      + "  if(!root) return;\n"
      + "  var roots = shadowRootsOf(root);\n"
      + "  var shadowBudget = roots.length > 1 ? Math.floor(max * 0.35) : 0;\n"
      + "  for(var r = 1; r < roots.length && out.length < shadowBudget; r++){\n"
      + "    try {\n"
      + "      var sm = roots[r].querySelectorAll ? roots[r].querySelectorAll(sel) : [];\n"
      + "      for(var m = 0; m < sm.length && out.length < shadowBudget; m++){\n"
      + "        out.push(sm[m]);\n"
      + "      }\n"
      + "    } catch(e) {}\n"
      + "  }\n"
      + "  try {\n"
      + "    var lightMatches = roots[0].querySelectorAll ? roots[0].querySelectorAll(sel) : [];\n"
      + "    for(var lm = 0; lm < lightMatches.length && out.length < max; lm++){\n"
      + "      out.push(lightMatches[lm]);\n"
      + "    }\n"
      + "  } catch(e) {}\n"
      + "}\n"

      + "var rawNodes = [];\n"
      + "var rawCap = Math.min(2400, limit * 3);\n"
      + "if(cat === 'CLICK'){\n"
      + "  collectNodes(document, INTERACTIVE_SEL, rawNodes, Math.min(rawCap, Math.max(limit, Math.floor(rawCap * 0.70))));\n"
      + "  collectNodes(document, 'label,td,th,summary,[role=\"gridcell\"],[role=\"cell\"],[role=\"row\"],svg,span,div[class],li,img', rawNodes, rawCap);\n"
      + "} else if(cat === 'TYPE' || cat === 'SELECT' || cat === 'CHECK') {\n"
      + "  var sel = (cat === 'TYPE') ? TYPE_SEL : (cat === 'SELECT') ? SELECT_SEL : CHECK_SEL;\n"
      + "  collectNodes(document, sel, rawNodes, rawCap);\n"
      + "  if(cat === 'TYPE'){ collectNodes(document, 'label[for],label', rawNodes, Math.min(rawCap, rawNodes.length + 120)); }\n"
      + "} else {\n"
      + "  collectNodes(document, INTERACTIVE_SEL, rawNodes, Math.min(rawCap, Math.floor(rawCap * 0.65)));\n"
      + "  collectNodes(document, 'h1,h2,h3,h4,h5,h6,img,svg,span,div[class],li,p,td,th,[role]', rawNodes, Math.min(rawCap, Math.floor(rawCap * 0.90)));\n"
      + "  if(rawNodes.length < rawCap){ collectNodes(document, '*', rawNodes, rawCap); }\n"
      + "}\n"

      + "function vonPriority(el, tagU){\n"
      + "  if(tagU==='A'||tagU==='BUTTON'||tagU==='INPUT'||tagU==='SELECT'||tagU==='TEXTAREA') return 4;\n"
      + "  var rl=(a(el,'role')||'').trim().toLowerCase();\n"
      + "  var tb=a(el,'tabindex');\n"
      + "  if(tagU==='SUMMARY'||tagU==='LABEL'||rl==='button'||rl==='link'||rl==='textbox'||rl==='searchbox'||rl==='combobox'||rl==='menuitem'||rl==='tab'||rl==='checkbox'||rl==='radio'||rl==='switch'||rl==='option'||(a(el,'onclick'))||(tb!==null&&tb!=='-1')) return 3;\n"
      + "  if(tagU==='SVG'||tagU==='IMG'||tagU==='H1'||tagU==='H2'||tagU==='H3'||tagU==='H4'||tagU==='H5'||tagU==='H6'||tagU==='TD'||tagU==='TH') return 2;\n"
      + "  return 1;\n"
      + "}\n"

      + "var cands = [], seen = typeof Set !== 'undefined' ? new Set() : null;\n"
      + "var elToCandIdx = typeof Map !== 'undefined' ? new Map() : null;\n"
      + "var shouldCanon = (cat === 'CLICK' || cat === 'CHECK');\n"

      + "for(var i = 0; i < rawNodes.length && cands.length < rawCap; i++){\n"
      + "  var el = rawNodes[i];\n"
      + "  var tagU = el && el.tagName ? el.tagName.toUpperCase() : '';\n"
      + "  if(!el || !tagU || SKIP_TAGS[tagU]) continue;\n"

      + "  if(cat === 'TYPE' && tagU === 'LABEL'){\n"
      + "    var lblFor = a(el,'for');\n"
      + "    var forEl = lblFor ? document.getElementById(lblFor) : null;\n"
      + "    var wrapCtrls = el.querySelectorAll ? el.querySelectorAll('input:not([type=\"hidden\"]),textarea,select') : [];\n"
      + "    if(!(forEl && (forEl.tagName==='INPUT'||forEl.tagName==='TEXTAREA'||forEl.tagName==='SELECT')) && wrapCtrls.length !== 1) continue;\n"
      + "  }\n"

      + "  var ownTestId = a(el,'data-testid') || a(el,'data-test') || a(el,'data-cy') || a(el,'data-qa');\n"
      + "  var ownId = el.id ? el.id.trim() : '';\n"
      + "  var hasStrictId = !!(ownTestId || (ownId && isStableId(ownId)) || a(el,'name'));\n"
      + "  var strictKey = ownTestId || (hasStrictId ? (ownId || a(el,'name')) : '');\n"
      + "  var hasOwnIdentity = !!(hasStrictId || (a(el,'aria-label') && a(el,'aria-label').trim()));\n"
      + "  if(shouldCanon && INLINE_WRAPPERS[tagU] && !hasOwnIdentity && el.closest){\n"
      + "    var host = el.closest('a,button,input,select,textarea,[role=\"button\"],[role=\"link\"],[onclick]');\n"
      + "    if(host) { el = host; tagU = el && el.tagName ? el.tagName.toUpperCase() : '';\n"
      + "      ownTestId = a(el,'data-testid') || a(el,'data-test') || a(el,'data-cy') || a(el,'data-qa');\n"
      + "      ownId = el.id ? el.id.trim() : '';\n"
      + "      hasStrictId = !!(ownTestId || (ownId && isStableId(ownId)) || a(el,'name'));\n"
      + "      strictKey = ownTestId || (hasStrictId ? (ownId || a(el,'name')) : ''); }\n"
      + "  }\n"
      + "  if(seen){ if(seen.has(el)) continue; seen.add(el); }\n"

      + "  try{\n"
      + "    var cs = window.getComputedStyle ? getComputedStyle(el) : null;\n"
      + "    if(cs && (cs.display === 'none' || cs.visibility === 'hidden')) continue;\n"
      + "    var r = el.getBoundingClientRect();\n"
      + "    var hasBox = (r.width > 0 || r.height > 0 || (el.getClientRects && el.getClientRects().length > 0));\n"
      + "    var visible = !!((el.offsetParent !== null || (cs && cs.position === 'fixed') || tagU === 'SVG') && hasBox);\n"
      + "    var txt = clean(el.innerText || el.textContent || '', 240);\n"
      + "    var meta = enrichDomMeta(el, txt, getAccName(el));\n"
      + "    if((tagU === 'DIV' || tagU === 'SECTION') && !a(el,'id') && !a(el,'role') && !a(el,'data-testid') && !a(el,'onclick') && (!txt || txt.length > 150) && !meta.accName && !(meta.rareCls && el.children && el.children.length <= 2)) continue;\n"
      + "    var ci = cands.length;\n"
      + "    cands.push({\n"
      + "      el: el, tagU: tagU, pri: vonPriority(el, tagU),\n"
      + "      visible: visible, rect: { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height },\n"
      + "      hasStrictId: hasStrictId, strictKey: strictKey, mergedInto: -1,\n"
      + "      txt: txt, meta: meta, aria: a(el,'aria-label'), title: a(el,'title'), ph: a(el,'placeholder')\n"
      + "    });\n"
      + "    if(elToCandIdx) elToCandIdx.set(el, ci);\n"
      + "  } catch(e){}\n"
      + "}\n"

      + "function findRootCand(idx){ while(cands[idx].mergedInto >= 0) idx = cands[idx].mergedInto; return idx; }\n"
      + "function foldVonAttrs(dst, src){\n"
      + "  dst.mergedCls = ((dst.mergedCls || '') + ' ' + (a(src.el,'class') || '') + ' ' + (src.mergedCls || '')).replace(/\\s+/g, ' ').trim();\n"
      + "  dst.mergedAttrs = dst.mergedAttrs || {};\n"
      + "  var sbag = collectAttrBag(src.el); for(var sk in sbag){ if(!(sk in dst.mergedAttrs)) dst.mergedAttrs[sk] = sbag[sk]; }\n"
      + "  if(src.mergedAttrs){ for(var sk2 in src.mergedAttrs){ if(!(sk2 in dst.mergedAttrs)) dst.mergedAttrs[sk2] = src.mergedAttrs[sk2]; } }\n"
      + "  if(!dst.txt && src.txt) dst.txt = src.txt;\n"
      + "  if(!dst.meta.href && src.meta.href) dst.meta.href = src.meta.href;\n"
      + "  if(!dst.meta.alt && src.meta.alt) dst.meta.alt = src.meta.alt;\n"
      + "  if(!dst.meta.accName && src.meta.accName) dst.meta.accName = src.meta.accName;\n"
      + "  if(!dst.aria && src.aria) dst.aria = src.aria;\n"
      + "  if(!dst.title && src.title) dst.title = src.title;\n"
      + "  if(!dst.ph && src.ph) dst.ph = src.ph;\n"
      + "  if(!dst.meta.rareCls && src.meta.rareCls) dst.meta.rareCls = src.meta.rareCls;\n"
      + "  if(!dst.meta.iconSig && src.meta.iconSig && !dst.txt) dst.meta.iconSig = src.meta.iconSig;\n"
      + "}\n"
      + "if(elToCandIdx){\n"
      + "  for(var vi = 0; vi < cands.length; vi++){\n"
      + "    var cr = findRootCand(vi);\n"
      + "    var c = cands[cr];\n"
      + "    if(!c.visible || c.rect.width < 2 || c.rect.height < 2) continue;\n"
      + "    var pCur = c.el.parentElement, hops = 0;\n"
      + "    while(pCur && hops++ < 6){\n"
      + "      var aRaw = elToCandIdx.get(pCur);\n"
      + "      if(aRaw !== undefined){\n"
      + "        var ar = findRootCand(aRaw);\n"
      + "        if(ar !== cr){\n"
      + "          var anc = cands[ar];\n"
      + "          if(anc.visible && anc.rect.width >= 2 && anc.rect.height >= 2){\n"
      + "            var isFormCtrlA = (anc.tagU==='INPUT'||anc.tagU==='TEXTAREA'||anc.tagU==='SELECT');\n"
      + "            var isFormCtrlC = (c.tagU==='INPUT'||c.tagU==='TEXTAREA'||c.tagU==='SELECT');\n"
      + "            var labelControlPair = (anc.tagU==='LABEL' && isFormCtrlC) || (c.tagU==='LABEL' && isFormCtrlA);\n"
      + "            var nonClickMedia = (cat !== 'CLICK' && cat !== 'CHECK') && (c.tagU==='SVG' || c.tagU==='IMG');\n"
      + "            if(!labelControlPair && !nonClickMedia\n"
      + "               && !(c.hasStrictId && anc.hasStrictId && c.strictKey !== anc.strictKey)\n"
      + "               && !(c.hasStrictId && !anc.hasStrictId)){\n"
      + "              var ix = Math.max(0, Math.min(c.rect.right, anc.rect.right) - Math.max(c.rect.left, anc.rect.left));\n"
      + "              var iy = Math.max(0, Math.min(c.rect.bottom, anc.rect.bottom) - Math.max(c.rect.top, anc.rect.top));\n"
      + "              var inter = ix * iy, areaC = c.rect.width * c.rect.height, areaA = anc.rect.width * anc.rect.height;\n"
      + "              var union = areaC + areaA - inter;\n"
      + "              var iou = union > 0 ? inter / union : 0;\n"
      + "              var coverC = areaC > 0 ? inter / areaC : 0;\n"
      + "              var sameBox = (iou >= 0.72);\n"
      + "              var tightWrap = (coverC >= 0.85 && areaA <= Math.max(areaC * 2.2, areaC + 500) && anc.rect.height <= 80 && c.rect.height <= 80\n"
      + "                 && (!anc.el.querySelectorAll || anc.el.querySelectorAll('a,button,input,select,textarea,[role=\"button\"],[role=\"link\"]').length <= 1));\n"
      + "              if(sameBox || tightWrap){\n"
      + "                var keepAnc = (anc.pri > c.pri) || (anc.pri === c.pri && !c.hasStrictId);\n"
      + "                if(keepAnc){ foldVonAttrs(anc, c); c.mergedInto = ar; break; }\n"
      + "                else if(!(anc.hasStrictId && !c.hasStrictId)){ foldVonAttrs(c, anc); anc.mergedInto = cr; cr = findRootCand(vi); c = cands[cr]; }\n"
      + "              }\n"
      + "            }\n"
      + "          }\n"
      + "        }\n"
      + "      }\n"
      + "      pCur = pCur.parentElement;\n"
      + "    }\n"
      + "  }\n"
      + "}\n"

      + "var pool = [], out = [];\n"
      + "for(var oi = 0; oi < cands.length && out.length < limit; oi++){\n"
      + "  var item = cands[oi];\n"
      + "  if(item.mergedInto >= 0) continue;\n"
      + "  var el = item.el;\n"
      + "  try{\n"
      + "    var dc = collectCustomDataAttrs(el);\n"
      + "    var gm = getGridMeta(el);\n"
      + "    var p = el.parentElement, pv = el.previousElementSibling, nx = el.nextElementSibling;\n"
      + "    var poolIdx = pool.length; pool.push(el);\n"
      + "    var bagOut = collectAttrBag(el);\n"
      + "    if(item.mergedAttrs){ for(var bk in item.mergedAttrs){ if(!(bk in bagOut)) bagOut[bk] = item.mergedAttrs[bk]; } }\n"
      + "    out.push({\n"
      + "      '_poolIdx': poolIdx,\n"
      + "      'id': a(el,'id'), 'name': a(el,'name'), 'class': a(el,'class'),\n"
      + "      'tag': el.tagName ? el.tagName.toLowerCase() : null,\n"
      + "      'type': a(el,'type'), 'role': a(el,'role'), 'href': item.meta.href,\n"
      + "      'onclick': a(el,'onclick'), 'tabindex': a(el,'tabindex'),\n"
      + "      'alt': item.meta.alt, 'title': item.title, 'value': a(el,'value'),\n"
      + "      'placeholder': item.ph, 'aria-label': item.aria,\n"
      + "      'label': item.meta.accName || a(el,'label'),\n"
      + "      'form-id': item.meta.formId,\n"
      + "      'data-testid': a(el,'data-testid'), 'data-test': a(el,'data-test'),\n"
      + "      'data-cy': a(el,'data-cy'), 'data-qa': a(el,'data-qa'),\n"
      + "      'resource-id': a(el,'resource-id'), 'accessibility-id': a(el,'accessibility-id'),\n"
      + "      'contenteditable': a(el,'contenteditable'), 'content-desc': a(el,'content-desc'),\n"
      + "      'parent-tag': p ? p.tagName.toLowerCase() : null,\n"
      + "      'child-index': p ? Array.prototype.indexOf.call(p.children, el) : -1,\n"
      + "      'prev-sib': pv ? pv.tagName.toLowerCase() : null,\n"
      + "      'next-sib': nx ? nx.tagName.toLowerCase() : null,\n"
      + "      'landmark': getLandmark(el),\n"
      + "      'rare_classes': item.meta.rareCls,\n"
      + "      'icon-sig': item.meta.iconSig,\n"
      + "      'merged-classes': item.mergedCls || null,\n"
      + "      'nearest-heading': getNearestHeading(el),\n"
      + "      'ancestor-label': getAncestorLabel(el),\n"
      + "      'attr-bag': bagOut,\n"
      + "      'neighbor_text': getNeighborText(el, item.txt),\n"
      + "      'idxpath': getIdXPath(el),\n"
      + "      'colHeader': gm.colHeader,\n"
      + "      'colIndex': gm.colIndex,\n"
      + "      'rowKey': gm.rowKey,\n"
      + "      'text': item.txt,\n"
      + "      'allattrs': dc.allv.toLowerCase(),\n"
      + "      'dataAttrs': dc.dm,\n"
      + "      'visible': item.visible,\n"
      + "      'struct': structSig(el)\n"
      + "    });\n"
      + "  } catch(e){}\n"
      + "}\n"
      + "var grp = {};\n"
      + "for(var gi = 0; gi < out.length; gi++){\n"
      + "  var go = out[gi];\n"
      + "  var lab = (go.text || go.value || go['aria-label'] || go.alt || go.title || '').toLowerCase().replace(/\\s+/g, ' ').trim();\n"
      + "  if(!lab || lab.length > 60) continue;\n"
      + "  var gk = lab + '|' + (go.landmark || '');\n"
      + "  (grp[gk] = grp[gk] || []).push(gi);\n"
      + "}\n"
      + "for(var gk2 in grp){\n"
      + "  var gids = grp[gk2];\n"
      + "  if(gids.length < 2) continue;\n"
      + "  gids.sort(function(x, y){\n"
      + "    var pa = pool[out[x]['_poolIdx']], pb = pool[out[y]['_poolIdx']];\n"
      + "    var c = pa.compareDocumentPosition(pb);\n"
      + "    return (c & 4) ? -1 : ((c & 2) ? 1 : 0);\n"
      + "  });\n"
      + "  for(var gj = 0; gj < gids.length; gj++){ out[gids[gj]]['dup-count'] = gids.length; out[gids[gj]]['dup-ordinal'] = gj; }\n"
      + "}\n"
      + "window.__ellithiumPool = pool;\n"
      + "return out;";

    /**
     * The harvest wrapped in a function (its single top-level return and its arguments[0..1] become the function's):
     * when the requested category yields nothing, the same script harvests ANY, exactly as a second call would.
     */
    private static final String HARVEST_WITH_ANY_FALLBACK_SCRIPT =
            "var __harvest = function(){\n" + HARVEST_SCRIPT + "\n};\n"
            + "var __r = __harvest(arguments[0], arguments[1]);\n"
            + "if (!__r || __r.length === 0) { __r = __harvest('ANY', arguments[1]); }\n"
            + "return __r;";

    /** Drivers whose page pool was written during a heal (weakly keyed by the heal's context). */
    private static final java.util.Map<Ellithium.core.ai.context.HealingContext, java.util.Set<Integer>> POOL_WRITTEN_BY_HEAL =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static void markPoolWritten(WebDriver driver) {
        Ellithium.core.ai.context.HealingContext.currentOptional().ifPresent(heal ->
                POOL_WRITTEN_BY_HEAL.computeIfAbsent(heal, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                        .add(System.identityHashCode(driver)));
    }

    /**
     * Harvests up to hardLimit DOM candidates in ONE single V8 round-trip (~15-25ms).
     * Never transfers WebElement handles until the winning index is selected.
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> harvestCandidates(
            WebDriver driver, String actionCategory, int hardLimit) {
        if (!(driver instanceof JavascriptExecutor js)) {
            return Collections.emptyList();
        }
        markPoolWritten(driver);
        String cat = actionCategory != null ? actionCategory : "ANY";
        boolean anyFallback = !"ANY".equalsIgnoreCase(cat);
        try {
            // an empty narrow harvest is retried as ANY inside the same script (was a second round trip)
            Object raw = js.executeScript(anyFallback ? HARVEST_WITH_ANY_FALLBACK_SCRIPT : HARVEST_SCRIPT, cat, Math.max(1, hardLimit));
            return toCandidateList(raw);
        } catch (Exception failed) {
            if (!anyFallback) return Collections.emptyList();
        }
        try {
            // the narrow script failed: one ANY harvest, as the caller used to do on an empty result
            return toCandidateList(js.executeScript(HARVEST_SCRIPT, "ANY", Math.max(1, hardLimit)));
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toCandidateList(Object raw) {
        if (!(raw instanceof List<?> list)) return Collections.emptyList();
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) out.add((Map<String, Object>) map);
        }
        return out;
    }

    /**
     * Resolves the winning candidate's live WebElement from Chrome V8 in ~1ms.
     * Verifies el &amp;&amp; el.isConnected before returning; returns null if detached during SPA re-render.
     */
    public static WebElement getFromPool(WebDriver driver, int poolIndex) {
        if (!(driver instanceof JavascriptExecutor js) || poolIndex < 0) {
            return null;
        }
        try {
            Object el = js.executeScript(
                    "var p = window.__ellithiumPool;"
                  + "if (!p || arguments[0] >= p.length || arguments[0] < 0) return null;"
                  + "var el = p[arguments[0]];"
                  + "return (el && el.isConnected) ? el : null;",
                    poolIndex);
            return (el instanceof WebElement webEl) ? webEl : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Releases V8 pool references after healing completes to prevent DOM retention leaks.
     */
    public static void clearPool(WebDriver driver) {
        // nothing to release when this heal never harvested (saves a round trip that also absorbs queued page work)
        Ellithium.core.ai.context.HealingContext heal = Ellithium.core.ai.context.HealingContext.currentOptional().orElse(null);
        if (heal != null) {
            java.util.Set<Integer> written = POOL_WRITTEN_BY_HEAL.get(heal);
            if (written == null || !written.contains(System.identityHashCode(driver))) return;
        }
        if (driver instanceof JavascriptExecutor js) {
            try {
                js.executeScript("window.__ellithiumPool = null;");
            } catch (Exception ignored) {}
        }
    }

    // ──────────────────────── Legacy / Fallback Mode ────────────────────────

    private static final String BATCH_SCRIPT =
            SHARED_DOM_HELPERS_JS
            + "return arguments[0].map(function(el){\n"
            + " try{\n"
            + " if(!el) return null;\n"
            + " var r = el.getBoundingClientRect();\n"
            + " var cs = window.getComputedStyle ? getComputedStyle(el) : null;\n"
            + " var tagU = el.tagName ? el.tagName.toUpperCase() : '';\n"
            + " var hasBox = (r.width > 0 || r.height > 0 || (el.getClientRects && el.getClientRects().length > 0));\n"
            + " var visible = !!((el.offsetParent !== null || (cs && cs.position === 'fixed') || tagU === 'SVG') && hasBox\n"
            + "   && (!cs || (cs.visibility !== 'hidden' && cs.display !== 'none')));\n"
            + " var txt = clean((el.innerText!==undefined?el.innerText:el.textContent) || '', 240);\n"
            + " var meta = enrichDomMeta(el, txt, getAccName(el));\n"
            + " var dc = collectCustomDataAttrs(el);\n"
            + " var gm = getGridMeta(el);\n"
            + " var p=el.parentElement, pv=el.previousElementSibling, nx=el.nextElementSibling;\n"
            + " return {'id':a(el,'id'),'name':a(el,'name'),'class':a(el,'class'),'form-id':meta.formId,\n"
            + "  'parent-tag':p?p.tagName.toLowerCase():null,\n"
            + "  'child-index':p?Array.prototype.indexOf.call(p.children,el):-1,\n"
            + "  'prev-sib':pv?pv.tagName.toLowerCase():null,\n"
            + "  'next-sib':nx?nx.tagName.toLowerCase():null,\n"
            + "  'aria-label':a(el,'aria-label'),'data-testid':a(el,'data-testid'),'role':a(el,'role'),\n"
            + "  'placeholder':a(el,'placeholder'),'resource-id':a(el,'resource-id'),\n"
            + "  'accessibility-id':a(el,'accessibility-id'),'contenteditable':a(el,'contenteditable'),\n"
            + "  'content-desc':a(el,'content-desc'),'data-test':a(el,'data-test'),\n"
            + "  'title':a(el,'title'),'label':meta.accName||a(el,'label'),\n"
            + "  'href':meta.href,'value':a(el,'value'),'data-cy':a(el,'data-cy'),'data-qa':a(el,'data-qa'),\n"
            + "  'type':a(el,'type'),'alt':meta.alt,\n"
            + "  'landmark':getLandmark(el),'rare_classes':meta.rareCls,'icon-sig':meta.iconSig,\n"
            + "  'nearest-heading':getNearestHeading(el),'ancestor-label':getAncestorLabel(el),'attr-bag':collectAttrBag(el),\n"
            + "  'neighbor_text':getNeighborText(el,txt),'idxpath':getIdXPath(el),\n"
            + "  'colHeader':gm.colHeader,'colIndex':gm.colIndex,'rowKey':gm.rowKey,\n"
            + "  'allattrs':dc.allv.toLowerCase(),\n"
            + "  'dataAttrs':dc.dm,\n"
            + "  'text':txt,\n"
            + "  'visible':visible,\n"
            + "  'width':Math.round(r.width),\n"
            + "  'height':Math.round(r.height),\n"
            + "  'struct':structSig(el),\n"
            + "  'tag':el.tagName?el.tagName.toLowerCase():null};\n"
            + "} catch(e){ return null; }\n"
            + "});";

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> fetch(WebDriver driver, List<WebElement> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        if (DriverProfile.detect(driver) == DriverProfile.MOBILE_NATIVE) return null;
        if (!(driver instanceof JavascriptExecutor)) return null;
        try {
            Object res = ((JavascriptExecutor) driver).executeScript(BATCH_SCRIPT, candidates);
            if (res instanceof List<?> rows) {
                List<Map<String, Object>> out = new ArrayList<>(rows.size());
                for (Object row : rows) out.add(row instanceof Map<?, ?> ? (Map<String, Object>) row : null);
                return out;
            }
        } catch (Exception ignored) {}
        return null;
    }
}
