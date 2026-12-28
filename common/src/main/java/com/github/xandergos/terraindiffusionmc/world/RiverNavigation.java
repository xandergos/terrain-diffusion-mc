package com.github.xandergos.terraindiffusionmc.world;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

/** Buoyancy over a single submerged ledge, evaluated by the boat controller. */
public final class RiverNavigation {
    private RiverNavigation() {}

    // Heights are the actual fluid surfaces. Vanilla source blocks have no
    // downhill velocity, and the bow can already be in the upper block.
    static double assist(double lower, double upper, double hull, double speed, double dy) {
        double step = upper - lower;
        if (speed < 0.012 || step < 0.14 || step > 1.12 || dy < -0.22
                || hull < lower - 0.85 || hull > lower + 0.8) return dy;
        double remaining = upper - 0.34 - hull;
        if (remaining <= 0.04) return dy;
        return Math.max(dy, Math.min(remaining, Math.min(0.30, 0.16 + 0.52 * speed)));
    }

    public static boolean passesHull(net.minecraft.world.level.block.state.BlockState state) {
        if (!state.is(Blocks.WATER) && !state.is(Blocks.SEAGRASS) && !state.is(Blocks.TALL_SEAGRASS)
                && !state.is(Blocks.KELP) && !state.is(Blocks.KELP_PLANT)) return false;
        var fluid=state.getFluidState().getType();
        return fluid==net.minecraft.world.level.material.Fluids.WATER
                || fluid==net.minecraft.world.level.material.Fluids.FLOWING_WATER;
    }

    private static double surface(Level world, BlockPos.MutableBlockPos pos, int y) {
        // Submerged plants carry source water. Keep collision and headroom
        // checks independent of the height of the fluid in the block.
        for (int offset = 1; offset >= -1; offset--) {
            pos.setY(y + offset);
            var state = world.getBlockState(pos);
            if (!passesHull(state)) continue;
            var fluid=state.getFluidState();
            if (!world.getBlockState(pos.above()).isAir()) return Double.NaN;
            return pos.getY() + fluid.getHeight(world, pos);
        }
        return Double.NaN;
    }

    public static void floatUpstream(Entity boat) {
        if (WorldScaleManager.clientScale() == 0 || !(boat.getControllingPassenger() instanceof Player rider)) return;
        var motion = boat.getDeltaMovement();
        double speed = motion.horizontalDistance();
        if (speed < 0.012 || motion.y >= 0.30 || motion.y < -0.22) return;
        var world = boat.level();
        double ux = motion.x / speed, uz = motion.z / speed;
        int y = boat.getBlockY();
        var probe = new BlockPos.MutableBlockPos();
        double lower = Double.NaN;
        for (int i = -1; i <= 4; i++) {
            double dist = i * 0.40;
            probe.set(boat.getX() + dist * ux, y, boat.getZ() + dist * uz);
            double water = surface(world, probe, y);
            if (!Double.isFinite(water)) return;
            if (i == -1) { lower = water; continue; }
            if (water < lower - 0.12) return;
            double up = assist(lower, water, boat.getY(), speed, motion.y);
            if (up <= motion.y) continue;
            // Lift first. Testing the whole diagonal sweep here used to
            // reject the submerged riser at the very step being climbed.
            double rise = water - 0.34 - boat.getY();
            double ahead = Math.max(0.35, dist);
            var hull = boat.getBoundingBox();
            if (!world.noCollision(boat, hull.expandTowards(0, rise, 0)) ||
                    !world.noCollision(boat, hull.move(0, rise, 0).expandTowards(ux * ahead, 0, uz * ahead)) ||
                    !world.noCollision(rider, rider.getBoundingBox().expandTowards(ux * ahead, rise, uz * ahead))) return;
            boat.setDeltaMovement(motion.x, up, motion.z);
            return;
        }
    }
}
