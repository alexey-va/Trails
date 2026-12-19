package ru.ruscrafting.trails.storage

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldSaveEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.observability.RuntimeHealthContribution
import ru.arc.observability.RuntimeHealthState
import ru.ruscrafting.trails.domain.TrailIdentity
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.CompletionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class TrailBlockState(
    val identity: TrailIdentity?,
    val walks: Int,
) {
    init { require(walks >= 0) { "walks must not be negative" } }
}

interface TrailBlockStore {
    fun read(block: Block): TrailBlockState?
    fun write(block: Block, state: TrailBlockState)
    fun clear(block: Block)
    fun trackedBlocks(chunk: Chunk, limit: Int = Int.MAX_VALUE): Collection<Block>
    fun nextTrackedBlock(chunk: Chunk, afterPosition: Int?): Pair<Int, Block>?
    fun isReady(chunk: Chunk): Boolean = true
    fun prepare(chunk: Chunk): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
}

internal interface TrailChunkPersistence {
    fun has(chunk: Chunk, key: NamespacedKey): Boolean
    fun read(chunk: Chunk, key: NamespacedKey): ByteArray?
    fun write(chunk: Chunk, key: NamespacedKey, encoded: ByteArray?)
}

internal object BukkitTrailChunkPersistence : TrailChunkPersistence {
    override fun has(chunk: Chunk, key: NamespacedKey): Boolean =
        chunk.persistentDataContainer.has(key, PersistentDataType.BYTE_ARRAY)

    override fun read(chunk: Chunk, key: NamespacedKey): ByteArray? =
        chunk.persistentDataContainer.get(key, PersistentDataType.BYTE_ARRAY)

    override fun write(chunk: Chunk, key: NamespacedKey, encoded: ByteArray?) {
        val container = chunk.persistentDataContainer
        if (encoded == null) container.remove(key)
        else container.set(key, PersistentDataType.BYTE_ARRAY, encoded)
    }
}

/** Trail metadata is cached while the chunk is loaded and saved with Paper's chunk PDC. */
class ChunkPersistentTrailStore internal constructor(
    private val plugin: Plugin,
    private val nativeWork: BudgetedTaskQueue,
    private val corruptionSink: (Chunk, Throwable) -> Unit = { chunk, error ->
        plugin.logger.warning("Discarding invalid trail block data in ${chunk.world.name} ${chunk.x},${chunk.z}: " +
            "${error.javaClass.simpleName}: ${error.message}")
    },
    private val persistenceFailureSink: (Chunk, Throwable) -> Unit = { chunk, error ->
        plugin.logger.severe("Could not persist trail block data in ${chunk.world.name} ${chunk.x},${chunk.z}: " +
            "${error.javaClass.simpleName}: ${error.message}")
    },
    private val persistence: TrailChunkPersistence = BukkitTrailChunkPersistence,
    private val codec: BoundedAsyncExecutor = BoundedAsyncExecutor("Trails-chunk-codec"),
    private val onForeignClear: (UUID, Long, Int) -> Unit = { _, _, _ -> },
) : TrailBlockStore, Listener, AutoCloseable {
    internal val storageKey = NamespacedKey(plugin, "block_states_v1")
    private var chunks = linkedMapOf<ChunkId, CachedChunk>()
    private var dirtyQueue = linkedSetOf<ChunkId>()
    private val failedFlushes = ConcurrentHashMap<ChunkId, Long>()
    private val cachedChunks = AtomicInteger()
    private val dirtyChunks = AtomicInteger()
    private val corruptChunks = AtomicInteger()
    private val closed = AtomicBoolean()
    private val closeCompletion = CompletableFuture<Unit>()
    private val pendingOperations = AtomicInteger()
    private var pendingPositions = ConcurrentHashMap<PositionId, PendingPosition>()
    @Volatile private var foreignBarrier = CompletableFuture.completedFuture(Unit)
    private var foreignSequence = 0L
    private var ownSequence = 0L
    private var foreignCursor: ForeignCursor? = null
    private var sequence = 0L

    override fun isReady(chunk: Chunk): Boolean {
        requirePrimaryThread()
        return cached(chunk).states != null
    }

    fun isSettled(chunk: Chunk): Boolean {
        requirePrimaryThread()
        val entry = cached(chunk)
        return foreignBarrier.isDone && entry.states != null && entry.tail.isDone && !entry.tail.isCompletedExceptionally
    }

    /** Only a live in-flight operation can reuse an accepted, separately invalidated surface read. */
    internal fun hasPendingSpeedRead(chunk: Chunk): Boolean {
        requirePrimaryThread()
        val entry = cached(chunk)
        return entry.states != null && !entry.tail.isCompletedExceptionally && !foreignBarrier.isCompletedExceptionally &&
            (!entry.tail.isDone || !foreignBarrier.isDone)
    }

    internal fun hasFailedSpeedRead(chunk: Chunk): Boolean {
        requirePrimaryThread()
        val entry = cached(chunk)
        return entry.ready.isCompletedExceptionally || entry.tail.isCompletedExceptionally || foreignBarrier.isCompletedExceptionally
    }

    override fun prepare(chunk: Chunk): CompletableFuture<Unit> {
        requirePrimaryThread()
        return cached(chunk).ready.copy()
    }

    /** Readiness/predecessor/foreign barriers never occupy a shared native queue slot. */
    internal fun whenReady(chunk: Chunk, guard: MutationGuard? = null, predecessor: CompletableFuture<*>? = null, operation: () -> Unit): CompletableFuture<Unit> {
        requirePrimaryThread()
        val entry = cached(chunk)
        if (pendingOperations.incrementAndGet() > MAX_PENDING_OPERATIONS) {
            pendingOperations.decrementAndGet()
            guard?.close()
            return CompletableFuture.failedFuture(RejectedExecutionException("trail operation capacity is exhausted"))
        }
        val chunkPredecessor = entry.tail
        val result = CompletableFuture<Unit>()
        entry.tail = result
        fun admit() {
            CompletableFuture.allOf(entry.ready, chunkPredecessor.handle { _, _ -> Unit },
                predecessor?.handle { _, _ -> Unit } ?: CompletableFuture.completedFuture(Unit)
            ).thenCompose { awaitForeignBarrier() }.thenCompose {
                callNative(entry) {
                    if (!foreignBarrier.isDone) false else {
                        if (guard == null || guard.isCurrent()) operation()
                        true
                    }
                }
            }.whenComplete { done, error ->
                if (error != null) result.completeExceptionally(error)
                else if (done == true) result.complete(Unit)
                else admit()
            }
        }
        result.whenComplete { _, _ -> pendingOperations.decrementAndGet(); guard?.close() }
        admit()
        return result.copy()
    }

    /** Native world changes invalidate older deferred walks without confusing this store's own progression. */
    internal fun mutationGuard(block: Block): MutationGuard {
        requirePrimaryThread()
        val entry = cached(block.chunk)
        val key = PositionId(entry.id, position(block))
        val registry = pendingPositions
        val pending = requireNotNull(registry.compute(key) { _, previous ->
            (previous ?: PendingPosition()).also { it.count++ }
        })
        val capturedSequence = foreignSequence
        val ownRevision = pending.ownRevision
        val before = block.blockData.asString
        return MutationGuard({
            isCurrent(entry) && pending.foreignSequence <= capturedSequence &&
                block.blockData.asString.let { actual ->
                    actual == before || pending.ownRevision > ownRevision && pending.ownData == actual
                }
        }, {
            registry.computeIfPresent(key) { _, current ->
                if (current !== pending) current else current.takeIf { --it.count > 0 }
            }
        })
    }

    private fun awaitForeignBarrier(): CompletableFuture<Unit> {
        val observed = foreignBarrier
        return observed.handle { _, _ -> Unit }.thenCompose {
            if (foreignBarrier === observed) CompletableFuture.completedFuture(Unit) else awaitForeignBarrier()
        }
    }

    override fun read(block: Block): TrailBlockState? {
        requirePrimaryThread()
        return ready(block.chunk).states!!.get(position(block))
    }

    override fun write(block: Block, state: TrailBlockState) {
        requirePrimaryThread()
        TrailChunkCodec.validateState(state)
        val entry = ready(block.chunk)
        val states = requireNotNull(entry.states)
        val position = position(block)
        val previous = states[position]
        if (previous == null) check(entry.count.get() < TrailChunkCodec.MAX_ENTRIES) { "trail chunk entry capacity is exhausted" }
        noteOwnMutation(entry, position, block)
        if (previous == state) return
        states[position] = state
        if (previous == null) entry.count.incrementAndGet()
        markDirty(entry)
    }

    override fun clear(block: Block) {
        requirePrimaryThread()
        val entry = ready(block.chunk)
        val position = position(block)
        noteOwnMutation(entry, position, block)
        if (entry.states!!.remove(position) != null) {
            entry.count.decrementAndGet()
            markDirty(entry)
        }
    }

    private fun noteOwnMutation(entry: CachedChunk, position: Int, block: Block) {
        pendingPositions[PositionId(entry.id, position)]?.let {
            it.ownRevision = ++ownSequence
            it.ownData = block.blockData.asString
        }
    }

    /** Capture block coordinates in budgeted native steps without loading an absent chunk. */
    internal fun <T : Any> clearForeign(values: Collection<T>, blockOf: (T) -> Block): CompletableFuture<Unit> {
        requirePrimaryThread()
        check(!closed.get()) { "trail block store is closed" }
        if (values.isEmpty()) return CompletableFuture.completedFuture(Unit)
        if ((foreignCursor?.batches?.size ?: 0) >= MAX_PENDING_OPERATIONS)
            throw RejectedExecutionException("trail foreign event capacity is exhausted")

        val eventSequence = ++foreignSequence
        val iterator = values.toList().iterator()
        val batch = ForeignBatch(eventSequence) { if (iterator.hasNext()) blockOf(iterator.next()) else null }
        val existing = foreignCursor
        if (existing != null) {
            existing.batches.addLast(batch)
            return existing.completion.copy()
        }

        val cursor = ForeignCursor(CompletableFuture<Unit>())
        cursor.batches.addLast(batch)
        foreignCursor = cursor
        foreignBarrier = cursor.completion
        nativeWork.submit({ !closed.get() && foreignCursor === cursor }) { foreignStep(cursor) }.whenComplete { _, error ->
            if (foreignCursor === cursor) foreignCursor = null
            if (error == null) cursor.completion.complete(Unit)
            else cursor.completion.completeExceptionally(error)
        }
        return cursor.completion.copy()
    }

    private fun foreignStep(cursor: ForeignCursor): Boolean {
        val batch = cursor.current ?: cursor.batches.removeFirstOrNull() ?: return true
        val block = batch.next()
        if (block == null) {
            cursor.current = null
            return false
        }
        cursor.current = batch

        val world = block.world
        val chunkX = block.x shr 4
        val chunkZ = block.z shr 4
        val id = ChunkId(world.uid, chunkKey(chunkX, chunkZ))
        val packed = position(block)
        pendingPositions[PositionId(id, packed)]?.let { it.foreignSequence = maxOf(it.foreignSequence, batch.sequence) }
        onForeignClear(id.worldId, id.chunkKey, packed)
        if (!world.isChunkLoaded(chunkX, chunkZ)) return false

        val chunk = block.chunk
        if (id !in chunks && !persistence.has(chunk, storageKey)) return false
        val entry = cached(chunk)
        val states = entry.states
        if (states == null) {
            val pending = entry.pendingClears ?: ConcurrentHashMap.newKeySet<Int>().also { entry.pendingClears = it }
            if (pending.add(packed)) entry.revision.incrementAndGet()
        } else if (states.remove(packed) != null) {
            entry.count.decrementAndGet()
            markDirty(entry)
        }
        return false
    }

    override fun trackedBlocks(chunk: Chunk, limit: Int): Collection<Block> {
        requirePrimaryThread()
        require(limit >= 0) { "tracked block limit must not be negative" }
        val states = cached(chunk).states ?: return emptyList()
        return states.keys.asSequence().take(limit).map { nativeBlock(chunk, it) }.toList()
    }

    override fun nextTrackedBlock(chunk: Chunk, afterPosition: Int?): Pair<Int, Block>? {
        requirePrimaryThread()
        val states = cached(chunk).states ?: return null
        val position = if (afterPosition == null) states.firstEntry()?.key else states.higherKey(afterPosition)
        return position?.let { it to nativeBlock(chunk, it) }
    }

    /** Encode at most eight dirty chunks per pass, off the server thread. */
    fun flushDirty(): Int {
        requirePrimaryThread()
        check(!closed.get()) { "trail block store is closed" }
        if (!foreignBarrier.isDone) return 0

        var started = 0
        dirtyQueue.take(8).forEach { id ->
            dirtyQueue.remove(id)
            val entry = chunks[id]
            if (entry?.dirty == true) {
                if (flush(entry)) started++
                if (entry.dirty) dirtyQueue += id
            }
        }
        return started
    }

    fun healthContribution(): RuntimeHealthContribution {
        val healthy = failedFlushes.isEmpty()
        return RuntimeHealthContribution(
            state = if (corruptChunks.get() == 0 && healthy) RuntimeHealthState.UP else RuntimeHealthState.DEGRADED,
            recoveryBacklog = dirtyChunks.get(),
            activeLeases = cachedChunks.get(),
            schemas = mapOf("block-storage" to TrailChunkCodec.SCHEMA_VERSION),
            dependencies = mapOf("chunk-pdc" to healthy),
        )
    }

    internal fun cachedChunkCount(): Int = cachedChunks.get()
    internal fun pendingOperationCount(): Int = pendingOperations.get()
    internal fun pendingPositionCount(): Int = pendingPositions.size

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        requirePrimaryThread()
        val entry = chunks[id(event.chunk)] ?: return
        val states = entry.states
        // A small final encode fits in the unload callback, before Paper captures the chunk.
        // Larger chunks keep their last periodic PDC flush if they unload in the middle of encoding.
        if (event.isSaveChunk && entry.dirty && states != null && entry.count.get() <= UNLOAD_ENCODE_LIMIT) {
            runCatching { writePdc(entry, encode(states)) }.onFailure { recordFlushFailure(entry, it) }
        }
        entry.valid = false
        entry.ready.completeExceptionally(IllegalStateException("trail chunk unloaded during preparation"))
        evict(entry)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldSave(@Suppress("UNUSED_PARAMETER") event: WorldSaveEvent) { flushDirty() }

    override fun close() { closeAsync() }

    fun closeAsync(): CompletableFuture<Unit> {
        requirePrimaryThread()
        if (!closed.compareAndSet(false, true)) return closeCompletion.copy()

        val pendingForeign = foreignCursor
        foreignCursor = null
        pendingForeign?.completion?.completeExceptionally(IllegalStateException("trail foreign capture stopped during shutdown"))
        var saveFailure: Throwable? = null
        chunks.values.forEach { entry ->
            entry.valid = false
            entry.ready.completeExceptionally(IllegalStateException("trail store closed during preparation"))
            val states = entry.states
            if (entry.dirty && states != null && entry.chunk.isLoaded) {
                runCatching { writePdc(entry, encode(states)) }.onFailure { error ->
                    recordFlushFailure(entry, error)
                    val firstFailure = saveFailure
                    if (firstFailure == null) saveFailure = error
                    else if (firstFailure !== error) firstFailure.addSuppressed(error)
                }
            }
        }
        chunks.clear()
        dirtyQueue.clear()
        pendingPositions = ConcurrentHashMap()
        failedFlushes.clear()
        cachedChunks.set(0)
        dirtyChunks.set(0)
        corruptChunks.set(0)
        codec.closeAsync().whenComplete { _, workerFailure ->
            val failure = saveFailure ?: workerFailure
            if (failure == null) closeCompletion.complete(Unit)
            else closeCompletion.completeExceptionally(failure)
        }
        return closeCompletion.copy()
    }

    private fun isCurrent(entry: CachedChunk): Boolean =
        !closed.get() && entry.valid && chunks[entry.id] === entry && entry.chunk.isLoaded

    // Codec completions may arrive during the final PDC flush. Only inspect the thread-safe
    // flags here; the loaded-chunk check still runs on the primary thread.
    private fun <T> callNative(entry: CachedChunk, operation: () -> T): CompletableFuture<T> =
        if (closed.get() || !entry.valid) CompletableFuture.failedFuture(CancellationException("Trail chunk retired"))
        else nativeWork.call({ isCurrent(entry) }, operation)

    private fun ready(chunk: Chunk): CachedChunk = cached(chunk).also {
        check(it.states != null) { "trail chunk must finish asynchronous preparation before native use" }
    }

    private fun cached(chunk: Chunk): CachedChunk {
        check(!closed.get()) { "trail block store is closed" }
        val id = id(chunk)
        val previous = chunks[id]
        if (previous != null) {
            val failure = if (previous.ready.isCompletedExceptionally) runCatching { previous.ready.join() }.exceptionOrNull()?.rootCause() else null
            if (failure !is RejectedExecutionException) return previous
            previous.valid = false
            evict(previous)
        }
        return CachedChunk(chunk, id, ++sequence).also { entry ->
            entry.pendingClears = previous?.pendingClears
            chunks[id] = entry
            cachedChunks.incrementAndGet()
            prepareEntry(entry).whenComplete { _, error ->
                if (error != null) {
                    entry.ready.completeExceptionally(error)
                    if (!closed.get() && entry.valid) {
                        markFlushFailure(entry)
                        plugin.logger.severe("Could not prepare trail chunk $id: $error")
                    }
                }
            }
        }
    }

    private fun prepareEntry(entry: CachedChunk): CompletableFuture<Unit> =
        awaitForeignBarrier().thenCompose {
            callNative(entry) {
                NativeCapture(persistence.read(entry.chunk, storageKey), entry.chunk.world.minHeight,
                    entry.chunk.world.maxHeight, entry.revision.get())
            }
        }.thenCompose { captured ->
            codec.submit { decode(entry, captured) }.thenCompose { prepared ->
                callNative(entry) {
                    if (!foreignBarrier.isDone || entry.revision.get() != captured.revision) false
                    else {
                        entry.states = prepared.states
                        entry.count.set(prepared.states.size)
                        entry.pendingClears = null
                        entry.corrupt = prepared.corruption != null
                        if (entry.corrupt) {
                            corruptChunks.incrementAndGet()
                            corruptionSink(entry.chunk, requireNotNull(prepared.corruption))
                        }
                        if (prepared.dirty) markDirty(entry) else clearFlushFailure(entry)
                        entry.ready.complete(Unit)
                        true
                    }
                }.thenCompose { published ->
                    if (published) CompletableFuture.completedFuture(Unit) else prepareEntry(entry)
                }
            }
        }

    private fun decode(entry: CachedChunk, captured: NativeCapture): Prepared {
        var corruption: TrailChunkFormatException? = null
        val states = try {
            captured.bytes?.let(TrailChunkCodec::decode)?.also {
                validatePositions(it.keys, captured.minimumY, captured.maximumY)
            } ?: linkedMapOf()
        } catch (error: TrailChunkFormatException) {
            corruption = error
            linkedMapOf()
        }
        var dirty = corruption != null
        entry.pendingClears?.forEach { position ->
            if (states.remove(position) != null) dirty = true
        }
        return Prepared(ConcurrentSkipListMap(states), dirty, corruption)
    }

    private fun validatePositions(positions: Collection<Int>, minimumY: Int, maximumY: Int) {
        positions.forEach { if (TrailBlockPosition.y(it) !in minimumY until maximumY) throw TrailChunkFormatException("block position is outside the world height") }
    }

    private fun flush(entry: CachedChunk): Boolean {
        if (entry.flushing) return false
        val states = requireNotNull(entry.states)
        val revision = entry.revision.get()
        entry.flushing = true
        codec.submit { encode(states) }.whenComplete { encoded, error ->
            callNative(entry) {
                try {
                    if (error != null) recordFlushFailure(entry, error)
                    else if (entry.dirty && entry.revision.get() == revision && foreignBarrier.isDone) writePdc(entry, encoded)
                } catch (failure: Throwable) {
                    recordFlushFailure(entry, failure)
                } finally {
                    entry.flushing = false
                }
            }
        }
        return true
    }

    private fun encode(states: Map<Int, TrailBlockState>): ByteArray? {
        val snapshot = LinkedHashMap(states)
        return if (snapshot.isEmpty()) null else TrailChunkCodec.encode(snapshot)
    }

    private fun markDirty(entry: CachedChunk) {
        entry.revision.incrementAndGet()
        dirtyQueue += entry.id
        if (!entry.dirty) { entry.dirty = true; dirtyChunks.incrementAndGet() }
    }

    private fun writePdc(entry: CachedChunk, bytes: ByteArray?) {
        persistence.write(entry.chunk, storageKey, bytes)
        if (entry.dirty) { entry.dirty = false; dirtyChunks.decrementAndGet() }
        if (entry.corrupt) { entry.corrupt = false; corruptChunks.decrementAndGet() }
        clearFlushFailure(entry)
    }

    private fun recordFlushFailure(entry: CachedChunk, error: Throwable) {
        if (markFlushFailure(entry)) persistenceFailureSink(entry.chunk, error)
    }

    private fun markFlushFailure(entry: CachedChunk): Boolean {
        var first = false
        failedFlushes.compute(entry.id) { _, previous ->
            first = previous == null
            if (previous == null || previous < entry.sequence) entry.sequence else previous
        }
        return first
    }

    private fun clearFlushFailure(entry: CachedChunk) {
        failedFlushes.computeIfPresent(entry.id) { _, previous -> previous.takeIf { it > entry.sequence } }
    }

    private fun evict(entry: CachedChunk) {
        if (chunks.remove(entry.id, entry)) {
            dirtyQueue.remove(entry.id)
            clearFlushFailure(entry)
            cachedChunks.decrementAndGet()
            if (entry.dirty) dirtyChunks.decrementAndGet()
            if (entry.corrupt) corruptChunks.decrementAndGet()
        }
    }

    private fun nativeBlock(chunk: Chunk, packed: Int): Block =
        chunk.getBlock(TrailBlockPosition.localX(packed), TrailBlockPosition.y(packed), TrailBlockPosition.localZ(packed))
    private fun position(block: Block): Int = TrailBlockPosition.pack(block.x and 15, block.y, block.z and 15)
    private fun id(chunk: Chunk): ChunkId = ChunkId(chunk.world.uid, chunk.chunkKey)
    private fun chunkKey(x: Int, z: Int): Long = (x.toLong() and 0xffff_ffffL) or (z.toLong() shl 32)
    private fun requirePrimaryThread() { check(Bukkit.isPrimaryThread()) { "trail block storage must be accessed on the Paper primary thread" } }

    private data class ChunkId(val worldId: UUID, val chunkKey: Long)
    private class CachedChunk(val chunk: Chunk, val id: ChunkId, val sequence: Long) {
        @Volatile var valid = true
        @Volatile var states: ConcurrentSkipListMap<Int, TrailBlockState>? = null
        val ready = CompletableFuture<Unit>()
        var tail = CompletableFuture.completedFuture(Unit)
        @Volatile var pendingClears: MutableSet<Int>? = null
        val revision = AtomicLong()
        val count = AtomicInteger()
        var flushing = false
        @Volatile var dirty = false
        var corrupt = false
    }
    private data class NativeCapture(val bytes: ByteArray?, val minimumY: Int, val maximumY: Int, val revision: Long)
    private data class Prepared(val states: ConcurrentSkipListMap<Int, TrailBlockState>, val dirty: Boolean, val corruption: TrailChunkFormatException?)
    private data class PositionId(val chunk: ChunkId, val position: Int)
    private class PendingPosition {
        var count = 0
        @Volatile var foreignSequence = 0L
        @Volatile var ownRevision = 0L
        @Volatile var ownData: String? = null
    }
    internal class MutationGuard(val isCurrent: () -> Boolean, private val release: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean()
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
    private data class ForeignBatch(val sequence: Long, val next: () -> Block?)
    private class ForeignCursor(val completion: CompletableFuture<Unit>) {
        val batches = ArrayDeque<ForeignBatch>()
        var current: ForeignBatch? = null
    }
    private companion object {
        const val MAX_PENDING_OPERATIONS = 4096
        const val UNLOAD_ENCODE_LIMIT = 256
    }
}

private fun Throwable.rootCause(): Throwable =
    if ((this is CompletionException || this is java.util.concurrent.ExecutionException) && cause != null) requireNotNull(cause).rootCause() else this
