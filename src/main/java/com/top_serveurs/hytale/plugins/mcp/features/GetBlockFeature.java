package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.hypixel.hytale.logger.HytaleLogger;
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
 * Reads the block type, rotation and fluid cell at world coordinates.
 */
public class GetBlockFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private final HytaleLogger logger;

    public GetBlockFeature(HytaleLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "get_block";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
            "get_block",
            "Reads the block type, rotation index and fluid (id/level) at world coordinates.",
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
                "world", McpToolSchema.stringProperty("World UUID or name (default: first loaded world)")
            ),
            java.util.List.of("x", "y", "z")
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, McpAuthManager.AuthLevel authLevel) {
        int x = getArgumentAsInt(call, "x");
        int y = getArgumentAsInt(call, "y");
        int z = getArgumentAsInt(call, "z");
        if (x == Integer.MIN_VALUE || y == Integer.MIN_VALUE || z == Integer.MIN_VALUE) {
            return McpToolResponse.error("x, y and z are required integers");
        }

        String worldUuidStr = getArgumentAsString(call, "world");
        World world = WorldAccess.resolveWorld(worldUuidStr);
        if (world == null) {
            return McpToolResponse.error("World not found: " + worldUuidStr);
        }

        CompletableFuture<McpToolResponse> future = new CompletableFuture<>();
        world.execute(() -> WorldAccess.ensureLoaded(world, x, y, z)
            .orTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .whenComplete((loaded, loadError) -> world.execute(() -> {
            try {
                WorldAccess.BlockInfo block = WorldAccess.getBlock(world, x, y, z);
                WorldAccess.FluidInfo fluid = WorldAccess.getFluid(world, x, y, z);

                JsonObject json = new JsonObject();
                json.addProperty("x", x);
                json.addProperty("y", y);
                json.addProperty("z", z);
                json.addProperty("loaded", block != null);
                json.addProperty("hasFluid", fluid != null && fluid.fluidNumericId() != 0);
                if (block != null) {
                    json.addProperty("air", block.blockNumericId() == 0);
                    if (block.blockNumericId() != 0) {
                        json.addProperty("blockType", block.blockId());
                    }
                    json.addProperty("blockId", block.blockId());
                    json.addProperty("blockNumericId", block.blockNumericId());
                    json.addProperty("rotationIndex", block.rotationIndex());
                }
                if (fluid != null) {
                    json.addProperty("fluidId", fluid.fluidId());
                    if (fluid.fluidNumericId() != 0) {
                        json.addProperty("fluidType", fluid.fluidId());
                    }
                    json.addProperty("fluidNumericId", fluid.fluidNumericId());
                    json.addProperty("fluidLevel", fluid.level());
                }

                future.complete(McpToolResponse.success(GSON.toJson(json)));
            } catch (Throwable t) {
                logger.atSevere().withCause(t).log("[GET_BLOCK] Exception");
                future.complete(McpToolResponse.error(t.toString()));
            }
        })));

        return future.join();
    }

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canGetBlock();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canGetBlock();
        }
        return false;
    }

    private int getArgumentAsInt(McpToolCall call, String key) {
        try {
            Object value = call.getArguments().get(key);
            if (value == null) {
                return Integer.MIN_VALUE;
            }
            if (value instanceof Number) {
                return ((Number) value).intValue();
            }
            return Integer.parseInt(value.toString());
        } catch (Exception e) {
            return Integer.MIN_VALUE;
        }
    }

    private String getArgumentAsString(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        return value != null ? value.toString() : null;
    }
}
