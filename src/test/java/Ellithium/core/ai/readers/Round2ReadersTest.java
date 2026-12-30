package Ellithium.core.ai.readers;

import Ellithium.core.ai.generators.FeatureFileModifier;
import Ellithium.core.ai.models.TestCaseSource;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.testng.Assert.*;

/** Round 2: test-case readers and generated files. */
public class Round2ReadersTest {

    @Test
    public void caseWithoutIdsGetDistinctIdsSoNoneIsSkippedAsAlreadyGenerated() throws Exception {
        Path f = Files.createTempFile("cases", ".json");
        Files.writeString(f, "[{\"description\":\"one\"},{\"testId\":\"  \",\"description\":\"two\"},{\"testId\":\"TC-9\",\"description\":\"nine\"}]",
                StandardCharsets.UTF_8);
        List<TestCaseSource> cases = new JsonTestCaseReader().read(f.toString());
        assertEquals(cases.size(), 3);
        assertEquals(cases.get(0).getTestId(), "UNKNOWN-1");
        assertEquals(cases.get(1).getTestId(), "UNKNOWN-2");
        assertEquals(cases.get(2).getTestId(), "TC-9");
    }

    @Test
    public void createFeatureFileNeverOverwritesAnExistingOne() throws Exception {
        Path f = Files.createTempFile("existing", ".feature");
        Files.writeString(f, "Feature: Mine\n  Scenario: keep me\n", StandardCharsets.UTF_8);
        assertFalse(FeatureFileModifier.createFeatureFile(f.toString(), "Generated", "Scenario: new"));
        assertEquals(Files.readString(f), "Feature: Mine\n  Scenario: keep me\n");
        Path fresh = f.resolveSibling("fresh-" + System.nanoTime() + ".feature");
        assertTrue(FeatureFileModifier.createFeatureFile(fresh.toString(), "Generated", "Scenario: new"));
        assertTrue(Files.readString(fresh).startsWith("Feature: Generated"));
    }
}
