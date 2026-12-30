package Ellithium.core.ai.reporting;

import org.testng.annotations.Test;

import static org.testng.Assert.*;

/** Heal-report markdown cells: a pipe, a backtick or a line break in a locator must not break the table. */
public class Round2ReportingTest {

    @Test
    public void cellsEscapePipesAndFoldLineBreaks() {
        assertEquals(AIHealingReporter.mdText("a|b\nc"), "a\\|b c");
        assertEquals(AIHealingReporter.mdText(null), "-");
        assertEquals(AIHealingReporter.mdText("plain"), "plain", "ordinary text unchanged");
    }

    @Test
    public void codeCellsFenceBackticks() {
        assertEquals(AIHealingReporter.mdCode("By.id: x"), "`By.id: x`", "ordinary locators unchanged");
        assertEquals(AIHealingReporter.mdCode("By.xpath: //a[.='x`y']|//b"), "`` By.xpath: //a[.='x`y']\\|//b ``");
        String row = AIHealingReporter.renderMarkdown(java.util.List.of());
        assertTrue(row.contains("| # | Page |"));
    }
}
