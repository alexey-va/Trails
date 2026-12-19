package ru.ruscrafting.trails.storage

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldSaveEvent
import org.bukkit.persistence.PersistentDataType
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.observability.RuntimeHealthState
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.trails.captureTrailWarnings
import ru.ruscrafting.trails.domain.TrailIdentity
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ChunkPersistentTrailStoreTest : FreeSpec({
    "cold capture returns while decode is blocked and does not reserve a polling queue slot" {
        withStore { f ->
            val block = f.block()
            val states = (0 until 10_000).associate { it to TrailBlockState(null, it) }
            f.setPdcStates(block.chunk, states)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            try {
                val ready = f.store.prepare(block.chunk)
                repeat(20) { f.tick() }
                ready.isDone shouldBe false
                f.reads shouldBe 1
                var unrelated = false
                val other = f.queue.call({ true }) { unrelated = true }
                f.await { other.isDone }
                unrelated shouldBe true
                f.reads shouldBe 1
                release.countDown()
                f.finish(ready)
                f.store.read(f.world.getBlockAt(0, 1, 0))?.walks shouldBe 256
            } finally { release.countDown() }
        }
    }

    "coalesces mutations into one PDC write and reopens from those bytes" {
        withStore { f ->
            val first = f.block(1, 64, 2)
            val second = f.block(15, 70, 15)
            val chunk = first.chunk
            f.warm(first)
            val firstState = TrailBlockState(TrailIdentity("DirtPath", 0), 4)
            val secondState = TrailBlockState(null, 0)
            f.store.write(first, firstState)
            f.store.write(second, secondState)
            f.pdcStates(chunk) shouldBe null
            f.store.flushDirty() shouldBe 1
            f.await { f.writes == 1 }
            f.pdcStates(chunk) shouldBe mapOf(
                TrailBlockPosition.pack(1, 64, 2) to firstState,
                TrailBlockPosition.pack(15, 70, 15) to secondState,
            )
            f.store.trackedBlocks(chunk) shouldContainExactlyInAnyOrder listOf(first, second)
            f.closeStore()

            f.reopen()
            f.warm(first)
            f.store.read(first) shouldBe firstState
            f.store.read(second) shouldBe secondState
            f.writes shouldBe 1
            f.plugin.dataFolder.resolve("recovery/trail-chunks").exists() shouldBe false
        }
    }

    "world save starts at most eight encodes and later flushes drain remaining chunks" {
        withStore { f ->
            val blocks = (0 until 24).map { f.block(it * 16, 64, 0) }
            blocks.forEach { f.warm(it); f.store.write(it, TrailBlockState(null, 1)) }
            f.store.onWorldSave(WorldSaveEvent(f.world))
            f.await { f.writes == 8 }
            f.store.flushDirty() shouldBe 8
            f.await { f.writes == 16 }
            f.store.flushDirty() shouldBe 8
            f.await { f.writes == 24 }
            f.store.flushDirty() shouldBe 0
        }
    }

    "periodic flush does not queue duplicate encodes for a dirty chunk" {
        withStore { f ->
            val block = f.block()
            f.warm(block)
            f.store.write(block, TrailBlockState(null, 3))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            try {
                f.store.flushDirty() shouldBe 1
                repeat(40) { f.store.flushDirty() shouldBe 0 }
                val unrelated = f.codec.submit {}
                unrelated.isCompletedExceptionally shouldBe false
                f.writes shouldBe 0
                release.countDown()
                f.finish(unrelated)
                f.await { f.writes == 1 }
                f.pdcStates(block.chunk)?.values?.single()?.walks shouldBe 3
            } finally { release.countDown() }
        }
    }

    "unload saves a small dirty chunk to PDC before evicting it" {
        withStore { f ->
            val block = f.block(3, 80, 5)
            val chunk = block.chunk
            f.warm(block)
            val expected = TrailBlockState(TrailIdentity("DirtPath", 1), 2)
            f.store.write(block, expected)
            val event = ChunkUnloadEvent(chunk, true)
            f.store.onChunkUnload(event)
            event.isSaveChunk shouldBe true
            f.store.cachedChunkCount() shouldBe 0
            f.writes shouldBe 1
            f.pdcStates(chunk) shouldBe mapOf(TrailBlockPosition.pack(3, 80, 5) to expected)
            f.world.unloadChunk(chunk.x, chunk.z, event.isSaveChunk) shouldBe true

            f.warm(block)
            f.store.read(block) shouldBe expected
        }
    }

    "unload fences pending publication for a chunk above the synchronous encode limit" {
        withStore { f ->
            val block = f.block(y = 0)
            val chunk = block.chunk
            val saved = (0..256).associateWith { TrailBlockState(null, 8) }
            f.setPdcStates(chunk, saved)
            f.warm(block)
            f.store.write(block, TrailBlockState(null, 9))
            f.store.flushDirty() shouldBe 1
            // Finish the encode while the owning thread has yet to publish it.
            f.codec.submit {}.get(5, TimeUnit.SECONDS)
            f.store.onChunkUnload(ChunkUnloadEvent(chunk, true))
            f.store.cachedChunkCount() shouldBe 0
            f.writes shouldBe 0

            f.warm(block)
            f.store.read(block)?.walks shouldBe 8
            f.pdcStates(chunk) shouldBe saved
            f.writes shouldBe 0
        }
    }

    "unload invalidates a pending preparation before the next capture" {
        withStore { f ->
            val block = f.block()
            val chunk = block.chunk
            val position = TrailBlockPosition.pack(0, 64, 0)
            f.setPdcStates(chunk, mapOf(position to TrailBlockState(null, 4)))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            try {
                val old = f.store.prepare(chunk)
                f.await { f.reads == 1 }
                old.isDone shouldBe false
                f.store.onChunkUnload(ChunkUnloadEvent(chunk, true))
                old.isCompletedExceptionally shouldBe true
                f.store.cachedChunkCount() shouldBe 0

                f.setPdcStates(chunk, mapOf(position to TrailBlockState(null, 7)))
                val current = f.store.prepare(chunk)
                release.countDown()
                f.finish(current)
                f.reads shouldBe 2
                f.store.read(block)?.walks shouldBe 7
            } finally { release.countDown() }
        }
    }

    "periodic flush retries a loaded dirty chunk after codec admission rejection" {
        withStore { f ->
            val block = f.block()
            f.warm(block)
            val state = TrailBlockState(null, 9)
            f.store.write(block, state)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blocking = f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            val queued = List(32) { f.codec.submit {} }
            try {
                f.store.flushDirty() shouldBe 1
                f.await { f.failures.isNotEmpty() }
                f.store.healthContribution().dependencies["chunk-pdc"] shouldBe false
                f.pdcStates(block.chunk) shouldBe null
                release.countDown()
                f.finish(CompletableFuture.allOf(blocking, *queued.toTypedArray()))

                f.store.flushDirty() shouldBe 1
                f.await { f.writes == 1 }
                f.pdcStates(block.chunk)?.values?.single() shouldBe state
                f.store.healthContribution().dependencies["chunk-pdc"] shouldBe true
            } finally { release.countDown() }
        }
    }

    "failed PDC mutation keeps the loaded chunk dirty for the next flush" {
        withStore { f ->
            val block = f.block(7, 81, 9)
            f.warm(block)
            val expected = TrailBlockState(TrailIdentity("DirtPath", 2), 6)
            f.store.write(block, expected)
            f.failWrites = true
            f.store.flushDirty() shouldBe 1
            f.await { f.failures.isNotEmpty() }
            f.store.healthContribution().state shouldBe RuntimeHealthState.DEGRADED
            f.pdcStates(block.chunk) shouldBe null

            f.failWrites = false
            f.store.flushDirty() shouldBe 1
            f.await { f.writes == 1 }
            f.pdcStates(block.chunk) shouldBe mapOf(TrailBlockPosition.pack(7, 81, 9) to expected)
            f.store.healthContribution().state shouldBe RuntimeHealthState.UP
        }
    }

    "clearing a final entry removes the PDC payload" {
        withStore { f ->
            val block = f.block(4, 66, 7)
            f.warm(block)
            f.store.write(block, TrailBlockState(null, 0))
            f.store.flushDirty()
            f.await { f.writes == 1 }
            f.store.clear(block)
            f.store.flushDirty()
            f.await { f.writes == 2 }
            block.chunk.persistentDataContainer.has(f.store.storageKey, PersistentDataType.BYTE_ARRAY) shouldBe false
            f.store.trackedBlocks(block.chunk) shouldBe emptyList()
        }
    }

    "corrupt PDC payload is reported on the primary thread and cleared on flush" {
        withStore { f ->
            val block = f.block(4, 66, 7)
            block.chunk.persistentDataContainer.set(f.store.storageKey, PersistentDataType.BYTE_ARRAY, byteArrayOf(1, 2, 3, 4, 5))
            f.warm(block)
            f.store.read(block) shouldBe null
            f.corruptions.size shouldBe 1
            f.store.healthContribution().state shouldBe RuntimeHealthState.DEGRADED
            f.store.flushDirty()
            f.await { f.writes == 1 }
            block.chunk.persistentDataContainer.has(f.store.storageKey, PersistentDataType.BYTE_ARRAY) shouldBe false
            f.store.healthContribution().state shouldBe RuntimeHealthState.UP
        }
    }

    "shutdown writes the latest loaded state directly to PDC with an encode queued" {
        withStore { f ->
            val block = f.block()
            val chunk = block.chunk
            f.warm(block)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            try {
                f.store.write(block, TrailBlockState(null, 1))
                f.store.flushDirty() shouldBe 1
                val latest = TrailBlockState(null, 9)
                f.store.write(block, latest)

                val closing = f.store.closeAsync()
                closing.isDone shouldBe false
                f.pdcStates(chunk) shouldBe mapOf(TrailBlockPosition.pack(0, 64, 0) to latest)
                f.store.closeAsync().cancel(false)
                val pending = f.scheduler.pendingCount()
                release.countDown()
                closing.get(5, TimeUnit.SECONDS)
                f.scheduler.pendingCount() shouldBe pending
                f.closeStore()
                f.reopen()
                f.warm(block)
                f.store.read(block) shouldBe latest
                f.writes shouldBe 1
            } finally { release.countDown() }
        }
    }

    "a failed final PDC write still fails the shutdown drain and reports its cause" {
        withStore { f ->
            val block = f.block()
            f.warm(block)
            f.store.write(block, TrailBlockState(null, 9))
            f.failWrites = true
            val failure = shouldThrow<CompletionException> { f.closeStore() }
            failure.cause shouldBe f.failures.single()
            failure.cause?.message shouldBe "simulated native PDC failure"
        }
    }

    "foreign clear skips an unloaded reference without capturing its PDC" {
        withStore { f ->
            val block = f.block()
            val chunk = block.chunk
            val saved = mapOf(TrailBlockPosition.pack(0, 64, 0) to TrailBlockState(null, 9))
            f.setPdcStates(chunk, saved)
            f.world.unloadChunk(chunk.x, chunk.z, true) shouldBe true
            f.world.isChunkLoaded(chunk.x, chunk.z) shouldBe false
            f.finish(f.store.clearForeign(listOf(block)) { it })

            f.world.isChunkLoaded(chunk.x, chunk.z) shouldBe false
            f.store.cachedChunkCount() shouldBe 0
            f.reads shouldBe 0
            f.writes shouldBe 0
            f.warm(block)
            f.store.read(block) shouldBe saved.values.single()
            f.pdcStates(block.chunk) shouldBe saved
        }
    }

    "foreign barrier fences a staged flush and older affected guards while preserving a newer walk" {
        withStore { f ->
            val affected = f.block()
            val unaffected = f.block(1, 64, 0)
            f.warm(affected)
            f.store.write(affected, TrailBlockState(null, 8))
            f.store.flushDirty() shouldBe 1
            f.codec.submit {}.get(5, TimeUnit.SECONDS)
            var oldApplied = false
            var unrelatedApplied = false
            val old = f.store.whenReady(affected.chunk, f.store.mutationGuard(affected)) { oldApplied = true }
            val unrelated = f.store.whenReady(unaffected.chunk, f.store.mutationGuard(unaffected)) { unrelatedApplied = true }
            val cleared = f.store.clearForeign(listOf(affected)) { it }
            val newest = f.store.whenReady(affected.chunk, f.store.mutationGuard(affected)) {
                f.store.write(affected, TrailBlockState(null, 1))
            }
            f.finish(CompletableFuture.allOf(old, unrelated, cleared, newest))
            oldApplied shouldBe false
            unrelatedApplied shouldBe true
            f.store.read(affected)?.walks shouldBe 1
            f.store.pendingPositionCount() shouldBe 0
            f.writes shouldBe 0
            f.store.flushDirty() shouldBe 1
            f.await { f.writes == 1 }
            f.pdcStates(affected.chunk)?.values?.single()?.walks shouldBe 1
        }
    }

    "4096 delayed operations do not occupy native admission and reject only the excess operation" {
        withStore { f ->
            val block = f.block()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            try {
                var completed = 0
                val accepted = (0 until 4096).map { f.store.whenReady(block.chunk) { completed++ } }
                f.store.whenReady(block.chunk) {}.isCompletedExceptionally shouldBe true
                f.store.pendingOperationCount() shouldBe 4096
                val cleared = f.store.clearForeign(listOf(block)) { it }
                var unrelated = false
                val sentinel = f.queue.call({ true }) { unrelated = true }
                f.finish(sentinel)
                unrelated shouldBe true
                completed shouldBe 0
                release.countDown()
                // Each same-chunk continuation deliberately waits for its predecessor and
                // native.call has separate marshal/admission ticks. Drive all 4096 actual
                // completions instead of imposing the fixture's usual eight-second deadline.
                f.finish(CompletableFuture.allOf(*accepted.toTypedArray(), cleared), timeoutSeconds = 30)
                completed shouldBe 4096
                f.store.pendingOperationCount() shouldBe 0
            } finally { release.countDown() }
        }
    }

    "foreign cursor completes beyond the legacy allocation hint while earlier work remains pending" {
        withStore(maximumPending = 1) { f ->
            val block = f.block()
            f.warm(block)
            f.store.write(block, TrailBlockState(null, 8))
            var release = false
            val blocker = f.queue.submit({ true }) { release }
            f.finish(f.store.clearForeign(listOf(block)) { it })
            blocker.isDone shouldBe false
            f.store.read(block) shouldBe null
            release = true
            f.finish(blocker)
        }
    }

    "foreign clear leaves a loaded chunk without trail metadata cold" {
        withStore { f ->
            val block = f.block()
            f.finish(f.store.clearForeign(listOf(block)) { it })
            f.store.cachedChunkCount() shouldBe 0
            f.reads shouldBe 0
            f.writes shouldBe 0
        }
    }

    "shutdown persists applied foreign clears and cancels the pending cursor" {
        withStore { f ->
            val blocks = (0 until 16).map { f.block(it, 64, 0) }
            val chunk = blocks.first().chunk
            f.warm(blocks.first())
            val state = TrailBlockState(null, 9)
            blocks.forEach { f.store.write(it, state) }
            val clearing = f.store.clearForeign(blocks.drop(1)) { it }
            f.await { f.store.trackedBlocks(chunk).size < blocks.size }
            clearing.isDone shouldBe false
            val expected = f.store.trackedBlocks(chunk).associate { TrailBlockPosition.pack(it.x, it.y, it.z) to state }

            f.closeStore()
            clearing.isCompletedExceptionally shouldBe true
            f.pdcStates(chunk) shouldBe expected
        }
    }

    "a cold loaded foreign clear survives rejected preparation and removes only its position" {
        withStore { f ->
            val affected = f.block()
            val unaffected = f.block(1, 64, 0)
            val chunk = affected.chunk
            val kept = mapOf(TrailBlockPosition.pack(1, 64, 0) to TrailBlockState(null, 11))
            f.setPdcStates(chunk, kept + (TrailBlockPosition.pack(0, 64, 0) to TrailBlockState(null, 9)))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blocking = f.codec.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            val queued = List(32) { f.codec.submit {} }
            try {
                f.finish(f.store.clearForeign(listOf(affected)) { it })
                val warnings = f.plugin.captureTrailWarnings {
                    val rejected = f.store.prepare(chunk)
                    f.await { rejected.isDone }
                    rejected.isCompletedExceptionally shouldBe true
                }
                warnings shouldContain "Could not prepare trail chunk"
                f.store.healthContribution().state shouldBe RuntimeHealthState.DEGRADED
                f.writes shouldBe 0
                release.countDown()
                f.finish(CompletableFuture.allOf(blocking, *queued.toTypedArray()))

                f.warm(affected)
                f.store.read(affected) shouldBe null
                f.store.read(unaffected) shouldBe kept.values.single()
                f.store.flushDirty() shouldBe 1
                f.await { f.writes == 1 }
                f.pdcStates(chunk) shouldBe kept
            } finally { release.countDown() }
        }
    }

    "storage rejects off-thread Bukkit access" {
        withStore { f ->
            val block = f.block()
            var failure: Throwable? = null
            thread(name = "trail-storage-test") { failure = runCatching { f.store.read(block) }.exceptionOrNull() }.join()
            failure.shouldBeInstanceOf<IllegalStateException>()
            shouldThrow<IllegalStateException> { f.store.read(block) }
        }
    }
})

private inline fun withStore(maximumPending: Int = 4096, block: (StoreFixture) -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        val fixture = StoreFixture(paper, maximumPending)
        try { block(fixture) } finally { fixture.close() }
    }
}

private class StoreFixture(private val paper: MockBukkitTestRuntime, maximumPending: Int) : AutoCloseable {
    val plugin = paper.createSimplePlugin("TrailStoreTest")
    val world = paper.addSimpleWorld("world")
    val scheduler = TestTaskScheduler()
    val scope = LifecycleTaskScope(scheduler)
    val queue = BudgetedTaskQueue(scope, maximumSteps = 7, nanoTime = { 0L }, maximumPending = maximumPending)
    var codec = BoundedAsyncExecutor("trail-test-codec", 1, 32)
        private set
    var reads = 0
    var writes = 0
    var failWrites = false
    val corruptions = mutableListOf<Throwable>()
    val failures = mutableListOf<Throwable>()
    private val persistence = object : TrailChunkPersistence {
        override fun has(chunk: Chunk, key: NamespacedKey): Boolean {
            Bukkit.isPrimaryThread() shouldBe true
            return BukkitTrailChunkPersistence.has(chunk, key)
        }

        override fun read(chunk: Chunk, key: NamespacedKey): ByteArray? {
            Bukkit.isPrimaryThread() shouldBe true
            reads++
            return BukkitTrailChunkPersistence.read(chunk, key)
        }
        override fun write(chunk: Chunk, key: NamespacedKey, encoded: ByteArray?) {
            Bukkit.isPrimaryThread() shouldBe true
            if (failWrites) throw IllegalStateException("simulated native PDC failure")
            writes++
            BukkitTrailChunkPersistence.write(chunk, key, encoded)
        }
    }
    var store = createStore()
        private set
    private var closedStore = false

    private fun createStore() = ChunkPersistentTrailStore(plugin, queue,
        corruptionSink = { _, error -> Bukkit.isPrimaryThread() shouldBe true; corruptions += error },
        persistenceFailureSink = { _, error -> Bukkit.isPrimaryThread() shouldBe true; failures += error },
        persistence = persistence, codec = codec)

    fun block(x: Int = 0, y: Int = 64, z: Int = 0): Block = world.getBlockAt(x, y, z).also { it.type = Material.GRASS_BLOCK }
    fun warm(block: Block) { finish(store.prepare(block.chunk)) }

    fun setPdcStates(chunk: Chunk, states: Map<Int, TrailBlockState>) {
        chunk.persistentDataContainer.set(store.storageKey, PersistentDataType.BYTE_ARRAY, TrailChunkCodec.encode(states))
    }

    fun pdcStates(chunk: Chunk): Map<Int, TrailBlockState>? =
        chunk.persistentDataContainer.get(store.storageKey, PersistentDataType.BYTE_ARRAY)?.let(TrailChunkCodec::decode)

    fun tick() { scheduler.tick(); paper.performTicks(1); Thread.sleep(1) }
    fun await(timeoutSeconds: Long = 8, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition() && System.nanoTime() < deadline) tick()
        condition() shouldBe true
    }
    fun finish(future: CompletableFuture<*>, timeoutSeconds: Long = 8) { await(timeoutSeconds) { future.isDone }; future.join() }
    fun closeStore() {
        if (closedStore) return
        try { finish(store.closeAsync()) } finally { closedStore = true }
    }
    fun reopen() {
        check(closedStore)
        codec = BoundedAsyncExecutor("trail-test-codec-reopened", 1, 32)
        store = createStore()
        closedStore = false
    }
    override fun close() {
        try { closeStore() } finally { queue.close(); scope.close() }
    }
}
