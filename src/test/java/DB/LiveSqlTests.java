package DB;

import Ellithium.core.DB.SQLDBType;
import Ellithium.core.DB.SQLDatabaseProvider;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import javax.sql.rowset.CachedRowSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.testng.Assert.*;

/** The tests that every SQL database must pass on a real server; one subclass for each database. See {@link LiveDatabase}. */
abstract class LiveSqlTests {

    private final SQLDBType type;
    private final String name, user, database;
    private SQLDatabaseProvider db;

    LiveSqlTests(SQLDBType type, String name, String user, String database) {
        this.type = type;
        this.name = name;
        this.user = user;
        this.database = database;
    }

    @BeforeClass
    public void connect() {
        LiveDatabase s = LiveDatabase.of(name);
        db = new SQLDatabaseProvider(type, user, LiveDatabase.PASSWORD, s.host(), s.portText(), database);
        db.executeUpdate("DROP TABLE IF EXISTS orders");
        db.executeUpdate("DROP TABLE IF EXISTS customers");
        db.createTable("CREATE TABLE customers (id INT PRIMARY KEY, name VARCHAR(40) NOT NULL)");
        db.createTable("CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT NOT NULL, CONSTRAINT fk_customer FOREIGN KEY (customer_id) REFERENCES customers(id))");
    }

    @AfterClass(alwaysRun = true)
    public void disconnect() {
        if (db == null) return;
        db.executeUpdate("DROP TABLE IF EXISTS orders");
        db.executeUpdate("DROP TABLE IF EXISTS customers");
        db.closeConnection();
    }

    @BeforeMethod
    public void twoCustomers() {
        db.executeUpdate("DELETE FROM orders");
        db.executeUpdate("DELETE FROM customers");
        assertEquals(db.executeBatchInsert("INSERT INTO customers (id, name) VALUES (?, ?)", List.of(List.of(1, "Amy"), List.of(2, "Zo\u00eb \u0645\u0631\u064a\u0645"))), 2);
    }

    @Test
    public void readsBackWhatWasWritten() throws SQLException {
        assertTrue(db.isConnectionValid());
        CachedRowSet r = db.executeQuery("SELECT id, name FROM customers ORDER BY id");
        assertTrue(r.next());
        assertEquals(r.getInt("id"), 1);
        assertEquals(r.getString("name"), "Amy");
        assertTrue(r.next());
        if (type != SQLDBType.SQL_SERVER) assertEquals(r.getString("name"), "Zo\u00eb \u0645\u0631\u064a\u0645");   // VARCHAR is not Unicode in SQL Server
        assertFalse(r.next());
        assertEquals(db.getRowCount("customers"), 2);
    }

    @Test
    public void describesTables() {
        assertEquals(db.getColumnNames("customers").stream().map(c -> c.toLowerCase(Locale.ROOT)).toList(), List.of("id", "name"));
        Map<String, String> types = db.getColumnDataTypes("customers");
        assertEquals(types.size(), 2, types.toString());
        assertTrue(types.get("name").toUpperCase(Locale.ROOT).contains("CHAR"), types.toString());
        assertEquals(db.getPrimaryKeys("customers"), List.of("id"));
        assertEquals(db.getForeignKeys("orders").size(), 1, "one foreign key");
    }

    @Test
    public void rollbackRemovesTheChange() throws SQLException {
        try (var statement = db.beginTransaction().createStatement()) { statement.executeUpdate("INSERT INTO customers (id, name) VALUES (3, 'Lee')"); }
        db.rollbackTransaction();
        assertEquals(db.getRowCount("customers"), 2);
        try (var statement = db.beginTransaction().createStatement()) { statement.executeUpdate("INSERT INTO customers (id, name) VALUES (3, 'Lee')"); }
        db.commitTransaction();
        assertEquals(db.getRowCount("customers"), 3);
    }

    @Test
    public void theDatabaseEnforcesItsRules() {
        assertThrows(Exception.class, () -> { if (!db.executeUpdate("INSERT INTO orders (id, customer_id) VALUES (1, 99)")) throw new SQLException("rejected"); });
        assertEquals(db.getRowCount("orders"), 0);
    }

    /** Pages start at 0, so page 1 of size 1 is the second row. */
    @Test
    public void pagesThroughResults() throws SQLException {
        CachedRowSet r = db.executeQuery(db.buildPaginatedQuery("SELECT id FROM customers ORDER BY id", 1, 1, type));
        assertTrue(r.next());
        assertEquals(r.getInt(1), 2);
        assertFalse(r.next());
    }
}
