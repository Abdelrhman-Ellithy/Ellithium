package Ellithium.core.API;

import com.sun.net.httpserver.HttpServer;
import io.qameta.allure.Allure;
import io.qameta.allure.AllureExternalKey;
import io.qameta.allure.AllureLifecycle;
import io.qameta.allure.AllureResultsWriter;
import io.qameta.allure.model.TestResult;
import io.qameta.allure.model.TestResultContainer;
import io.restassured.RestAssured;
import io.restassured.config.LogConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.filter.Filter;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** Sends real calls to a server on this computer and reads what would be written into the report. */
@Test(singleThreaded = true)
public class ApiExchangeReportTest {

    private static final String ANSWER = "{\"accessToken\":\"answer-secret\",\"name\":\"Test User\"}";

    private final List<String> attachments = new ArrayList<>();
    private HttpServer server;
    private AllureLifecycle before;
    private List<Filter> filtersBefore;
    private String received;

    @BeforeMethod
    public void start() throws IOException {
        attachments.clear();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            received = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Set-Cookie", "sid=cookie-secret");
            byte[] answer = ANSWER.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        before = Allure.getLifecycle();
        filtersBefore = RestAssured.filters();
        Allure.setLifecycle(new AllureLifecycle(new Kept()));
        AllureExternalKey test = AllureExternalKey.random(ApiExchangeReportTest.class);
        Allure.getLifecycle().scheduleTest(test, new TestResult());
        Allure.getLifecycle().startTest(test);
    }

    @AfterMethod(alwaysRun = true)
    public void stop() {
        Allure.setLifecycle(before);
        RestAssured.replaceFiltersWith(filtersBefore);
        server.stop(0);
    }

    @Test
    public void theReportShowsTheCallWithoutItsSecrets() {
        String answer = call()
                .header("X-Api-Key", "header-secret").header("X-Trace", "trace-1").cookie("theme", "cookie-value")
                .queryParam("access_token", "query-secret").queryParam("page", 2)
                .contentType(ContentType.JSON).body("{\"user\":\"test\",\"newPassword\":\"body-secret\"}")
                .post("/login").asString();
        assertEquals(answer, ANSWER, "the test itself gets the whole answer");
        assertTrue(received.contains("body-secret"), "and the server the whole request");
        String report = String.join("\n", attachments);
        for (String secret : List.of("header-secret", "cookie-value", "query-secret", "body-secret", "answer-secret", "cookie-secret")) {
            assertFalse(report.contains(secret), secret + " in\n" + report);
        }
        for (String useful : List.of("/login", "trace-1", "newPassword", "accessToken", "Test User", "POST", "200")) {
            assertTrue(report.contains(useful), useful + " is missing in\n" + report);
        }
    }

    @Test
    public void formFieldsAreHiddenByTheirName() {
        call().formParam("user", "test").formParam("password", "form-secret").post("/login");
        String report = String.join("\n", attachments);
        assertTrue(received.contains("form-secret") && !report.contains("form-secret") && report.contains("password"), report);
    }

    @Test
    public void headersThatATestWantsToHideStayHidden() {
        var hidden = RestAssuredConfig.config().logConfig(LogConfig.logConfig().blacklistHeader("X-Customer"));
        call().config(hidden).header("X-Customer", "customer-1").header("Username", "test-name").header("X-Trace", "trace-1").get("/open");
        String report = String.join("\n", attachments);
        assertFalse(report.contains("customer-1") || report.contains("test-name"), report);
        assertTrue(report.contains("trace-1"), report);
    }

    @Test
    public void oneCallCanStayOutOfTheReport() {
        call().noFiltersOfType(io.qameta.allure.restassured.AllureRestAssured.class).get("/open");
        assertTrue(attachments.isEmpty(), attachments.toString());
    }

    private RequestSpecification call() {
        RestAssured.replaceFiltersWith(new ApiExchangeReport());
        return RestAssured.given().baseUri("http://localhost").port(server.getAddress().getPort());
    }

    private final class Kept implements AllureResultsWriter {
        @Override
        public void write(TestResult result) {
        }

        @Override
        public void write(TestResultContainer container) {
        }

        @Override
        public void write(String name, InputStream attachment) {
            try (attachment) {
                attachments.add(new String(attachment.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }
}
