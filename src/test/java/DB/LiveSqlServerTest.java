package DB;

import Ellithium.core.DB.SQLDBType;

public class LiveSqlServerTest extends LiveSqlTests {
    public LiveSqlServerTest() { super(SQLDBType.SQL_SERVER, "SQLSERVER", "sa", "master"); }
}
