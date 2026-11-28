package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.ShutdownReason;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;

import java.io.File;
import java.nio.file.Files;
import java.util.Map;

/**
 * Schedules a graceful server restart. Optionally relaunches the server after shutdown.
 *
 * <p>The relaunch command is resolved with the following fallbacks:</p>
 * <ol>
 *   <li>{@code .server-launch.json} written by the dev helper {@code tools/serve.ps1} - reproduces
 *       the exact original command line.</li>
 *   <li>The current process' own command line ({@code ProcessHandle}, or reconstructed from
 *       {@code sun.java.command} plus {@code java.class.path}).</li>
 *   <li>{@code gradlew runServer} from the project directory, when a Gradle wrapper is found.</li>
 * </ol>
 *
 * <p>The relaunch is performed by a small cmd script (written to {@code logs/mcp-relaunch.cmd})
 * that waits until this server process has fully exited and then starts the resolved command.
 * Waiting for the PID matters: the server holds ports (game port, and the JDWP port when hot swap
 * is active) that must be released first.</p>
 *
 * <p>Note: a raw relaunch does not run Gradle's {@code prepareRunServer} staging again; that is
 * fine for hot-swap driven development, but after changing mod dependencies or assets, restart
 * with {@code gradlew runServer} instead.</p>
 */
public class RestartServerFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private static final File LAUNCH_FILE = new File(".server-launch.json");
    private static final int MAX_WAIT_ITERATIONS = 180;

    private final HytaleLogger logger;

    public RestartServerFeature(HytaleLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "restart_server";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
            "restart_server",
            "Gracefully restarts the server: schedules a shutdown and optionally relaunches the server.",
            "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            Map.of(
                "delaySeconds", McpToolSchema.integerProperty("Seconds to wait before shutting down (default 4)"),
                "relaunch", McpToolSchema.booleanProperty("Relaunch the server process after shutdown (default true)")
            ),
            java.util.List.of()
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, McpAuthManager.AuthLevel authLevel) {
        int delaySeconds = getArgumentAsInt(call, "delaySeconds", 4);
        boolean relaunch = getArgumentAsBoolean(call, "relaunch", true);

        JsonObject response = new JsonObject();
        response.addProperty("scheduled", true);
        response.addProperty("delaySeconds", delaySeconds);
        response.addProperty("relaunch", relaunch);

        if (relaunch) {
            try {
                RelaunchPlan plan = buildRelaunchPlan();
                File script = startRelaunch(plan);
                response.addProperty("relaunchMethod", plan.method());
                response.addProperty("relaunchScript", script.getAbsolutePath());
                response.addProperty("relaunchCommand", plan.command());
            } catch (Throwable t) {
                logger.atSevere().withCause(t).log("[RESTART] Relaunch scheduling failed");
                response.addProperty("relaunchError", String.valueOf(t));
            }
        }

        response.addProperty("note",
            "This MCP endpoint dies with the server process; reconnect after the server is back.");

        Thread shutdownThread = new Thread(() -> {
            try {
                Thread.sleep(Math.max(1, delaySeconds) * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            logger.atInfo().log("[RESTART] Shutting down server for restart");
            HytaleServer.get().shutdownServer(ShutdownReason.SHUTDOWN);
        }, "mcp-restart");
        shutdownThread.setDaemon(true);
        shutdownThread.start();

        return McpToolResponse.success(GSON.toJson(response));
    }

    private record RelaunchPlan(String method, String command, File workingDirectory) {
    }

    private RelaunchPlan buildRelaunchPlan() {
        File workingDirectory = new File(System.getProperty("user.dir"));

        if (LAUNCH_FILE.isFile()) {
            try {
                JsonObject launch = GSON.fromJson(Files.readString(LAUNCH_FILE.toPath()), JsonObject.class);
                if (launch != null && launch.has("commandLine")) {
                    String commandLine = launch.get("commandLine").getAsString();
                    File directory = launch.has("workingDirectory")
                        ? new File(launch.get("workingDirectory").getAsString())
                        : workingDirectory;
                    if (commandLine != null && !commandLine.isBlank() && directory.isDirectory()) {
                        return new RelaunchPlan("launch-file", commandLine, directory);
                    }
                }
            } catch (Throwable t) {
                logger.atWarning().withCause(t).log("[RESTART] Could not read " + LAUNCH_FILE);
            }
        }

        ProcessHandle.Info info = ProcessHandle.current().info();
        String commandLine = info.commandLine().orElse(null);
        if (commandLine == null || commandLine.isBlank()) {
            String executable = info.command().orElse(null);
            String[] arguments = info.arguments().orElse(new String[0]);
            if (executable != null && arguments.length > 0) {
                StringBuilder sb = new StringBuilder(quote(executable));
                for (String argument : arguments) {
                    sb.append(' ').append(quote(argument));
                }
                commandLine = sb.toString();
            }
        }
        if (commandLine == null || commandLine.isBlank()) {
            commandLine = reconstructFromSystemProperties();
        }
        if (commandLine != null && !commandLine.isBlank()) {
            return new RelaunchPlan("process-command", commandLine, workingDirectory);
        }

        File projectRoot = workingDirectory.getParentFile();
        while (projectRoot != null) {
            File gradlew = new File(projectRoot, "gradlew.bat");
            if (gradlew.isFile()) {
                String command = "cd /d " + quote(projectRoot.getAbsolutePath())
                    + " & " + quote(gradlew.getAbsolutePath()) + " runServer";
                return new RelaunchPlan("gradle-wrapper", command, projectRoot);
            }
            projectRoot = projectRoot.getParentFile();
        }

        throw new IllegalStateException(
            "Cannot determine a relaunch command (no launch file, no process command line, no gradlew found)");
    }

    private static String reconstructFromSystemProperties() {
        String sunJavaCommand = System.getProperty("sun.java.command");
        if (sunJavaCommand == null || sunJavaCommand.isBlank()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        String javaHome = System.getProperty("java.home");
        sb.append('"').append(javaHome).append(File.separator).append("bin").append(File.separator).append("java.exe").append('"');
        for (String vmArgument : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            sb.append(' ').append(vmArgument);
        }
        String classPath = System.getProperty("java.class.path");
        if (classPath != null && !classPath.isBlank()) {
            sb.append(" -cp ").append('"').append(classPath).append('"');
        }
        sb.append(' ').append(sunJavaCommand);
        return sb.toString();
    }

    private File startRelaunch(RelaunchPlan plan) throws Exception {
        File logDir = new File(plan.workingDirectory(), "logs");
        if (!logDir.exists() && !logDir.mkdirs()) {
            throw new IllegalStateException("Cannot create log directory: " + logDir);
        }

        long pid = ProcessHandle.current().pid();
        String script = "@echo off\r\n"
            + "setlocal\r\n"
            + "set /a tries=0\r\n"
            + ":waitloop\r\n"
            + "tasklist /FI \"PID eq " + pid + "\" /NH 2>nul | find \"" + pid + "\" >nul\r\n"
            + "if errorlevel 1 goto ready\r\n"
            + "set /a tries+=1\r\n"
            + "if %tries% geq " + MAX_WAIT_ITERATIONS + " goto ready\r\n"
            + "ping -n 2 127.0.0.1 >nul\r\n"
            + "goto waitloop\r\n"
            + ":ready\r\n"
            + "ping -n 4 127.0.0.1 >nul\r\n"
            + plan.command() + "\r\n";

        File scriptFile = new File(logDir, "mcp-relaunch.cmd");
        Files.writeString(scriptFile.toPath(), script);

        File logFile = new File(logDir, "mcp-relaunch-console.log");
        ProcessBuilder processBuilder = new ProcessBuilder("cmd.exe", "/c", scriptFile.getAbsolutePath());
        processBuilder.directory(plan.workingDirectory());
        processBuilder.redirectErrorStream(true);
        processBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
        processBuilder.start();

        logger.atInfo().log("[RESTART] Relaunch scheduled via %s (waiting for PID %d to exit)", plan.method(), pid);
        return scriptFile;
    }

    private static String quote(String value) {
        if (value == null || value.isEmpty()) {
            return "\"\"";
        }
        if (value.indexOf(' ') < 0 && value.indexOf('\t') < 0 && value.indexOf('"') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\\\"") + '"';
    }

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canExecuteCommand();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canExecuteCommand();
        }
        return false;
    }

    private int getArgumentAsInt(McpToolCall call, String key, int fallback) {
        try {
            Object value = call.getArguments().get(key);
            if (value == null) {
                return fallback;
            }
            if (value instanceof Number) {
                return ((Number) value).intValue();
            }
            return Integer.parseInt(value.toString());
        } catch (Exception e) {
            return fallback;
        }
    }

    private boolean getArgumentAsBoolean(McpToolCall call, String key, boolean fallback) {
        Object value = call.getArguments().get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return Boolean.parseBoolean(value.toString());
    }
}
