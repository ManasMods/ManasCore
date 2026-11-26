/*
 * Copyright (c) 2025. ManasMods
 * GNU Lesser General Public License 3
 */

package io.github.manasmods.manascore.skill.impl;

import dev.architectury.event.EventResult;
import dev.architectury.event.events.common.EntityEvent;
import dev.architectury.event.events.common.PlayerEvent;
import io.github.manasmods.manascore.network.api.util.Changeable;
import io.github.manasmods.manascore.skill.ManasCoreSkill;
import io.github.manasmods.manascore.skill.ModuleConstants;
import io.github.manasmods.manascore.skill.api.*;
import io.github.manasmods.manascore.storage.api.Storage;
import io.github.manasmods.manascore.storage.api.StorageEvents;
import io.github.manasmods.manascore.storage.api.StorageKey;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.log4j.Log4j2;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

@Log4j2
public class SkillStorage extends Storage implements Skills {
    @Getter
    private static StorageKey<SkillStorage> key = null;
    public static final int INSTANCE_UPDATE = 20;
    public static final int PASSIVE_SKILL = 100;
    private static final String SKILL_LIST_KEY = "skills";
    private static final String HELD_SKILL_LIST_KEY = "heldSkills";

    public static void init() {
        StorageEvents.RegisterStorage<Entity> listener = new StorageEvents.RegisterStorage<Entity>() {
            @Override
            public void register(StorageEvents.StorageRegistry<Entity> registry) {
                key = registry.register(ResourceLocation.fromNamespaceAndPath(ModuleConstants.MOD_ID, "skill_storage"), SkillStorage.class, LivingEntity.class::isInstance, target -> new SkillStorage((LivingEntity) target));
            }
        };

        StorageEvents.REGISTER_ENTITY_STORAGE.register(listener);

        if (!StorageEvents.REGISTER_ENTITY_STORAGE.isRegistered(listener)) {
            ManasCoreSkill.LOG.warn("Failed to register storage event");
        }

        EntityEvents.LIVING_CHANGE_TARGET.register((entity, changeableTarget) -> {
            if (EntityEvents.LIVING_CHANGE_TARGET_EARLY.invoker().changeTarget(entity, changeableTarget).isFalse()) return EventResult.interruptFalse();
            if (EntityEvents.LIVING_CHANGE_TARGET_LATE.invoker().changeTarget(entity, changeableTarget).isFalse()) return EventResult.interruptFalse();
            return EventResult.pass();
        });

        EntityEvent.LIVING_HURT.register((entity, source, amount) -> {
            if (EntityEvents.LIVING_PRE_DAMAGED.invoker().hurt(entity, source, amount).isFalse()) return EventResult.interruptFalse();
            if (EntityEvents.LIVING_ON_BEING_DAMAGED.invoker().hurt(entity, source, amount).isFalse()) return EventResult.interruptFalse();
            return EventResult.pass();
        });

        EntityEvents.LIVING_HURT.register((entity, source, changeable) -> {
            Skills skills = SkillAPI.getSkillsFrom(entity);
            if (SkillEvents.SKILL_DAMAGE_PRE_CALCULATION.invoker().calculate(skills, entity, source, changeable).isFalse()) return EventResult.interruptFalse();
            if (SkillEvents.SKILL_DAMAGE_CALCULATION.invoker().calculate(skills, entity, source, changeable).isFalse()) return EventResult.interruptFalse();
            if (SkillEvents.SKILL_DAMAGE_POST_CALCULATION.invoker().calculate(skills, entity, source, changeable).isFalse()) return EventResult.interruptFalse();
            return EventResult.pass();
        });

        EntityEvent.LIVING_DEATH.register((entity, source) -> {
            if (EntityEvents.DEATH_EVENT_FIRST.invoker().die(entity, source).isFalse()) return EventResult.interruptFalse();
            if (EntityEvents.DEATH_EVENT_HIGH.invoker().die(entity, source).isFalse()) return EventResult.interruptFalse();
            if (EntityEvents.DEATH_EVENT_NORMAL.invoker().die(entity, source).isFalse()) return EventResult.interruptFalse();
            if (EntityEvents.DEATH_EVENT_LOW.invoker().die(entity, source).isFalse()) return EventResult.interruptFalse();
            if (EntityEvents.DEATH_EVENT_LAST.invoker().die(entity, source).isFalse()) return EventResult.interruptFalse();
            return EventResult.pass();
        });

        EntityEvents.LIVING_POST_TICK.register(entity -> {
            Level level = entity.level();
            if (level.isClientSide()) return;
            Skills storage = SkillAPI.getSkillsFrom(entity);
            if (storage instanceof SkillStorage skillStorage) skillStorage.stopUnfinishedHolds();
            handleSkillTick(entity, level, storage);
            handleSkillHeldTick(entity, storage);
        });

        PlayerEvent.PLAYER_QUIT.register(SkillStorage::removeTickingSkill);
        PlayerEvent.CHANGE_DIMENSION.register((player, resourceKey, resourceKey1) -> SkillStorage.removeTickingSkill(player));
    }

    private static void handleSkillTick(LivingEntity entity, Level level, Skills storage) {
        MinecraftServer server = level.getServer();
        if (server == null) return;

        int phase = server.getTickCount() + entity.getId();
        boolean shouldPassiveConsume = phase % INSTANCE_UPDATE == 0;
        if (shouldPassiveConsume) checkSkillTimers(entity, storage);

        boolean passiveSkillActivate = phase % PASSIVE_SKILL == 0;
        if (passiveSkillActivate) tickSkills(entity, storage);
    }

    private static void tickSkills(LivingEntity entity, Skills storage) {
        List<ManasSkillInstance> tickingSkills = new ArrayList<>();
        for (ManasSkillInstance instance : storage.getLearnedSkills()) {
            Optional<ManasSkillInstance> optional = storage.getSkill(instance.getSkill());
            if (optional.isEmpty()) continue;

            ManasSkillInstance skillInstance = optional.get();
            if (!skillInstance.canTick(entity)) continue;
            if (!skillInstance.canInteractSkill(entity)) continue;
            if (SkillEvents.SKILL_PRE_TICK.invoker().tick(skillInstance, entity).isFalse()) continue;
            tickingSkills.add(skillInstance);
        }

        for (ManasSkillInstance instance : tickingSkills) {
            instance.onTick(entity);
            SkillEvents.SKILL_POST_TICK.invoker().tick(instance, entity);
            storage.checkAndMarkDirty(instance);
        }
    }

    private static void checkSkillTimers(LivingEntity entity, Skills storage) {
        if (!storage.shouldActiveTick()) return;
        List<ManasSkillInstance> toBeRemoved = new ArrayList<>();

        boolean shouldContinueToTick = false;
        for (ManasSkillInstance instance : storage.getLearnedSkills()) {
            // Update cooldown
            for (int i = 0; i < instance.getModes(); i++) {
                if (!instance.onCoolDown(i)) continue;
                shouldContinueToTick = true;
                int currentCooldown = instance.getCoolDown(i);
                Changeable<Integer> newCooldown = Changeable.of(Math.max(0, currentCooldown - 1));
                if (!SkillEvents.SKILL_UPDATE_COOLDOWN.invoker().cooldown(instance, entity, i, currentCooldown, newCooldown).isFalse())
                    instance.tickCoolDown(newCooldown.get(), i);
                storage.checkAndMarkDirty(instance);
            }

            // Update temporary skill timer
            if (!instance.isTemporarySkill()) continue;
            shouldContinueToTick = true;
            instance.tickRemoveTime();
            storage.checkAndMarkDirty(instance);

            if (!instance.shouldRemove()) continue;
            toBeRemoved.add(instance);
        }

        // Remove temporary skills
        for (ManasSkillInstance instance : toBeRemoved) {
            storage.forgetSkill(instance);
        }

        if (!shouldContinueToTick) {
            storage.clearActiveTick();
        }
    }

    private static void handleSkillHeldTick(LivingEntity livingEntity, Skills storage) {
        if (storage.getHeldSkills().isEmpty()) return;
        for (TickingSkill skill : List.copyOf(storage.getHeldSkills())) {
            if (!skill.tick(storage, livingEntity)) {
                Optional<ManasSkillInstance> instance = storage.getSkill(skill.getSkill());
                instance.ifPresentOrElse(skillInstance -> {
                    skill.getSkill().removeAttributeModifiers(skillInstance, livingEntity, skill.getMode());
                    skillInstance.onHeldStop(livingEntity, skill.getDuration(), skill.getMode());
                    storage.checkAndMarkDirty(skillInstance);
                }, () -> skill.getSkill().onHeldStop(null, livingEntity, skill.getDuration(), skill.getMode()));
                storage.getHeldSkills().remove(skill);
            }
        }
    }

    private final Map<ResourceLocation, ManasSkillInstance> skillInstances = new ConcurrentHashMap<>();
    private boolean hasRemovedSkills = false;
    private boolean hasCooldowns = false;

    @Getter
    public ArrayList<TickingSkill> heldSkills = new ArrayList<>(0);
    @Nullable
    private ListTag unfinishedHolds = null;
    protected SkillStorage(LivingEntity holder) {
        super(holder);
    }

    public boolean startHoldSkill(ResourceLocation skillId, int keyNumber, int mode) {
        Optional<ManasSkillInstance> optional = getSkill(skillId);
        if (optional.isEmpty()) return false;
        return startHoldSkill(optional.get(), keyNumber, mode);
    }

    public boolean startHoldSkill(ManasSkillInstance skillInstance, int keyNumber, int mode, @Nullable SkillTarget target) {
        Changeable<ManasSkillInstance> changeable = Changeable.of(skillInstance);
        if (SkillEvents.ACTIVATE_SKILL.invoker().activateSkill(changeable, getOwner(), keyNumber, mode).isFalse()) return false;

        ManasSkillInstance skill = changeable.get();
        if (skill == null) return false;
        if(!skill.canActivateSkill(this.getOwner(), mode)) return false;

        if (mode < 0 || mode >= skill.getModes()) return false;
        if (skill.onCoolDown(mode) && !skill.canIgnoreCoolDown(getOwner(), mode)) return false;

        if (target != null) target.aim(this.getOwner());
        skill.onPressed(getOwner(), keyNumber, mode);
        skill.addHeldAttributeModifiers(getOwner(), mode);
        TickingSkill.addTickingSkill(getOwner(), skill.getSkill(), mode, keyNumber, target);
        this.checkAndMarkDirty(skill);
        return true;
    }

    public void stopHoldSkill(ManasSkillInstance skillInstance, int mode) {
        for (TickingSkill tickingSkill : List.copyOf(this.heldSkills)) {
            if (!tickingSkill.matches(skillInstance.getSkill(), mode)) continue;
            skillInstance.removeAttributeModifiers(this.getOwner(), mode);
            skillInstance.onHeldStop(this.getOwner(), tickingSkill.getDuration(), mode);
            this.heldSkills.remove(tickingSkill);
        }
        this.checkAndMarkDirty(skillInstance);
    }

    public Collection<ManasSkillInstance> getLearnedSkills() {
        return this.skillInstances.values();
    }

    public void updateSkill(@NonNull ManasSkillInstance updatedInstance, boolean sync) {
        updatedInstance.markDirty();
        updatedInstance.setOwningStorage(this);
        this.skillInstances.put(updatedInstance.getSkillId(), updatedInstance);
        this.checkAndMarkActiveTick(updatedInstance);
        if (sync) markDirty();
    }

    public boolean learnSkill(@NonNull ManasSkillInstance instance, MutableComponent component) {
        if (this.skillInstances.containsKey(instance.getSkillId())) {
            log.debug("Tried to register a deduplicate of {}.", instance.getSkillId());
            return false;
        }

        Changeable<MutableComponent> unlockMessage = Changeable.of(component);
        EventResult result = SkillEvents.UNLOCK_SKILL.invoker().unlockSkill(instance, getOwner(), unlockMessage);
        if (result.isFalse()) return false;

        instance.markDirty();
        instance.setOwningStorage(this);
        this.skillInstances.put(instance.getSkillId(), instance);
        this.checkAndMarkActiveTick(instance);
        if (unlockMessage.isPresent()) getOwner().sendSystemMessage(unlockMessage.get());
        instance.onLearnSkill(this.getOwner());
        markDirty();
        return true;
    }

    public Optional<ManasSkillInstance> getSkill(@NonNull ResourceLocation skillId) {
        return Optional.ofNullable(this.skillInstances.get(skillId));
    }

    public void forgetSkill(@NotNull ResourceLocation skillId, @Nullable MutableComponent component) {
        if (!this.skillInstances.containsKey(skillId)) return;
        ManasSkillInstance instance = this.skillInstances.get(skillId);

        Changeable<MutableComponent> forgetMessage = Changeable.of(component);
        EventResult result = SkillEvents.REMOVE_SKILL.invoker().removeSkill(instance, getOwner(), forgetMessage);
        if (result.isFalse()) return;

        if (forgetMessage.isPresent()) getOwner().sendSystemMessage(forgetMessage.get());
        instance.onForgetSkill(this.getOwner());
        instance.markDirty();

        this.getLearnedSkills().remove(instance);
        this.hasRemovedSkills = true;
        markDirty();
    }

    public void forEachSkill(BiConsumer<SkillStorage, ManasSkillInstance> skillInstanceConsumer) {
        List.copyOf(this.skillInstances.values()).forEach(skillInstance -> skillInstanceConsumer.accept(this, skillInstance));
        markDirty();
    }

    public void handleSkillRelease(ManasSkillInstance skillInstance, int keyNumber, int mode, boolean heldInterrupt) {
        Changeable<ManasSkillInstance> changeable = Changeable.of(skillInstance);

        int heldTick = 0;
        SkillTarget target = null;
        if (!this.heldSkills.isEmpty()) {
            for (TickingSkill tickingSkill : List.copyOf(this.heldSkills)) {
                if (tickingSkill.matches(skillInstance.getSkill(), mode)) {
                    heldTick = tickingSkill.getDuration();
                    target = tickingSkill.getTarget();
                    break;
                }
            }
        }

        Changeable<Integer> heldTickChangeable = Changeable.of(Math.max(heldTick, 0));
        if (SkillEvents.RELEASE_SKILL.invoker().releaseSkill(changeable, this.getOwner(), keyNumber, mode, heldTickChangeable).isFalse()) return;
        ManasSkillInstance skill = changeable.get();
        if (skill == null) return;

        if ((heldInterrupt || skill.canActivateSkill(this.getOwner(), mode)) && mode < skill.getModes()) {
            if (!skill.onCoolDown(mode) || skill.canIgnoreCoolDown(getOwner(), mode)) {
                if (target != null) target.aim(this.getOwner());
                skill.onRelease(getOwner(), heldTickChangeable.get(), keyNumber, mode);
                this.checkAndMarkDirty(skillInstance);
            }
        }

        skill.removeAttributeModifiers(getOwner(), mode);
        if (!heldInterrupt && !this.heldSkills.isEmpty()) {
            for (TickingSkill tickingSkill : List.copyOf(this.heldSkills)) {
                if (tickingSkill.matches(skill.getSkill(), mode)) {
                    skill.onHeldStop(this.getOwner(), heldTickChangeable.get(), mode);
                    this.heldSkills.remove(tickingSkill);
                }
            }
        }
        this.checkAndMarkDirty(skillInstance);
    }

    @Override
    public void save(CompoundTag data) {
        ListTag skillList = new ListTag();
        this.skillInstances.values().forEach(instance -> skillList.add(instance.toNBT()));
        data.put(SKILL_LIST_KEY, skillList);

        ListTag heldList = new ListTag();
        for (TickingSkill held : this.heldSkills) {
            CompoundTag entry = new CompoundTag();
            entry.putString("skill", held.getSkill().getRegistryName().toString());
            entry.putInt("mode", held.getMode());
            entry.putInt("duration", held.getDuration());
            heldList.add(entry);
        }
        if (this.unfinishedHolds != null) heldList.addAll(this.unfinishedHolds.copy());
        if (!heldList.isEmpty() && this.getOwner().isAlive()) data.put(HELD_SKILL_LIST_KEY, heldList);
    }

    @Override
    public void load(CompoundTag data) {
        if (data.contains("resetExistingData")) {
            this.skillInstances.clear();
        }
        if (data.contains(HELD_SKILL_LIST_KEY) && !this.getOwner().level().isClientSide()) this.unfinishedHolds = data.getList(HELD_SKILL_LIST_KEY, Tag.TAG_COMPOUND);

        for (Tag tag : data.getList(SKILL_LIST_KEY, Tag.TAG_COMPOUND)) {
            CompoundTag entry = (CompoundTag) tag;
            if (entry.getBoolean("timerOnly")) {
                ManasSkillInstance instance = this.skillInstances.get(ResourceLocation.tryParse(entry.getString("skill")));
                if (instance != null) instance.loadTimers(entry);
                continue;
            }
            try {
                ManasSkillInstance instance = ManasSkillInstance.fromNBT((CompoundTag) tag);
                instance.setOwningStorage(this);
                this.skillInstances.put(instance.getSkillId(), instance);
                this.checkAndMarkActiveTick(instance);
            } catch (Exception e) {
                ManasCoreSkill.LOG.error("Failed to load skill instance from NBT", e);
            }
        }
    }

    private void stopUnfinishedHolds() {
        if (this.unfinishedHolds == null) return;
        ListTag holds = this.unfinishedHolds;
        this.unfinishedHolds = null;
        LivingEntity owner = this.getOwner();
        for (Tag tag : holds) {
            CompoundTag entry = (CompoundTag) tag;
            ManasSkill skill = SkillAPI.getSkillRegistry().get(ResourceLocation.tryParse(entry.getString("skill")));
            if (skill == null) continue;
            int mode = entry.getInt("mode");
            if (TickingSkill.isTickingSkill(owner, skill, mode)) continue;
            int duration = entry.getInt("duration");
            this.getSkill(skill).ifPresentOrElse(instance -> {
                skill.removeAttributeModifiers(instance, owner, mode);
                instance.onHeldStop(owner, duration, mode);
                this.checkAndMarkDirty(instance);
            }, () -> skill.onHeldStop(null, owner, duration, mode));
        }
    }

    @Override
    public void saveOutdated(CompoundTag data) {
        if (this.hasRemovedSkills) {
            this.hasRemovedSkills = false;
            data.putBoolean("resetExistingData", true);
            super.saveOutdated(data);
        } else {
            ListTag skillList = new ListTag();
            for (ManasSkillInstance instance : this.skillInstances.values()) {
                if (!instance.isDirty()) continue;
                skillList.add(instance.isTimerOnly() ? instance.toTimerNBT() : instance.toNBT());
                instance.resetDirty();
            }
            data.put(SKILL_LIST_KEY, skillList);
        }
    }

    @Override
    public LivingEntity getOwner() {
        return (LivingEntity) this.holder;
    }

    public static void removeTickingSkill(LivingEntity livingEntity) {
        Skills storage = SkillAPI.getSkillsFrom(livingEntity);
        for (TickingSkill skill : List.copyOf(storage.getHeldSkills())) {
            Optional<ManasSkillInstance> instance = storage.getSkill(skill.getSkill());
            instance.ifPresentOrElse(skillInstance -> {
                if (skillInstance.shouldTriggerReleaseOnHeldInterrupt(livingEntity, skill.getKeyNumber(), skill.getMode()))
                    storage.handleSkillRelease(skillInstance, skill.getKeyNumber(), skill.getMode(), true);
                skill.getSkill().removeAttributeModifiers(skillInstance, livingEntity, skill.getMode());
                skillInstance.onHeldStop(livingEntity, skill.getDuration(), skill.getMode());
            }, () -> skill.getSkill().onHeldStop(null, livingEntity, skill.getDuration(), skill.getMode()));
        }
        storage.getHeldSkills().clear();
    }

    public void markActiveTick() {
        this.hasCooldowns = true;
    }

    @ApiStatus.Internal
    public void clearActiveTick() {
        this.hasCooldowns = false;
    }

    public boolean shouldActiveTick() {
        return this.hasCooldowns;
    }

    private void checkAndMarkActiveTick(ManasSkillInstance instance) {
        if (this.shouldActiveTick()) return;
        if (instance.isTemporarySkill()) {
            this.markActiveTick();
            return;
        }

        for (int i = 0; i < instance.getModes(); i++) {
            if (instance.getCoolDown(i) > 0) {
                this.markActiveTick();
                return;
            }
        }
    }
}
