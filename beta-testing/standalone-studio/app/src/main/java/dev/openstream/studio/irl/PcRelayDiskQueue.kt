package dev.openstream.studio.irl

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable on-disk FIFO queue for 2-second MPEG-TS segments bound for the Home PC relay.
 * Uses a shared per-directory lock so two instances pointing at the same directory cannot
 * race on begin/append/acknowledge/clearFinished. HTTP I/O never holds [dirLock].
 */
internal class PcRelayDiskQueue(private val root: File) {
    data class Run(
        val pairing: PcRelayPairing,
        val id: String,
        val next: Long,
        val ended: Boolean,
        val needsRebase: Boolean = false,
    )

    data class Chunk(
        val sequence: Long,
        val file: File,
        val durationMs: Long,
        val captureTimeMs: Long,
    )

    private val dirLock = lockFor(root)
    private val stateFile = File(root, "run.properties")
    private val tempState = File(root, "run.properties.tmp")
    private val tempChunk = File(root, ".segment")
    private val rebaseStage = File(root, ".rebase_stage")

    init {
        synchronized(dirLock) {
            root.mkdirs()
            tempState.delete()
            tempChunk.deleteRecursively()
            recoverInterruptedRebaseLocked()
        }
    }

    fun run(): Run? = synchronized(dirLock) { runLocked() }

    private fun runLocked(): Run? {
        if (!stateFile.exists()) return null
        return runCatching {
            val props = Properties().apply { FileInputStream(stateFile).use { load(it) } }
            Run(
                pairing = PcRelayPairing(
                    relay = props.getProperty("relay") ?: error("missing relay"),
                    session = props.getProperty("session") ?: error("missing session"),
                    token = props.getProperty("token") ?: error("missing token"),
                ),
                id = props.getProperty("runId") ?: error("missing runId"),
                next = props.getProperty("next")?.toLong() ?: error("missing next"),
                ended = props.getProperty("ended")?.toBooleanStrictOrNull() ?: false,
                needsRebase = props.getProperty("needsRebase")?.toBooleanStrictOrNull() ?: false,
            )
        }.getOrNull()
    }

    private fun runDir(runId: String): File = File(root, "run_$runId")

    fun begin(pairing: PcRelayPairing, runId: String) = synchronized(dirLock) {
        for (child in root.listFiles().orEmpty()) {
            if (child.name != "run.properties.tmp") child.deleteRecursively()
        }
        runDir(runId).mkdirs()
        writeStateLocked(Run(pairing, runId, next = 0L, ended = false, needsRebase = false))
    }

    fun append(bytes: ByteArray, durationMs: Long, captureTimeMs: Long, expectedRunId: String? = null) = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized
        if (expectedRunId != null && current.id != expectedRunId) return@synchronized
        if (current.ended) return@synchronized
        require(durationMs in 200L..6_000L) { "Segment duration out of range: $durationMs" }
        require(bytes.size <= MAX_SEGMENT_BYTES) { "Segment exceeds 32 MiB" }
        val rDir = runDir(current.id).apply { mkdirs() }
        val existing = chunkDirs(current.id)
        val pendingBytes = existing.sumOf { File(it, "media.ts").length() }
        val pendingDuration = existing.sumOf { readMeta(it).first }
        var state = current
        if (pendingBytes + bytes.size > MAX_QUEUE_BYTES || pendingDuration + durationMs > MAX_QUEUE_DURATION_MS) {
            existing.firstOrNull()?.let { oldest ->
                val seq = oldest.name.toLongOrNull()
                if (seq != null && seq == state.next) {
                    state = state.copy(next = seq + 1, needsRebase = true)
                    writeStateLocked(state)
                }
                oldest.deleteRecursively()
            }
        }
        val nextSeq = (existing.lastOrNull()?.name?.toLongOrNull()?.plus(1L)) ?: state.next
        tempChunk.deleteRecursively()
        tempChunk.mkdirs()
        FileOutputStream(File(tempChunk, "media.ts")).use { out ->
            out.write(bytes)
        }
        val meta = Properties().apply {
            setProperty("duration", durationMs.toString())
            setProperty("captureTime", captureTimeMs.toString())
        }
        FileOutputStream(File(tempChunk, "meta.properties")).use { out ->
            meta.store(out, null)
        }
        val target = File(rDir, "%012d".format(nextSeq))
        Files.move(tempChunk.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    fun head(expectedRunId: String? = null): Chunk? = synchronized(dirLock) { headLocked(expectedRunId) }

    private fun headLocked(expectedRunId: String?): Chunk? {
        val current = runLocked() ?: return null
        if (expectedRunId != null && current.id != expectedRunId) return null
        val dirs = chunkDirs(current.id)
        for (dir in dirs) {
            val seq = dir.name.toLongOrNull() ?: continue
            if (seq < current.next) {
                dir.deleteRecursively()
                continue
            }
            val (durationMs, captureTimeMs) = readMeta(dir)
            val media = File(dir, "media.ts")
            if (!media.exists()) {
                dir.deleteRecursively()
                continue
            }
            return Chunk(seq, media, durationMs, captureTimeMs)
        }
        return null
    }

    fun acknowledge(sequence: Long, expectedRunId: String? = null) = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized
        if (expectedRunId != null && current.id != expectedRunId) return@synchronized
        if (sequence >= current.next) {
            writeStateLocked(current.copy(next = sequence + 1))
        }
        File(runDir(current.id), "%012d".format(sequence)).deleteRecursively()
    }

    fun finishCapture(expectedRunId: String) = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized
        if (current.id != expectedRunId) return@synchronized
        if (!current.ended) {
            writeStateLocked(current.copy(ended = true))
        }
    }

    /**
     * Re-indexes remaining pending segments starting from 0 under [newRunId]'s isolated directory.
     */
    fun rebaseToNewRun(newRunId: String, expectedRunId: String? = null) = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized
        if (expectedRunId != null && current.id != expectedRunId) return@synchronized
        val pending = chunkDirs(current.id).filter { (it.name.toLongOrNull() ?: -1L) >= current.next }
        rebaseStage.deleteRecursively()
        rebaseStage.mkdirs()
        for ((idx, dir) in pending.withIndex()) {
            val staged = File(rebaseStage, "%012d".format(idx))
            Files.move(dir.toPath(), staged.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        runDir(current.id).deleteRecursively()
        runDir(newRunId).mkdirs()
        writeStateLocked(current.copy(id = newRunId, next = 0L, needsRebase = false))
        restoreStagedSegmentsLocked(newRunId)
    }

    fun clearFinished(expectedRunId: String? = null) = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized
        if (expectedRunId != null && current.id != expectedRunId) return@synchronized
        if (current.ended && headLocked(expectedRunId) == null) {
            stateFile.delete()
            runDir(current.id).deleteRecursively()
        }
    }

    fun pendingCount(): Int = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized 0
        chunkDirs(current.id).count { (it.name.toLongOrNull() ?: -1L) >= current.next }
    }

    fun pendingDurationMs(): Long = synchronized(dirLock) {
        val current = runLocked() ?: return@synchronized 0L
        chunkDirs(current.id)
            .filter { (it.name.toLongOrNull() ?: -1L) >= current.next }
            .sumOf { readMeta(it).first }
    }

    private fun recoverInterruptedRebaseLocked() {
        if (!rebaseStage.exists()) return
        val current = runLocked()
        if (current != null) {
            if (current.next != 0L) {
                writeStateLocked(current.copy(next = 0L, needsRebase = true))
            }
            restoreStagedSegmentsLocked(current.id)
        } else {
            rebaseStage.deleteRecursively()
        }
    }

    private fun restoreStagedSegmentsLocked(runId: String) {
        if (!rebaseStage.exists()) return
        val rDir = runDir(runId).apply { mkdirs() }
        val stagedDirs = rebaseStage.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.length == 12 && it.name.all(Char::isDigit) }
            .sortedBy { it.name }
        for (staged in stagedDirs) {
            val target = File(rDir, staged.name)
            if (!target.exists()) {
                Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        }
        rebaseStage.deleteRecursively()
    }

    private fun chunkDirs(runId: String): List<File> =
        runDir(runId).listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.length == 12 && it.name.all(Char::isDigit) }
            .sortedBy { it.name }

    private fun readMeta(dir: File): Pair<Long, Long> = runCatching {
        val props = Properties().apply { FileInputStream(File(dir, "meta.properties")).use { load(it) } }
        (props.getProperty("duration")?.toLong() ?: 2_000L) to (props.getProperty("captureTime")?.toLong() ?: 0L)
    }.getOrDefault(2_000L to 0L)

    private fun writeStateLocked(run: Run) {
        val props = Properties().apply {
            setProperty("relay", run.pairing.relay)
            setProperty("session", run.pairing.session)
            setProperty("token", run.pairing.token)
            setProperty("runId", run.id)
            setProperty("next", run.next.toString())
            setProperty("ended", run.ended.toString())
            setProperty("needsRebase", run.needsRebase.toString())
        }
        FileOutputStream(tempState).use { out ->
            props.store(out, null)
            out.fd.sync()
        }
        Files.move(tempState.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val MAX_SEGMENT_BYTES = 32 * 1024 * 1024
        const val MAX_QUEUE_BYTES = 1024L * 1024 * 1024 // 1 GiB
        const val MAX_QUEUE_DURATION_MS = 180_000L // 3 minutes of full-quality footage on disk

        private val dirLocks = ConcurrentHashMap<String, Any>()
        private fun lockFor(dir: File): Any = dirLocks.computeIfAbsent(dir.canonicalPath) { Any() }
    }
}
