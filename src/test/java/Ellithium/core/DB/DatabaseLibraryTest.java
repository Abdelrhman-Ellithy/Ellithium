package Ellithium.core.DB;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.util.Arrays;

import static org.testng.Assert.*;

public class DatabaseLibraryTest {

    @DataProvider
    public Object[][] libraries() { return Arrays.stream(DatabaseLibrary.values()).map(l -> new Object[]{l}).toArray(Object[][]::new); }

    @Test(dataProvider = "libraries")
    public void theClassNameIsRight(DatabaseLibrary library) {
        library.require(SQLRuntimeException::new);   // all libraries are on our own test classpath
    }

    @Test(dataProvider = "libraries")
    public void aMissingLibraryIsNamedWithTheTestedVersion(DatabaseLibrary library) {
        ClassLoader empty = new ClassLoader(null) { };
        SQLRuntimeException e = expectThrows(SQLRuntimeException.class, () -> library.require(empty, SQLRuntimeException::new));
        assertTrue(e.getMessage().startsWith(library.database + " needs a library"), e.getMessage());
        assertTrue(e.getMessage().contains("<groupId>" + library.groupId + "</groupId>") && e.getMessage().contains("<artifactId>" + library.artifactId + "</artifactId>"), e.getMessage());
        assertTrue(library.version().matches("[a-z0-9][A-Za-z0-9.]+"), "Maven must have filled in the version: " + library.version());
        assertTrue(e.getMessage().contains("<version>" + library.version() + "</version>"), e.getMessage());
    }

    @Test
    public void everySqlTypeHasALibrary() {
        for (SQLDBType t : SQLDBType.values()) assertNotNull(DatabaseLibrary.of(t));
    }
}
