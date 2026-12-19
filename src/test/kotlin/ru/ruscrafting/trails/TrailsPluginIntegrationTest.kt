package ru.ruscrafting.trails

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.floats.shouldBeExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.Location
import org.bukkit.GameMode
import org.bukkit.NamespacedKey
import org.bukkit.block.BlockFace
import org.bukkit.block.Block
import org.bukkit.block.data.type.Slab
import org.bukkit.block.data.type.Stairs
import org.bukkit.block.Biome
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerPortalEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.permissions.PermissionDefault
import org.bukkit.persistence.PersistentDataType
import org.mockbukkit.mockbukkit.ServerMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.runtime.PaperNativeCleanupServiceProvider
import ru.ruscrafting.trails.bukkit.RoadNotice
import ru.ruscrafting.trails.bukkit.TrailToolKind
import ru.ruscrafting.trails.domain.TrailIdentity
import ru.ruscrafting.trails.integration.TrailsPlaceholderExpansion
import ru.ruscrafting.trails.storage.TrailBlockState
import ru.ruscrafting.trails.storage.TrailChunkCodec
import ru.ruscrafting.trails.storage.TrailBlockPosition
import java.nio.file.Files

class TrailsPluginIntegrationTest :
    FreeSpec({
        lateinit var server: ServerMock
        lateinit var plugin: TrailsPlugin
        lateinit var runtime: MockBukkitTestRuntime
        lateinit var nativeCleanup: PaperNativeCleanupServiceProvider

        beforeTest {
            runtime = MockBukkitTestRuntime.open()
            server = runtime.server
            val cleanupHost = runtime.createSimplePlugin("ArcCore")
            nativeCleanup = PaperNativeCleanupServiceProvider(cleanupHost)
            plugin = runtime.loadPlugin(TrailsPlugin::class.java)
            awaitTrailsReady(plugin, runtime)
        }

        afterTest {
            server.pluginManager.disablePlugin(plugin)
            plugin.drained().awaitTrails(server)
            nativeCleanup.close()
            runtime.close()
        }

        "loads, toggles preferences through the command, and disables cleanly" {
            val player = server.addPlayer("Alexey")
            plugin.trailsEnabled(player.uniqueId) shouldBe true

            server.dispatchCommand(player, "paths off") shouldBe true

            plugin.trailsEnabled(player.uniqueId) shouldBe false
        }

        "commands control personal boost and another player's trails" {
            val admin = server.addPlayer("Admin")
            val target = server.addPlayer("Target")
            admin.isOp = true

            server.dispatchCommand(admin, "trails boost off") shouldBe true
            plugin.boostEnabled(admin.uniqueId) shouldBe false
            server.dispatchCommand(admin, "trails off Target") shouldBe true
            plugin.trailsEnabled(target.uniqueId) shouldBe false
            server.dispatchCommand(server.consoleSender, "trails on Target") shouldBe true
            plugin.trailsEnabled(target.uniqueId) shouldBe true
        }

        "tab completion exposes only routes allowed for the sender" {
            val regular = server.addPlayer("RegularCompleter")
            val admin = server.addPlayer("AdminCompleter").also { it.isOp = true }

            val regularRoutes = server.getCommandTabComplete(regular, "trails ")
            regularRoutes shouldContain "on"
            regularRoutes shouldContain "boost"
            regularRoutes shouldNotContain "reload"
            regularRoutes shouldNotContain "build"
            regularRoutes shouldNotContain "debug"
            regularRoutes shouldNotContain "road"
            server.getCommandTabComplete(regular, "trails debug inspect ") shouldBe emptyList()
            server.getCommandTabComplete(regular, "trails debug pulse 5 ") shouldBe emptyList()

            val adminRoutes = server.getCommandTabComplete(admin, "trails ")
            adminRoutes shouldContain "reload"
            adminRoutes shouldContain "build"
            adminRoutes shouldNotContain "debug"
            adminRoutes shouldContain "admin"
            adminRoutes shouldContain "qa"
            regularRoutes shouldNotContain "admin"
            regularRoutes shouldNotContain "qa"
            adminRoutes shouldNotContain "road"
            server.getCommandTabComplete(admin, "trails build start ") shouldContain "rustic"
            server.getCommandTabComplete(admin, "trails build list ") shouldContain "forest_walk"
            server.getCommandTabComplete(admin, "trails debug ") shouldBe emptyList()
            server.getCommandTabComplete(admin, "paths dEbUg pulse 5 ") shouldBe emptyList()
            server.getCommandTabComplete(admin, "trails qa ") shouldContain "stats"

            server.dispatchCommand(admin, "trails road list rustic") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(admin.nextComponentMessage())) shouldContain
                "Invalid command arguments"
        }

        "road protection bypass is granted to operators but not regular builders by default" {
            server.pluginManager.getPermission("trails.roads.bypass-protection")?.default shouldBe PermissionDefault.OP
            server.addPlayer("RegularRoadBuilder").hasPermission("trails.roads.bypass-protection") shouldBe false
            server.addPlayer("OperatorRoadBuilder").also { it.isOp = true }
                .hasPermission("trails.roads.bypass-protection") shouldBe true
        }

        "road use permission exposes only the player's own session" {
            server.pluginManager.getPermission("trails.roads.use")?.default shouldBe PermissionDefault.FALSE
            server.pluginManager.getPermission("trails.roads.manage")?.default shouldBe PermissionDefault.OP
            val roadUser = server.addPlayer("RoadUser")
            val target = server.addPlayer("OtherRoadUser")
            roadUser.addAttachment(plugin, "trails.roads.use", true)

            server.getCommandTabComplete(roadUser, "trails ") shouldContain "build"
            server.getCommandTabComplete(roadUser, "trails build status ") shouldNotContain target.name
            server.dispatchCommand(roadUser, "trails build list footpath") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(roadUser.nextComponentMessage())) shouldContain "footpath"

            server.dispatchCommand(roadUser, "trails build status ${target.name}") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(roadUser.nextComponentMessage())) shouldContain
                "permission to change another player"

            val manager = server.addPlayer("RoadManager").also { it.isOp = true }
            server.getCommandTabComplete(manager, "trails build status ") shouldContain target.name
        }

        "road list command renders the localized description for a selected profile" {
            val admin = server.addPlayer("RoadCatalogAdmin")
            admin.isOp = true

            server.dispatchCommand(admin, "trails build list lantern_lane") shouldBe true

            val description = PlainTextComponentSerializer.plainText().serialize(checkNotNull(admin.nextComponentMessage()))
            description shouldContain "lantern_lane"
            description shouldContain "12"
        }

        "the legacy PlaceholderAPI value reflects the effective trail toggle" {
            val player = server.addPlayer("PlaceholderUser")
            val expansion = TrailsPlaceholderExpansion(plugin)

            expansion.onRequest(player, "toggled_on") shouldBe "true"
            plugin.setTrailsEnabled(player.uniqueId, false)
            expansion.onRequest(player, "TOGGLED_ON") shouldBe "false"
            expansion.onRequest(player, "unknown") shouldBe ""
        }

        "reload registers the configured runtime command alias" {
            val player = server.addPlayer("LegacyCommandUser")
            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            Files.writeString(
                configPath,
                Files.readString(configPath).replace("  localized-alias: ''", "  localized-alias: footpaths"),
            )

            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            player.isOp = true
            server.getCommandTabComplete(player, "footpaths deb") shouldBe emptyList()
            server.dispatchCommand(player, "footpaths debug") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(player.nextComponentMessage())) shouldContain "permission"
            server.dispatchCommand(player, "footpaths off") shouldBe true
            plugin.trailsEnabled(player.uniqueId) shouldBe false
        }

        "reload is transactional and does not accumulate repeating tasks" {
            plugin.nativeWork().call({ true }) {}.awaitTrails(server)
            val initialTasks = server.scheduler.pendingTasks.count { it.owner == plugin }
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            plugin.nativeWork().call({ true }) {}.awaitTrails(server)
            server.scheduler.pendingTasks.count { it.owner == plugin } shouldBe initialTasks

            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            val invalid = Files.readString(configPath).replace("  update-interval-ticks: 1", "  update-interval-ticks: 0")
            Files.writeString(configPath, invalid)

            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isFailure shouldBe true
            plugin.settings.speedBoostInterval shouldBe 1L
            plugin.nativeWork().call({ true }) {}.awaitTrails(server)
            server.scheduler.pendingTasks.count { it.owner == plugin } shouldBe initialTasks
        }

        "reload keeps the active task set when a replacement interval overflows" {
            plugin.nativeWork().call({ true }) {}.awaitTrails(server)
            val initialTasks = server.scheduler.pendingTasks.count { it.owner == plugin }
            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            Files.writeString(
                configPath,
                Files.readString(configPath).replace(
                    "  player-preferences-save-interval-minutes: 5",
                    "  player-preferences-save-interval-minutes: ${Long.MAX_VALUE}",
                ),
            )

            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isFailure shouldBe true

            plugin.settings.saveIntervalMinutes shouldBe 5L
            plugin.nativeWork().call({ true }) {}.awaitTrails(server)
            server.scheduler.pendingTasks.count { it.owner == plugin } shouldBe initialTasks
        }

        "five successful walks advance the default DirtPath and preserve block state" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("Walker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            plugin.debugInspect(block) shouldContain "trail=DirtPath"

            repeat(5) { plugin.handleMovement(player, block) }

            plugin.debugInspect(block) shouldContain "stage=1 walks=0"
            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block)?.identity?.serialize() shouldBe "DirtPath:1"
            plugin.inspectTrail(block)?.walks shouldBe 0
            block.chunk.persistentDataContainer.has(
                NamespacedKey(plugin, "block_states_v1"),
                PersistentDataType.BYTE_ARRAY,
            ) shouldBe false

            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (!block.chunk.persistentDataContainer.has(
                    NamespacedKey(plugin, "block_states_v1"), PersistentDataType.BYTE_ARRAY,
                ) && System.nanoTime() < deadline) {
                server.scheduler.performOneTick()
                Thread.sleep(5)
            }

            block.chunk.persistentDataContainer.has(
                NamespacedKey(plugin, "block_states_v1"),
                PersistentDataType.BYTE_ARRAY,
            ) shouldBe true
        }

        "five movements queued before cold metadata readiness retain every walk" {
            val world = server.addSimpleWorld("cold_walks")
            val player = server.addPlayer("ColdWalker")
            val block = world.getBlockAt(0, 64, 0).also { it.type = Material.GRASS_BLOCK; it.biome = Biome.THE_VOID }
            world.loadChunk(0, 0)
            player.teleport(Location(world, 0.5, 65.0, 0.5))

            repeat(5) { plugin.handleMovement(player, block) }
            plugin.awaitTrailData(block.chunk).awaitTrails(server)

            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block) shouldBe TrailBlockState(TrailIdentity("DirtPath", 1), 0)
        }

        "cold trusted force preserves its request world and discards work after that player changes worlds" {
            val targetWorld = server.addSimpleWorld("force_targets")
            val player = server.addPlayer("RemoteTrustedForce")
            val target = targetWorld.getBlockAt(0, 64, 0).also { it.type = Material.GRASS_BLOCK; it.biome = Biome.THE_VOID }
            targetWorld.loadChunk(0, 0)
            plugin.forceTrail(player, target)
            plugin.awaitTrailData(target.chunk).awaitTrails(server)
            target.type shouldBe Material.DIRT

            val stale = targetWorld.getBlockAt(16, 64, 0).also { it.type = Material.GRASS_BLOCK; it.biome = Biome.THE_VOID }
            targetWorld.loadChunk(1, 0)
            plugin.forceTrail(player, stale)
            val destination = server.addSimpleWorld("force_destination")
            player.teleport(Location(destination, 0.5, 65.0, 0.5))
            plugin.awaitTrailData(stale.chunk).awaitTrails(server)
            stale.type shouldBe Material.GRASS_BLOCK
            plugin.inspectTrail(stale) shouldBe null
        }

        "a plains surface selects the biome-specific MeadowPath" {
            val world = server.addSimpleWorld("meadow_world")
            val player = server.addPlayer("MeadowWalker")
            val block = world.getBlockAt(0, 64, 0).also {
                it.type = Material.GRASS_BLOCK
                it.biome = Biome.PLAINS
            }
            block.warmFixture(plugin)
            plugin.debugInspect(block) shouldContain "trail=MeadowPath"

            repeat(6) { plugin.handleMovement(player, block) }

            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block) shouldBe TrailBlockState(TrailIdentity("MeadowPath", 1), 0)
        }

        "distinct environments select desert beach snow badlands and mushroom paths" {
            val world = server.addSimpleWorld("biome_paths")
            val cases =
                listOf(
                    Triple(Material.SAND, Biome.DESERT, "DesertPath"),
                    Triple(Material.SAND, Biome.BEACH, "BeachPath"),
                    Triple(Material.GRASS_BLOCK, Biome.SNOWY_PLAINS, "SnowPath"),
                    Triple(Material.RED_SAND, Biome.BADLANDS, "BadlandsPath"),
                    Triple(Material.MYCELIUM, Biome.MUSHROOM_FIELDS, "MushroomPath"),
                    Triple(Material.SAND, Biome.THE_VOID, "SandPath"),
                )

            cases.forEachIndexed { index, (material, biome, expected) ->
                val block = world.getBlockAt(index, 64, 0).also {
                    it.type = material
                    it.biome = biome
                }
                block.warmFixture(plugin)
                plugin.debugInspect(block) shouldContain "trail=$expected"
            }
        }

        "the registered movement listener adapts block changes into trail progress" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("EventWalker")
            val from = Location(world, 0.5, 65.0, 0.5)
            val to = Location(world, 1.5, 65.0, 0.5)
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            player.teleport(from)

            repeat(5) {
                server.pluginManager.callEvent(PlayerMoveEvent(player, from, to))
            }

            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block) shouldBe TrailBlockState(TrailIdentity("DirtPath", 1), 0)
        }

        "the registered movement listener ignores cancelled movement" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("CancelledWalker")
            val from = Location(world, 0.5, 65.0, 0.5)
            val to = Location(world, 1.5, 65.0, 0.5)
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            player.teleport(from)

            repeat(5) {
                server.pluginManager.callEvent(PlayerMoveEvent(player, from, to).also { event -> event.isCancelled = true })
            }

            block.type shouldBe Material.GRASS_BLOCK
            plugin.inspectTrail(block) shouldBe null
        }

        "disable with a pending chunk capture preserves dirty PDC and retires the capture without errors" {
            val world = server.addSimpleWorld("shutdown")
            val player = server.addPlayer("ShutdownWalker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            plugin.forceTrail(player, block)
            val latest = requireNotNull(plugin.inspectTrail(block))
            val cold = world.getChunkAt(4, 0)
            val key = NamespacedKey(plugin, "block_states_v1")
            val original = TrailChunkCodec.encode(mapOf(TrailBlockPosition.pack(1, 64, 0) to TrailBlockState(null, 9)))
            cold.persistentDataContainer.set(key, PersistentDataType.BYTE_ARRAY, original)
            val pending = plugin.awaitTrailData(cold)
            // Admit the capture to the native queue, but do not execute its next tick.
            server.scheduler.performTicks(1)
            pending.isDone shouldBe false
            val warnings = plugin.captureTrailWarnings {
                server.pluginManager.disablePlugin(plugin)
                plugin.drained().awaitTrails(server)
            }
            pending.isCompletedExceptionally shouldBe true
            val stored = requireNotNull(block.chunk.persistentDataContainer.get(key, PersistentDataType.BYTE_ARRAY))
            TrailChunkCodec.decode(stored)[TrailBlockPosition.pack(0, 64, 0)] shouldBe latest
            cold.persistentDataContainer.get(key, PersistentDataType.BYTE_ARRAY) shouldBe original
            warnings shouldNotContain "Could not prepare trail chunk"
            warnings shouldNotContain "Trail decay cycle failed"
        }

        "teleport and plugin shutdown restore managed speed and cancel runtime tasks" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("BoostedWalker")
            val location = Location(world, 0.5, 65.0, 0.5)
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            player.teleport(location)
            player.walkSpeed = 0.2F
            plugin.forceTrail(player, block)

            plugin.handleMovement(player, block, createTrail = false)
            server.scheduler.performTicks(1)
            player.walkSpeed shouldNotBe 0.2F

            server.pluginManager.callEvent(PlayerTeleportEvent(player, location, location.clone().add(4.0, 0.0, 0.0)))
            player.walkSpeed shouldBeExactly 0.2F

            plugin.handleMovement(player, block, createTrail = false)
            server.scheduler.performTicks(1)
            player.walkSpeed shouldNotBe 0.2F

            server.pluginManager.disablePlugin(plugin)

            player.walkSpeed shouldBeExactly 0.2F
            server.scheduler.pendingTasks.none { it.owner == plugin } shouldBe true
        }

        "portal and world-change events dispatched through their own handler lists clear road sessions and speed" {
            val world = server.addSimpleWorld("portal_world")
            val destination = server.addSimpleWorld("portal_destination")
            val player = server.addPlayer("PortalBuilder").also { it.isOp = true }
            val location = Location(world, 0.5, 65.0, 0.5)
            for (x in 0..4) world.getBlockAt(x, 64, 0).fallbackGrass(plugin)
            world.loadChunk(0, 0)
            player.teleport(location)
            Files.writeString(
                plugin.dataFolder.toPath().resolve("roads.yml"),
                Files.readString(plugin.dataFolder.toPath().resolve("roads.yml"))
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [portal_world]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            fun startManagedState() {
                plugin.roadStart(player, "footpath").message shouldBe "messages.roadStarted"
                plugin.captureRoadMovement(player, Location(world, 3.5, 65.0, 0.5)) shouldBe true
                val trailBlock = world.getBlockAt(0, 64, 0)
                plugin.forceTrail(player, trailBlock)
                plugin.handleMovement(player, trailBlock, createTrail = false)
                server.scheduler.performTicks(1)
                player.walkSpeed shouldNotBe 0.2F
            }

            player.walkSpeed = 0.2F
            startManagedState()
            server.pluginManager.callEvent(
                PlayerPortalEvent(player, location, Location(destination, 0.5, 65.0, 0.5), PlayerTeleportEvent.TeleportCause.NETHER_PORTAL),
            )
            plugin.roadStatus(player).message shouldBe "messages.roadStatusIdle"
            player.walkSpeed shouldBeExactly 0.2F

            startManagedState()
            server.pluginManager.callEvent(PlayerChangedWorldEvent(player, world))
            plugin.roadStatus(player).message shouldBe "messages.roadStatusIdle"
            player.walkSpeed shouldBeExactly 0.2F
        }

        "registered chunk unload cleanup forgets only that chunk's activity" {
            val world = server.addSimpleWorld("activity_world")
            val otherWorld = server.addSimpleWorld("other_activity_world")
            val player = server.addPlayer("ActivityWalker")
            val unloaded = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            val neighbour = world.getBlockAt(16, 64, 0).fallbackGrass(plugin)
            val otherWorldBlock = otherWorld.getBlockAt(0, 64, 0).fallbackGrass(plugin)

            plugin.forceTrail(player, unloaded)
            plugin.forceTrail(player, neighbour)
            plugin.forceTrail(player, otherWorldBlock)
            plugin.lastTrailActivity(unloaded) shouldNotBe null
            plugin.lastTrailActivity(neighbour) shouldNotBe null
            plugin.lastTrailActivity(otherWorldBlock) shouldNotBe null

            runtime.callEvent(ChunkUnloadEvent(unloaded.chunk, true))

            plugin.lastTrailActivity(unloaded) shouldBe null
            plugin.lastTrailActivity(neighbour) shouldNotBe null
            plugin.lastTrailActivity(otherWorldBlock) shouldNotBe null
        }

        "bukkit-event protection fires only for the material transition and respects cancellation" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("ProtectedWalker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            var changeCalls = 0
            var placeCalls = 0
            val listener = object : Listener {}
            server.pluginManager.registerEvent(
                EntityChangeBlockEvent::class.java,
                listener,
                EventPriority.NORMAL,
                { _, raw ->
                    val event = raw as EntityChangeBlockEvent
                    changeCalls++
                    event.entity shouldBe player
                    event.block shouldBe block
                    event.to shouldBe Material.DIRT
                },
                plugin,
            )
            server.pluginManager.registerEvent(
                BlockPlaceEvent::class.java,
                listener,
                EventPriority.NORMAL,
                { _, raw ->
                    val event = raw as BlockPlaceEvent
                    placeCalls++
                    event.player shouldBe player
                    event.block shouldBe block
                    event.itemInHand.type shouldBe Material.DIRT
                    event.isCancelled = true
                },
                plugin,
            )

            repeat(4) { plugin.handleMovement(player, block) }
            changeCalls shouldBe 0
            placeCalls shouldBe 0
            plugin.inspectTrail(block)?.walks shouldBe 4

            plugin.handleMovement(player, block)

            changeCalls shouldBe 1
            placeCalls shouldBe 1
            block.type shouldBe Material.GRASS_BLOCK
            plugin.inspectTrail(block)?.identity?.serialize() shouldBe "DirtPath:0"
            plugin.inspectTrail(block)?.walks shouldBe 4
        }

        "bukkit-event protection treats canBuild false as a veto" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("BuildDeniedWalker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            val listener = object : Listener {}
            server.pluginManager.registerEvent(
                BlockPlaceEvent::class.java,
                listener,
                EventPriority.NORMAL,
                { _, raw -> (raw as BlockPlaceEvent).setBuild(false) },
                plugin,
            )

            repeat(5) { plugin.handleMovement(player, block) }

            block.type shouldBe Material.GRASS_BLOCK
            plugin.inspectTrail(block)?.identity?.serialize() shouldBe "DirtPath:0"
            plugin.inspectTrail(block)?.walks shouldBe 4
        }

        "creation respects the personal toggle, sneak bypass, and enabled worlds" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("CarefulWalker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)

            plugin.setTrailsEnabled(player.uniqueId, false)
            repeat(5) { plugin.handleMovement(player, block) }
            plugin.inspectTrail(block) shouldBe null

            plugin.setTrailsEnabled(player.uniqueId, true)
            player.isSneaking = true
            repeat(5) { plugin.handleMovement(player, block) }
            plugin.inspectTrail(block) shouldBe null

            player.isSneaking = false
            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            Files.writeString(
                configPath,
                Files.readString(configPath)
                    .replace("  mode: all", "  mode: allowlist")
                    .replace("  names: []", "  names: [survival]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            repeat(5) { plugin.handleMovement(player, block) }
            plugin.inspectTrail(block) shouldBe null
        }

        "permission-gated creation requires trails.create-trails" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("PermittedWalker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            Files.writeString(
                configPath,
                Files.readString(configPath).replace(
                    "  require-permission: false",
                    "  require-permission: true",
                ),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            repeat(5) { plugin.handleMovement(player, block) }
            plugin.inspectTrail(block) shouldBe null

            player.addAttachment(plugin, "trails.create-trails", true)
            repeat(5) { plugin.handleMovement(player, block) }
            block.type shouldBe Material.DIRT
        }

        "permission-gated boost requires trails.boost" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("BoostPermissionWalker")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            Files.writeString(
                configPath,
                Files.readString(configPath).replace(
                    "speed-boost:\n  require-permission: false",
                    "speed-boost:\n  require-permission: true",
                ),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            player.walkSpeed = 0.2F
            plugin.forceTrail(player, block)

            plugin.handleMovement(player, block, createTrail = false)
            server.scheduler.performTicks(1)
            player.walkSpeed shouldBeExactly 0.2F

            player.addAttachment(plugin, "trails.boost", true)
            plugin.handleMovement(player, block, createTrail = false)
            server.scheduler.performTicks(1)
            player.walkSpeed shouldNotBe 0.2F
        }

        "the trail tool advances immediately and block breaking clears persisted state" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("Builder")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)

            plugin.forceTrail(player, block)
            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block)?.identity?.serialize() shouldBe "DirtPath:1"

            server.pluginManager.callEvent(BlockBreakEvent(block, player))
            plugin.awaitTrailData(block.chunk).awaitTrails(server)
            plugin.inspectTrail(block) shouldBe null
        }

        "a retracting sticky piston moves persisted trail state toward the piston" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("PistonWalker")
            val piston = world.getBlockAt(0, 64, 0).also { it.type = Material.STICKY_PISTON }
            val destination = world.getBlockAt(1, 64, 0)
            val source = world.getBlockAt(2, 64, 0).fallbackGrass(plugin)
            plugin.forceTrail(player, source)
            val state = plugin.inspectTrail(source)

            server.pluginManager.callEvent(
                BlockPistonRetractEvent(piston, listOf(source), BlockFace.EAST),
            )

            plugin.inspectTrail(source) shouldBe null
            plugin.inspectTrail(destination) shouldBe state
        }

        "natural material decay fires BlockFadeEvent and respects cancellation" {
            val world = server.addSimpleWorld("world")
            val player = server.addPlayer("DecayGuard")
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)
            plugin.forceTrail(player, block)
            block.type shouldBe Material.DIRT
            val listener = object : Listener {}
            server.pluginManager.registerEvent(
                BlockFadeEvent::class.java,
                listener,
                EventPriority.NORMAL,
                { _, raw -> (raw as BlockFadeEvent).isCancelled = true },
                plugin,
            )

            plugin.decayBlock(block) shouldBe false

            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block)?.identity?.serialize() shouldBe "DirtPath:1"
        }

        "only tagged command-issued tools trigger trail actions" {
            val world = server.addSimpleWorld("world")
            val admin = server.addPlayer("ToolAdmin")
            admin.isOp = true
            val block = world.getBlockAt(0, 64, 0).fallbackGrass(plugin)

            val ordinaryInteraction =
                PlayerInteractEvent(
                    admin,
                    Action.RIGHT_CLICK_BLOCK,
                    ItemStack(Material.IRON_SHOVEL),
                    block,
                    BlockFace.UP,
                    EquipmentSlot.HAND,
                )
            server.pluginManager.callEvent(ordinaryInteraction)
            ordinaryInteraction.useInteractedBlock() shouldNotBe Event.Result.DENY
            plugin.inspectTrail(block) shouldBe null

            server.dispatchCommand(admin, "trails give advance") shouldBe true
            val tagged = admin.inventory.contents.filterNotNull().single { plugin.toolKind(it) == TrailToolKind.ADVANCE }
            val advanceInteraction =
                PlayerInteractEvent(
                    admin,
                    Action.RIGHT_CLICK_BLOCK,
                    tagged,
                    block,
                    BlockFace.UP,
                    EquipmentSlot.HAND,
                )
            server.pluginManager.callEvent(advanceInteraction)

            advanceInteraction.useInteractedBlock() shouldBe Event.Result.DENY
            advanceInteraction.useItemInHand() shouldBe Event.Result.DENY
            block.type shouldBe Material.DIRT
            plugin.inspectTrail(block)?.identity?.serialize() shouldBe "DirtPath:1"

            server.dispatchCommand(admin, "trails give inspect") shouldBe true
            val inspection = admin.inventory.contents.filterNotNull().single { plugin.toolKind(it) == TrailToolKind.INSPECT }
            val inspectInteraction =
                PlayerInteractEvent(
                    admin,
                    Action.RIGHT_CLICK_BLOCK,
                    inspection,
                    block,
                    BlockFace.UP,
                    EquipmentSlot.HAND,
                )
            server.pluginManager.callEvent(inspectInteraction)
            inspectInteraction.useInteractedBlock() shouldBe Event.Result.DENY
            inspectInteraction.useItemInHand() shouldBe Event.Result.DENY
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(admin.nextActionBar())).let { actionbar ->
                actionbar shouldContain "Common trail"
                actionbar shouldContain "0/5"
            }
        }

        "give command requires permission and can target an online player" {
            val regular = server.addPlayer("Regular")
            val target = server.addPlayer("ToolTarget")

            server.dispatchCommand(regular, "trails give inspect") shouldBe true
            regular.inventory.contents.filterNotNull().size shouldBe 0

            server.dispatchCommand(server.consoleSender, "trails give inspect ToolTarget") shouldBe true
            target.inventory.contents.filterNotNull().single().let(plugin::toolKind) shouldBe TrailToolKind.INSPECT
        }

        "only the local console can read a bounded snapshot and repeated reads do not touch the trail" {
            val admin = server.addPlayer("TrailAdmin").also { it.isOp = true }
            val tester = server.addPlayer("TrailTester").also { it.addAttachment(plugin, "trails.debug", true) }
            val observer = server.addPlayer("TrailObserver").also { it.addAttachment(plugin, "trails.admin", true) }
            val plain = PlainTextComponentSerializer.plainText()
            val block = admin.world.getBlockAt(4, 64, 3).also { it.type = Material.GRASS_BLOCK }
            admin.teleport(Location(admin.world, 4.5, 65.0, 3.5))
            for (player in listOf(admin, tester, observer)) {
                for (line in listOf("paths DeBuG", "trails debug pulse 5", "paths debug stats", "trails debug invalid")) {
                    server.dispatchCommand(player, line) shouldBe true
                    plain.serialize(checkNotNull(player.nextComponentMessage())) shouldContain "permission"
                }
                server.getCommandTabComplete(player, "paths de") shouldBe emptyList()
            }
            server.dispatchCommand(tester, "paths admin") shouldBe true
            plain.serialize(checkNotNull(tester.nextComponentMessage())) shouldContain "permission"
            server.getCommandTabComplete(tester, "paths qa ") shouldContain "inspect"
            server.dispatchCommand(observer, "paths ADMIN") shouldBe true
            plain.serialize(checkNotNull(observer.nextComponentMessage())) shouldContain "Roads disabled"
            observer.nextComponentMessage() shouldBe null
            server.dispatchCommand(admin, "trails admin") shouldBe true
            val summary = List(4) { plain.serialize(checkNotNull(admin.nextComponentMessage())) }.joinToString("\n")
            summary shouldContain "/trails status"
            summary shouldContain "/trails validate"
            summary shouldContain "/trails reload"
            summary shouldNotContain "debug"
            val console = server.consoleSender
            server.getCommandTabComplete(console, "trails de") shouldContain "debug"
            fun snapshot(): String {
                server.dispatchCommand(console, "paths DeBuG") shouldBe true
                return plain.serialize(checkNotNull(console.nextComponentMessage()))
            }
            val before = snapshot()
            for (field in listOf("action=snapshot", "version=${plugin.pluginMeta.version}", "ready=true", "storage=up",
                "pending_operations=", "dirty_chunks=", "movement_samples=", "road_sessions=0", "CoreProtect=")) before shouldContain field
            before shouldNotContain admin.name
            before shouldNotContain "scan_limit"
            server.dispatchCommand(console, "trails debug pulse 10 TrailAdmin") shouldBe true
            plain.serialize(checkNotNull(console.nextComponentMessage())) shouldContain "Invalid command arguments"
            snapshot() shouldBe before
            block.type shouldBe Material.GRASS_BLOCK
            server.dispatchCommand(console, "trails admin") shouldBe true
            plain.serialize(checkNotNull(console.nextComponentMessage())) shouldContain "Roads disabled"
        }

        "QA commands support player-relative and console-coordinate inspection" {
            val world = server.addSimpleWorld("debug_world")
            val regular = server.addPlayer("DebugRegular")
            val admin = server.addPlayer("DebugAdmin").also { it.isOp = true }
            val block = world.getBlockAt(4, 64, -3).fallbackGrass(plugin)
            admin.teleport(Location(world, 4.5, 65.0, -2.5))

            server.dispatchCommand(regular, "trails qa inspect") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(regular.nextComponentMessage())) shouldContain
                "permission"
            server.dispatchCommand(regular, "trails qa stats") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(regular.nextComponentMessage())) shouldContain
                "permission"

            server.dispatchCommand(admin, "trails qa inspect") shouldBe true
            val playerInspect = PlainTextComponentSerializer.plainText().serialize(awaitTrailsMessage(server, admin::nextComponentMessage))
            playerInspect shouldContain "TRAILS_DEBUG action=inspect"
            playerInspect shouldContain "world=debug_world"
            playerInspect shouldContain "x=4 y=64 z=-3"

            server.dispatchCommand(server.consoleSender, "trails qa pulse 5 DebugAdmin") shouldBe true
            val pulse = PlainTextComponentSerializer.plainText().serialize(awaitTrailsMessage(server, server.consoleSender::nextComponentMessage))
            pulse shouldContain "TRAILS_DEBUG action=pulse pulses=5"
            block.type shouldBe Material.DIRT

            server.dispatchCommand(server.consoleSender, "trails qa inspect debug_world 4 64 -3") shouldBe true
            val consoleInspect = PlainTextComponentSerializer.plainText().serialize(awaitTrailsMessage(server, server.consoleSender::nextComponentMessage))
            consoleInspect shouldContain "trail=DirtPath"
            consoleInspect shouldContain "stage=1"

            server.dispatchCommand(server.consoleSender, "trails qa pulse 101 DebugAdmin") shouldBe true
            PlainTextComponentSerializer.plainText().serialize(checkNotNull(server.consoleSender.nextComponentMessage())) shouldContain
                "error=count_out_of_range"

            server.dispatchCommand(server.consoleSender, "trails qa stats") shouldBe true
            val stats = PlainTextComponentSerializer.plainText().serialize(checkNotNull(server.consoleSender.nextComponentMessage()))
            stats shouldContain "TRAILS_DEBUG action=stats"
            stats shouldContain "tracked=1"
            stats shouldContain "scan_truncated=false"
            stats shouldContain "movement_samples=5"
            stats shouldContain "protection_vetoes=0"
            stats shouldContain "stages=DirtPath:1:1"
        }

        "status and validate commands expose the active v4 configuration" {
            val admin = server.addPlayer("StatusAdmin")
            admin.isOp = true

            server.dispatchCommand(admin, "trails status") shouldBe true
            server.dispatchCommand(admin, "trails validate") shouldBe true
        }

        "roads preview is client-only until commit and undo restores exact blocks" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("RoadBuilder")
            admin.isOp = true
            for (x in -2..10) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
            }
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            Files.writeString(configPath, Files.readString(configPath).replace("locale: en-US", "locale: ru-RU"))
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            server.dispatchCommand(admin, "trails build start rustic") shouldBe true
            val startMessage = PlainTextComponentSerializer.plainText().serialize(checkNotNull(admin.nextComponentMessage()))
            startMessage shouldContain "Предпросмотр дороги rustic включён"
            startMessage shouldContain "/trails build commit, чтобы принять изменения"
            admin.nextComponentMessage() shouldBe null
            plugin.captureRoadMovement(admin, Location(world, 8.5, 65.0, 0.5)) shouldBe true
            server.scheduler.performTicks(5)
            world.getBlockAt(4, 64, 0).type shouldBe Material.GRASS_BLOCK

            server.dispatchCommand(admin, "trails build commit") shouldBe true
            admin.awaitTrailsMessage(server, "Применено блоков дороги:")
            setOf(Material.DIRT_PATH, Material.COARSE_DIRT) shouldContain world.getBlockAt(4, 64, 0).type
            plugin.inspectTrail(world.getBlockAt(4, 64, 0))?.walks shouldBe 0

            server.dispatchCommand(admin, "trails build undo") shouldBe true
            admin.awaitTrailsMessage(server, "Восстановлено блоков последней дороги:")
            world.getBlockAt(4, 64, 0).type shouldBe Material.GRASS_BLOCK
            plugin.inspectTrail(world.getBlockAt(4, 64, 0)) shouldBe null

            server.dispatchCommand(admin, "trails build start rustic") shouldBe true
            plugin.captureRoadMovement(admin, Location(world, 1.5, 65.0, 0.5)) shouldBe true
            server.dispatchCommand(admin, "trails build commit") shouldBe true
            admin.awaitTrailsMessage(server, "Применено блоков дороги:")
            val committedSideMaterial = world.getBlockAt(1, 64, 1).type
            world.getBlockAt(1, 64, 0).type = Material.STONE

            server.dispatchCommand(admin, "trails build undo") shouldBe true
            admin.awaitTrailsMessage(server, "Откат остановлен: хотя бы один блок дороги изменили после применения.")

            world.getBlockAt(1, 64, 0).type shouldBe Material.STONE
            world.getBlockAt(1, 64, 1).type shouldBe committedSideMaterial
        }

        "road commit replans an intervening ordinary block change and undo restores the current snapshot" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val builder = server.addPlayer("SnapshotRoadBuilder")
            builder.addAttachment(plugin, "trails.roads.manage", true)
            for (x in 0..3) world.getBlockAt(x, 64, 0).type = Material.STONE
            world.loadChunk(0, 0)
            builder.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(builder, "footpath")
            plugin.captureRoadMovement(builder, Location(world, 2.5, 65.0, 0.5))
            plugin.roadStatus(builder)
            world.getBlockAt(1, 64, 0).type = Material.DIRT
            plugin.captureRoadMovement(builder, Location(world, 3.5, 65.0, 0.5))

            plugin.roadCommit(builder).awaitTrails(server).message shouldBe "messages.roadCommitted"
            world.getBlockAt(1, 64, 0).type shouldBe Material.DIRT_PATH
            plugin.roadUndo(builder).awaitTrails(server).message shouldBe "messages.roadUndone"
            world.getBlockAt(1, 64, 0).type shouldBe Material.DIRT
        }

        "road commit reloads a previewed chunk before rebuilding the current plan" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val builder = server.addPlayer("UnloadedRoadBuilder")
            builder.addAttachment(plugin, "trails.roads.manage", true)
            for (x in 14..18) world.getBlockAt(x, 64, 0).type = Material.STONE
            world.loadChunk(0, 0)
            world.loadChunk(1, 0)
            builder.teleport(Location(world, 14.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(builder, "footpath")
            plugin.captureRoadMovement(builder, Location(world, 18.5, 65.0, 0.5))
            plugin.roadStatus(builder)
            world.unloadChunk(1, 0) shouldBe true

            plugin.roadCommit(builder).awaitTrails(server).message shouldBe "messages.roadCommitted"
            world.getBlockAt(17, 64, 0).type shouldBe Material.DIRT_PATH
        }

        "roads can commit decorative profiles that are not natural trail stages" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("StoneRoadBuilder")
            admin.isOp = true
            for (x in -2..4) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
            }
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            server.dispatchCommand(admin, "trails build start cobblestone") shouldBe true
            plugin.captureRoadMovement(admin, Location(world, 3.5, 65.0, 0.5)) shouldBe true
            server.dispatchCommand(admin, "trails build commit") shouldBe true
            admin.awaitTrailsMessage(server, "Committed ")

            setOf(Material.STONE_BRICKS, Material.CRACKED_STONE_BRICKS) shouldContain world.getBlockAt(2, 64, 0).type
            setOf(Material.COBBLESTONE, Material.MOSSY_COBBLESTONE) shouldContain world.getBlockAt(2, 64, 1).type
            plugin.inspectTrail(world.getBlockAt(2, 64, 0)) shouldBe TrailBlockState(null, 0)
        }

        "safe-solid roads repaint ordinary stone but preserve special and valuable blocks" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("SafeRoadBuilder")
            admin.isOp = true
            for (x in -1..5) world.getBlockAt(x, 64, 0).type = Material.STONE
            world.getBlockAt(1, 64, 0).type = Material.BEDROCK
            world.getBlockAt(2, 64, 0).type = Material.DIAMOND_ORE
            world.getBlockAt(3, 64, 0).type = Material.DIAMOND_BLOCK
            world.getBlockAt(4, 64, 0).type = Material.CHEST
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "footpath").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 5.5, 65.0, 0.5)) shouldBe true
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT_PATH
            world.getBlockAt(1, 64, 0).type shouldBe Material.BEDROCK
            world.getBlockAt(2, 64, 0).type shouldBe Material.DIAMOND_ORE
            world.getBlockAt(3, 64, 0).type shouldBe Material.DIAMOND_BLOCK
            world.getBlockAt(4, 64, 0).type shouldBe Material.CHEST
            world.getBlockAt(5, 64, 0).type shouldBe Material.DIRT_PATH
        }

        "height transitions ascend toward the full road block on the higher side" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("StairRoadBuilder")
            admin.isOp = true
            for (z in -1..1) {
                world.getBlockAt(0, 64, z).type = Material.STONE
                for (x in 1..3) {
                    world.getBlockAt(x, 64, z).type = Material.STONE
                    world.getBlockAt(x, 65, z).type = Material.STONE
                }
            }
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "boardwalk").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 3.5, 66.0, 0.5)) shouldBe true
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            val ascending = world.getBlockAt(1, 65, 0).blockData as Stairs
            setOf(Material.OAK_STAIRS, Material.SPRUCE_STAIRS) shouldContain ascending.material
            ascending.facing shouldBe BlockFace.EAST
            (world.getBlockAt(2, 65, 0).blockData is Stairs) shouldBe false
            setOf(Material.OAK_PLANKS, Material.SPRUCE_PLANKS) shouldContain world.getBlockAt(2, 65, 0).type

            val wrongDirection = Material.OAK_STAIRS.createBlockData() as Stairs
            wrongDirection.facing = BlockFace.NORTH
            world.getBlockAt(1, 65, 0).blockData = wrongDirection
            admin.teleport(Location(world, 3.5, 66.0, 0.5))
            plugin.roadStart(admin, "boardwalk").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 0.5, 65.0, 0.5)) shouldBe true
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            val descending = world.getBlockAt(1, 65, 0).blockData as Stairs
            descending.facing shouldBe BlockFace.EAST
            setOf(Material.OAK_PLANKS, Material.SPRUCE_PLANKS) shouldContain world.getBlockAt(2, 65, 0).type
        }

        "height transitions support profile-specific bottom slabs" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("SlabRoadBuilder")
            admin.isOp = true
            world.getBlockAt(0, 64, 0).type = Material.STONE
            world.getBlockAt(1, 65, 0).type = Material.STONE
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "footpath").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 1.5, 66.0, 0.5)) shouldBe true
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            val slab = world.getBlockAt(1, 65, 0).blockData as Slab
            setOf(Material.OAK_SLAB, Material.SPRUCE_SLAB) shouldContain slab.material
            slab.type shouldBe Slab.Type.BOTTOM
        }

        "road smoothing removes obsolete edges while keeping captured points inside the road" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("SmoothRoadBuilder")
            admin.isOp = true
            for (x in -2..6) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "rustic")
            plugin.captureRoadMovement(admin, Location(world, 1.5, 65.0, 1.5))
            plugin.captureRoadMovement(admin, Location(world, 2.5, 65.0, 0.5))
            plugin.captureRoadMovement(admin, Location(world, 3.5, 65.0, 1.5))
            plugin.captureRoadMovement(admin, Location(world, 4.5, 65.0, 0.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            setOf(Material.DIRT_PATH, Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.PODZOL) shouldContain
                world.getBlockAt(1, 64, 1).type
            world.getBlockAt(-1, 64, 0).type shouldBe Material.STONE
        }

        "turning the route does not retain an obsolete cross-section" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("TurningRoadBuilder")
            admin.isOp = true
            for (x in -2..5) {
                for (z in -2..4) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("    tolerance-blocks: 1.0", "    tolerance-blocks: 0.0"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "rustic")
            plugin.captureRoadMovement(admin, Location(world, 2.5, 65.0, 0.5))
            plugin.captureRoadMovement(admin, Location(world, 2.5, 65.0, 2.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            world.getBlockAt(3, 64, 0).type shouldBe Material.STONE
            setOf(Material.DIRT_PATH, Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.PODZOL) shouldContain
                world.getBlockAt(2, 64, 1).type
        }

        "side-slope changes do not create stairs while the road center stays level" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("LevelRoadBuilder")
            admin.isOp = true
            for (x in 0..1) {
                for (z in -1..1) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.getBlockAt(1, 65, 1).type = Material.STONE
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "rustic")
            plugin.captureRoadMovement(admin, Location(world, 1.5, 65.0, 0.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            (world.getBlockAt(1, 65, 1).blockData is Stairs) shouldBe false
        }

        "sharp cross-slopes do not create detached outer road strips" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("CrossSlopeRoadBuilder")
            admin.isOp = true
            for (x in 0..1) {
                for (z in -1..1) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            for (y in 65..67) world.getBlockAt(1, y, 1).type = Material.STONE
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "rustic")
            plugin.captureRoadMovement(admin, Location(world, 1.5, 65.0, 0.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            world.getBlockAt(1, 67, 1).type shouldBe Material.STONE
        }

        "periodic road forms rotate with the route and alternate lantern sides" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("LanternRoadBuilder")
            admin.isOp = true
            for (x in -1..24) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            world.loadChunk(1, 0)
            world.loadChunk(0, -1)
            world.loadChunk(1, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "lantern_lane").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 24.5, 65.0, 0.5)) shouldBe true
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            setOf(Material.COBBLESTONE_WALL, Material.MOSSY_COBBLESTONE_WALL) shouldContain world.getBlockAt(12, 65, 2).type
            world.getBlockAt(12, 66, 2).type shouldBe Material.OAK_FENCE
            world.getBlockAt(12, 67, 2).type shouldBe Material.LANTERN
            setOf(Material.COBBLESTONE_WALL, Material.MOSSY_COBBLESTONE_WALL) shouldContain world.getBlockAt(24, 65, -2).type
            world.getBlockAt(24, 66, -2).type shouldBe Material.OAK_FENCE
            world.getBlockAt(24, 67, -2).type shouldBe Material.LANTERN
        }

        "periodic road forms rotate lateral offsets on a southbound route" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("RotatedLanternRoadBuilder")
            admin.isOp = true
            for (x in -2..2) {
                for (z in 0..12) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            world.loadChunk(-1, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "lantern_lane")
            plugin.captureRoadMovement(admin, Location(world, 0.5, 65.0, 12.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            setOf(Material.COBBLESTONE_WALL, Material.MOSSY_COBBLESTONE_WALL) shouldContain world.getBlockAt(-2, 65, 12).type
            world.getBlockAt(-2, 66, 12).type shouldBe Material.OAK_FENCE
            world.getBlockAt(-2, 67, 12).type shouldBe Material.LANTERN
        }

        "periodic road forms skip the whole structure when any target is occupied" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("BlockedLanternRoadBuilder")
            admin.isOp = true
            for (x in -1..12) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            world.getBlockAt(12, 65, 2).type = Material.CHEST
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "lantern_lane")
            plugin.captureRoadMovement(admin, Location(world, 12.5, 65.0, 0.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            world.getBlockAt(12, 65, 2).type shouldBe Material.CHEST
            world.getBlockAt(12, 66, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 67, 2).type shouldBe Material.AIR
        }

        "periodic road forms do not float over an unsupported cliff edge" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("UnsupportedLanternRoadBuilder")
            admin.isOp = true
            for (x in -1..12) {
                for (z in -1..1) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "lantern_lane")
            plugin.captureRoadMovement(admin, Location(world, 12.5, 65.0, 0.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            world.getBlockAt(12, 64, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 65, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 66, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 67, 2).type shouldBe Material.AIR
        }

        "periodic road forms skip a structure intersecting a later road section" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("LoopingLanternRoadBuilder")
            admin.isOp = true
            for (x in -2..14) {
                for (z in -2..4) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "lantern_lane")
            plugin.captureRoadMovement(admin, Location(world, 12.5, 65.0, 0.5))
            plugin.captureRoadMovement(admin, Location(world, 12.5, 65.0, 2.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            world.getBlockAt(12, 65, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 66, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 67, 2).type shouldBe Material.AIR
        }

        "periodic road forms are not partially planned at the preview limit" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("CappedLanternRoadBuilder")
            admin.isOp = true
            for (x in -1..12) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.STONE
            }
            world.loadChunk(0, 0)
            world.loadChunk(0, -1)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  max-planned-blocks: 2048", "  max-planned-blocks: 41"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "lantern_lane")
            plugin.captureRoadMovement(admin, Location(world, 12.5, 65.0, 0.5))
            plugin.roadStatus(admin).replacements["%count%"] shouldBe "39"
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommittedCapped"

            world.getBlockAt(12, 65, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 66, 2).type shouldBe Material.AIR
            world.getBlockAt(12, 67, 2).type shouldBe Material.AIR
        }

        "survival road commits return ordinary removed blocks and disable duplicating undo" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("CompensatedRoadBuilder")
            admin.isOp = true
            admin.gameMode = GameMode.SURVIVAL
            for (x in 0..2) world.getBlockAt(x, 64, 0).type = Material.STONE
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  return-to-survival-inventory: false", "  return-to-survival-inventory: true"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "footpath")
            plugin.captureRoadMovement(admin, Location(world, 2.5, 65.0, 0.5))
            val result = plugin.roadCommit(admin).awaitTrails(server)

            result.message shouldBe "messages.roadCommitted"
            result.notices.map(RoadNotice::message) shouldContain "messages.roadBlocksReturned"
            admin.inventory.contents.filterNotNull().filter { it.type == Material.STONE }.sumOf(ItemStack::getAmount) shouldBe 3
            plugin.roadUndo(admin).awaitTrails(server).message shouldBe "messages.roadNothingToUndo"
        }

        "survival road commits require the exact collection permission before returning blocks" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val builder = server.addPlayer("UnprivilegedRoadBuilder")
            builder.gameMode = GameMode.SURVIVAL
            for (x in 0..1) world.getBlockAt(x, 64, 0).type = Material.STONE
            world.loadChunk(0, 0)
            builder.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  return-to-survival-inventory: false", "  return-to-survival-inventory: true"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(builder, "footpath")
            plugin.captureRoadMovement(builder, Location(world, 1.5, 65.0, 0.5))
            plugin.roadCommit(builder).awaitTrails(server).message shouldBe "messages.roadCommitted"

            builder.inventory.contents.filterNotNull().filter { it.type == Material.STONE }.sumOf(ItemStack::getAmount) shouldBe 0
            plugin.roadUndo(builder).awaitTrails(server).message shouldBe "messages.roadUndone"
        }

        "creative road commits keep undo and do not return removed blocks" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("CreativeRoadBuilder")
            admin.isOp = true
            admin.gameMode = GameMode.CREATIVE
            for (x in 0..1) world.getBlockAt(x, 64, 0).type = Material.STONE
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  return-to-survival-inventory: false", "  return-to-survival-inventory: true"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "footpath")
            plugin.captureRoadMovement(admin, Location(world, 1.5, 65.0, 0.5))
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            admin.inventory.contents.filterNotNull().filter { it.type == Material.STONE }.sumOf(ItemStack::getAmount) shouldBe 0
            plugin.roadUndo(admin).awaitTrails(server).message shouldBe "messages.roadUndone"
        }

        "roads can start on and repaint configured road materials" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("RoadRebuilder")
            admin.isOp = true
            for (x in -2..4) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.STONE_BRICKS
            }
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "boardwalk").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 3.5, 65.0, 0.5)) shouldBe true
            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"

            setOf(Material.OAK_PLANKS, Material.SPRUCE_PLANKS) shouldContain world.getBlockAt(2, 64, 0).type
        }

        "roads resync after movement beyond the configured segment limit" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("JumpingRoadBuilder")
            admin.isOp = true
            for (x in -2..24) world.getBlockAt(x, 64, 0).type = Material.GRASS_BLOCK
            world.loadChunk(0, 0)
            world.loadChunk(1, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  max-segment-distance-blocks: 48", "  max-segment-distance-blocks: 16"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            server.dispatchCommand(admin, "trails build start footpath") shouldBe true
            plugin.captureRoadMovement(admin, Location(world, 20.5, 65.0, 0.5)) shouldBe true
            plugin.captureRoadMovement(admin, Location(world, 21.5, 65.0, 0.5)) shouldBe true
            server.dispatchCommand(admin, "trails build commit") shouldBe true
            admin.awaitTrailsMessage(server, "Committed ")

            world.getBlockAt(10, 64, 0).type shouldBe Material.GRASS_BLOCK
            world.getBlockAt(20, 64, 0).type shouldBe Material.DIRT_PATH
            world.getBlockAt(21, 64, 0).type shouldBe Material.DIRT_PATH
        }

        "roads include the landing point after movement beyond the segment limit" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("LandingRoadBuilder")
            admin.isOp = true
            for (x in -2..24) world.getBlockAt(x, 64, 0).type = Material.GRASS_BLOCK
            world.loadChunk(0, 0)
            world.loadChunk(1, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  max-segment-distance-blocks: 48", "  max-segment-distance-blocks: 16"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true

            plugin.roadStart(admin, "footpath").message shouldBe "messages.roadStarted"
            plugin.captureRoadMovement(admin, Location(world, 20.5, 65.0, 0.5)) shouldBe true

            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"
            world.getBlockAt(10, 64, 0).type shouldBe Material.GRASS_BLOCK
            world.getBlockAt(20, 64, 0).type shouldBe Material.DIRT_PATH
        }

        "roads capture movement while the builder is flying" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val admin = server.addPlayer("FlyingRoadBuilder")
            admin.isOp = true
            for (x in -2..4) world.getBlockAt(x, 64, 0).type = Material.GRASS_BLOCK
            world.loadChunk(0, 0)
            admin.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            plugin.roadStart(admin, "footpath").message shouldBe "messages.roadStarted"
            admin.allowFlight = true
            admin.isFlying = true

            server.pluginManager.callEvent(
                PlayerMoveEvent(
                    admin,
                    Location(world, 0.5, 65.0, 0.5),
                    Location(world, 3.5, 65.0, 0.5),
                ),
            )

            plugin.roadCommit(admin).awaitTrails(server).message shouldBe "messages.roadCommitted"
            world.getBlockAt(2, 64, 0).type shouldBe Material.DIRT_PATH
        }

        "roads commit is all-or-nothing for a regular builder when a protection event vetoes one block" {
            val world = server.addSimpleWorld("arc_qa_flat")
            val builder = server.addPlayer("ProtectedRoadBuilder")
            builder.addAttachment(plugin, "trails.roads.manage", true)
            for (x in -2..3) {
                for (z in -2..2) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
            }
            world.loadChunk(0, 0)
            builder.teleport(Location(world, 0.5, 65.0, 0.5))
            val roadsPath = plugin.dataFolder.toPath().resolve("roads.yml")
            Files.writeString(
                roadsPath,
                Files.readString(roadsPath)
                    .replace("enabled: false", "enabled: true")
                    .replace("worlds: []", "worlds: [arc_qa_flat]")
                    .replace("  return-to-survival-inventory: false", "  return-to-survival-inventory: true"),
            )
            plugin.reloadTrails().awaitTrails(plugin.server as ServerMock).isSuccess shouldBe true
            val listener = object : Listener {}
            server.pluginManager.registerEvent(
                BlockPlaceEvent::class.java,
                listener,
                EventPriority.NORMAL,
                { _, raw ->
                    val event = raw as BlockPlaceEvent
                    if (event.block.x == 1 && event.block.z == 0) event.isCancelled = true
                },
                plugin,
            )

            server.dispatchCommand(builder, "trails build start rustic") shouldBe true
            plugin.captureRoadMovement(builder, Location(world, 1.5, 65.0, 0.5)) shouldBe true
            server.dispatchCommand(builder, "trails build commit") shouldBe true

            for (x in 0..1) {
                for (z in -1..1) world.getBlockAt(x, 64, z).type shouldBe Material.GRASS_BLOCK
            }
            builder.inventory.contents.filterNotNull().size shouldBe 0
        }
    })

private fun Block.fallbackGrass(plugin: TrailsPlugin): Block =
    apply {
        type = Material.GRASS_BLOCK
        biome = Biome.THE_VOID
        warmFixture(plugin)
    }

private fun Block.warmFixture(plugin: TrailsPlugin): Block = apply {
    if (!world.isChunkLoaded(x shr 4, z shr 4)) world.loadChunk(x shr 4, z shr 4)
    if (!plugin.trailDataReady(this)) plugin.awaitTrailData(chunk).awaitTrails(plugin.server as ServerMock)
}

private fun awaitTrailsMessage(server: ServerMock, next: () -> net.kyori.adventure.text.Component?): net.kyori.adventure.text.Component {
    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
    var message = next()
    while (message == null && System.nanoTime() < deadline) {
        server.scheduler.performTicks(1)
        Thread.sleep(1)
        message = next()
    }
    return requireNotNull(message) { "Deferred Trails command produced no result" }
}
