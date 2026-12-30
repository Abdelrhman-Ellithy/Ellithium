package Ellithium.core.DB;

import org.testng.annotations.Test;

import java.sql.Statement;

import static org.testng.Assert.assertEquals;

public class SqlBatchCountTest {

    @Test
    public void countsEachRecordOnce() {
        assertEquals(SQLDatabaseProvider.affectedRows(new int[]{1, 1, 2}), 4);
        assertEquals(SQLDatabaseProvider.affectedRows(new int[]{Statement.SUCCESS_NO_INFO, Statement.SUCCESS_NO_INFO}), 2, "saved, but the driver does not know the count");
        assertEquals(SQLDatabaseProvider.affectedRows(new int[]{1, Statement.EXECUTE_FAILED}), 1, "a failed record is not counted");
        assertEquals(SQLDatabaseProvider.affectedRows(new int[0]), 0);
    }
}
