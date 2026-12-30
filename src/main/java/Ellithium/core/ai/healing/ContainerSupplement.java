package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Baseline-aware container admission for the warm harvest. The candidate harvester drops identity-less, text-heavy containers
 * (and never reaches some container tags on large pages), which is right when the healed element is a control, but leaves a
 * container baseline (div / section / ul / form / ...) with no chance to heal once the container lost its id. When the stored
 * baseline is such an element, the {@value #MAX} same-tag elements most similar to it in structure and text join the pool
 * (added beyond the harvest cap, never replacing a harvested candidate); Tier 1 then ranks them with everything else.
 * Interactive baselines and cold starts (no baseline) are untouched.
 */
final class ContainerSupplement {
    // compiled once (were String.matches / replaceAll / split calls that compile the regex on every call)
    private static final java.util.regex.Pattern CUSTOM_TAG_NAME = java.util.regex.Pattern.compile("[a-z][a-z0-9-]*");

    /** Fixed before any measurement; not tuned on an evaluation set. */
    static final int MAX = 24;

    private static final Set<String> NATIVE_INTERACTIVE = Set.of("a", "button", "input", "select", "textarea", "option", "label", "summary");
    private static final Set<String> NEVER = Set.of("html", "body", "head");

    /**
     * Pixel-free structural pre-score (position under the same parent shape, id-anchored path, class and text token overlap); the
     * selected elements are appended to window.__ellithiumPool so every later step resolves them by pool index like any candidate.
     */
    private static final String SELECT_JS = CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS
            + "var tag=arguments[0], bp=arguments[1], bci=arguments[2], bprev=arguments[3], bnext=arguments[4], bidx=arguments[5],\n"
            + "    bcls=arguments[6], btxt=arguments[7], max=arguments[8];\n"
            + "var pool=window.__ellithiumPool; if(!pool) return null;\n"
            + "var inPool=(typeof Set!=='undefined')?new Set(pool):null;\n"
            + "function has(e){ return inPool ? inPool.has(e) : pool.indexOf(e)>=0; }\n"
            + "function toks(s){ return String(s||'').toLowerCase().split(/[^a-z0-9\\u00c0-\\uffff]+/).filter(function(x){return x.length>1;}); }\n"
            + "function jac(A,B){ if(!A.length||!B.length) return 0; var sa={},sb={},i,n=0,u=0;\n"
            + "  for(i=0;i<A.length;i++) sa[A[i]]=1; for(i=0;i<B.length;i++) sb[B[i]]=1;\n"
            + "  for(var k in sa){ u++; if(sb[k]) n++; } for(var k2 in sb){ if(!sa[k2]) u++; } return u? n/u : 0; }\n"
            + "var bc=toks(bcls), bt=toks(String(btxt||'').substring(0,60));\n"
            + "var els=document.querySelectorAll(tag), sc=[];\n"
            + "for(var i=0;i<els.length;i++){\n"
            + "  var e=els[i]; if(has(e)) continue;\n"
            + "  try{\n"
            + "    var cs=getComputedStyle(e); if(cs.display==='none'||cs.visibility==='hidden') continue;\n"
            + "    var r=e.getBoundingClientRect(); if(!(r.width>0||r.height>0)) continue;\n"
            + "    var p=e.parentElement, pv=e.previousElementSibling, nx=e.nextElementSibling, s=0;\n"
            + "    if(bp && p && p.tagName.toLowerCase()===bp) s+=3;\n"
            + "    if(bci>=0 && p && Array.prototype.indexOf.call(p.children,e)===bci) s+=2;\n"
            + "    if(bprev && pv && pv.tagName.toLowerCase()===bprev) s+=1;\n"
            + "    if(bnext && nx && nx.tagName.toLowerCase()===bnext) s+=1;\n"
            + "    if(bidx && getIdXPath(e)===bidx) s+=3;\n"
            + "    s+=2*jac(bc,toks(a(e,'class')));\n"
            + "    s+=2*jac(bt,toks(String(e.textContent||'').substring(0,400).replace(/\\s+/g,' ').trim().substring(0,60)));\n"
            + "    sc.push({e:e,s:s,i:i});\n"
            + "  }catch(err){}\n"
            + "}\n"
            + "sc.sort(function(x,y){ return (y.s-x.s)||(x.i-y.i); });\n"
            + "var out=[];\n"
            + "for(var k=0;k<sc.length&&k<max;k++){\n"
            + "  var el=sc[k].e, idx=pool.length; pool.push(el);\n"
            + "  out.push({el:el, idx:idx, onclick:a(el,'onclick'), tabindex:a(el,'tabindex')});\n"
            + "}\n"
            + "return out;";

    private ContainerSupplement() {}

    /** True when the stored baseline is an element the harvester does not reliably collect (not a native control). */
    static boolean applies(ElementFingerprint baseline) {
        if (baseline == null) return false;
        String tag = baseline.getTagName();
        if (tag == null || tag.isBlank()) return false;
        String t = tag.trim().toLowerCase(Locale.ROOT);
        return !NATIVE_INTERACTIVE.contains(t) && !NEVER.contains(t) && CUSTOM_TAG_NAME.matcher(t).matches();
    }

    /**
     * {@code harvested} plus up to {@value #MAX} pre-scored same-tag elements that the harvest did not collect, as candidate maps
     * with the harvester's keys (no duplicate-label position: the harvester assigns that only among its own candidates). Two round trips (select + attribute batch). On any failure the harvest is returned unchanged.
     */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> extend(WebDriver driver, ElementFingerprint baseline, List<Map<String, Object>> harvested) {
        if (!(driver instanceof JavascriptExecutor js) || harvested == null || harvested.isEmpty() || !applies(baseline)) return harvested;
        try {
            String tag = baseline.getTagName().trim().toLowerCase(Locale.ROOT);
            Object raw = js.executeScript(SELECT_JS, tag, lower(baseline.getParentTag()), baseline.getChildIndex(),
                    lower(baseline.getPrevSiblingTag()), lower(baseline.getNextSiblingTag()), baseline.getIdXPath(),
                    baseline.getClassName(), baseline.getText(), MAX);
            if (!(raw instanceof List<?> rows) || rows.isEmpty()) return harvested;
            List<WebElement> els = new ArrayList<>(rows.size());
            List<Map<String, Object>> picks = new ArrayList<>(rows.size());
            for (Object row : rows) {
                if (row instanceof Map<?, ?> m && m.get("el") instanceof WebElement el) {
                    els.add(el);
                    picks.add((Map<String, Object>) m);
                }
            }
            if (els.isEmpty()) return harvested;
            List<Map<String, Object>> attrs = CandidateAttributeBatcher.fetch(driver, els);
            if (attrs == null || attrs.size() != els.size()) return harvested;
            List<Map<String, Object>> out = new ArrayList<>(harvested.size() + els.size());
            out.addAll(harvested);
            for (int i = 0; i < els.size(); i++) {
                Map<String, Object> at = attrs.get(i);
                if (at == null) continue;
                Map<String, Object> c = new LinkedHashMap<>(at);
                Map<String, Object> pk = picks.get(i);
                c.remove("width");
                c.remove("height");
                c.put("_poolIdx", pk.get("idx"));
                c.put("onclick", pk.get("onclick"));
                c.put("tabindex", pk.get("tabindex"));
                out.add(c);
            }
            return out;
        } catch (Exception e) {
            return harvested;
        }
    }

    private static String lower(String s) {
        return (s == null || s.isBlank()) ? null : s.trim().toLowerCase(Locale.ROOT);
    }
}
