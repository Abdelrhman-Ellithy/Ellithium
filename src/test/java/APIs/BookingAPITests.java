package APIs;

import Ellithium.Utilities.assertion.AssertionExecutor;
import Ellithium.core.API.Environment;
import Ellithium.core.reporting.Reporter;
import APIs.server.LocalApiServer;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

public class BookingAPITests {
    private Environment env;
    private LocalApiServer server;

    @BeforeClass
    public void setUp() {
        server = LocalApiServer.start();
        env = new Environment("RestfulBooker");
    }

    @AfterClass(alwaysRun = true)
    public void tearDown() {
        if (server != null) server.close();
    }

    /** A request to this class's own server. The address is not global, so test classes can run in parallel. */
    private RequestSpecification given() {
        return RestAssured.given().baseUri(server.baseUrl());
    }

    @Test(priority = 1)
    public void createToken() {
        String payload = """
                {
                    "username": "%s",
                    "password": "%s"
                }
                """.formatted(LocalApiServer.ADMIN, LocalApiServer.ADMIN_PASSWORD);
        Response response = given()
                .contentType(ContentType.JSON)
                .body(payload)
                .when()
                .post("/auth");

        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertTrue(response.time() < 3000, "Response time exceeded");

        env.set("token", response.jsonPath().getString("token"));
        soft.assertNotNull(env.get("token"), "Token is null");
        soft.assertAll();
    }

    @Test(priority = 2)
    public void createBooking() {
        String payload = """
                {
                    "firstname": "John",
                    "lastname": "Doe",
                    "totalprice": 111,
                    "depositpaid": true,
                    "bookingdates": {
                        "checkin": "2018-01-01",
                        "checkout": "2019-01-01"
                    },
                    "additionalneeds": "Breakfast"
                }
                """;

        Response response = given()
                .contentType(ContentType.JSON)
                .body(payload)
                .when()
                .post("/booking"); //
        AssertionExecutor.soft soft=new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertTrue(response.time() < 1500, "Response time exceeded");
        soft.assertTrue(response.asString().contains("bookingid"), "Booking ID not present in response");
        env.set("bookingId", response.jsonPath().getInt("bookingid"));
        soft.assertNotEquals(env.getAsInteger("bookingId"), 0, "Invalid Booking ID");
        soft.assertAll();
    }

    @Test(priority = 3)
    public void getAllBookings() {
        Response response = given()
                .when()
                .get("/booking");
        AssertionExecutor.soft soft=new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertTrue(response.time() < 1500, "Response time exceeded");
        soft.assertTrue(response.asString().contains(String.valueOf(env.getAsInteger("bookingId"))), "Booking ID not found");
        soft.assertAll();
    }

    @Test(priority = 4)
    public void getSingleBooking() {
        Response response = given()
                .when()
                .get("/booking/" + env.getAsInteger("bookingId"));
        AssertionExecutor.soft soft=new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertTrue(response.time() < 1500, "Response time exceeded");

        String firstName = response.jsonPath().getString("firstname");
        String lastName = response.jsonPath().getString("lastname");

        soft.assertEquals(firstName, "John");
        soft.assertEquals(lastName, "Doe");
        soft.assertAll();
    }

    @Test(priority = 5)
    public void updateBooking() {
        String payload = """
                {
                    "firstname": "Jane",
                    "lastname": "Smith",
                    "totalprice": 111,
                    "depositpaid": true,
                    "bookingdates": {
                        "checkin": "2018-01-01",
                        "checkout": "2019-01-01"
                    },
                    "additionalneeds": "Breakfast"
                }
                """;

        Response response = given()
                .contentType(ContentType.JSON)
                .header("Cookie", "token="+ env.get("token"))
                .body(payload)
                .when()
                .put("/booking/" + env.getAsInteger("bookingId"));

        AssertionExecutor.soft soft=new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertTrue(response.time() < 1500, "Response time exceeded");

        String firstName = response.jsonPath().getString("firstname");
        String lastName = response.jsonPath().getString("lastname");

        soft.assertEquals(firstName, "Jane");
        soft.assertEquals(lastName, "Smith");
        soft.assertAll();
    }
    @Test(priority = 6)
    public void deleteCreatedBooking() {
        Response response = given()
                .header("Cookie", "token="+ env.get("token"))
                .when()
                .delete("/booking/" + env.getAsInteger("bookingId"));
        AssertionExecutor.soft soft=new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 200);
        soft.assertEquals(response.contentType(), "application/json; charset=utf-8");
        soft.assertTrue(response.time() < 1500, "Response time exceeded");
        Reporter.setTestCaseName("Delete the Created Booking");
        soft.assertAll();
    }

    // Negative Tests
    @Test(priority = 7)
    public void deletedBookingIsGone() {
        AssertionExecutor.hard.assertEquals(given().get("/booking/" + env.getAsInteger("bookingId")).getStatusCode(), 404);
    }

    @Test(priority = 8)
    public void wrongPasswordGetsNoToken() {
        Response response = given().contentType(ContentType.JSON)
                .body("{\"username\": \"" + LocalApiServer.ADMIN + "\", \"password\": \"wrong\"}").post("/auth");
        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 401);
        soft.assertNull(response.jsonPath().getString("token"), "A wrong password must not return a token");
        soft.assertAll();
    }

    @Test(priority = 9)
    public void updateWithoutTokenIsForbidden() {
        AssertionExecutor.hard.assertEquals(given().contentType(ContentType.JSON).body("{}").put("/booking/1").getStatusCode(), 403);
    }

    @Test(priority = 10)
    public void bookingWithoutDatesIsRejected() {
        Response response = given().contentType(ContentType.JSON).body("{\"firstname\": \"John\", \"lastname\": \"Doe\"}").post("/booking");
        AssertionExecutor.soft soft = new AssertionExecutor.soft();
        soft.assertEquals(response.getStatusCode(), 400);
        soft.assertTrue(response.asString().contains("bookingdates is required"), response.asString());
        soft.assertAll();
    }
}
