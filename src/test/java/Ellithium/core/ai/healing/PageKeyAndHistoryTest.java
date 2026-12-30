package Ellithium.core.ai.healing;

import Ellithium.Utilities.interactions.ClickEffectMonitorRouteAccess;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.security.PIIBoundary;
import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.testng.Assert.*;

/**
 * Page keys change only for secret-bearing fragments (non-secret SPA fragments keep separate warm baselines), merged histories stay
 * within the history bound, the click-effect route rule uses the same secret names, and no vendor-specific strategy is left in the
 * semantic resolver.
 */
public class PageKeyAndHistoryTest {

    @Test
    public void nonSecretFragmentsKeepSeparatePageKeys() {
        String reviews = AISelfHealer.pageContextOfUrl("https://shop.test/item/7#tab=reviews");
        String details = AISelfHealer.pageContextOfUrl("https://shop.test/item/7#tab=details");
        assertEquals(reviews, "https://shop.test/item/7#tab=reviews");
        assertNotEquals(reviews, details, "two tabs must not share (and on load merge) their baselines");
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/list#page=2"), "https://shop.test/list#page=2");
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/#/items=5&sort=asc"), "https://shop.test/#/items=5&sort=asc");
        assertEquals(BaselineStore.redactKey("https://shop.test/item/7#tab=reviews##By.id: buy"), "https://shop.test/item/7#tab=reviews##By.id: buy",
                "stored non-secret keys are not migrated");
    }

    @Test
    public void secretFragmentsAreRemovedFromKeys() {
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/cb#access_token=eyJ.a.b&token_type=bearer&state=xyz"),
                "https://shop.test/cb", "the OAuth implicit-flow fragment never reaches a key");
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/cb#state=xyz&id_token=abc"), "https://shop.test/cb");
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/#/cb;token=abc"), "https://shop.test/#/cb");
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/#/cb&code=abc"), "https://shop.test/#/cb");
        assertEquals(AISelfHealer.pageContextOfUrl("https://shop.test/#/access_token=abc"), "https://shop.test/",
                "a route made only of a secret leaves no fragment");
        assertEquals(PIIBoundary.stripSecretFragment("https://shop.test/#!/cb?session=1"), "https://shop.test/#!/cb");
        // names are whole parameter names: a parameter merely containing one is not a secret
        assertEquals(PIIBoundary.stripSecretFragment("https://shop.test/x#monkey=1"), "https://shop.test/x#monkey=1");
        assertEquals(PIIBoundary.stripSecretFragment("https://shop.test/x#TOKEN=1"), "https://shop.test/x", "case-insensitive");
    }

    @Test
    public void redactedStoredUrlStillDerivesTheLiveKey() {
        String[] urls = {"https://a.test/cb#access_token=s&state=1", "https://a.test/#/r;sid=9/x", "https://a.test/p#tab=a",
                "https://a.test/p?code=1#/route?token=2", "https://a.test/#/items=5&auth=x&y=1"};
        for (String u : urls) {
            assertEquals(AISelfHealer.pageContextOfUrl(PIIBoundary.redactUrl(u)), AISelfHealer.pageContextOfUrl(u), u);
        }
    }

    @Test
    public void mergedHistoriesKeepTheNewestWithinTheBound() {
        java.util.function.LongFunction<ElementFingerprint> at = t ->
                new com.google.gson.Gson().fromJson("{\"lastSeenEpoch\":" + t + "}", ElementFingerprint.class);
        List<ElementFingerprint> merged = BaselineStore.mergeHistories(
                List.of(at.apply(10), at.apply(40), at.apply(50)), List.of(at.apply(20), at.apply(60)));
        assertEquals(merged.size(), BaselineStore.MAX_HISTORY);
        assertEquals(merged.stream().map(ElementFingerprint::getLastSeenEpoch).toList(), List.of(40L, 50L, 60L),
                "oldest to newest, the newest MAX_HISTORY kept");
        assertEquals(BaselineStore.mergeHistories(List.of(at.apply(5)), List.of(at.apply(1))).stream()
                .map(ElementFingerprint::getLastSeenEpoch).toList(), List.of(1L, 5L));
    }

    @Test
    public void clickEffectRouteRuleUsesThePrivacyRuleNames() throws Exception {
        java.lang.reflect.Field f = PIIBoundary.class.getDeclaredField("SECRET_PARAM_NAMES");
        f.setAccessible(true);
        assertEquals(f.get(null), "(?:" + ClickEffectMonitorRouteAccess.secretNames() + ")=");
    }

    @Test
    public void noVendorSpecificStrategyInTheSemanticResolver() throws Exception {
        String src = Files.readString(Path.of("src/main/java/Ellithium/core/ai/healing/SemanticLocatorResolver.java"));
        assertFalse(src.contains("o_field_many2one"), "Rule 2: no site / vendor-specific selector in src/main");
        assertFalse(src.toLowerCase(java.util.Locale.ROOT).contains("many2one"));
        assertFalse(src.toLowerCase(java.util.Locale.ROOT).contains("odoo"));
    }
}
