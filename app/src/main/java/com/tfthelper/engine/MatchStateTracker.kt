package com.tfthelper.engine

import com.tfthelper.data.models.AssistantMode
import com.tfthelper.data.models.StreakState

/**
 * Thread-safe match state holder that tracks stage, HP, gold, level, streak,
 * locked comp, contested comps ("有同行"), bench components, equipped items,
 * and sound alert preference.
 */
class MatchStateTracker {

    data class Snapshot(
        val stage: String,
        val hp: Int,
        val gold: Int,
        val level: Int,
        val streak: StreakState,
        val lockedCompId: String?,
        val contestedCompIds: Set<String>,
        val ownedComponents: List<String>,
        val equippedItems: List<String>,
        val observedUnits: Set<String>,
        val mode: AssistantMode,
        val soundEnabled: Boolean
    )

    private val lock = Any()

    private var stage: String = "2-1"
    private var hp: Int = 100
    private var gold: Int = 10
    private var level: Int = 4
    private var streak: StreakState = StreakState.MIXED
    private var lockedCompId: String? = null
    private val contestedCompIds = linkedSetOf<String>()
    private val ownedComponents = mutableListOf<String>()
    private val equippedItems = mutableListOf<String>()
    private val observedUnits = linkedSetOf<String>()
    private var mode: AssistantMode = AssistantMode.IDLE
    private var soundEnabled: Boolean = true

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            stage = stage,
            hp = hp,
            gold = gold,
            level = level,
            streak = streak,
            lockedCompId = lockedCompId,
            contestedCompIds = contestedCompIds.toSet(),
            ownedComponents = ownedComponents.toList(),
            equippedItems = equippedItems.toList(),
            observedUnits = observedUnits.toSet(),
            mode = mode,
            soundEnabled = soundEnabled
        )
    }

    fun updateHud(newStage: String? = null, newHp: Int? = null, newGold: Int? = null, newLevel: Int? = null) = synchronized(lock) {
        if (!newStage.isNullOrBlank()) stage = newStage
        if (newHp != null) hp = newHp.coerceIn(1, 100)
        if (newGold != null) gold = newGold.coerceIn(0, 300)
        if (newLevel != null) level = newLevel.coerceIn(1, 10)
    }

    fun cycleStreak(): StreakState = synchronized(lock) {
        streak = when (streak) {
            StreakState.MIXED -> StreakState.WIN_STREAK
            StreakState.WIN_STREAK -> StreakState.LOSS_STREAK
            StreakState.LOSS_STREAK -> StreakState.MIXED
        }
        streak
    }

    fun setStreak(newStreak: StreakState) = synchronized(lock) {
        streak = newStreak
    }

    fun setLockedComp(compId: String?) = synchronized(lock) {
        lockedCompId = compId
    }

    fun toggleContested(compId: String): Boolean = synchronized(lock) {
        if (contestedCompIds.contains(compId)) {
            contestedCompIds.remove(compId)
            false
        } else {
            contestedCompIds.add(compId)
            true
        }
    }

    fun toggleSound(): Boolean = synchronized(lock) {
        soundEnabled = !soundEnabled
        soundEnabled
    }

    fun setMode(newMode: AssistantMode) = synchronized(lock) {
        mode = newMode
    }

    fun addComponent(componentId: String) = synchronized(lock) {
        if (ownedComponents.size < 12) {
            ownedComponents.add(componentId)
        }
    }

    fun mergeDetectedComponents(detected: List<String>) = synchronized(lock) {
        if (ownedComponents.isEmpty() && detected.isNotEmpty()) {
            ownedComponents.addAll(detected.take(10))
        }
    }

    fun removeComponent(componentId: String) = synchronized(lock) {
        ownedComponents.remove(componentId)
    }

    fun markItemCrafted(itemId: String, consumedComponents: List<String>) = synchronized(lock) {
        for (c in consumedComponents) {
            ownedComponents.remove(c)
        }
        equippedItems.add(itemId)
    }

    fun addObservedUnits(units: Collection<String>) = synchronized(lock) {
        observedUnits.addAll(units)
    }

    fun resetNewMatch() = synchronized(lock) {
        stage = "2-1"
        hp = 100
        gold = 10
        level = 4
        streak = StreakState.MIXED
        lockedCompId = null
        contestedCompIds.clear()
        ownedComponents.clear()
        equippedItems.clear()
        observedUnits.clear()
        mode = AssistantMode.IDLE
    }
}
