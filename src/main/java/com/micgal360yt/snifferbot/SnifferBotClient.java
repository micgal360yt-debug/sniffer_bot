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

    private void handleSelectChest(Minecraft client) {
        if (client.player == null || client.level == null) return;
        HitResult hit = client.hitResult;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = client.level.getBlockState(pos);
            if (state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL)) {
                savedChestPos = pos.immutable();
                client.player.displayClientMessage(
                        Component.literal("§aSnifferBot: Zapisano skrzynię: §e" + fmtPos(savedChestPos)),
                        true
                );
                return;
            }
        }
        client.player.displayClientMessage(
                Component.literal("§cSnifferBot: Spójrz na skrzynię lub beczkę i naciśnij H!"),
                true
        );
    }

    private void tickPlanting(Minecraft client) {
        int seedSlot = findHotbarSeedSlot(client.player.getInventory());
        if (seedSlot == -1) {
            if (moveSeedFromInventoryToHotbar(client)) {
                actionCooldown = 4;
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
        if (distSq > 16.0) {
            if (autoWalk) {
                client.options.keyUp.setDown(true);
            }
            return;
        }

        stopWalk(client);
        client.player.getInventory().setSelectedSlot(seedSlot);

        BlockHitResult hit = new BlockHitResult(topCenter, Direction.UP, spot, false);
        InteractionResult res = client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit);
        if (res.consumesAction()) {
            client.player.swing(InteractionHand.MAIN_HAND);
            plantedCount++;
            actionCooldown = 2;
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
        if (distSq > 9.0) {
            if (autoWalk) {
                client.options.keyUp.setDown(true);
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
            actionCooldown = 8;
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
                actionCooldown = 3;
                break;
            }
        }

        if (!takenSomething || chestOpenTicks > 40) {
            client.player.closeContainer();
            chestOpenTicks = 0;
            mode = Mode.PLANTING;
            actionCooldown = 5;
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

    private static String fmtPos(BlockPos pos) {
        return pos == null ? "brak (naciśnij H)" : pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static void renderHud(GuiGraphics ctx) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) return;

        int x = 8, y = 8, w = 230, h = 72;
        ctx.fill(x, y, x + w, y + h, 0xCC101018);
        ctx.fill(x, y, x + w, y + 1, 0xFF55C4FF);
        ctx.renderItem(ICON_STACK, x + 6, y + 5);

        String status = enabled ? "§aSnifferBot: " + mode.label : "§cSnifferBot: STOP";
        ctx.drawString(client.font, status, x + 26, y + 9, 0xFFFFFF, true);
        ctx.drawString(client.font, "Posadzone: §e" + plantedCount, x + 6, y + 25, 0xE0E0E0, true);
        ctx.drawString(client.font, "Cel: §b" + fmtPos(currentTarget), x + 6, y + 39, 0xE0E0E0, true);
        ctx.drawString(client.font, "Skrzynia [H]: §6" + fmtPos(savedChestPos), x + 6, y + 53, 0xE0E0E0, true);
    }

    public static class PlanterScreen extends Screen {
        private final Screen parent;

        public PlanterScreen(Screen parent) {
            super(Component.literal("SnifferBot 1.21.11"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            int cx = this.width / 2 - 100;
            int top = this.height / 2 - 72;

            this.addRenderableWidget(Button.builder(
                    Component.literal("Bot: " + (enabled ? "§aAKTYWNY" : "§cSTOP")),
                    btn -> {
                        enabled = !enabled;
                        if (!enabled) {
                            mode = Mode.IDLE;
                            stopWalk(this.minecraft);
                        } else {
                            mode = Mode.PLANTING;
                        }
                        btn.setMessage(Component.literal("Bot: " + (enabled ? "§aAKTYWNY" : "§cSTOP")));
                    }
            ).bounds(cx, top, 200, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("Torchflower Seeds: " + (plantTorchflower ? "§aON" : "§cOFF")),
                    btn -> {
                        plantTorchflower = !plantTorchflower;
                        btn.setMessage(Component.literal("Torchflower Seeds: " + (plantTorchflower ? "§aON" : "§cOFF")));
                    }
            ).bounds(cx, top + 24, 200, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("Pitcher Pod: " + (plantPitcherPod ? "§aON" : "§cOFF")),
                    btn -> {
                        plantPitcherPod = !plantPitcherPod;
                        btn.setMessage(Component.literal("Pitcher Pod: " + (plantPitcherPod ? "§aON" : "§cOFF")));
                    }
            ).bounds(cx, top + 48, 200, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("Auto-chodzenie: " + (autoWalk ? "§aON" : "§cOFF")),
                    btn -> {
                        autoWalk = !autoWalk;
                        btn.setMessage(Component.literal("Auto-chodzenie: " + (autoWalk ? "§aON" : "§cOFF")));
                    }
            ).bounds(cx, top + 72, 200, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("Wyczyść skrzynię"),
                    btn -> {
                        savedChestPos = null;
                        btn.setMessage(Component.literal("Skrzynia wyczyszczona"));
                    }
            ).bounds(cx, top + 96, 200, 20).build());

            this.addRenderableWidget(Button.builder(Component.literal("Zamknij"), btn -> this.onClose())
                    .bounds(cx, top + 124, 200, 20).build());
        }

        @Override
        public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
            ctx.fill(this.width / 2 - 110, this.height / 2 - 88, this.width / 2 + 110, this.height / 2 + 86, 0xCC12121A);
            super.render(ctx, mouseX, mouseY, delta);
            ctx.renderItem(ICON_STACK, this.width / 2 - 102, this.height / 2 - 82);
            ctx.drawString(this.font, this.title, this.width / 2 - 80, this.height / 2 - 78, 0xFFFFFF, true);
        }

        @Override
        public void onClose() {
            if (this.minecraft != null) {
                this.minecraft.setScreen(parent);
            }
        }
    }
}
