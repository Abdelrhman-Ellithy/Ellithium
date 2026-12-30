package Ellithium.Utilities.interactions;

import org.openqa.selenium.WebDriver;

public class NavigationActions<T extends WebDriver> extends BaseActions<T> {

    public NavigationActions(T driver) {
        super(driver);
    }

    public void navigateToUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url must not be null or blank");
        }
        driver.get(url);
    }

    public void refreshPage() {
        driver.navigate().refresh();
    }

    public void navigateBack() {
        driver.navigate().back();
    }

    public void navigateForward() {
        driver.navigate().forward();
    }
}
