package DB;

import Ellithium.core.DB.SQLDBType;

public class LiveMySqlTest extends LiveSqlTests {
    public LiveMySqlTest() { super(SQLDBType.MY_SQL, "MYSQL", LiveDatabase.USER, LiveDatabase.DATABASE); }
}
