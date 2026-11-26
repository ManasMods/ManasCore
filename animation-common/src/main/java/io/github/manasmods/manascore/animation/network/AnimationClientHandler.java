/*
 * Copyright (c) 2026. ManasMods
 * GNU Lesser General Public License 3
 */

package io.github.manasmods.manascore.animation.network;

import io.github.manasmods.manascore.animation.api.PlayerAnimationAPI;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;

/**
 * This is the client side receiver for {@link PlayPlayerAnimationPayload}.
 * It is kept separate so the payload record stays loader and side agnostic while the {@code net.minecraft.client} references live here.
 */
public class AnimationClientHandler {

    /**
     * Used to apply a received animation to the {@link LivingEntity} with the entity id of the packet.
     * Does nothing if there is no such entity, or if {@link PlayerAnimationAPI#canPlay} blocks the request.
     */
    static void handle(PlayPlayerAnimationPayload packet) {
        if (Minecraft.getInstance().level == null) return;
        Entity entity = getEntityFromId(packet.entityId());
        if (!(entity instanceof LivingEntity living)) return;

        PlayerAnimationAPI.PlayerAnimationState state = PlayerAnimationAPI.state(living);
        if (packet.animation().isEmpty() && state.resumeSaved()) {
            state.override = true;
        } else if (packet.animation().isEmpty()) {
            // Reset animation
            state.reset = true;
            state.firstPerson = false;
            state.endFirstPerson = false;
            state.currentAnimation = "";
            state.nextAnimation = "";
            state.startProgress = 0f;
            state.hasProgress = false;
        } else {
            // Start animation
            if (!PlayerAnimationAPI.canPlay(packet.animation(), state.currentAnimation)) return;
            // An animation ends the saved one of its own family, like a release ending its hold
            String family = PlayerAnimationAPI.getAnimationFamily(packet.animation());
            state.savedAnimations.removeIf(saved -> PlayerAnimationAPI.getAnimationFamily(saved.key).equals(family));
            saveInterrupted(state, family);
            state.currentAnimation = packet.animation();
            state.nextAnimation = packet.nextAnimation();
            state.startProgress = 0f;
            state.override = packet.override();
            state.firstPerson = packet.firstPerson();
            state.endFirstPerson = false;
        }
    }

    private static void saveInterrupted(PlayerAnimationAPI.PlayerAnimationState state, String family) {
        boolean holding = PlayerAnimationAPI.isHoldingAnimation(state.currentAnimation);
        // An intro cut short saves the loop it leads into, from its start
        String key = holding ? state.currentAnimation : state.nextAnimation;
        if (!PlayerAnimationAPI.isHoldingAnimation(key) || PlayerAnimationAPI.getAnimationFamily(key).equals(family)) return;
        state.savedAnimations.add(new PlayerAnimationAPI.SavedAnimation(key, holding && state.hasProgress ? state.progress : 0f, state.firstPerson));
    }

    /**
     * Used to get the {@link Entity} of the given id from the client level. Returns null if there is none.
     */
    private static Entity getEntityFromId(int id) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.player.getId() == id) return mc.player;
        Level level = mc.level;
        if (level == null) return null;
        return level.getEntity(id);
    }
}
