package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager.AuthLevel;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess;
import org.joml.Vector3d;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Starts sampling the position, yaw and role flags of a selected NPC. */
public class StartNpcTraceFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private static final double DEFAULT_RADIUS = 10.0;
    private static final long DEFAULT_INTERVAL_MS = 200;
    private final HytaleLogger logger;
    private final NpcTraceState trace;

    public StartNpcTraceFeature(HytaleLogger logger, NpcTraceState trace) {
        this.logger = logger;
        this.trace = trace;
    }

    @Override
    public String getName() {
        return "start_npc_trace";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
                "start_npc_trace",
                "Samples the position, yaw, and role flags of the nearest matching NPC and records them "
                        + "in a CSV file until stop_npc_trace is called. One trace can run at a time.",
                "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            java.util.Map.of(
                "world", McpToolSchema.stringProperty("World UUID"),
                "player", McpToolSchema.stringProperty("Player name or UUID to search near. Required if x/y/z are omitted."),
                "x", McpToolSchema.stringProperty("Explicit X coordinate to search near. Required together with y/z if player is omitted."),
                "y", McpToolSchema.stringProperty("Explicit Y coordinate."),
                "z", McpToolSchema.stringProperty("Explicit Z coordinate."),
                "radius", McpToolSchema.stringProperty("Search radius in blocks for selecting the NPC at the start. Defaults to " + DEFAULT_RADIUS + "."),
                "npcTypeId", McpToolSchema.stringProperty("If set, only trace an NPC whose role/type id matches this exactly (case-insensitive)."),
                "intervalMs", McpToolSchema.integerProperty("Sampling interval in milliseconds. Defaults to " + DEFAULT_INTERVAL_MS + ".")
            ),
            java.util.List.of("world")
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, AuthLevel authLevel) {
        String worldUuidStr = getArgumentAsString(call, "world");
        String playerIdentifier = getArgumentAsString(call, "player");
        Double explicitX = getArgumentAsDouble(call, "x");
        Double explicitY = getArgumentAsDouble(call, "y");
        Double explicitZ = getArgumentAsDouble(call, "z");
        double radius = getArgumentAsDoubleOrDefault(call, "radius", DEFAULT_RADIUS);
        String npcTypeIdFilter = getArgumentAsString(call, "npcTypeId");
        long intervalMs = (long) getArgumentAsDoubleOrDefault(call, "intervalMs", DEFAULT_INTERVAL_MS);
        if (intervalMs < 1) {
            return McpToolResponse.error("intervalMs must be positive");
        }

        if (worldUuidStr == null) {
            return McpToolResponse.error("world UUID is required");
        }

        boolean hasExplicitPosition = explicitX != null && explicitY != null && explicitZ != null;
        if (!hasExplicitPosition && playerIdentifier == null) {
            return McpToolResponse.error("Either player, or all of x/y/z, must be provided");
        }

        UUID worldUuid;
        try {
            worldUuid = UUID.fromString(worldUuidStr);
        } catch (IllegalArgumentException e) {
            return McpToolResponse.error("Invalid world UUID");
        }

        World world = Universe.get().getWorld(worldUuid);
        if (world == null) {
            return McpToolResponse.error("World not found: " + worldUuidStr);
        }

        CompletableFuture<McpToolResponse> future = new CompletableFuture<>();

        world.execute(() -> {
            try {
                Vector3d searchCenter;

                if (hasExplicitPosition) {
                    searchCenter = new Vector3d(explicitX, explicitY, explicitZ);
                } else {
                    PlayerRef player = WorldAccess.findPlayer(world, playerIdentifier);
                    if (player == null) {
                        future.complete(McpToolResponse.error("Player not found: " + playerIdentifier));
                        return;
                    }
                    searchCenter = player.getTransform().getPosition();
                }

                NearestResult nearest = findNearest(world, searchCenter, radius, npcTypeIdFilter);
                if (nearest == null) {
                    future.complete(McpToolResponse.error("No NPC found within " + radius + " blocks of the search position"));
                    return;
                }

                String file = trace.start(world, nearest.entity(), nearest.npcTypeId(), intervalMs);
                JsonObject response = new JsonObject();
                response.addProperty("tracing", true);
                response.addProperty("npcTypeId", nearest.npcTypeId());
                response.addProperty("file", file);
                response.addProperty("intervalMs", intervalMs);

                future.complete(McpToolResponse.success(GSON.toJson(response)));
            } catch (Throwable t) {
                logger.atSevere().withCause(t).log("[START_NPC_TRACE] Exception");
                future.complete(McpToolResponse.error("Failed to start NPC trace: " + t.getMessage()));
            }
        });

        return future.join();
    }

    private static NearestResult findNearest(World world, Vector3d searchCenter, double radius, String npcTypeIdFilter) {
        Store<EntityStore> store = world.getEntityStore().getStore();

        NearestResult[] holder = new NearestResult[1];
        double[] nearestDistanceHolder = { Double.MAX_VALUE };

        store.forEachChunk(NPCComponent.getComponentType(), (ArchetypeChunk<EntityStore> chunk, CommandBuffer<EntityStore> cmdBuffer) -> {
            for (int i = 0; i < chunk.size(); i++) {
                TransformComponent transform = chunk.getComponent(i, TransformComponent.getComponentType());
                if (transform == null) continue;
                double distance = transform.getPosition().distance(searchCenter);
                if (distance <= radius && distance < nearestDistanceHolder[0]) {
                    NPCComponent npc = chunk.getComponent(i, NPCComponent.getComponentType());
                    String npcTypeId = npc != null ? npc.getNPCTypeId() : "unknown";
                    if (npcTypeIdFilter != null && !npcTypeIdFilter.equalsIgnoreCase(npcTypeId)) continue;
                    holder[0] = new NearestResult(chunk.getReferenceTo(i), npcTypeId);
                    nearestDistanceHolder[0] = distance;
                }
            }
        });

        return holder[0];
    }

    private record NearestResult(Ref<EntityStore> entity, String npcTypeId) {
    }

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canNpcTrace();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canNpcTrace();
        }
        return false;
    }

    private String getArgumentAsString(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        return value != null ? value.toString() : null;
    }

    private Double getArgumentAsDouble(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        if (value == null) return null;
        try {
            return Double.parseDouble(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private double getArgumentAsDoubleOrDefault(McpToolCall call, String key, double defaultValue) {
        Double value = getArgumentAsDouble(call, key);
        return value != null ? value : defaultValue;
    }
}
