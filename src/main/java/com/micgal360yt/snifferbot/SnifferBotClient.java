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
                        Component.literal("§aSnifferBot
