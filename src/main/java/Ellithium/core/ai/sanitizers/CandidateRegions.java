package Ellithium.core.ai.sanitizers;

import Ellithium.core.ai.models.HealingHints;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Candidate-centred local context for the Tier-3 prompt: for every shortlisted candidate its compact enclosing region (the nearest card /
 * row / form / list item whose text stays short), the nearest preceding heading and its landmark. Candidates sharing a compact container
 * share one region; a candidate that is itself a large container (a page wrapper) gets a shallow summary (its own tag + a text snippet)
 * and never absorbs other regions. The candidate is marked {@code data-ell-candidate="k"} in a detached copy; the live page is never
 * modified. No coordinates.
 */
public final class CandidateRegions {
    private CandidateRegions() {}

    static final String JS =
            "var els=arguments[0];"
            + "var LM='nav,header,footer,main,aside,form,section,[role=navigation],[role=banner],[role=contentinfo],[role=main],"
            + "[role=complementary],[role=search],[role=region],[role=dialog]';"
            + "var STOP='li,tr,form,fieldset,article,label,[role=row],[role=listitem],[role=group],[role=dialog],[role=option]';"
            + "function tx(n){return (n.textContent||'').replace(/\\s+/g,' ').trim();}"
            + "function big(n){return tx(n).length>400||n.getElementsByTagName('*').length>60;}"
            + "function cont(el){if(big(el))return el;var best=el,cur=el.parentElement,d=0;"
            + " while(cur&&cur!==document.body&&cur!==document.documentElement&&d<6){"
            + "  if(tx(cur).length>400||cur.getElementsByTagName('*').length>60)break;"
            + "  best=cur; if(cur.matches&&cur.matches(STOP))break; cur=cur.parentElement; d++;}"
            + " return best;}"
            + "var HS=document.querySelectorAll('h1,h2,h3,h4,h5,h6,[role=heading]');"
            + "function head(el){var f=null;for(var i=0;i<HS.length;i++){var h=HS[i];"
            + " if(h===el||h.contains(el))continue;"
            + " if(h.compareDocumentPosition(el)&Node.DOCUMENT_POSITION_FOLLOWING)f=h;else break;}"
            + " return f?tx(f).slice(0,80):'';}"
            + "function lmk(el){var l=el.closest?el.closest(LM):null;if(!l)return '';var al=l.getAttribute('aria-label');"
            + " return l.tagName.toLowerCase()+(l.id?'#'+l.id:'')+(al?'['+al.slice(0,40)+']':'');}"
            + "var R=[];"
            + "for(var i=0;i<els.length;i++){var el=els[i];if(!el||!el.isConnected)continue;var bg=big(el),c=cont(el),m=false;"
            + " if(!bg)for(var j=0;j<R.length;j++){var r=R[j];if(r.big)continue;"
            + "  if(r.node===c||r.node.contains(c)){r.labels.push(i+1);r.marks.push([i+1,el]);m=true;break;}"
            + "  if(c.contains(r.node)){r.node=c;r.labels.push(i+1);r.marks.push([i+1,el]);m=true;break;}}"
            + " if(!m)R.push({node:c,big:bg,labels:[i+1],marks:[[i+1,el]],lm:lmk(el),hd:head(el)});}"
            + "for(var a=0;a<R.length;a++){for(var b=0;b<R.length;b++){if(a!==b&&R[a]&&R[b]&&!R[a].big&&!R[b].big&&R[a].node.contains(R[b].node)){"
            + " R[a].labels=R[a].labels.concat(R[b].labels);R[a].marks=R[a].marks.concat(R[b].marks);R[b]=null;}}}"
            + "var out=[];"
            + "for(var a=0;a<R.length;a++){var r=R[a];if(!r)continue;"
            + " if(r.big){var sh=r.node.cloneNode(false);sh.textContent=tx(r.node).slice(0,160)+' ...';"
            + "  sh.setAttribute('data-ell-candidate',String(r.labels[0]));"
            + "  out.push({labels:r.labels,landmark:r.lm,heading:r.hd,html:sh.outerHTML});continue;}"
            + " var cl=r.node.cloneNode(true);"
            + " for(var q=0;q<r.marks.length;q++){var mk=r.marks[q],n=mk[1],path=[];"
            + "  while(n&&n!==r.node){var p=n.parentNode;if(!p)break;path.unshift(Array.prototype.indexOf.call(p.childNodes,n));n=p;}"
            + "  if(n===r.node){var t=cl;for(var z=0;z<path.length&&t;z++)t=t.childNodes[path[z]];"
            + "   if(t&&t.setAttribute)t.setAttribute('data-ell-candidate',String(mk[0]));}}"
            + " r.labels.sort(function(x,y){return x-y;});"
            + " out.push({labels:r.labels,landmark:r.lm,heading:r.hd,html:cl.outerHTML});}"
            + "out.sort(function(x,y){return x.labels[0]-y.labels[0];});"
            + "return out;";

    /** Regions of the shortlisted candidates (display order), or an empty list when the elements cannot be resolved. */
    @SuppressWarnings("unchecked")
    public static List<DOMMinimizer.Region> extract(WebDriver driver, HealingHints hints) {
        List<DOMMinimizer.Region> out = new ArrayList<>();
        if (!(driver instanceof JavascriptExecutor js) || hints == null || hints.getTier2TopCandidates().isEmpty()) return out;
        List<WebElement> els = new ArrayList<>();
        boolean any = false;
        for (HealingHints.Tier2Candidate c : hints.getTier2TopCandidates()) {
            WebElement el = null;
            if (c.poolIdx() >= 0) {
                try { el = Ellithium.core.ai.dom.CandidateAttributeBatcher.getFromPool(driver, c.poolIdx()); } catch (Exception ignored) { }
            }
            els.add(el);
            any |= el != null;
        }
        if (!any) return out;
        try {
            Object raw = js.executeScript(JS, els);
            if (!(raw instanceof List<?> list)) return out;
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                List<Integer> labels = new ArrayList<>();
                if (m.get("labels") instanceof List<?> ls) for (Object l : ls) if (l instanceof Number n) labels.add(n.intValue());
                out.add(new DOMMinimizer.Region(labels, str(m.get("landmark")), str(m.get("heading")), str(m.get("html"))));
            }
        } catch (Exception ignored) {
            out.clear();
        }
        return out;
    }

    private static String str(Object o) { return o == null ? "" : o.toString(); }
}
