package Ellithium.config.Internal;

import Ellithium.Utilities.generators.TestDataGenerator;
import Ellithium.Utilities.helpers.FileHelperException;
import Ellithium.Utilities.helpers.JsonHelper;
import Ellithium.config.management.ConfigContext;
import Ellithium.core.logging.Logger;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;

import java.io.File;

import static Ellithium.core.reporting.internal.Colors.*;
import static io.restassured.RestAssured.given;

public class VersionChecker {
    private static String getLatestVersion(){
        var response= given().
                baseUri("https://api.github.com").and().basePath("repos/Abdelrhman-Ellithy/Ellithium/releases/")
                    .accept(ContentType.JSON)
                .when().get("latest");
        return releaseVersion(response.asString());
    }
    /** The version of a GitHub release is its tag. Its title is free text, such as "Ellithium 3.0.0 & JDK 25 Baseline". */
    static String releaseVersion(String releaseJson) {
        return JsonPath.from(releaseJson).getString("tag_name");
    }
    static boolean isOlderVersion(String currentVersion, String latestVersion) {
        if (currentVersion == null || latestVersion == null) return false;
        String cleanCurrent = currentVersion.replaceAll("[^0-9.]", "").replaceAll("^\\.+|\\.+$", "");
        String cleanLatest = latestVersion.replaceAll("[^0-9.]", "").replaceAll("^\\.+|\\.+$", "");
        if (cleanCurrent.isEmpty() || cleanLatest.isEmpty()) {
            return !latestVersion.equalsIgnoreCase(currentVersion);
        }
        String[] parts1 = cleanCurrent.split("\\.");
        String[] parts2 = cleanLatest.split("\\.");
        int length = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < length; i++) {
            int v1 = i < parts1.length ? parseVersionPart(parts1[i]) : 0;
            int v2 = i < parts2.length ? parseVersionPart(parts2[i]) : 0;
            if (v1 != v2) {
                return v1 < v2;
            }
        }
        return false;
    }

    private static int parseVersionPart(String part) {
        try {
            return Integer.parseInt(part);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The day of the last check, or null if there is no readable file yet: that must never stop the start of the framework. */
    static String lastRunDate(String path) {
        try {
            return new File(path).exists() ? JsonHelper.getJsonKeyValue(path, "LastRunDate") : null;
        } catch (FileHelperException e) {
            return null;
        }
    }

    public static void solveVersion(){
        String path= ConfigContext.getCheckerFilePath();
        String Date= TestDataGenerator.getDayDateStamp();
        String currentDate=lastRunDate(path);
        if(currentDate==null||!(currentDate.equalsIgnoreCase(Date))) {
            try {
                JsonHelper.setJsonKeyValue(path,"LastRunDate",Date);
            } catch (FileHelperException e) {
                // logged by the helper; the version is checked again in the next run
            }
            try {
                String latestVersion=getLatestVersion();
                if (latestVersion == null) latestVersion = getLatestVersion();
                if (latestVersion == null) throw new IllegalStateException("Version check failed after retry");
                String currentVersion= ConfigContext.getEllithiumVersion();
                if (isOlderVersion(currentVersion, latestVersion)){
                    Logger.info(CYAN + "-------------------[VERSION CHECKER]---------------------"  + RESET);
                    Logger.info(BLUE + "---------------------------------------------------------" + RESET);
                    Logger.info(RED+   "You Are Using Old Version of Ellithium: "+currentVersion+"-----------"+ RESET);
                    Logger.info(BLUE + "---------------------------------------------------------" + RESET);
                    Logger.info(BLUE+  "You Need To update to the latest Version: "+latestVersion+"-----------"+ RESET);
                    Logger.info(BLUE + "---------------------------------------------------------" + RESET);
                    Logger.info(CYAN + "-------------------[VERSION CHECKER]---------------------"  + RESET);
                }
            }catch (Exception e){
                    Logger.info(CYAN + "-------------------[VERSION CHECKER]---------------------" + RESET);
                    Logger.info(BLUE + "---------------------------------------------------------" + RESET);
                    Logger.info(RED+   "Connection Problem Happened Version will be Checked Later" + RESET);
                    Logger.info(BLUE + "---------------------------------------------------------" + RESET);
                    Logger.info(CYAN + "-------------------[VERSION CHECKER]---------------------"  + RESET);
            }
        }
    }
}