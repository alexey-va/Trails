package ru.ruscrafting.trails.service

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.floats.shouldBeExactly
import io.kotest.matchers.shouldBe
import java.util.UUID

class SpeedControllerTest :
    FreeSpec({
        "normal ground, settled boosts and unchanged resets do not resend player abilities" {
            val controller = SpeedController()
            val player = FakeSpeedTarget(walkSpeed = 0.2F)
            val online = mapOf(player.id to player)
            repeat(8) {
                controller.target(player, multiplier = 1.0)
                controller.tick(online, step = 0.006F)
            }
            controller.target(player, multiplier = 1.3)
            controller.restore(player)
            player.writes shouldBe 0
            controller.target(player, multiplier = 1.3)
            repeat(40) { controller.tick(online, step = 0.1F) }
            player.walkSpeed shouldBeExactly 0.26F
            player.writes shouldBe 1
            controller.restore(player)
            player.writes shouldBe 2
        }

        "hold speed during takeoff, apply the latest target on landing and always clean up on quit" {
            val controller = SpeedController()
            val player = FakeSpeedTarget(walkSpeed = 0.2F)
            val online = mapOf(player.id to player)
            controller.target(player, multiplier = 1.3)
            controller.tick(online, step = 0.01F)
            player.deferSpeedChange = true
            repeat(5) { controller.tick(online, step = 0.01F) }
            controller.target(player, multiplier = 1.0, immediate = true)
            repeat(5) { controller.tick(online, step = 0.01F) }
            player.writes shouldBe 1
            controller.isActive(player.id) shouldBe true
            player.deferSpeedChange = false
            controller.tick(online, step = 0.01F)
            player.walkSpeed shouldBeExactly 0.2F
            controller.isActive(player.id) shouldBe false
            controller.target(player, multiplier = 1.3)
            controller.tick(online, step = 0.01F)
            player.deferSpeedChange = true
            controller.restore(player)
            player.walkSpeed shouldBeExactly 0.2F
            controller.isActive(player.id) shouldBe false
        }

        "gradually boosts and restores the captured baseline" {
            val controller = SpeedController()
            val player = FakeSpeedTarget(walkSpeed = 0.3F)

            controller.target(player, multiplier = 1.5)
            controller.tick(mapOf(player.id to player), step = 0.05F)
            (kotlin.math.abs(player.walkSpeed - 0.35F) < 0.00001F) shouldBe true

            controller.restore(player)
            player.walkSpeed shouldBeExactly 0.3F
            controller.isActive(player.id) shouldBe false
        }

        "does not overwrite a speed changed by another plugin during restore" {
            val controller = SpeedController()
            val player = FakeSpeedTarget(walkSpeed = 0.2F)

            controller.target(player, multiplier = 1.5)
            controller.tick(mapOf(player.id to player), step = 0.1F)
            player.walkSpeed = 0.6F
            controller.restore(player)

            player.walkSpeed shouldBeExactly 0.6F
        }

        "adopts an external speed change as the new baseline" {
            val controller = SpeedController()
            val player = FakeSpeedTarget(walkSpeed = 0.2F)

            controller.target(player, multiplier = 1.5)
            controller.tick(mapOf(player.id to player), step = 0.1F)
            player.walkSpeed = 0.4F
            controller.tick(mapOf(player.id to player), step = 0.1F)

            player.walkSpeed shouldBeExactly 0.5F
            controller.restore(player)
            player.walkSpeed shouldBeExactly 0.4F
        }
    })

private class FakeSpeedTarget(
    override val id: UUID = UUID.randomUUID(),
    walkSpeed: Float,
) : WalkSpeedTarget {
    override var deferSpeedChange = false
    var writes = 0
    override var walkSpeed = walkSpeed
        set(value) {
            writes++
            field = value
        }
}
