package com.myappvpn.data.geo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class GeoUpdateOutcome {
    /** New databases verified, validated and activated. */
    UPDATED,
    /** The published checksums equal the active files. */
    UP_TO_DATE,
    /** No mirror returned a checksum (offline / everything blocked). */
    UNREACHABLE,
    /** Mirrors answered, but no download completed with a matching checksum and sane size. */
    DOWNLOAD_FAILED,
    /** Downloaded files didn't pass `xray run -test` — nothing was changed. */
    INVALID,
    /** Not enough free space for staging + backup. */
    NO_SPACE,
    /** Swap into the active directory failed — previous set restored. */
    INSTALL_FAILED,
}

enum class GeoUpdateStage { CHECKING, DOWNLOADING, VALIDATING, INSTALLING }

data class GeoUpdateReport(val outcome: GeoUpdateOutcome, val detail: String? = null) {
    val ok: Boolean get() = outcome == GeoUpdateOutcome.UPDATED || outcome == GeoUpdateOutcome.UP_TO_DATE
}

/**
 * One update pass (Android-free, so it runs in JVM tests with fakes):
 *  1. race the `.sha256sum` of every mirror per file ([GeoMirrorRace]);
 *  2. nothing changed → [GeoUpdateOutcome.UP_TO_DATE] (no download at all);
 *  3. download changed files into staging, mirror by mirror, until one matches that mirror's
 *     published SHA-256 and the size bounds; unchanged files are copied so staging is complete;
 *  4. validate the staged set with Xray itself ([GeoValidator]);
 *  5. [GeoDataStore.install] — atomic swap, previous set kept for rollback.
 * Staging is always cleaned up; any failure leaves the active files untouched.
 */
class GeoUpdateEngine(
    private val store: GeoDataStore,
    private val fetchText: suspend (String) -> String,
    private val download: suspend (url: String, dest: File) -> String,
    private val validator: GeoValidator,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val mirrors: (String) -> List<String> = GeoDataSource::mirrors,
    private val files: List<String> = GeoDataSource.FILES,
    private val minBytes: Long = GeoDataSource.MIN_FILE_BYTES,
    private val maxBytes: Long = GeoDataSource.MAX_FILE_BYTES,
    private val requiredFreeBytes: Long = 100L * 1024 * 1024,
) {
    suspend fun run(onStage: (GeoUpdateStage) -> Unit = {}): GeoUpdateReport {
        val active = store.ensureActive()
        onStage(GeoUpdateStage.CHECKING)
        val candidates: Map<String, List<MirrorChecksum>> = coroutineScope {
            files.map { name -> async { name to GeoMirrorRace.race(name, mirrors(name), fetchText, nowMs) } }
                .awaitAll().toMap()
        }
        val unreachable = files.filter { candidates[it].isNullOrEmpty() }
        if (unreachable.isNotEmpty()) {
            return GeoUpdateReport(GeoUpdateOutcome.UNREACHABLE, unreachable.joinToString())
        }

        val activeSha = activeHashes(active)
        val changed = files.filter { candidates.getValue(it).first().sha256 != activeSha[it] }
        if (changed.isEmpty()) return GeoUpdateReport(GeoUpdateOutcome.UP_TO_DATE)

        if (store.activeDir.usableSpace in 1 until requiredFreeBytes) {
            return GeoUpdateReport(GeoUpdateOutcome.NO_SPACE)
        }

        val staging = store.prepareStaging()
        try {
            onStage(GeoUpdateStage.DOWNLOADING)
            val sha = mutableMapOf<String, String>()
            val sizes = mutableMapOf<String, Long>()
            val hosts = linkedSetOf<String>()
            for (name in files) {
                val dest = File(staging, name)
                if (name !in changed) {
                    Files.copy(File(store.activeDir, name).toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    sha[name] = activeSha.getValue(name)
                    sizes[name] = dest.length()
                    continue
                }
                val got = downloadFirstMatching(name, candidates.getValue(name), activeSha[name], dest)
                    ?: return GeoUpdateReport(GeoUpdateOutcome.DOWNLOAD_FAILED, name)
                sha[name] = got.sha256
                sizes[name] = dest.length()
                GeoMirrorRace.hostOf(got.url)?.let { hosts += it }
            }

            onStage(GeoUpdateStage.VALIDATING)
            validator.validate(staging)?.let { return GeoUpdateReport(GeoUpdateOutcome.INVALID, it) }

            onStage(GeoUpdateStage.INSTALLING)
            val meta = GeoMeta(
                source = GeoDataStore.SOURCE_DOWNLOAD,
                updatedAt = nowMs(),
                sha256 = sha,
                sizes = sizes,
                mirrorHost = hosts.joinToString(","),
            )
            return if (store.install(staging, meta)) GeoUpdateReport(GeoUpdateOutcome.UPDATED)
            else GeoUpdateReport(GeoUpdateOutcome.INSTALL_FAILED)
        } finally {
            store.clearStaging()
        }
    }

    /**
     * Tries mirrors in race order; a mirror is accepted only if its file hashes to the checksum
     * that same mirror published and the size is sane. Mirrors still serving the active version
     * are skipped (nothing to gain).
     */
    private suspend fun downloadFirstMatching(
        name: String,
        candidates: List<MirrorChecksum>,
        activeSha: String?,
        dest: File,
    ): MirrorChecksum? {
        for (c in candidates) {
            if (c.sha256 == activeSha) continue
            try {
                val got = download(c.url, dest)
                val len = dest.length()
                if (got.equals(c.sha256, ignoreCase = true) && len in minBytes..maxBytes) return c
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // next mirror
            }
            dest.delete()
        }
        return null
    }

    /** SHA-256 of the active files: from meta, computed (once, then remembered) if missing. */
    private fun activeHashes(active: GeoMeta?): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val computed = mutableMapOf<String, String>()
        for (name in files) {
            val known = active?.sha256?.get(name).orEmpty()
            if (known.isNotEmpty()) {
                result[name] = known
                continue
            }
            val f = File(store.activeDir, name)
            if (f.isFile) {
                val h = GeoChecksum.sha256(f)
                result[name] = h
                computed[name] = h
            }
        }
        if (computed.isNotEmpty()) store.updateActiveHashes(computed)
        return result
    }
}
