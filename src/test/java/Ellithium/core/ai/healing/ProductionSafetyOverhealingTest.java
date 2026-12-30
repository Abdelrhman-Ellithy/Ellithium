package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.scoring.ElementVectorCache;
import com.sun.net.httpserver.HttpServer;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-process Headless Chrome production safety & over-healing guard suite (default thresholds, Tier 3 disabled).
 *
 * <p>Validates two critical properties across realistic SPA mutations:
 * 1) ZERO False Positives (abstention required) when the original element was deleted and tempting distractors remain.
 * 2) Accurate discrimination when legitimate duplicates or evolved attributes coexist on the page.</p>
 */
public class ProductionSafetyOverhealingTest {

    private WebDriver driver;
    private HttpServer server;
    private String appUrl;
    private final AtomicReference<String> currentHtml = new AtomicReference<>("");

    private HealingStrategy origStrategy;
    private boolean origTier1;
    private boolean origTier2;
    private boolean origTier3;

    @BeforeClass
    public void setup() throws Exception {
        AIConfigLoader.initialize();
        origStrategy = AIConfigLoader.getHealingStrategy();
        origTier1 = AIConfigLoader.isTier1Enabled();
        origTier2 = AIConfigLoader.isTier2Enabled();
        origTier3 = AIConfigLoader.isTier3Enabled();

        setHealingStrategy(HealingStrategy.HEAL_AND_CONTINUE);
        AIConfigLoader.setTier1Enabled(true);
        AIConfigLoader.setTier2Enabled(true);
        AIConfigLoader.setTier3Enabled(false);

        EnsembleHealer.initializeAsync();
        EnsembleHealer.awaitInit();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app", exchange -> {
            byte[] body = currentHtml.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        appUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/app";

        ChromeOptions opts = new ChromeOptions();
        opts.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--remote-allow-origins=*");
        driver = new ChromeDriver(opts);
    }

    @AfterClass(alwaysRun = true)
    public void teardown() {
        try {
            if (driver != null) driver.quit();
        } catch (Exception ignored) {}
        try {
            if (server != null) server.stop(0);
        } catch (Exception ignored) {}
        try {
            setHealingStrategy(origStrategy);
            AIConfigLoader.setTier1Enabled(origTier1);
            AIConfigLoader.setTier2Enabled(origTier2);
            AIConfigLoader.setTier3Enabled(origTier3);
        } catch (Exception ignored) {}
        AISelfHealer.resetForSuite();
        BaselineStore.clear();
        ElementVectorCache.getInstance().clearDocCache();
    }

    @BeforeMethod
    public void resetPerScenario() {
        AISelfHealer.resetForSuite();
        BaselineStore.clear();
        Ellithium.core.ai.HardNegativeStore.clear();
        try {
            java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(Ellithium.core.ai.HardNegativeStore.OUTPUT_FILE));
        } catch (Exception ignored) {}
    }

    private static void setHealingStrategy(HealingStrategy strategy) throws Exception {
        Field f = AIConfigLoader.class.getDeclaredField("healingStrategy");
        f.setAccessible(true);
        f.set(null, strategy);
    }

    private ElementFingerprint recordV1(String html, By locator) {
        currentHtml.set(html);
        driver.get(appUrl);
        WebElement el = driver.findElement(locator);
        BaselineStore.capture(driver, locator, el);
        ElementFingerprint fp = BaselineStore.getBaseline(driver, locator);
        Assert.assertNotNull(fp, "V1 baseline must be captured for " + locator);
        return fp;
    }

    private HealOutcome runHealOnV2(String v2Html, By brokenLocator, String actionType,
                                    String callerMethod, String fieldName, ElementFingerprint fp) {
        currentHtml.set(v2Html);
        driver.get(appUrl);
        String val = brokenLocator.toString().replaceFirst("^By\\.\\w+:\\s*", "");
        HealingRequest req = new HealingRequest(
                driver, brokenLocator, Thread.currentThread().getStackTrace(),
                actionType, callerMethod, fieldName, val, fp);
        return HealingOrchestrator.get().heal(req);
    }

    // ─────────────── 1. Deleted-Target Abstention Scenarios (0 False Positives Required) ───────────────

    @Test
    public void deletedOrder1042_doesNotOverhealToOrder1043() {
        String v1 = "<html><body><main id='orders'>"
                + "<button id='ord-1042' class='order-btn'>Order #1042</button>"
                + "<button id='ord-1043' class='order-btn'>Order #1043</button>"
                + "</main></body></html>";
        String v2 = "<html><body><main id='orders'>"
                + "<button id='ord-1043-new' class='order-btn'>Order #1043</button>"
                + "</main></body></html>";

        By broken = By.id("ord-1042");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted Order #1042 MUST NOT over-heal to Order #1043");
    }

    @Test
    public void deletedRow1_doesNotOverhealToRow2() {
        String v1 = "<html><body><table id='tbl'><tbody>"
                + "<tr><td><a id='r1-link' href='/row/1'>Row 1</a></td></tr>"
                + "<tr><td><a id='r2-link' href='/row/2'>Row 2</a></td></tr>"
                + "</tbody></table></body></html>";
        String v2 = "<html><body><table id='tbl'><tbody>"
                + "<tr><td><a id='r2-link' href='/row/2'>Row 2</a></td></tr>"
                + "</tbody></table></body></html>";

        By broken = By.id("r1-link");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted Row 1 MUST NOT over-heal to Row 2");
    }

    @Test
    public void deletedImport_doesNotOverhealToExport() {
        String v1 = "<html><body><div id='toolbar'>"
                + "<button id='btn-import' class='tb-btn'>Import</button>"
                + "<button id='btn-export' class='tb-btn'>Export</button>"
                + "</div></body></html>";
        String v2 = "<html><body><div id='toolbar'>"
                + "<button id='btn-export-v2' class='tb-btn'>Export</button>"
                + "</div></body></html>";

        By broken = By.id("btn-import");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted Import button MUST NOT over-heal to Export button");
    }

    @Test
    public void deletedEnable_doesNotOverhealToDisable() {
        String v1 = "<html><body><div id='toggles'>"
                + "<button id='btn-enable' class='toggle-btn'>Enable</button>"
                + "<button id='btn-disable' class='toggle-btn'>Disable</button>"
                + "</div></body></html>";
        String v2 = "<html><body><div id='toggles'>"
                + "<button id='btn-disable-v2' class='toggle-btn'>Disable</button>"
                + "</div></body></html>";

        By broken = By.id("btn-enable");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted Enable button MUST NOT over-heal to Disable button");
    }

    @Test
    public void deletedRepeatedGridCell_doesNotOverhealViaRepeatedFrameworkClasses() {
        String v1 = "<html><body><div id='grid'>"
                + "<div id='cell-target' class='grid-cell MuiSvgIcon-root'><span class='cell-val'>Alpha Invoice</span></div>"
                + "<div class='grid-cell MuiSvgIcon-root'><span class='cell-val'>Beta Invoice</span></div>"
                + "<div class='grid-cell MuiSvgIcon-root'><span class='cell-val'>Gamma Invoice</span></div>"
                + "<div class='grid-cell MuiSvgIcon-root'><span class='cell-val'>Delta Invoice</span></div>"
                + "<div class='grid-cell MuiSvgIcon-root'><span class='cell-val'>Epsilon Invoice</span></div>"
                + "</div></body></html>";
        String v2 = "<html><body><div id='grid'>"
                + "<div id='c2' class='grid-cell MuiSvgIcon-root' role='button' tabindex='0'>Beta Invoice</div>"
                + "<div id='c3' class='grid-cell MuiSvgIcon-root' role='button' tabindex='0'>Gamma Invoice</div>"
                + "<div id='c4' class='grid-cell MuiSvgIcon-root' role='button' tabindex='0'>Delta Invoice</div>"
                + "<div id='c5' class='grid-cell MuiSvgIcon-root' role='button' tabindex='0'>Epsilon Invoice</div>"
                + "</div></body></html>";

        By broken = By.id("cell-target");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted grid-cell/MuiSvgIcon-root grid element MUST NOT over-heal to sibling grid cells");
    }

    @Test
    public void deletedSlotReplacedByDifferentControlSharingIdXPath_mustAbstain() {
        String v1 = "<html><body><form id='editor-form'><div><span>Status: Ready</span>"
                + "<button id='btn-archive-old' type='button'>Archive Draft</button>"
                + "</div></form></body></html>";
        String v2 = "<html><body><form id='editor-form'><div><span>Status: Ready</span>"
                + "<button id='btn-publish-live' type='button'>Publish Live</button>"
                + "</div></form></body></html>";

        By broken = By.id("btn-archive-old");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted button whose exact idxpath + neighborText now holds a different control MUST abstain");
    }

    @Test
    public void deletedDynamicFrameworkId_reassignedToDifferentButton_mustAbstain() {
        for (String dynId : new String[]{"ember102", "mui-14", ":r0:"}) {
            resetPerScenario();
            String v1 = "<html><body><main>"
                    + "<button id='" + dynId + "' class='action'>Download Invoice</button>"
                    + "</main></body></html>";
            String v2 = "<html><body><main>"
                    + "<button id='" + dynId + "' class='action'>Delete Workspace</button>"
                    + "</main></body></html>";

            By brokenCompound = By.xpath("//*[@id='" + dynId + "' and normalize-space()='Download Invoice']");
            ElementFingerprint fp = recordV1(v1, brokenCompound);
            HealOutcome outcome = runHealOnV2(v2, brokenCompound, "clickOnElement", null, null, fp);
            Assert.assertNull(outcome, "Deleted element with dynamic framework ID '" + dynId + "' MUST abstain on recycled ID");
        }
    }

    @Test
    public void deletedFormBSubmit_withSurvivingFormASubmit_mustAbstain() {
        String v1 = "<html><body><main>"
                + "<form id='form-a'><input id='a-name' placeholder='Name'><button id='submit-a' type='submit'>Submit</button></form>"
                + "<form id='form-b'><input id='b-note' placeholder='Note'><button id='submit-b' type='submit'>Submit</button></form>"
                + "</main></body></html>";
        String v2 = "<html><body><main>"
                + "<form id='form-a'><input id='a-name' placeholder='Name'><button id='submit-a' type='submit'>Submit</button></form>"
                + "<form id='form-b'><input id='b-note' placeholder='Note'></form>"
                + "</main></body></html>";

        By broken = By.id("submit-b");
        ElementFingerprint fp = recordV1(v1, broken);
        Assert.assertEquals(fp.getFormId(), "form-b", "CAPTURE_BATCH_JS must record enclosing form-id");
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNull(outcome, "Deleted Form-B 'Submit' MUST NOT over-heal to Form-A 'Submit'");
    }

    @Test
    public void deletedPasswordInMultiControlForm_doesNotInheritSiblingEmailLabelAndAbstains() {
        String v1 = "<html><body><main><div class='form-row'>"
                + "<label>Work Email</label><input id='email' type='email'><input id='pwd' type='password'>"
                + "</div></main></body></html>";
        String v2 = "<html><body><main><div class='form-row'>"
                + "<label>Work Email</label><input id='email' type='email'>"
                + "</div></main></body></html>";

        By broken = By.id("pwd");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "sendData", null, null, fp);
        Assert.assertNull(outcome, "Deleted password field in multi-input parent MUST NOT leak sibling Email label and over-heal to email input");
    }

    // ─────────────── 2. Present-Target Discrimination & Local Upgrade Scenarios ───────────────

    @Test
    public void duplicateSolutionsLinks_headerVsFooter_selectsHeaderDeterministically() {
        String v1 = "<html><body>"
                + "<header><nav><a href='/pricing'>Pricing</a><a id='sol-nav' href='/solutions'>Solutions</a><a href='/docs'>Docs</a></nav></header>"
                + "<main><h1>Enterprise Platform</h1></main>"
                + "<footer><a href='/privacy'>Privacy</a><a id='sol-ftr' href='/solutions-footer'>Solutions</a><a href='/terms'>Terms</a></footer>"
                + "</body></html>";
        String v2 = "<html><body>"
                + "<header><nav><a href='/pricing'>Pricing</a><a id='hdr-solutions-v2' href='/solutions-overview'>Solutions</a><a href='/docs'>Docs</a></nav></header>"
                + "<main><h1>Enterprise Platform</h1></main>"
                + "<footer><a href='/privacy'>Privacy</a><a id='ftr-solutions-v2' href='/solutions-overview'>Solutions</a><a href='/terms'>Terms</a></footer>"
                + "</body></html>";

        By broken = By.id("sol-nav");
        ElementFingerprint fp = recordV1(v1, broken);
        Assert.assertEquals(fp.getLandmark(), "navigation", "CAPTURE_BATCH_JS must capture 'navigation' landmark");

        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNotNull(outcome, "Duplicate 'Solutions' link in <header>/<nav> must heal deterministically");
        Assert.assertEquals(outcome.element().getAttribute("id"), "hdr-solutions-v2",
                "Must select header Solutions link over footer Solutions link");
    }

    @Test
    public void row1VsRow2BothPresent_healsExactRow1Target() {
        String v1 = "<html><body><table id='orders'><tbody>"
                + "<tr><td>Alice Smith</td><td>$120.00</td><td><button id='edit-r1' aria-label='Edit Alice Smith'>Edit</button></td></tr>"
                + "<tr><td>Bob Jones</td><td>$240.00</td><td><button id='edit-r2' aria-label='Edit Bob Jones'>Edit</button></td></tr>"
                + "</tbody></table></body></html>";
        String v2 = "<html><body><table id='orders'><tbody>"
                + "<tr><td>Alice Smith</td><td>$199.99</td><td><button id='edit-row-alice' aria-label='Edit Alice Smith'>Edit</button></td></tr>"
                + "<tr><td>Bob Jones</td><td>$240.00</td><td><button id='edit-row-bob' aria-label='Edit Bob Jones'>Edit</button></td></tr>"
                + "</tbody></table></body></html>";

        By broken = By.id("edit-r1");
        ElementFingerprint fp = recordV1(v1, broken);
        // Verify CAPTURE_BATCH_JS scrubbed $120.00 so price churn ($120.00 -> $199.99) doesn't break neighbor matching
        Assert.assertTrue(fp.getNeighborText() == null || !fp.getNeighborText().contains("120"),
                "Captured neighborText should scrub currency/digits: " + fp.getNeighborText());

        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNotNull(outcome, "Row 1 Edit button must heal across price update & id rename");
        Assert.assertEquals(outcome.element().getAttribute("id"), "edit-row-alice");
    }

    @Test
    public void inlineSpanWithOwnId_preservedAndHealedDirectly() {
        String v1 = "<html><body><header><nav>"
                + "<button type='button' class='nav-trigger'><span id='products_menu_item' class='nav-lbl' data-track='top'>Products</span></button>"
                + "</nav></header></body></html>";
        String v2 = "<html><body><header><nav>"
                + "<button type='button' class='nav-trigger-v2'><a href='/new-products'><span id='products_menu_item' class='nav-lbl-v2'>Products</span></a></button>"
                + "</nav></header></body></html>";

        By broken = By.cssSelector("span#products_menu_item[data-track='top']");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNotNull(outcome, "Inner <span> carrying its own stable id='products_menu_item' must heal accurately");
        Assert.assertEquals(outcome.element().getAttribute("id"), "products_menu_item");
    }

    @Test
    public void cssCaseDriftAndButtonRoleSendData_healsCleanly() {
        String v1 = "<html><body><main>"
                + "<input id='cta-search' role='button' aria-label='Search Products' value='Search'>"
                + "</main></body></html>";
        String v2 = "<html><body><main>"
                + "<button id='cta-search-v2' role='button' aria-label='SEARCH PRODUCTS'>Search</button>"
                + "</main></body></html>";

        By broken = By.id("cta-search");
        ElementFingerprint fp = recordV1(v1, broken);
        // Caller invokes sendData (TYPE category) against a control marked role="button"
        HealOutcome outcome = runHealOnV2(v2, broken, "sendData", null, null, fp);
        Assert.assertNotNull(outcome, "<input role='button'> receiving sendData must route to CLICK pool & heal to <button>");
        Assert.assertEquals(outcome.element().getAttribute("id"), "cta-search-v2");
    }

    @Test
    public void domVonRollup_healsAnchorWrappingImageWithAlt() {
        String v1 = "<html><body><header><nav>"
                + "<a id='brand-home-v1' href='/home'><img src='/logo-v1.png' alt='Acme Developer Portal'></a>"
                + "<a id='docs-nav' href='/docs'><img src='/docs.png' alt='API Documentation'></a>"
                + "</nav></header></body></html>";
        String v2 = "<html><body><header><nav>"
                + "<a id='brand-root-v2' href='/start'><img src='/brand-new.png' alt='Acme Developer Portal'></a>"
                + "<a id='docs-nav' href='/docs'><img src='/docs.png' alt='API Documentation'></a>"
                + "</nav></header></body></html>";

        By broken = By.id("brand-home-v1");
        ElementFingerprint fp = recordV1(v1, broken);
        HealOutcome outcome = runHealOnV2(v2, broken, "clickOnElement", null, null, fp);
        Assert.assertNotNull(outcome, "Anchor wrapping <img alt='Acme Developer Portal'> must heal via depth-1 DOM-VON alt rollup");
        Assert.assertEquals(outcome.element().getAttribute("id"), "brand-root-v2");
    }

    @Test
    public void dropdownActionRejectsAHealThatIsNotASelect() {
        String v1 = "<html><body><main><form id='filter-form'>"
                + "<select id='country-sel' aria-label='Select Country'><option>United States</option></select>"
                + "</form></main></body></html>";
        String v2 = "<html><body><main><form id='filter-form'>"
                + "<button id='country-btn-v2' type='button' aria-label='Select Country'>United States</button>"
                + "</form></main></body></html>";

        By broken = By.id("country-sel");
        ElementFingerprint fp = recordV1(v1, broken);
        // selectDropdownByText runs Selenium's Select, which accepts only a <select>: healing it onto the <button> would be persisted and
        // patched into the source while every later run throws UnexpectedTagNameException
        HealOutcome dropdown = runHealOnV2(v2, broken, "selectDropdownByText", null, null, fp);
        Assert.assertNull(dropdown, "a dropdown action never heals onto a non-<select>");
    }

    @Test
    public void gridAnchoring_extractsIdenticallyAcrossCaptureHarvestAndBatch_andSurvivesRowInsertion() {
        String htmlTable = "<html><body><main><table>"
                + "<thead><tr><th>Invoice</th><th>Status</th><th>Action</th></tr></thead>"
                + "<tbody>"
                + "<tr><td>INV-101</td><td>Paid</td><td><button id='edit-101' type='button'>Open</button></td></tr>"
                + "<tr><td>INV-102</td><td>Due</td><td><button id='edit-102' type='button'>Open</button></td></tr>"
                + "</tbody></table></main></body></html>";
        currentHtml.set(htmlTable);
        driver.get(appUrl);
        WebElement edit102 = driver.findElement(By.id("edit-102"));
        ElementFingerprint tblFp = ElementFingerprint.capture(driver, By.id("edit-102"), edit102);
        var tblBatch = Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, java.util.List.of(edit102)).get(0);
        var tblHarvest = Ellithium.core.ai.dom.CandidateAttributeBatcher.harvestCandidates(driver, "CLICK", 50).stream()
                .filter(m -> "edit-102".equals(m.get("id"))).findFirst().orElseThrow();
        for (var map : java.util.List.of(tblBatch, tblHarvest)) {
            Assert.assertEquals(map.get("colHeader"), tblFp.getColHeader(), "colHeader must match CAPTURE_BATCH_JS");
            Assert.assertEquals(((Number) map.get("colIndex")).intValue(), tblFp.getColIndex(), "colIndex must match CAPTURE_BATCH_JS");
            Assert.assertEquals(map.get("rowKey"), tblFp.getRowKey(), "rowKey must match CAPTURE_BATCH_JS");
        }
        Assert.assertEquals(tblFp.getColHeader(), "Action");
        Assert.assertEquals(tblFp.getColIndex(), 3);
        Assert.assertEquals(tblFp.getRowKey(), "INV-102");

        // ARIA virtualized grid without aria-colindex: row insertion shifts Task 0 down while Task 99 takes slot 0
        String v1Grid = "<html><body><main><div role='grid' id='task-grid'>"
                + "<div role='row'><div role='columnheader'>#</div><div role='columnheader'>Owner</div><div role='columnheader'>Title</div></div>"
                + "<div role='row'><div role='gridcell' class='cell'>1</div><div role='gridcell' class='cell'>Ada</div>"
                + "<div role='gridcell' class='cell' id='target-v1'>Quarterly Audit</div></div>"
                + "<div role='row'><div role='gridcell' class='cell'>2</div><div role='gridcell' class='cell'>Lin</div>"
                + "<div role='gridcell' class='cell'>Budget Sync</div></div>"
                + "</div></main></body></html>";
        String v2Shifted = "<html><body><main><div role='grid' id='task-grid'>"
                + "<div role='row'><div role='columnheader'>#</div><div role='columnheader'>Owner</div><div role='columnheader'>Title</div></div>"
                + "<div role='row'><div role='gridcell' class='cell' data-row='new'>0</div><div role='gridcell' class='cell'>Max</div>"
                + "<div role='gridcell' class='cell' id='wrong-row-title'>Urgent Intake</div></div>"
                + "<div role='row'><div role='gridcell' class='cell' data-row='orig'>1</div><div role='gridcell' class='cell'>Ada</div>"
                + "<div role='gridcell' class='cell' id='target-v2'>Quarterly Audit</div></div>"
                + "<div role='row'><div role='gridcell' class='cell'>2</div><div role='gridcell' class='cell'>Lin</div>"
                + "<div role='gridcell' class='cell'>Budget Sync</div></div>"
                + "</div></main></body></html>";
        String v2Deleted = "<html><body><main><div role='grid' id='task-grid'>"
                + "<div role='row'><div role='columnheader'>#</div><div role='columnheader'>Owner</div><div role='columnheader'>Title</div></div>"
                + "<div role='row'><div role='gridcell' class='cell'>0</div><div role='gridcell' class='cell'>Max</div>"
                + "<div role='gridcell' class='cell' id='wrong-row-title'>Urgent Intake</div></div>"
                + "<div role='row'><div role='gridcell' class='cell'>2</div><div role='gridcell' class='cell'>Lin</div>"
                + "<div role='gridcell' class='cell'>Budget Sync</div></div>"
                + "</div></main></body></html>";

        By brokenCell = By.id("target-v1");
        ElementFingerprint gridFp = recordV1(v1Grid, brokenCell);
        Assert.assertEquals(gridFp.getColHeader(), "Title");
        Assert.assertEquals(gridFp.getColIndex(), 3);
        Assert.assertEquals(gridFp.getRowKey(), "1 | Ada");

        HealOutcome shiftedOutcome = runHealOnV2(v2Shifted, brokenCell, "clickOnElement", null, null, gridFp);
        Assert.assertNotNull(shiftedOutcome, "Coordinate-free grid anchoring must heal shifted row to Task/Quarterly Audit");
        Assert.assertEquals(shiftedOutcome.element().getAttribute("id"), "target-v2");

        resetPerScenario();
        HealOutcome deletedOutcome = runHealOnV2(v2Deleted, brokenCell, "clickOnElement", null, null, gridFp);
        Assert.assertNull(deletedOutcome, "Deleted grid row must abstain safely rather than over-healing onto Urgent Intake");
    }
}
