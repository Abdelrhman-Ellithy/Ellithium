<p align="center">
  <img width="260" alt="Ellithium" src="src/main/resources/logo/Ellithium.png">
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.abdelrhman-ellithy/ellithium"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.abdelrhman-ellithy/ellithium?label=Maven%20Central"></a>
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/github/license/Abdelrhman-Ellithy/Ellithium"></a>
  <a href="https://app.codacy.com/gh/Abdelrhman-Ellithy/Ellithium/dashboard"><img alt="Code quality" src="https://img.shields.io/codacy/grade/4d6d48aba396411fa3170184330ba089?label=Code%20quality"></a>
  <a href="https://abdelrhman-ellithy.github.io/ellithium.github.io/"><img alt="Documentation" src="https://img.shields.io/badge/Documentation-User%20Guide-blue"></a>
</p>

# Ellithium

Ellithium is a Java framework for automated web, mobile, API and database tests. It puts waiting, retries, reports,
screenshots, video and self-healing locators around Selenium, Appium and Rest Assured, so a test only says what to
do and what to check. It works with TestNG and with Cucumber.

[Quick start](#quick-start) ·
[Features](#features) ·
[Self-healing](#self-healing-locators) ·
[AI coding agents](#ai-coding-agents) ·
[Databases](#databases) ·
[Documentation](https://abdelrhman-ellithy.github.io/ellithium.github.io/)

## Quick start

You need JDK 25 and Maven 3.9.9 or newer.

**1. Add Ellithium to `pom.xml`**

```xml
<properties>
    <maven.compiler.release>25</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <ellithium.version>3.4.0</ellithium.version>
</properties>

<dependencies>
    <dependency>
        <groupId>io.github.abdelrhman-ellithy</groupId>
        <artifactId>ellithium</artifactId>
        <version>${ellithium.version}</version>
    </dependency>
</dependencies>

<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-compiler-plugin</artifactId>
            <version>3.15.0</version>
        </plugin>
        <plugin>
            <!-- Starts reports, video and healing -->
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-surefire-plugin</artifactId>
            <version>3.5.6</version>
            <configuration>
                <testFailureIgnore>true</testFailureIgnore>
                <properties>
                    <property>
                        <name>listener</name>
                        <value>Ellithium.core.execution.listener.CustomTestNGListener</value>
                    </property>
                </properties>
            </configuration>
        </plugin>
        <plugin>
            <!-- Creates the settings files on the first run -->
            <groupId>org.codehaus.mojo</groupId>
            <artifactId>exec-maven-plugin</artifactId>
            <version>3.6.3</version>
            <executions>
                <execution>
                    <id>initialize</id>
                    <phase>initialize</phase>
                    <goals>
                        <goal>java</goal>
                    </goals>
                    <configuration>
                        <mainClass>Ellithium.core.execution.Internal.Loader.StartUpLoader</mainClass>
                        <includePluginDependencies>true</includePluginDependencies>
                        <classpathScope>compile</classpathScope>
                    </configuration>
                </execution>
            </executions>
        </plugin>
    </plugins>
    <resources>
        <resource>
            <directory>src/main/resources/properties</directory>
        </resource>
    </resources>
</build>
```

**2. Write a test in `src/test/java/LoginTests.java`**

```java
import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.Utilities.interactions.DriverActions;
import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.LocalDriverConfig;
import Ellithium.core.driver.LocalDriverType;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

public class LoginTests {
    private DriverActions<WebDriver> actions;

    @BeforeClass
    public void openBrowser() {
        WebDriver driver = DriverFactory.getNewDriver(new LocalDriverConfig(LocalDriverType.Chrome));
        actions = new DriverActions<>(driver);
    }

    @AfterClass(alwaysRun = true)
    public void closeBrowser() {
        DriverFactory.quitDriver();
    }

    @Test
    public void validUserSeesTheSecureArea() {
        actions.navigation().navigateToUrl("https://the-internet.herokuapp.com/login");
        actions.elements().sendData(By.id("username"), "tomsmith");
        actions.elements().sendData(By.id("password"), "SuperSecretPassword!");
        actions.elements().clickOnElement(By.cssSelector("button[type='submit']"));

        String message = actions.elements().getText(By.id("flash"));
        AssertionExecutor.hard.assertContains(message, "You logged into a secure area!");
    }
}
```

**3. Run it**

```bash
mvn clean test
```

The first run creates the settings files in `src/main/resources/properties`. Reports, logs, screenshots and videos go
to `Test-Output`.

`testFailureIgnore` lets the build finish its report after a failed test. Remove it where a failed test must stop the build.

**With Cucumber**, let the runner extend `BDDSetup`:

```java
import Ellithium.core.base.BDDSetup;
import io.cucumber.testng.CucumberOptions;

@CucumberOptions(glue = "steps", features = "src/test/resources/features")
public class TestRunner extends BDDSetup {
}
```

Complete projects: [Cucumber example](https://github.com/Abdelrhman-Ellithy/Noon-Shopping-Website-Manual-Automation-),
[TestNG example](https://github.com/Abdelrhman-Ellithy/The-Internet-Herokuapp). More examples:
[skills/ellithium/references/examples.md](skills/ellithium/references/examples.md).

## Features

| Area | What you get |
| --- | --- |
| Web | Chrome, Edge, Firefox and Safari, local or on Selenium Grid, headless, parallel, open Shadow DOM |
| Mobile | Android and iOS with Appium, also on BrowserStack, Sauce Labs and LambdaTest |
| API | Rest Assured with requests and answers in the report, passwords and tokens hidden |
| Databases | MySQL, SQL Server, PostgreSQL, Oracle, IBM DB2, SQLite, MongoDB, Redis and Couchbase |
| Reports | Allure report, logs, screenshots, video, e-mail and Slack messages |
| Test data | Names, addresses, cards, IBANs, boundary and invalid values, repeatable with a seed |
| Files | JSON, CSV, Excel, PDF, text, properties and JAR files |
| Recorder | Records a browser session and writes a test or page object |

## Self-healing locators

When a locator no longer finds its element, Ellithium looks for that element in three steps:

1. **Stored fingerprint:** compares the page with what it saved when the locator last worked.
2. **Local model:** ranks similar elements with a small model inside the JAR. Nothing leaves your machine.
3. **Language model:** optional and off by default. It may choose one of the found elements or decline.

Each step may decline, because a repair with the wrong element can hide a real defect. Every repair is listed in
`Test-Output/Reports/healing-report.md`. Read that list before you accept the repairs.

```properties
# src/main/resources/properties/ai-config.properties

# DISABLED, HEAL_AND_CONTINUE, HEAL_AND_NOTIFY or SUGGEST_ONLY
ai.healing.strategy=HEAL_AND_NOTIFY
# CI only reports a repair, LOCAL also corrects your page objects
ai.execution.mode=CI
# true asks a language model when the local steps decline
ai.tier3.enabled=false
# read from the environment variable, never write the key here
ai.llm.apiKey=${LLM_API_KEY}
```

## Record a test

```bash
mvn -q exec:java -Dexec.mainClass=Ellithium.core.ai.codegen.CodegenCli -Dexec.args="https://your-app.test --target test"
```

Use `--target pom` for a page object. All options are in [AGENTS.md](AGENTS.md#codegen--record-a-browser-session-get-runnable-code).

## AI coding agents

Ellithium brings its own skill, a short guide that teaches an AI coding agent the real classes, rules and settings.
The first `mvn clean test` adds it to your project:

| Folder | Read by |
| --- | --- |
| `.claude/skills/ellithium` | Claude Code, GitHub Copilot |
| `.agents/skills/ellithium` | Codex, Gemini CLI, GitHub Copilot |

A copy that is already there is never changed. Delete it to get the one of a newer version. To turn this off, set
`ellithium.agentSkill.enabled=false` in `config.properties`. The source is in [skills/ellithium](skills/ellithium/SKILL.md).

## Databases

You need this section only if your tests connect to a database. Without one, there is nothing to add.

SQLite comes with Ellithium. If your tests use one of the databases below, add the library of that database to your own
`pom.xml`. If you forget it, the error message shows the exact dependency with a tested version.

| Database | Library |
| --- | --- |
| MySQL | `com.mysql:mysql-connector-j` |
| PostgreSQL | `org.postgresql:postgresql` |
| SQL Server | `com.microsoft.sqlserver:mssql-jdbc` |
| Oracle | `com.oracle.database.jdbc:ojdbc8` |
| IBM DB2 | `com.ibm.db2.jcc:db2jcc` |
| MongoDB | `org.mongodb:mongo-java-driver` |
| Redis | `redis.clients:jedis` |
| Couchbase | `com.couchbase.client:java-client` |

## Help

- [Upgrade notes](UPGRADING.md)
- [User guide](https://abdelrhman-ellithy.github.io/ellithium.github.io/)
- [Video course](https://www.udemy.com/course/master-ellithium-unified-test-automation-framework/?couponCode=DISCOUNT)
- [Report a problem or ask for a feature](https://github.com/Abdelrhman-Ellithy/Ellithium/issues)
- [Security policy](SECURITY.md) and [code of conduct](CODE_OF_CONDUCT.md)
- Contact: [abdelrahman.ellithy.eg@gmail.com](mailto:abdelrahman.ellithy.eg@gmail.com)

<img referrerpolicy="no-referrer-when-downgrade" src="https://static.scarf.sh/a.png?x-pxid=8a702946-9899-4a56-895b-82f8261a3c9a" width="0" height="0" alt="">
