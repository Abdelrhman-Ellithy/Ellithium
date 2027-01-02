---
name: ellithium
description: Write, fix, run and review automated tests with the Ellithium Java framework (Selenium web, Appium mobile, REST API, SQL and NoSQL databases, TestNG or Cucumber, Allure reports, self-healing locators). Use this skill whenever a project's pom.xml contains io.github.abdelrhman-ellithy:ellithium or its code imports Ellithium packages, and whenever the user asks for a page object, UI test, API test, database check, step definition, test data, a flaky or broken locator, a healing report or test configuration in such a project, even if they do not say "Ellithium".
---

# Ellithium

Ellithium is one Java library for web, mobile, API and database tests. It adds waiting, retries, screenshots, video, reports and locator healing around Selenium, Appium and Rest Assured. These extras work only when a test goes through Ellithium's classes, so most of this skill is about calling the right class.

## Before writing code

1. Read `pom.xml`: the `ellithium` version, Java 25, and the Surefire `listener` property. No `ellithium` dependency yet? Follow [references/setup.md](references/setup.md).
2. Look at existing tests. A class that extends `BDDSetup` means Cucumber. Plain `@Test` classes mean TestNG. Follow the style, packages and naming already there.
3. Reuse existing page objects and step definitions before adding new ones.
4. Use only methods listed in [references/api.md](references/api.md) or visible in the library. Do not guess names: package names start with a capital `Ellithium.`, not `com.ellithium`.

## Rules, and why they matter

- **Act on elements through `DriverActions`, not `driver.findElement`.** It waits, retries stale elements, looks inside open Shadow DOM, logs the step and can heal a broken locator. A raw Selenium call has none of this.
- **Do not add `Thread.sleep` or `WebDriverWait`.** Every action waits already. For another condition use `actions.waits()`. For a slow element pass a timeout in seconds: `clickOnElement(locator, 15)`.
- **Create drivers with `DriverFactory` and end them with `DriverFactory.quitDriver()`.** The driver belongs to the current thread, which keeps parallel tests apart. `driver.quit()` skips that cleanup.
- **Keep locators in page objects as `private final By` fields.** In `LOCAL` mode healing can then correct the locator in one place.
- **Assert the result a user cares about**, not only that a click worked. Use `AssertionExecutor.hard` to stop at the first failure and `new AssertionExecutor.soft()` to collect several.
- **Keep passwords and API keys in environment variables.** Never write them into code or properties files.

## Smallest complete web test

```java
package pages;

import Ellithium.Utilities.interactions.DriverActions;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;

public class LoginPage {
    private final DriverActions<WebDriver> actions;
    private final By username = By.id("username");
    private final By password = By.id("password");
    private final By submit = By.cssSelector("button[type='submit']");
    private final By message = By.id("flash");

    public LoginPage(WebDriver driver) {
        actions = new DriverActions<>(driver);
    }

    public LoginPage open(String url) {
        actions.navigation().navigateToUrl(url);
        return this;
    }

    public LoginPage logIn(String user, String secret) {
        actions.elements().sendData(username, user);
        actions.elements().sendData(password, secret);
        actions.elements().clickOnElement(submit);
        return this;
    }

    public String message() {
        return actions.elements().getText(message);
    }
}
```

```java
package tests;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.HeadlessMode;
import Ellithium.core.driver.LocalDriverConfig;
import Ellithium.core.driver.LocalDriverType;
import org.openqa.selenium.WebDriver;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import pages.LoginPage;

public class LoginTests {
    private WebDriver driver;

    @BeforeClass
    public void openBrowser() {
        driver = DriverFactory.getNewDriver(
                new LocalDriverConfig(LocalDriverType.Chrome).setHeadlessMode(HeadlessMode.True));
    }

    @AfterClass(alwaysRun = true)
    public void closeBrowser() {
        DriverFactory.quitDriver();
    }

    @Test
    public void validUserSeesTheSecureArea() {
        String message = new LoginPage(driver)
                .open("https://the-internet.herokuapp.com/login")
                .logIn("tomsmith", "SuperSecretPassword!")
                .message();
        AssertionExecutor.hard.assertTrue(message.contains("You logged into a secure area!"), "login message");
    }
}
```

Cucumber, API, database, mobile and test data examples are in [references/examples.md](references/examples.md).

## Find the right call

| Need | Call |
| --- | --- |
| Type, click, read text, check state | `actions.elements()` |
| Wait for something | `actions.waits()` |
| Dropdown | `actions.select()` |
| Hover, drag, right click, slider | `actions.mouse()` |
| Frames, windows, alerts, cookies | `actions.frames()`, `.windows()`, `.alerts()`, `.cookies()` |
| Open a page, back, refresh | `actions.navigation()` |
| JavaScript click or scroll | `actions.JSActions()` (capital JS) |
| Tap, swipe, long press on mobile | `actions.mobileActions()` |
| Fake a server answer, HTTP login | `actions.network()` |
| SQL or NoSQL data | `SQLDatabaseProvider`, `MongoDatabaseProvider`, `RedisDatabaseProvider`, `CouchbaseDatabaseProvider` |
| Names, emails, cards, boundary values | `TestDataGenerator` |
| REST calls | Rest Assured directly: Ellithium adds reporting and hides secrets |

Names that are easy to get wrong: `LocalDriverType.FireFox`, `RemoteDriverType.REMOTE_Chrome`, `MobileDriverType.IOS`, `SQLDBType.MY_SQL`, `SQLDBType.POSTGRES_SQL`, `SQLDBType.ORACLE_SID` and `SQLDBType.ORACLE_SERVICE_NAME`.

## Run and read the result

```bash
mvn clean test
mvn test -Dtest=LoginTests
mvn test -Dtest=LoginTests#validUserSeesTheSecureArea
```

**`BUILD SUCCESS` does not prove that tests passed.** Ellithium's standard setup uses `testFailureIgnore`, so read the line `Tests run: …, Failures: …, Errors: …`, or the files in `target/surefire-reports`.

| File | What it tells you |
| --- | --- |
| `Test-Output/run-summary.json` | Every test with its result, for tools. Complete only when `state` is `finished` |
| `Test-Output/Reports/Allure/allure-results` | Every step, screenshot and error |
| `Test-Output/Logs` | Full log |
| `Test-Output/Reports/healing-report.json` | Locators healed in this run, for tools |
| `Test-Output/Reports/healing-report.md` | The same for people, added to on every run |

## When a locator breaks

Healing is on by default (`HEAL_AND_NOTIFY`) and runs on the user's machine without any key. The last tier, a language model, is off until the user turns it on.

1. Open `healing-report.json` after the run.
2. Compare each healed locator with the element the test really meant. A healed test that passes can still have used a similar but wrong element, so do not accept a repair only because the test is green.
3. If the repair is right, change the `By` in the page object. If the element was removed on purpose, change the test. If it is missing by mistake, report a defect in the application.

Change two settings only when the user asks: `ai.tier3.enabled=true` sends page content to an outside language model, and `ai.execution.mode=LOCAL` lets Ellithium edit source files. All settings are in [references/settings.md](references/settings.md).

## Before you finish

- The code compiles and the new test ran. Tell the user the real numbers.
- The test fails when the feature is wrong. Check this once by changing the expected value.
- No `findElement`, `sleep`, password or copied locator is left in the test.
