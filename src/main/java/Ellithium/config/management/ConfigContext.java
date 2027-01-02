package Ellithium.config.management;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

public class ConfigContext {

        private static final String allureVersion = "2.30.0";
        private static final String EllithuiumVersion = "3.4.0";

        public static String getAllureVersion() {
                return allureVersion;
        }

        @Deprecated(forRemoval = true)
        public static String getEllithuiumVersion() {
                return EllithuiumVersion;
        }

        public static String getEllithiumVersion() {
                return EllithuiumVersion;
        }

        /** The setting for the folder that receives the reports, logs, screenshots and videos of a run. */
        public static final String OUTPUT_FOLDER_PROPERTY = "ellithium.output.directory";

        /**
         * The output folder without a setting. What Ellithium learns for later runs (baselines, rejected locators, click
         * effects) always stays here, so that another output folder never changes how a locator is healed.
         */
        public static final String DEFAULT_OUTPUT_FOLDER = "Test-Output";

        private static final AtomicInteger retryCount = new AtomicInteger(0);

        public static int getRetryCount() {
                return retryCount.get();
        }

        public static void setRetryCount(int value) {
                retryCount.set(value);
        }

        private static final String logFilePath = "src" + File.separator + "main" + File.separator + "resources" +
                        File.separator + "properties" + File.separator + "log4j2.properties";
        private static final String configFilePath = "src" + File.separator + "main" + File.separator + "resources" +
                        File.separator + "properties" + File.separator + "config.properties";
        private static final String allureFilePath = "src" + File.separator + "main" + File.separator + "resources" +
                        File.separator + "properties" + File.separator + "allure.properties";
        private static final String aiFilePath = "src" + File.separator + "main" + File.separator + "resources" +
                        File.separator + "properties" + File.separator + "ai-config.properties";
        private static final String notificationFilePath = "src" + File.separator + "main" + File.separator
                        + "resources" +
                        File.separator + "properties" + File.separator + "notifications.properties";
        private static final String basePropertyFolderPath = "src" + File.separator + "main" + File.separator
                        + "resources" +
                        File.separator + "properties" + File.separator;
        private static final String outputFolder = chooseOutputFolder(System.getProperty(OUTPUT_FOLDER_PROPERTY),
                        readSetting(configFilePath, OUTPUT_FOLDER_PROPERTY));
        private static final String checkerFilePath = DEFAULT_OUTPUT_FOLDER + File.separator + "UpdateChecker"
                        + File.separator + "checker.json";
        private static final String failedScreenShotPath = outputFolder + File.separator + "ScreenShots"
                        + File.separator + "Failed";
        private static final String capturedScreenShotPath = outputFolder + File.separator + "ScreenShots"
                        + File.separator + "Captured";
        private static final String recordedExecutionsPath = outputFolder + File.separator + "RecordedExecutions";
        private static final String checkerFolderPath = DEFAULT_OUTPUT_FOLDER + File.separator + "UpdateChecker";

        static {
                // Log4j reads its folder by itself and finds it there. Nothing changes without the setting.
                if (!outputFolder.equals(DEFAULT_OUTPUT_FOLDER)) {
                        System.setProperty(OUTPUT_FOLDER_PROPERTY, outputFolder);
                }
        }

        /** The command line wins over config.properties. */
        static String chooseOutputFolder(String commandLine, String configured) {
                for (String folder : new String[] { commandLine, configured }) {
                        if (folder != null && !folder.isBlank()) {
                                return folder.trim();
                        }
                }
                return DEFAULT_OUTPUT_FOLDER;
        }

        /** Plain reading: this class loads before the logger, and the helper for property files logs. */
        private static String readSetting(String file, String key) {
                Properties settings = new Properties();
                try (var reader = Files.newBufferedReader(Path.of(file))) {
                        settings.load(reader);
                } catch (IOException | IllegalArgumentException e) {
                        return null; // no file yet, so the default counts
                }
                return settings.getProperty(key);
        }

        /** The folder that receives the reports, logs, screenshots and videos of this run. */
        public static String getOutputFolder() {
                return outputFolder;
        }

        /**
         * Moves a configured path into the output folder when it points into the default one, as the property files do that
         * Ellithium creates. Any other path is the user's own choice and stays as it is.
         */
        public static String inOutputFolder(String path) {
                return moved(path, outputFolder);
        }

        static String moved(String path, String folder) {
                if (path == null || !path.startsWith(DEFAULT_OUTPUT_FOLDER)) {
                        return path;
                }
                String rest = path.substring(DEFAULT_OUTPUT_FOLDER.length());
                return rest.isEmpty() || rest.charAt(0) == '/' || rest.charAt(0) == '\\' ? folder + rest : path;
        }

        /** The log folder as Log4j sees it: with the setting filled in, and otherwise exactly as written. */
        public static String resolveLogFolder(String basePath) {
                return basePath.replace("${sys:" + OUTPUT_FOLDER_PROPERTY + ":-" + DEFAULT_OUTPUT_FOLDER + "}", outputFolder);
        }

        public static String getCheckerFilePath() {
                return checkerFilePath;
        }

        public static String getFailedScreenShotPath() {
                return failedScreenShotPath;
        }

        public static String getCapturedScreenShotPath() {
                return capturedScreenShotPath;
        }

        public static String getRecordedExecutionsPath() {
                return recordedExecutionsPath;
        }

        public static String getCheckerFolderPath() {
                return checkerFolderPath;
        }

        public static String getNotificationFilePath() {
                return notificationFilePath;
        }

        public static String getBasePropertyFolderPath() {
                return basePropertyFolderPath;
        }

        public static String getConfigFilePath() {
                return configFilePath;
        }

        public static String getAllureFilePath() {
                return allureFilePath;
        }

        public static String getAiFilePath() {
                return aiFilePath;
        }

        public static String getLogFilePath() {
                return logFilePath;
        }

        public static String getEllithiumRepoPath() {
                return System.getProperty("user.home") + File.separator + ".m2" + File.separator
                                + "repository" + File.separator + "io" + File.separator + "github"
                                + File.separator + "abdelrhman-ellithy" + File.separator + "ellithium";
        }

        private static volatile boolean onExecution = false;
        private static volatile boolean isLoggingOn = false;

        public static boolean isOnExecution() {
                return onExecution;
        }

        public static void setOnExecution(boolean v) {
                onExecution = v;
        }

        public static boolean isLoggingOn() {
                return isLoggingOn;
        }

        public static void setIsLoggingOn(boolean v) {
                isLoggingOn = v;
        }

        public static final class Paths {
                private Paths() {
                }

                public static String log() {
                        return logFilePath;
                }

                public static String config() {
                        return configFilePath;
                }

                public static String allure() {
                        return allureFilePath;
                }

                public static String ai() {
                        return aiFilePath;
                }

                public static String notifications() {
                        return notificationFilePath;
                }

                public static String baseProperties() {
                        return basePropertyFolderPath;
                }

                public static String checker() {
                        return checkerFilePath;
                }

                public static String failedScreenshots() {
                        return failedScreenShotPath;
                }

                public static String capturedScreenshots() {
                        return capturedScreenShotPath;
                }

                public static String recordedExecutions() {
                        return recordedExecutionsPath;
                }

                public static String checkerFolder() {
                        return checkerFolderPath;
                }

                public static String ellithiumRepo() {
                        return getEllithiumRepoPath();
                }
        }

        public static final class State {
                private State() {
                }

                public static boolean onExecution() {
                        return ConfigContext.onExecution;
                }

                public static void setOnExecution(boolean v) {
                        ConfigContext.onExecution = v;
                }

                public static boolean loggingOn() {
                        return ConfigContext.isLoggingOn;
                }

                public static void setLoggingOn(boolean v) {
                        ConfigContext.isLoggingOn = v;
                }

                public static int retryCount() {
                        return ConfigContext.retryCount.get();
                }

                public static void setRetryCount(int v) {
                        ConfigContext.retryCount.set(v);
                }
        }
}
