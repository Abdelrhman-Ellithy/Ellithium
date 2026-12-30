package DB;

import Ellithium.core.DB.SQLDBType;

public class LivePostgresTest extends LiveSqlTests {
    public LivePostgresTest() { super(SQLDBType.POSTGRES_SQL, "POSTGRES", LiveDatabase.USER, LiveDatabase.DATABASE); }
}
