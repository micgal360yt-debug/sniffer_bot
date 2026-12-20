package com.micgal360yt.snifferbot;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

public class SnifferBotClient implements ClientModInitializer {
    private static final ItemStack ICON_STACK = new ItemStack(Items.TORCHFLOWER_SEEDS);
    private static final int PLANT_COOLDOWN_TICKS = 7;
    private static final int VERIFY_DELAY_TICKS = 4;

    private enum Mode {
        IDLE("STOP"),
        PLANTING("Sadzenie"),
        RESTOCKING("Pobieranie ze skrzyni");

        final String label;
        Mode(String label) { this.label = label; }
    }

    private static KeyMapping toggleKey;
    private static KeyMapping guiKey;
    private static KeyMapping selectChestKey;

    private static boolean enabled = false;
    private static boolean plantTorchflower = true;
    private static boolean plantPitcherPod = true;
    private static boolean autoWalk = true;
    private static boolean hudVisible = true;

    private static Mode mode = Mode.IDLE;
    private static int plantedCount = 0;
    private static int actionCooldown = 0;
    private static int chestOpenTicks = 0;
    private static BlockPos currentTarget = null;
    private static BlockPos savedChestPos = null;

    private static BlockPos pendingPlantPos = null;
    private static int pendingVerifyTicks = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.snifferbot.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, KeyMapping.Category.MISC
        ));
        guiKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.snifferbot.gui", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyMapping.Category.MISC
        ));
        selectChestKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.snifferbot.select_chest", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, KeyMapping.Category.MISC
        ));

        HudRenderCallback.EVENT.register((GuiGraphics ctx, DeltaTracker tickCounter) -> {
            if (hudVisible) renderHud(ctx);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft client) {
        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            if (!enabled) {
                mode = Mode.IDLE;
                clearPendingPlant();
                stopWalk(client);
            } else {
                mode = Mode.PLANTING;
            }
        }
        while (guiKey.consumeClick() && client.screen == null) {
            client.setScreen(new PlanterScreen(client.screen));
        }
        while (selectChestKey.consumeClick()) {
            handleSelectChest(client);
        }

        if (!enabled || client.player == null || client.level == null || client.gameMode == null) {
            return;
        }

        if (pendingPlantPos != null) {
            if (pendingVerifyTicks > 0) {
                pendingVerifyTicks--;
                return;
            }
            BlockState aboveState = client.level.getBlockState(pendingPlantPos.above());
            if (!aboveState.isAir()) {
                plantedCount++;
            }
            clearPendingPlant();
            actionCooldown = PLANT_COOLDOWN_TICKS;
            return;
        }

        if (actionCooldown > 0) {
            actionCooldown--;
            return;
        }

        if (mode == Mode.RESTOCKING) {
            tickRestock(client);
            return;
        }

        tickPlanting(client);
    }

    private static void clearPendingPlant() {
        pendingPlantPos = null;
        pendingVerifyTicks = 0;
    }

    private void handleSelectChest(Minecraft client) {
        if (client.player == null || client.level == null) return;
        HitResult hit = client.hitResult;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = client.level.getBlockState(pos);
            if (state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL)) {
                savedChestPos = pos.immutable();
                client.player.displayClientMessage(
                        Component.literal("\u00a7aSnifferBot: Zapisano skrzynię: \u00a7e" + fmtPos(savedChestPos)),
                        true
                );
                return;
            }
        }
        client.player.displayClientMessage(
                Component.literal("\u00a7cSnifferBot: Spójrz na skrzynię lub beczkę i naciśnij " + keyName(selectChestKey) + "!"),
                true
        );
    }

    private void tickPlanting(Minecraft client) {
        int seedSlot = findHotbarSeedSlot(client.player.getInventory());
        if (seedSlot == -1) {
            if (moveSeedFromInventoryToHotbar(client)) {
                actionCooldown = 6;
                return;
            }
            if (savedChestPos != null) {
                mode = Mode.RESTOCKING;
                chestOpenTicks = 0;
                stopWalk(client);
                return;
            }
            stopWalk(client);
            return;
        }

        BlockPos spot = findNextFarmland(client);
        currentTarget = spot;
        if (spot == null) {
            stopWalk(client);
            return;
        }

        Vec3 topCenter = new Vec3(spot.getX() + 0.5, spot.getY() + 1.0, spot.getZ() + 0.5);
        lookAt(client, topCenter);

        double distSq = client.player.distanceToSqr(topCenter);
        if (distSq > 12.25) {
            if (autoWalk) {
                client.options.keyUp.setDown(true);
                actionCooldown = 1;
            }
            return;
        }

        stopWalk(client);
        if (client.player.getInventory().getSelectedSlot() != seedSlot) {
            client.player.getInventory().setSelectedSlot(seedSlot);
            actionCooldown = 2;
            return;
        }

        BlockHitResult hit = new BlockHitResult(topCenter, Direction.UP, spot, false);
        InteractionResult res = client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit);
        if (res.consumesAction()) {
            client.player.swing(InteractionHand.MAIN_HAND);
            pendingPlantPos = spot.immutable();
            pendingVerifyTicks = VERIFY_DELAY_TICKS;
        } else {
            actionCooldown = 5;
        }
    }

    private void tickRestock(Minecraft client) {
        if (savedChestPos == null) {
            mode = Mode.PLANTING;
            return;
        }

        BlockState state = client.level.getBlockState(savedChestPos);
        if (!state.is(Blocks.CHEST) && !state.is(Blocks.TRAPPED_CHEST) && !state.is(Blocks.BARREL)) {
            savedChestPos = null;
            mode = Mode.PLANTING;
            stopWalk(client);
            return;
        }

        Vec3 chestCenter = Vec3.atCenterOf(savedChestPos);
        lookAt(client, chestCenter);

        double distSq = client.player.distanceToSqr(chestCenter);
        if (distSq > 7.5) {
            if (autoWalk) {
                client.options.keyUp.setDown(true);
                actionCooldown = 1;
            }
            return;
        }

        stopWalk(client);

        if (!(client.player.containerMenu instanceof ChestMenu menu)) {
            BlockHitResult hit = new BlockHitResult(chestCenter, Direction.UP, savedChestPos, false);
            InteractionResult res = client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit);
            if (res.consumesAction()) {
                client.player.swing(InteractionHand.MAIN_HAND);
            }
            actionCooldown = 10;
            return;
        }

        chestOpenTicks++;
        int chestSlots = menu.getRowCount() * 9;
        boolean takenSomething = false;

        for (int i = 0; i < chestSlots; i++) {
            ItemStack stack = menu.getSlot(i).getItem();
            if (isAllowedSeed(stack)) {
                client.gameMode.handleInventoryMouseClick(menu.containerId, i, 0, ClickType.QUICK_MOVE, client.player);
                takenSomething = true;
                actionCooldown = 4;
                break;
            }
        }

        if (!takenSomething || chestOpenTicks > 50) {
            client.player.closeContainer();
            chestOpenTicks = 0;
            mode = Mode.PLANTING;
            actionCooldown = 6;
        }
    }

    private boolean isAllowedSeed(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (plantTorchflower && stack.is(Items.TORCHFLOWER_SEEDS)) return true;
        if (plantPitcherPod && stack.is(Items.PITCHER_POD)) return true;
        return false;
    }

    private int findHotbarSeedSlot(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (isAllowedSeed(inv.getItem(i))) return i;
        }
        return -1;
    }

    private boolean moveSeedFromInventoryToHotbar(Minecraft client) {
        if (client.screen != null) return false;
        Player player = client.player;
        int sourceSlot = -1;
        for (int i = 9; i <= 35; i++) {
            if (isAllowedSeed(player.inventoryMenu.getSlot(i).getItem())) {
                sourceSlot = i;
                break;
            }
        }
        if (sourceSlot == -1) return false;

        int targetHotbar = 36;
        for (int i = 36; i <= 44; i++) {
            if (player.inventoryMenu.getSlot(i).getItem().isEmpty()) {
                targetHotbar = i;
                break;
            }
        }

        int syncId = player.inventoryMenu.containerId;
        client.gameMode.handleInventoryMouseClick(syncId, sourceSlot, 0, ClickType.PICKUP, player);
        client.gameMode.handleInventoryMouseClick(syncId, targetHotbar, 0, ClickType.PICKUP, player);
        if (!player.containerMenu.getCarried().isEmpty()) {
            client.gameMode.handleInventoryMouseClick(syncId, sourceSlot, 0, ClickType.PICKUP, player);
        }
        return true;
    }

    private static BlockPos findNextFarmland(Minecraft client) {
        BlockPos origin = client.player.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;

        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-6, -2, -6), origin.offset(6, 2, 6))) {
            BlockState state = client.level.getBlockState(pos);
            if (!state.is(Blocks.FARMLAND)) continue;

            BlockPos above = pos.above();
            if (!client.level.getBlockState(above).isAir()) continue;

            double d = pos.distSqr(origin);
            if (d < bestDist) {
                bestDist = d;
                best = pos.immutable();
            }
        }
        return best;
    }

    private static void lookAt(Minecraft client, Vec3 target) {
        if (client.player == null) return;
        Vec3 eyes = client.player.getEyePosition();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = Mth.clamp((float) (-Math.toDegrees(Math.atan2(dy, horiz))), -90.0f, 90.0f);

        client.player.setYRot(yaw);
        client.player.setXRot(pitch);
        client.player.setYHeadRot(yaw);
        client.player.setYBodyRot(yaw);
    }

    private static void stopWalk(Minecraft client) {
        if (client != null && client.options != null) {
            client.options.keyUp.setDown(false);
        }
    }

    private static String keyName(KeyMapping mapping) {
        if (mapping == null) return "?";
        return mapping.getTranslatedKeyMessage().getString();
    }

    private static String fmtPos(BlockPos pos) {
        return pos == null ? "brak (naciśnij " + keyName(selectChestKey) + ")" : pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static void renderHud(GuiGraphics ctx) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) return;

        int x = 8, y = 8, w = 230, h = 72;
        ctx.fill(x, y, x + w, y + h, 0xCC101018);
        ctx.fill(x, y, x + w, y + 1, 0xFF55C4FF);
        ctx.renderItem(ICON_STACK, x + 6, y + 5);

        String status = enabled ? "\u00a7aSnifferBot: " + mode.label : "\u00a7cSnifferBot: STOP";
        ctx.drawString(client.font, status, x + 26, y + 9, 0xFFFFFF, true);
        ctx.drawString(client.font, "Posadzone: \u00a7e" + plantedCount, x + 6, y + 25, 0xE0E0E0, true);
        ctx.drawString(client.font, "Cel: \u00a7b" + fmtPos(currentTarget), x + 6, y + 39, 0xE0E0E0, true);
        ctx.drawString(client.font, "Skrzynia [" + keyName(selectChestKey) + "]: \u00a76" + fmtPos(savedChestPos), x + 6, y + 53, 0xE0E0E0, true);
    }

    public static class PlanterScreen extends Screen {
        private final Screen parent;
        private boolean keysTab = false;
        private KeyMapping listeningTarget = null;
        private Button listeningButton = null;

        public PlanterScreen(Screen parent) {
            super(Component.literal("SnifferBot 1.21.11"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            this.clearWidgets();
            listeningTarget = null;
            listeningButton = null;

            int cx = this.width / 2 - 105;
            int top = this.height / 2 - 86;

            this.addRenderableWidget(Button.builder(
                    Component.literal(keysTab ? "\u00a77[<] Ustawienia bota" : "\u00a7e[>] Skróty klawiszowe"),
                    btn -> {
                        keysTab = !keysTab;
                        this.init();
                    }
            ).bounds(cx, top, 210, 20).build());

            if (!keysTab) {
                int y0 = top + 26;
                this.addRenderableWidget(Button.builder(
                        Component.literal("Bot [" + keyName(toggleKey) + "]: " + (enabled ? "\u00a7aAKTYWNY" : "\u00a7cSTOP")),
                        btn -> {
                            enabled = !enabled;
                            if (!enabled) {
                                mode = Mode.IDLE;
                                clearPendingPlant();
                                stopWalk(this.minecraft);
                            } else {
                                mode = Mode.PLANTING;
                            }
                            btn.setMessage(Component.literal("Bot [" + keyName(toggleKey) + "]: " + (enabled ? "\u00a7aAKTYWNY" : "\u00a7cSTOP")));
                        }
                ).bounds(cx, y0, 210, 20).build());

                this.addRenderableWidget(Button.builder(
                        Component.literal("Torchflower Seeds: " + (plantTorchflower ? "\u00a7aON" : "\u00a7cOFF")),
                        btn -> {
                            plantTorchflower = !plantTorchflower;
                            btn.setMessage(Component.literal("Torchflower Seeds: " + (plantTorchflower ? "\u00a7aON" : "\u00a7cOFF")));
                        }
                ).bounds(cx, y0 + 24, 210, 20).build());

                this.addRenderableWidget(Button.builder(
                        Component.literal("Pitcher Pod: " + (plantPitcherPod ? "\u00a7aON" : "\u00a7cOFF")),
                        btn -> {
                            plantPitcherPod = !plantPitcherPod;
                            btn.setMessage(Component.literal("Pitcher Pod: " + (plantPitcherPod ? "\u00a7aON" : "\u00a7cOFF")));
                        }
                ).bounds(cx, y0 + 48, 210, 20).build());

                this.addRenderableWidget(Button.builder(
                        Component.literal("Auto-chodzenie: " + (autoWalk ? "\u00a7aON" : "\u00a7cOFF")),
                        btn -> {
                            autoWalk = !autoWalk;
                            btn.setMessage(Component.literal("Auto-chodzenie: " + (autoWalk ? "\u00a7aON" : "\u00a7cOFF")));
                        }
                ).bounds(cx, y0 + 72, 210, 20).build());

                this.addRenderableWidget(Button.builder(
                        Component.literal("Wyczyść skrzynię [" + keyName(selectChestKey) + "]"),
                        btn -> {
                            savedChestPos = null;
                            btn.setMessage(Component.literal("Skrzynia wyczyszczona"));
                        }
                ).bounds(cx, y0 + 96, 210, 20).build());
            } else {
                int y0 = top + 26;
                addKeyBindRow(cx, y0, "Start/Stop", toggleKey);
                addKeyBindRow(cx, y0 + 28, "Skrzynia", selectChestKey);
                addKeyBindRow(cx, y0 + 56, "Menu GUI", guiKey);

                this.addRenderableWidget(Button.builder(
                        Component.literal("Domyślne: G / H / RShift"),
                        btn -> {
                            applyKey(toggleKey, GLFW.GLFW_KEY_G);
                            applyKey(selectChestKey, GLFW.GLFW_KEY_H);
                            applyKey(guiKey, GLFW.GLFW_KEY_RIGHT_SHIFT);
                            this.init();
                        }
                ).bounds(cx, y0 + 92, 210, 20).build());
            }

            this.addRenderableWidget(Button.builder(Component.literal("Zamknij"), btn -> this.onClose())
                    .bounds(cx, top + 148, 210, 20).build());
        }

        private void addKeyBindRow(int x, int y, String label, KeyMapping mapping) {
            Button btn = Button.builder(
                    Component.literal(label + ": \u00a7e[" + keyName(mapping) + "]"),
                    b -> {
                        listeningTarget = mapping;
                        listeningButton = b;
                        b.setMessage(Component.literal("\u00a76Naciśnij klawisz..."));
                    }
            ).bounds(x, y, 210, 22).build();
            this.addRenderableWidget(btn);
        }

        private void applyKey(KeyMapping mapping, int keyCode) {
            if (this.minecraft == null || mapping == null) return;
            mapping.setKey(InputConstants.Type.KEYSYM.getOrCreate(keyCode));
            KeyMapping.resetMapping();
            this.minecraft.options.save();
        }

        @Override
        public boolean keyPressed(KeyEvent event) {
            int keyCode = event.key();
            if (listeningTarget != null) {
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    listeningTarget = null;
                    listeningButton = null;
                    this.init();
                    return true;
                }
                applyKey(listeningTarget, keyCode);
                listeningTarget = null;
                listeningButton = null;
                this.init();
                return true;
            }
            return super.keyPressed(event);
        }

        @Override
        public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
            int left = this.width / 2 - 115;
            int top = this.height / 2 - 102;
            int right = this.width / 2 + 115;
            int bottom = this.height / 2 + 90;

            ctx.fill(left, top, right, bottom, 0xCC12121A);
            super.render(ctx, mouseX, mouseY, delta);
            ctx.renderItem(ICON_STACK, left + 6, top + 4);
            ctx.drawString(this.font, this.title, left + 26, top + 8, 0xFFFFFF, true);
        }

        @Override
        public void onClose() {
            if (this.minecraft != null) {
                this.minecraft.setScreen(parent);
            }
        }
    }
}
