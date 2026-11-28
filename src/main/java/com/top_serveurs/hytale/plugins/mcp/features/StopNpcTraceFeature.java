package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager.AuthLevel;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;

/** Stops the active trace and reports how many samples it collected. */
public class StopNpcTraceFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private final NpcTraceState trace;

    public StopNpcTraceFeature(NpcTraceState trace) {
        this.trace = trace;
    }

    @Override
    public String getName() {
        return "stop_npc_trace";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
                "stop_npc_trace",
                "Stops the currently running NPC trace started by start_npc_trace and closes its file. "
                        + "No-op (returns tracing:false, wasRunning:false) if nothing is currently running.",
                "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.emptyObjectSchema();
    }

    @Override
    public McpToolResponse execute(McpToolCall call, AuthLevel authLevel) {
        NpcTraceState.Result result = trace.stop();
        JsonObject response = new JsonObject();
        response.addProperty("tracing", false);
        response.addProperty("wasRunning", result != null);
        if (result != null) {
            response.addProperty("file", result.file());
            response.addProperty("sampleCount", result.sampleCount());
            response.addProperty("missCount", result.missCount());
        }
        return McpToolResponse.success(GSON.toJson(response));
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
}
