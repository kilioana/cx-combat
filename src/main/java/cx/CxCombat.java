package cx;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.function.Predicate;

public final class CxCombat implements ClientModInitializer {
    private enum Step { IDLE, SLAM, PLACE, CHARGE, POP }

    private static final int TIMEOUT = 20;

    private KeyMapping anchorKey;
    private int delay;
    private Step step = Step.IDLE;
    private ClientLevel level;      // Welt beim Start, Wechsel = Abbruch
    private LivingEntity target;
    private BlockPos anchorPos;
    private Direction face;
    private int pops, waited, oldSlot;

    @Override
    public void onInitializeClient() {
        anchorKey = KeyBindingHelper.registerKeyBinding(
                new KeyMapping("key.cxcombat.anchor", InputConstants.KEY_H, KeyMapping.Category.MISC));
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world.isClientSide() && hand == InteractionHand.MAIN_HAND) onAttack(entity);
            return InteractionResult.PASS;   // Axt-Treffer laeuft normal durch
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft mc) {
        boolean anchor = false;
        while (anchorKey.consumeClick()) anchor = true;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null || p.isDeadOrDying()) {
            reset();
            return;
        }
        if (step != Step.IDLE && mc.level != level) {
            reset();
            return;
        }

        switch (step) {
            case IDLE -> {
                if (anchor) startAnchor(mc, p);
            }
            case SLAM -> { if (delay-- <= 0) finishSlam(mc, p); }
            case PLACE -> place(mc, p);
            case CHARGE -> charge(mc, p);
            case POP -> pop(mc, p);
        }
    }

    // ---- Stun Slam ----

    /** Laeuft VOR dem Paket des Axt-Treffers, deshalb Mace erst einen Tick spaeter. */
    private void onAttack(Entity e) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (step != Step.IDLE || p == null || !(e instanceof LivingEntity t) || !t.isAlive()) return;
        if (!p.getMainHandItem().is(ItemTags.AXES) || !canSmash(p)) return;
        if (find(p, s -> s.is(Items.MACE)) < 0) return;
        begin(mc, p);                 // merkt sich den Axt-Slot
        target = t;
        delay = 1;
        step = Step.SLAM;
    }

    private static boolean canSmash(LocalPlayer p) {
        return p.fallDistance > 1.5 && !p.isFallFlying();
    }

    private void finishSlam(Minecraft mc, LocalPlayer p) {
        // Ziel neu pruefen: tot, entladen oder aus dem Fadenkreuz
        if (target.isAlive() && canSmash(p) && crosshairTarget(mc) == target && select(p, s -> s.is(Items.MACE))) {
            attack(mc, p, target);
        }
        finish(p);
    }

    private static LivingEntity crosshairTarget(Minecraft mc) {
        return mc.hitResult instanceof EntityHitResult e
                && e.getEntity() instanceof LivingEntity l && l.isAlive() ? l : null;
    }

    private static void attack(Minecraft mc, LocalPlayer p, LivingEntity t) {
        mc.gameMode.attack(p, t);
        p.swing(InteractionHand.MAIN_HAND);
    }

    // ---- Double Anchor ----

    private void startAnchor(Minecraft mc, LocalPlayer p) {
        if (mc.level.dimension() == Level.NETHER) return;   // dort explodiert nichts
        if (p.isShiftKeyDown() || p.getOffhandItem().is(Items.GLOWSTONE)) return;
        if (!(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;
        if (count(p, s -> s.is(Items.RESPAWN_ANCHOR)) < 2 || count(p, s -> s.is(Items.GLOWSTONE)) < 2) return;
        if (find(p, CxCombat::canPop) < 0) return;

        BlockPos pos = mc.level.getBlockState(hit.getBlockPos()).canBeReplaced()
                ? hit.getBlockPos() : hit.getBlockPos().relative(hit.getDirection());
        if (!mc.level.getBlockState(pos).canBeReplaced()) return;

        begin(mc, p);
        anchorPos = pos;
        face = hit.getDirection();
        pops = 0;
        step = Step.PLACE;
        place(mc, p);
    }

    private void place(Minecraft mc, LocalPlayer p) {
        // wartet, bis der Server die vorige Explosion bestaetigt hat
        if (!mc.level.getBlockState(anchorPos).canBeReplaced()) { await(p); return; }

        // die erste Explosion kann den Stuetzblock zerstoert haben: Nachbarn neu suchen
        BlockHitResult support = support(mc, face);
        for (Direction d : Direction.values()) {
            if (support != null) break;
            support = support(mc, d);
        }
        if (support == null || !select(p, s -> s.is(Items.RESPAWN_ANCHOR))) { finish(p); return; }
        use(mc, p, support);
        next(Step.CHARGE);
    }

    /** Klick auf den Nachbarblock, dessen Seite d an anchorPos grenzt. */
    private BlockHitResult support(Minecraft mc, Direction d) {
        BlockPos n = anchorPos.relative(d.getOpposite());
        BlockState s = mc.level.getBlockState(n);
        if (s.canBeReplaced() || s.is(Blocks.RESPAWN_ANCHOR)) return null;
        Vec3 point = Vec3.atCenterOf(n).add(d.getStepX() * 0.5, d.getStepY() * 0.5, d.getStepZ() * 0.5);
        return new BlockHitResult(point, d, n, false);
    }

    private void charge(Minecraft mc, LocalPlayer p) {
        if (!mc.level.getBlockState(anchorPos).is(Blocks.RESPAWN_ANCHOR)) { await(p); return; }
        if (!select(p, s -> s.is(Items.GLOWSTONE))) { finish(p); return; }
        use(mc, p, onAnchor());
        next(Step.POP);
    }

    private void pop(Minecraft mc, LocalPlayer p) {
        BlockState s = mc.level.getBlockState(anchorPos);
        if (!s.is(Blocks.RESPAWN_ANCHOR) || s.getValue(RespawnAnchorBlock.CHARGE) == 0) { await(p); return; }
        if (!select(p, CxCombat::canPop)) { finish(p); return; }
        use(mc, p, onAnchor());
        if (++pops < 2) next(Step.PLACE);
        else finish(p);
    }

    private BlockHitResult onAnchor() {
        return new BlockHitResult(Vec3.atCenterOf(anchorPos), face, anchorPos, false);
    }

    private static boolean canPop(ItemStack s) {
        return s.is(Items.TOTEM_OF_UNDYING) || s.is(ItemTags.SWORDS);
    }

    private static void use(Minecraft mc, LocalPlayer p, BlockHitResult hit) {
        mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
        p.swing(InteractionHand.MAIN_HAND);
    }

    // ---- Hotbar und Zustand ----

    private static int find(LocalPlayer p, Predicate<ItemStack> m) {
        for (int i = 0; i < 9; i++) if (m.test(p.getInventory().getItem(i))) return i;
        return -1;
    }

    private static int count(LocalPlayer p, Predicate<ItemStack> m) {
        int n = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (m.test(s)) n += s.getCount();
        }
        return n;
    }

    private static boolean select(LocalPlayer p, Predicate<ItemStack> m) {
        int slot = find(p, m);
        if (slot < 0) return false;
        p.getInventory().setSelectedSlot(slot);
        return true;
    }

    private void begin(Minecraft mc, LocalPlayer p) {
        level = mc.level;
        oldSlot = p.getInventory().getSelectedSlot();
        waited = 0;
    }

    private void next(Step s) {
        step = s;
        waited = 0;
    }

    private void await(LocalPlayer p) {
        if (++waited > TIMEOUT) finish(p);
    }

    private void finish(LocalPlayer p) {
        p.getInventory().setSelectedSlot(oldSlot);
        reset();
    }

    private void reset() {
        step = Step.IDLE;
        level = null;
        target = null;
        anchorPos = null;
    }
}
