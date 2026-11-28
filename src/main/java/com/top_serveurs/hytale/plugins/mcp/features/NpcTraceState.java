package com.top_serveurs.hytale.plugins.mcp.features;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.role.support.FlagsComponent;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class NpcTraceState {
    private final Path directory;
    private final HytaleLogger logger;
    private Trace active;

    public NpcTraceState(Path directory, HytaleLogger logger) {
        this.directory = directory;
        this.logger = logger;
    }

    synchronized String start(World world, Ref<EntityStore> entity, String npcTypeId, long intervalMs) throws IOException {
        if (active != null) {
            throw new IllegalStateException("A trace is already running. Call stop_npc_trace first.");
        }
        Files.createDirectories(directory);
        String safeType = (npcTypeId == null ? "unknown" : npcTypeId).replaceAll("[^a-zA-Z0-9_-]", "_");
        Path file = Files.createTempFile(directory, "npc-" + safeType + "-", ".csv");
        BufferedWriter writer = Files.newBufferedWriter(file);
        try {
            writer.write("elapsedMs,x,y,z,yaw,flag0,flag1,flag2,flag3");
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            writer.close();
            throw e;
        }
        Trace trace = new Trace(file, writer);
        active = trace;
        trace.scheduler.scheduleWithFixedDelay(() -> {
            if (world.isAlive() && trace.samplePending.compareAndSet(false, true)) {
                world.execute(() -> sample(trace, entity));
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        return file.toString();
    }

    private synchronized void sample(Trace trace, Ref<EntityStore> entity) {
        try {
            if (active != trace) {
                return;
            }
            TransformComponent transform = entity.isValid()
                ? entity.getStore().getComponent(entity, TransformComponent.getComponentType()) : null;
            if (transform == null) {
                trace.misses++;
                return;
            }
            FlagsComponent flags = entity.getStore().getComponent(entity, FlagsComponent.getComponentType());
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - trace.startNanos);
            var position = transform.getPosition();
            trace.writer.write(elapsed + "," + position.x() + "," + position.y() + "," + position.z() + ","
                + transform.getRotation().yaw());
            for (int i = 0; i < 4; i++) {
                trace.writer.write("," + (flags != null && flags.isFlagSet(i)));
            }
            trace.writer.newLine();
            trace.samples++;
        } catch (IOException e) {
            logger.atWarning().withCause(e).log("Could not write NPC trace");
            stop();
        } finally {
            trace.samplePending.set(false);
        }
    }

    public synchronized Result stop() {
        Trace trace = active;
        if (trace == null) {
            return null;
        }
        active = null;
        trace.scheduler.shutdownNow();
        try {
            trace.writer.close();
        } catch (IOException e) {
            logger.atWarning().withCause(e).log("Could not close NPC trace");
        }
        return new Result(trace.file.toString(), trace.samples, trace.misses);
    }

    public record Result(String file, int sampleCount, int missCount) {
    }

    private static final class Trace {
        private final Path file;
        private final BufferedWriter writer;
        private final long startNanos = System.nanoTime();
        private final AtomicBoolean samplePending = new AtomicBoolean();
        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("mcp-npc-trace").factory());
        private int samples;
        private int misses;

        private Trace(Path file, BufferedWriter writer) {
            this.file = file;
            this.writer = writer;
        }
    }
}
