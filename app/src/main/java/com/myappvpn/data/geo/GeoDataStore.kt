package com.myappvpn.data.geo

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/** What the active geo databases are. Persisted as `geo/meta.properties`. */
data class GeoMeta(
    /** [GeoDataStore.SOURCE_ASSET] (bundled in the APK) or [GeoDataStore.SOURCE_DOWNLOAD]. */
    val source: String,
    /** When a downloaded set was activated (epoch ms); 0 for the bundled set. */
    val updatedAt: Long = 0,
    /** Lowercase hex SHA-256 per file name; empty = not computed yet (bundled set). */
    val sha256: Map<String, String> = emptyMap(),
    /** Byte size per file name — cheap integrity check on every Xray start. */
    val sizes: Map<String, Long> = emptyMap(),
    /** APK `lastUpdateTime` the bundled set was extracted from (re-extract after an app update). */
    val apkStamp: Long = 0,
    /** Host the downloaded set came from (shown in diagnostics). */
    val mirrorHost: String = "",
) {
    fun toProperties(): Properties = Properties().apply {
        setProperty("source", source)
        setProperty("updatedAt", updatedAt.toString())
        setProperty("apkStamp", apkStamp.toString())
        setProperty("mirrorHost", mirrorHost)
        for ((name, sha) in sha256) setProperty("sha256.$name", sha)
        for ((name, size) in sizes) setProperty("size.$name", size.toString())
    }

    companion object {
        fun fromProperties(p: Properties): GeoMeta? {
            val source = p.getProperty("source") ?: return null
            val sha = mutableMapOf<String, String>()
            val sizes = mutableMapOf<String, Long>()
            for (key in p.stringPropertyNames()) {
                when {
                    key.startsWith("sha256.") -> sha[key.removePrefix("sha256.")] = p.getProperty(key)
                    key.startsWith("size.") ->
                        p.getProperty(key).toLongOrNull()?.let { sizes[key.removePrefix("size.")] = it }
                }
            }
            return GeoMeta(
                source = source,
                updatedAt = p.getProperty("updatedAt")?.toLongOrNull() ?: 0,
                sha256 = sha,
                sizes = sizes,
                apkStamp = p.getProperty("apkStamp")?.toLongOrNull() ?: 0,
                mirrorHost = p.getProperty("mirrorHost").orEmpty(),
            )
        }
    }
}

/**
 * Owns the geo databases Xray reads (`xray.location.asset` = [activeDir], i.e. filesDir — the same
 * place they always lived, so XrayManager / XrayMicroTest keep working unchanged).
 *
 * Layout under [workDir] (`filesDir/geo`): `meta.properties` (describes the active set),
 * `prev/` (the set replaced by the last update — rollback target), `staging/` (a download being
 * verified). Every file lands in [activeDir] by an atomic rename, so a starting Xray sees either
 * the old or the new file, never a half-written or missing one. The bundled APK assets are the
 * ultimate fallback: missing/damaged active files are restored from `prev/` (if it is intact) or
 * re-extracted from assets.
 *
 * All mutations are serialized by one process-wide lock (Xray starts, micro-tests and the update
 * worker each create their own instance).
 */
class GeoDataStore(
    val activeDir: File,
    private val workDir: File,
    private val openAsset: (String) -> InputStream,
    private val apkStamp: Long,
    private val minBytes: Long = GeoDataSource.MIN_FILE_BYTES,
    private val files: List<String> = GeoDataSource.FILES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val SOURCE_ASSET = "asset"
        const val SOURCE_DOWNLOAD = "download"
        private const val META = "meta.properties"
        private val LOCK = Any()

        // An app update restarts the process, so the install time is constant per process.
        @Volatile private var cachedApkStamp: Long? = null

        fun forContext(context: Context): GeoDataStore {
            val app = context.applicationContext ?: context
            val stamp = cachedApkStamp ?: try {
                app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
            } catch (e: Exception) {
                0L
            }.also { cachedApkStamp = it }
            return GeoDataStore(
                activeDir = app.filesDir,
                workDir = File(app.filesDir, "geo"),
                openAsset = { name -> app.assets.open("xray/$name") },
                apkStamp = stamp,
            )
        }
    }

    private val metaFile get() = File(workDir, META)
    private val prevDir get() = File(workDir, "prev")
    val stagingDir: File get() = File(workDir, "staging")

    fun meta(): GeoMeta? = synchronized(LOCK) { readMeta(metaFile) }

    fun hasPrevious(): Boolean = synchronized(LOCK) { isIntact(prevDir, readMeta(File(prevDir, META))) }

    /**
     * Makes sure Xray has usable files; cheap when everything is in place (stat + tiny file read).
     *  - intact downloaded set → kept (also across app updates);
     *  - intact bundled set from the current APK → kept;
     *  - bundled set from an older APK / no meta (pre-2.4 installs) → re-extracted from assets;
     *  - damaged/missing → restored from `prev/` if intact, else from assets.
     * Returns the active meta (null if even the assets are unavailable).
     */
    fun ensureActive(): GeoMeta? = synchronized(LOCK) {
        val meta = readMeta(metaFile)
        val intact = isIntact(activeDir, meta)
        if (intact && meta != null) {
            if (meta.source == SOURCE_DOWNLOAD || meta.apkStamp == apkStamp) return meta
        }
        if (!intact && meta?.source == SOURCE_DOWNLOAD && restorePrevLocked()) {
            logW("Active geo files damaged — restored the previous set")
            return readMeta(metaFile)
        }
        extractAssetsLocked() ?: meta.takeIf { intact }
    }

    /**
     * Xray refused the active files (geodata error at start): drop to the previous set if there
     * is one, otherwise back to the bundled assets. Returns the new meta, null if nothing changed.
     */
    fun recover(): GeoMeta? = synchronized(LOCK) {
        val meta = readMeta(metaFile)
        if (meta?.source == SOURCE_DOWNLOAD && restorePrevLocked()) {
            val restored = readMeta(metaFile)
            // The previous set may itself be a download that's just as broken — next recover()
            // then falls through to the assets (prev now equals active, so restoring is a no-op).
            if (restored != meta) return restored
        }
        extractAssetsLocked()
    }

    /**
     * Whether the active files are actually damaged: missing / wrong size, or — when the meta has
     * them — a SHA-256 mismatch (reads ~30 MB; only called after Xray rejected the files).
     * A geodata error with intact files is something else (e.g. a tag missing from the set).
     */
    fun activeLooksDamaged(): Boolean = synchronized(LOCK) {
        val meta = readMeta(metaFile)
        if (!isIntact(activeDir, meta)) return@synchronized true
        meta?.sha256.orEmpty().any { (name, sha) ->
            val f = File(activeDir, name)
            name in files && sha.isNotEmpty() &&
                !(try { GeoChecksum.sha256(f) } catch (e: IOException) { "" }).equals(sha, ignoreCase = true)
        }
    }

    /** Puts back the set replaced by the last [install]. False if there is none / it's damaged. */
    fun rollback(): Boolean = synchronized(LOCK) { restorePrevLocked() }

    /** Empty staging directory for a new download. */
    fun prepareStaging(): File = synchronized(LOCK) {
        val dir = stagingDir
        dir.deleteRecursively()
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create ${dir.name}")
        dir
    }

    fun clearStaging() {
        synchronized(LOCK) { stagingDir.deleteRecursively() }
    }

    /**
     * Activates the (already verified + validated) files in [staging]: the current set is kept
     * in `prev/` (hard link, copy as fallback), then each staged file is renamed over the active
     * one. Any failure puts the previous set back. Returns true on success.
     */
    fun install(staging: File, newMeta: GeoMeta): Boolean = synchronized(LOCK) {
        if (files.any { !File(staging, it).isFile }) return false
        val oldMeta = readMeta(metaFile)
        try {
            val prev = prevDir
            prev.deleteRecursively()
            if (!prev.mkdirs()) throw IOException("Cannot create prev dir")
            for (name in files) {
                val active = File(activeDir, name)
                if (active.isFile) linkOrCopy(active, File(prev, name))
            }
            oldMeta?.let { writeMeta(File(prev, META), it) }
        } catch (e: Exception) {
            logW("Backup before install failed: ${e.message}")
            prevDir.deleteRecursively()
            return false
        }
        return try {
            for (name in files) moveReplace(File(staging, name), File(activeDir, name))
            writeMeta(metaFile, newMeta)
            true
        } catch (e: Exception) {
            logW("Install failed, rolling back: ${e.message}")
            if (!restorePrevLocked()) extractAssetsLocked()
            false
        }
    }

    // ── internals (call with LOCK held) ─────────────────────────────────────

    private fun isIntact(dir: File, meta: GeoMeta?): Boolean = files.all { name ->
        val f = File(dir, name)
        val len = if (f.isFile) f.length() else -1L
        val expected = meta?.sizes?.get(name)
        len >= minBytes && (expected == null || expected <= 0 || expected == len)
    }

    private fun restorePrevLocked(): Boolean {
        val prevMeta = readMeta(File(prevDir, META))
        if (prevMeta == null || !isIntact(prevDir, prevMeta)) return false
        val tmp = File(workDir, "restore_tmp")
        return try {
            tmp.deleteRecursively()
            tmp.mkdirs()
            // Copy (not move) so prev/ stays a valid rollback target.
            for (name in files) Files.copy(File(prevDir, name).toPath(), File(tmp, name).toPath(),
                StandardCopyOption.REPLACE_EXISTING)
            for (name in files) moveReplace(File(tmp, name), File(activeDir, name))
            writeMeta(metaFile, prevMeta)
            true
        } catch (e: Exception) {
            logW("Restore of previous geo set failed: ${e.message}")
            false
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun extractAssetsLocked(): GeoMeta? {
        val tmp = File(workDir, "asset_tmp")
        return try {
            tmp.deleteRecursively()
            if (!tmp.mkdirs()) throw IOException("Cannot create asset tmp dir")
            val sizes = mutableMapOf<String, Long>()
            for (name in files) {
                val out = File(tmp, name)
                openAsset(name).use { input -> out.outputStream().use { input.copyTo(it, 64 * 1024) } }
                if (out.length() < minBytes) throw IOException("Bundled $name is too small")
                sizes[name] = out.length()
            }
            for (name in files) moveReplace(File(tmp, name), File(activeDir, name))
            val meta = GeoMeta(source = SOURCE_ASSET, sizes = sizes, apkStamp = apkStamp)
            writeMeta(metaFile, meta)
            logI("Extracted bundled geo files")
            meta
        } catch (e: Exception) {
            logW("Could not extract bundled geo files: ${e.message}")
            null
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Records hashes computed later for the active set (bundled sets start without them). */
    fun updateActiveHashes(sha: Map<String, String>) = synchronized(LOCK) {
        val meta = readMeta(metaFile) ?: return@synchronized
        writeMeta(metaFile, meta.copy(sha256 = meta.sha256 + sha))
    }

    private fun readMeta(file: File): GeoMeta? = try {
        if (!file.isFile) null
        else file.inputStream().use { input -> GeoMeta.fromProperties(Properties().apply { load(input) }) }
    } catch (e: Exception) {
        null
    }

    private fun writeMeta(file: File, meta: GeoMeta) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { meta.toProperties().store(it, null) }
        moveReplace(tmp, file)
    }

    private fun linkOrCopy(src: File, dst: File) {
        try {
            Files.createLink(dst.toPath(), src.toPath())
        } catch (e: Exception) {
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun moveReplace(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Clock seam for [GeoMeta.updatedAt] of new downloads. */
    fun now(): Long = clock()
}

// android.util.Log is a throwing stub in JVM unit tests — logging must never break file handling.
internal fun geoLog(priority: Int, tag: String, msg: String) {
    try { Log.println(priority, tag, msg) } catch (_: RuntimeException) {}
}

private fun logW(msg: String) = geoLog(Log.WARN, "GeoDataStore", msg)
private fun logI(msg: String) = geoLog(Log.INFO, "GeoDataStore", msg)
