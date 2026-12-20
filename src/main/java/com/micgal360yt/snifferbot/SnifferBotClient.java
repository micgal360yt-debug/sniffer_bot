package com.micgal360yt.snifferbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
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

    private static KeyBinding toggleKey;
    private static KeyBinding guiKey;
    private static KeyBinding selectChestKey;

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
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.snifferbot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G, KeyBinding.Category.MISC
        ));
        guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.snifferbot.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyBinding.Category.MISC
        ));
        selectChestKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.snifferbot.select_chest", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_H, KeyBinding.Category.MISC
        ));

        HudRenderCallback.EVENT.register((ctx, tickCounter) -> {
            if (hudVisible) renderHud(ctx);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(MinecraftClient client) {
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (!enabled) {
                mode = Mode.IDLE;
                stopWalk(client);
            } else {
                mode = Mode.PLANTING;
            }
        }
        while (guiKey.wasPressed() && client.currentScreen == null) {
            client.setScreen(new PlanterScreen(client.currentScreen));
        }
        while (selectChestKey.wasPressed()) {
            handleSelectChest(client);
        }

        if (!enabled || client.player == null || client.world == null || client.interactionManager == null) {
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

    private void handleSelectChest(MinecraftClient client) {
        if (client.player == null || client.world == null) return;
        HitResult hit = client.crosshairTarget;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = client.world.getBlockState(pos);
            if (state.isOf(Blocks.CHEST) || state.isOf(Blocks.TRAPPED_CHEST) || state.isOf(Blocks.BARREL)) {
                savedChestPos = pos.toImmutable();
                client.player.sendMessage(
                        Text.literal("§aSnifferBot: Zapisano skrzynię: §e" + fmtPos(savedChestPos)),
                        true
                );
                return;
            }
        }
        client.player.sendMessage(
                Text.literal("§cSnifferBot: Spójrz na skrzynię lub beczkę i naciśnij H!"),
                true
        );
    }

    private void tickPlanting(MinecraftClient client) {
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

        Vec3d topCenter = new Vec3d(spot.getX() + 0.5, spot.getY() + 1.0, spot.getZ() + 0.5);
        lookAt(client, topCenter);

        double distSq = client.player.squaredDistanceTo(topCenter);
        if (distSq > 16.0) {
            if (autoWalk) {
                client.options.forwardKey.setPressed(true);
            }
            return;
        }

        stopWalk(client);
        client.player.getInventory().setSelectedSlot(seedSlot);

        BlockHitResult hit = new BlockHitResult(topCenter, Direction.UP, spot, false);
        ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
        if (res.isAccepted()) {
            client.player.swingHand(Hand.MAIN_HAND);
            plantedCount++;
            actionCooldown = 2;
        }
    }

    private void tickRestock(MinecraftClient client) {
        if (savedChestPos == null) {
            mode = Mode.PLANTING;
            return;
        }

        BlockState state = client.world.getBlockState(savedChestPos);
        if (!state.isOf(Blocks.CHEST) && !state.isOf(Blocks.TRAPPED_CHEST) && !state.isOf(Blocks.BARREL)) {
            savedChestPos = null;
            mode = Mode.PLANTING;
            stopWalk(client);
            return;
        }

        Vec3d chestCenter = Vec3d.ofCenter(savedChestPos);
        lookAt(client, chestCenter);

        double distSq = client.player.squaredDistanceTo(chestCenter);
        if (distSq > 9.0) {
            if (autoWalk) {
                client.options.forwardKey.setPressed(true);
            }
            return;
        }

        stopWalk(client);

        if (!(client.player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            BlockHitResult hit = new BlockHitResult(chestCenter, Direction.UP, savedChestPos, false);
            ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
            if (res.isAccepted()) {
                client.player.swingHand(Hand.MAIN_HAND);
            }
            actionCooldown = 8;
            return;
        }

        chestOpenTicks++;
        int chestSlots = handler.getRows() * 9;
        boolean takenSomething = false;

        for (int i = 0; i < chestSlots; i++) {
            ItemStack stack = handler.getSlot(i).getStack();
            if (isAllowedSeed(stack)) {
                client.interactionManager.clickSlot(handler.syncId, i, 0, SlotActionType.QUICK_MOVE, client.player);
                takenSomething = true;
                actionCooldown = 3;
                break;
            }
        }

        if (!takenSomething || chestOpenTicks > 40) {
            client.player.closeHandledScreen();
            chestOpenTicks = 0;
            mode = Mode.PLANTING;
            actionCooldown = 5;
        }
    }

    private boolean isAllowedSeed(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (plantTorchflower && stack.isOf(Items.TORCHFLOWER_SEEDS)) return true;
        if (plantPitcherPod && stack.isOf(Items.PITCHER_POD)) return true;
        return false;
    }

    private int findHotbarSeedSlot(PlayerInventory inv) {
        for (int i = 0; i < 9; i++) {
            if (isAllowedSeed(inv.getStack(i))) return i;
        }
        return -1;
    }

    private boolean moveSeedFromInventoryToHotbar(MinecraftClient client) {
        if (client.currentScreen != null) return false;
        PlayerEntity player = client.player;
        int sourceSlot = -1;
        for (int i = 9; i <= 35; i++) {
            if (isAllowedSeed(player.playerScreenHandler.getSlot(i).getStack())) {
                sourceSlot = i;
                break;
            }
        }
        if (sourceSlot == -1) return false;

        int targetHotbar = 36;
        for (int i = 36; i <= 44; i++) {
            if (player.playerScreenHandler.getSlot(i).getStack().isEmpty()) {
                targetHotbar = i;
                break;
            }
        }

        int syncId = player.playerScreenHandler.syncId;
        client.interactionManager.clickSlot(syncId, sourceSlot, 0, SlotActionType.PICKUP, player);
        client.interactionManager.clickSlot(syncId, targetHotbar, 0, SlotActionType.PICKUP, player);
        if (!player.currentScreenHandler.getCursorStack().isEmpty()) {
            client.interactionManager.clickSlot(syncId, sourceSlot, 0, SlotActionType.PICKUP, player);
        }
        return true;
    }

    private static BlockPos findNextFarmland(MinecraftClient client) {
        BlockPos origin = client.player.getBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;

        for (BlockPos pos : BlockPos.iterate(origin.add(-6, -2, -6), origin.add(6, 2, 6))) {
            BlockState state = client.world.getBlockState(pos);
            if (!state.isOf(Blocks.FARMLAND)) continue;

            BlockPos above = pos.up();
            if (!client.world.getBlockState(above).isAir()) continue;

            double d = pos.getSquaredDistance(origin);
            if (d < bestDist) {
                bestDist = d;
                best = pos.toImmutable();
            }
        }
        return best;
    }

    private static void lookAt(MinecraftClient client, Vec3d target) {
        if (client.player == null) return;
        Vec3d eyes = client.player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = MathHelper.clamp((float) (-Math.toDegrees(Math.atan2(dy, horiz))), -90.0f, 90.0f);

        client.player.setYaw(yaw);
        client.player.setPitch(pitch);
        client.player.setHeadYaw(yaw);
        client.player.setBodyYaw(yaw);
    }

    private static void stopWalk(MinecraftClient client) {
        if (client != null && client.options != null) {
            client.options.forwardKey.setPressed(false);
        }
    }

    private static String fmtPos(BlockPos pos) {
        return pos == null ? "brak (naciśnij H)" : pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static void renderHud(DrawContext ctx) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null) return;

        int x = 8, y = 8, w = 230, h = 72;
        ctx.fill(x, y, x + w, y + h, 0xCC101018);
        ctx.fill(x, y, x + w, y + 1, 0xFF55C4FF);
        ctx.drawItem(ICON_STACK, x + 6, y + 5);

        String status = enabled ? "§aSnifferBot: " + mode.label : "§cSnifferBot: STOP";
        ctx.drawTextWithShadow(client.textRenderer, status, x + 26, y + 9, 0xFFFFFF);
        ctx.drawTextWithShadow(client.textRenderer, "Posadzone: §e" + plantedCount, x + 6, y + 25, 0xE0E0E0);
        ctx.drawTextWithShadow(client.textRenderer, "Cel: §b" + fmtPos(currentTarget), x + 6, y + 39, 0xE0E0E0);
        ctx.drawTextWithShadow(client.textRenderer, "Skrzynia [H]: §6" + fmtPos(savedChestPos), x + 6, y + 53, 0xE0E0E0);
    }

    public static class PlanterScreen extends Screen {
        private final Screen parent;

        public PlanterScreen(Screen parent) {
            super(Text.literal("SnifferBot 1.21.11"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            int cx = this.width / 2 - 100;
            int top = this.height / 2 - 72;

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Bot: " + (enabled ? "§aAKTYWNY" : "§cSTOP")),
                    btn -> {
                        enabled = !enabled;
                        if (!enabled) {
                            mode = Mode.IDLE;
                            stopWalk(this.client);
                        } else {
                            mode = Mode.PLANTING;
                        }
                        btn.setMessage(Text.literal("Bot: " + (enabled ? "§aAKTYWNY" : "§cSTOP")));
                    }
            ).dimensions(cx, top, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Torchflower Seeds: " + (plantTorchflower ? "§aON" : "§cOFF")),
                    btn -> {
                        plantTorchflower = !plantTorchflower;
                        btn.setMessage(Text.literal("Torchflower Seeds: " + (plantTorchflower ? "§aON" : "§cOFF")));
                    }
            ).dimensions(cx, top + 24, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Pitcher Pod: " + (plantPitcherPod ? "§aON" : "§cOFF")),
                    btn -> {
                        plantPitcherPod = !plantPitcherPod;
                        btn.setMessage(Text.literal("Pitcher Pod: " + (plantPitcherPod ? "§aON" : "§cOFF")));
                    }
            ).dimensions(cx, top + 48, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Auto-chodzenie: " + (autoWalk ? "§aON" : "§cOFF")),
                    btn -> {
                        autoWalk = !autoWalk;
                        btn.setMessage(Text.literal("Auto-chodzenie: " + (autoWalk ? "§aON" : "§cOFF")));
                    }
            ).dimensions(cx, top + 72, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Wyczyść skrzynię"),
                    btn -> {
                        savedChestPos = null;
                        btn.setMessage(Text.literal("Skrzynia wyczyszczona"));
                    }
            ).dimensions(cx, top + 96, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), btn -> this.close())
                    .dimensions(cx, top + 124, 200, 20).build());
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            ctx.fill(this.width / 2 - 110, this.height / 2 - 88, this.width / 2 + 110, this.height / 2 + 86, 0xCC12121A);
            super.render(ctx, mouseX, mouseY, delta);
            ctx.drawItem(ICON_STACK, this.width / 2 - 102, this.height / 2 - 82);
            ctx.drawTextWithShadow(this.textRenderer, this.title, this.width / 2 - 80, this.height / 2 - 78, 0xFFFFFF);
        }

        @Override
        public void close() {
            if (this.client != null) {
                this.client.setScreen(parent);
            }
        }
    }
}
