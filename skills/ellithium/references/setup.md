# Setup

Needs JDK 25 and Maven 3.9.9 or newer. The newest released version is listed on
[Maven Central](https://central.sonatype.com/artifact/io.github.abdelrhman-ellithy/ellithium).

## pom.xml

```xml
<properties>
    <maven.compiler.release>25</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <ellithium.version>3.4.0</ellithium.version>
</properties>

<dependencies>
    <dependency>
        <groupId>io.github.abdelrhman-ellithy</groupId>
        <artifactId>ellithium</artifactId>
        <version>${ellithium.version}</version>
    </dependency>
</dependencies>

<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-compiler-plugin</artifactId>
            <version>3.15.0</version>
        </plugin>
        <plugin>
            <!-- The listener starts reports, video and healing. Without it they never run. -->
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-surefire-plugin</artifactId>
            <version>3.5.6</version>
            <configuration>
                <testFailureIgnore>true</testFailureIgnore>
                <properties>
                    <property>
                        <name>listener</name>
                        <value>Ellithium.core.execution.listener.CustomTestNGListener</value>
                    </property>
                </properties>
            </configuration>
        </plugin>
        <plugin>
            <!-- Creates the settings files on the first run and adds new settings after an upgrade. -->
            <groupId>org.codehaus.mojo</groupId>
            <artifactId>exec-maven-plugin</artifactId>
            <version>3.6.3</version>
            <executions>
                <execution>
                    <id>initialize</id>
                    <phase>initialize</phase>
                    <goals>
                        <goal>java</goal>
                    </goals>
                    <configuration>
                        <mainClass>Ellithium.core.execution.Internal.Loader.StartUpLoader</mainClass>
                        <includePluginDependencies>true</includePluginDependencies>
                        <classpathScope>compile</classpathScope>
                    </configuration>
                </execution>
            </executions>
        </plugin>
    </plugins>
    <resources>
        <resource>
            <directory>src/main/resources/properties</directory>
        </resource>
    </resources>
</build>
```

`testFailureIgnore` lets the build finish and write its report after a failed test. In a pipeline that must stop on a
failed test, remove that line.

Run `mvn clean test` once. It creates:

- `src/main/resources/properties/`: the settings files
- `Test-Output/`: reports, logs, screenshots and videos. `-Dellithium.output.directory=<folder>` changes it for one run
- `.claude/skills/ellithium` and `.agents/skills/ellithium`: this skill, if it is not there yet

## Database libraries

SQLite comes with Ellithium. Add the library of any other database to the project's own `pom.xml`. If it is missing,
the error message prints the exact dependency with a tested version.

| Database | Library |
| --- | --- |
| MySQL | `com.mysql:mysql-connector-j` |
| PostgreSQL | `org.postgresql:postgresql` |
| SQL Server | `com.microsoft.sqlserver:mssql-jdbc` |
| Oracle | `com.oracle.database.jdbc:ojdbc8` |
| IBM DB2 | `com.ibm.db2.jcc:db2jcc` |
| MongoDB | `org.mongodb:mongo-java-driver` |
| Redis | `redis.clients:jedis` |
| Couchbase | `com.couchbase.client:java-client` |

MongoDB, Redis and Couchbase code does not compile until the library is added, because their types appear in the
method signatures.
