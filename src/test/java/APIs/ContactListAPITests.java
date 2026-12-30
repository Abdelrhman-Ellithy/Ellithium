package APIs;

import APIs.server.LocalApiServer;
import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.core.API.Environment;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

public class ContactListAPITests {
    private Environment env;
    private static final String USER_EMAIL = "test.user@example.com";
    private static final String USER_PASSWORD = "123456789";
    private LocalApiServer server;

    @BeforeClass
    public void setUp() {
        server = LocalApiServer.start();
        env = new Environment("ContactList");
        registerUserWithOneContact();

        // Store test data in environment
        env.set("firstName", "New");
        env.set("lastName", "Contact");
        env.set("userEmail", USER_EMAIL);
    }

    @AfterClass(alwaysRun = true)
    public void tearDown() {
        if (server != null) server.close();
    }

    /** A request to this class's own server. The address is not global, so test classes can run in parallel. */
    private RequestSpecification given() {
        return RestAssured.given().baseUri(server.baseUrl());
    }

    /** The server starts empty, so the tests create the data that they expect. */
    private void registerUserWithOneContact() {
        String token = given().contentType(ContentType.JSON).body("""
                {"firstName": "Test", "lastName": "User", "email": "%s", "password": "%s"}
                """.formatted(USER_EMAIL, USER_PASSWORD)).post("/users").then().statusCode(201).extract().path("token");
        given().contentType(ContentType.JSON).header("Authorization", "Bearer " + token).body("""
                {"firstName": "First", "lastName": "Contact"}
                """).post("/contacts").then().statusCode(201);
    }

    @Test(priority = 1)
    public void loginUser() {
        String payload = """
                {
                    "email": "%s",
                    "password": "%s"
                }
                """.formatted(env.get("userEmail"), USER_PASSWORD);

        Response response = given()
                .contentType(ContentType.JSON)
                .body(payload)
                .when()
                .post("/users/login");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertTrue(response.time() < 4000, "Response time exceeded");
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");

        env.set("token", response.jsonPath().getString("token"));
        soft.assertNotNull(env.get("token"), "Token not found in response");

        soft.assertEquals(response.jsonPath().getString("user.firstName"), "Test");
        soft.assertEquals(response.jsonPath().getString("user.lastName"), "User");
        soft.assertEquals(response.jsonPath().getString("user.email"), env.get("userEmail"));
        soft.assertAll();
    }

    @Test(priority = 2)
    public void addContact() {
        String payload = """
                {
                    "firstName": "%s",
                    "lastName": "%s",
                    "email": "new.contact@example.com"
                }
                """.formatted(env.get("firstName"), env.get("lastName"));

        Response response = given()
                .contentType(ContentType.JSON)
                .header("Authorization", "Bearer " + env.get("token"))
                .body(payload)
                .when()
                .post("/contacts");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 201);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");

        env.set("contactId", response.jsonPath().getString("_id"));
        soft.assertNotNull(env.get("contactId"), "Contact ID not generated");
        soft.assertEquals(response.jsonPath().getString("firstName"), env.get("firstName"));
        soft.assertEquals(response.jsonPath().getString("lastName"), env.get("lastName"));
        soft.assertAll();
    }

    @Test(priority = 3)
    public void getContactList() {
        Response response = given()
                .header("Authorization", "Bearer " + env.get("token"))
                .when()
                .get("/contacts");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertEquals(response.jsonPath().getString("[0].firstName"), "First");
        soft.assertEquals(response.jsonPath().getString("[0].lastName"), "Contact");
        soft.assertAll();
    }

    @Test(priority = 4)
    public void getSingleContact() {
        Response response = given()
                .header("Authorization", "Bearer " + env.get("token"))
                .when()
                .get("/contacts/" + env.get("contactId"));

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertEquals(response.jsonPath().getString("firstName"), env.get("firstName"));
        soft.assertEquals(response.jsonPath().getString("lastName"), env.get("lastName"));
        soft.assertAll();
    }

    @Test(priority = 5)
    public void updateContact() {
        String payload = """
                {
                    "firstName": "Updated",
                    "lastName": "Name",
                    "email": "new.contact@example.com",
                    "location": {
                        "city": "Boston, MA",
                        "country": "USA"
                    }
                }
                """;

        Response response = given()
                .contentType(ContentType.JSON)
                .header("Authorization", "Bearer " + env.get("token"))
                .body(payload)
                .when()
                .put("/contacts/" + env.get("contactId"));

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertEquals(response.jsonPath().getString("firstName"), "Updated");
        soft.assertEquals(response.jsonPath().getString("lastName"), "Name");
        soft.assertAll();
    }

    @Test(priority = 6)
    public void deleteContact() {
        Response response = given()
                .header("Authorization", "Bearer " + env.get("token"))
                .when()
                .delete("/contacts/" + env.get("contactId"));

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertEquals(response.contentType(), "text/html; charset=utf-8");
        soft.assertAll();
    }

    // Negative Tests
    @Test(priority = 7)
    public void loginWithInvalidCredentials() {
        String payload = """
                {
                    "email": "%s",
                    "password": "12345678"
                }
                """.formatted(env.get("userEmail"));

        Response response = given()
                .contentType(ContentType.JSON)
                .body(payload)
                .when()
                .post("/users/login");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 401);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertAll();
    }

    @Test(priority = 8)
    public void addContactWithLongLastName() {
        String payload = """
                {
                    "firstName": "New",
                    "lastName": "mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm",
                    "email": "new.contact@example.com"
                }
                """;

        Response response = given()
                .contentType(ContentType.JSON)
                .header("Authorization", "Bearer " + env.get("token"))
                .body(payload)
                .when()
                .post("/contacts");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 400);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertTrue(response.getBody().asString().contains("is longer than the maximum allowed length (20)"));
        soft.assertAll();
    }

    @Test(priority = 9)
    public void getContactListUnauthorized() {
        Response response = given()
                .header("Authorization", "Bearer abcdf")
                .when()
                .get("/contacts");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 401);
        soft.assertTrue(response.time() < 2000, "Response time exceeded");
        soft.assertTrue(response.getBody().asString().contains("Please authenticate"));
        soft.assertAll();
    }

    @Test(priority = 10)
    public void deletedContactIsGone() {
        AssertionExecutor.hard.assertEquals(given().header("Authorization", "Bearer " + env.get("token"))
                .get("/contacts/" + env.get("contactId")).getStatusCode(), 404);
    }

    @Test(priority = 11)
    public void contactsOfOtherUsersAreHidden() {
        String other = given().contentType(ContentType.JSON).body("""
                {"firstName": "Other", "lastName": "User", "email": "other.user@example.com", "password": "987654321"}
                """).post("/users").then().statusCode(201).extract().path("token");
        Response response = given().header("Authorization", "Bearer " + other).get("/contacts");
        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.jsonPath().getList("$").size(), 0);
        soft.assertAll();
    }

    @Test(priority = 12)
    public void anEmailCanBeRegisteredOnlyOnce() {
        Response response = given().contentType(ContentType.JSON).body("""
                {"firstName": "Test", "lastName": "User", "email": "%s", "password": "%s"}
                """.formatted(USER_EMAIL, USER_PASSWORD)).post("/users");
        AssertionExecutor.hard.assertEquals(response.getStatusCode(), 400);
    }
}
