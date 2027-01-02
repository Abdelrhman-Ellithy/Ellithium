package Ellithium.core.reporting.internal;

import Ellithium.Utilities.generators.TestDataGenerator;
import Ellithium.Utilities.helpers.CommandExecutor;
import Ellithium.Utilities.helpers.PropertyHelper;
import Ellithium.config.management.ConfigContext;
import Ellithium.core.execution.Internal.Loader.StartUpLoader;
import Ellithium.core.logging.Logger;
import Ellithium.config.Internal.OperatingSystem;
import java.net.InetAddress;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static Ellithium.Utilities.helpers.CommandExecutor.executeCommand;
import static Ellithium.Utilities.helpers.CommandExecutor.executeCommandWithOutput;
import static Ellithium.Utilities.helpers.PropertyHelper.getDataFromProperties;
import static org.apache.commons.io.FileUtils.deleteDirectory;

public class AllureHelper {
    public static void allureOpen() {
        String allurePropertiesFilePath = ConfigContext.getAllureFilePath();
        String generateReportFlag = System.getProperty("allure.generate.report");
        if (generateReportFlag == null || generateReportFlag.isBlank()) {
            generateReportFlag = getDataFromProperties(allurePropertiesFilePath, "allure.generate.report");
        }
        String resultsPath = System.getProperty("allure.results.directory");
        if (resultsPath == null || resultsPath.isBlank()) {
            resultsPath = getDataFromProperties(allurePropertiesFilePath, "allure.results.directory");
        }
        String reportPath = System.getProperty("allure.report.directory");
        if (reportPath == null || reportPath.isBlank()) {
            reportPath = ConfigContext.inOutputFolder(getDataFromProperties(allurePropertiesFilePath, "allure.report.directory"));
        }
        String lastReportPath = "LastReport";
        if (generateReportFlag != null && generateReportFlag.equalsIgnoreCase("true")) {
            String allureBinaryPath = resolveAllureBinaryPath();
            if (allureBinaryPath == null) {
                Logger.error("Could not resolve Allure binary path");
                return;
            }
            File allureExecutable;
            if (OperatingSystem.IS_WINDOWS) {
                File bat = new File(allureBinaryPath, "allure.bat");
                allureExecutable = bat.exists() ? bat : new File(allureBinaryPath, "allure");
            } else {
                allureExecutable = new File(allureBinaryPath, "allure");
            }
            if (!OperatingSystem.IS_WINDOWS) {
                if (!allureExecutable.exists()) {
                    Logger.error("Allure executable not found: " + allureExecutable.getAbsolutePath());
                    return;
                }
                try {
                    Set<PosixFilePermission> perms = EnumSet.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_EXECUTE,
                            PosixFilePermission.GROUP_READ,
                            PosixFilePermission.GROUP_EXECUTE,
                            PosixFilePermission.OTHERS_READ,
                            PosixFilePermission.OTHERS_EXECUTE);
                    Files.setPosixFilePermissions(allureExecutable.toPath(), perms);
                } catch (IOException e) {
                    Logger.error("Permission setting failed: " + e.getMessage());
                }
            }
            String reportName = resolveReportName(allurePropertiesFilePath);
            List<String> commandList = List.of(
                    allureExecutable.getAbsolutePath(),
                    "generate",
                    "--single-file",
                    "--name",
                    reportName,
                    "-c",
                    "-o",
                    new File(lastReportPath).getAbsolutePath(),
                    new File(resultsPath).getAbsolutePath()
            );
            AllureEnvironmentManager.writeEnvironmentMetadata();
            CommandExecutor.executeCommand(commandList);
            File indexFile = new File(lastReportPath + File.separator + "index.html");
            String safeReportName = sanitizeFileName(reportName);
            File renamedFile = new File(reportPath + File.separator + safeReportName + ".html");
            if (indexFile.exists()) {
                try {
                    File destinationDir = new File(reportPath);
                    if (!destinationDir.exists() && !destinationDir.mkdirs()) {
                        Logger.error("Failed to create destination directory: " + reportPath);
                        return;
                    }
                    try {
                        Files.move(indexFile.toPath(), renamedFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException moveEx) {
                        Logger.warn("Could not overwrite existing report file (file may be open/locked): " + moveEx.getMessage());
                        File backupFile = new File(reportPath + File.separator + safeReportName + "_" + TestDataGenerator.getTimeStamp() + ".html");
                        Files.move(indexFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        renamedFile = backupFile;
                    }
                    Logger.info("Report renamed to: " + renamedFile.getPath());
                } catch (IOException e) {
                    Logger.error("Failed to rename report file: " + e.getMessage());
                }
            } else {
                Logger.error("Generated index.html not found. Allure report generation failed.");
            }
            File lastReportDir = new File(lastReportPath);
            if (lastReportDir.exists()) {
                try {
                    deleteDirectory(lastReportDir);
                } catch (IOException e) {
                    Logger.warn("Failed to delete temporary report directory: " + e.getMessage());
                }
            }
            String openFlag = System.getProperty("allure.open.afterExecution");
            if (openFlag == null || openFlag.isBlank()) {
                openFlag = getDataFromProperties(allurePropertiesFilePath, "allure.open.afterExecution");
            }
            if (openFlag != null && openFlag.equalsIgnoreCase("true")) {
                CommandExecutor.openFile(renamedFile.getPath());
            }
        }
    }

    static String resolveReportName(String propertiesPath) {
        String sysProp = System.getProperty("allure.report.name");
        if (sysProp == null || sysProp.isBlank()) {
            sysProp = System.getProperty("report.name");
        }
        String configured = (sysProp != null && !sysProp.isBlank())
                ? sysProp
                : getDataFromProperties(propertiesPath, "allure.report.name");

        String suite = System.getProperty("ellithium.suite.name", "");
        if ("UnknownSuite".equalsIgnoreCase(suite) || "Test Suite".equalsIgnoreCase(suite)) {
            suite = "";
        }

        String name = (configured != null && !configured.isBlank()) ? configured : "{suite}-{timestamp}";

        // Remove Ellithium prefix if present (case-insensitive)
        if (name.toLowerCase().startsWith("ellithium-")) {
            name = name.substring("ellithium-".length());
        } else if (name.equalsIgnoreCase("ellithium")) {
            name = suite.isBlank() ? "{timestamp}" : "{suite}-{timestamp}";
        }

        if (suite.isBlank()) {
            name = name.replace("{suite}-", "").replace("-{suite}", "").replace("{suite}", "");
        } else {
            name = name.replace("{suite}", suite);
        }

        String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
        name = name.replace("{date}", date);
        name = name.replace("{timestamp}", TestDataGenerator.getTimeStamp());

        name = name.trim();
        if (name.startsWith("-")) name = name.substring(1);
        if (name.endsWith("-")) name = name.substring(0, name.length() - 1);

        if (name.isBlank()) {
            name = TestDataGenerator.getTimeStamp();
        }
        return name;
    }

    static String sanitizeFileName(String value) {
        if (value == null) return "Report";
        String sanitized = value.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        while (sanitized.endsWith(".") || sanitized.endsWith(" ")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }
        return sanitized.isBlank() ? "Report" : sanitized;
    }

    private static String resolveAllureBinaryPath() {
        String allurePath = System.getProperty("user.home") + File.separator + ".m2" + File.separator + "repository"
                + File.separator + "allure-Ellithium";
        File allureDirectory = new File(allurePath);
        File allureBinaryDirectory;
        if (allureDirectory.exists()) {
            Logger.info(Colors.GREEN + "Allure folder exists at: " + allurePath + Colors.RESET);
            File[] subDirs = allureDirectory.listFiles(File::isDirectory);
            if (subDirs != null && subDirs.length > 0) {
                allureBinaryDirectory = new File(subDirs[0], "bin");
                if (!allureBinaryDirectory.exists()) {
                    Logger.info(Colors.RED + "Binary directory not found in the expected location.");
                    return null;
                }
                Logger.info(Colors.GREEN + "Found Allure binary directory: " + allureBinaryDirectory.getAbsolutePath()
                        + Colors.RESET);
                return allureBinaryDirectory.getAbsolutePath() + File.separator;
            } else {
                Logger.info(Colors.RED + "No subdirectories found in the Allure directory." + Colors.RESET);
                return null;
            }
        } else {
            Logger.info(Colors.RED + "Allure folder not found. Extracting from JAR..." + Colors.RESET);
            File jarFile = StartUpLoader.findJarFile();
            if (!jarFile.exists()) {
                Logger.info(Colors.RED + "Ellithium JAR file not found" + Colors.RESET);
                return null;
            }
            try {
                extractAllureFolderFromJar(jarFile, allureDirectory);
                String allureVersion = ConfigContext.getAllureVersion();
                allureBinaryDirectory = new File(allureDirectory, "-" + allureVersion + File.separator + "bin");
            } catch (IOException e) {
                Logger.info(Colors.RED + "Failed to extract Allure folder from JAR: " + Colors.RESET);
                Logger.logException(e);
                return null;
            }
        }
        return allureBinaryDirectory.getAbsolutePath() + File.separator;
    }

    public static void deleteAllureResultsDir() {
        String folderOfThisRun = System.getProperty("allure.results.directory");
        if (folderOfThisRun != null && !folderOfThisRun.isBlank()) {
            return; // this run writes elsewhere, so the results in the usual folder belong to another run
        }
        String allurePropertiesFilePath = ConfigContext.getAllureFilePath();
        String resultsPath = getDataFromProperties(allurePropertiesFilePath, "allure.results.directory");
        if (resultsPath == null) return;
        File allureResultsFolder = new File(resultsPath);
        if (allureResultsFolder.exists()) {
            try {
                File[] files = allureResultsFolder.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (file.isDirectory()) {
                            deleteDirectory(file);
                        } else {
                            Files.deleteIfExists(file.toPath());
                        }
                    }
                }
            } catch (IOException e) {
                Logger.logException(e);
            }
        }
    }

    /**
     * Deletes what Allure wrote in this Java process until now. Maven lets TestNG go through the tests before the real run,
     * and Allure takes every one of them for passed. Files of other processes and earlier runs stay.
     */
    public static void deleteRehearsalResults() {
        File[] files = AllureEnvironmentManager.resolveAllureResultsDirectory().listFiles();
        if (files == null) return;
        long start = ManagementFactory.getRuntimeMXBean().getStartTime();
        String ofThisProcess = "\"" + ManagementFactory.getRuntimeMXBean().getName() + "."; // in the label "thread"
        Set<String> deleted = new HashSet<>();
        for (File file : files) {
            if (file.getName().endsWith("-result.json") && file.lastModified() >= start - 1000
                    && read(file).contains(ofThisProcess) && file.delete()) {
                deleted.add(file.getName().substring(0, file.getName().length() - "-result.json".length()));
            }
        }
        for (File file : files) { // a container names the tests in it
            if (file.getName().endsWith("-container.json") && file.lastModified() >= start - 1000 && !deleted.isEmpty()) {
                String text = read(file);
                if (deleted.stream().anyMatch(text::contains) && !file.delete()) {
                    Logger.warn("Could not delete the Allure file " + file.getName());
                }
            }
        }
    }

    private static String read(File file) {
        try {
            return Files.readString(file.toPath());
        } catch (IOException e) {
            return "";
        }
    }

    public static void extractAllureFolderFromJar(File jarFile, File targetDirectory) throws IOException {
        if (!targetDirectory.exists()) {
            Files.createDirectory(targetDirectory.toPath());
        }
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.getName().startsWith("allure")) {
                    File targetFile = new File(targetDirectory, entry.getName().substring("allure".length()));
                    if (entry.isDirectory()) {
                        targetFile.mkdirs();
                    } else {
                        Files.copy(jar.getInputStream(entry), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        if (entry.getName().endsWith("allure") || entry.getName().endsWith("allure.bat")) {
                            targetFile.setExecutable(true);
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.err.println(e.getMessage());
        }
    }

    public static void addEnvironmentDetailsToReport() {
        String resultsPath = new File(AllureEnvironmentManager.resolveAllureResultsDirectory(), "environment.properties").getPath();
        PropertyHelper.setDataToProperties(resultsPath, "OS", System.getProperty("os.name"));
        PropertyHelper.setDataToProperties(resultsPath, "OS Version", System.getProperty("os.version"));
        PropertyHelper.setDataToProperties(resultsPath, "Architecture", System.getProperty("os.arch"));
        PropertyHelper.setDataToProperties(resultsPath, "Java Version", System.getProperty("java.version"));
        PropertyHelper.setDataToProperties(resultsPath, "User", System.getProperty("user.name"));
        PropertyHelper.setDataToProperties(resultsPath, "Machine Name", getHostName());
        PropertyHelper.setDataToProperties(resultsPath, "Maven Version", executeCommandWithOutput("mvn -v"));
    }

    private static String getHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "Unknown";
        }
    }
}