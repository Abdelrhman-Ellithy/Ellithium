package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.security.PIIBoundary;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

/** Round 2 hardening of the healing package: Tier-3 executor, response parsing, SQLite storage, page keys, frame-aware cache reuse. */
public class Round2HealingTest {

    // ───────────── Tier-3 executor: never rejects, bounded suite-end interrupt ─────────────

    @Test
    public void suiteEndShutdownNeverRejectsConcurrentSubmissions() throws Exception {
        ExecutorService submitters = Executors.newFixedThreadPool(8);
        AtomicInteger ran = new AtomicInteger(), rejected = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            fs.add(submitters.submit(() -> {
                for (int i = 0; i < 50; i++) {
                    try {
                        CompletableFuture.runAsync(ran::incrementAndGet, HealingContextBuilder.tier3PrepPool()).get(5, TimeUnit.SECONDS);
                    } catch (RejectedExecutionException e) {
                        rejected.incrementAndGet();
                    } catch (Exception ignored) { }
                    if (i % 10 == 0) HealingContextBuilder.shutdownTier3Pool();
                }
            }));
        }
        for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
        submitters.shutdownNow();
        assertEquals(rejected.get(), 0, "the suite-end cleanup must never make a running heal's Tier-3 submit fail");
        assertEquals(ran.get(), 400);
    }

    @Test
    public void tier3WorkersAreVirtualAndInterruptibleWithinTheBound() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Boolean> virtual = new CompletableFuture<>();
        CompletableFuture.runAsync(() -> {
            virtual.complete(Thread.currentThread().isVirtual());
            started.countDown();
            try { Thread.sleep(60_000); } catch (InterruptedException expected) { Thread.currentThread().interrupt(); }
        }, HealingContextBuilder.tier3PrepPool());
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertTrue(virtual.get(), "virtual threads never keep the JVM alive");
        long t0 = System.nanoTime();
        int stillRunning = HealingContextBuilder.interruptTier3Work(2_000L);
        assertEquals(stillRunning, 0);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_500, "bounded");
        for (int i = 0; i < 50 && HealingContextBuilder.activeTier3Workers() > 0; i++) Thread.sleep(20);
        assertEquals(HealingContextBuilder.activeTier3Workers(), 0);
    }

    // ───────────── Tier-3 answers ─────────────

    @Test
    public void decisionWrappedInProseOrMidTextFenceIsRead() {
        HealingResponseParser.ParseOutcome o = HealingResponseParser.parseTier3Outcome(
                "Looking at the list, candidate [2] is right.\n```json\n{\"decision\":\"SELECT\",\"candidateIndex\":2,\"reason\":\"label\"}\n```", 5, true);
        assertTrue(o.validStructure());
        assertEquals(o.candidates().size(), 1);
        assertEquals(o.candidates().get(0).getCandidateIndex(), 2);
    }

    @Test
    public void nonWholeOrHugeIndicesAreRejected() {
        for (String idx : new String[]{"2.7", "1e12", "-1", "0"}) {
            HealingResponseParser.ParseOutcome o = HealingResponseParser.parseTier3Outcome(
                    "{\"decision\":\"SELECT\",\"candidateIndex\":" + idx + "}", 5, true);
            assertTrue(o.candidates().isEmpty(), "index " + idx + " must not select a candidate");
            assertTrue(o.explicitAbstention(), idx);
        }
        HealingResponseParser.ParseOutcome ok = HealingResponseParser.parseTier3Outcome("{\"decision\":\"SELECT\",\"candidateIndex\":3.0}", 5, true);
        assertEquals(ok.candidates().get(0).getCandidateIndex(), 3, "a whole number written as 3.0 still names candidate 3");
    }

    @Test
    public void truncatedNullOrMalformedAnswersNeverSelect() {
        String[] bad = {"{\"decision\":\"SELECT\",\"candidateIndex\":", "null", "{\"decision\":null,\"candidateIndex\":null}",
                "{\"decision\":{\"x\":1}}", "[]", "", "   ", "{\"decision\":\"SELECT\",\"candidateIndex\":99}"};
        for (String b : bad) {
            HealingResponseParser.ParseOutcome o = HealingResponseParser.parseTier3Outcome(b, 5, true);
            assertTrue(o.candidates().isEmpty(), "must not select on: " + b);
        }
        assertTrue(HealingResponseParser.parseTier3Outcome(null, 5, true).candidates().isEmpty());
    }

    // ───────────── page keys and stored URLs ─────────────

    @Test
    public void pageKeysCarryNoSecretFragmentAndStayStableOtherwise() {
        assertEquals(AISelfHealer.pageContextOfUrl("https://a.test/cb#access_token=abc&state=1"), "https://a.test/cb");
        assertEquals(AISelfHealer.pageContextOfUrl("https://a.test/p?x=1#/route?y=2"), "https://a.test/p#/route?y=2",
                "no secret name in the route: the pre-Round-2 key is kept");
        assertEquals(AISelfHealer.pageContextOfUrl("https://a.test/p?x=1#anchor"), "https://a.test/p#anchor");
        assertEquals(AISelfHealer.pageContextOfUrl("file:///C:/site/index.html"), "file:///C:/site/index.html");
        assertEquals(AISelfHealer.pageContextOfUrl("https://a.test/app;token=abc/page"), "https://a.test/app;token=[REDACTED]/page",
                "a path parameter secret never reaches a key");
        assertEquals(AISelfHealer.pageContextOfUrl("https://a.test/app;jsessionid=A1/page"), "https://a.test/app;jsessionid=A1/page",
                "non-secret names are left as they are");
        Random r = new Random(9);
        String[] parts = {"https://a.test/", "p", "?", "#", "/", "!/", "access_token=", "token=", "x=", "&", ";", "id", "1", "#/r"};
        for (int i = 0; i < 20_000; i++) {
            StringBuilder u = new StringBuilder("https://a.test/");
            for (int k = r.nextInt(8); k > 0; k--) u.append(parts[r.nextInt(parts.length)]);
            String url = u.toString();
            assertEquals(AISelfHealer.pageContextOfUrl(PIIBoundary.redactUrl(url)), AISelfHealer.pageContextOfUrl(url),
                    "a redacted stored URL must derive the same baseline key: " + url);
        }
    }

    @Test
    public void storedKeysAndUrlsAreRedactedOnLoad() throws Exception {
        assertEquals(BaselineStore.redactKey("https://a.test/cb#access_token=abc##By.id: x"), "https://a.test/cb##By.id: x");
        assertEquals(BaselineStore.redactKey("https://a.test/#/cart##By.id: x"), "https://a.test/#/cart##By.id: x");
        assertEquals(BaselineStore.redactKey("https://a.test/a;sid=9/p##By.id: x"), "https://a.test/a;sid=[REDACTED]/p##By.id: x");
        assertEquals(BaselineStore.redactKey("com.shop.app##By.id: x"), "com.shop.app##By.id: x", "app-package keys unchanged");
        ElementFingerprint fp = new ElementFingerprint();
        java.lang.reflect.Field f = ElementFingerprint.class.getDeclaredField("pageUrl");
        f.setAccessible(true);
        f.set(fp, "https://a.test/cb?code=s3cret#id_token=abc");
        assertTrue(fp.redactPageUrl());
        assertEquals(fp.getPageUrl(), "https://a.test/cb?code=[REDACTED]");
        assertFalse(fp.redactPageUrl(), "idempotent");
    }

    // ───────────── SQLite ─────────────

    @Test
    public void eightThreadsWriteAndReadWithoutLossOrErrors() throws Exception {
        Path dir = Files.createTempDirectory("ell-sqlite");
        BaselineSqliteStorage db = new BaselineSqliteStorage(dir.resolve("b.db"));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            int tt = t;
            fs.add(pool.submit(() -> {
                boolean ok = true;
                for (int i = 0; i < 25; i++) {
                    ElementFingerprint fp = new ElementFingerprint();
                    ok &= db.upsertBatch(Map.of("k-" + tt + "-" + i, List.of(fp), "shared", List.of(fp)));
                    db.loadAll();
                }
                return ok;
            }));
        }
        for (Future<Boolean> f : fs) assertTrue(f.get(120, TimeUnit.SECONDS), "every batch committed (busy_timeout waits for the lock)");
        pool.shutdownNow();
        assertEquals(db.count(), 8 * 25 + 1);
        assertFalse(db.isUnusable());
    }

    @Test
    public void corruptDatabaseIsQuarantinedAndRecreated() throws Exception {
        Path dir = Files.createTempDirectory("ell-sqlite-corrupt");
        Path file = dir.resolve("b.db");
        Files.write(file, "this is not a database, just bytes".repeat(200).getBytes());
        BaselineSqliteStorage db = new BaselineSqliteStorage(file);
        assertTrue(db.loadAll().isEmpty());
        assertFalse(db.isUnusable(), "a fresh database replaces the corrupt one");
        assertTrue(db.upsertBatch(Map.of("k", List.of(new ElementFingerprint()))));
        assertEquals(db.count(), 1);
        try (var files = Files.list(dir)) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().startsWith("b.db.corrupt-")), "the corrupt file is kept for inspection");
        }
    }

    @Test
    public void unusableDatabaseDegradesToNoOps() throws Exception {
        Path dir = Files.createTempDirectory("ell-sqlite-dir");
        Path notAFile = Files.createDirectories(dir.resolve("b.db"));   // a directory where the database should be: cannot be opened
        BaselineSqliteStorage db = new BaselineSqliteStorage(notAFile);
        assertFalse(db.upsertBatch(Map.of("k", List.of(new ElementFingerprint()))));
        assertTrue(db.isUnusable());
        assertTrue(db.loadAll().isEmpty());
        assertFalse(db.upsertBatch(Map.of("k", List.of(new ElementFingerprint()))), "no-op, no exception, no retry storm");
        assertTrue(BaselineSqliteStorage.isCorruption(new java.sql.SQLException("[SQLITE_NOTADB] file is not a database")));
        assertFalse(BaselineSqliteStorage.isCorruption(new java.sql.SQLException("database is locked")));
    }

    // ───────────── frame-aware heal cache ─────────────

    @Test
    public void cachedHealInAnotherFrameIsReusedWithOneLookup() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        WebElement el = mock(WebElement.class);
        page.finder = p -> p.equals(List.of(1L)) ? List.of(el) : List.of();
        page.identity = p -> List.of(2L, "", "https://pay.test/frame");
        WebDriver driver = page.driver;
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(driver, new HealingOrchestrator.FramePosition(List.of(), 2),
                By.id("pay"), List.of(1L), "2||https://pay.test/frame", 0.93);
        assertNotNull(out);
        assertSame(out.element(), el);
        assertEquals(out.score(), 0.93, 1e-12);
        assertEquals(page.path, List.of(1L), "the driver stays where the element lives");
    }

    @Test
    public void cachedHealThatNoLongerResolvesUniquelyFallsBackInTheCallerFrame() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(0L), List.of(List.of(0L), List.of(1L)));
        page.finder = p -> List.of(mock(WebElement.class), mock(WebElement.class));
        WebDriver driver = page.driver;
        page.identity = p -> List.of(2L, "", "https://pay.test/frame");
        assertNull(HealingOrchestrator.reuseFramedHeal(driver, new HealingOrchestrator.FramePosition(List.of(0L), 2),
                By.id("pay"), List.of(1L), "2||https://pay.test/frame", 0.9));
        assertEquals(page.path, List.of(0L), "back in the caller's frame for the full heal");
    }
}
