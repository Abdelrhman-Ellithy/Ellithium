package Ellithium.config.management;

import Ellithium.Utilities.ai.LLMProvider;
import Ellithium.Utilities.ai.LLMProviderFactory;
import Ellithium.Utilities.generators.TestDataGenerator;
import Ellithium.Utilities.interactions.WaitManager;
import Ellithium.core.API.APIFilterHelper;
import Ellithium.config.Internal.VersionChecker;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.healing.BaselineStore;
import Ellithium.core.ai.healing.EnsembleHealer;
import Ellithium.core.driver.*;
import Ellithium.core.execution.Analyzer.RetryAnalyzer;
import Ellithium.core.logging.Logger;
import Ellithium.core.ai.vision.AIVisionRCA;
import Ellithium.core.ai.healing.AISelfHealer;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.reporting.Reporter;
import Ellithium.core.reporting.internal.AllureHelper;
import Ellithium.core.reporting.internal.FailedScreen;
import Ellithium.core.reporting.internal.RunReport;
import com.google.common.io.Files;
import io.qameta.allure.Allure;
import io.qameta.allure.AttachmentOptions;
import io.qameta.allure.Step;
import io.qameta.allure.model.Parameter;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriver;
import org.apache.logging.log4j.ThreadContext;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class GeneralHandler {

    /**
     * Internally used with The Ellithium Not for General Use.
     * @param browserName Slider element locator
     * @param testName X offset to move
     * @return The saved screenshot file
     */
    public static File testFailed( String browserName, String testName)  {
        try {
            WebDriver driver = DriverFactory.getCurrentDriver();
            if (driver == null) return null;
            String name = (browserName != null ? browserName.toUpperCase() : "UNKNOWN") + "-" + (testName != null ? testName : "test") + "-" + TestDataGenerator.getTimeStamp();
            File screenShotFile = new File(ConfigContext.getFailedScreenShotPath() + File.separator + fileName(name) + ".png");
            boolean taken = takeScreenshot(driver, screenShotFile);
            // At once, so that both show the same moment. Also without a picture, because some apps forbid one.
            String testId = RunReport.testIdOf(HealingTelemetryStore.attributedTest());
            FailedScreen.keep(driver, DriverFactory.getCurrentDriverConfiguration(), screenShotFile, testId != null ? testId : testName);
            if (!taken) return null;

            // Trigger AI Vision RCA
            AIVisionRCA.analyze(screenShotFile, "Test Failed: " + testName, AISelfHealer.getEffectiveProvider());

            // Safely capture browser console logs without interfering with CDP screencast
            attachBrowserConsoleLogs();
            
            return screenShotFile;
        } catch (Throwable t) {
            Logger.logException(t);
            return null;
        }
    }

    private static boolean takeScreenshot(WebDriver driver, File target) {
        try {
            File screenshot = ((TakesScreenshot) driver).getScreenshotAs(OutputType.FILE);
            if (target.getParentFile() != null && !target.getParentFile().exists()) {
                target.getParentFile().mkdirs();
            }
            Files.move(screenshot, target);
            return true;
        } catch (Throwable t) {
            Logger.logException(t);
            return false;
        }
    }

    /** A scenario can be called {@code Is "Save" shown?}, and no file on Windows can. */
    static String fileName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
    }

    /**
     * Safely captures browser console logs and JavaScript errors upon test failure
     * and attaches them to the Allure report without competing for the CDP screencast WebSocket.
     */
    public static void attachBrowserConsoleLogs() {
        try {
            org.openqa.selenium.WebDriver driver = DriverFactory.getCurrentDriver();
            if (driver == null) return;
            org.openqa.selenium.logging.LogEntries logEntries = driver.manage().logs().get(org.openqa.selenium.logging.LogType.BROWSER);
            if (logEntries != null) {
                StringBuilder consoleLog = new StringBuilder();
                for (org.openqa.selenium.logging.LogEntry entry : logEntries) {
                    consoleLog.append("[").append(new java.util.Date(entry.getTimestamp())).append("] ")
                            .append("[").append(entry.getLevel()).append("] ")
                            .append(entry.getMessage()).append("\n");
                }
                if (!consoleLog.isEmpty()) {
                    Reporter.flushPendingStep();
                    try (InputStream is = new ByteArrayInputStream(consoleLog.toString().getBytes(StandardCharsets.UTF_8))) {
                        Allure.attachment("Browser Console Logs", "text/plain", is, AttachmentOptions.withFileExtension(".log"));
                    }
                }
            }
        } catch (Exception ignored) {
            // Some driver types or remote nodes do not support BROWSER log retrieval
        }
    }
    
    private static void AttachLogs(){
        String testId = Logger.getCurrentTestIdentifier();
        String testName = Logger.getCurrentTestName();
        String logs = (testId != null) ? Logger.getLogsForTest(testId) : Logger.getCurrentExecutionLogs();
        String attachmentName = (testName != null && !testName.isBlank())
                ? "Execution Log File - " + testName
                : ((testId != null && !testId.isBlank()) ? "Execution Log File - " + testId : "Execution Log File");
        try (InputStream logStream = new ByteArrayInputStream(logs.getBytes(StandardCharsets.UTF_8))) {
            Reporter.flushPendingStep();
            Allure.attachment(attachmentName, "text/plain", logStream, AttachmentOptions.withFileExtension(".log"));
            Logger.info("Execution logs successfully attached to the Allure report.");
        } catch (IOException e) {
            Logger.error("Failed to attach execution logs: " + e.getMessage());
        } finally {
            if (testId != null) {
                Logger.clearLogsForTest(testId);
            }
            Logger.clearCurrentExecutionLogs();
        }
    }

    @Step("Attachments")
    public static void addAttachments(){
        Reporter.flushPendingStep();
        GeneralHandler.AttachLogs();
    }
    
    public static void StartRoutine(){
        System.setProperty("log4j2.isThreadContextMapInheritable", "true");
        ThreadContext.put("testName", "Ellithium");
        EnsembleHealer.initializeAsync();
        ConfigContext.setIsLoggingOn(false);
        AllureHelper.deleteAllureResultsDir();
        AllureHelper.addEnvironmentDetailsToReport();
        ConfigContext.setIsLoggingOn(true);
        VersionChecker.solveVersion();
        APIFilterHelper.applyFilter();
        WaitManager.initializeTimeoutAndPolling();
        RetryAnalyzer.initRetryCount();
        AIConfigLoader.initialize();
        AISelfHealer.resetForSuite();
        LLMProvider aiProvider = LLMProviderFactory.createProvider();
        if (aiProvider != null) {
            AISelfHealer.initialize(aiProvider, AIConfigLoader.getHealingStrategy(), AIConfigLoader.getConfidenceThreshold());
        }
        BaselineStore.preWarmAsync();
    }
    
    public static List<Parameter> getParameters(){
        List<io.qameta.allure.model.Parameter>parameters=new ArrayList<>();
        DriverConfiguration currentDriverConfiguration=DriverFactory.getCurrentDriverConfiguration();
        if(currentDriverConfiguration!=null){
            DriverType type=currentDriverConfiguration.getDriverType();
            if(type!=null){
                parameters.add(new io.qameta.allure.model.Parameter().setName("DriverType").setValue(type.getName()));
                Capabilities caps = currentDriverConfiguration.getCapabilities();
                if(caps != null){
                    parameters.add(new io.qameta.allure.model.Parameter().setName("Passed initial Capabilities").setValue(caps.asMap().toString()));
                }
                if(type instanceof LocalDriverType || type instanceof RemoteDriverType){
                    parameters.add(new io.qameta.allure.model.Parameter().setName("HeadlessMode").setValue(currentDriverConfiguration.getHeadlessMode() != null ? currentDriverConfiguration.getHeadlessMode().getName() : "N/A"));
                    parameters.add(new io.qameta.allure.model.Parameter().setName("PageLoadStrategyMode").setValue(currentDriverConfiguration.getPageLoadStrategy() != null ? currentDriverConfiguration.getPageLoadStrategy().getName() : "N/A"));
                    parameters.add(new io.qameta.allure.model.Parameter().setName("PrivateMode").setValue(currentDriverConfiguration.getPrivateMode() != null ? currentDriverConfiguration.getPrivateMode().getName() : "N/A"));
                    parameters.add(new io.qameta.allure.model.Parameter().setName("SandboxMode").setValue(currentDriverConfiguration.getSandboxMode() != null ? currentDriverConfiguration.getSandboxMode().getName() : "N/A"));
                    parameters.add(new io.qameta.allure.model.Parameter().setName("WebSecurityMode").setValue(currentDriverConfiguration.getWebSecurityMode() != null ? currentDriverConfiguration.getWebSecurityMode().getName() : "N/A"));
                }
                if(type instanceof RemoteDriverType ||type instanceof MobileDriverType){
                    java.net.URL remoteAddress = currentDriverConfiguration.getRemoteAddress();
                    parameters.add(new io.qameta.allure.model.Parameter().setName("Remote Address").setValue(remoteAddress != null ? remoteAddress.toString() : "N/A"));
                }
            }
        }
        return parameters;
    }
}
