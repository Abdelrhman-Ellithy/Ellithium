package Ellithium.core.ai.models;

import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

/**
 * Captures a "fingerprint" snapshot of a successfully-found WebElement.
 *
 * <p>When an element is found successfully, its fingerprint is stored as a baseline.
 * When a locator breaks later, the stored fingerprint is compared against current
 * DOM candidates using weighted attribute scoring — enabling deterministic,
 * LLM-free healing for the majority of locator failures.</p>
 *
 * <p>Compatible with both Selenium WebDriver and Appium (Android/iOS).
 * All attributes use standard WebElement API. Parent tag extraction via
 * JavascriptExecutor is attempted gracefully and skipped on unsupported drivers.</p>
 */
public class ElementFingerprint {

    /** Max characters of element text retained in a fingerprint (was 100; raised for richer signal). */
    private static final int TEXT_CAP = 240;
    /** Max length of either side for the partial-contains text bonus to apply. */
    private static final int TEXT_PARTIAL_CAP = 50;

    private static final String CAPTURE_BATCH_JS =
        Ellithium.core.ai.dom.CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS
        + "var el=arguments[0];\n"
        + "function g(n){var v=el.getAttribute(n);return v&&v.trim()?v:null;}\n"
        + "var t=(el.innerText!==undefined?el.innerText:el.textContent)||'';\n"
        + "t=clean(t,240);\n"
        + "var meta=enrichDomMeta(el,t,getAccName(el));\n"
        + "var dc=collectCustomDataAttrs(el);\n"
        + "var gm=getGridMeta(el);\n"
        + "var ifc=[];\n"
        + "try{var w=window;while(w!==w.top){\n"
        + " var fe=w.frameElement;if(!fe)break;\n"
        + " var fid=fe.getAttribute('id')||fe.getAttribute('name');\n"
        + " var fi=-1;for(var k=0;k<w.parent.frames.length;k++){if(w.parent.frames[k]===w){fi=k;break;}}\n"
        + " ifc.unshift(fid?fid:(':'+fi));w=w.parent;\n"
        + "}}catch(e){}\n"
        + "var r=el.getBoundingClientRect?el.getBoundingClientRect():{width:0,height:0};\n"
        + "var lmSelf=getLandmark(el);\n"
        + "var dupN=-1,dupO=-1;\n"
        + "try{\n"
        + "  var lab0=(t||el.value||g('aria-label')||meta.alt||g('title')||'').toLowerCase().replace(/\\s+/g,' ').trim();\n"
        + "  if(lab0 && lab0.length<=60){\n"
        + "    var lm0=lmSelf||'';\n"
        + "    var rn0=(el.getRootNode&&el.getRootNode().querySelectorAll)?el.getRootNode():document;\n"
        + "    var all=rn0.querySelectorAll('a,button,input,select,textarea,summary,label,[role=button],[role=link],[role=tab],[role=menuitem]');\n"
        + "    var same=[];\n"
        + "    for(var q=0;q<all.length&&q<3000;q++){\n"
        + "      var e2=all[q];\n"
        + "      var l2=(clean((e2.innerText!==undefined?e2.innerText:e2.textContent)||'',240)||e2.value||(e2.getAttribute&&e2.getAttribute('aria-label'))||'').toLowerCase().replace(/\\s+/g,' ').trim();\n"
        + "      if(l2===lab0 && (getLandmark(e2)||'')===lm0) same.push(e2);\n"
        + "    }\n"
        + "    dupN=same.length; dupO=same.indexOf(el);\n"
        + "  }\n"
        + "}catch(e){}\n"
        + "return {\n"
        + " pageUrl:(function(){try{return window.top.location.href;}catch(e){return null;}})(),\n"
        + " tag:el.tagName?el.tagName.toLowerCase():null,\n"
        + " id:g('id'),name:g('name'),type:g('type'),cls:g('class'),\n"
        + " ariaLabel:g('aria-label'),placeholder:g('placeholder'),href:meta.href,\n"
        + " value:g('value'),role:g('role'),\n"
        + " dataTestId:g('data-testid'),dataTest:g('data-test'),\n"
        + " dataCy:g('data-cy'),dataQa:g('data-qa'),\n"
        + " resourceId:g('resource-id'),accessibilityId:g('accessibility-id'),\n"
        + " contentDesc:g('content-desc'),\n"
        + " title:g('title'),label:meta.accName||g('label'),alt:meta.alt,\n"
        + " text:t||null,\n"
        + " landmark:lmSelf,\n"
        + " formId:meta.formId,\n"
        + " rareClasses:meta.rareCls,iconSig:meta.iconSig,\n"
        + " neighborText:getNeighborText(el,t)||null,\n"
        + " nearestHeading:getNearestHeading(el),ancestorLabel:getAncestorLabel(el),attrBag:collectAttrBag(el),\n"
        + " dupCount:dupN,dupOrdinal:dupO,\n"
        + " idXPath:getIdXPath(el),\n"
        + " colHeader:gm.colHeader,\n"
        + " colIndex:gm.colIndex,\n"
        + " rowKey:gm.rowKey,\n"
        + " parentTag:el.parentElement?el.parentElement.tagName.toLowerCase():null,\n"
        + " childIndex:el.parentElement?Array.prototype.indexOf.call(el.parentElement.children,el):-1,\n"
        + " prevSiblingTag:el.previousElementSibling?el.previousElementSibling.tagName.toLowerCase():null,\n"
        + " nextSiblingTag:el.nextElementSibling?el.nextElementSibling.tagName.toLowerCase():null,\n"
        + " dataAttrs:dc.dm,iframeChain:ifc,\n"
        + " width:Math.round(r.width||0),height:Math.round(r.height||0),\n"
        + " struct:structSig(el)\n"
        + "};";

    // ── Identity ──
    private String locatorKey;           // Original By.toString(), e.g. "By.id: user" (the broken one)
    private String healedLocatorKey;     // Reconstructed best locator, e.g. "By.id: username" (the real one)

    // ── Core Attributes (always available on Selenium + Appium) ──
    private String tagName;          // "input", "button", "a", "select"
    private String id;               // element.getAttribute("id")
    private String name;             // element.getAttribute("name")
    private String type;             // element.getAttribute("type")
    private String className;        // element.getAttribute("class")
    private String text;             // element.getText() — truncated to 100 chars
    private String ariaLabel;        // element.getAttribute("aria-label")
    private String placeholder;      // element.getAttribute("placeholder")
    private String href;             // element.getAttribute("href")
    private String value;            // element.getAttribute("value")
    private String role;             // element.getAttribute("role")
    private String dataTestId;       // element.getAttribute("data-testid")
    private String dataTest;         // element.getAttribute("data-test")   (Cypress alternative)
    private String dataCy;           // element.getAttribute("data-cy")     (Cypress convention)
    private String dataQa;           // element.getAttribute("data-qa")     (QA convention)
    private String title;            // element.getAttribute("title")
    private String label;            // element.getAttribute("label")
    private String alt;              // element.getAttribute("alt")
    private String landmark;         // Semantic landmark container (header/nav/main/footer/aside/form/dialog or id:...)
    private String formId;           // Enclosing <form> id or name (prevents cross-form Submit over-healing)
    private String rareClasses;      // Page-local rare semantic CSS classes (textless elements only)
    private String iconSig;          // Pixel-free icon signature of a textless control (sprite / icon-font / image / svg-path tokens)
    private String neighborText;     // DOM sibling & landmark context (0% pixels)
    private String idXPath;          // Anchor-relative structural XPath
    private String colHeader;        // Coordinate-free column header label (<th> / [role="columnheader"])
    private int colIndex = -1;       // 1-based column index inside enclosing row
    private String rowKey;           // Coordinate-free row key (data-row-id / stable row id / primary cell)
    // ── Context / identity extensions (reflow-invariant, coordinate-free) ──
    private String nearestHeading;   // nearest preceding heading text (section the control sits in)
    private String ancestorLabel;    // nearest ancestor aria-label / labelledby / legend text
    private java.util.Map<String, String> attrBag; // unified attribute channel (see AttrBag); legacy fields are folded in by bag()
    private int dupCount = -1;       // controls sharing this label inside the same landmark (>=1 when known)
    private int dupOrdinal = -1;     // 0-based document-order index among those duplicates
    private transient AttrBag bagCache;

    // ── Mobile primaries (Appium-only; null on web) ──
    private String resourceId;       // Android resource-id (e.g. "com.app:id/loginBtn")
    private String accessibilityId;  // Appium accessibility id (Android content-desc / iOS accessibility-id)
    private String contentDesc;      // Android content-desc (also used as accessibility-id source)

    // ── Adaptive data-* attributes (JS-dependent) ──
    // Captures every data-* attribute the element has, beyond the named ones above.
    // Keyed by attribute name; value is the attribute value. Null when absent or on Appium native.
    private java.util.Map<String, String> customDataAttrs;

    // ── Structural (JS-dependent, gracefully skipped for Appium) ──
    private String parentTag;        // parent element's tag name
    private int childIndex;          // index among siblings
    private String prevSiblingTag;   // previous element sibling's tag name
    private String nextSiblingTag;   // next element sibling's tag name

    // ── Metadata ──
    private long lastSeenEpoch;      // System.currentTimeMillis()
    private String pageUrl;          // driver.getCurrentUrl()

    // ── Geometric Coordinates (Document-relative pixel offsets) ──
    private int x = -1;
    private int y = -1;
    private int width = -1;
    private int height = -1;

    // ── Structural signature (persisted; read only by the healing package's structural ranking terms) ──
    // own text, child count, depth, interactive descendants, parent child-tag skeleton, explicit label text and size-normalised
    // geometry exactly as the harvester emits them under the candidate key "struct"; null for baselines captured before it existed.
    private java.util.Map<String, Object> struct;

    // ── iframe context ──
    // XPath selectors (or index strings) of the iframe chain from the top document to this element,
    // innermost last. Null/empty means the element lives in the top document.
    // Example: ["iframe#authFrame", "iframe:nth-of-type(2)"]
    private java.util.List<String> iframeChain;

    /** Live control state harvested for cold-start filtering (read-only, disabled, inherited editability, select options, accessibility states): never stored in a baseline. */
    private static final java.util.Set<String> LIVE_STATE_KEYS = java.util.Set.of("ro", "dis", "ce", "opts", "optv", "isel", "axs");

    /** Strings and finite numbers of a harvested structural signature (anything else is dropped); null when empty. */
    private static java.util.Map<String, Object> sanitizeStruct(Object raw) {
        if (!(raw instanceof java.util.Map<?, ?> m) || m.isEmpty()) return null;
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            if (LIVE_STATE_KEYS.contains(e.getKey().toString())) continue;
            Object v = e.getValue();
            if (v instanceof Number n && Double.isFinite(n.doubleValue())) out.put(e.getKey().toString(), n.doubleValue());
            else if (v instanceof String str) out.put(e.getKey().toString(), str.length() > 160 ? str.substring(0, 160) : str);
        }
        return out.isEmpty() ? null : out;
    }

    /** No-arg constructor for Gson deserialization. */
    public ElementFingerprint() {}

    /**
     * Captures a fingerprint from a live WebElement.
     *
     * @param driver     The WebDriver (Selenium or Appium)
     * @param locator    The By locator that was used to find the element
     * @param element    The successfully-found WebElement
     * @return A fully-populated ElementFingerprint
     */
    public static ElementFingerprint capture(WebDriver driver, By locator, WebElement element) {
        // Suppress the Selenium event listener to avoid flooding the test report
        // with 13+ attribute reads per element during fingerprint capture
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            return captureInternal(driver, locator, element);
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    private static ElementFingerprint captureInternal(WebDriver driver, By locator, WebElement element) {
        ElementFingerprint fp = new ElementFingerprint();
        fp.locatorKey = locator.toString();
        fp.lastSeenEpoch = System.currentTimeMillis();

        boolean batchedOk = false;
        String scriptUrl = null;   // the top page URL read inside the capture script (saves a getCurrentUrl round trip)
        if (driver instanceof JavascriptExecutor js) {
            try {
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> attrs =
                        (java.util.Map<String, Object>) js.executeScript(CAPTURE_BATCH_JS, element);
                if (attrs != null) {
                    fp.tagName         = mapStr(attrs, "tag");
                    fp.id              = mapStr(attrs, "id");
                    fp.name            = mapStr(attrs, "name");
                    fp.type            = mapStr(attrs, "type");
                    fp.className       = mapStr(attrs, "cls");
                    fp.ariaLabel       = mapStr(attrs, "ariaLabel");
                    fp.placeholder     = mapStr(attrs, "placeholder");
                    fp.href            = mapStr(attrs, "href");
                    fp.value           = mapStr(attrs, "value");
                    fp.role            = mapStr(attrs, "role");
                    fp.dataTestId      = mapStr(attrs, "dataTestId");
                    fp.dataTest        = mapStr(attrs, "dataTest");
                    fp.dataCy          = mapStr(attrs, "dataCy");
                    fp.dataQa          = mapStr(attrs, "dataQa");
                    fp.resourceId      = mapStr(attrs, "resourceId");
                    fp.accessibilityId = mapStr(attrs, "accessibilityId");
                    fp.contentDesc     = mapStr(attrs, "contentDesc");
                    fp.title           = mapStr(attrs, "title");
                    fp.label           = mapStr(attrs, "label");
                    fp.alt             = mapStr(attrs, "alt");
                    fp.landmark        = mapStr(attrs, "landmark");
                    fp.formId          = mapStr(attrs, "formId");
                    if (fp.formId == null) fp.formId = mapStr(attrs, "form-id");
                    fp.rareClasses     = mapStr(attrs, "rare_classes");
                    if (fp.rareClasses == null) fp.rareClasses = mapStr(attrs, "rareClasses");
                    fp.iconSig         = mapStr(attrs, "iconSig");
                    fp.neighborText    = mapStr(attrs, "neighbor_text");
                    if (fp.neighborText == null) fp.neighborText = mapStr(attrs, "neighborText");
                    fp.idXPath         = mapStr(attrs, "idxpath");
                    if (fp.idXPath == null) fp.idXPath = mapStr(attrs, "idXPath");
                    fp.colHeader       = mapStr(attrs, "colHeader");
                    if (fp.colHeader == null) fp.colHeader = mapStr(attrs, "col_header");
                    Object gci         = attrs.get("colIndex");
                    if (gci == null) gci = attrs.get("col_index");
                    fp.colIndex        = (gci instanceof Number n) ? n.intValue() : -1;
                    fp.rowKey          = mapStr(attrs, "rowKey");
                    fp.nearestHeading  = mapStr(attrs, "nearestHeading");
                    fp.ancestorLabel   = mapStr(attrs, "ancestorLabel");
                    Object bagObj      = attrs.get("attrBag");
                    if (bagObj instanceof java.util.Map<?, ?> bm) {
                        AttrBag sanitized = AttrBag.of(bm);
                        if (!sanitized.isEmpty()) fp.attrBag = new java.util.LinkedHashMap<>(sanitized.entries());
                    }
                    Object dcObj       = attrs.get("dupCount");
                    Object doObj       = attrs.get("dupOrdinal");
                    fp.dupCount        = (dcObj instanceof Number dn) ? dn.intValue() : -1;
                    fp.dupOrdinal      = (doObj instanceof Number don) ? don.intValue() : -1;
                    if (fp.rowKey == null) fp.rowKey = mapStr(attrs, "row_key");

                    String rawText = mapStr(attrs, "text");
                    fp.text = (rawText != null && rawText.length() > TEXT_CAP)
                            ? rawText.substring(0, TEXT_CAP) : rawText;

                    fp.parentTag      = mapStr(attrs, "parentTag");
                    Object ci = attrs.get("childIndex");
                    fp.childIndex     = (ci instanceof Number n) ? n.intValue() : -1;
                    fp.prevSiblingTag = mapStr(attrs, "prevSiblingTag");
                    fp.nextSiblingTag = mapStr(attrs, "nextSiblingTag");

                    Object dm = attrs.get("dataAttrs");
                    if (dm instanceof java.util.Map<?, ?> dmMap && !dmMap.isEmpty()) {
                        java.util.Map<String, String> custom = new java.util.LinkedHashMap<>();
                        for (java.util.Map.Entry<?, ?> e : dmMap.entrySet()) {
                            Object ek = e.getKey(), ev = e.getValue();
                            if (ek == null || ev == null) continue;
                            String an = ek.toString();
                            String av = ev.toString();
                            if (av.isBlank()) continue;
                            if ("data-testid".equals(an) || "data-test".equals(an)
                                    || "data-cy".equals(an) || "data-qa".equals(an)) continue;
                            custom.put(an, av);
                        }
                        if (!custom.isEmpty()) fp.customDataAttrs = custom;
                    }

                    fp.struct = sanitizeStruct(attrs.get("struct"));

                    Object ifc = attrs.get("iframeChain");
                    if (ifc instanceof java.util.List<?> ifcList && !ifcList.isEmpty()) {
                        java.util.List<String> chain = new java.util.ArrayList<>();
                        for (Object item : ifcList) if (item != null) chain.add(item.toString());
                        if (!chain.isEmpty()) fp.iframeChain = java.util.List.copyOf(chain);
                    }

                    try {
                        Object rw = attrs.get("width");
                        Object rh = attrs.get("height");
                        fp.x      = -1;
                        fp.y      = -1;
                        fp.width  = (rw instanceof Number n) ? n.intValue() : -1;
                        fp.height = (rh instanceof Number n) ? n.intValue() : -1;
                    } catch (Exception ignored) {
                        fp.x = -1; fp.y = -1; fp.width = -1; fp.height = -1;
                    }

                    scriptUrl = mapStr(attrs, "pageUrl");
                    batchedOk = true;
                }
            } catch (Exception ignored) {
                // JS not available or failed — fall through to sequential
            }
        }

        // the script's top-page URL is what Get Current URL returns; read it from the driver only when the script could
        // not (no JavaScript, cross-origin frame) or the page is a browser error page (whose location differs)
        if (scriptUrl != null && !scriptUrl.startsWith("chrome-error:") && !scriptUrl.startsWith("about:neterror")
                && !scriptUrl.startsWith("about:certerror")) {
            fp.pageUrl = Ellithium.core.ai.security.PIIBoundary.redactUrl(scriptUrl);
        } else {
            try {
                fp.pageUrl = Ellithium.core.ai.security.PIIBoundary.redactUrl(driver.getCurrentUrl());
            } catch (Exception ignored) {
                fp.pageUrl = null;
            }
        }

        if (!batchedOk) {
            fp.tagName         = safeGetTag(element);
            fp.id              = safeGetAttribute(element, "id");
            fp.name            = safeGetAttribute(element, "name");
            fp.type            = safeGetAttribute(element, "type");
            fp.className       = safeGetAttribute(element, "class");
            fp.ariaLabel       = safeGetAttribute(element, "aria-label");
            fp.placeholder     = safeGetAttribute(element, "placeholder");
            fp.href            = safeGetAttribute(element, "href");
            fp.value           = safeGetAttribute(element, "value");
            fp.role            = safeGetAttribute(element, "role");
            fp.dataTestId      = safeGetAttribute(element, "data-testid");
            fp.dataTest        = safeGetAttribute(element, "data-test");
            fp.dataCy          = safeGetAttribute(element, "data-cy");
            fp.dataQa          = safeGetAttribute(element, "data-qa");
            fp.resourceId      = safeGetAttribute(element, "resource-id");
            fp.accessibilityId = safeGetAttribute(element, "accessibility-id");
            fp.contentDesc     = safeGetAttribute(element, "content-desc");
            try {
                String rawText = element.getText();
                fp.text = (rawText != null && rawText.length() > TEXT_CAP)
                        ? rawText.substring(0, TEXT_CAP) : rawText;
            } catch (Exception ignored) {
                fp.text = null;
            }
            fp.parentTag = null;
            fp.childIndex = -1;
            fp.prevSiblingTag = null;
            fp.nextSiblingTag = null;
            fp.customDataAttrs = null;
            try {
                org.openqa.selenium.Rectangle rect = element.getRect();
                fp.x = -1;
                fp.y = -1;
                fp.width = rect.getWidth();
                fp.height = rect.getHeight();
            } catch (Exception ignored) {
                fp.x = -1;
                fp.y = -1;
                fp.width = -1;
                fp.height = -1;
            }
        }

        if (!isNonBlank(fp.accessibilityId) && isNonBlank(fp.contentDesc)) {
            fp.accessibilityId = fp.contentDesc;
        }

        // the batch script already returned every attribute reconstructLocator would read one round trip at a time:
        // build the same locator from those values (same precedence and escaping); without a batch result, read live
        By reconstructed = batchedOk ? reconstructFromCaptured(fp, null)
                : reconstructFromCaptured(fp, () -> safeGetRawTag(element));   // values already read one by one above
        fp.healedLocatorKey = (reconstructed != null) ? reconstructed.toString() : null;

        return fp;
    }

    private static String mapStr(java.util.Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v == null) return null;
        String s = v.toString();
        return s.isBlank() ? null : s;
    }

    /**
     * Computes a similarity score (0.0–1.0) between this stored baseline and a live candidate.
     *
     * <p>Dynamic scoring — only attributes that are non-null in the STORED baseline
     * contribute to the denominator, so a fingerprint without data-testid is not
     * penalized by a 30-point gap. Scoring table:</p>
     * <ul>
     *   <li>data-testid exact: 30 pts</li>
     *   <li>id exact: 25 pts | token-Jaccard ≥ 0.5: 12 pts</li>
     *   <li>name exact: 20 pts | token-Jaccard ≥ 0.5: 10 pts</li>
     *   <li>aria-label exact: 15 pts | contains: 8 pts</li>
     *   <li>placeholder exact: 15 pts | contains: 8 pts</li>
     *   <li>text exact: 12 pts | partial: 7 pts</li>
     *   <li>type exact: 8 pts</li>
     *   <li>role exact: 5 pts</li>
     *   <li>tagName exact: 5 pts</li>
     *   <li>className Jaccard ≥ 0.40: 5 pts</li>
     *   <li>parentTag structural: 3 pts</li>
     *   <li>childIndex structural: 2 pts</li>
     * </ul>
     *
     * @param candidate A live WebElement from the current DOM
     * @return Similarity score between 0.0 and 1.0
     */
    public double scoreSimilarity(WebElement candidate) {
        return scoreSimilarity(candidate, null);
    }

    /**
     * Lightweight structural snapshot of a candidate (parent tag, sibling tags, child index),
     * gathered by the caller via JavascriptExecutor so {@link #scoreSimilarity(WebElement, StructuralContext)}
     * can reward parent/sibling/position matches — a strong, layout-stable signal that survives
     * id/class churn.
     */
    public static class StructuralContext {
        public final String parentTag;
        public final int childIndex;
        public final String prevSiblingTag;
        public final String nextSiblingTag;
        public StructuralContext(String parentTag, int childIndex,
                                 String prevSiblingTag, String nextSiblingTag) {
            this.parentTag = parentTag;
            this.childIndex = childIndex;
            this.prevSiblingTag = prevSiblingTag;
            this.nextSiblingTag = nextSiblingTag;
        }
    }

    /**
     * Similarity scoring with optional structural context. When {@code sc} is non-null, parent tag,
     * child index, and previous/next sibling tags contribute to BOTH numerator and denominator —
     * so a candidate sitting in the same DOM position as the baseline is boosted, and one in a
     * different position is discriminated against. When {@code sc} is null (no driver available),
     * structural terms are omitted entirely so a full attribute match still normalises to 1.0.
     */
    public double scoreSimilarity(WebElement candidate, StructuralContext sc) {
        // each live attribute / tag / text read at most once in this call (several checks read the same value)
        final LiveReads reads = liveReadsFor(candidate);
        int score = 0;
        int dynamicMax = 0;

        // resource-id (Appium): 30 pts exact, 12 pts suffix-match (com.app:id/btn vs ":id/btn")
        if (isNonBlank(this.resourceId)) {
            dynamicMax += 30;
            String crid = reads.attr("resource-id");
            if (this.resourceId.equals(crid)) score += 30;
            else if (isNonBlank(crid) && (crid.endsWith(suffixAfter(this.resourceId, '/'))
                    || this.resourceId.endsWith(suffixAfter(crid, '/')))) score += 12;
        }

        // accessibility-id (Appium): 28 pts exact
        if (isNonBlank(this.accessibilityId)) {
            dynamicMax += 28;
            String caid = reads.attr("accessibility-id");
            if (caid == null || caid.isBlank()) caid = reads.attr("content-desc");
            if (this.accessibilityId.equals(caid)) score += 28;
        }

        // content-desc (Android): 18 pts exact, 9 pts contains
        if (isNonBlank(this.contentDesc)) {
            dynamicMax += 18;
            String ccd = reads.attr("content-desc");
            if (this.contentDesc.equals(ccd)) score += 18;
            else if (isNonBlank(ccd) && (ccd.contains(this.contentDesc) || this.contentDesc.contains(ccd))) score += 9;
        }

        // data-testid / data-test / data-cy / data-qa: 30 pts each (stable test attributes)
        if (isNonBlank(this.dataTestId)) {
            dynamicMax += 30;
            if (this.dataTestId.equals(reads.attr("data-testid"))) score += 30;
        }
        if (isNonBlank(this.dataTest)) {
            dynamicMax += 30;
            if (this.dataTest.equals(reads.attr("data-test"))) score += 30;
        }
        if (isNonBlank(this.dataCy)) {
            dynamicMax += 30;
            if (this.dataCy.equals(reads.attr("data-cy"))) score += 30;
        }
        if (isNonBlank(this.dataQa)) {
            dynamicMax += 30;
            if (this.dataQa.equals(reads.attr("data-qa"))) score += 30;
        }
        // Adaptive data-* attributes: 30 pts each, capped at 5 entries (150 pts group max).
        // Without the cap, an element with 20+ data-* attrs would inflate dynamicMax by 600 pts,
        // reducing every other signal below 5% contribution each.
        if (this.customDataAttrs != null) {
            int dataCount = 0;
            int dataDynamicMaxContrib = 0;
            for (java.util.Map.Entry<String, String> e : this.customDataAttrs.entrySet()) {
                if (dataCount++ >= 5) break;
                dataDynamicMaxContrib += 30;
                if (e.getValue().equals(reads.attr(e.getKey()))) score += 30;
            }
            dynamicMax += Math.min(dataDynamicMaxContrib, 150);
        }

        // id: 25 pts exact (5 pts for auto-generated framework IDs; suppressed on text contradiction)
        if (isNonBlank(this.id)) {
            boolean autoId = baseIdAutoGenerated();
            int idW = autoId ? 5 : 25;
            int idFuzzyW = autoId ? 2 : 12;
            dynamicMax += idW;
            String ct = autoId ? reads.text() : null;
            boolean textContradict = autoId && isNonBlank(this.text)
                    && (ct == null || !textsMatchCorroborating(this.text, ct));
            if (!textContradict) {
                String cid = reads.attr("id");
                if (this.id.equals(cid)) {
                    score += idW;
                } else if (fuzzyIdMatch(idTokens(), this.id, cid)) {
                    score += idFuzzyW;
                }
            }
        }

        // name: 20 pts exact, 10 pts fuzzy (token-Jaccard ≥ 0.5 OR edit-ratio ≥ 0.82)
        if (isNonBlank(this.name)) {
            dynamicMax += 20;
            String cname = reads.attr("name");
            if (this.name.equals(cname)) {
                score += 20;
            } else if (fuzzyIdMatch(nameTokens(), this.name, cname)) {
                score += 10;
            }
        }

        // aria-label: 15 pts exact (case-insensitive normalized), 8 pts guarded partial/fuzzy
        if (isNonBlank(this.ariaLabel)) {
            dynamicMax += 15;
            String cal = reads.attr("aria-label");
            score += scoreTextField(this.ariaLabel, cal, 15, 8, false);
        }

        // placeholder: 15 pts exact (case-insensitive normalized), 8 pts guarded partial/fuzzy
        if (isNonBlank(this.placeholder)) {
            dynamicMax += 15;
            String cph = reads.attr("placeholder");
            score += scoreTextField(this.placeholder, cph, 15, 8, false);
        }

        // text: 12 pts exact (case-insensitive normalized), 7 pts guarded partial/fuzzy
        if (isNonBlank(this.text)) {
            dynamicMax += 12;
            String ct = reads.text();
            int tScore = scoreTextField(this.text, ct, 12, 7, true);
            if (tScore == 0 && (ct == null || ct.isBlank())) {
                tScore = scoreTextField(this.text, reads.attr("aria-label"), 10, 6, true);
                if (tScore == 0 && isEditableControl(
                        reads.tag(), reads.attr("type"), reads.attr("role"))) {
                    tScore = scoreTextField(this.text, reads.attr("placeholder"), 10, 6, true);
                }
            }
            score += tScore;
        }

        // href: 20 pts exact/canonical path match, proportional path/domain token Jaccard
        if (isNonBlank(this.href)) {
            dynamicMax += 20;
            String ch = reads.attr("href");
            score += scoreHrefValues(this.href, ch);
        }

        // type: 8 pts
        if (isNonBlank(this.type)) {
            dynamicMax += 8;
            if (this.type.equalsIgnoreCase(asNonNullTrim(reads.attr("type")))) score += 8;
        }

        // role: 5 pts
        if (isNonBlank(this.role)) {
            dynamicMax += 5;
            if (this.role.equalsIgnoreCase(asNonNullTrim(reads.attr("role")))) score += 5;
        }

        // tagName: 5 pts
        if (isNonBlank(this.tagName)) {
            dynamicMax += 5;
            if (this.tagName.equalsIgnoreCase(reads.tag())) score += 5;
        }

        // className Jaccard ≥ 0.40: 5 pts (fixed — no more break-logic bug)
        if (isNonBlank(this.className)) {
            dynamicMax += 5;
            String ccls = reads.attr("class");
            if (isNonBlank(ccls) && classJaccard(this.classTokens(), ccls) >= 0.40) {
                score += 5;
            }
        }

        // title: 10 pts (HTML tooltip; stable discriminator for web elements)
        if (isNonBlank(this.title)) {
            dynamicMax += 10;
            if (textsEqualNormalizedIgnoreCase(this.title, reads.attr("title"))) score += 10;
        }

        // alt: 10 pts (HTML image/button alt attribute)
        if (isNonBlank(this.alt)) {
            dynamicMax += 10;
            String calt = reads.attr("alt");
            if (textsEqualNormalizedIgnoreCase(this.alt, calt)) score += 10;
            else if (isNonBlank(calt)) {
                double aJac = baseWordJaccard(this.alt, calt);
                if (aJac > 0.0) score += (int) Math.round(10.0 * aJac);
            }
        }

        // label: 20 pts (iOS Appium accessibility label — primary identity attribute on XCUITest)
        if (isNonBlank(this.label)) {
            dynamicMax += 20;
            if (textsEqualNormalizedIgnoreCase(this.label, reads.attr("label"))) score += 20;
        }

        // ── Structural scoring (only when the caller supplied a StructuralContext) ──

        if (sc != null) {
            if (isNonBlank(this.parentTag)) {
                dynamicMax += 3;
                if (this.parentTag.equalsIgnoreCase(sc.parentTag)) score += 3;
            }
            if (this.childIndex >= 0 && sc.childIndex >= 0) {
                dynamicMax += 2;
                // Range match ±1: a single DOM insertion shifts every subsequent sibling's
                // index by 1 — exact equality would zero out this signal for the most common
                // DOM change pattern (field/element insertion).
                if (Math.abs(this.childIndex - sc.childIndex) <= 1) score += 2;
            }
            if (isNonBlank(this.prevSiblingTag)) {
                dynamicMax += 2;
                if (this.prevSiblingTag.equalsIgnoreCase(sc.prevSiblingTag)) score += 2;
            }
            if (isNonBlank(this.nextSiblingTag)) {
                dynamicMax += 2;
                if (this.nextSiblingTag.equalsIgnoreCase(sc.nextSiblingTag)) score += 2;
            }
        }

        if (dynamicMax == 0) return 0.0;
        double rolePenalty = 0.0;
        String ctag = reads.tag();
        String ctype = reads.attr("type");
        String crole = reads.attr("role");
        if (isNonBlank(this.tagName) && isNonBlank(ctag)) {
            boolean baseEditable = isEditableControl(this.tagName, this.type, this.role);
            boolean candEditable = isEditableControl(ctag, ctype, crole);
            if (baseEditable != candEditable) {
                rolePenalty = 0.25;
            }
        }
        double rawNorm = Math.min(1.0, score / (double) dynamicMax);
        return Math.max(0.0, Math.min(1.0, rawNorm - rolePenalty));
    }

    /**
     * Returns the maximum possible score denominator for this fingerprint — the sum of all
     * non-null attribute point values, mirroring the scoring weights in {@link #scoreSimilarity}.
     * Used by {@link Ellithium.core.ai.healing.BaselineStore} to skip persisting healed elements
     * that have no stable identity attributes (dynamicMax {@literal <} 15 means tag-only signal,
     * which scores 1.0 on any same-tag element and is meaningless for baseline discrimination).
     */
    public int computeDynamicMax() {
        int dynamicMax = 0;
        if (isNonBlank(resourceId))      dynamicMax += 30;
        if (isNonBlank(accessibilityId)) dynamicMax += 28;
        if (isNonBlank(contentDesc))     dynamicMax += 18;
        if (isNonBlank(dataTestId))      dynamicMax += 30;
        if (isNonBlank(dataTest))        dynamicMax += 30;
        if (isNonBlank(dataCy))          dynamicMax += 30;
        if (isNonBlank(dataQa))          dynamicMax += 30;
        if (customDataAttrs != null) {
            dynamicMax += Math.min(customDataAttrs.size(), 5) * 30;
        }
        if (isNonBlank(id))          dynamicMax += isAutoGeneratedId(id) ? 5 : 25;
        if (isNonBlank(name))        dynamicMax += 20;
        if (isNonBlank(ariaLabel))   dynamicMax += 15;
        if (isNonBlank(placeholder)) dynamicMax += 15;
        if (isNonBlank(text))        dynamicMax += 12;
        if (isNonBlank(href))        dynamicMax += 20;
        if (isNonBlank(type))        dynamicMax += 8;
        if (isNonBlank(role))        dynamicMax += 5;
        if (isNonBlank(tagName))     dynamicMax += 5;
        if (isNonBlank(className))   dynamicMax += 5;
        if (isNonBlank(title))       dynamicMax += 10;
        if (isNonBlank(label))       dynamicMax += 20;
        if (isNonBlank(alt))          dynamicMax += 10;
        // neighborText, idXPath, landmark, and rareClasses are contextual/tie-breaker signals, NOT dynamicMax penalties
        return dynamicMax;
    }

    /**
     * Map-based similarity scoring — zero WebDriver round-trips. The {@code attrs} map is the
     * pre-fetched, batched per-candidate projection produced once by EnsembleHealer's
     * fetchCandidateAttributes JS. Uses the same field weights as {@link #scoreSimilarity(WebElement)};
     * structural fields are omitted (no DOM walk available from a plain map).
     */
    public double scoreSimilarity(java.util.Map<String, Object> attrs) {
        return scoreSimilarity(attrs, null);
    }

    /** Breakdown of attribute, landmark, and tie-breaker scoring for unclamped ranking + clamped reporting. */
    public record DetailedScore(
            double clampedScore,
            double unclampedScore,
            double coreScore,
            double rawBaseNorm,
            double landmarkBonus,
            double rareClassBonus,
            double tieBreakerBonus
    ) {}

    private static final class ScoreAccumulator {
        int score = 0;
        int dynamicMax = 0;
    }

    public double scoreSimilarity(java.util.Map<String, Object> attrs, StructuralContext sc) {
        return scoreSimilarityDetailed(attrs, sc).clampedScore();
    }

    /** Returns raw pre-clamp rank score while keeping {@link #scoreSimilarity} clamped to [0, 1]. */
    public double scoreSimilarityUnclamped(java.util.Map<String, Object> attrs, StructuralContext sc) {
        return scoreSimilarityDetailed(attrs, sc).unclampedScore();
    }

    public DetailedScore scoreSimilarityDetailed(java.util.Map<String, Object> attrs, StructuralContext sc) {
        if (attrs == null) return new DetailedScore(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        ScoreAccumulator acc = new ScoreAccumulator();
        // pure function of (this, attrs), needed up to three times below: evaluated once
        final boolean textContradicted = hasVisibleTextContradiction(this, attrs);

        scoreMobileAttributes(attrs, acc);
        scoreTestAttributes(attrs, acc);
        scoreIdentifierAttributes(attrs, acc, textContradicted);
        scoreTextualAttributes(attrs, acc);
        scoreDomAttributes(attrs, acc);
        scoreStructuralContext(sc, acc);

        if (acc.dynamicMax == 0) return new DetailedScore(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        double rolePenalty = 0.0;
        String ctag = asStr(attrs.get("tag"));
        String ctype = asStr(attrs.get("type"));
        String crole = asStr(attrs.get("role"));
        if (isNonBlank(this.tagName) && isNonBlank(ctag)) {
            boolean baseEditable = isEditableControl(this.tagName, this.type, this.role);
            boolean candEditable = isEditableControl(ctag, ctype, crole);
            if (baseEditable != candEditable) {
                rolePenalty = 0.25;
            }
        }
        double rawNorm = Math.min(1.0, acc.score / (double) acc.dynamicMax);
        String clm = asStr(attrs.get("landmark"));
        String effectiveBaseLm = effectiveLandmark();
        boolean autoIdContradicted = isNonBlank(this.id) && baseIdAutoGenerated() && textContradicted;   // = isRecycledAutoIdContradiction
        boolean opposingLandmark = isOpposingSemanticLandmark(effectiveBaseLm, clm);
        boolean opposingForm = hasOpposingFormId(this, attrs);
        boolean siblingIdConflict = hasSiblingVariantSuffixConflict(this.id, asStr(attrs.get("id")));
        boolean numericContradicted = hasNumericIdentifierContradiction(this, attrs);
        boolean gridAnchorContradicted = hasGridAnchorContradiction(this, attrs);

        double contextPenalty = (opposingLandmark ? 0.08 : 0.0)
                + (opposingForm ? 0.25 : 0.0)
                + (gridAnchorContradicted ? 0.30 : 0.0);
        double rawBaseNorm = Math.max(0.0, rawNorm - rolePenalty - contextPenalty);

        double landmarkBonus = 0.0;
        if (!autoIdContradicted && !opposingLandmark && !opposingForm && !siblingIdConflict && !gridAnchorContradicted
                && isNonBlank(effectiveBaseLm) && isNonBlank(clm) && effectiveBaseLm.equalsIgnoreCase(clm)) {
            landmarkBonus = 0.06;
        }

        double rareClassBonus = 0.0;
        String cRare = asStr(attrs.get("rare_classes"));
        if (cRare == null) cRare = asStr(attrs.get("rareClasses"));
        boolean baseTextless = !isNonBlank(this.text) && !isNonBlank(this.ariaLabel) && !isNonBlank(this.placeholder);
        boolean candTextless = !isNonBlank(asStr(attrs.get("text"))) && !isNonBlank(asStr(attrs.get("aria-label")))
                && !isNonBlank(asStr(attrs.get("placeholder")));
        boolean zeroTextPair = hasZeroTextSimilarityOnLabeledPair(this, attrs);
        if (!autoIdContradicted && !opposingLandmark && !opposingForm && !siblingIdConflict
                && !textContradicted && !numericContradicted && !zeroTextPair && !gridAnchorContradicted) {
            if (baseTextless && candTextless && isNonBlank(cRare)) {
                String baseClassSource = isNonBlank(this.rareClasses) ? this.rareClasses : this.className;
                if (isNonBlank(baseClassSource)) {
                    double rareJac = baseRareClassJaccard(baseClassSource, cRare);
                    if (rareJac > 0.0) {
                        rareClassBonus = 0.06 * rareJac;
                    }
                }
            }
            if (rareClassBonus == 0.0) {
                String baseCls = isNonBlank(this.rareClasses) ? this.rareClasses : this.className;
                String candCls = isNonBlank(cRare) ? cRare : asStr(attrs.get("class"));
                double semJac = semanticClassJaccard(baseCls, candCls);
                if (semJac >= 0.40) {
                    rareClassBonus = Math.min(0.06, 0.06 * semJac);
                }
            }
        }

        double tieBreakerBonus = 0.0;
        if (!autoIdContradicted && !opposingLandmark && !opposingForm && !textContradicted && !numericContradicted
                && !zeroTextPair && !gridAnchorContradicted) {
            String cn = asStr(attrs.get("neighbor_text"));
            if (cn == null) cn = asStr(attrs.get("neighborText"));
            if (isNonBlank(this.neighborText) && isNonBlank(cn)) {
                tieBreakerBonus += 0.06 * baseWordJaccard(this.neighborText, cn);
            }
            String cp = asStr(attrs.get("idxpath"));
            if (cp == null) cp = asStr(attrs.get("idXPath"));
            if (isNonBlank(this.idXPath) && isNonBlank(cp)) {
                String p1 = baseIdXPathNormalized();
                String p2 = normalizeIdXPath(cp);
                tieBreakerBonus += 0.04 * (p1.equals(p2) ? 1.0 : xpathSegmentOverlap(p1, p2));
            }
        }

        double coreScore = rawBaseNorm + landmarkBonus + rareClassBonus;
        double unclamped = coreScore + tieBreakerBonus;
        double clamped = Math.max(0.0, Math.min(1.0, unclamped));
        return new DetailedScore(clamped, unclamped, coreScore, rawBaseNorm, landmarkBonus, rareClassBonus, tieBreakerBonus);
    }

    private void scoreMobileAttributes(java.util.Map<String, Object> attrs, ScoreAccumulator acc) {
        if (isNonBlank(this.resourceId)) {
            acc.dynamicMax += 30;
            String crid = asStr(attrs.get("resource-id"));
            if (this.resourceId.equals(crid)) acc.score += 30;
            else if (isNonBlank(crid) && (crid.endsWith(suffixAfter(this.resourceId, '/'))
                    || this.resourceId.endsWith(suffixAfter(crid, '/')))) acc.score += 12;
        }
        if (isNonBlank(this.accessibilityId)) {
            acc.dynamicMax += 28;
            String caid = asStr(attrs.get("accessibility-id"));
            if (caid == null || caid.isBlank()) caid = asStr(attrs.get("content-desc"));
            if (this.accessibilityId.equals(caid)) acc.score += 28;
        }
        if (isNonBlank(this.contentDesc)) {
            acc.dynamicMax += 18;
            String ccd = asStr(attrs.get("content-desc"));
            if (this.contentDesc.equals(ccd)) acc.score += 18;
            else if (isNonBlank(ccd) && (ccd.contains(this.contentDesc) || this.contentDesc.contains(ccd))) acc.score += 9;
        }
    }

    /**
     * Generic attribute evidence (replaces the named test-attribute and custom data-* buckets). Every baseline bag entry
     * except {@code id}/{@code name} (scored below with auto-id and fuzzy semantics) earns weight 30 when its key matches
     * the identity pattern, else 15, scaled by the word-boundary key+value match strength against the candidate bag.
     * Capped at 5 entries, ranked testing-attribute > other identity keys > rest.
     */
    private void scoreTestAttributes(java.util.Map<String, Object> attrs, ScoreAccumulator acc) {
        AttrBag base = bag();
        if (base.isEmpty()) return;
        AttrBag cand = AttrBag.ofCandidate(attrs);
        int n = 0;
        for (java.util.Map.Entry<String, String> e : base.ranked()) {
            String k = e.getKey();
            if ("id".equals(k) || "name".equals(k)) continue;
            if (n++ >= 5) break;
            int w = AttrBag.isIdentityKey(k) ? 30 : 15;
            acc.dynamicMax += w;
            acc.score += (int) Math.round(w * base.matchStrength(k, e.getValue(), cand));
        }
    }

    /**
     * Class strings a candidate node answers to: its own classes, the classes of the elements merged into it (VON identity)
     * and their union, so a baseline that was the merged child still matches the surviving parent without set dilution.
     */
    private static java.util.List<String> candidateClassVariants(java.util.Map<String, Object> attrs) {
        String own = asStr(attrs.get("class"));
        String merged = asStr(attrs.get("merged-classes"));
        if (!isNonBlank(merged)) return java.util.List.of(own == null ? "" : own);
        return java.util.List.of(own == null ? "" : own, merged, isNonBlank(own) ? own + " " + merged : merged);
    }

    /** Sections implied by common id/name words (HTML5 landmark vocabulary). */
    private static String impliedLandmark(String id, String name) {
        String src = ((id == null ? "" : id) + " " + (name == null ? "" : name));
        for (String t : AttrBag.tokens(src)) {
            switch (t) {
                case "header", "masthead", "banner" -> { return "banner"; }
                case "nav", "navbar", "navigation", "menu", "topnav" -> { return "navigation"; }
                case "footer" -> { return "contentinfo"; }
                case "sidebar", "aside" -> { return "complementary"; }
                default -> { }
            }
        }
        return null;
    }

    /** Structured, reflow-invariant context features of a candidate relative to this baseline (inputs for the unified scorer / ranker). */
    public record ContextFeatures(double headingSim, double ancestorLabelSim, double sectionAgreement, boolean dupOrdinalMatch) {}

    public ContextFeatures contextFeatures(java.util.Map<String, Object> attrs) {
        if (attrs == null) return new ContextFeatures(0, 0, 0, false);
        String ch = asStr(attrs.get("nearest-heading"));
        String cal = asStr(attrs.get("ancestor-label"));
        double hs = (isNonBlank(nearestHeading) && isNonBlank(ch)) ? baseWordJaccard(nearestHeading, ch) : 0.0;
        double as = (isNonBlank(ancestorLabel) && isNonBlank(cal)) ? baseWordJaccard(ancestorLabel, cal) : 0.0;
        double sec = 0.0;
        if (!isNonBlank(effectiveLandmark())) {
            String implied = impliedLandmark(this.id, this.name);
            String clm = asStr(attrs.get("landmark"));
            if (implied != null && isNonBlank(clm) && implied.equalsIgnoreCase(clm)) sec = 1.0;
        }
        return new ContextFeatures(hs, as, sec, dupOrdinalMatches(attrs));
    }

    /** True when this baseline recorded a duplicate group and the candidate holds the same ordinal in an equally sized group. */
    public boolean dupOrdinalMatches(java.util.Map<String, Object> attrs) {
        if (attrs == null || this.dupCount < 2 || this.dupOrdinal < 0) return false;
        Object dc = attrs.get("dup-count"), dord = attrs.get("dup-ordinal");
        return dc instanceof Number n1 && dord instanceof Number n2
                && n1.intValue() == this.dupCount && n2.intValue() == this.dupOrdinal;
    }

    private void scoreIdentifierAttributes(java.util.Map<String, Object> attrs, ScoreAccumulator acc, boolean textContradicted) {
        if (isNonBlank(this.id)) {
            boolean autoId = baseIdAutoGenerated();
            int idW = autoId ? 5 : 25;
            int idFuzzyW = autoId ? 2 : 12;
            acc.dynamicMax += idW;
            if (!autoId || !textContradicted) {
                String cid = asStr(attrs.get("id"));
                if (this.id.equals(cid)) {
                    acc.score += idW;
                } else if (fuzzyIdMatch(idTokens(), this.id, cid)) {
                    acc.score += idFuzzyW;
                }
            }
        }
        if (isNonBlank(this.name)) {
            acc.dynamicMax += 20;
            String cname = asStr(attrs.get("name"));
            if (this.name.equals(cname)) {
                acc.score += 20;
            } else if (fuzzyIdMatch(nameTokens(), this.name, cname)) {
                acc.score += 10;
            }
        }
    }

    private void scoreTextualAttributes(java.util.Map<String, Object> attrs, ScoreAccumulator acc) {
        if (isNonBlank(this.ariaLabel)) {
            acc.dynamicMax += 15;
            acc.score += scoreTextField(this.ariaLabel, asStr(attrs.get("aria-label")), 15, 8, false);
        }
        if (isNonBlank(this.placeholder)) {
            acc.dynamicMax += 15;
            acc.score += scoreTextField(this.placeholder, asStr(attrs.get("placeholder")), 15, 8, false);
        }
        if (isNonBlank(this.text)) {
            acc.dynamicMax += 12;
            String cText = asStr(attrs.get("text"));
            int tScore = scoreTextField(this.text, cText, 12, 7, true);
            if (tScore == 0 && (cText == null || cText.isBlank())) {
                int altTextScore = Math.max(
                        scoreTextField(this.text, asStr(attrs.get("aria-label")), 10, 6, true),
                        scoreTextField(this.text, asStr(attrs.get("label")), 10, 6, true));
                if (altTextScore == 0 && isEditableControl(
                        asStr(attrs.get("tag")), asStr(attrs.get("type")), asStr(attrs.get("role")))) {
                    altTextScore = scoreTextField(this.text, asStr(attrs.get("placeholder")), 10, 6, true);
                }
                tScore = altTextScore;
            }
            acc.score += tScore;
        }
        if (isNonBlank(this.title)) {
            acc.dynamicMax += 10;
            if (textsEqualNormalizedIgnoreCase(this.title, asStr(attrs.get("title")))) acc.score += 10;
        }
        if (isNonBlank(this.label)) {
            acc.dynamicMax += 20;
            if (textsEqualNormalizedIgnoreCase(this.label, asStr(attrs.get("label")))) acc.score += 20;
        }
    }

    private void scoreDomAttributes(java.util.Map<String, Object> attrs, ScoreAccumulator acc) {
        if (isNonBlank(this.href)) {
            acc.dynamicMax += 20;
            acc.score += scoreHrefValues(this.href, asStr(attrs.get("href")));
        }
        if (isNonBlank(this.alt)) {
            acc.dynamicMax += 10;
            String calt = asStr(attrs.get("alt"));
            if (isNonBlank(calt)) {
                if (textsEqualNormalizedIgnoreCase(this.alt, calt)) acc.score += 10;
                else {
                    double aJac = baseWordJaccard(this.alt, calt);
                    if (aJac > 0.0) acc.score += (int) Math.round(10.0 * aJac);
                }
            }
        }
        if (isNonBlank(this.type)) {
            acc.dynamicMax += 8;
            if (this.type.equalsIgnoreCase(asNonNullTrim(asStr(attrs.get("type"))))) acc.score += 8;
        }
        if (isNonBlank(this.role)) {
            acc.dynamicMax += 5;
            if (this.role.equalsIgnoreCase(asNonNullTrim(asStr(attrs.get("role"))))) acc.score += 5;
        }
        if (isNonBlank(this.tagName)) {
            acc.dynamicMax += 5;
            String ctag = asStr(attrs.get("tag"));
            if (ctag != null && this.tagName.equalsIgnoreCase(ctag)) acc.score += 5;
        }
        if (isNonBlank(this.className)) {
            acc.dynamicMax += 5;
            boolean classHit = false;
            for (String variant : candidateClassVariants(attrs)) {
                if (isNonBlank(variant) && classJaccard(this.classTokens(), variant) >= 0.40) { classHit = true; break; }
            }
            if (classHit) acc.score += 5;
        }
        if (isNonBlank(this.rowKey) && !this.rowKey.startsWith("row:")) {
            acc.dynamicMax += 14;
            String cRow = asStr(attrs.get("rowKey"));
            if (cRow == null) cRow = asStr(attrs.get("row_key"));
            acc.score += scoreTextField(this.rowKey, cRow, 14, 8, true);
        }
        if (isNonBlank(this.colHeader)) {
            acc.dynamicMax += 10;
            String cCol = asStr(attrs.get("colHeader"));
            if (cCol == null) cCol = asStr(attrs.get("col_header"));
            acc.score += scoreTextField(this.colHeader, cCol, 10, 6, false);
        }
        if (this.colIndex > 0) {
            acc.dynamicMax += 5;
            Object ciObj = attrs.get("colIndex");
            if (ciObj == null) ciObj = attrs.get("col_index");
            int cIdx = (ciObj instanceof Number n) ? n.intValue() : -1;
            if (cIdx == this.colIndex) acc.score += 5;
        }
    }

    private static String asNonNullTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String normalizeText(String s) {
        if (s == null) return null;
        String t = s.trim();
        // identical to WS_SPLIT.matcher(t).replaceAll(" "): every run of \s ([ \t\n\x0B\f\r]) becomes one space;
        // the copy is only made once a run actually changes something
        StringBuilder sb = null;
        int n = t.length();
        for (int i = 0; i < n; i++) {
            char c = t.charAt(i);
            if (isRegexSpace(c)) {
                int j = i;
                while (j < n && isRegexSpace(t.charAt(j))) j++;
                if (sb == null) {
                    if (c == ' ' && j - i == 1) { i = j - 1; continue; }
                    sb = new StringBuilder(n);
                    sb.append(t, 0, i);
                }
                sb.append(' ');
                i = j - 1;
            } else if (sb != null) {
                sb.append(c);
            }
        }
        String collapsed = (sb == null) ? t : sb.toString();
        return collapsed.isBlank() ? null : collapsed;
    }

    /** The regex {@code \s} class without UNICODE_CHARACTER_CLASS: [ \t\n\x0B\f\r]. */
    private static boolean isRegexSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
    }

    public static boolean textsEqualNormalizedIgnoreCase(String a, String b) {
        String na = normalizeText(a);
        String nb = normalizeText(b);
        return na != null && nb != null && na.equalsIgnoreCase(nb);
    }

    private static String extractDigitsSignature(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        boolean inDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (!inDigit && sb.length() > 0) sb.append('|');
                sb.append(c);
                inDigit = true;
            } else {
                inDigit = false;
            }
        }
        return sb.toString();
    }

    private static int boundedLevenshtein(String a, String b, int maxDist) {
        int la = a.length(), lb = b.length();
        if (Math.abs(la - lb) > maxDist) return maxDist + 1;
        int[] prev = new int[lb + 1];
        int[] cur = new int[lb + 1];
        for (int j = 0; j <= lb; j++) prev[j] = j;
        for (int i = 1; i <= la; i++) {
            cur[0] = i;
            int rowMin = cur[0];
            for (int j = 1; j <= lb; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                if (cur[j] < rowMin) rowMin = cur[j];
            }
            if (rowMin > maxDist) return maxDist + 1;
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return prev[lb];
    }

    private static final java.util.Set<String> GENERIC_SUBPHRASE_WORDS = java.util.Set.of(
            "more", "content", "details", "info", "link", "click", "here", "view", "show", "shows"
    );

    private static boolean containsWholeWordPhrase(String aLower, String bLower) {
        String longer = aLower.length() >= bLower.length() ? aLower : bLower;
        String shorter = aLower.length() >= bLower.length() ? bLower : aLower;
        if (shorter.length() < 4) return false;
        if (GENERIC_SUBPHRASE_WORDS.contains(shorter) && WS_SPLIT.split(longer).length >= 3) {
            return false;
        }
        int from = 0;
        while (from <= longer.length() - shorter.length()) {
            int idx = longer.indexOf(shorter, from);
            if (idx < 0) return false;
            boolean leftOk = (idx == 0) || !Character.isLetterOrDigit(longer.charAt(idx - 1));
            int end = idx + shorter.length();
            boolean rightOk = (end == longer.length()) || !Character.isLetterOrDigit(longer.charAt(end));
            if (leftOk && rightOk) return true;
            from = idx + 1;
        }
        return false;
    }

    private static boolean isLeadingDelimitedSegmentMatch(String aLower, String bLower) {
        String longer = aLower.length() >= bLower.length() ? aLower : bLower;
        String shorter = aLower.length() >= bLower.length() ? bLower : aLower;
        if (shorter.length() < 3) return false;
        return longer.startsWith(shorter + " - ")
                || longer.startsWith(shorter + " : ")
                || longer.startsWith(shorter + " | ");
    }

    private static boolean isSimplePluralPair(String aLower, String bLower) {
        String shorter = aLower.length() <= bLower.length() ? aLower : bLower;
        String longer = aLower.length() <= bLower.length() ? bLower : aLower;
        if (shorter.length() < 4) return false;
        return (shorter + "s").equals(longer) || (shorter + "es").equals(longer);
    }

    static int scoreTextField(String baseVal, String candVal, int exactPts, int partialPts, boolean usePartialCap) {
        String nb = normalizeText(baseVal);
        String nc = normalizeText(candVal);
        if (nb == null || nc == null) return 0;
        if (nb.equalsIgnoreCase(nc)) return exactPts;
        if (usePartialCap && (nb.length() > TEXT_PARTIAL_CAP || nc.length() > TEXT_PARTIAL_CAP)) {
            return 0;
        }
        String nbL = nb.toLowerCase(java.util.Locale.ROOT);
        String ncL = nc.toLowerCase(java.util.Locale.ROOT);
        if (!extractDigitsSignature(nbL).equals(extractDigitsSignature(ncL))) {
            return 0;
        }
        if (hasOpposingActionPair(nbL, ncL) || hasLeadingPrimaryTokenContradiction(nbL, ncL)) {
            return 0;
        }
        if (isSimplePluralPair(nbL, ncL)) {
            return Math.max(partialPts, exactPts - 2);
        }
        if (isLeadingDelimitedSegmentMatch(nbL, ncL)) {
            return Math.min(exactPts - 1, partialPts + 2);
        }
        if (Math.min(nbL.length(), ncL.length()) >= 8) {
            if (ncL.contains(nbL) || nbL.contains(ncL) || boundedLevenshtein(nbL, ncL, 2) <= 2) {
                return partialPts;
            }
        } else if (containsWholeWordPhrase(nbL, ncL)) {
            return partialPts;
        }
        return scoreMeaningfulTokenDice(nbL, ncL, partialPts);
    }

    /** Returns true when an ID matches known framework auto-generation, UUID, or high-digit churn patterns. */
    public static boolean isAutoGeneratedId(String id) {
        return Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId(id);
    }

    /** Public helper for BaselineStore corroborated unique-ID checks. */
    public static boolean textsMatchCorroborating(String baseVal, String candVal) {
        return scoreTextField(baseVal, candVal, 12, 7, false) > 0;
    }

    /**
     * Returns true when a baseline label has >= 2 meaningful leading/trailing words and the shorter
     * candidate contradicts the baseline's leading distinctive token (matching only a trailing word,
     * e.g., "Archive Settings" -> "Settings"). Protects reused sequential slot IDs without
     * blocking prefix truncation like "Sign in to GitHub" -> "Sign in".
     */
    public static boolean hasLeadingPrimaryTokenContradiction(String baseVal, String candVal) {
        String nb = normalizeText(baseVal);
        String nc = normalizeText(candVal);
        if (nb == null || nc == null) return false;
        String nbL = nb.toLowerCase(java.util.Locale.ROOT);
        String ncL = nc.toLowerCase(java.util.Locale.ROOT);
        if (nbL.equals(ncL)) return false;

        java.util.List<String> bToks = meaningfulAlphaTokens(nbL);
        java.util.List<String> cToks = meaningfulAlphaTokens(ncL);
        if (bToks.size() < 2 || cToks.isEmpty()) return false;

        String lead = bToks.get(0);
        if (lead.length() < 4) return false;
        for (String ct : cToks) {
            if (tokensRelated(lead, ct)) return false;
        }
        // Only flag when candidate is instead matching a trailing token of baseline
        String cFirst = cToks.get(0);
        for (int i = 1; i < bToks.size(); i++) {
            if (tokensRelated(bToks.get(i), cFirst)) {
                return true;
            }
        }
        return false;
    }

    private static java.util.List<String> meaningfulAlphaTokens(String lower) {
        // callers pass toLowerCase(Locale.ROOT) text: TOKEN_SPLIT's camel-case lookarounds need ASCII [A-Z] and cannot
        // match, so splitting on runs of [-_\s] gives the same tokens in the same order
        java.util.List<String> out = new java.util.ArrayList<>();
        int n = lower.length(), i = 0;
        while (i < n) {
            while (i < n && isTokenSeparator(lower.charAt(i))) i++;
            int start = i;
            while (i < n && !isTokenSeparator(lower.charAt(i))) i++;
            if (i > start) {
                String w = lower.substring(start, i).trim();
                if (w.length() >= 3) out.add(w);
            }
        }
        return out;
    }

    private static boolean isTokenSeparator(char c) {
        return c == '-' || c == '_' || isRegexSpace(c);
    }

    private static boolean tokensRelated(String a, String b) {
        if (a.equals(b)) return true;
        int minLen = Math.min(a.length(), b.length());
        if (minLen >= 4) {
            return a.startsWith(b.substring(0, 4)) || b.startsWith(a.substring(0, 4))
                    || a.contains(b) || b.contains(a);
        }
        return false;
    }

    /**
     * Exempts dynamic numeric count changes (e.g., "976,000+ items" -> "1,048,000+ items")
     * ONLY when both a non-auto-generated exact ID AND a strongly matching href corroborate identity.
     */
    public static boolean isDynamicCountWithStrongIdAndHrefMatch(ElementFingerprint baseline,
                                                                 java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        String bId = baseline.id != null ? baseline.id.trim() : null;
        String cId = asStr(attrs.get("id"));
        if (!isNonBlank(bId) || !isNonBlank(cId) || isAutoGeneratedId(bId)) return false;
        if (!bId.equals(cId.trim())) return false;
        if (!isNonBlank(baseline.href)) return false;
        String cHref = asStr(attrs.get("href"));
        if (!isNonBlank(cHref)) return false;
        return scoreHrefValues(baseline.href, cHref) >= 15;
    }

    private static int scoreHrefValues(String baseHref, String candHref) {
        if (baseHref.equals(candHref)) return 20;
        if (!isNonBlank(candHref)) return 0;
        String h1 = normalizeHrefPath(baseHref);
        String h2 = normalizeHrefPath(candHref);
        boolean bothHaveQuery = baseHref.indexOf('?') >= 0 && candHref.indexOf('?') >= 0;
        if (h1.equals(h2) && !bothHaveQuery && !GENERIC_PATHS.contains(h1)) {
            return 20;
        }
        double hJac = pathTokenJaccard(baseHref, candHref);
        if (hJac >= 0.75) return 20;
        if (hJac >= 0.35) return (int) Math.round(15.0 * hJac);
        if (candHref.contains(baseHref) || baseHref.contains(candHref)) return 10;
        return 0;
    }

    private static java.util.Set<String> rareClassBaseTokens(String baseClassStr) {
        java.util.Set<String> bToks = new java.util.HashSet<>();
        for (String p : WS_SPLIT.split(baseClassStr)) {
            String t = p.strip().toLowerCase(java.util.Locale.ROOT);
            if (t.length() >= 4) bToks.add(t);
        }
        return bToks;
    }

    private static double rareClassJaccard(java.util.Set<String> bToks, String candRareStr) {
        java.util.Set<String> cRare = new java.util.HashSet<>();
        for (String p : WS_SPLIT.split(candRareStr)) {
            String t = p.strip().toLowerCase(java.util.Locale.ROOT);
            if (!t.isEmpty()) cRare.add(t);
        }
        if (cRare.isEmpty()) return 0.0;
        if (bToks.isEmpty()) return 0.0;
        int inter = 0;
        for (String t : cRare) {
            if (bToks.contains(t)) inter++;
        }
        if (inter == 0) return 0.0;
        return (double) inter / (double) Math.max(cRare.size(), Math.min(bToks.size(), cRare.size() + 2));
    }

    private void scoreStructuralContext(StructuralContext sc, ScoreAccumulator acc) {
        if (sc == null) return;
        if (isNonBlank(this.parentTag)) {
            acc.dynamicMax += 3;
            if (this.parentTag.equalsIgnoreCase(sc.parentTag)) acc.score += 3;
        }
        if (this.childIndex >= 0 && sc.childIndex >= 0) {
            acc.dynamicMax += 2;
            if (Math.abs(this.childIndex - sc.childIndex) <= 1) acc.score += 2;
        }
        if (isNonBlank(this.prevSiblingTag)) {
            acc.dynamicMax += 2;
            if (this.prevSiblingTag.equalsIgnoreCase(sc.prevSiblingTag)) acc.score += 2;
        }
        if (isNonBlank(this.nextSiblingTag)) {
            acc.dynamicMax += 2;
            if (this.nextSiblingTag.equalsIgnoreCase(sc.nextSiblingTag)) acc.score += 2;
        }
    }

    private static String asStr(Object o) { return o != null ? o.toString() : null; }

    private static String firstVisibleLabel(ElementFingerprint fp) {
        if (fp == null) return null;
        if (isNonBlank(fp.text)) return fp.text;
        if (isNonBlank(fp.ariaLabel)) return fp.ariaLabel;
        if (isNonBlank(fp.placeholder)) return fp.placeholder;
        if (isNonBlank(fp.label)) return fp.label;
        return fp.alt;
    }

    private static String firstVisibleLabel(java.util.Map<String, Object> attrs) {
        if (attrs == null) return null;
        String t = asStr(attrs.get("text"));
        if (isNonBlank(t)) return t;
        String al = asStr(attrs.get("aria-label"));
        if (isNonBlank(al)) return al;
        String ph = asStr(attrs.get("placeholder"));
        if (isNonBlank(ph)) return ph;
        String lb = asStr(attrs.get("label"));
        if (isNonBlank(lb)) return lb;
        return asStr(attrs.get("alt"));
    }

    /**
     * Returns true when both baseline and candidate expose a visible label with non-empty numeric
     * tokens that contradict (e.g., "Order #1042" vs "Order #1043", "Row 1" vs "Row 2").
     */
    public static boolean hasNumericIdentifierContradiction(ElementFingerprint baseline,
                                                            java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        String bLbl = normalizeText(firstVisibleLabel(baseline));
        String cLbl = normalizeText(firstVisibleLabel(attrs));
        if (bLbl == null || cLbl == null) return false;
        String bSig = extractDigitsSignature(bLbl);
        String cSig = extractDigitsSignature(cLbl);
        return !bSig.isEmpty() && !cSig.isEmpty() && !bSig.equals(cSig);
    }

    /** Returns true when both baseline and candidate expose non-empty visible text/labels with zero overlap. */
    public static boolean hasVisibleTextContradiction(ElementFingerprint baseline,
                                                      java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        String ctag = asStr(attrs.get("tag"));
        String ctype = asStr(attrs.get("type"));
        String crole = asStr(attrs.get("role"));
        if (isEditableControl(ctag, ctype, crole)) {
            String bPh = normalizeText(baseline.placeholder != null ? baseline.placeholder : baseline.ariaLabel);
            String cPh = normalizeText(asStr(attrs.get("placeholder")));
            if (cPh == null) cPh = normalizeText(asStr(attrs.get("aria-label")));
            if (bPh != null && cPh != null) {
                return !textsMatchCorroborating(bPh, cPh) && baseline.baseWordJaccard(bPh, cPh) == 0.0;
            }
            return false;
        }
        String bText = normalizeText(baseline.text);
        if (bText != null) {
            String cText = normalizeText(asStr(attrs.get("text")));
            if (cText == null) cText = normalizeText(asStr(attrs.get("aria-label")));
            if (cText == null) return false;
            return (!textsMatchCorroborating(bText, cText) && baseline.baseWordJaccard(bText, cText) == 0.0)
                    || hasLeadingPrimaryTokenContradiction(bText, cText);
        }
        String bAria = normalizeText(baseline.ariaLabel);
        if (bAria != null) {
            String cAria = normalizeText(asStr(attrs.get("aria-label")));
            if (cAria == null) cAria = normalizeText(asStr(attrs.get("text")));
            if (cAria == null) return false;
            return !textsMatchCorroborating(bAria, cAria) && baseline.baseWordJaccard(bAria, cAria) == 0.0;
        }
        return false;
    }

    /** Returns true when a baseline carries an auto-generated ID and candidate visible text contradicts baseline. */
    public static boolean isRecycledAutoIdContradiction(ElementFingerprint baseline,
                                                          java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null || !isNonBlank(baseline.id)) return false;
        if (!baseline.baseIdAutoGenerated()) return false;
        return hasVisibleTextContradiction(baseline, attrs);
    }

    /**
     * Fuzzy identifier match for id/name drift. True when EITHER token-Jaccard ≥ 0.5 (rename across
     * naming conventions, e.g. {@code loginBtn}↔{@code login-btn}) OR normalized Levenshtein ratio
     * ≥ 0.82 (typo/char drift, e.g. {@code usrname}↔{@code username}), provided numeric signatures
     * do not contradict ({@code r1-link} vs {@code r2-link} must reject).
     */
    private static boolean fuzzyIdMatch(java.util.Set<String> selfTokens, String self, String candidate) {
        if (candidate == null || candidate.isBlank()) return false;
        String dSelf = extractDigitsSignature(self);
        String dCand = extractDigitsSignature(candidate);
        if (!dSelf.isEmpty() && !dCand.isEmpty() && !dSelf.equals(dCand)) return false;
        if (hasSiblingVariantSuffixConflict(self, candidate)) return false;
        if (jaccard(selfTokens, candidate) >= 0.5) return true;
        return levenshteinRatio(self.toLowerCase(java.util.Locale.ROOT), candidate.toLowerCase(java.util.Locale.ROOT)) >= 0.82;
    }

    /** Similarity ratio in [0,1] = 1 - editDistance/maxLen. Bounded O(min·max); inputs are short ids. */
    private static double levenshteinRatio(String a, String b) {
        if (a == null || b == null) return 0.0;
        int la = a.length(), lb = b.length();
        if (la == 0 && lb == 0) return 1.0;
        if (la == 0 || lb == 0) return 0.0;
        int[] prev = new int[lb + 1];
        int[] cur  = new int[lb + 1];
        for (int j = 0; j <= lb; j++) prev[j] = j;
        for (int i = 1; i <= la; i++) {
            cur[0] = i;
            for (int j = 1; j <= lb; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        int dist = prev[lb];
        return 1.0 - (double) dist / Math.max(la, lb);
    }

    /** Returns the substring after the last {@code sep}, or the input unchanged when absent.
     *  Used for Android resource-id suffix-match (e.g. {@code com.app:id/btn} → {@code btn}). */
    private static String suffixAfter(String s, char sep) {
        if (s == null) return "";
        int i = s.lastIndexOf(sep);
        return (i < 0) ? s : s.substring(i + 1);
    }

    // Precompiled once (was recompiled on every String.split call inside the per-candidate hot loop).
    private static final java.util.regex.Pattern TOKEN_SPLIT =
            java.util.regex.Pattern.compile("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[-_\\s]+");
    private static final java.util.regex.Pattern WS_SPLIT = java.util.regex.Pattern.compile("\\s+");
    // idXPath normalisation and sibling-version checks run per candidate x history entry: compiled once (same regexes as before)
    private static final java.util.regex.Pattern XPATH_OR_SPLIT = java.util.regex.Pattern.compile("\\s*\\|\\|\\s*");
    private static final java.util.regex.Pattern XPATH_TAG_ID_PREFIX = java.util.regex.Pattern.compile("^//[a-zA-Z0-9_-]+\\[@id=");
    private static final java.util.regex.Pattern XPATH_SINGLE_QUOTED_ID = java.util.regex.Pattern.compile("\\[@id='([^']+)'\\]");
    private static final java.util.regex.Pattern VERSION_SUFFIX = java.util.regex.Pattern.compile("(?i)[._-]v\\d+$");
    private static final java.util.regex.Pattern LEADING_SLASHES = java.util.regex.Pattern.compile("^/+");
    // precompiled (String.split / replaceAll compile the same pattern on every call)
    private static final java.util.regex.Pattern NON_ALNUM_RE = java.util.regex.Pattern.compile("[^a-zA-Z0-9]+");
    private static final java.util.regex.Pattern NON_ALNUM_LOWER_RE = java.util.regex.Pattern.compile("[^a-z0-9]+");
    private static final java.util.regex.Pattern CAMEL_BOUNDARY_RE = java.util.regex.Pattern.compile("([a-z0-9])([A-Z])");
    private static final java.util.regex.Pattern UNDERSCORE_DASH_RUN_RE = java.util.regex.Pattern.compile("[_-]+");

    // Cached token sets for THIS baseline's id/name/class — constant across all candidates, so they
    // are computed once instead of N(candidates)×D(history) times. Transient: never serialized by Gson.
    private transient java.util.Set<String> idTokensCache;
    private transient java.util.Set<String> nameTokensCache;
    private transient java.util.Set<String> classTokensCache;

    private java.util.Set<String> idTokens() {
        // immutable copies: built fully before publication, so parallel heals never see a half-filled set
        if (idTokensCache == null) idTokensCache = java.util.Set.copyOf(tokenSet(this.id));
        return idTokensCache;
    }

    private java.util.Set<String> nameTokens() {
        if (nameTokensCache == null) nameTokensCache = java.util.Set.copyOf(tokenSet(this.name));
        return nameTokensCache;
    }

    private java.util.Set<String> classTokens() {
        java.util.Set<String> cached = classTokensCache;
        if (cached == null) {
            java.util.Set<String> built = new java.util.HashSet<>();
            if (this.className != null) {
                for (String p : WS_SPLIT.split(this.className)) {
                    String t = p.strip();
                    if (!t.isEmpty()) built.add(t);
                }
            }
            cached = java.util.Set.copyOf(built);   // filled before it is published (was published empty, then filled)
            classTokensCache = cached;
        }
        return cached;
    }

    // Values derived from THIS baseline's own strings, needed once per scored candidate (N candidates × history depth):
    // each is a pure function of its source string, kept with that exact string so a changed field is recomputed.
    // Transient: never serialized by Gson; immutable holders, so parallel heals see either nothing or a complete value.
    private record Derived<T>(String src, T val) {}
    private transient volatile Derived<Boolean> autoIdMemo;
    private transient volatile Derived<String> idXPathNormMemo;
    private transient volatile java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>> wordSetMemo;
    private transient volatile java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>> rareClassMemo;
    private static final int DERIVED_MEMO_MAX = 64;

    /** {@link #isAutoGeneratedId(String)} of this baseline's id. */
    private boolean baseIdAutoGenerated() {
        String s = this.id;
        Derived<Boolean> m = autoIdMemo;
        if (m != null && m.src() == s) return m.val();
        boolean v = isAutoGeneratedId(s);
        autoIdMemo = new Derived<>(s, v);
        return v;
    }

    /** {@link #normalizeIdXPath(String)} of this baseline's idXPath. */
    private String baseIdXPathNormalized() {
        String s = this.idXPath;
        Derived<String> m = idXPathNormMemo;
        if (m != null && m.src() == s) return m.val();
        String v = normalizeIdXPath(s);
        idXPathNormMemo = new Derived<>(s, v);
        return v;
    }

    private static java.util.Set<String> memoized(java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>> memo,
                                                  String key, java.util.function.Function<String, java.util.Set<String>> f) {
        java.util.Set<String> v = memo.get(key);
        if (v != null) return v;
        if (memo.size() >= DERIVED_MEMO_MAX) memo.clear();
        v = java.util.Set.copyOf(f.apply(key));
        memo.put(key, v);
        return v;
    }

    /** {@link #wordSetJaccard(String, String)} with the word set of {@code baseVal} (a string of this baseline) memoised. */
    private double baseWordJaccard(String baseVal, String candVal) {
        if (baseVal == null || baseVal.isBlank()) return 0.0;   // tokenizeWords -> empty set -> 0.0
        java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>> memo = wordSetMemo;
        if (memo == null) wordSetMemo = memo = new java.util.concurrent.ConcurrentHashMap<>();
        return wordSetJaccard(memoized(memo, baseVal, ElementFingerprint::tokenizeWords), tokenizeWords(candVal));
    }

    /** {@link #rareClassJaccard(String, String)} with the token set of {@code baseClassStr} (a string of this baseline) memoised. */
    private double baseRareClassJaccard(String baseClassStr, String candRareStr) {
        java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>> memo = rareClassMemo;
        if (memo == null) rareClassMemo = memo = new java.util.concurrent.ConcurrentHashMap<>();
        return rareClassJaccard(memoized(memo, baseClassStr, ElementFingerprint::rareClassBaseTokens), candRareStr);
    }

    /**
     * Token-level Jaccard between this baseline's cached token set and a candidate string.
     * "login-btn" vs "loginBtn" → {"login","btn"} vs {"login","btn"} → 1.0
     * Null/blank guard is in callers. Empty-input guard keeps divide-by-zero safe.
     */
    private static double jaccard(java.util.Set<String> ta, String b) {
        if (ta.isEmpty()) return 0.0;
        java.util.Set<String> tb = tokenSet(b);
        if (tb.isEmpty()) return 0.0;
        if (ta.size() == tb.size() && ta.containsAll(tb)) return 1.0;
        int inter = 0;
        for (String t : ta) if (tb.contains(t)) inter++;
        return inter / (double) (ta.size() + tb.size() - inter);   // |∩| / |∪| without extra sets
    }

    private static java.util.Set<String> tokenSet(String s) {
        java.util.Set<String> tokens = new java.util.HashSet<>();
        if (s == null) return tokens;
        for (String p : TOKEN_SPLIT.split(s)) {
            String t = p.strip().toLowerCase(java.util.Locale.ROOT);
            if (!t.isEmpty()) tokens.add(t);
        }
        return tokens;
    }

    /**
     * CSS class set Jaccard similarity. Baseline token set is pre-cached; only one HashSet is
     * allocated per call (for the candidate string), eliminating the 2-alloc hot-path cost.
     * Exact-string equality short-circuits before any allocation — the common stable-class case.
     */
    private static double classJaccard(java.util.Set<String> baseline, String candidateClass) {
        java.util.Set<String> sb = new java.util.HashSet<>();
        for (String p : WS_SPLIT.split(candidateClass)) { String t = p.strip(); if (!t.isEmpty()) sb.add(t); }
        if (baseline.isEmpty() && sb.isEmpty()) return 1.0;
        if (baseline.isEmpty() || sb.isEmpty()) return 0.0;
        if (baseline.size() == sb.size() && baseline.containsAll(sb)) return 1.0;
        int inter = 0;
        for (String t : baseline) if (sb.contains(t)) inter++;
        return inter / (double) (baseline.size() + sb.size() - inter);
    }

    // ──────────────────── Utility Methods ────────────────────

    /**
     * Live reads of a candidate are shared across every scoreSimilarity call of one heal (e.g. one per baseline history
     * entry); outside a heal each call gets its own memo. Weakly keyed by the heal's context.
     */
    private static final java.util.Map<Ellithium.core.ai.context.HealingContext, java.util.Map<WebElement, LiveReads>> READS_BY_HEAL =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static LiveReads liveReadsFor(WebElement candidate) {
        Ellithium.core.ai.context.HealingContext heal = Ellithium.core.ai.context.HealingContext.currentOptional().orElse(null);
        if (heal == null || candidate == null) return new LiveReads(candidate);
        return READS_BY_HEAL.computeIfAbsent(heal, k -> java.util.Collections.synchronizedMap(new java.util.HashMap<>()))
                .computeIfAbsent(candidate, LiveReads::new);
    }

    /** Per-call read-through memo over the live reads of one candidate (same values and null-on-failure as before). */
    private static final class LiveReads {
        private final WebElement element;
        private final java.util.Map<String, String> attrs = new java.util.HashMap<>();
        private String tag, text;
        private boolean tagRead, textRead;

        LiveReads(WebElement element) { this.element = element; }

        String attr(String name) {
            if (attrs.containsKey(name)) return attrs.get(name);
            String v = safeGetAttribute(element, name);
            attrs.put(name, v);
            return v;
        }

        String tag() {
            if (!tagRead) { tag = safeGetTag(element); tagRead = true; }
            return tag;
        }

        String text() {
            if (!textRead) { text = safeGetText(element); textRead = true; }
            return text;
        }
    }

    private static String safeGetAttribute(WebElement element, String attribute) {
        try {
            String val = element.getAttribute(attribute);
            return (val != null && !val.isEmpty()) ? val : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String safeGetTag(WebElement element) {
        try {
            return element.getTagName().toLowerCase(java.util.Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /** Tag name with original case preserved — required for case-sensitive Appium widget classes. */
    private static String safeGetRawTag(WebElement element) {
        try {
            return element.getTagName();
        } catch (Exception e) {
            return null;
        }
    }

    private static String safeGetText(WebElement element) {
        try {
            String t = element.getText();
            return (t != null && t.length() > TEXT_CAP) ? t.substring(0, TEXT_CAP) : t;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** Escapes a value for interpolation inside a single-quoted CSS attribute selector. */
    private static String cssEsc(String v) {
        return v.replace("\\", "\\\\").replace("'", "\\'");
    }

    /**
     * Reconstructs the best possible By locator for a given WebElement.
     * Priority: id > name > data-testid > css class > xpath.
     *
     * @param element The element to build a locator for
     * @return A By locator that can reach this element
     */
    public static By reconstructLocator(WebElement element) {
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            String accId = safeGetAttribute(element, "accessibility-id");
            if (accId == null || accId.isBlank()) accId = safeGetAttribute(element, "content-desc");
            if (isNonBlank(accId)) return io.appium.java_client.AppiumBy.accessibilityId(accId);

            String resId = safeGetAttribute(element, "resource-id");
            if (isNonBlank(resId)) return io.appium.java_client.AppiumBy.id(resId);

            String id = safeGetAttribute(element, "id");
            if (isNonBlank(id)) return By.id(id);

            String name = safeGetAttribute(element, "name");
            if (isNonBlank(name)) return By.name(name);

            String dataTestId = safeGetAttribute(element, "data-testid");
            if (isNonBlank(dataTestId)) return By.cssSelector("[data-testid='" + cssEsc(dataTestId) + "']");
            String dataTest = safeGetAttribute(element, "data-test");
            if (isNonBlank(dataTest)) return By.cssSelector("[data-test='" + cssEsc(dataTest) + "']");
            String dataCy = safeGetAttribute(element, "data-cy");
            if (isNonBlank(dataCy)) return By.cssSelector("[data-cy='" + cssEsc(dataCy) + "']");
            String dataQa = safeGetAttribute(element, "data-qa");
            if (isNonBlank(dataQa)) return By.cssSelector("[data-qa='" + cssEsc(dataQa) + "']");

            String ariaLabel = safeGetAttribute(element, "aria-label");
            if (isNonBlank(ariaLabel)) return By.cssSelector("[aria-label='" + cssEsc(ariaLabel) + "']");

            // Native widget classes are case-sensitive (android.widget.Button, XCUIElementTypeButton),
            // so read the RAW tag — never the lowercased web tag — and emit xpath-by-class
            // (valid on UiAutomator2/XCUITest; CSS is not supported there).
            String rawTag = safeGetRawTag(element);
            if (isNativeWidgetClass(rawTag)) return By.xpath("//" + rawTag);

            String tag = safeGetTag(element);
            String cls = safeGetAttribute(element, "class");
            if (isNonBlank(tag) && isNonBlank(cls)) {
                String firstClass = cls.split("\\s+")[0];
                if (isCssSafeIdentifier(firstClass)) return By.cssSelector(tag + "." + firstClass);
            }
            if (isNonBlank(tag)) return By.tagName(tag);
            return null;
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    /**
     * {@link #reconstructLocator(WebElement)} over values the capture already read (same precedence and escaping).
     * {@code rawTag} supplies the case-sensitive tag for native widget classes, read only when that step is reached;
     * null on web pages (web tags never carry native widget class names).
     */
    private static By reconstructFromCaptured(ElementFingerprint fp, java.util.function.Supplier<String> rawTag) {
        if (isNonBlank(fp.accessibilityId)) return io.appium.java_client.AppiumBy.accessibilityId(fp.accessibilityId);
        if (isNonBlank(fp.resourceId)) return io.appium.java_client.AppiumBy.id(fp.resourceId);
        if (isNonBlank(fp.id)) return By.id(fp.id);
        if (isNonBlank(fp.name)) return By.name(fp.name);
        if (isNonBlank(fp.dataTestId)) return By.cssSelector("[data-testid='" + cssEsc(fp.dataTestId) + "']");
        if (isNonBlank(fp.dataTest)) return By.cssSelector("[data-test='" + cssEsc(fp.dataTest) + "']");
        if (isNonBlank(fp.dataCy)) return By.cssSelector("[data-cy='" + cssEsc(fp.dataCy) + "']");
        if (isNonBlank(fp.dataQa)) return By.cssSelector("[data-qa='" + cssEsc(fp.dataQa) + "']");
        if (isNonBlank(fp.ariaLabel)) return By.cssSelector("[aria-label='" + cssEsc(fp.ariaLabel) + "']");
        if (rawTag != null) {
            Ellithium.core.execution.listener.seleniumListener.suppressLogging();
            try {
                String raw = rawTag.get();
                if (isNativeWidgetClass(raw)) return By.xpath("//" + raw);
            } finally {
                Ellithium.core.execution.listener.seleniumListener.resumeLogging();
            }
        }
        String tag = fp.tagName;
        String cls = fp.className;
        if (isNonBlank(tag) && isNonBlank(cls)) {
            String firstClass = cls.split("\\s+")[0];
            if (isCssSafeIdentifier(firstClass)) return By.cssSelector(tag + "." + firstClass);
        }
        if (isNonBlank(tag)) return By.tagName(tag);
        return null;
    }

    /** Appium native widget class (android.widget.* / android.view.* / XCUIElementType*) — not a CSS tag. */
    static boolean isNativeWidgetClass(String tag) {
        if (!isNonBlank(tag)) return false;
        return tag.indexOf('.') >= 0 || tag.startsWith("XCUIElementType");
    }

    /** True when the token is a valid bare CSS class identifier (no :, /, ., spaces, etc.). */
    static boolean isCssSafeIdentifier(String token) {
        return Ellithium.core.ai.locators.LocatorTechniques.isCssSafeIdentifier(token);
    }

    // ──────────────────── Getters ────────────────────

    public String getLocatorKey() { return locatorKey; }
    public String getHealedLocatorKey() { return healedLocatorKey; }
    public String getTagName() { return tagName; }
    public String getId() { return id; }
    public String getName() { return name; }
    public String getType() { return type; }
    public String getClassName() { return className; }
    public String getText() { return text; }
    public String getAriaLabel() { return ariaLabel; }
    public String getPlaceholder() { return placeholder; }
    public String getHref() { return href; }
    public String getValue() { return value; }
    public String getRole() { return role; }
    public String getDataTestId() { return dataTestId; }
    public String getDataTest()   { return dataTest; }
    public String getDataCy()     { return dataCy; }
    public String getDataQa()     { return dataQa; }
    public String getTitle()      { return title; }
    public String getLabel()      { return label; }
    public java.util.Map<String, String> getCustomDataAttrs() { return customDataAttrs; }
    public String getNearestHeading() { return nearestHeading; }
    public String getAncestorLabel() { return ancestorLabel; }
    public int getDupCount() { return dupCount; }
    public int getDupOrdinal() { return dupOrdinal; }

    /**
     * The unified attribute channel: the persisted bag unioned with the legacy named fields, so baselines stored before the
     * bag existed keep working (JSON/SQLite stay backward compatible).
     */
    public AttrBag bag() {
        AttrBag b = bagCache;
        if (b == null) {
            AttrBag.Builder bb = new AttrBag.Builder();
            bb.add("id", id).add("name", name);
            bb.add("data-testid", dataTestId).add("data-test", dataTest).add("data-cy", dataCy).add("data-qa", dataQa); // legacy fields
            bb.addAll(customDataAttrs).addAll(attrBag);
            b = bb.build();
            bagCache = b;
        }
        return b;
    }
    public String getResourceId() { return resourceId; }
    public String getAccessibilityId() { return accessibilityId; }
    public String getContentDesc() { return contentDesc; }

    /**
     * True when the baseline carries at least one strong-identity anchor (id / name / data-testid /
     * resource-id / accessibility-id). When false the fingerprint's only evidence is weak signals
     * (tag/class/role/text), so a match score normalises over a tiny denominator and a 0.60 is far
     * weaker proof than the same 0.60 backed by a stable id — callers should raise the accept bar.
     */
    public boolean hasStrongIdentity() {
        return isNonBlank(id) || isNonBlank(name) || isNonBlank(dataTestId)
                || isNonBlank(dataTest) || isNonBlank(dataCy) || isNonBlank(dataQa)
                || (customDataAttrs != null && !customDataAttrs.isEmpty())
                || isNonBlank(resourceId) || isNonBlank(accessibilityId);
    }
    public String getParentTag() { return parentTag; }
    public int getChildIndex() { return childIndex; }
    public String getPrevSiblingTag() { return prevSiblingTag; }
    public String getNextSiblingTag() { return nextSiblingTag; }
    public long getLastSeenEpoch() { return lastSeenEpoch; }
    public String getPageUrl() { return pageUrl; }

    /**
     * Redacts secret query / fragment parameters from the stored page URL (baselines written before the URL was redacted at capture);
     * true when it changed.
     */
    public boolean redactPageUrl() {
        String safe = Ellithium.core.ai.security.PIIBoundary.redactUrl(pageUrl);
        if (java.util.Objects.equals(safe, pageUrl)) return false;
        pageUrl = safe;
        return true;
    }
    public int getX() { return x; }
    public int getY() { return y; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public boolean hasCoordinates() { return x >= 0 && y >= 0; }

    /**
     * Computes Euclidean distance between this baseline and candidate coordinates.
     * Returns -1.0 if either baseline or candidate does not have valid coordinates.
     */
    public double distanceTo(int candidateX, int candidateY) {
        if (!hasCoordinates() || candidateX < 0 || candidateY < 0) return -1.0;
        double dx = (double) this.x - candidateX;
        double dy = (double) this.y - candidateY;
        return Math.sqrt(dx * dx + dy * dy);
    }

    /**
     * Bounded positive spatial proximity bonus (0.0 to 0.06).
     * If candidate is within 100px, scales linearly from +0.06 (at 0px) to +0.0 (at 100px).
     * Strictly zero penalty is returned if candidate is further than 100px, or if either baseline
     * or candidate lacks coordinates. Ensures layout shifts or responsive reflows never cause false rejections.
     */
    public double calculateSpatialBonus(int candidateX, int candidateY) {
        if (!hasCoordinates() || candidateX < 0 || candidateY < 0) return 0.0;
        try {
            double dist = distanceTo(candidateX, candidateY);
            if (dist >= 0.0 && dist <= 100.0) {
                return (1.0 - (dist / 100.0)) * 0.06;
            }
        } catch (Exception ignored) {}
        return 0.0;
    }

    public java.util.List<String> getIframeChain() {
        return iframeChain != null ? iframeChain : java.util.List.of();
    }
    public boolean isInsideIframe() { return iframeChain != null && !iframeChain.isEmpty(); }

    /**
     * Switches {@code driver} into the iframe chain recorded at capture time.
     * Returns {@code true} if any frame switch was made (caller must call
     * {@code driver.switchTo().defaultContent()} after the operation).
     * Returns {@code false} if the chain is empty (no switch needed, top frame).
     */
    public boolean enterIframeContext(org.openqa.selenium.WebDriver driver) {
        if (!isInsideIframe()) return false;
        try {
            // the chain is recorded from the top document; callers are usually already inside the frame
            driver.switchTo().defaultContent();
            for (String frame : iframeChain) {
                if (frame.startsWith(":")) {
                    int idx = Integer.parseInt(frame.substring(1));
                    driver.switchTo().frame(idx);
                } else {
                    driver.switchTo().frame(frame);
                }
            }
            return true;
        } catch (Exception e) {
            try { driver.switchTo().defaultContent(); } catch (Exception ignored) {}
            return false;
        }
    }

    public String getAlt() { return alt; }
    public void setAlt(String alt) { this.alt = alt; }
    public String getLandmark() { return landmark; }
    public void setLandmark(String landmark) { this.landmark = landmark; }
    public String getFormId() { return formId; }
    public void setFormId(String formId) { this.formId = formId; }
    public String getRareClasses() { return rareClasses; }
    public void setRareClasses(String rareClasses) { this.rareClasses = rareClasses; }
    /** Pixel-free icon signature tokens (space separated), or null when the element has no visible icon identity. */
    public String getIconSig() { return iconSig; }
    public void setIconSig(String iconSig) { this.iconSig = iconSig; }
    public String getNeighborText() { return neighborText; }
    public void setNeighborText(String neighborText) { this.neighborText = neighborText; }
    public String getIdXPath() { return idXPath; }
    public void setIdXPath(String idXPath) { this.idXPath = idXPath; }
    public String getColHeader() { return colHeader; }
    public void setColHeader(String colHeader) { this.colHeader = colHeader; }
    public int getColIndex() { return colIndex; }
    public void setColIndex(int colIndex) { this.colIndex = colIndex; }
    public String getRowKey() { return rowKey; }
    public void setRowKey(String rowKey) { this.rowKey = rowKey; }

    /** True when element carries semantic table/grid anchors usable even without unique IDs or text. */
    public boolean hasGridAnchors() {
        return isNonBlank(colHeader) || (isNonBlank(rowKey) && !rowKey.startsWith("row:"));
    }

    private static final java.util.Set<String> STOP_WORDS = java.util.Set.of(
            "the", "a", "an", "of", "to", "for", "and", "or", "in", "on", "at", "by",
            "with", "from", "your", "our", "all", "is", "are", "this", "that"
    );

    private static final String[][] OPPOSING_ACTION_PAIRS = {
            {"in", "out"}, {"in", "up"}, {"up", "down"}, {"on", "off"}, {"add", "remove"}, {"add", "delete"},
            {"open", "close"}, {"show", "hide"}, {"start", "stop"}, {"import", "export"},
            {"next", "prev"}, {"next", "previous"}, {"next", "back"}, {"enable", "disable"},
            {"accept", "reject"}, {"allow", "deny"}, {"subscribe", "unsubscribe"},
            {"save", "cancel"}, {"save", "discard"}, {"archive", "publish"}, {"draft", "publish"},
            {"login", "logout"}, {"signin", "signout"}, {"signin", "signup"}
    };

    private static final java.util.Set<String> GENERIC_CLASS_TOKENS = java.util.Set.of(
            "button", "buttons", "btn", "action", "actions", "order", "orders", "primary", "secondary",
            "header", "footer", "nav", "navigation", "navbar", "menu", "item", "items", "link", "links",
            "icon", "icons", "title", "label", "input", "form", "card", "panel", "active", "selected",
            "disabled", "wrapper", "container", "content", "inner", "outer", "cell", "row",
            "rows", "cols", "column", "list", "group", "widget", "component", "module", "block", "text",
            "flex", "grid", "inline", "hidden", "relative", "absolute", "fixed", "sticky", "static",
            "rounded", "shadow", "truncate", "clearfix"
    );

    private static final java.util.regex.Pattern UTILITY_CLASS_PREFIX_RE = java.util.regex.Pattern.compile(
            "^(?:flex|grid|block|inline|hidden|relative|absolute|fixed|sticky|static|text|font|bg|"
            + "border|rounded|shadow|opacity|overflow|cursor|pointer|select|transition|duration|ease|"
            + "p|px|py|pt|pb|pl|pr|m|mx|my|mt|mb|ml|mr|w|h|min|max|gap|space|items|justify|self|col|"
            + "row|order|z|top|bottom|left|right|inset|d|ms|me|ps|pe|style-scope|ng|mat|mdc|ant|"
            + "chakra|mui|v|svelte|ember|js|btn|ag)-|^style-scope$",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern CSS_IN_JS_RE = java.util.regex.Pattern.compile(
            "^(?:css|sc|jsx)-[a-z0-9]{4,}$|^_[a-z0-9]{5,}$|__[a-z0-9]{5,}$|^(?:mui|ag)[a-z0-9_-]*$"
            + "|-(?:sc-)?[a-z0-9]*\\d[a-z0-9]*-\\d+$|\\d{3,}",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    // Case-sensitive checks for PascalCase component hashes (UtilityNavListItem-m3qsjd-0) and Styled-Components tokens (dIXbls)
    private static final java.util.regex.Pattern MIXED_CASE_HASH_RE = java.util.regex.Pattern.compile(
            "^[A-Z][A-Za-z0-9_]*-[a-z0-9]{5,}-\\d+$|^[a-z](?=[A-Za-z]{4,7}$)(?:.*[A-Z]{2}|(?:.*[A-Z]){3})");

    /** Partitions structural chrome roles so opposing chrome roles conflict while IDs or banner↔navigation do not. */
    private static int semanticLandmarkGroup(String lm) {
        if (lm == null || lm.isBlank()) return 0;
        String l = lm.trim().toLowerCase(java.util.Locale.ROOT);
        if (l.startsWith("id:")) return 0;
        return switch (l) {
            case "banner", "navigation", "search" -> 1;
            case "contentinfo" -> 2;
            case "dialog", "alertdialog" -> 3;
            default -> 0;
        };
    }

    public static boolean isOpposingSemanticLandmark(String baseLandmark, String candLandmark) {
        int g1 = semanticLandmarkGroup(baseLandmark);
        int g2 = semanticLandmarkGroup(candLandmark);
        return g1 != 0 && g2 != 0 && g1 != g2;
    }

    /** Returns explicit landmark if recorded, else infers chrome landmark from structural idXPath segments. */
    public String effectiveLandmark() {
        String xp = isNonBlank(this.idXPath) ? this.idXPath.toLowerCase(java.util.Locale.ROOT) : "";
        if (isNonBlank(this.landmark)) {
            if ("navigation".equalsIgnoreCase(this.landmark)
                    && (xp.contains("/footer[") || xp.contains("/footer/"))) {
                return "contentinfo";
            }
            return this.landmark;
        }
        if (xp.isEmpty()) return null;
        if (xp.contains("/footer[") || xp.contains("/footer/")) return "contentinfo";
        if (xp.contains("/dialog[") || xp.contains("/dialog/")) return "dialog";
        if (xp.contains("/nav[") || xp.contains("/nav/")) return "navigation";
        if (xp.contains("/header[") || xp.contains("/header/")) return "banner";
        return null;
    }

    /** False only when a baseline lacks every text/ID/href/semantic-class attribute (e.g., bare tag-only baseline). */
    public boolean hasDistinguishingIdentity() {
        if (isNonBlank(text) || isNonBlank(id) || isNonBlank(name)
                || isNonBlank(dataTestId) || isNonBlank(dataTest) || isNonBlank(dataCy) || isNonBlank(dataQa)
                || isNonBlank(resourceId) || isNonBlank(accessibilityId) || isNonBlank(contentDesc)
                || isNonBlank(ariaLabel) || isNonBlank(placeholder) || isNonBlank(title) || isNonBlank(label)
                || isNonBlank(href) || isNonBlank(alt) || isNonBlank(rowKey) || isNonBlank(colHeader)) {
            return true;
        }
        if (customDataAttrs != null && !customDataAttrs.isEmpty()) return true;
        return !filterSemanticClassTokens(className, 1).isEmpty();
    }

    public static boolean hasOpposingFormId(ElementFingerprint baseline, java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null || !isNonBlank(baseline.formId)) return false;
        String bf = baseline.formId.trim().toLowerCase(java.util.Locale.ROOT);
        String cf = asStr(attrs.get("form-id"));
        if (cf == null) cf = asStr(attrs.get("formId"));
        if (!isNonBlank(cf)) return false;
        cf = cf.trim().toLowerCase(java.util.Locale.ROOT);
        if (isAutoGeneratedId(bf) || isAutoGeneratedId(cf)) return false;
        return !bf.equals(cf);
    }

    /** Rejects sibling variant ID pairs such as {@code save-a} vs {@code save-b} or {@code tab-left} vs {@code tab-right}. */
    public static boolean hasSiblingVariantSuffixConflict(String idA, String idB) {
        if (!isNonBlank(idA) || !isNonBlank(idB)) return false;
        String a = idA.trim();
        String b = idB.trim();
        if (a.equalsIgnoreCase(b)) return false;
        String baseA = VERSION_SUFFIX.matcher(a).replaceFirst("");
        String baseB = VERSION_SUFFIX.matcher(b).replaceFirst("");
        boolean bothVersionTagged = !baseA.equals(a) && !baseB.equals(b);
        String da = extractDigitsSignature(bothVersionTagged ? baseA : a);
        String db = extractDigitsSignature(bothVersionTagged ? baseB : b);
        if (!da.isEmpty() && !db.isEmpty() && !da.equals(db)) return true;
        String[] ta = TOKEN_SPLIT.split(a.toLowerCase(java.util.Locale.ROOT));
        String[] tb = TOKEN_SPLIT.split(b.toLowerCase(java.util.Locale.ROOT));
        if (ta.length >= 2 && ta.length == tb.length) {
            int diffIdx = -1;
            int diffs = 0;
            for (int i = 0; i < ta.length; i++) {
                if (!ta[i].equals(tb[i])) {
                    diffIdx = i;
                    diffs++;
                }
            }
            if (diffs == 1) {
                String va = ta[diffIdx];
                String vb = tb[diffIdx];
                if (va.length() == 1 && vb.length() == 1) return true;
                if ((va.equals("left") && vb.equals("right")) || (va.equals("right") && vb.equals("left"))
                        || (va.equals("prev") && vb.equals("next")) || (va.equals("next") && vb.equals("prev"))
                        || (va.equals("top") && vb.equals("bottom")) || (va.equals("bottom") && vb.equals("top"))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static java.util.List<String> filterSemanticClassTokens(String classStr, int maxTokens) {
        if (classStr == null || classStr.isBlank() || maxTokens <= 0) return java.util.Collections.emptyList();
        java.util.List<String> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String tk : WS_SPLIT.split(classStr.trim())) {
            if (tk.length() < 3 || tk.length() > 48) continue;
            if (CSS_IN_JS_RE.matcher(tk).find()) continue;
            if (MIXED_CASE_HASH_RE.matcher(tk).find()) continue;
            if (UTILITY_CLASS_PREFIX_RE.matcher(tk).find()) continue;
            String clean = UNDERSCORE_DASH_RUN_RE.matcher(tk).replaceAll(" ").toLowerCase(java.util.Locale.ROOT).trim();
            if (clean.length() < 3 || GENERIC_CLASS_TOKENS.contains(clean)) continue;
            if (seen.add(clean)) {
                out.add(clean);
                if (out.size() >= maxTokens) break;
            }
        }
        return out;
    }

    public static double semanticClassJaccard(String classA, String classB) {
        java.util.List<String> listA = filterSemanticClassTokens(classA, 8);
        java.util.List<String> listB = filterSemanticClassTokens(classB, 8);
        if (listA.isEmpty() || listB.isEmpty()) return 0.0;
        java.util.Set<String> setA = new java.util.HashSet<>(listA);
        int inter = 0;
        boolean hasDistinctiveShared = false;
        for (String b : listB) {
            if (setA.contains(b)) {
                inter++;
                if (b.length() >= 5) hasDistinctiveShared = true;
            }
        }
        if (inter == 0 || !hasDistinctiveShared) return 0.0;
        return (double) inter / (double) Math.max(listA.size(), listB.size());
    }

    public static boolean hasOpposingActionPair(String textA, String textB) {
        java.util.Set<String> rawA = extractRawWords(textA);
        java.util.Set<String> rawB = extractRawWords(textB);
        if (rawA.isEmpty() || rawB.isEmpty()) return false;
        for (String[] pair : OPPOSING_ACTION_PAIRS) {
            boolean a0 = rawA.contains(pair[0]), a1 = rawA.contains(pair[1]);
            boolean b0 = rawB.contains(pair[0]), b1 = rawB.contains(pair[1]);
            if ((a0 && b1 && !b0 && !a1) || (a1 && b0 && !b1 && !a0)) {
                return true;
            }
        }
        return false;
    }

    private static java.util.Set<String> extractRawWords(String s) {
        java.util.Set<String> set = new java.util.HashSet<>();
        if (s == null || s.isBlank()) return set;
        // identical to NON_ALNUM_LOWER_RE.split(lower-case(s)) keeping parts of length >= 2
        addAsciiAlnumRuns(s.toLowerCase(java.util.Locale.ROOT), false, 2, set);
        return set;
    }

    /** True when both elements carry visible text (>=3 chars) that earns 0 text-field similarity points. */
    public static boolean hasZeroTextSimilarityOnLabeledPair(ElementFingerprint baseline,
                                                             java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        String bText = normalizeText(baseline.text);
        String cText = normalizeText(asStr(attrs.get("text")));
        if (bText == null || cText == null || bText.length() < 3 || cText.length() < 3) return false;
        return scoreTextField(bText, cText, 12, 7, false) == 0;
    }

    /**
     * Returns true when a unique identifying attribute (non-auto id, name, href, aria-label, or
     * placeholder) corroborates the candidate against the baseline.
     */
    public static boolean hasCorroboratingUniqueAttribute(ElementFingerprint baseline,
                                                          java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        String cId = asStr(attrs.get("id"));
        if (isNonBlank(baseline.id) && !baseline.baseIdAutoGenerated() && isNonBlank(cId)
                && baseline.id.trim().equalsIgnoreCase(cId.trim())) {
            return true;
        }
        String cName = asStr(attrs.get("name"));
        if (isNonBlank(baseline.name) && isNonBlank(cName)
                && baseline.name.trim().equalsIgnoreCase(cName.trim())) {
            return true;
        }
        String cHref = asStr(attrs.get("href"));
        if (isNonBlank(baseline.href) && isNonBlank(cHref)
                && scoreHrefValues(baseline.href, cHref) >= 10) {
            return true;
        }
        String cAria = asStr(attrs.get("aria-label"));
        if (isNonBlank(baseline.ariaLabel) && isNonBlank(cAria)
                && textsMatchCorroborating(baseline.ariaLabel, cAria)) {
            return true;
        }
        String cPh = asStr(attrs.get("placeholder"));
        return isNonBlank(baseline.placeholder) && isNonBlank(cPh)
                && textsMatchCorroborating(baseline.placeholder, cPh);
    }

    private static final java.util.Set<String> COLLECTION_ROLES = java.util.Set.of(
            "grid", "treegrid", "gridcell", "row", "rowgroup", "table", "listbox", "option", "treeitem"
    );

    private static boolean containsCollectionMarkerToken(String raw) {
        if (!isNonBlank(raw)) return false;
        for (String tok : raw.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (tok.isEmpty()) continue;
            if (tok.contains("grid") || tok.equals("cell") || tok.endsWith("cell")
                    || tok.equals("row") || tok.equals("rows")
                    || tok.equals("table") || tok.equals("tbody") || tok.equals("datagrid")
                    || tok.equals("record") || tok.equals("records")
                    || tok.equals("tile") || tok.equals("card")
                    || tok.equals("listbox") || tok.equals("option")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true when element or parent ARIA roles or CSS/ID naming conventions indicate a
     * structured collection/grid/table record container rather than a navigation chrome bar.
     */
    public static boolean hasCollectionContainerMarker(String tag, String cls, String role,
                                                       String parentId, String parentCls, String parentRole) {
        String r = isNonBlank(role) ? role.trim().toLowerCase(java.util.Locale.ROOT) : "";
        String pr = isNonBlank(parentRole) ? parentRole.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (COLLECTION_ROLES.contains(r) || COLLECTION_ROLES.contains(pr)) {
            return true;
        }
        if ("tr".equalsIgnoreCase(tag) || "td".equalsIgnoreCase(tag) || "th".equalsIgnoreCase(tag)
                || "li".equalsIgnoreCase(tag) || "option".equalsIgnoreCase(tag)) {
            return containsCollectionMarkerToken(cls) || containsCollectionMarkerToken(parentId)
                    || containsCollectionMarkerToken(parentCls);
        }
        return containsCollectionMarkerToken(cls) || containsCollectionMarkerToken(parentId)
                || containsCollectionMarkerToken(parentCls);
    }

    /**
     * Returns true when baseline, candidate, and at least two siblings share a common template token
     * (e.g., "Invoice" in "Alpha Invoice" / "Beta Invoice" / "Gamma Invoice") while baseline carries
     * a differentiating token absent from both the candidate and every sibling.
     */
    public static boolean isRepeatedTemplateSeriesContradiction(String baseText, String candText,
                                                               java.util.List<String> siblingTexts) {
        if (!isNonBlank(baseText) || !isNonBlank(candText) || siblingTexts == null || siblingTexts.size() < 2) {
            return false;
        }
        String nb = normalizeText(baseText);
        String nc = normalizeText(candText);
        if (nb == null || nc == null) return false;
        java.util.Set<String> bToks = extractMeaningfulWords(nb.toLowerCase(java.util.Locale.ROOT), true);
        java.util.Set<String> cToks = extractMeaningfulWords(nc.toLowerCase(java.util.Locale.ROOT), true);
        if (bToks.isEmpty() || cToks.isEmpty()) return false;

        java.util.Set<String> shared = new java.util.HashSet<>(bToks);
        shared.retainAll(cToks);
        if (shared.isEmpty()) return false;

        java.util.Set<String> diffBase = new java.util.HashSet<>(bToks);
        diffBase.removeAll(cToks);
        boolean hasSignificantDiff = false;
        for (String dt : diffBase) {
            if (dt.length() >= 3) {
                hasSignificantDiff = true;
                break;
            }
        }
        if (!hasSignificantDiff) return false;

        int peersSharingTemplate = 0;
        for (String sib : siblingTexts) {
            String ns = normalizeText(sib);
            if (ns == null) continue;
            java.util.Set<String> sToks = extractMeaningfulWords(ns.toLowerCase(java.util.Locale.ROOT), true);
            if (sToks.containsAll(bToks)) {
                return false;
            }
            for (String st : shared) {
                if (sToks.contains(st)) {
                    peersSharingTemplate++;
                    break;
                }
            }
        }
        return peersSharingTemplate >= 2;
    }

    private static final java.util.Set<String> STRICT_DISJOINT_INPUT_TYPES = java.util.Set.of(
            "password", "checkbox", "radio", "file", "hidden", "color", "range",
            "date", "datetime-local", "month", "week", "time"
    );

    private static final java.util.Set<String> TYPED_STRING_INPUT_FORMATS = java.util.Set.of(
            "email", "tel", "url", "number", "search"
    );

    private static String resolveSemanticInputType(String tag, String rawType) {
        String t = isNonBlank(tag) ? tag.trim().toLowerCase(java.util.Locale.ROOT) : "";
        String typ = isNonBlank(rawType) ? rawType.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if ("textarea".equals(t)) return "text";
        if ("button".equals(t)) return "button";
        if ("input".equals(t)) return typ.isEmpty() ? "text" : typ;
        return typ;
    }

    /**
     * Rejects cross-kind input substitutions (e.g., {@code password} vs {@code email}/{@code text},
     * {@code checkbox} vs {@code radio}, {@code file} vs text inputs) while permitting generic
     * {@code text} upgrades to {@code search}/{@code email}/{@code tel}/{@code url}.
     */
    public static boolean hasIncompatibleInputTypeContradiction(ElementFingerprint baseline,
                                                                 java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        String bTag = isNonBlank(baseline.tagName) ? baseline.tagName.trim().toLowerCase(java.util.Locale.ROOT) : "";
        String cTag = asStr(attrs.get("tag"));
        cTag = isNonBlank(cTag) ? cTag.trim().toLowerCase(java.util.Locale.ROOT) : "";

        String bType = resolveSemanticInputType(bTag, baseline.type);
        String cType = resolveSemanticInputType(cTag, asStr(attrs.get("type")));

        // Secret credential fields ('password') must never substitute with any non-password control.
        if ("password".equals(bType) || "password".equals(cType)) {
            return !"password".equals(bType) || !"password".equals(cType);
        }
        if (bType.isEmpty() || cType.isEmpty() || bType.equals(cType)) {
            return false;
        }
        if (STRICT_DISJOINT_INPUT_TYPES.contains(bType) || STRICT_DISJOINT_INPUT_TYPES.contains(cType)) {
            return true;
        }
        // Specialized structured formats should not cross-bind (e.g. email vs number/tel), though generic 'text' upgrades remain compatible.
        return TYPED_STRING_INPUT_FORMATS.contains(bType)
                && TYPED_STRING_INPUT_FORMATS.contains(cType)
                && !bType.equals(cType);
    }

    /**
     * Rejects table/grid cells whose coordinate-free column header or semantic row key directly
     * contradicts the stored baseline when no unique identifying attribute (id/name/href/aria-label/
     * placeholder) corroborates the candidate.
     */
    public static boolean hasGridAnchorContradiction(ElementFingerprint baseline,
                                                     java.util.Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return false;
        if (hasCorroboratingUniqueAttribute(baseline, attrs)) return false;

        String bCol = normalizeText(baseline.colHeader);
        String cCol = normalizeText(asStr(attrs.get("colHeader")));
        if (cCol == null) cCol = normalizeText(asStr(attrs.get("col_header")));
        if (bCol != null && cCol != null && bCol.length() >= 2 && cCol.length() >= 2) {
            if (!textsEqualNormalizedIgnoreCase(bCol, cCol)
                    && scoreTextField(bCol, cCol, 10, 6, false) == 0) {
                return true;
            }
        }

        String bRow = normalizeText(baseline.rowKey);
        String cRow = normalizeText(asStr(attrs.get("rowKey")));
        if (cRow == null) cRow = normalizeText(asStr(attrs.get("row_key")));
        if (bRow != null && cRow != null && bRow.length() >= 2 && cRow.length() >= 2
                && !bRow.startsWith("row:") && !cRow.startsWith("row:")) {
            return !textsEqualNormalizedIgnoreCase(bRow, cRow)
                    && scoreTextField(bRow, cRow, 14, 8, true) == 0;
        }
        return false;
    }

    private static int scoreMeaningfulTokenDice(String nbLower, String ncLower, int partialPts) {
        if (hasOpposingActionPair(nbLower, ncLower)) {
            return 0;
        }
        java.util.Set<String> tokA = extractMeaningfulWords(nbLower, true);
        java.util.Set<String> tokB = extractMeaningfulWords(ncLower, true);
        if (tokA.size() < 2 || tokB.size() < 2) return 0;
        int inter = 0;
        for (String t : tokA) {
            if (tokB.contains(t)) inter++;
        }
        if (inter < 2) return 0;
        double dice = (2.0 * inter) / (double) (tokA.size() + tokB.size());
        if (dice < 0.50) return 0;
        return Math.min(partialPts, (int) Math.round(partialPts * dice));
    }

    private static java.util.Set<String> extractMeaningfulWords(String s, boolean stemPlural) {
        java.util.Set<String> set = new java.util.HashSet<>();
        if (s == null || s.isBlank()) return set;
        // the runs of [a-z0-9] are exactly the non-empty parts of NON_ALNUM_LOWER_RE.split(s)
        java.util.List<String> parts = new java.util.ArrayList<>();
        addAsciiAlnumRuns(s, false, 1, parts);
        for (String part : parts) {
            if (part.length() < 2 || STOP_WORDS.contains(part)) continue;
            if (stemPlural && part.length() >= 5 && part.endsWith("s") && !part.endsWith("ss")) {
                part = part.substring(0, part.length() - 1);
            }
            set.add(part);
        }
        return set;
    }

    private static final java.util.Set<String> NON_EDITABLE_INPUT_TYPES = java.util.Set.of(
            "submit", "button", "reset", "image", "checkbox", "radio", "hidden"
    );

    private static final java.util.Set<String> NON_EDITABLE_ROLES = java.util.Set.of(
            "button", "link", "menuitem", "menuitemcheckbox", "menuitemradio",
            "tab", "checkbox", "radio", "switch", "option", "treeitem"
    );

    private static final java.util.Set<String> EDITABLE_ROLES = java.util.Set.of(
            "textbox", "searchbox", "combobox", "spinbutton"
    );

    /**
     * Checks if a DOM tag + optional type represents an editable input control.
     * Clickable inputs (submit, button, checkbox, radio) are treated as clickable controls,
     * not editable inputs, so refactoring {@code <input type="submit">} to {@code <button>}
     * does not trigger the Role-Contradiction penalty.
     */
    public static boolean isEditableControl(String tag, String type) {
        return isEditableControl(tag, type, null);
    }

    /**
     * Checks if a DOM tag + optional type + ARIA role represents an editable input control.
     * Ensures {@code <input role="button">} (without explicit {@code type}) is treated as clickable,
     * matching {@code <button>}.
     */
    public static boolean isEditableControl(String tag, String type, String role) {
        if (role != null && !role.isBlank()) {
            String r = role.trim().toLowerCase(java.util.Locale.ROOT);
            if (NON_EDITABLE_ROLES.contains(r)) return false;
            if (EDITABLE_ROLES.contains(r)) return true;
        }
        if (tag == null) return false;
        String t = tag.trim().toLowerCase(java.util.Locale.ROOT);
        if ("textarea".equals(t) || "select".equals(t)) return true;
        if ("input".equals(t)) {
            if (type == null || type.isBlank()) return true;
            String typ = type.trim().toLowerCase(java.util.Locale.ROOT);
            return !NON_EDITABLE_INPUT_TYPES.contains(typ);
        }
        return false;
    }

    /**
     * Legacy tag-only editable check (assumes standard input type if tag is input).
     */
    /** @deprecated unused since editability is decided by {@link #isEditableControl}; kept for API compatibility. */
    @Deprecated(forRemoval = true)
    public static boolean isEditableTag(String tag) {
        return isEditableControl(tag, null);
    }

    /**
     * Normalizes an ID-relative XPath to a canonical representation: {@code //*[@id="..."]/path}.
     * Reconciles the {@code id("val")/path} format with standard {@code //*[@id="val"]/path},
     * strips specific tag prefixes like {@code //div[@id="x"]} to {@code //*[@id="x"]},
     * and normalizes single/double quotes so string equality and segment comparisons succeed.
     */
    public static String normalizeIdXPath(String xpath) {
        if (xpath == null || xpath.isBlank()) return "";
        String s = xpath.trim();
        if (s.contains("||")) {
            String[] parts = XPATH_OR_SPLIT.split(s);
            if (parts.length == 0) return "";            // nothing but separators ("||"): no path to normalise
            s = parts[parts.length - 1].trim();
        }
        // Convert id('xyz') or id("xyz") at start of xpath to //*[@id="xyz"]
        if (s.startsWith("id(") || s.startsWith("id (")) {
            int open = s.indexOf('(');
            int close = s.indexOf(')', open);
            if (close > open) {
                String idVal = s.substring(open + 1, close).trim();
                if ((idVal.startsWith("\"") && idVal.endsWith("\"")) ||
                    (idVal.startsWith("'") && idVal.endsWith("'"))) {
                    idVal = idVal.substring(1, idVal.length() - 1);
                }
                String remainder = s.substring(close + 1).trim();
                s = "//*[@id=\"" + idVal + "\"]" + remainder;
            }
        }
        // Normalize //tag[@id="x"] or //tag[@id='x'] -> //*[@id="x"]
        s = XPATH_TAG_ID_PREFIX.matcher(s).replaceAll("//*[@id=");
        // Normalize //*[@id='val'] to //*[@id="val"]
        s = XPATH_SINGLE_QUOTED_ID.matcher(s).replaceAll("[@id=\"$1\"]");
        // Remove trailing slash if present
        if (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * Computes Jaccard word-set similarity across two text strings.
     */
    public static double wordSetJaccard(String a, String b) {
        return wordSetJaccard(tokenizeWords(a), tokenizeWords(b));
    }

    private static double wordSetJaccard(java.util.Set<String> setA, java.util.Set<String> setB) {
        if (setA.isEmpty() || setB.isEmpty()) return 0.0;
        int intersection = 0;
        for (String w : setA) {
            if (setB.contains(w)) intersection++;
        }
        int union = setA.size() + setB.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / (double) union;
    }

    private static boolean isAsciiLowerOrDigit(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    /**
     * Adds to {@code out}, in order, every maximal run of ASCII [a-z0-9] ([a-zA-Z0-9] when {@code upperToo}) of length at
     * least {@code minLen}: the parts a split on the complementary character class keeps, without the regex.
     */
    private static void addAsciiAlnumRuns(String s, boolean upperToo, int minLen, java.util.Collection<String> out) {
        int n = s.length(), i = 0;
        while (i < n) {
            while (i < n && !isRunChar(s.charAt(i), upperToo)) i++;
            int start = i;
            while (i < n && isRunChar(s.charAt(i), upperToo)) i++;
            if (i - start >= minLen) out.add(s.substring(start, i));
        }
    }

    private static boolean isRunChar(char c, boolean upperToo) {
        return isAsciiLowerOrDigit(c) || (upperToo && c >= 'A' && c <= 'Z');
    }

    public static java.util.Set<String> tokenizeWords(String s) {
        if (s == null || s.isBlank()) return java.util.Collections.emptySet();
        // identical to NON_ALNUM_RE.split(CAMEL_BOUNDARY_RE.matcher(s).replaceAll("$1 $2").toLowerCase(Locale.ROOT)):
        // a space before every ASCII capital that follows [a-z0-9] (the regex matches cannot overlap), then lower-case,
        // then the runs of [a-zA-Z0-9]
        StringBuilder spaced = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (i > 0 && c >= 'A' && c <= 'Z' && isAsciiLowerOrDigit(s.charAt(i - 1))) spaced.append(' ');
            spaced.append(c);
        }
        java.util.Set<String> set = new java.util.HashSet<>();
        addAsciiAlnumRuns(spaced.toString().toLowerCase(java.util.Locale.ROOT), true, 1, set);
        return set;
    }

    /**
     * Normalizes a URL/href to its canonical path for resilient matching across hosts/query params.
     */
    public static String normalizeHrefPath(String href) {
        if (href == null || href.isBlank()) return "";
        String h = href.trim();
        // Remove query params and fragments
        int q = h.indexOf('?');
        if (q >= 0) h = h.substring(0, q);
        int hash = h.indexOf('#');
        if (hash >= 0) h = h.substring(0, hash);
        // Remove protocol and domain if present
        int proto = h.indexOf("://");
        if (proto >= 0) {
            int slash = h.indexOf('/', proto + 3);
            h = (slash >= 0) ? h.substring(slash) : "/";
        }
        h = h.toLowerCase(java.util.Locale.ROOT);
        while (h.length() > 1 && h.endsWith("/")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    public static final java.util.Set<String> OPAQUE_QUERY_KEYS = java.util.Set.of(
            "token", "signature", "sig", "hash", "nonce", "csrf", "_csrf", "session",
            "auth", "state", "code", "_ga", "_gac", "fbclid", "gclid", "t", "key"
    );

    public static String sanitizeUrlQuery(String url) {
        if (url == null || url.indexOf('?') < 0) return url;
        int q = url.indexOf('?');
        String base = url.substring(0, q);
        String query = url.substring(q + 1);
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        String[] pairs = query.split("&");
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String pair : pairs) {
            if (pair.isBlank()) continue;
            int eq = pair.indexOf('=');
            String k = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(java.util.Locale.ROOT).trim();
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            if (OPAQUE_QUERY_KEYS.contains(k)) continue;
            String vLower = v.toLowerCase(java.util.Locale.ROOT);
            if (v.length() > 60 && !vLower.contains("/") && !vLower.contains("%2f") && !vLower.contains(".")) continue;
            if (!first) sb.append("&");
            sb.append(pair);
            first = false;
        }
        if (sb.length() == 0) return base;
        return base + "?" + sb.toString();
    }

    public static final java.util.Set<String> GENERIC_HREF_TOKENS = java.util.Set.of(
            "http", "https", "www", "com", "org", "net", "edu", "gov", "mil", "io", "co",
            "htm", "html", "php", "jsp", "asp", "aspx", "axd", "ref", "url", "token",
            "session", "sessionid", "jsessionid", "action", "target", "method", "page"
    );

    public static final java.util.Set<String> GENERIC_PATHS = java.util.Set.of(
            "", "/", "/index", "/index.html", "/index.htm", "/index.php", "/default", "/default.aspx"
    );

    public static String stripHost(String url) {
        if (url == null || url.isBlank()) return "";
        String s = url.trim();
        int proto = s.indexOf("://");
        if (proto >= 0) {
            int slash = s.indexOf('/', proto + 3);
            int query = s.indexOf('?', proto + 3);
            if (slash >= 0 && (query < 0 || slash < query)) {
                return s.substring(slash);
            } else if (query >= 0) {
                return "/" + s.substring(query);
            } else {
                return "/";
            }
        }
        return s;
    }

    /** Extracts lowercased hostname without scheme, port, or leading www. */
    public static String extractNormalizedHost(String url) {
        if (url == null || url.isBlank()) return "";
        String s = url.trim();
        int proto = s.indexOf("://");
        if (proto < 0) return "";
        int start = proto + 3;
        int end = s.length();
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String host = s.substring(start, end).toLowerCase(java.util.Locale.ROOT);
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        if (host.startsWith("www.")) host = host.substring(4);
        return host;
    }

    public static java.util.Set<String> extractHrefTokens(String href) {
        if (href == null || href.isBlank()) return java.util.Collections.emptySet();
        String cleanUrl = sanitizeUrlQuery(href);
        String pathAndQuery = stripHost(cleanUrl);
        if (cleanUrl.contains("://") && (pathAndQuery.isEmpty() || "/".equals(pathAndQuery))) {
            pathAndQuery = extractNormalizedHost(cleanUrl);
        }
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(pathAndQuery, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            decoded = pathAndQuery;
        }
        int hash = decoded.indexOf('#');
        if (hash >= 0) {
            decoded = decoded.substring(0, hash);
        }
        String[] parts = NON_ALNUM_RE.split(decoded);
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        for (String p : parts) {
            if (p.isBlank()) continue;
            String[] subParts = WS_SPLIT.split(CAMEL_BOUNDARY_RE.matcher(p).replaceAll("$1 $2"));
            for (String sp : subParts) {
                String lower = sp.toLowerCase(java.util.Locale.ROOT).trim();
                boolean isSingleDigit = lower.length() == 1 && Character.isDigit(lower.charAt(0));
                if ((lower.length() < 2 && !isSingleDigit) || lower.length() > 25) continue;
                if (GENERIC_HREF_TOKENS.contains(lower)) continue;
                set.add(lower);
            }
        }
        return set;
    }

    /**
     * Path-token and query-token Jaccard similarity for href URLs (e.g. /users/edit/123 or ?action=fol_fb).
     */
    public static double pathTokenJaccard(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) return 0.0;
        if (a.equals(b)) return 1.0;
        String pA = normalizeHrefPath(a);
        String pB = normalizeHrefPath(b);
        boolean pEqual = !pA.isEmpty() && !pB.isEmpty() && pA.equals(pB);
        boolean aHasQuery = a.indexOf('?') >= 0;
        boolean bHasQuery = b.indexOf('?') >= 0;

        if (pEqual && !aHasQuery && !bHasQuery && !GENERIC_PATHS.contains(pA)) {
            return 1.0;
        }

        java.util.Set<String> tokensA = extractHrefTokens(a);
        java.util.Set<String> tokensB = extractHrefTokens(b);
        if (tokensA.isEmpty() || tokensB.isEmpty()) {
            if (pEqual && !aHasQuery && !bHasQuery && !GENERIC_PATHS.contains(pA)) return 1.0;
            return 0.0;
        }

        int intersection = 0;
        for (String t : tokensA) {
            if (tokensB.contains(t)) intersection++;
        }
        int union = tokensA.size() + tokensB.size() - intersection;
        double tokenJac = union == 0 ? 0.0 : (double) intersection / (double) union;

        if (pEqual) {
            boolean isGeneric = GENERIC_PATHS.contains(pA);
            if (isGeneric || intersection == 0) {
                return tokenJac;
            }
            return Math.max(0.5, tokenJac);
        }
        return tokenJac;
    }

    /**
     * Computes overlap ratio between two ID-relative XPaths:
     * - Strips leading slashes to prevent false empty segment matches
     * - Evaluates anchor ID match (weight 0.50)
     * - Evaluates structural tag suffix match from target upward, stripping [k] index (weight 0.50)
     */
    public static double xpathSegmentOverlap(String a, String b) {
        String nA = normalizeIdXPath(a);
        String nB = normalizeIdXPath(b);
        if (nA.isEmpty() || nB.isEmpty()) return 0.0;
        if (nA.equalsIgnoreCase(nB)) return 1.0;

        String cleanA = LEADING_SLASHES.matcher(nA).replaceFirst("");
        String cleanB = LEADING_SLASHES.matcher(nB).replaceFirst("");
        String[] segsA = cleanA.split("/");
        String[] segsB = cleanB.split("/");
        if (segsA.length == 0 || segsB.length == 0) return 0.0;

        // 1. Anchor ID comparison (weight 0.50)
        String idA = extractAnchorId(segsA[0]);
        String idB = extractAnchorId(segsB[0]);
        double anchorScore = 0.0;
        boolean hasAnchorA = idA != null && !idA.isEmpty();
        boolean hasAnchorB = idB != null && !idB.isEmpty();
        if (hasAnchorA && hasAnchorB) {
            anchorScore = idA.equalsIgnoreCase(idB) ? 1.0 : 0.0;
        } else if (!hasAnchorA && !hasAnchorB) {
            String tagA = stripIndex(segsA[0]);
            String tagB = stripIndex(segsB[0]);
            if ("*".equals(tagA) || "body".equalsIgnoreCase(tagA) || "html".equalsIgnoreCase(tagA)
                    || "*".equals(tagB) || "body".equalsIgnoreCase(tagB) || "html".equalsIgnoreCase(tagB)) {
                anchorScore = 0.0;
            } else {
                anchorScore = tagA.equalsIgnoreCase(tagB) ? 1.0 : 0.0;
            }
        }

        // 2. Structural suffix upward comparison (weight 0.50)
        int lenA = segsA.length;
        int lenB = segsB.length;
        int maxSuffixLen = Math.max(lenA, lenB);
        int suffixMatches = 0;
        for (int i = 1; i <= Math.min(lenA, lenB); i++) {
            String tagA = stripIndex(segsA[lenA - i]);
            String tagB = stripIndex(segsB[lenB - i]);
            if (tagA.equalsIgnoreCase(tagB)) {
                suffixMatches++;
            } else {
                break;
            }
        }
        double suffixScore = (double) suffixMatches / (double) maxSuffixLen;

        return 0.50 * anchorScore + 0.50 * suffixScore;
    }

    private static String extractAnchorId(String seg) {
        if (seg == null) return null;
        for (String attr : new String[]{"[@id=\"", "[@id='", "[@data-testid=\"", "[@data-testid='", "[@data-test=\"", "[@data-test='"}) {
            int idx = seg.indexOf(attr);
            if (idx >= 0) {
                int start = idx + attr.length();
                char quote = attr.charAt(attr.length() - 1);
                int end = seg.indexOf(quote, start);
                if (end > start) return seg.substring(start, end);
            }
        }
        return null;
    }

    private static String stripIndex(String seg) {
        if (seg == null) return "";
        int bracket = seg.indexOf('[');
        return (bracket >= 0) ? seg.substring(0, bracket).trim() : seg.trim();
    }

    @Override
    public String toString() {
        return "ElementFingerprint{" +
                "locatorKey='" + locatorKey + '\'' +
                ", healedLocatorKey='" + healedLocatorKey + '\'' +
                ", tag='" + tagName + '\'' +
                ", id='" + id + '\'' +
                ", name='" + name + '\'' +
                ", ariaLabel='" + ariaLabel + '\'' +
                ", text='" + (text != null ? text.substring(0, Math.min(30, text.length())) : "null") + '\'' +
                '}';
    }
}
