package DB;

import Ellithium.core.DB.MongoDatabaseProvider;
import Ellithium.core.DB.NoSQLRuntimeException;
import org.bson.Document;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.*;

/** Runs the MongoDB provider against a real server. See {@link LiveDatabase}. */
public class LiveMongoTest {

    private MongoDatabaseProvider mongo;

    @BeforeClass
    public void connect() {
        LiveDatabase s = LiveDatabase.of("MONGO");
        mongo = new MongoDatabaseProvider("mongodb://" + s.host() + ":" + s.port() + "/?serverSelectionTimeoutMS=10000", LiveDatabase.DATABASE, "customers");
        mongo.getCollection("customers").drop();
    }

    @AfterClass(alwaysRun = true)
    public void disconnect() {
        if (mongo == null) return;
        mongo.getCollection("customers").drop();
        mongo.closeConnection();
    }

    @Test
    public void storesUpdatesAndDeletesADocument() {
        assertTrue(mongo.isHealthy());
        mongo.insertDocument("customers", new Document("_id", "c1").append("name", "Zo\u00eb \u0645\u0631\u064a\u0645").append("orders", 1));
        assertTrue(mongo.exists("c1"));
        assertEquals(mongo.getDocument("customers", "c1").orElseThrow().getString("name"), "Zo\u00eb \u0645\u0631\u064a\u0645");
        mongo.updateDocument("customers", "c1", new Document("$set", new Document("orders", 2)));
        assertEquals((int) mongo.getDocument("customers", "c1").orElseThrow().getInteger("orders"), 2);
        assertTrue(mongo.delete("c1"));
        assertFalse(mongo.exists("c1"));
        assertTrue(mongo.getDocument("customers", "c1").isEmpty());
    }

    @Test
    public void runsCommands() {
        assertEquals(((Document) mongo.executeQuery("{\"ping\": 1}")).get("ok"), 1.0);
        org.testng.Assert.assertThrows(Ellithium.core.DB.NoSQLRuntimeException.class, () -> mongo.executeQuery("{\"noSuchCommand\": 1}"));
    }

    @Test
    public void aUniqueIndexRejectsDuplicates() {
        mongo.createIndex("customers", "email", true);
        mongo.insertDocument("customers", new Document("_id", "u1").append("email", "amy@example.com"));
        assertThrows(NoSQLRuntimeException.class, () -> mongo.insertDocument("customers", new Document("_id", "u2").append("email", "amy@example.com")));
        mongo.deleteDocument("customers", "u1");
    }
}
