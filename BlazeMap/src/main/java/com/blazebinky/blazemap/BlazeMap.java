package com.blazebinky.blazemap;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class BlazeMap implements ModInitializer {
    public static final String MOD_ID = "blazemap";

    // Each vanilla MapItem.update call advances one of 16 vertical scan columns.
    // Eight calls per tick means a complete pass over one scan patch takes two ticks.
    private static final int UPDATES_PER_TICK = 8;
    private static final int SCAN_PHASES = 16;
    private static final long AUTO_REFRESH_DELAY_TICKS = 6000L;

    private static final Map<UUID, FillTask> TASKS = new HashMap<>();
    private static final Map<UUID, Long> NEXT_AUTO_REFRESH = new HashMap<>();
    private static final Set<UUID> AUTO_DISABLED = new HashSet<>();
    private static long serverTicks = 0L;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerCommands(dispatcher, "mapfill");
            registerCommands(dispatcher, "blazemap");
        });

        ServerTickEvents.END_SERVER_TICK.register(BlazeMap::onServerTick);
    }

    private static void registerCommands(
            CommandDispatcher<CommandSourceStack> dispatcher,
            String root
    ) {
        dispatcher.register(Commands.literal(root)
            .executes(context -> startFromCommand(context.getSource()))
            .then(Commands.literal("refresh")
                .executes(context -> startFromCommand(context.getSource())))
            .then(Commands.literal("status")
                .executes(context -> showStatus(context.getSource())))
            .then(Commands.literal("cancel")
                .executes(context -> cancelTask(context.getSource())))
            .then(Commands.literal("on")
                .executes(context -> setAutomatic(context.getSource(), true)))
            .then(Commands.literal("off")
                .executes(context -> setAutomatic(context.getSource(), false)))
            .then(Commands.literal("toggle")
                .executes(context -> toggleAutomatic(context.getSource()))));
    }

    private static int startFromCommand(CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        return startTask(player, true);
    }

    private static int startTask(ServerPlayer player, boolean manual) {
        ItemStack held = player.getMainHandItem();

        if (!(held.getItem() instanceof MapItem mapItem)) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: Hold a filled map in your main hand first."
            ));
            return 0;
        }

        ServerLevel level = (ServerLevel) player.level();
        MapItemSavedData data = MapItem.getSavedData(held, level);

        if (data == null) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: I couldn't find the saved data for this map."
            ));
            return 0;
        }

        if (data.locked) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: This map is locked with glass, so it will not be changed."
            ));
            return 0;
        }

        if (!data.dimension.equals(level.dimension())) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: This map belongs to a different dimension."
            ));
            return 0;
        }

        int blocksPerPixel = 1 << data.scale;
        int radius = 128 / blocksPerPixel;
        if (level.dimensionType().hasCeiling()) {
            radius /= 2;
        }

        // The vanilla renderer scans a circle around the fake player position.
        // A 2x2 or larger grid of overlapping circles prevents the uncovered
        // corners that caused the previous version's isolated "dot" patches.
        int patchesPerSide = Math.max(
            1,
            (int) Math.ceil(128.0 / (radius * Math.sqrt(2.0)))
        );

        FillTask task = new FillTask(
            player.getUUID(),
            level,
            mapItem,
            data,
            blocksPerPixel,
            patchesPerSide,
            manual
        );

        TASKS.put(player.getUUID(), task);
        player.sendSystemMessage(Component.literal(
            "BlazeMap: Started smooth map scan (" + patchesPerSide + " x "
                + patchesPerSide + " overlapping scan areas)."
        ));
        return 1;
    }

    private static int setAutomatic(CommandSourceStack source, boolean enabled)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        UUID id = player.getUUID();

        if (enabled) {
            AUTO_DISABLED.remove(id);
            NEXT_AUTO_REFRESH.put(id, serverTicks);
            player.sendSystemMessage(Component.literal(
                "BlazeMap: Automatic map scanning is ON."
            ));
        } else {
            AUTO_DISABLED.add(id);
            FillTask task = TASKS.get(id);
            if (task != null && !task.manual) {
                TASKS.remove(id);
                player.sendSystemMessage(Component.literal(
                    "BlazeMap: Automatic scanning is OFF. The current automatic scan was stopped."
                ));
            } else {
                player.sendSystemMessage(Component.literal(
                    "BlazeMap: Automatic map scanning is OFF. Manual /mapfill refresh still works."
                ));
            }
        }
        return 1;
    }

    private static int toggleAutomatic(CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        return setAutomatic(source, AUTO_DISABLED.contains(player.getUUID()));
    }

    private static int showStatus(CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        UUID id = player.getUUID();
        FillTask task = TASKS.get(id);
        boolean automatic = !AUTO_DISABLED.contains(id);

        if (task == null) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: No scan is running. Automatic scanning is "
                    + (automatic ? "ON" : "OFF") + "."
            ));
            return 1;
        }

        int total = task.totalUpdates();
        int done = task.updatesDone;
        int percent = total == 0 ? 100 : done * 100 / total;

        player.sendSystemMessage(Component.literal(
            "BlazeMap: " + done + " / " + total + " scan lines (" + percent
                + "%). Automatic scanning is " + (automatic ? "ON" : "OFF") + "."
        ));
        return 1;
    }

    private static int cancelTask(CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        FillTask removed = TASKS.remove(player.getUUID());

        if (removed == null) {
            player.sendSystemMessage(Component.literal("BlazeMap: There is no scan to cancel."));
            return 0;
        }

        NEXT_AUTO_REFRESH.put(player.getUUID(), serverTicks + AUTO_REFRESH_DELAY_TICKS);
        player.sendSystemMessage(Component.literal("BlazeMap: Scan cancelled."));
        return 1;
    }

    private static void onServerTick(MinecraftServer server) {
        serverTicks++;

        // Automatically start a scan when an unlocked map is held in the main hand.
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            if (AUTO_DISABLED.contains(id)
                    || TASKS.containsKey(id)
                    || serverTicks < NEXT_AUTO_REFRESH.getOrDefault(id, 0L)) {
                continue;
            }

            ItemStack held = player.getMainHandItem();
            if (!(held.getItem() instanceof MapItem)) {
                continue;
            }

            MapItemSavedData data = MapItem.getSavedData(held, (ServerLevel) player.level());
            if (data != null && !data.locked
                    && data.dimension.equals(player.level().dimension())) {
                startTask(player, false);
            }
        }

        Iterator<Map.Entry<UUID, FillTask>> iterator = TASKS.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, FillTask> entry = iterator.next();
            UUID playerId = entry.getKey();
            FillTask task = entry.getValue();
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);

            if (player == null || player.level() != task.level) {
                iterator.remove();
                continue;
            }

            if (AUTO_DISABLED.contains(playerId) && !task.manual) {
                iterator.remove();
                continue;
            }

            // If the player switches to a glass-locked map, respect the lock
            // and abandon the active automatic scan.
            ItemStack currentlyHeld = player.getMainHandItem();
            if (currentlyHeld.getItem() instanceof MapItem) {
                MapItemSavedData currentlyHeldData = MapItem.getSavedData(currentlyHeld, task.level);
                if (currentlyHeldData != null && currentlyHeldData.locked) {
                    iterator.remove();
                    NEXT_AUTO_REFRESH.put(playerId, serverTicks + AUTO_REFRESH_DELAY_TICKS);
                    player.sendSystemMessage(Component.literal(
                        "BlazeMap: Detected a glass-locked map. Stopped scanning."
                    ));
                    continue;
                }
            }

            if (task.data.locked || task.isComplete()) {
                iterator.remove();
                NEXT_AUTO_REFRESH.put(playerId, serverTicks + AUTO_REFRESH_DELAY_TICKS);
                player.sendSystemMessage(Component.literal("BlazeMap: Map scan complete!"));
                continue;
            }

            scanSomeLines(task, player, UPDATES_PER_TICK);

            if (task.isComplete()) {
                iterator.remove();
                NEXT_AUTO_REFRESH.put(playerId, serverTicks + AUTO_REFRESH_DELAY_TICKS);
                player.sendSystemMessage(Component.literal("BlazeMap: Map scan complete!"));
            }
        }
    }

    private static void scanSomeLines(FillTask task, ServerPlayer player, int updateBudget) {
        int patchIndex = task.updatesDone / SCAN_PHASES;
        int phaseInPatch = task.updatesDone % SCAN_PHASES;
        int patchX = patchIndex % task.patchesPerSide;
        int patchZ = patchIndex / task.patchesPerSide;

        // Serpentine ordering keeps the scan moving across the map instead of
        // jumping back to the left edge after every patch row.
        if ((patchZ & 1) != 0) {
            patchX = task.patchesPerSide - 1 - patchX;
        }

        int targetPixelX = patchCenter(patchX, task.patchesPerSide);
        int targetPixelZ = patchCenter(patchZ, task.patchesPerSide);

        // Invert vanilla's world-to-map-pixel transform:
        // pixel = floor((world - center) / blocksPerPixel) + 64.
        int sampleX = task.data.centerX
            + (targetPixelX - 64) * task.blocksPerPixel;
        int sampleZ = task.data.centerZ
            + (targetPixelZ - 64) * task.blocksPerPixel;

        double oldX = player.getX();
        double oldY = player.getY();
        double oldZ = player.getZ();

        try {
            player.setPos(sampleX + 0.5, oldY, sampleZ + 0.5);

            // Load the patch's central chunk once, then let vanilla's map renderer
            // access the neighboring chunks needed by the actual scan columns.
            task.level.getChunkAt(new BlockPos(
                sampleX, task.level.getMinY(), sampleZ
            ));

            int callsThisPatch = Math.min(updateBudget, SCAN_PHASES - phaseInPatch);
            for (int i = 0; i < callsThisPatch; i++) {
                task.mapItem.update(task.level, player, task.data);
                task.updatesDone++;
            }
        } finally {
            player.setPos(oldX, oldY, oldZ);
        }
    }

    private static int patchCenter(int index, int count) {
        // Evenly spaced pixel centers keep the circle patches overlapping.
        return Math.max(0, Math.min(127,
            (int) Math.floor((index + 0.5) * 128.0 / count)
        ));
    }

    private static final class FillTask {
        private final UUID playerId;
        private final ServerLevel level;
        private final MapItem mapItem;
        private final MapItemSavedData data;
        private final int blocksPerPixel;
        private final int patchesPerSide;
        private final boolean manual;
        private int updatesDone;

        private FillTask(
                UUID playerId,
                ServerLevel level,
                MapItem mapItem,
                MapItemSavedData data,
                int blocksPerPixel,
                int patchesPerSide,
                boolean manual
        ) {
            this.playerId = playerId;
            this.level = level;
            this.mapItem = mapItem;
            this.data = data;
            this.blocksPerPixel = blocksPerPixel;
            this.patchesPerSide = patchesPerSide;
            this.manual = manual;
            this.updatesDone = 0;
        }

        private int totalUpdates() {
            return patchesPerSide * patchesPerSide * SCAN_PHASES;
        }

        private boolean isComplete() {
            return updatesDone >= totalUpdates();
        }
    }
}
