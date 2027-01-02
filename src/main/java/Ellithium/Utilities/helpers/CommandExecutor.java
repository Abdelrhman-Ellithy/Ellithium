package Ellithium.Utilities.helpers;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import Ellithium.config.Internal.OperatingSystem;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helper class to execute OS commands and interact with the system.
 */
public class CommandExecutor {

    /**
     * Executes a command synchronously.
     * @param command the command to execute.
     */
    public static void executeCommand(String command) {
        if (command == null || command.isBlank()) {
            Reporter.log("Cannot execute null or blank command", LogLevel.WARN);
            return;
        }
        Reporter.log("Attempting to execute command: " + command, LogLevel.INFO_GREEN);
        try {
            ProcessBuilder builder = getProcessBuilder(sanitizeCommand(command));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = captureProcessOutput(process);
            int exitCode = process.waitFor();
            logCommandResult(command, exitCode, output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Reporter.log("Command execution error: " + e.getMessage(), LogLevel.ERROR);
        } catch (IOException e) {
            Reporter.log("Command execution error: " + e.getMessage(), LogLevel.ERROR);
        }
    }

    /**
     * Executes a command synchronously with explicit arguments to avoid shell quoting issues.
     * @param commandList list of command arguments.
     * @return exit code of the process.
     */
    public static int executeCommand(List<String> commandList) {
        return executeCommand(commandList, 0, TimeUnit.MILLISECONDS);
    }

    /**
     * Executes a command synchronously with explicit arguments and a maximum timeout.
     * @param commandList list of command arguments.
     * @param timeout maximum duration to wait.
     * @param unit time unit for timeout.
     * @return exit code of the process, or -1 on failure/timeout.
     */
    public static int executeCommand(List<String> commandList, long timeout, TimeUnit unit) {
        if (commandList == null || commandList.isEmpty()) {
            Reporter.log("Cannot execute null or empty command list", LogLevel.WARN);
            return -1;
        }
        String cmdStr = String.join(" ", commandList);
        Reporter.log("Attempting to execute command: " + cmdStr, LogLevel.INFO_GREEN);
        try {
            ProcessBuilder builder = new ProcessBuilder(commandList);
            builder.redirectErrorStream(true);
            CommandResult result = waitForCommand(builder.start(), timeout, unit);
            if (result.timedOut()) {
                Reporter.log("Command timed out after " + timeout + " " + unit + ": " + cmdStr, LogLevel.ERROR);
                return -1;
            }
            logCommandResult(cmdStr, result.exitCode(), result.output());
            return result.exitCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Reporter.log("Command execution error: " + e.getMessage(), LogLevel.ERROR);
            return -1;
        } catch (IOException e) {
            Reporter.log("Command execution error: " + e.getMessage(), LogLevel.ERROR);
            return -1;
        }
    }

    private record CommandResult(int exitCode, String output, boolean timedOut) {
    }

    /**
     * Waits for the command while another thread reads its output, so that the time limit also ends a command that is
     * still writing. Without a limit it waits as long as the command runs.
     */
    private static CommandResult waitForCommand(Process process, long timeout, TimeUnit unit)
            throws IOException, InterruptedException {
        if (timeout <= 0 || unit == null) {
            String output = captureProcessOutput(process);
            return new CommandResult(process.waitFor(), output, false);
        }
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        StringBuffer output = new StringBuffer();
        Thread reader = Thread.ofPlatform().daemon().name("command-output").start(() -> {
            try {
                readOutput(process, output);
            } catch (IOException e) {
                // the output closes when the command is stopped
            }
        });
        try {
            if (!process.waitFor(timeout, unit)) {
                destroyWithChildren(process);
                return new CommandResult(-1, output.toString(), true);
            }
            // A program that the command left running can keep the output open. The command itself has ended.
            reader.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            return new CommandResult(process.exitValue(), output.toString(), false);
        } catch (InterruptedException e) {
            destroyWithChildren(process);
            throw e;
        }
    }

    /** The command usually runs inside a shell, and stopping only the shell leaves the command running. */
    private static void destroyWithChildren(Process process) {
        List<ProcessHandle> children = process.descendants().toList();
        process.destroyForcibly();
        children.forEach(ProcessHandle::destroyForcibly);
    }

    private static String captureProcessOutput(Process process) throws IOException {
        StringBuffer output = new StringBuffer();
        readOutput(process, output);
        return output.toString();
    }

    private static void readOutput(Process process, StringBuffer output) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append(System.lineSeparator());
            }
        }
    }

    private static void logCommandResult(String command, int exitCode, String output) {
        if (exitCode == 0) {
            Reporter.log("Command executed successfully. Exit code: " + exitCode, LogLevel.INFO_GREEN);
        } else {
            Reporter.log("Command failed. Exit code: " + exitCode, LogLevel.ERROR);
            Reporter.log("Output: " + output, LogLevel.DEBUG);
        }
    }
    /**
     * Executes a command asynchronously and returns the running process.
     * @param command the command to execute.
     * @return the Process object, or null if execution fails.
     */
    public static Process executeCommandNonBlocking(String command) {
        if (command == null || command.isBlank()) {
            Reporter.log("Cannot execute null or blank command in non-blocking mode", LogLevel.WARN);
            return null;
        }
        Reporter.log("Attempting to execute command in non-blocking mode: ", LogLevel.INFO_GREEN, command);
        try {
            ProcessBuilder builder = getProcessBuilder(sanitizeCommand(command));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            Reporter.log("Non-blocking command executed: ", LogLevel.INFO_GREEN, command);
            return process;  // Return the running process
        } catch (IOException e) {
            Reporter.log("Failed to execute non-blocking command: ", LogLevel.ERROR, command);
            return null;
        }
    }

    /**
     * Opens a file using the default application.
     * @param filePath the file path.
     */
    public static void openFile(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            Reporter.log("Cannot open null or blank file path", LogLevel.WARN);
            return;
        }
        try {
            File file = new File(filePath);
            if (!GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()
                    && Desktop.getDesktop().isSupported(Desktop.Action.OPEN) && file.exists()) {
                Desktop.getDesktop().open(file);
                Reporter.log("Successfully opened file: ", LogLevel.INFO_GREEN, filePath);
            } else {
                executeOSSpecificOpen(filePath);
            }
        } catch (Exception e) {
            try {
                executeOSSpecificOpen(filePath);
            } catch (Exception ex) {
                Reporter.log("Failed to open file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, ex.getMessage());
            }
        }
    }

    /**
     * Executes an OS-specific open command.
     * @param filePath the file to open.
     * @throws IOException if command execution fails.
     */
    private static void executeOSSpecificOpen(String filePath) throws IOException {
        String[] command;
        if (OperatingSystem.IS_WINDOWS) {
            command = new String[]{"cmd", "/c", "start", "", filePath};
        } else if (OperatingSystem.IS_MAC) {
            command = new String[]{"open", filePath};
        } else if (OperatingSystem.IS_LINUX) {
            command = new String[]{"xdg-open", filePath};
        } else {
            throw new UnsupportedOperationException("Unsupported operating system");
        }
        new ProcessBuilder(command).start();
    }

    /**
     * Retrieves basic system information.
     * @return String containing system info.
     */
    public static String getSystemInfo() {
        StringBuilder info = new StringBuilder();
        info.append("OS: ").append(System.getProperty("os.name")).append(System.lineSeparator());
        info.append("OS Version: ").append(System.getProperty("os.version")).append(System.lineSeparator());
        info.append("Architecture: ").append(System.getProperty("os.arch")).append(System.lineSeparator());
        info.append("Java Version: ").append(System.getProperty("java.version")).append(System.lineSeparator());
        info.append("User Name: ").append(System.getProperty("user.name")).append(System.lineSeparator());
        info.append("User Home: ").append(System.getProperty("user.home")).append(System.lineSeparator());
        return info.toString();
    }

    /**
     * Lists the running processes.
     * @return List of process descriptions.
     */
    public static List<String> listProcesses() {
        List<String> processes = new ArrayList<>();
        try {
            String[] command;
            if (OperatingSystem.IS_WINDOWS) {
                command = new String[]{"tasklist"};
            } else {
                command = new String[]{"ps", "aux"};
            }
            Process process = new ProcessBuilder(command).start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    processes.add(line);
                }
            }
        } catch (IOException e) {
            Reporter.log("Failed to list processes: ", LogLevel.ERROR, e.getMessage());
        }
        return processes;
    }

    /**
     * Kills a process given its process id.
     * @param processId the process identifier.
     */
    public static void killProcess(String processId) {
        if (processId == null || processId.isBlank()) {
            Reporter.log("Cannot kill process with null or blank process ID", LogLevel.WARN);
            return;
        }
        try {
            String[] command;
            if (OperatingSystem.IS_WINDOWS) {
                command = new String[]{"taskkill", "/F", "/PID", processId.trim()};
            } else {
                command = new String[]{"kill", "-9", processId.trim()};
            }
            Process process = new ProcessBuilder(command).start();
            process.waitFor();
            Reporter.log("Successfully killed process: ", LogLevel.INFO_GREEN, processId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Reporter.log("Failed to kill process: ", LogLevel.ERROR, processId);
        } catch (IOException e) {
            Reporter.log("Failed to kill process: ", LogLevel.ERROR, processId);
        }
    }

    /**
     * Creates a directory at the specified path.
     * @param path the directory path.
     */
    public static void createDirectory(String path) {
        if (path == null || path.isBlank()) return;
        try {
            Files.createDirectories(Paths.get(path));
            Reporter.log("Successfully created directory: ", LogLevel.INFO_GREEN, path);
        } catch (IOException e) {
            Reporter.log("Failed to create directory: ", LogLevel.ERROR, path);
        }
    }

    /**
     * Deletes a directory at the specified path.
     * @param path the directory path.
     */
    public static void deleteDirectory(String path) {
        if (path == null || path.isBlank()) return;
        Path dirPath = Paths.get(path);
        if (!Files.exists(dirPath)) return;
        try {
            Files.walk(dirPath)
                    .sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
            Reporter.log("Successfully deleted directory: ", LogLevel.INFO_GREEN, path);
        } catch (IOException e) {
            Reporter.log("Failed to delete directory: ", LogLevel.ERROR, path);
        }
    }

    /**
     * Copies a file from source to target.
     * @param sourcePath the source file path.
     * @param targetPath the target file path.
     */
    public static void copyFile(String sourcePath, String targetPath) {
        if (sourcePath == null || targetPath == null) {
            Reporter.log("Source or target path is null", LogLevel.ERROR);
            return;
        }
        try {
            Path target = Paths.get(targetPath);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.copy(Paths.get(sourcePath), target, StandardCopyOption.REPLACE_EXISTING);
            Reporter.log("Successfully copied file: ", LogLevel.INFO_GREEN, sourcePath + " to " + targetPath);
        } catch (IOException e) {
            Reporter.log("Failed to copy file: ", LogLevel.ERROR, sourcePath);
        }
    }

    /**
     * Executes a command and returns its output.
     * @param command the command to execute.
     * @return output from the command execution.
     */
    public static String executeCommandWithOutput(String command) {
        return executeCommandWithOutput(command, 0, TimeUnit.MILLISECONDS);
    }

    /**
     * Executes a command with timeout and returns its output.
     * @param command the command to execute.
     * @param timeout maximum duration to wait.
     * @param unit time unit for timeout.
     * @return output from the command execution, or null on error.
     */
    public static String executeCommandWithOutput(String command, long timeout, TimeUnit unit) {
        if (command == null || command.isBlank()) {
            Reporter.log("Cannot execute null or blank command with output", LogLevel.WARN);
            return null;
        }
        try {
            ProcessBuilder builder = getProcessBuilder(sanitizeCommand(command));
            builder.redirectErrorStream(true);
            CommandResult result = waitForCommand(builder.start(), timeout, unit);
            if (result.timedOut()) {
                Reporter.log("Command timed out after " + timeout + " " + unit + ": " + command, LogLevel.ERROR);
                return null;
            }
            return result.output();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Reporter.log("Failed to execute command with output: ", LogLevel.ERROR, command);
            return null;
        } catch (IOException e) {
            Reporter.log("Failed to execute command with output: ", LogLevel.ERROR, command);
            return null;
        }
    }
    
    public static void executeScript(String scriptPath) {
        if (scriptPath == null || scriptPath.isBlank()) {
            Reporter.log("Cannot execute null or blank script path", LogLevel.WARN);
            return;
        }
        try {
            String[] command = buildScriptCommand(scriptPath);
            Process process = new ProcessBuilder(command).start();
            process.waitFor();
            Reporter.log("Successfully executed script: ", LogLevel.INFO_GREEN, scriptPath);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Reporter.log("Failed to execute script: ", LogLevel.ERROR, scriptPath);
        } catch (IOException e) {
            Reporter.log("Failed to execute script: ", LogLevel.ERROR, scriptPath);
        }
    }
    
    private static String[] buildScriptCommand(String scriptPath) {
        if (OperatingSystem.IS_WINDOWS) {
            if (scriptPath.endsWith(".bat") || scriptPath.endsWith(".cmd")) {
                return new String[]{"cmd", "/c", scriptPath};
            } else if (scriptPath.endsWith(".ps1")) {
                return new String[]{"powershell", "-File", scriptPath};
            } else {
                throw new IllegalArgumentException("Unsupported script type");
            }
        } else {
            return new String[]{"/bin/bash", scriptPath};
        }
    }

    /**
     * Retrieves the current environment variables.
     * @return Map of environment variables.
     */
    public static Map<String, String> getEnvironmentVariables() {
        return new HashMap<>(System.getenv());
    }

    /**
     * Sets or updates an environment variable.
     * @param key variable name.
     * @param value variable value.
     */
    public static void setEnvironmentVariable(String key, String value) {
        try {
            if (OperatingSystem.IS_WINDOWS) {
                executeCommand("setx " + key + " " + value);
            } else {
                executeCommand("export " + key + "=" + value);
            }
            Reporter.log("Successfully set environment variable: ", LogLevel.INFO_GREEN, key);
        } catch (Exception e) {
            Reporter.log("Failed to set environment variable: ", LogLevel.ERROR, key);
        }
    }

    /**
     * Checks if a process with the given name is running.
     * @param processName the process name.
     * @return true if running; otherwise false.
     */
    public static boolean isProcessRunning(String processName) {
        if (processName == null || processName.isBlank()) {
            return false;
        }
        try {
            String command;
            if (OperatingSystem.IS_WINDOWS) {
                command = "tasklist /FI \"IMAGENAME eq " + processName.trim() + "\"";
            } else {
                command = "pgrep " + processName.trim();
            }
            String output = executeCommandWithOutput(command);
            return output != null && output.contains(processName.trim());
        } catch (Exception e) {
            Reporter.log("Failed to check process status: ", LogLevel.ERROR, processName);
            return false;
        }
    }

    /**
     * Returns a configured ProcessBuilder for command execution.
     * @param command the command arguments.
     * @return ProcessBuilder instance.
     */
    private static ProcessBuilder getProcessBuilder(String[] command) {
        List<String> commandList = new ArrayList<>();
        if (OperatingSystem.IS_WINDOWS) {
            commandList.add("cmd.exe");
            commandList.add("/c");
            Collections.addAll(commandList, command);
        } else {
            Collections.addAll(commandList, command);
        }
        return new ProcessBuilder(commandList);
    }

    /**
     * Sanitizes a command string into an array of command arguments.
     * @param command the input command string.
     * @return an array of command components.
     */
    static String[] sanitizeCommand(String command) {
        if (command == null || command.isBlank()) {
            return new String[0];
        }
        List<String> tokens = new ArrayList<>();
        Pattern pattern = Pattern.compile("\"([^\"]*)\"|(\\S+)");
        Matcher matcher = pattern.matcher(command);
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                tokens.add(matcher.group(1));
            } else {
                tokens.add(matcher.group(2));
            }
        }
        return tokens.toArray(new String[0]);
    }
}