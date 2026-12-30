package Ellithium.core.ai.dom;

import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

/**
 * The label / control bridge decided from one script of structural facts (was 3-6 WebDriver round trips): same decisions, only the
 * visibility / enabled checks stay WebDriver calls; a driver that returns no facts uses the element-by-element path.
 */
public class BatchedLabelBridgeTest {

    private static WebDriver jsDriver(Map<String, Object> facts) {
        WebDriver d = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
        when(((JavascriptExecutor) d).executeScript(anyString(), any(Object[].class))).thenReturn(facts);
        when(((JavascriptExecutor) d).executeScript(anyString(), any())).thenReturn(facts);
        return d;
    }

    @Test
    public void clickOnALabelGoesToItsDisplayedEnabledControlInOneScript() {
        WebElement label = mock(WebElement.class), input = mock(WebElement.class);
        when(input.isDisplayed()).thenReturn(true);
        when(input.isEnabled()).thenReturn(true);
        Map<String, Object> facts = new HashMap<>(Map.of("tag", "label", "target", input, "targetType", "text"));
        WebDriver d = jsDriver(facts);
        assertSame(InteractiveElements.bridgeLabelControl(label, "clickOnElement", d), input);
        verify(label, never()).getTagName();
        verify(label, never()).findElements(any(By.class));
        verify(d, never()).findElement(any(By.class));
    }

    @Test
    public void clickOnALabelOfAHiddenRadioStaysOnTheVisibleLabel() {
        WebElement label = mock(WebElement.class), radio = mock(WebElement.class);
        when(radio.isDisplayed()).thenReturn(false);
        when(label.isDisplayed()).thenReturn(true);
        Map<String, Object> facts = new HashMap<>(Map.of("tag", "label", "target", radio, "targetType", "radio"));
        assertSame(InteractiveElements.bridgeLabelControl(label, "clickOnElement", jsDriver(facts)), label);
    }

    @Test
    public void typingIntoATextLabelledByIdGoesToTheSingleControl() {
        WebElement span = mock(WebElement.class), field = mock(WebElement.class);
        Map<String, Object> facts = new HashMap<>(Map.of("tag", "span", "labelled", field));
        assertSame(InteractiveElements.bridgeLabelControl(span, "sendData", jsDriver(facts)), field);
    }

    @Test
    public void textReadOnAnInputMovesToItsDisplayedLabelButAttributeReadsStay() {
        WebElement input = mock(WebElement.class), label = mock(WebElement.class);
        when(label.isDisplayed()).thenReturn(true);
        Map<String, Object> facts = new HashMap<>(Map.of("tag", "input", "ancestorLabel", label));
        assertSame(InteractiveElements.bridgeLabelControl(input, "getText", jsDriver(facts)), label);
        assertSame(InteractiveElements.bridgeLabelControl(input, "getAttributeValue", jsDriver(facts)), input,
                "an attribute read stays on the control (fixed in v3.6, kept)");
    }

    @Test
    public void noFactsFallsBackToTheElementByElementPath() {
        WebElement label = mock(WebElement.class), input = mock(WebElement.class);
        when(label.getTagName()).thenReturn("label");
        when(label.findElements(any(By.class))).thenReturn(java.util.List.of(input));
        WebDriver d = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));   // executeScript returns null
        assertSame(InteractiveElements.bridgeLabelControl(label, "isElementSelected", d), input);
        verify(label).getTagName();
    }
}
