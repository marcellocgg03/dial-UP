package dev.t2u.media

// GPL-3.0-only. Port of the cache half of reference/tube2upnp/src/mediaServer.js (#pruneCache, #reuse, #pin,
// cacheInfo): one size cap over the built files and the downloaded sources, least-recently-used eviction by file
// modification time, pins for files in use. Pure JVM; the directory belongs to the file builder and nothing outside
// it is ever touched.

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Default cache cap in MB. Node's default is 512; a phone has less room. */
const val DEFAULT_CACHE_MB = 256

/** [DEFAULT_CACHE_MB] in bytes. */
const val DEFAULT_CACHE_LIMIT_BYTES = DEFAULT_CACHE_MB * 1_048_576L

/** True for the names of finished cache files: built `.m4a` / `.flac` and downloaded `.source` (Node `CACHE_FILE`). */
fun isCacheFileName(name: String): Boolean = name.endsWith(".m4a") || name.endsWith(".flac") || name.endsWith(".source")

/**
 * True for a name a manifest (`.transient`, `.uncached`) may list: a cache file name that is a plain name, not a path
 * (`../x.m4a`, `/abs/x.m4a` and `a/b.m4a` are not). A manifest is untrusted text on disk and its lines reach delete calls.
 */
internal fun isManifestName(name: String): Boolean = isCacheFileName(name) && File(name).name == name

/** The event of a pass that ignored [count] manifest lines: where and how many, never a name (a name is untrusted text). */
private fun manifestNamesIgnored(where: String, count: Int): Map<String, Any?> =
    mapOf("event" to "cache-manifest-name-ignored", "where" to where, "count" to count)

/** What the cache holds now: the number and total size of finished files, and the cap in force at the time. */
data class CacheInfo(
    val files: Int,
    val bytes: Long,
    val limitBytes: Long,
    val temporaryFiles: Int = 0,
    val temporaryBytes: Long = 0,
)

/**
 * The cache over the builder's directory [dir]. [limitBytes] is read inside every prune and never remembered, so a
 * cap changed while the app runs (the deferred cache slider) applies to the next prune. Events go to [onEvent] as maps.
 *
 * Only finished retained files count toward the cache limit. Completed temporary files are tracked separately, in
 * the `.transient` manifest, and are deleted once discarded and no longer read; `.part`, `.download` and `.info.json` files are
 * in-progress or leftover.
 *
 * Pins are counted per file name in memory. A pinned file is skipped by eviction and [clear].
 */
class FileCache(
    dir: File,
    private val limitBytes: () -> Long,
    private val onEvent: (Map<String, Any?>) -> Unit = {},
) {
    private val dir: File = dir.absoluteFile
    private val lock = Any()
    private val pins = HashMap<String, Int>()
    private val transientManifest = File(this.dir, ".transient")
    private val transient: MutableSet<String> = loadTransient()
    private val disposalRequested = HashSet<String>()

    /** The names the manifest lists; an unreadable or corrupt manifest is reported and treated as empty, never thrown. */
    private fun loadTransient(): MutableSet<String> {
        if (!transientManifest.isFile) return mutableSetOf()
        return try {
            // strict decoding: readLines would quietly replace bytes that are not UTF-8, hiding a damaged file
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(Files.readAllBytes(transientManifest.toPath())))
                .toString()
            text.lines().filter { isManifestName(it) }.toMutableSet()
        } catch (e: IOException) {
            emit(mapOf("event" to "cache-transient-unreadable", "error" to e.javaClass.simpleName))
            mutableSetOf()
        } catch (e: RuntimeException) {
            emit(mapOf("event" to "cache-transient-unreadable", "error" to e.javaClass.simpleName))
            mutableSetOf()
        }
    }

    private fun saveTransient() {
        if (transient.isEmpty()) {
            Files.deleteIfExists(transientManifest.toPath())
            return
        }
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create cache directory: $dir")
        val temp = Files.createTempFile(dir.toPath(), "manifest-", ".part")
        try {
            Files.write(temp, transient.sorted())
            Files.move(temp, transientManifest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun disposeIfUnused(name: String) {
        if (name !in disposalRequested || pins.containsKey(name)) return
        if (name !in transient && !File(dir, name).exists()) return
        if (name in transient) {
            Files.deleteIfExists(File(dir, name).toPath())
            transient.remove(name)
            saveTransient()
        }
        disposalRequested.remove(name)
    }

    /** A completed temporary file is admitted only if its actual size fits after evicting unused entries. */
    fun publish(part: File, file: File, eligible: Boolean = true): Boolean = synchronized(lock) {
        require(file.absoluteFile.parentFile == dir && isCacheFileName(file.name))
        val size = part.length()
        require(size > 0) { "Cannot publish empty media" }
        val name = file.name
        val limit = limitBytes()
        val entries = listCacheFiles().filter { it.name !in transient && it.name != name }
            .sortedWith(compareBy<Entry> { it.modified }.thenBy { it.name })
        var total = entries.sumOf { it.size }
        val evictable = entries.filterNot { pins.containsKey(it.name) }.sumOf { it.size }
        if (eligible && limit > 0 && size <= limit && total - evictable <= limit - size) {
            for (entry in entries) {
                if (total <= limit - size) break
                if (pins.containsKey(entry.name)) continue
                val old = File(dir, entry.name)
                if (old.delete() || !old.exists()) {
                    total -= entry.size
                } else {
                    emit(mapOf("event" to "cache-eviction-failed", "file" to entry.name))
                }
            }
        }
        val retained = eligible && limit > 0 && size <= limit && total <= limit - size
        // Mark before publishing so a crash cannot turn temporary media into reusable cache.
        transient.add(name)
        saveTransient()
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        if (retained) {
            transient.remove(name)
            saveTransient()
        }
        emit(mapOf("event" to "cache-admission", "file" to name, "bytes" to size, "retained" to retained))
        disposeIfUnused(name)
        retained
    }

    fun isTransient(file: File): Boolean = synchronized(lock) { file.name in transient }

    fun discardWhenUnused(file: File) = synchronized(lock) {
        require(file.absoluteFile.parentFile == dir)
        disposalRequested.add(file.name)
        disposeIfUnused(file.name)
    }

    fun forgetDiscardIfMissing(file: File) = synchronized(lock) {
        if (!file.exists() && file.name !in transient) disposalRequested.remove(file.name)
    }

    /** Names seen by a scan or by a prune under a positive limit: files that were kept, and so are never dropped by a zero limit. */
    private val known = HashSet<String>()

    /** Files created while the limit was 0: the only ones a zero limit may delete, once nothing reads them. */
    private val uncached = HashSet<String>()

    /** Persists [uncached] in the cache dir, so a restart of the media server does not adopt those files as kept ones. */
    private val manifest get() = File(dir, MANIFEST)

    private fun saveManifest() {
        runCatching {
            if (uncached.isEmpty()) manifest.delete() else {
                dir.mkdirs()
                manifest.writeText(uncached.sorted().joinToString("\n"))
            }
        }
    }

    /** The video ids of the last two builds seen under a zero limit: the track that plays and the one queued next stay (gapless). */
    private val recentIds = ArrayList<String>()

    /** Sets the modification time of [file] to now: LRU order that survives a restart (Node `#reuse` uses utimes). */
    fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }

    /**
     * Pins [file] (a response is reading it, or ffmpeg is) and touches it. The returned release is one-shot: calling
     * it a second time does not unpin another holder (Node `#pin`). A file outside the cache directory is not pinned.
     */
    fun pin(file: File): () -> Unit {
        val name = file.name
        if (file.absoluteFile.parentFile != dir) return {}
        synchronized(lock) { pins.merge(name, 1, Int::plus) }
        touch(file)
        var released = false
        return {
            synchronized(lock) {
                if (!released) {
                    released = true
                    val left = (pins[name] ?: 1) - 1
                    if (left <= 0) pins.remove(name) else pins[name] = left
                    try {
                        disposeIfUnused(name)
                    } catch (e: IOException) {
                        // the pin is already dropped; the disposal stays requested and runs at the next chance
                        emit(mapOf("event" to "cache-unpin-failed", "error" to e.javaClass.simpleName))
                    }
                }
            }
        }
    }

    fun isPinned(name: String): Boolean = synchronized(lock) { pins.containsKey(name) }

    /** Counts only non-empty regular files whose name passes [isCacheFileName]; the limit is read now. */
    fun info(): CacheInfo = synchronized(lock) {
        var files = 0
        var bytes = 0L
        var temporaryFiles = 0
        var temporaryBytes = 0L
        for (f in listCacheFiles()) {
            if (f.name in transient) {
                temporaryFiles++
                temporaryBytes += f.size
                continue
            }
            files++
            bytes += f.size
        }
        CacheInfo(files, bytes, limitBytes(), temporaryFiles, temporaryBytes)
    }

    /**
     * Deletes the least-recently-used cache files, oldest modification time first (ties by name), until the total
     * fits the limit read now. Never chosen: names in [keep] (the file just built and its source: they
     * survive even when they alone exceed the cap) and pinned names.
     *
     * Pairing: when a built file goes and no other built file of its video remains, the video's `.source`
     * goes in the same step, unless [busy] says a build or download of that video is running, or the source is
     * kept or pinned. A source whose video still has a built file, or is busy, is skipped at its turn; an orphan
     * source is an ordinary LRU entry. Returns the number of files deleted.
     */
    fun prune(keep: Set<String> = emptySet(), busy: (String) -> Boolean = { false }): Int = synchronized(lock) {
        val limit = limitBytes()
        val entries = listCacheFiles().filter { it.name !in transient }.sortedWith(compareBy<Entry> { it.modified }.thenBy { it.name })
        val present = entries.map { it.name }.toHashSet()
        if (limit <= 0L) return@synchronized pruneUncached(entries, keep, busy)
        known.addAll(present)
        if (uncached.isNotEmpty()) {
            uncached.clear()
            saveManifest()
        }
        val sizes = entries.associate { it.name to it.size }
        var total = entries.sumOf { it.size }
        var evicted = 0
        var freed = 0L
        var skippedPinned = 0

        fun remove(name: String): Boolean {
            val gone = File(dir, name).let { it.delete() || !it.exists() }
            if (gone && present.remove(name)) {
                val size = sizes.getValue(name)
                total -= size
                freed += size
                evicted++
            }
            return gone
        }

        for (e in entries) {
            if (total <= limit) break
            val name = e.name
            if (name !in present || name in keep) continue
            if (pins.containsKey(name)) {
                skippedPinned++
                continue
            }
            val id = builtId(name)
            if (id == null && name.endsWith(".source")) {
                val sid = name.removeSuffix(".source")
                if (present.any { builtId(it) == sid } || busy(sid)) continue
            }
            if (!remove(name)) continue
            if (id != null && present.none { builtId(it) == id }) {
                val source = "$id.source"
                if (source in present && source !in keep && !pins.containsKey(source) && !busy(id)) remove(source)
            }
        }
        if (evicted > 0) {
            emit(
                mapOf(
                    "event" to "cache-prune",
                    "evicted" to evicted,
                    "freedBytes" to freed,
                    "totalBytes" to total,
                    "limitBytes" to limit,
                    "pinned" to skippedPinned,
                    // The pipe range cache and the read-ahead windows are separate budgets.
                    "covers" to "built and source files",
                ),
            )
        }
        evicted
    }

    /**
     * The zero limit: nothing that was kept before is ever evicted ("0 MB" stops new files from being cached, it does not
     * empty the cache). The files in [keep] that no scan or positive-limit prune has seen are the ones this run made, so they
     * count as uncached; the uncached ones that are neither in [keep], pinned nor busy go.
     */
    private fun pruneUncached(entries: List<Entry>, keep: Set<String>, busy: (String) -> Boolean): Int {
        var changed = false
        for (e in entries) if (e.name in keep && e.name !in known && uncached.add(e.name)) changed = true
        for (name in keep) {
            val id = idOf(name) ?: continue
            if (name in known) continue
            recentIds.remove(id)
            recentIds.add(id)
            while (recentIds.size > 2) recentIds.removeAt(0)
        }
        var evicted = 0
        for (e in entries) {
            val name = e.name
            if (name !in uncached || name in keep || pins.containsKey(name) || idOf(name) in recentIds) continue
            if (name.endsWith(".source") && busy(name.removeSuffix(".source"))) continue
            if (File(dir, name).let { it.delete() || !it.exists() }) {
                uncached.remove(name)
                evicted++
                changed = true
            }
        }
        if (changed) saveManifest()
        return evicted
    }

    /** Deletes the unpinned files made under a zero limit (a bridge stop): nothing that was cached before is touched. */
    fun dropUncachedFiles(): Int = synchronized(lock) {
        var removed = 0
        var ignored = 0
        for (name in uncached.toList()) {
            if (!isManifestName(name)) {
                // Never a delete for a name that is not a plain cache file name (the scan already keeps these out of the set).
                uncached.remove(name)
                ignored++
                continue
            }
            if (pins.containsKey(name)) continue
            if (File(dir, name).let { it.delete() || !it.exists() }) {
                uncached.remove(name)
                removed++
            }
        }
        if (ignored > 0) emit(manifestNamesIgnored("drop", ignored))
        saveManifest()
        for (name in transient.toList()) {
            if (pins.containsKey(name)) continue
            Files.deleteIfExists(File(dir, name).toPath())
            transient.remove(name)
            removed++
        }
        saveTransient()
        removed
    }

    /**
     * The start scan (Node `start`): the whole directory belongs to the builder, so every regular file that is
     * not a finished non-empty cache file goes (`.part`, `.source.download`, `.info.json`, yt-dlp leftovers such as
     * `.ytdl` and `.part-Frag`, empty files, anything foreign); the rest is kept, then pruned to the current cap.
     * Creates the directory when missing. Only names listed from [dir] are ever deleted.
     */
    fun scan(): CacheInfo {
        dir.mkdirs()
        var removed = 0
        var kept = 0
        var keptBytes = 0L
        synchronized(lock) {
            for (name in transient.toList()) {
                Files.deleteIfExists(File(dir, name).toPath())
                transient.remove(name)
            }
            saveTransient()
            // Files made under a zero limit by an earlier run of the server stay uncached, not adopted as kept.
            // Only plain cache file names count: the others are ignored, counted once, and gone at the next manifest save.
            runCatching {
                if (manifest.isFile) {
                    var ignored = 0
                    for (line in manifest.readLines()) {
                        if (line.isBlank()) continue
                        if (isManifestName(line)) uncached.add(line) else ignored++
                    }
                    if (ignored > 0) emit(manifestNamesIgnored("scan", ignored))
                }
            }
            for (name in dir.list().orEmpty()) {
                val f = File(dir, name)
                if (!f.isFile || name == MANIFEST || name == transientManifest.name) continue
                if (isCacheFileName(name) && f.length() > 0) {
                    if (name !in uncached) known.add(name)
                    kept++
                    keptBytes += f.length()
                } else if (f.delete()) {
                    removed++
                }
            }
        }
        emit(mapOf("event" to "cache-scan", "kept" to kept, "keptBytes" to keptBytes, "removed" to removed))
        prune()
        return info()
    }

    /** Deletes every unpinned cache file (Node `clearCache`) and returns how many went. */
    fun clear(): Int = synchronized(lock) {
        var removed = 0
        var inUse = 0
        for (name in dir.list().orEmpty()) {
            if (!isCacheFileName(name)) continue
            if (pins.containsKey(name)) {
                inUse++
                continue
            }
            val f = File(dir, name)
            if (f.isFile && f.delete()) {
                if (transient.remove(name)) saveTransient()
                removed++
            }
        }
        emit(mapOf("event" to "cache-clear", "removed" to removed, "keptInUse" to inUse))
        removed
    }

    /** Deletes every regular file that is not a cache file: the temp files of builds a stop cancelled. */
    fun deleteTempFiles() {
        synchronized(lock) {
            for (name in dir.list().orEmpty()) {
                if (isCacheFileName(name) || name == MANIFEST || name == transientManifest.name) continue
                val f = File(dir, name)
                if (f.isFile) runCatching { f.delete() }
            }
        }
    }

    // ------------------------------------------------------------------------------------ listing

    private class Entry(val name: String, val size: Long, val modified: Long)

    /** Non-empty regular cache files by name; a file that vanishes between listing and stat is skipped. */
    private fun listCacheFiles(): List<Entry> {
        val names = dir.list() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (name in names) {
            if (!isCacheFileName(name)) continue
            val f = File(dir, name)
            val size = f.length()
            val modified = f.lastModified()
            if (size > 0 && modified > 0 && f.isFile) out.add(Entry(name, size, modified))
        }
        return out
    }

    /** The video id of a built file name `<11-char id>-<format>-<int>.<ext>`, or null for anything else. */
    private fun idOf(name: String): String? = builtId(name) ?: name.takeIf { it.endsWith(".source") }?.removeSuffix(".source")

    private fun builtId(name: String): String? = BUILT.matchEntire(name)?.groupValues?.get(1)

    private fun emit(event: Map<String, Any?>) {
        try {
            onEvent(event)
        } catch (_: Throwable) {
            // logging must never break the cache
        }
    }

    private companion object {
        const val MANIFEST = ".uncached"
        val BUILT = Regex("([A-Za-z0-9_-]{11})-[a-z0-9]+-\\d+\\.(?:m4a|flac)")
    }
}

/** Moves finished files and removes obsolete range-cache data from a legacy media buffer; [onEvent] is the migration's event sink. */
fun migrateMediaBufferDir(from: File, to: File, onEvent: (Map<String, Any?>) -> Unit = {}) {
    migrateCacheDir(File(from, "files"), File(to, "files"), onEvent)
    val oldRanges = File(from, "range-cache")
    if (!oldRanges.exists()) return
    val files = oldRanges.listFiles() ?: throw IOException("Cannot list legacy range cache directory: $oldRanges")
    for (file in files) {
        if (file.isFile && (file.name.endsWith(".part") || file.name.endsWith(".bin"))) Files.delete(file.toPath())
    }
}

/**
 * Moves a legacy cache into [to], preserving existing destination files and the zero-limit manifest. A manifest line
 * that is not a plain cache file name is dropped; the count of those goes once to [onEvent] (never a name).
 */
fun migrateCacheDir(from: File, to: File, onEvent: (Map<String, Any?>) -> Unit = {}): Int {
    if (!from.exists()) return 0
    val names = from.list() ?: throw IOException("Cannot list legacy cache directory: $from")
    if (!to.isDirectory && !to.mkdirs() && !to.isDirectory) throw IOException("Cannot create cache directory: $to")

    val oldManifest = File(from, ".uncached")
    if (oldManifest.isFile) {
        val newManifest = File(to, ".uncached")
        val entries = ((if (newManifest.isFile) newManifest.readLines() else emptyList()) + oldManifest.readLines()).filter { it.isNotBlank() }
        val plain = entries.filter { isManifestName(it) }
        val ignored = entries.size - plain.size
        if (ignored > 0) {
            try {
                onEvent(manifestNamesIgnored("migrate", ignored))
            } catch (_: Throwable) {
                // logging must never break the migration
            }
        }
        newManifest.writeText(plain.distinct().sorted().joinToString("\n"))
        Files.delete(oldManifest.toPath())
    }

    var moved = 0
    for (name in names) {
        val src = File(from, name)
        if (!src.isFile || name == ".uncached") continue
        if (!isCacheFileName(name)) {
            Files.delete(src.toPath())
            continue
        }
        val dst = File(to, name)
        if (dst.exists()) {
            if (!dst.isFile) throw IOException("Cache destination is not a file: $dst")
            Files.delete(src.toPath())
            continue
        }
        if (!src.renameTo(dst)) {
            val temp = Files.createTempFile(to.toPath(), "migration-", ".part")
            try {
                Files.copy(src.toPath(), temp, StandardCopyOption.REPLACE_EXISTING)
                Files.move(temp, dst.toPath())
                Files.delete(src.toPath())
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        moved++
    }
    return moved
}
