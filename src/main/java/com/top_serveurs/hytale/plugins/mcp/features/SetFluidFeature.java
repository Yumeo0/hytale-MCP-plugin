package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.asset.type.fluid.Fluid;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Writes a fluid cell (for example water) at world coordinates and marks it ticking so the
 * fluid ticker spreads it. Handy for building precise water test rigs.
 */
public class SetFluidFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private final HytaleLogger logger;

    public SetFluidFeature(HytaleLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "set_fluid";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
            "set_fluid",
            "Sets a fluid cell at world coordinates (default Water level 8) and marks it ticking.",
            "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            Map.of(
                "x", McpToolSchema.integerProperty("X coordinate"),
                "y", McpToolSchema.integerProperty("Y coordinate"),
                "z", McpToolSchema.integerProperty("Z coordinate"),
                "world", McpToolSchema.stringProperty("World UUID or name (default: first loaded world)"),
                "fluid", McpToolSchema.stringProperty("Fluid asset id (default Water)"),
                "level", McpToolSchema.integerProperty("Fluid level 0-8 (default 8 = full)"),
                "ticking", McpToolSchema.booleanProperty("Mark the cell ticking so the fluid spreads (default true)")
            ),
            java.util.List.of("x", "y", "z")
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, McpAuthManager.AuthLevel authLevel) {
        int x = getArgumentAsInt(call, "x", Integer.MIN_VALUE);
        int y = getArgumentAsInt(call, "y", Integer.MIN_VALUE);
        int z = getArgumentAsInt(call, "z", Integer.MIN_VALUE);
        if (x == Integer.MIN_VALUE || y == Integer.MIN_VALUE || z == Integer.MIN_VALUE) {
            return McpToolResponse.error("x, y and z are required integers");
        }

        String worldUuidStr = getArgumentAsString(call, "world");
        World world = WorldAccess.resolveWorld(worldUuidStr);
        if (world == null) {
            return McpToolResponse.error("World not found: " + worldUuidStr);
        }

        String fluidName = getArgumentAsString(call, "fluid");
        if (fluidName == null || fluidName.isEmpty()) {
            fluidName = "Water";
        }
        boolean clearing = "EMPTY".equalsIgnoreCase(fluidName);
        if (!clearing && Fluid.getAssetMap().getAsset(fluidName) == null) {
            return McpToolResponse.error("Unknown fluid: " + fluidName + " (use EMPTY to clear a cell)");
        }
        int level = getArgumentAsInt(call, "level", 8);
        boolean ticking = getArgumentAsBoolean(call, "ticking", true);

        final String finalFluidName = fluidName;
        final int finalLevel = level;
        final boolean finalTicking = ticking;
        CompletableFuture<McpToolResponse> future = new CompletableFuture<>();

        world.execute(() -> WorldAccess.ensureLoaded(world, x, y, z)
            .orTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .whenComplete((loaded, loadError) -> world.execute(() -> {
            try {
                WorldAccess.FluidInfo before = WorldAccess.getFluid(world, x, y, z);
                boolean changed = WorldAccess.setFluid(world, x, y, z, finalFluidName, finalLevel, finalTicking);
                WorldAccess.FluidInfo after = WorldAccess.getFluid(world, x, y, z);

                JsonObject json = new JsonObject();
                json.addProperty("x", x);
                json.addProperty("y", y);
                json.addProperty("z", z);
                json.addProperty("changed", changed);
                json.addProperty("ticking", finalTicking);
                if (before != null) {
                    json.addProperty("fluidBefore", before.fluidId());
                    json.addProperty("levelBefore", before.level());
                }
                if (after != null) {
                    json.addProperty("fluidAfter", after.fluidId());
                    json.addProperty("levelAfter", after.level());
                }

                future.complete(McpToolResponse.success(GSON.toJson(json)));
            } catch (Throwable t) {
                logger.atSevere().withCause(t).log("[SET_FLUID] Exception");
                future.complete(McpToolResponse.error(t.toString()));
            }
        })));

        return future.join();
    }

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canSetBlock();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canSetBlock();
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

    private String getArgumentAsString(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        return value != null ? value.toString() : null;
    }
}
