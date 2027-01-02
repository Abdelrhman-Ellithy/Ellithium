package Ellithium.core.base;
import Ellithium.config.management.ConfigContext;
import Ellithium.core.execution.listener.CustomTestNGListener;
import io.cucumber.testng.AbstractTestNGCucumberTests;
import io.cucumber.testng.CucumberOptions;
import io.qameta.allure.testng.AllureTestNg;
import org.testng.ITestContext;
import org.testng.annotations.*;
@Listeners({CustomTestNGListener.class, AllureTestNg.class})
@CucumberOptions(
        glue = {"Ellithium.core.execution.listener"},
        plugin = {
                "pretty",
                "html:" + ConfigContext.DEFAULT_OUTPUT_FOLDER + "/Reports/Cucumber/cucumber.html",
                "json:" + ConfigContext.DEFAULT_OUTPUT_FOLDER + "/Reports/Cucumber/cucumber.json",
                "Ellithium.core.execution.listener.CucumberListener"
        }
)
public class BDDSetup extends AbstractTestNGCucumberTests {
        @Override
        @DataProvider(parallel = true)
        public Object[][] scenarios(ITestContext context) {
                        return super.scenarios(context);
        }
}