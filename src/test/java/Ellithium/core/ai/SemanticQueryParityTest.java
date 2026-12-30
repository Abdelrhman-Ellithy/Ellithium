package Ellithium.core.ai;

import Ellithium.core.ai.scoring.SemanticQueryBuilder;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Train/serve PARITY guard for the Tier 3 query string.
 *
 * <p>The local model is fine-tuned on queries produced by {@code build_query_v2} in
 * {@link SemanticQueryBuilder#build}. If the two diverge, the model is served a different string
 * than it trained on (train/serve skew) and Tier 3 silently degrades — this class has bitten the
 * project repeatedly (action-expansion skew, the missing token dedup).
 *
 * <p>The {@code expected} strings below are GROUND TRUTH captured by running the real Python
 * {@code build_query_v2} (see the cases in the data provider). Each Java call uses the SERVE-form
 * Ellithium action (e.g. {@code sendData}) whose {@code expandAction} must map to the same tokens as
 * the TRAIN-form action ({@code type}) — that mapping equality is exactly what we are guarding.
 *
 * and update both sides in the same commit.
 */
public class SemanticQueryParityTest {

    /**
     * Columns: label, serve action, broken locator, method, then last-known fingerprint fields
     * (text, id, ariaLabel, placeholder, dataTestId, tag) as build() takes them, then the expected
     * query string from Python build_query_v2. READABLE cases pass a null lastText (buildFromContext
     * drops it for READABLE actions — that de-poisoning is part of the parity).
     */
    @DataProvider(name = "parityCases")
    public Object[][] parityCases() {
        return new Object[][]{
                // click, By-prefixed locator, cold start (no fingerprint)
                {"click cold", "clickOnElement", "By.id: loginBtn", "clickLoginButton",
                        null, null, null, null, null, null,
                        "click press login btn button"},
                // click, raw locator, with fingerprint (id+tag)
                {"click hot", "clickOnElement", "loginBtn", "clickLoginButton",
                        null, "loginBtn", null, null, null, "button",
                        "click press login btn button"},
                // type (serve sendData), id+placeholder+tag, UI-suffix method (Field kept, not stripped)
                {"type field", "sendData", "By.id: userEmail", "sendUserEmailField",
                        null, "userEmail", null, "Email", null, "input",
                        "type input enter text user email field"},
                // type, snake_case locator, cold start
                {"type snake", "sendData", "user_name", "setUserName",
                        null, null, null, null, null, null,
                        "type input enter text user name"},
                // read (serve getText), READABLE -> lastText dropped
                {"read readable", "getText", "By.id: message", "getSecureAreaMessage",
                        null, "message", null, null, null, "div",
                        "read text label value message secure area div"},
                // select (serve selectDropdown)
                {"select", "selectDropdown", "By.id: countryDropdown", "selectCountry",
                        null, "countryDropdown", null, null, null, "select",
                        "select dropdown option choose country"},
                // click, css locator with dot+dash, cold start
                {"click css", "clickOnElement", "By.cssSelector: button.submit-btn", "submitForm",
                        null, null, null, null, null, null,
                        "click press button.submit btn form"},
                // type, xpath locator, id+aria+tag (id BEFORE aria — field order check)
                {"type xpath", "sendData", "By.xpath: //input[@id=\"q\"]", "searchProducts",
                        null, "q", "Search", null, null, "input",
                        "type input enter text q products search"},
                {"positional xpath stripped", "clickOnElement", "By.xpath: /html[1]/body[1]/div[2]/ul[1]/li[1]/a[1]",
                        "openCheckout", "Checkout", null, null, null, null, "a",
                        "click press checkout a"},
                // read, raw locator, READABLE, method 'value' token deduped against action expansion
                {"read value dedup", "getText", "totalAmount", "getTotalAmountValue",
                        null, "totalAmount", null, null, null, "span",
                        "read text label value total amount span"},
                // is* method (serve clickOnElement), id+data-testid+tag
                {"is enabled", "clickOnElement", "By.name: submit", "isCheckoutEnabled",
                        null, "submit", null, null, "checkout-btn", "button",
                        "click press submit checkout enabled btn button"},
                {"isDisplayed", "isElementDisplayed", "By.id: loginBtn", "isLoginButtonVisible",
                        null, "loginBtn", null, null, null, "button",
                        "check visible display present login btn button"},
                {"getAttr→read", "getAttributeValue", "By.id: email", "getEmailFieldValue",
                        null, "email", null, null, null, "input",
                        "read text label value email field input"},
                {"check clickable", "isElementClickable", "By.id: submitBtn", "isSubmitButtonClickable",
                        null, "submitBtn", null, null, null, "button",
                        "check clickable button submit btn"},
                {"check enabled", "isElementEnabled", "By.id: submitBtn", "isSubmitButtonEnabled",
                        null, "submitBtn", null, null, null, "button",
                        "check enabled button input submit btn"},
                {"wait clickable", "waitForElementToBeClickable", "By.id: submitBtn", "waitForSubmitClickable",
                        null, "submitBtn", null, null, null, "button",
                        "wait clickable button appear submit btn"},
                {"wait visible", "waitForElementToBeVisible", "By.id: modalDialog", "waitForModalVisible",
                        null, "modalDialog", null, null, null, "div",
                        "wait visible appear present modal dialog div"},
                {"wait disappear", "waitForElementToDisappear", "By.id: loadingSpinner", "waitForSpinnerDisappear",
                        null, "loadingSpinner", null, null, null, "div",
                        "wait disappear hidden loader loading spinner div"},
        };
    }

    @Test(dataProvider = "parityCases")
    public void buildMatchesPythonBuildQueryV2(String label, String action, String locator,
                                               String method, String lastText, String lastId,
                                               String lastAria, String lastPlaceholder,
                                               String lastDataTestId, String lastTag,
                                               String expected) {
        String actual = SemanticQueryBuilder.build(action, locator, method, null,
                lastText, lastId, lastAria, lastPlaceholder, lastDataTestId, lastTag);
        Assert.assertEquals(actual, expected,
                "Query parity broken for case '" + label + "' — Java SemanticQueryBuilder.build "
                        + "diverged from Python build_query_v2. Fix both sides in the same commit.");
    }

    /**
     * Mobile (Appium) parity: the resource-id / accessibility-id / content-desc slots must produce
     * the SAME query as Python build_query_v2. Expected strings are GROUND TRUTH captured by running
     * the real Python with train-form actions (click/type/read) and a mobile fingerprint dict.
     * Columns: label, serve action, broken locator, method, lastTag, resourceId, accessibilityId,
     * contentDesc, expected. (Web slots id/aria/placeholder/data-testid/text are null for these.)
     */
    @DataProvider(name = "mobileParityCases")
    public Object[][] mobileParityCases() {
        return new Object[][]{
                {"click mobile", "clickOnElement", "By.id: loginBtn", "clickLoginButton",
                        "android.widget.button", "com.app:id/loginBtn", "loginButton", "Login",
                        "click press login btn button android.widget.button"},
                {"input mobile", "sendData", "By.id: userEmail", "setUserEmail",
                        "android.widget.edittext", "com.app:id/userEmail", "emailField", null,
                        "type input enter text user email android.widget.edittext field"},
                // READABLE drops content-desc (buildFromContext nulls it) — pass null to mirror that.
                {"read mobile (content-desc dropped)", "getText", "By.id: status", "getStatusText",
                        "android.widget.textview", null, "statusBanner", null,
                        "read text label value status android.widget.textview banner"},
        };
    }

    @Test(dataProvider = "mobileParityCases")
    public void buildMobileMatchesPythonBuildQueryV2(String label, String action, String locator,
                                                     String method, String lastTag, String resourceId,
                                                     String accessibilityId, String contentDesc,
                                                     String expected) {
        String actual = SemanticQueryBuilder.build(action, locator, method, null,
                null, null, null, null, null, lastTag,
                null, null, resourceId, accessibilityId, contentDesc);
        Assert.assertEquals(actual, expected,
                "Mobile query parity broken for '" + label + "' — Java diverged from Python "
                        + "build_query_v2 mobile slots. Fix both sides in the same commit.");
    }

    /**
     * role + type parity: the semantic role (button/textbox/combobox/status) and input type
     * (email/password/tel) slots must produce the SAME query as Python build_query_v2. Expected
     * strings are GROUND TRUTH from the real Python with role/type in the fingerprint dict. role is
     * appended after tag, type after role (both before the mobile slots). Columns: label, serve
     * action, locator, method, lastId, lastTag, lastRole, lastType, expected.
     */
    @DataProvider(name = "roleTypeParityCases")
    public Object[][] roleTypeParityCases() {
        return new Object[][]{
                {"role+type survive", "sendData", "By.id: phoneField", "setPhone",
                        "phone", "input", "textbox", "tel",
                        "type input enter text phone field textbox tel"},
                {"type token absorbed by dedup", "sendData", "By.id: userEmail", "setUserEmail",
                        "userEmail", "input", "textbox", "email",
                        "type input enter text user email textbox"},
                {"click button via method/tag/role (deduped)", "clickOnElement", "By.id: loginBtn",
                        "clickLoginButton", "loginBtn", "button", "button", null,
                        "click press login btn button"},
                // clickable DIV with role=button: 'button' now comes ONLY from the role slot (the
                // action expansion no longer injects it), proving non-button clickables stay healable.
                {"clickable div via role", "clickOnElement", "By.id: addToCart", "clickAddToCart",
                        "addToCart", "div", "button", null,
                        "click press add to cart div button"},
                {"role status kept for readable", "getText", "By.id: message", "getStatusMessage",
                        "message", "div", "status", null,
                        "read text label value message status div"},
                {"check selected", "isElementSelected", "By.id: rememberMe", "isRememberMeSelected",
                        "rememberMe", "input", null, "checkbox",
                        "check selected option radio remember me input checkbox"},
        };
    }

    @Test(dataProvider = "roleTypeParityCases")
    public void buildRoleTypeMatchesPythonBuildQueryV2(String label, String action, String locator,
                                                       String method, String lastId, String lastTag,
                                                       String lastRole, String lastType,
                                                       String expected) {
        String actual = SemanticQueryBuilder.build(action, locator, method, null,
                null, lastId, null, null, null, lastTag,
                lastRole, lastType, null, null, null);
        Assert.assertEquals(actual, expected,
                "role/type query parity broken for '" + label + "' — Java diverged from Python "
                        + "build_query_v2 role/type slots. Fix both sides in the same commit.");
    }

    /** Tokens must never repeat — the dedup is the headline parity fix. */
    @Test
    public void noDuplicateTokens() {
        String q = SemanticQueryBuilder.build("clickOnElement", "By.id: loginBtn", "clickLoginButton",
                null, null, "loginBtn", null, null, null, "button");
        String[] toks = q.split(" ");
        java.util.Set<String> uniq = new java.util.HashSet<>(java.util.Arrays.asList(toks));
        Assert.assertEquals(uniq.size(), toks.length, "Query has duplicate tokens: " + q);
    }
}
