package Ellithium.core.DB;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import java.util.function.BiFunction;

/**
 * The library behind each database. Some of them are optional in Ellithium's pom, so a project downloads them only if it adds
 * them itself. {@link #require} tells the user exactly what to add when one is missing.
 */
enum DatabaseLibrary {
    MYSQL("MySQL", "com.mysql.cj.jdbc.Driver", "com.mysql", "mysql-connector-j"),
    POSTGRESQL("PostgreSQL", "org.postgresql.Driver", "org.postgresql", "postgresql"),
    SQL_SERVER("SQL Server", "com.microsoft.sqlserver.jdbc.SQLServerDriver", "com.microsoft.sqlserver", "mssql-jdbc"),
    ORACLE("Oracle", "oracle.jdbc.OracleDriver", "com.oracle.database.jdbc", "ojdbc8"),
    DB2("IBM DB2", "com.ibm.db2.jcc.DB2Driver", "com.ibm.db2.jcc", "db2jcc"),
    SQLITE("SQLite", "org.sqlite.JDBC", "org.xerial", "sqlite-jdbc"),
    MONGODB("MongoDB", "com.mongodb.client.MongoClients", "org.mongodb", "mongo-java-driver"),
    REDIS("Redis", "redis.clients.jedis.JedisPool", "redis.clients", "jedis"),
    COUCHBASE("Couchbase", "com.couchbase.client.java.Cluster", "com.couchbase.client", "java-client");

    private static final Properties VERSIONS = new Properties();

    static {
        try (InputStream in = DatabaseLibrary.class.getResourceAsStream("/Ellithium-database/libraries.properties")) {
            if (in != null) VERSIONS.load(in);
        } catch (IOException ignored) { }   // the message then asks for a current version
    }

    final String database, className, groupId, artifactId;

    DatabaseLibrary(String database, String className, String groupId, String artifactId) {
        this.database = database;
        this.className = className;
        this.groupId = groupId;
        this.artifactId = artifactId;
    }

    static DatabaseLibrary of(SQLDBType type) {
        return switch (type) {
            case MY_SQL -> MYSQL;
            case SQL_SERVER -> SQL_SERVER;
            case POSTGRES_SQL -> POSTGRESQL;
            case ORACLE_SID, ORACLE_SERVICE_NAME -> ORACLE;
            case IBM_DB2 -> DB2;
            case SQLITE -> SQLITE;
        };
    }

    String version() { return VERSIONS.getProperty(artifactId, "(current version)"); }

    /** Fails with the dependency to add if this library is not on the classpath. */
    void require(BiFunction<String, Throwable, ? extends RuntimeException> exception) { require(getClass().getClassLoader(), exception); }

    void require(ClassLoader loader, BiFunction<String, Throwable, ? extends RuntimeException> exception) {
        try {
            Class.forName(className, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            throw exception.apply(database + " needs a library that is not in your project. Add this to your pom.xml:\n"
                    + "<dependency>\n    <groupId>" + groupId + "</groupId>\n    <artifactId>" + artifactId + "</artifactId>\n    <version>"
                    + version() + "</version>\n</dependency>", e);
        }
    }
}
