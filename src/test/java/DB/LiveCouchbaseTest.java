package DB;

import Ellithium.core.DB.CouchbaseDatabaseProvider;
import com.couchbase.client.java.json.JsonObject;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.*;

/** Runs the Couchbase provider against a real server. See {@link LiveDatabase}. */
public class LiveCouchbaseTest {

    private CouchbaseDatabaseProvider couchbase;

    @BeforeClass
    public void connect() {
        LiveDatabase s = LiveDatabase.of("COUCHBASE");
        couchbase = new CouchbaseDatabaseProvider("couchbase://" + s.host(), LiveDatabase.USER, LiveDatabase.PASSWORD, LiveDatabase.DATABASE);
        couchbase.delete("c1");
    }

    @AfterClass(alwaysRun = true)
    public void disconnect() { if (couchbase != null) couchbase.closeConnection(); }

    @Test
    public void storesReplacesAndDeletesADocument() {
        couchbase.insert("c1", JsonObject.create().put("name", "Zo\u00eb \u0645\u0631\u064a\u0645"));
        assertTrue(couchbase.exists("c1"));
        assertEquals(couchbase.get("c1").orElseThrow().getString("name"), "Zo\u00eb \u0645\u0631\u064a\u0645");
        couchbase.upsert("c1", JsonObject.create().put("name", "Amy"));
        assertEquals(couchbase.get("c1").orElseThrow().getString("name"), "Amy");
        assertTrue(couchbase.delete("c1"));
        assertFalse(couchbase.exists("c1"));
        assertTrue(couchbase.get("c1").isEmpty());
    }
}
