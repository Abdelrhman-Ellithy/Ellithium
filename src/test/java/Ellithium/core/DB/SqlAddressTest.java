package Ellithium.core.DB;

import com.microsoft.sqlserver.jdbc.SQLServerDriver;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.sql.DriverPropertyInfo;
import java.util.Arrays;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

import static org.testng.Assert.*;

public class SqlAddressTest {

    @DataProvider
    public Object[][] addresses() {
        return new Object[][]{
                {SQLDBType.MY_SQL, "3306", "jdbc:mysql://db.local:3306/shop"}, {SQLDBType.MY_SQL, null, "jdbc:mysql://db.local/shop"},
                {SQLDBType.POSTGRES_SQL, "5432", "jdbc:postgresql://db.local:5432/shop"}, {SQLDBType.POSTGRES_SQL, " ", "jdbc:postgresql://db.local/shop"},
                {SQLDBType.SQL_SERVER, "1433", "jdbc:sqlserver://db.local:1433;databaseName=shop"}, {SQLDBType.SQL_SERVER, null, "jdbc:sqlserver://db.local;databaseName=shop"},
                {SQLDBType.ORACLE_SID, "1521", "jdbc:oracle:thin:@db.local:1521:shop"}, {SQLDBType.ORACLE_SID, null, "jdbc:oracle:thin:@db.local:1521:shop"},
                {SQLDBType.ORACLE_SERVICE_NAME, "1521", "jdbc:oracle:thin:@//db.local:1521/shop"},
                {SQLDBType.IBM_DB2, "50000", "jdbc:db2://db.local:50000/shop"}};
    }

    @Test(dataProvider = "addresses")
    public void eachDatabaseGetsItsOwnAddressFormat(SQLDBType type, String port, String expected) throws Exception {
        String url = SQLDatabaseProvider.jdbcUrl(type, "db.local", port, "shop");
        assertEquals(url, expected);
        assertTrue(java.sql.DriverManager.getDriver(url).acceptsURL(url));
    }

    /** "jdbc:sqlserver://host:port/name" was read as port "1433/name", so no connection was possible. */
    @Test
    public void theSqlServerDriverReadsTheAddress() throws Exception {
        String url = SQLDatabaseProvider.jdbcUrl(SQLDBType.SQL_SERVER, "db.local", "1433", "shop");
        Map<String, String> p = Arrays.stream(new SQLServerDriver().getPropertyInfo(url, new Properties()))
                .filter(i -> i.value != null).collect(Collectors.toMap((DriverPropertyInfo i) -> i.name, i -> i.value, (a, b) -> a));
        assertEquals(p.get("serverName"), "db.local");
        assertEquals(p.get("portNumber"), "1433");
        assertEquals(p.get("databaseName"), "shop");
    }
}
