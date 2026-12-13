package ru.ruscrafting.trails.bukkit

import org.bukkit.entity.Player
import ru.ruscrafting.trails.service.WalkSpeedTarget
import java.util.UUID

class BukkitWalkSpeedTarget(
    val player: Player,
) : WalkSpeedTarget {
    override val id: UUID get() = player.uniqueId

    // A speed packet between the first jump and the flight toggle can undo the client's takeoff.
    // Keep the pending target until landing. This is a timing hint, never a permission check.
    @Suppress("DEPRECATION")
    override val deferSpeedChange: Boolean
        get() = player.allowFlight && (!player.isOnGround || player.isFlying)

    override var walkSpeed: Float
        get() = player.walkSpeed
        set(value) {
            player.walkSpeed = value
        }
}
