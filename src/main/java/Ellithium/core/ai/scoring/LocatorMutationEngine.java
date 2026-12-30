package Ellithium.core.ai.scoring;

import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.By;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tier 1 pre-pass and Tier 2 pre-pass: tries O(1) cheap mutations of a broken locator
 * before any full DOM scan or semantic strategy generation.
 *
 * <p>Covers the vast majority of real-world locator breakage:
 * team renames, coding convention changes (camelCase ↔ kebab ↔ snake),
 * attribute migrations (id → data-testid), and partial-name drift.</p>
 *
 * <p>No DOM scan — each mutation is a direct WebDriver lookup.
 * Zero cost when the locator is simply wrong (no elements found).</p>
 */
public class LocatorMutationEngine {

    // Regex: splits camelCase and PascalCase into tokens
    private static final Pattern CAMEL_SPLIT = Pattern.compile(
            "(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[-_]");

    // Regex: extracts (method, value) from By.toString() e.g. "By.id: loginBtn"
    private static final Pattern BY_PARSE = Pattern.compile("By\\.([a-zA-Z]+):\\s*(.*)");
    /** {@code contains(@attr, 'value')} inside an XPath (either quote, optional space after the comma). */
    private static final Pattern XPATH_CONTAINS_ATTR = Pattern.compile("contains\\(@([\\w-]+),\\s*['\"]([^'\"]+)['\"]\\)");

    // ──────────────────────── Public API ────────────────────────

    /**
     * Tries O(1) mutations of the broken locator before any DOM scan.
     * Returns the first mutation that finds a single element passing baseline validation.
     *
     * @param brokenLocator  The locator that failed
     * @param driver         The WebDriver
     * @param baseline       Stored baseline fingerprint for cross-validation (may be null)
     * @return The healed WebElement, or null if no mutation succeeded
     */
    public static WebElement tryMutations(By brokenLocator, WebDriver driver,
                                          ElementFingerprint baseline) {
        return tryMutations(brokenLocator, driver, baseline, null);
    }

    /**
     * Mutations already settled in this heal: Tier 1, the Tier-2 page scan and the semantic fallback all run the same mutation pass on
     * the same page within one heal; a mutation that found no element (and, at cold start, one that was invalid, ambiguous or rejected
     * by the cold rules) is not probed again in that heal.
     * Weakly keyed by the heal's context (dropped when the heal ends); entries carry the driver identity.
     */
    private static final java.util.Map<Ellithium.core.ai.context.HealingContext, java.util.Set<String>> EMPTY_MUTATIONS_BY_HEAL =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Per probe [count capped at 2 (-1 = invalid selector), the element when count is 1]. CSS uses querySelectorAll and
     * XPath document.evaluate, as the driver does; an XPath selecting a non-element node is invalid, as for the driver.
     */
    private static final String COUNT_MUTATIONS_SCRIPT =
            "return arguments[0].map(function(p){try{"
            + "if(p[0]==='css selector'){var r=document.querySelectorAll(p[1]);return [Math.min(r.length,2), r.length===1?r[0]:null];}"
            + "var x=document.evaluate(p[1],document,null,7,null),n=x.snapshotLength;"
            + "for(var i=0;i<n;i++){if(x.snapshotItem(i).nodeType!==1)return [-1,null];}"
            + "return [Math.min(n,2), n===1?x.snapshotItem(0):null];"
            + "}catch(e){return [-1,null];}});";

    /**
     * Counts the CSS / XPath mutations still to probe in one script, using Selenium's own By -> wire conversion so the
     * selectors are exactly what findElements would send. Empty (probe one by one) without JavaScript, on Appium, or when
     * the script fails; other locator kinds (link text, tag name, Appium) are left to findElements.
     */
    private static java.util.Map<By, Object[]> countMutations(WebDriver driver, List<By> mutations, java.util.Set<By> deferred,
                                                             java.util.Set<String> knownEmpty, String driverTag) {
        java.util.Map<By, Object[]> out = new java.util.HashMap<>();
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js) || driver instanceof io.appium.java_client.AppiumDriver) {
            return out;
        }
        List<By> probes = new java.util.ArrayList<>();
        List<List<String>> params = new java.util.ArrayList<>();
        for (By m : mutations) {
            if (deferred.contains(m) || (knownEmpty != null && knownEmpty.contains(driverTag + m))) continue;
            if (!(m instanceof By.Remotable r)) continue;
            By.Remotable.Parameters p = r.getRemoteParameters();
            if (p == null || !(p.value() instanceof String v)) continue;
            if (!"css selector".equals(p.using()) && !"xpath".equals(p.using())) continue;
            probes.add(m);
            params.add(List.of(p.using(), v));
        }
        if (probes.size() < 2) return out;   // nothing to save
        try {
            Object res = js.executeScript(COUNT_MUTATIONS_SCRIPT, params);
            if (!(res instanceof List<?> rows) || rows.size() != probes.size()) return out;
            for (int i = 0; i < probes.size(); i++) {
                if (!(rows.get(i) instanceof List<?> row) || row.size() < 2 || !(row.get(0) instanceof Number c)) return new java.util.HashMap<>();
                int count = c.intValue();
                if (count == 1 && !(row.get(1) instanceof WebElement)) return new java.util.HashMap<>();
                out.put(probes.get(i), new Object[]{count, row.get(1)});
            }
        } catch (Exception e) {
            return new java.util.HashMap<>();   // fall back to probing one by one
        }
        return out;
    }

    /** Attributes of every element a counted mutation matched uniquely, in one fetch (same script as a single fetch). */
    private static java.util.Map<WebElement, java.util.Map<String, Object>> prefetchUniqueHits(
            WebDriver driver, ElementFingerprint baseline, java.util.Map<By, Object[]> counted) {
        java.util.Map<WebElement, java.util.Map<String, Object>> out = new java.util.IdentityHashMap<>();
        if (baseline == null || counted.isEmpty()) return out;   // cross-validation runs only with a baseline
        List<WebElement> unique = new java.util.ArrayList<>();
        for (Object[] c : counted.values()) {
            if ((Integer) c[0] == 1 && c[1] instanceof WebElement el) unique.add(el);
        }
        if (unique.size() < 2) return out;                       // a single hit costs the same either way
        try {
            List<java.util.Map<String, Object>> attrs = Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, unique);
            if (attrs == null || attrs.size() != unique.size()) return out;
            for (int i = 0; i < unique.size(); i++) {
                if (attrs.get(i) != null) out.put(unique.get(i), attrs.get(i));   // null (stale) -> single fetch later
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static java.util.Set<String> emptyMutationsOfCurrentHeal() {
        Ellithium.core.ai.context.HealingContext ctx =
                Ellithium.core.ai.context.HealingContext.currentOptional().orElse(null);
        if (ctx == null) return null;
        return EMPTY_MUTATIONS_BY_HEAL.computeIfAbsent(ctx, k -> java.util.concurrent.ConcurrentHashMap.newKeySet());
    }

    /**
     * As {@link #tryMutations(By, WebDriver, ElementFingerprint)}, additionally collecting the
     * near-miss candidates this pass had to abstain on into {@code hints} (token-vote ties and
     * cross-validation failures) so a later tier can differentiate them instead of rescanning
     * the page from scratch. {@code hints} may be null.
     */
    public static WebElement tryMutations(By brokenLocator, WebDriver driver,
                                          ElementFingerprint baseline,
                                          Ellithium.core.ai.models.HealingHints hints) {
        MutationHit hit = findMutationHit(brokenLocator, driver, baseline, hints);
        return hit == null ? null : hit.element();
    }

    /** Score of a mutation hit when no baseline exists to cross-validate it against (cold start). */
    public static final double COLD_START_MUTATION_SCORE = 0.92;

    /**
     * A mutation hit and its confidence: with a baseline, the baseline similarity the hit was cross-validated with
     * (at least the acceptance floor); at cold start, {@link #COLD_START_MUTATION_SCORE}.
     */
    public record MutationHit(WebElement element, double score) {}

    /** As {@link #tryMutations(By, WebDriver, ElementFingerprint, Ellithium.core.ai.models.HealingHints)}, with the hit's score. */
    public static MutationHit findMutationHit(By brokenLocator, WebDriver driver,
                                              ElementFingerprint baseline,
                                              Ellithium.core.ai.models.HealingHints hints) {
        return findMutationHit(brokenLocator, driver, baseline, hints, false);
    }

    /**
     * As {@link #findMutationHit(By, WebDriver, ElementFingerprint, Ellithium.core.ai.models.HealingHints)}. At cold start (no
     * baseline to cross-validate against) a hit is accepted only through a mutation that keeps the whole old value (a new spelling,
     * a swapped attribute), never through a lossy one (substring / contains / partial link text); and, when {@code interactive}
     * (the action clicks, types or selects), only if the element is displayed. Every other hit becomes a Tier-2 hint.
     */
    public static MutationHit findMutationHit(By brokenLocator, WebDriver driver,
                                              ElementFingerprint baseline,
                                              Ellithium.core.ai.models.HealingHints hints,
                                              boolean interactive) {
        List<By> mutations = generateMutations(brokenLocator);
        if (baseline != null) {
            // the CSS-module prefix rotation is a cold-start mutation; the warm pass keeps its previous mutation list exactly
            List<By> warm = new ArrayList<>(mutations.size());
            for (By m : mutations) if (!isModuleRotation(m)) warm.add(m);
            if (warm.size() != mutations.size()) mutations = warm;
        }
        if (mutations.isEmpty()) return null;

        List<List<By>> deferredGroups = (baseline == null) ? coldStartTokenGroups(brokenLocator) : List.of();
        java.util.Set<By> deferredSet = new java.util.HashSet<>();
        for (List<By> group : deferredGroups) deferredSet.addAll(group);

        java.util.Set<String> emptyInThisHeal = emptyMutationsOfCurrentHeal();
        String driverTag = System.identityHashCode(driver) + "|";
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            // count every CSS / XPath mutation in ONE script (was one findElements round trip per mutation)
            java.util.Map<By, Object[]> counted = countMutations(driver, mutations, deferredSet, emptyInThisHeal, driverTag);
            // attributes of every unique hit fetched in ONE call (was one fetch per hit during cross-validation)
            java.util.Map<WebElement, java.util.Map<String, Object>> prefetched = prefetchUniqueHits(driver, baseline, counted);
            for (By mutation : mutations) {
                if (deferredSet.contains(mutation)) continue;
                String memoKey = driverTag + mutation;
                if (emptyInThisHeal != null && emptyInThisHeal.contains(memoKey)) continue;   // already 0 matches in this heal
                try {
                    List<WebElement> matches;
                    Object[] pre = counted.get(mutation);
                    if (pre == null) {
                        matches = driver.findElements(mutation);
                    } else {
                        int count = (Integer) pre[0];
                        // invalid selector (findElements throws) or, at cold start, an ambiguous match: the same answer for the rest of the
                        // heal, so a later tier never probes it again (the warm pass keeps its previous behaviour)
                        if (count < 0 || (count > 1 && baseline == null)) {
                            if (baseline == null && emptyInThisHeal != null) emptyInThisHeal.add(memoKey);
                            continue;
                        }
                        matches = count == 0 ? List.of()
                                : count == 1 ? List.of((WebElement) pre[1])
                                : driver.findElements(mutation);                    // ambiguous: the full list is needed
                    }
                    if (matches.isEmpty()) {
                        if (emptyInThisHeal != null) emptyInThisHeal.add(memoKey);
                        continue;
                    }
                    if (baseline == null && matches.size() > 1) {
                        // Ambiguous multi-element match at cold-start without baseline cannot be trusted (settled for this heal)
                        if (emptyInThisHeal != null) emptyInThisHeal.add(memoKey);
                        continue;
                    }
                    MutationHit found = selectBestMutationMatch(driver, baseline, matches, mutation, hints, prefetched);
                    if (found == null || (baseline == null && !coldStartAcceptable(brokenLocator, mutation, found.element(), interactive, hints))) {
                        // cold start: a hit the cold rules rejected stays rejected for the rest of the heal
                        if (baseline == null && emptyInThisHeal != null) emptyInThisHeal.add(memoKey);
                        continue;
                    }
                    Ellithium.core.execution.listener.seleniumListener.resumeLogging();
                    Reporter.log("[TIER 1] mutation: " + brokenLocator + " → " + mutation, LogLevel.INFO_GREEN);
                    return found;
                } catch (org.openqa.selenium.StaleElementReferenceException e) {
                    try {
                        List<WebElement> retriedMatches = driver.findElements(mutation);
                        if (!retriedMatches.isEmpty()) {
                            if (baseline == null && retriedMatches.size() > 1) {
                                continue;
                            }
                            MutationHit retried = selectBestMutationMatch(driver, baseline, retriedMatches, mutation, hints, java.util.Map.of());
                            if (retried != null && baseline == null && !coldStartAcceptable(brokenLocator, mutation, retried.element(), interactive, hints)) retried = null;
                            if (retried != null) {
                                Ellithium.core.execution.listener.seleniumListener.resumeLogging();
                                Reporter.log("[TIER 1] mutation (stale-retry): " + brokenLocator + " → " + mutation, LogLevel.INFO_GREEN);
                                return retried;
                            }
                        }
                    } catch (Exception ignored) {}
                } catch (NoSuchElementException | org.openqa.selenium.InvalidSelectorException ignored) {}
            }
            // the token-agreement vote only adds a hint: it runs once per heal (a later tier would repeat the same probes for nothing)
            String agreementKey = driverTag + "token-agreement|" + brokenLocator;
            if (!deferredGroups.isEmpty() && (emptyInThisHeal == null || emptyInThisHeal.add(agreementKey))) {
                WebElement agreed = resolveByTokenAgreement(driver, deferredGroups, hints);
                if (agreed != null && hints != null) {
                    // substring votes are evidence, not proof: the agreed element is ranked by Tier 2 with everything else
                    hints.add(agreed, null, 0.0, "cold-start token-agreement candidate", 1);
                }
            }
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
        return null;
    }

    /**
     * The {@code [id*=…]} / {@code [data-id*=…]} contains-fallbacks for an {@code id} locator
     * (mirrors {@link #addIdMutations}): the full value as one group, plus one group per token for
     * multi-token values, so the voter counts each piece of evidence exactly once. ALL contains
     * mutations are ambiguous by construction (a substring can match several elements), so at
     * cold-start none of them may resolve by blind first-match — a full-value substring like
     * {@code email} matching two real inputs must abstain, not pick DOM order. Empty for other
     * locator types, which do not emit contains-fallback mutations on id/data-id.
     */
    private static List<List<By>> coldStartTokenGroups(By brokenLocator) {
        Matcher m = BY_PARSE.matcher(brokenLocator.toString());
        if (!m.find() || !"id".equals(m.group(1))) return List.of();
        String value = m.group(2).trim();
        if (value.isEmpty()) return List.of();
        List<List<By>> out = new ArrayList<>();
        String escValue = cssEscape(value);
        out.add(List.of(By.cssSelector("[id*='" + escValue + "']"),
                        By.cssSelector("[data-id*='" + escValue + "']")));
        List<String> tokens = tokenize(value);
        if (tokens.size() >= 2) {
            for (String t : tokens) {
                if (t.length() < 3) continue;
                String esc = cssEscape(t);
                out.add(List.of(By.cssSelector("[id*='" + esc + "']"),
                                By.cssSelector("[data-id*='" + esc + "']")));
            }
        }
        return out;
    }

    private static final int COMMON_TOKEN_MAX = 3;

    /** Two weighted votes within this epsilon are considered equal (a tie). */
    private static final double VOTE_EPSILON = 1e-6;

    /**
     * Resolves the per-token contains groups by inverse-frequency-weighted voting: each token whose
     * selectors match a small, discriminative element set (each selector ≤ {@link #COMMON_TOKEN_MAX}
     * matches) contributes {@code 1/matchCount} to every distinct element it matches — a token
     * unique to one element ("named" → open-named-btn) outweighs a token shared by two
     * ("window" → two other buttons), exactly like IDF. An element carrying both {@code id} and
     * {@code data-id} is not double-counted against an {@code id}-only sibling. The element with
     * the strict-maximum weight wins; a tie (within {@link #VOTE_EPSILON}) means the tokens carry
     * genuinely equal evidence, so this returns null and hands the tied finalists to the next tier
     * via {@code hints}. Overly-common tokens (more than {@link #COMMON_TOKEN_MAX} matches) carry
     * no signal.
     */
    private static WebElement resolveByTokenAgreement(WebDriver driver, List<List<By>> tokenGroups,
                                                      Ellithium.core.ai.models.HealingHints hints) {
        java.util.Map<WebElement, Double> votes = new java.util.HashMap<>();
        for (List<By> group : tokenGroups) {
            java.util.Set<WebElement> tokenMatches = new java.util.LinkedHashSet<>();
            for (By sel : group) {
                List<WebElement> found;
                try {
                    found = driver.findElements(sel);
                } catch (Exception ignored) {
                    continue;
                }
                if (found.isEmpty() || found.size() > COMMON_TOKEN_MAX) continue;
                tokenMatches.addAll(found);
            }
            if (tokenMatches.isEmpty()) continue;
            double weight = 1.0 / tokenMatches.size();
            for (WebElement el : tokenMatches) {
                votes.merge(el, weight, Double::sum);
            }
        }
        WebElement best = null;
        double bestVotes = 0.0;
        boolean tie = false;
        for (java.util.Map.Entry<WebElement, Double> e : votes.entrySet()) {
            if (e.getValue() > bestVotes + VOTE_EPSILON) {
                bestVotes = e.getValue();
                best = e.getKey();
                tie = false;
            } else if (Math.abs(e.getValue() - bestVotes) <= VOTE_EPSILON) {
                tie = true;
            }
        }
        if (tie && hints != null && bestVotes > 0.0) {
            for (java.util.Map.Entry<WebElement, Double> e : votes.entrySet()) {
                if (Math.abs(e.getValue() - bestVotes) <= VOTE_EPSILON) {
                    hints.add(e.getKey(), safeReconstruct(e.getKey()), e.getValue(),
                            String.format(java.util.Locale.ROOT,
                                    "token-vote tie (weight %.2f)", e.getValue()), 1);
                }
            }
        }
        return tie ? null : best;
    }

    private static By safeReconstruct(WebElement el) {
        try {
            return ElementFingerprint.reconstructLocator(el);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A mutation match is trusted only with real baseline agreement: similarity ≥ 0.55, and when the
     * stored tag is known and the candidate's tag differs (button↔a, input↔div), a stronger ≥ 0.75 so a
     * same-named element of a different KIND is not accepted on a weak partial-id overlap.
     */
    private static final double MUTATION_ACCEPT_MIN = 0.55;
    private static final double MUTATION_ACCEPT_TAG_MISMATCH = 0.75;
    private static final double MUTATION_AMBIGUITY_MARGIN = 0.04;
    private static final int MAX_MULTI_MUTATION_EVAL = 25;

    private static MutationHit selectBestMutationMatch(WebDriver driver,
                                                    ElementFingerprint baseline,
                                                    List<WebElement> matches,
                                                    By mutation,
                                                    Ellithium.core.ai.models.HealingHints hints,
                                                    java.util.Map<WebElement, java.util.Map<String, Object>> prefetched) {
        if (matches == null || matches.isEmpty()) return null;
        if (baseline == null) {
            return new MutationHit(matches.get(0), COLD_START_MUTATION_SCORE);
        }
        if (matches.size() == 1) {
            WebElement single = matches.get(0);
            double score = mutationCrossValidationScore(driver, baseline, single, isContainsMutation(mutation), prefetched.get(single));
            if (Double.isNaN(score)) {
                if (hints != null) hints.add(single, mutation, 0.0, "mutation resolved, cross-validation failed", 1);
                return null;
            }
            return new MutationHit(single, score);
        }
        if (matches.size() > MAX_MULTI_MUTATION_EVAL) {
            return null;
        }
        java.util.List<java.util.Map<String, Object>> batch =
                Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, matches);
        if (batch == null || batch.isEmpty()) {
            // Appium/no-JS fallback: do not blindly return matches.get(0) across multi-matches without ranking
            return null;
        }
        record MultiCandidate(WebElement el, java.util.Map<String, Object> attrs,
                              ElementFingerprint.DetailedScore detail, double rankScore) {}
        List<MultiCandidate> scored = new ArrayList<>(matches.size());
        double maxCore = 0.0;
        for (int i = 0; i < matches.size() && i < batch.size(); i++) {
            java.util.Map<String, Object> attrs = batch.get(i);
            if (attrs == null || Boolean.FALSE.equals(attrs.get("visible"))) continue;
            ElementFingerprint.DetailedScore d = baseline.scoreSimilarityDetailed(attrs, null);
            if (d.coreScore() > maxCore) maxCore = d.coreScore();
            scored.add(new MultiCandidate(matches.get(i), attrs, d, 0.0));
        }
        if (scored.isEmpty()) return null;
        List<MultiCandidate> ranked = new ArrayList<>(scored.size());
        for (MultiCandidate mc : scored) {
            boolean tieEligible = (maxCore - mc.detail.coreScore() <= 0.05) && (mc.detail.rawBaseNorm() >= 0.70);
            double rankScore = mc.detail.coreScore() + (tieEligible ? mc.detail.tieBreakerBonus() : 0.0);
            ranked.add(new MultiCandidate(mc.el, mc.attrs, mc.detail, rankScore));
        }
        ranked.sort((a, b) -> Double.compare(b.rankScore, a.rankScore));
        MultiCandidate top1 = ranked.get(0);
        String foundTag = top1.attrs.get("tag") != null ? top1.attrs.get("tag").toString() : null;
        if (isMutationContradicted(baseline, top1.attrs, isContainsMutation(mutation))) {
            return null;
        }
        String baseTag = baseline.getTagName();
        double reqMin = (baseTag != null && !baseTag.isBlank() && foundTag != null && !baseTag.equalsIgnoreCase(foundTag))
                ? MUTATION_ACCEPT_TAG_MISMATCH : MUTATION_ACCEPT_MIN;
        if (top1.detail.clampedScore() < reqMin) {
            if (hints != null) hints.add(top1.el, mutation, top1.detail.clampedScore(), "multi-mutation failed baseline threshold", 1);
            return null;
        }
        if (ranked.size() > 1) {
            double margin = top1.rankScore - ranked.get(1).rankScore;
            if (margin < MUTATION_AMBIGUITY_MARGIN) {
                if (hints != null) {
                    int lim = Math.min(ranked.size(), 10);
                    for (int i = 0; i < lim; i++) {
                        MultiCandidate c = ranked.get(i);
                        hints.add(c.el, mutation, c.detail.clampedScore(), "multi-mutation tie", 1);
                    }
                }
                return null;
            }
        }
        return new MutationHit(top1.el, top1.detail.clampedScore());
    }

    private static boolean isMutationContradicted(ElementFingerprint baseline,
                                                  java.util.Map<String, Object> attrs,
                                                  boolean containsMutation) {
        if (baseline == null || attrs == null) return false;
        if (ElementFingerprint.isRecycledAutoIdContradiction(baseline, attrs)) return true;
        if (ElementFingerprint.hasNumericIdentifierContradiction(baseline, attrs)) return true;
        if (ElementFingerprint.hasGridAnchorContradiction(baseline, attrs)) return true;
        return containsMutation && ElementFingerprint.hasVisibleTextContradiction(baseline, attrs);
    }

    /** The baseline similarity of a single mutation hit when it passes cross-validation, NaN when it is rejected. */
    private static double mutationCrossValidationScore(WebDriver driver,
                                                       ElementFingerprint baseline,
                                                       WebElement found,
                                                       boolean containsMutation,
                                                       java.util.Map<String, Object> prefetchedAttrs) {
        java.util.List<java.util.Map<String, Object>> batch = prefetchedAttrs != null
                ? java.util.List.of(prefetchedAttrs)
                : Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, java.util.List.of(found));
        double score;
        String foundTag = null;
        if (batch != null && !batch.isEmpty() && batch.get(0) != null) {
            java.util.Map<String, Object> attrs = batch.get(0);
            if (isMutationContradicted(baseline, attrs, containsMutation)) return Double.NaN;
            score = baseline.scoreSimilarity(attrs, null);
            Object t = attrs.get("tag");
            if (t != null) foundTag = t.toString();
        } else {
            String candText = null;
            try { candText = found.getText(); } catch (Exception ignored) {}
            java.util.Map<String, Object> fallbackAttrs = candText != null ? java.util.Map.of("text", candText) : java.util.Map.of();
            if (isMutationContradicted(baseline, fallbackAttrs, containsMutation)) return Double.NaN;
            score = baseline.scoreSimilarity(found);
            try { foundTag = found.getTagName(); } catch (Exception ignored) {}
        }
        String baseTag = baseline.getTagName();
        double floor = (baseTag != null && !baseTag.isBlank() && foundTag != null && !baseTag.equalsIgnoreCase(foundTag))
                ? MUTATION_ACCEPT_TAG_MISMATCH : MUTATION_ACCEPT_MIN;
        return score >= floor ? score : Double.NaN;
    }

    /**
     * Generates all By mutations for a broken locator without touching the DOM.
     *
     * @param brokenLocator The failed locator
     * @return Ordered list of By mutations to try (most specific first)
     */
    private static final int MUTATION_CACHE_MAX = 500;
    private static final java.util.Map<String, List<By>> MUTATION_CACHE =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<>(MUTATION_CACHE_MAX, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(java.util.Map.Entry<String, List<By>> e) {
                            return size() > MUTATION_CACHE_MAX;
                        }
                    });

    /** Clears the mutation cache. Call between suites to avoid stale mutations from a different AUT. */
    public static void resetCache() {
        MUTATION_CACHE.clear();
    }

    public static List<By> generateMutations(By brokenLocator) {
        String key = brokenLocator.toString();
        List<By> cached = MUTATION_CACHE.get(key);
        if (cached != null) return cached;

        Matcher m = BY_PARSE.matcher(key);
        if (!m.find()) {
            MUTATION_CACHE.put(key, List.of());
            return List.of();
        }

        String method = m.group(1);
        String value  = m.group(2).trim();
        if (value.isBlank()) {
            MUTATION_CACHE.put(key, List.of());
            return List.of();
        }

        List<By> mutations = new ArrayList<>();
        switch (method) {
            case "id"    -> addIdMutations(mutations, value);
            case "name"  -> addNameMutations(mutations, value);
            case "cssSelector" -> addCssMutations(mutations, value);
            case "xpath" -> addXpathMutations(mutations, value);
            case "className" -> addClassMutations(mutations, value);
            case "linkText", "partialLinkText" -> addLinkTextMutations(mutations, value);
            default -> addGenericMutations(mutations, value);
        }
        List<By> immut = List.copyOf(mutations);
        MUTATION_CACHE.put(key, immut);
        return immut;
    }

    /**
     * Generates string mutations of an identifier value.
     * "loginBtn" → ["login-btn", "login_btn", "loginbutton", "login", "btn-login", ...]
     */
    public static List<String> generateValueMutations(String value) {
        List<String> tokens = tokenize(value);
        LinkedHashSet<String> results = new LinkedHashSet<>();

        if (tokens.isEmpty() || (tokens.size() == 1 && tokens.get(0).equalsIgnoreCase(value))) {
            return List.of();
        }

        // Convention variants
        results.add(String.join("-", tokens));                          // kebab-case
        results.add(String.join("_", tokens));                          // snake_case
        results.add(String.join("", tokens));                           // nospace
        results.add(toCamelCase(tokens));                               // camelCase (may equal original)
        results.add(toPascalCase(tokens));                              // PascalCase

        // Suffix/prefix strip: remove last token (often a UI suffix like "Btn", "Input")
        if (tokens.size() > 1) {
            List<String> withoutLast  = tokens.subList(0, tokens.size() - 1);
            List<String> withoutFirst = tokens.subList(1, tokens.size());
            results.add(String.join("-", withoutLast));
            results.add(String.join("_", withoutLast));
            results.add(toCamelCase(withoutLast));
            results.add(String.join("-", withoutFirst));
            results.add(String.join("_", withoutFirst));
            results.add(toCamelCase(withoutFirst));
        }

        // Reversed token order: "submitLogin" → "login-submit"
        if (tokens.size() == 2) {
            List<String> reversed = List.of(tokens.get(1), tokens.get(0));
            results.add(String.join("-", reversed));
            results.add(toCamelCase(reversed));
        }

        // Remove the original value itself (no point retrying what already failed)
        results.remove(value);
        results.remove(value.toLowerCase(java.util.Locale.ROOT));

        return new ArrayList<>(results);
    }

    // ──────────────────────── Mutation Generators by Locator Type ────────────────────────

    private static void addIdMutations(List<By> out, String value) {
        List<String> variants = generateValueMutations(value);
        // Same attribute, different naming convention
        for (String v : variants) {
            if (!v.isBlank()) out.add(By.id(v));
        }
        // Attribute swap: id → name (id often migrated to name)
        out.add(By.name(value));
        for (String v : variants) {
            if (!v.isBlank()) out.add(By.name(v));
        }
        // id → data-testid (common refactor in modern apps)
        out.add(By.cssSelector("[data-testid='" + cssEscape(value) + "']"));
        for (String v : variants) {
            if (!v.isBlank()) out.add(By.cssSelector("[data-testid='" + cssEscape(v) + "']"));
        }
        // id → aria-label
        out.add(By.cssSelector("[aria-label='" + cssEscape(value) + "']"));
        // id → class (id demoted to a class during a refactor)
        if (isCssIdentifier(value)) out.add(By.className(value));
        for (String v : variants) {
            if (isCssIdentifier(v)) out.add(By.className(v));
        }
        // Contains fallback — full value and each distinctive token, on id and data-id.
        if (value.length() >= 3) {
            out.add(By.cssSelector("[id*='" + cssEscape(value) + "']"));
            out.add(By.cssSelector("[data-id*='" + cssEscape(value) + "']"));
        }
        List<String> tokens = tokenize(value);
        if (tokens.size() >= 2) {
            for (String t : tokens) {
                if (t.length() < 3) continue;
                String esc = cssEscape(t);
                out.add(By.cssSelector("[id*='" + esc + "']"));
                out.add(By.cssSelector("[data-id*='" + esc + "']"));
            }
        }
    }

    private static void addNameMutations(List<By> out, String value) {
        List<String> variants = generateValueMutations(value);
        for (String v : variants) {
            if (!v.isBlank()) out.add(By.name(v));
        }
        // name → id swap
        out.add(By.id(value));
        for (String v : variants) {
            if (!v.isBlank()) out.add(By.id(v));
        }
        // name → data-testid
        out.add(By.cssSelector("[data-testid='" + cssEscape(value) + "']"));
        // Contains fallback
        if (value.length() >= 3) {
            out.add(By.cssSelector("[name*='" + cssEscape(value) + "']"));
        }
    }

    private static void addCssMutations(List<By> out, String value) {
        // CSS-module class names carry a build hash ("Header_nav__x8k2m"); a rebuild rotates only the hash, so the same selector with
        // each such class matched by its stable prefix is the same locator
        String rotated = withModuleClassPrefixes(value);
        if (rotated != null) out.add(By.cssSelector(rotated));
        // Class name mutations: ".login-btn" → ".loginBtn", ".login_btn"
        if (value.startsWith(".")) {
            String cls = value.substring(1);
            List<String> variants = generateValueMutations(cls);
            for (String v : variants) {
                if (!v.isBlank()) out.add(By.cssSelector("." + v));
            }
            if (cls.length() >= 3 && !SemanticNameExtractor.isStateOrUtilityModifier(cls)) {
                out.add(By.cssSelector("[class*='" + cssEscape(cls) + "']"));
            }
            List<String> tokens = tokenize(cls);
            for (String t : tokens) {
                if (t.length() >= 3 && !SemanticNameExtractor.isStateOrUtilityModifier(t)) {
                    out.add(By.cssSelector("[class*='" + cssEscape(t) + "']"));
                }
            }
            return;
        }

        // Attribute selector mutations: [data-testid='loginBtn'] → variants
        Pattern attrPat = Pattern.compile("\\[([\\w-]+)[*^$~]?=['\"]([^'\"]+)['\"]\\]");
        Matcher am = attrPat.matcher(value);
        if (am.find()) {
            String attr = am.group(1);
            String attrVal = am.group(2);
            String matchedSegment = am.group(0);

            // Inline style normalization (whitespace around ':' and ';' variation)
            if ("style".equalsIgnoreCase(attr)) {
                String spaced = attrVal.replaceAll(":\\s*", ": ");
                String unspaced = attrVal.replaceAll(":\\s*", ":");
                for (String s : List.of(spaced, unspaced)) {
                    String trimmed = s.replaceAll(";+$", "").trim();
                    if (!trimmed.isBlank() && !trimmed.equals(attrVal)) {
                        out.add(By.cssSelector(value.replace(matchedSegment, "[" + attr + "*='" + cssEscape(trimmed) + "']")));
                        out.add(By.cssSelector(value.replace(matchedSegment, "[" + attr + "='" + cssEscape(trimmed) + "']")));
                        out.add(By.cssSelector(value.replace(matchedSegment, "[" + attr + "='" + cssEscape(trimmed + ";") + "']")));
                    }
                }
            }

            List<String> variants = generateValueMutations(attrVal);
            for (String v : variants) {
                if (!v.isBlank()) {
                    out.add(By.cssSelector(value.replace(matchedSegment, "[" + attr + "='" + cssEscape(v) + "']")));
                }
            }
            // Contains fallback
            if (attrVal.length() >= 3) {
                out.add(By.cssSelector(value.replace(matchedSegment, "[" + attr + "*='" + cssEscape(attrVal) + "']")));
            }
            // Attribute swap
            if (attr.equals("data-testid")) {
                out.add(By.cssSelector(value.replace(matchedSegment, "[data-test='" + cssEscape(attrVal) + "']")));
                out.add(By.cssSelector(value.replace(matchedSegment, "[data-cy='" + cssEscape(attrVal) + "']")));
                if (value.equals(matchedSegment)) out.add(By.id(attrVal));
            } else if (attr.equals("id")) {
                out.add(By.cssSelector(value.replace(matchedSegment, "[data-testid='" + cssEscape(attrVal) + "']")));
                if (value.equals(matchedSegment)) out.add(By.name(attrVal));
            }
        }
    }

    // a CSS-module prefix selector the rotation mutation emits: [class*='Name__']
    private static final Pattern MODULE_PREFIX_SELECTOR = Pattern.compile("\\[class\\*='[^']*__'\\]");
    private static final Pattern WORD_THEN_DIGITS = Pattern.compile("(?i)[a-z]+\\d{1,2}");
    private static final Pattern DIGITS_THEN_WORD = Pattern.compile("\\d{1,2}[a-zA-Z]+");
    private static final Pattern MODULE_CLASS = Pattern.compile("\\.([A-Za-z][A-Za-z0-9_-]*?__)([A-Za-z0-9_-]{4,})(?![A-Za-z0-9_-])");

    private static boolean isModuleRotation(By by) {
        return by != null && by.toString().startsWith("By.cssSelector:") && MODULE_PREFIX_SELECTOR.matcher(by.toString()).find();
    }

    /** The selector with every CSS-module class ".Name__hash" replaced by [class*='Name__'], or null when it has none. */
    static String withModuleClassPrefixes(String css) {
        Matcher m = MODULE_CLASS.matcher(css);
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        while (m.find()) {
            if (!isBuildHash(m.group(2))) continue;
            m.appendReplacement(sb, Matcher.quoteReplacement("[class*='" + cssEscape(m.group(1)) + "']"));
            any = true;
        }
        if (!any) return null;
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * A build-generated segment: letters and digits mixed (x8k2m), or a short lower-first run that switches case at least twice with no
     * lowercase run longer than two (bdVaJa). Real words stay: line2, h1, 2fa, macOS, myAPI, getURL.
     */
    static boolean isBuildHash(String seg) {
        if (seg == null || seg.length() < 4) return false;
        boolean letter = false, digit = false;
        int switches = 0, run = 0, maxLowerRun = 0;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (Character.isDigit(c)) { digit = true; run = 0; continue; }
            if (!Character.isLetter(c)) { run = 0; continue; }
            letter = true;
            if (Character.isLowerCase(c)) { run++; maxLowerRun = Math.max(maxLowerRun, run); }
            else { if (i > 0 && Character.isLowerCase(seg.charAt(i - 1))) switches++; run = 0; }
        }
        if (letter && digit) return !WORD_THEN_DIGITS.matcher(seg).matches() && !DIGITS_THEN_WORD.matcher(seg).matches();
        return seg.length() <= 8 && Character.isLowerCase(seg.charAt(0)) && switches >= 2 && maxLowerRun <= 2;
    }

    private static void addXpathMutations(List<By> out, String value) {
        // If simple id-based: //*[@id='foo'] → try By.id() shorthand first
        Pattern xpathId = Pattern.compile("@id=['\"]([^'\"]+)['\"]");
        Matcher xm = xpathId.matcher(value);
        if (xm.find()) {
            String idVal = xm.group(1);
            out.add(By.id(idVal));
            List<String> variants = generateValueMutations(idVal);
            for (String v : variants) {
                if (!v.isBlank()) out.add(By.id(v));
            }
            // Also try data-testid
            out.add(By.cssSelector("[data-testid='" + cssEscape(idVal) + "']"));
        }

        // Contains → exact: //input[contains(@id,'foo')] → //input[@id='foo']
        Matcher cm = XPATH_CONTAINS_ATTR.matcher(value);
        if (cm.find()) {
            String attr = cm.group(1);
            String attrVal = cm.group(2);
            // the matched text itself is rewritten (a space after the comma or double quotes made the former literal replace a
            // no-op that re-probed the broken XPath); decision-neutral: @a='v' matches a subset of contains(@a,'v')
            out.add(By.xpath(value.replace(cm.group(0), "@" + attr + "='" + attrVal + "'")));
            out.add(By.cssSelector("[" + attr + "='" + cssEscape(attrVal) + "']"));
            List<String> variants = generateValueMutations(attrVal);
            for (String v : variants) {
                if (!v.isBlank()) out.add(By.cssSelector("[" + attr + "='" + cssEscape(v) + "']"));
            }
        }
    }

    private static void addClassMutations(List<By> out, String value) {
        // By.className("login-btn") → try variants
        List<String> variants = generateValueMutations(value);
        for (String v : variants) {
            if (isCssIdentifier(v)) out.add(By.className(v));
        }
        out.add(By.cssSelector("[class*='" + cssEscape(value) + "']"));
    }

    /**
     * {@code linkText} requires an exact match and does not tolerate incidental leading/trailing
     * whitespace (a common copy-paste artifact from a rendered page); {@code partialLinkText} is
     * the natural fallback for either flavor when the exact text has drifted slightly.
     */
    private static void addLinkTextMutations(List<By> out, String value) {
        // value is already trimmed by generateMutations before dispatch — the whitespace-drift case
        // (By.linkText(" Sign In ") vs rendered "Sign In") is fixed for free by that shared trim; what
        // was missing is trying linkText/partialLinkText mutations AT ALL instead of falling to the
        // generic id/name-style guesses, which never apply to a link-text locator. Both forms are
        // tried regardless of which strategy the broken locator used.
        if (value.isBlank()) return;
        out.add(By.linkText(value));
        out.add(By.partialLinkText(value));
    }

    private static void addGenericMutations(List<By> out, String value) {
        out.add(By.id(value));
        out.add(By.name(value));
        out.add(By.cssSelector("[data-testid='" + cssEscape(value) + "']"));
        List<String> variants = generateValueMutations(value);
        for (String v : variants) {
            if (!v.isBlank()) {
                out.add(By.id(v));
                out.add(By.name(v));
            }
        }
    }

    // ──────────────────────── String Utilities ────────────────────────

    /**
     * Escapes a value for interpolation inside a single-quoted CSS attribute selector
     * ({@code [attr='value']}), so a value containing {@code '} or {@code \} produces a valid
     * selector instead of an {@link org.openqa.selenium.InvalidSelectorException} that silently
     * drops the mutation.
     */
    static String cssEscape(String value) {
        if (value == null || value.isEmpty()) return value;
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    /**
     * Whether {@code value} is usable as a bare CSS class identifier for {@link By#className} —
     * non-blank, does not start with a digit, and contains only letters, digits, {@code -} or
     * {@code _} (a dot, space, or quote would form a compound/invalid selector).
     */
    static boolean isCssIdentifier(String value) {
        if (value == null || value.isEmpty() || Character.isDigit(value.charAt(0))) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) return false;
        }
        return true;
    }

    /**
     * Splits an identifier into lowercase tokens.
     * "loginSubmitBtn" → ["login", "submit", "btn"]
     * "login-submit-btn" → ["login", "submit", "btn"]
     * "login_submit_btn" → ["login", "submit", "btn"]
     */
    static List<String> tokenize(String value) {
        if (value == null || value.isBlank()) return List.of();
        String[] parts = CAMEL_SPLIT.split(value);
        List<String> tokens = new ArrayList<>();
        for (String p : parts) {
            String t = p.strip().toLowerCase(java.util.Locale.ROOT);
            if (!t.isEmpty()) tokens.add(t);
        }
        return tokens;
    }

    private static String toCamelCase(List<String> tokens) {
        if (tokens.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(tokens.get(0));
        for (int i = 1; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (!t.isEmpty()) {
                sb.append(Character.toUpperCase(t.charAt(0)));
                sb.append(t.substring(1));
            }
        }
        return sb.toString();
    }

    private static String toPascalCase(List<String> tokens) {
        if (tokens.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String t : tokens) {
            if (!t.isEmpty()) {
                sb.append(Character.toUpperCase(t.charAt(0)));
                sb.append(t.substring(1));
            }
        }
        return sb.toString();
    }

    /**
     * Cold start only: a unique mutation hit is taken without a baseline when the mutation kept the whole old value and, for an
     * action that needs a visible target, the element is displayed; otherwise it is handed to Tier 2 as a hint (one round trip for the
     * display check).
     */
    private static boolean coldStartAcceptable(By original, By mutation, WebElement el, boolean interactive,
                                               Ellithium.core.ai.models.HealingHints hints) {
        String reason = null;
        if (isLossyMutation(mutation)) {
            reason = "cold-start lossy mutation (fragment of the old value)";
        } else if (!keepsWholeValue(original, mutation)) {
            reason = "cold-start partial mutation (tokens dropped or reordered)";
        } else if (interactive) {
            boolean displayed;
            try { displayed = el.isDisplayed(); } catch (Exception e) { displayed = false; }
            // file inputs are usually hidden behind a styled button and still take sendKeys(path)
            if (!displayed && !isFileInput(el)) reason = "cold-start mutation hit is not displayed";
        }
        if (reason == null) return true;
        if (hints != null) hints.add(el, mutation, 0.0, reason, 1);
        return false;
    }

    private static final Pattern QUOTED = Pattern.compile("'([^']*)'|\"([^\"]*)\"");
    private static final Pattern CSS_IDENT = Pattern.compile("[#.]([A-Za-z_][\\w-]*)");
    private static final Pattern TOKEN_SPLIT = Pattern.compile(
            "(?<=\\p{Ll})(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})|[^\\p{L}\\p{N}]+");
    private static final Pattern SEGMENTS = Pattern.compile("[^\\p{L}\\p{N}]+");

    /**
     * True when the mutation's identity value has exactly the old value's tokens in the same order: a new spelling (case, separators,
     * spacing), a swapped attribute key, or a re-formatted literal. Dropped, added or reordered tokens are not the same value.
     */
    static boolean keepsWholeValue(By original, By mutation) {
        List<String> a = valueTokens(original), b = valueTokens(mutation);
        // the same words joined or split (user-name / username) are a new spelling of the whole value
        return !a.isEmpty() && (a.equals(b) || String.join("", a).equals(String.join("", b)));
    }

    static List<String> valueTokens(By by) {
        if (by == null) return List.of();
        Matcher m = BY_PARSE.matcher(by.toString());
        if (!m.find()) return List.of();
        String method = m.group(1), value = m.group(2).trim();
        StringBuilder literal = new StringBuilder();
        if ("cssSelector".equals(method) || "xpath".equals(method)) {
            Matcher q = QUOTED.matcher(value);
            while (q.find()) literal.append(' ').append(q.group(1) != null ? q.group(1) : q.group(2));
            if ("cssSelector".equals(method)) {
                Matcher c = CSS_IDENT.matcher(QUOTED.matcher(value).replaceAll(" "));
                while (c.find()) literal.append(' ').append(c.group(1));
            }
        } else {
            literal.append(value);
        }
        // build-hash segments (CSS-module / CSS-in-JS) are not part of the value's identity
        StringBuilder kept = new StringBuilder();
        for (String seg : SEGMENTS.split(literal.toString())) if (!seg.isEmpty() && !isBuildHash(seg)) kept.append(' ').append(seg);
        List<String> out = new ArrayList<>();
        for (String t : TOKEN_SPLIT.split(kept.toString())) if (!t.isBlank()) out.add(t.toLowerCase(java.util.Locale.ROOT));
        return out;
    }

    private static boolean isFileInput(WebElement el) {
        try {
            return "input".equalsIgnoreCase(el.getTagName()) && "file".equalsIgnoreCase(el.getAttribute("type"));
        } catch (Exception e) {
            return false;
        }
    }

    /** A mutation that matches only a fragment of the old value: substring / contains selectors and partial link text. */
    private static boolean isLossyMutation(By by) {
        if (by == null) return false;
        if (by.toString().startsWith("By.partialLinkText:")) return true;
        if (!isContainsMutation(by)) return false;
        // [class*='Name__'] stands for a CSS-module class with its build hash: the stable part of the old value, not a fragment
        String rest = MODULE_PREFIX_SELECTOR.matcher(by.toString()).replaceAll("");
        return rest.contains("*=") || rest.contains("contains(");
    }

    private static boolean isContainsMutation(By by) {
        if (by == null) return false;
        String s = by.toString();
        return s.contains("*=") || s.contains("contains(");
    }
}
