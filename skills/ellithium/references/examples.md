# Examples

- [Cucumber](#cucumber)
- [Browser from an annotation](#browser-from-an-annotation)
- [API test](#api-test)
- [Database check](#database-check)
- [Mobile test](#mobile-test)
- [Test data and several checks](#test-data-and-several-checks)

The page object `LoginPage` used here is in [SKILL.md](../SKILL.md#smallest-complete-web-test).

## Cucumber

The runner extends `BDDSetup`, which adds the listener, the reports and parallel scenarios. List only your own packages in `glue`.

```java
package runner;

import Ellithium.core.base.BDDSetup;
import io.cucumber.testng.CucumberOptions;

@CucumberOptions(
        glue = {"steps"},
        features = "src/test/resources/features",
        tags = "@smoke")
public class TestRunner extends BDDSetup {
}
```

Create the browser in a hook. Step classes are built before the hook runs, so ask for the driver inside a step, not in a field.

```java
package steps;

import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.HeadlessMode;
import Ellithium.core.driver.LocalDriverConfig;
import Ellithium.core.driver.LocalDriverType;
import io.cucumber.java.After;
import io.cucumber.java.Before;

public class Hooks {
    @Before
    public void openBrowser() {
        DriverFactory.getNewDriver(
                new LocalDriverConfig(LocalDriverType.Chrome).setHeadlessMode(HeadlessMode.True));
    }

    @After
    public void closeBrowser() {
        DriverFactory.quitDriver();
    }
}
```

```java
package steps;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.core.driver.DriverFactory;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import pages.LoginPage;

public class LoginSteps {
    private LoginPage page;

    @Given("the login page is open")
    public void openLoginPage() {
        page = new LoginPage(DriverFactory.getCurrentDriver()).open("https://the-internet.herokuapp.com/login");
    }

    @When("the user logs in as {string} with {string}")
    public void logIn(String user, String password) {
        page.logIn(user, password);
    }

    @Then("the message contains {string}")
    public void checkMessage(String expected) {
        AssertionExecutor.hard.assertContains(page.message(), expected);
    }
}
```

```gherkin
@smoke
Feature: Login

  Scenario: A valid user sees the secure area
    Given the login page is open
    When the user logs in as "tomsmith" with "SuperSecretPassword!"
    Then the message contains "You logged into a secure area!"
```

## Browser from an annotation

```java
package tests;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.Utilities.interactions.DriverActions;
import Ellithium.core.driver.LocalDriverType;
import Ellithium.core.execution.fixtures.WithDriver;
import org.openqa.selenium.By;
import org.testng.annotations.Test;

public class HeadingTests {
    @Test
    @WithDriver(type = LocalDriverType.Chrome, headless = true)
    public void pageHasItsHeading(DriverActions<?> actions) {
        actions.navigation().navigateToUrl("https://the-internet.herokuapp.com/login");
        AssertionExecutor.hard.assertEquals(actions.elements().getText(By.tagName("h2")), "Login Page", "heading");
    }
}
```

## API test

Use Rest Assured as usual. The request and the answer appear in the report, and passwords and tokens are hidden there.

```java
package tests;

import Ellithium.Utilities.assertion.AssertionExecutor;
import io.restassured.response.Response;
import org.testng.annotations.Test;

import static io.restassured.RestAssured.given;

public class UserApiTests {
    @Test
    public void aNewUserIsCreated() {
        Response response = given()
                .baseUri(System.getenv("API_URL"))
                .header("Authorization", "Bearer " + System.getenv("API_TOKEN"))
                .contentType("application/json")
                .body("{\"name\": \"Test User\"}")
                .post("/users");

        AssertionExecutor.hard.assertEquals(response.statusCode(), 201, "status");
        AssertionExecutor.hard.assertEquals(response.jsonPath().getString("name"), "Test User", "name");
    }
}
```

## Database check

```java
package tests;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.core.DB.SQLDBType;
import Ellithium.core.DB.SQLDatabaseProvider;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public class OrderDatabaseTests {
    private SQLDatabaseProvider database;

    @BeforeClass
    public void connect() {
        database = new SQLDatabaseProvider(SQLDBType.POSTGRES_SQL,
                System.getenv("DB_USER"), System.getenv("DB_PASSWORD"), "localhost", "5432", "shop");
    }

    @AfterClass(alwaysRun = true)
    public void disconnect() {
        if (database != null) database.closeConnection();
    }

    @Test
    public void thePaidOrderIsStored() throws SQLException {
        String status = database.executeInTransaction(connection -> {
            try (PreparedStatement query = connection.prepareStatement("SELECT status FROM orders WHERE id = ?")) {
                query.setInt(1, 42);
                try (ResultSet row = query.executeQuery()) {
                    return row.next() ? row.getString("status") : null;
                }
            }
        });
        AssertionExecutor.hard.assertEquals(status, "PAID", "order status");
    }
}
```

## Mobile test

```java
package tests;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.Utilities.interactions.DriverActions;
import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.MobileDriverConfig;
import Ellithium.core.driver.MobileDriverType;
import io.appium.java_client.AppiumBy;
import io.appium.java_client.android.AndroidDriver;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.net.MalformedURLException;
import java.net.URI;

public class CartMobileTests {
    private DriverActions<AndroidDriver> actions;

    @BeforeClass
    public void openApp() throws MalformedURLException {
        AndroidDriver driver = DriverFactory.getNewDriver(
                new MobileDriverConfig(MobileDriverType.Android, URI.create("http://127.0.0.1:4723").toURL())
                        .setDeviceName("Pixel 8")
                        .setApp("src/test/resources/apps/shop.apk"));
        actions = new DriverActions<>(driver);
    }

    @AfterClass(alwaysRun = true)
    public void closeApp() {
        DriverFactory.quitDriver();
    }

    @Test
    public void aProductGoesIntoTheCart() {
        actions.mobileActions().tap(AppiumBy.accessibilityId("Add to cart"));
        AssertionExecutor.hard.assertEquals(
                actions.elements().getText(AppiumBy.accessibilityId("Cart count")), "1", "cart count");
    }
}
```

## Test data and several checks

```java
package tests;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.Utilities.generators.TestDataGenerator;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class NameRuleTests {
    /** Stands for your application: a form, an API call or a class. */
    private static boolean accepted(String name) {
        return name.matches("[a-z]{1,50}");
    }

    @DataProvider
    public Object[][] names() {
        return TestDataGenerator.getBoundaryStrings(1, 50).stream()
                .map(name -> new Object[]{name, name.length() >= 1 && name.length() <= 50})
                .toArray(Object[][]::new);
    }

    @Test(dataProvider = "names")
    public void onlyOneToFiftyLettersAreAccepted(String name, boolean expected) {
        AssertionExecutor.hard.assertEquals(accepted(name), expected, "a name with " + name.length() + " letters");
    }

    @Test
    public void aGeneratedPasswordFollowsEveryRule() {
        String password = TestDataGenerator.getRandomPassword(12, 16, true, true, true);

        AssertionExecutor.soft checks = new AssertionExecutor.soft();
        checks.assertTrue(password.length() >= 12, "long enough");
        checks.assertTrue(password.chars().anyMatch(Character::isUpperCase), "has a capital letter");
        checks.assertTrue(password.chars().anyMatch(Character::isDigit), "has a digit");
        checks.assertAll();
    }
}
```
