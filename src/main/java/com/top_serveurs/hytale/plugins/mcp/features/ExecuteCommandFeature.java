package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandManager;
import com.hypixel.hytale.server.core.command.system.CommandSender;
import com.hypixel.hytale.server.core.console.ConsoleSender;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Executes a server command as the console sender and captures the messages it emits, so callers
 * see the command output instead of just an "executed" acknowledgement.
 */
public class ExecuteCommandFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private static final long TIMEOUT_SECONDS = 30L;

    private final HytaleLogger logger;

    public ExecuteCommandFeature(HytaleLogger logger, McpConfig config) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "execute_command";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
            "execute_command",
            "Executes a server command as the console sender and returns its output lines.",
            "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            Map.of(
                "command", McpToolSchema.stringProperty("Command to execute (leading slash optional)"),
                "world", McpToolSchema.stringProperty("Optional world UUID; defaults to the first loaded world")
            ),
            List.of("command")
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, McpAuthManager.AuthLevel authLevel) {
        try {
            Object commandArg = call.getArguments().get("command");
            if (commandArg == null) {
                return McpToolResponse.error("Command is required");
            }
            String command = commandArg.toString();
            if (command.isEmpty()) {
                return McpToolResponse.error("Command is required");
            }
            if (command.startsWith("/")) {
                command = command.substring(1);
            }

            World world = resolveWorld(call);
            if (world == null) {
                return McpToolResponse.error("No world available to execute command");
            }

            CapturingCommandSender sender = new CapturingCommandSender();
            final String finalCommand = command;
            final World targetWorld = world;
            CompletableFuture<McpToolResponse> future = new CompletableFuture<>();

            world.execute(() -> {
                try {
                    CommandManager commandManager = HytaleServer.get().getCommandManager();
                    logger.atInfo().log("[EXECUTE_COMMAND] Executing: " + finalCommand);
                    CompletableFuture<Void> done = commandManager.handleCommand(sender, finalCommand);
                    if (done == null) {
                        done = CompletableFuture.completedFuture(null);
                    }
                    done.whenComplete((ignored, error) -> {
                        // Read the captured output one tick later so commands that deferred work
                        // onto the world thread have a chance to emit their messages.
                        targetWorld.execute(() -> {
                            if (future.isDone()) {
                                return;
                            }
                            future.complete(successResponse(finalCommand, sender, error));
                        });
                    });
                } catch (Throwable t) {
                    logger.atSevere().withCause(t).log("[EXECUTE_COMMAND] Exception");
                    future.complete(McpToolResponse.error("Command execution failed: " + t.getMessage()));
                }
            });

            try {
                return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                return successResponse(finalCommand + " (timed out after " + TIMEOUT_SECONDS + "s; command may still be running)", sender, null);
            }
        } catch (Exception e) {
            logger.atSevere().withCause(e).log("Error executing command");
            return McpToolResponse.error("Failed to execute command: " + e.getMessage());
        }
    }

    private static McpToolResponse successResponse(String command, CapturingCommandSender sender, Throwable error) {
        JsonObject response = new JsonObject();
        response.addProperty("command", command);
        response.addProperty("status", error == null ? "executed" : "failed");
        if (error != null) {
            response.addProperty("error", String.valueOf(error.getMessage()));
        }
        JsonArray output = new JsonArray();
        for (String line : sender.getMessages()) {
            output.add(line);
        }
        response.add("output", output);
        return McpToolResponse.success(GSON.toJson(response));
    }

    private World resolveWorld(McpToolCall call) {
        Object worldArg = call.getArguments().get("world");
        return WorldAccess.resolveWorld(worldArg == null ? null : worldArg.toString());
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

    /**
     * A console-equivalent command sender that records every message it receives while still
     * forwarding them to the real console.
     */
    private static final class CapturingCommandSender implements CommandSender {

        private final List<String> messages = new CopyOnWriteArrayList<>();

        List<String> getMessages() {
            return this.messages;
        }

        @Override
        public void sendMessage(Message message) {
            if (message == null) {
                return;
            }
            String text;
            try {
                text = message.getRawText();
            } catch (Throwable t) {
                text = String.valueOf(message);
            }
            this.messages.add(text == null ? "" : text);
            try {
                ConsoleSender.INSTANCE.sendMessage(message);
            } catch (Throwable ignored) {
                // Console is best effort only.
            }
        }

        @Override
        public String getUsername() {
            return "MCP";
        }

        @Override
        public UUID getUuid() {
            return new UUID(0L, 0L);
        }

        @Override
        public boolean hasPermission(String permission) {
            return true;
        }

        @Override
        public boolean hasPermission(String permission, boolean defaultValue) {
            return true;
        }
    }
}
