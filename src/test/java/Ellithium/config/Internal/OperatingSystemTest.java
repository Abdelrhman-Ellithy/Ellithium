package Ellithium.config.Internal;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

public class OperatingSystemTest {

    @DataProvider
    public Object[][] names() {
        return new Object[][]{{"Windows 11", "W"}, {"Windows Server 2022", "W"}, {"Mac OS X", "M"}, {"Darwin", "M"}, {"Linux", "L"}, {"FreeBSD", ""}, {"", ""}};
    }

    @Test(dataProvider = "names")
    public void eachNameIsAtMostOneSystem(String name, String expected) {
        assertEquals((OperatingSystem.isWindows(name) ? "W" : "") + (OperatingSystem.isMac(name) ? "M" : "") + (OperatingSystem.isLinux(name) ? "L" : ""), expected);
    }

    @Test
    public void theCurrentSystemAgreesWithSelenium() {
        org.openqa.selenium.Platform p = org.openqa.selenium.Platform.getCurrent();
        assertEquals(OperatingSystem.IS_WINDOWS, p.is(org.openqa.selenium.Platform.WINDOWS));
        assertEquals(OperatingSystem.IS_MAC, p.is(org.openqa.selenium.Platform.MAC));
        assertEquals(OperatingSystem.IS_LINUX, p.is(org.openqa.selenium.Platform.LINUX));
    }
}
