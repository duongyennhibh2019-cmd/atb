package com.autofarmbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AutoFarmBot - Fabric client mod cho Minecraft 1.21.11 (Yarn mappings).
 *
 * 1. Auto-Eat: tu dong an khi thanh doi thap.
 * 2. Auto-AH: go /ah <ten>, click vat pham dau tien va xac nhan mua.
 * 3. Auto-Order: go /order va rut do ve tui.
 * 4. Auto-Build: doc file .litematic, xay tung tang, phat block du truoc khi len tang.
 *
 * Phim tat (doi duoc trong Options > Controls > AutoFarmBot): O, P, I, B.
 */
public class AutoFarmBotMod implements ClientModInitializer {

    private static boolean autoEatEnabled = true;
    private static boolean autoAhEnabled = true;
    private static boolean autoOrderEnabled = true;
    private static boolean autoBuildEnabled = true;

    private static KeyBinding toggleEatKey;
    private static KeyBinding toggleAhKey;
    private static KeyBinding toggleOrderKey;
    private static KeyBinding toggleBuildKey;

    // 1.21.9+: category la object, khong con la String
    private static final KeyBinding.Category CATEGORY =
            KeyBinding.Category.create(Identifier.of("autofarmbot", "main"));

    private int actionCooldown = 0;
    private int buildCooldown = 0;
    private boolean isEating = false;
    private int previousSlot = -1;

    private final Map<BlockPos, Block> schematicBlocks = new LinkedHashMap<>();
    private final Set<BlockPos> scaffoldBlocksPlaced = new HashSet<>();
    private BlockPos schematicOrigin = null;
    private int minLayerY = 0;
    private int maxLayerY = 0;
    private int currentLayerY = 0;
    private boolean schematicLoaded = false;

    private final Map<Item, String> ahItemQueries = new HashMap<>();
    private final Map<Item, Integer> minItemThresholds = new HashMap<>();
    private Item currentBuyingItem = null;

    private enum BotState {
        IDLE,
        WAITING_AH_GUI,
        WAITING_AH_CONFIRM,
        WAITING_ORDER_GUI
    }

    private BotState currentState = BotState.IDLE;
    private int stateTimeout = 0;

    @Override
    public void onInitializeClient() {
        setupItemConfigs();

        toggleEatKey = register("key.autofarmbot.toggle_eat", GLFW.GLFW_KEY_O);
        toggleAhKey = register("key.autofarmbot.toggle_ah", GLFW.GLFW_KEY_P);
        toggleOrderKey = register("key.autofarmbot.toggle_order", GLFW.GLFW_KEY_I);
        toggleBuildKey = register("key.autofarmbot.toggle_build", GLFW.GLFW_KEY_B);

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private static KeyBinding register(String translationKey, int keyCode) {
        return KeyBindingHelper.registerKeyBinding(
                new KeyBinding(translationKey, InputUtil.Type.KEYSYM, keyCode, CATEGORY));
    }

    private void setupItemConfigs() {
        addWanted(Items.OBSIDIAN, "obsidian", 32);
        addWanted(Items.COBBLESTONE, "cobblestone", 32);
        addWanted(Items.ACTIVATOR_RAIL, "activator rail", 16);
        addWanted(Items.OBSERVER, "observer", 16);
        addWanted(Items.OAK_FENCE, "oak fence", 16);
        addWanted(Items.OAK_SIGN, "oak sign", 8);
    }

    private void addWanted(Item item, String query, int min) {
        ahItemQueries.put(item, query);
        minItemThresholds.put(item, min);
    }

    // ------------------------------------------------------------------ TICK

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            return;
        }

        try {
            handleKeybindings(client);

            if (autoEatEnabled) {
                handleAutoEat(client);
            } else if (isEating) {
                stopEating(client);
            }

            if (isEating) {
                return;
            }

            if (actionCooldown > 0) {
                actionCooldown--;
                return;
            }

            if (currentState != BotState.IDLE) {
                stateTimeout++;
                if (stateTimeout > 60) {
                    currentState = BotState.IDLE;
                    currentBuyingItem = null;
                    stateTimeout = 0;
                    if (client.currentScreen != null) {
                        client.player.closeHandledScreen();
                    }
                }
            }

            if (client.currentScreen instanceof HandledScreen<?> handledScreen) {
                handleOpenGui(client, handledScreen);
                return;
            }

            if (currentState == BotState.IDLE) {
                if (autoAhEnabled && checkAndBuyMissingItems(client)) {
                    actionCooldown = 40;
                    return;
                }

                if (autoOrderEnabled && hasEmptySlot(client)) {
                    sendCommand(client, "order");
                    currentState = BotState.WAITING_ORDER_GUI;
                    stateTimeout = 0;
                    actionCooldown = 300;
                    return;
                }

                if (autoBuildEnabled) {
                    handleAutoBuild(client);
                } else {
                    client.options.forwardKey.setPressed(false);
                }
            }
        } catch (Exception e) {
            client.player.sendMessage(Text.literal("§c[AutoFarmBot] Lỗi: " + e.getMessage()), false);
            currentState = BotState.IDLE;
            actionCooldown = 60;
        }
    }

    private void handleKeybindings(MinecraftClient client) {
        while (toggleEatKey.wasPressed()) {
            autoEatEnabled = !autoEatEnabled;
            sendStatus(client, "Auto-Eat", autoEatEnabled);
        }
        while (toggleAhKey.wasPressed()) {
            autoAhEnabled = !autoAhEnabled;
            sendStatus(client, "Auto-AH Buy", autoAhEnabled);
        }
        while (toggleOrderKey.wasPressed()) {
            autoOrderEnabled = !autoOrderEnabled;
            sendStatus(client, "Auto-Order Claim", autoOrderEnabled);
        }
        while (toggleBuildKey.wasPressed()) {
            autoBuildEnabled = !autoBuildEnabled;
            if (autoBuildEnabled && !schematicLoaded) {
                loadFirstSchematic(client);
            }
            sendStatus(client, "Auto-Build (Litematica)", autoBuildEnabled);
        }
    }

    // -------------------------------------------------------------- AUTO-EAT

    private static final int EAT_BELOW_FOOD_LEVEL = 14;

    private void handleAutoEat(MinecraftClient client) {
        int food = client.player.getHungerManager().getFoodLevel();

        if (isEating) {
            ItemStack held = client.player.getMainHandStack();
            boolean stillFood = held.contains(DataComponentTypes.FOOD);
            if (food >= 20 || !stillFood) {
                stopEating(client);
            } else {
                client.options.useKey.setPressed(true);
            }
            return;
        }

        if (food > EAT_BELOW_FOOD_LEVEL || client.currentScreen != null) {
            return;
        }

        int slot = findFoodInHotbar(client);
        if (slot == -1) {
            return;
        }

        previousSlot = client.player.getInventory().getSelectedSlot();
        client.player.getInventory().setSelectedSlot(slot);
        client.options.forwardKey.setPressed(false);
        client.options.useKey.setPressed(true);
        isEating = true;
    }

    private void stopEating(MinecraftClient client) {
        client.options.useKey.setPressed(false);
        if (previousSlot != -1) {
            client.player.getInventory().setSelectedSlot(previousSlot);
            previousSlot = -1;
        }
        isEating = false;
    }

    private int findFoodInHotbar(MinecraftClient client) {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = client.player.getInventory().getStack(i);
            if (!stack.isEmpty() && stack.contains(DataComponentTypes.FOOD)) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------ AUTO-BUILD

    private void handleAutoBuild(MinecraftClient client) {
        if (buildCooldown > 0) {
            buildCooldown--;
            return;
        }

        client.options.forwardKey.setPressed(false);

        if (!schematicLoaded) {
            loadFirstSchematic(client);
            buildCooldown = 60;
            return;
        }

        if (schematicBlocks.isEmpty() || schematicOrigin == null) {
            return;
        }

        if (currentLayerY > maxLayerY) {
            client.player.sendMessage(Text.literal("§a[AutoBuild] Đã hoàn thành toàn bộ bản vẽ Litematica!"), true);
            autoBuildEnabled = false;
            return;
        }

        BlockPos targetPlace = null;
        Block targetBlock = null;
        BlockPos targetBreak = null;

        for (Map.Entry<BlockPos, Block> entry : schematicBlocks.entrySet()) {
            BlockPos worldPos = schematicOrigin.add(entry.getKey());
            if (worldPos.getY() != schematicOrigin.getY() + currentLayerY) {
                continue;
            }

            Block expectedBlock = entry.getValue();
            BlockState actualState = client.world.getBlockState(worldPos);
            Block actualBlock = actualState.getBlock();

            if (expectedBlock == Blocks.AIR) {
                if (!actualState.isAir()) {
                    targetBreak = worldPos;
                    break;
                }
            } else if (actualState.isAir() || actualState.isReplaceable()) {
                targetPlace = worldPos;
                targetBlock = expectedBlock;
                break;
            } else if (actualBlock != expectedBlock) {
                targetBreak = worldPos;
                break;
            }
        }

        if (targetBreak != null) {
            if (client.player.getEyePos().distanceTo(Vec3d.ofCenter(targetBreak)) > 4.5) {
                moveAndScaffoldToward(client, targetBreak);
            } else {
                executeBreakBlock(client, targetBreak);
            }
            return;
        }

        if (targetPlace != null) {
            double dist = client.player.getEyePos().distanceTo(Vec3d.ofCenter(targetPlace));
            if (dist > 4.5) {
                moveAndScaffoldToward(client, targetPlace);
                return;
            }
            executePlaceBlock(client, targetPlace, targetBlock);
            return;
        }

        BlockPos leftoverScaffold = findLeftoverScaffoldInLayer(client, schematicOrigin.getY() + currentLayerY);
        if (leftoverScaffold != null) {
            executeBreakBlock(client, leftoverScaffold);
            return;
        }

        currentLayerY++;
        client.player.sendMessage(Text.literal("§b[AutoBuild] §fXong tầng! Chuyển sang tầng Y = §e"
                + (schematicOrigin.getY() + currentLayerY)), true);
        buildCooldown = 10;
    }

    private void loadFirstSchematic(MinecraftClient client) {
        try {
            File schemDir = new File(client.runDirectory, "schematics");
            if (!schemDir.isDirectory()) {
                return;
            }

            File[] files = schemDir.listFiles((dir, name) -> name.toLowerCase().endsWith(".litematic"));
            if (files == null || files.length == 0) {
                return;
            }

            File schemFile = files[0];
            try (FileInputStream fis = new FileInputStream(schemFile)) {
                NbtCompound root = NbtIo.readCompressed(fis, NbtSizeTracker.ofUnlimitedBytes());
                parseLitematicNbt(root);
            }

            schematicOrigin = client.player.getBlockPos().add(2, 0, 2);
            schematicLoaded = !schematicBlocks.isEmpty();

            if (schematicLoaded) {
                client.player.sendMessage(Text.literal("§a[AutoBuild] Đã nạp bản vẽ: §f" + schemFile.getName()
                        + " §7(" + schematicBlocks.size() + " blocks)"), false);
            }
        } catch (Exception e) {
            client.player.sendMessage(Text.literal("§c[AutoBuild] Không đọc được file .litematic: " + e.getMessage()), false);
        }
    }

    /**
     * Giai ma Palette + BlockStates (bit-packed, co the vat qua ranh gioi long) cua Litematica.
     * Tu 1.21.5 cac getter NBT tra ve Optional, nen dung bien the "OrEmpty" / co gia tri mac dinh.
     */
    private void parseLitematicNbt(NbtCompound root) {
        schematicBlocks.clear();
        scaffoldBlocksPlaced.clear();
        minLayerY = Integer.MAX_VALUE;
        maxLayerY = Integer.MIN_VALUE;

        if (!root.contains("Regions")) {
            return;
        }
        NbtCompound regions = root.getCompoundOrEmpty("Regions");

        for (String regionName : regions.getKeys()) {
            NbtCompound region = regions.getCompoundOrEmpty(regionName);
            NbtCompound size = region.getCompoundOrEmpty("Size");
            int sx = Math.abs(size.getInt("x", 0));
            int sy = Math.abs(size.getInt("y", 0));
            int sz = Math.abs(size.getInt("z", 0));

            NbtList paletteList = region.getListOrEmpty("BlockStatePalette");
            List<Block> palette = new ArrayList<>();
            for (int i = 0; i < paletteList.size(); i++) {
                String blockName = paletteList.getCompoundOrEmpty(i).getString("Name", "minecraft:air");
                Identifier id = Identifier.tryParse(blockName);
                Block block = id != null ? Registries.BLOCK.get(id) : Blocks.AIR;
                palette.add(block);
            }
            if (palette.isEmpty()) {
                continue;
            }

            long[] blockStates = region.getLongArray("BlockStates").orElse(new long[0]);
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
            long mask = (1L << bits) - 1L;
            long totalVolume = (long) sx * sy * sz;

            for (int index = 0; index < totalVolume; index++) {
                long startOffset = (long) index * bits;
                int startArrIdx = (int) (startOffset >> 6);
                int endArrIdx = (int) (((long) (index + 1) * bits - 1) >> 6);
                int startBitOffset = (int) (startOffset & 63);

                if (startArrIdx >= blockStates.length) {
                    break;
                }

                long val;
                if (startArrIdx == endArrIdx || endArrIdx >= blockStates.length) {
                    val = (blockStates[startArrIdx] >>> startBitOffset) & mask;
                } else {
                    int endBitOffset = 64 - startBitOffset;
                    val = ((blockStates[startArrIdx] >>> startBitOffset)
                            | (blockStates[endArrIdx] << endBitOffset)) & mask;
                }

                int y = index / (sx * sz);
                int z = (index % (sx * sz)) / sx;
                int x = index % sx;

                Block block = (val >= 0 && val < palette.size()) ? palette.get((int) val) : Blocks.AIR;
                schematicBlocks.put(new BlockPos(x, y, z), block);

                if (y < minLayerY) minLayerY = y;
                if (y > maxLayerY) maxLayerY = y;
            }
        }
        currentLayerY = (minLayerY == Integer.MAX_VALUE) ? 0 : minLayerY;
    }

    private void lookAt(MinecraftClient client, Vec3d target) {
        Vec3d eyes = client.player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horizontalDist = Math.sqrt(dx * dx + dz * dz);

        float targetYaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float targetPitch = (float) (-(MathHelper.atan2(dy, horizontalDist) * (180.0 / Math.PI)));

        client.player.setYaw(targetYaw);
        client.player.setPitch(MathHelper.clamp(targetPitch, -90.0f, 90.0f));
    }

    /**
     * Dat block: phai click vao mot mat cua block lien ke dang ton tai (khong the click vao o khong khi).
     * Neu o dich la block thay the duoc (co, nuoc...) thi click thang vao no.
     */
    private boolean placeBlockAt(MinecraftClient client, BlockPos pos) {
        BlockState state = client.world.getBlockState(pos);
        if (!state.isAir() && state.isReplaceable()) {
            lookAt(client, Vec3d.ofCenter(pos));
            BlockHitResult direct = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
            client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, direct);
            client.player.swingHand(Hand.MAIN_HAND);
            return true;
        }

        for (Direction dir : Direction.values()) {
            BlockPos neighbor = pos.offset(dir);
            BlockState neighborState = client.world.getBlockState(neighbor);
            if (neighborState.isAir() || neighborState.isReplaceable()) {
                continue;
            }
            Direction face = dir.getOpposite();
            Vec3d hitVec = Vec3d.ofCenter(neighbor).add(
                    face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
            lookAt(client, hitVec);
            BlockHitResult hit = new BlockHitResult(hitVec, face, neighbor, false);
            client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
            client.player.swingHand(Hand.MAIN_HAND);
            return true;
        }
        return false;
    }

    private void executePlaceBlock(MinecraftClient client, BlockPos targetPos, Block block) {
        int slot = findItemInHotbar(client, block.asItem());
        if (slot == -1) {
            // Thieu vat pham tren hotbar: Auto-AH se mua o vong lap chinh
            return;
        }

        client.player.getInventory().setSelectedSlot(slot);
        if (!placeBlockAt(client, targetPos)) {
            // Khong co block nao de tua: tien lai gan / bac cau
            moveAndScaffoldToward(client, targetPos);
            return;
        }
        buildCooldown = 4;
    }

    private void executeBreakBlock(MinecraftClient client, BlockPos targetPos) {
        lookAt(client, Vec3d.ofCenter(targetPos));
        client.interactionManager.updateBlockBreakingProgress(targetPos, Direction.UP);
        client.player.swingHand(Hand.MAIN_HAND);
        if (client.world.getBlockState(targetPos).isAir()) {
            scaffoldBlocksPlaced.remove(targetPos);
        }
        buildCooldown = 2;
    }

    private void moveAndScaffoldToward(MinecraftClient client, BlockPos targetPos) {
        lookAt(client, new Vec3d(targetPos.getX() + 0.5, client.player.getY(), targetPos.getZ() + 0.5));
        client.options.forwardKey.setPressed(true);

        BlockPos belowFeet = client.player.getBlockPos().down();
        if (client.world.getBlockState(belowFeet).isAir()) {
            int cobbleSlot = findItemInHotbar(client, Items.COBBLESTONE);
            if (cobbleSlot != -1) {
                client.player.getInventory().setSelectedSlot(cobbleSlot);
                if (placeBlockAt(client, belowFeet)) {
                    scaffoldBlocksPlaced.add(belowFeet);
                }
            }
        }
        buildCooldown = 5;
    }

    private BlockPos findLeftoverScaffoldInLayer(MinecraftClient client, int worldY) {
        for (BlockPos pos : scaffoldBlocksPlaced) {
            if (pos.getY() == worldY && !client.world.getBlockState(pos).isAir()) {
                return pos;
            }
        }
        return null;
    }

    private int findItemInHotbar(MinecraftClient client, Item targetItem) {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = client.player.getInventory().getStack(i);
            if (!stack.isEmpty() && stack.getItem() == targetItem) {
                return i;
            }
        }
        return -1;
    }

    // ----------------------------------------------------------- AUTO-AH / ORDER

    private boolean checkAndBuyMissingItems(MinecraftClient client) {
        if (!hasEmptySlot(client)) {
            return false;
        }

        for (Map.Entry<Item, Integer> entry : minItemThresholds.entrySet()) {
            Item item = entry.getKey();
            int minAmount = entry.getValue();
            int currentAmount = countItemInInventory(client, item);

            if (currentAmount < minAmount) {
                String query = ahItemQueries.get(item);
                if (query != null) {
                    currentBuyingItem = item;
                    sendCommand(client, "ah " + query);
                    currentState = BotState.WAITING_AH_GUI;
                    stateTimeout = 0;
                    client.player.sendMessage(Text.literal("§e[AutoAH] Đang tìm mua: §f" + query
                            + " §7(" + currentAmount + "/" + minAmount + ")"), true);
                    return true;
                }
            }
        }
        return false;
    }

    private void handleOpenGui(MinecraftClient client, HandledScreen<?> handledScreen) {
        ScreenHandler handler = handledScreen.getScreenHandler();
        String title = handledScreen.getTitle().getString().toLowerCase();

        if (currentState == BotState.WAITING_AH_GUI
                && (title.contains("auction") || title.contains("ah") || title.contains("chợ"))) {
            int containerSlots = handler.slots.size() - 36;
            for (int i = 0; i < containerSlots; i++) {
                ItemStack stack = handler.getSlot(i).getStack();
                if (!stack.isEmpty() && stack.getItem() == currentBuyingItem) {
                    clickSlot(client, handler.syncId, i);
                    currentState = BotState.WAITING_AH_CONFIRM;
                    stateTimeout = 0;
                    actionCooldown = 15;
                    return;
                }
            }
            client.player.closeHandledScreen();
            currentState = BotState.IDLE;
            currentBuyingItem = null;
            actionCooldown = 60;
        } else if (currentState == BotState.WAITING_AH_CONFIRM && title.contains("confirm")) {
            int containerSlots = handler.slots.size() - 36;
            for (int i = 0; i < containerSlots; i++) {
                ItemStack stack = handler.getSlot(i).getStack();
                if (!stack.isEmpty() && (stack.getItem() == Items.LIME_STAINED_GLASS_PANE
                        || stack.getItem() == Items.GREEN_STAINED_GLASS_PANE
                        || stack.getItem() == Items.LIME_CONCRETE)) {
                    clickSlot(client, handler.syncId, i);
                    client.player.sendMessage(Text.literal("§a[AutoAH] Đã xác nhận mua!"), true);
                    currentState = BotState.IDLE;
                    currentBuyingItem = null;
                    actionCooldown = 30;
                    return;
                }
            }
            client.player.closeHandledScreen();
            currentState = BotState.IDLE;
            currentBuyingItem = null;
        } else if (currentState == BotState.WAITING_ORDER_GUI && title.contains("order")) {
            int containerSlots = handler.slots.size() - 36;
            boolean claimedSomething = false;
            for (int i = 0; i < containerSlots; i++) {
                ItemStack stack = handler.getSlot(i).getStack();
                if (stack.isEmpty()) {
                    continue;
                }
                String path = Registries.ITEM.getId(stack.getItem()).getPath();
                if (path.contains("stained_glass_pane")) {
                    continue;
                }
                client.interactionManager.clickSlot(handler.syncId, i, 0, SlotActionType.QUICK_MOVE, client.player);
                claimedSomething = true;
                actionCooldown = 10;
                break;
            }
            if (!claimedSomething) {
                client.player.closeHandledScreen();
                currentState = BotState.IDLE;
            }
        }
    }

    // ---------------------------------------------------------------- HELPERS

    private void sendCommand(MinecraftClient client, String command) {
        if (client.player != null && client.player.networkHandler != null) {
            client.player.networkHandler.sendChatCommand(command);
        }
    }

    private void clickSlot(MinecraftClient client, int syncId, int slotId) {
        if (client.interactionManager != null && client.player != null) {
            client.interactionManager.clickSlot(syncId, slotId, 0, SlotActionType.PICKUP, client.player);
        }
    }

    private int countItemInInventory(MinecraftClient client, Item targetItem) {
        int count = 0;
        for (int i = 0; i < client.player.getInventory().size(); i++) {
            ItemStack stack = client.player.getInventory().getStack(i);
            if (stack.getItem() == targetItem) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private boolean hasEmptySlot(MinecraftClient client) {
        return client.player.getInventory().getEmptySlot() != -1;
    }

    private void sendStatus(MinecraftClient client, String name, boolean enabled) {
        String status = enabled ? "§aBẬT" : "§cTẮT";
        client.player.sendMessage(Text.literal("§b[AutoFarmBot] §f" + name + ": " + status), true);
    }
}
