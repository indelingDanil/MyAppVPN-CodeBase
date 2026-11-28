package com.myappvpn.data.geo

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException

class GeoDataStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var active: File
    private lateinit var work: File
    private val assets = mutableMapOf(GeoDataSource.GEOIP to "asset-ip", GeoDataSource.GEOSITE to "asset-site")

    @Before fun setUp() {
        active = tmp.newFolder("files")
        work = File(active, "geo")
    }

    private fun store(apkStamp: Long = 1) = GeoDataStore(
        activeDir = active,
        workDir = work,
        openAsset = { name -> assets[name]?.byteInputStream() ?: throw FileNotFoundException(name) },
        apkStamp = apkStamp,
        minBytes = 4,
    )

    private fun read(name: String) = File(active, name).readText()

    private fun stage(s: GeoDataStore, ip: String, site: String): File = s.prepareStaging().also {
        File(it, GeoDataSource.GEOIP).writeText(ip)
        File(it, GeoDataSource.GEOSITE).writeText(site)
    }

    private fun downloadMeta(ip: String, site: String) = GeoMeta(
        source = GeoDataStore.SOURCE_DOWNLOAD, updatedAt = 42,
        sha256 = mapOf(GeoDataSource.GEOIP to "ip-$ip", GeoDataSource.GEOSITE to "site-$site"),
        sizes = mapOf(GeoDataSource.GEOIP to ip.length.toLong(), GeoDataSource.GEOSITE to site.length.toLong()),
    )

    @Test fun `first start extracts bundled assets`() {
        val meta = store().ensureActive()
        assertEquals(GeoDataStore.SOURCE_ASSET, meta?.source)
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
        assertEquals("asset-site", read(GeoDataSource.GEOSITE))
    }

    @Test fun `legacy files without meta are re-extracted from assets`() {
        File(active, GeoDataSource.GEOIP).writeText("old-copy-ip")
        File(active, GeoDataSource.GEOSITE).writeText("old-copy-site")
        store().ensureActive()
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
    }

    @Test fun `app update re-extracts bundled set but keeps a downloaded one`() {
        store(apkStamp = 1).ensureActive()
        assets[GeoDataSource.GEOIP] = "asset-ip-v2"
        store(apkStamp = 2).ensureActive()
        assertEquals("asset-ip-v2", read(GeoDataSource.GEOIP))

        val s = store(apkStamp = 2)
        assertTrue(s.install(stage(s, "dl-ip-1", "dl-site-1"), downloadMeta("dl-ip-1", "dl-site-1")))
        assets[GeoDataSource.GEOIP] = "asset-ip-v3"
        assertEquals(GeoDataStore.SOURCE_DOWNLOAD, store(apkStamp = 3).ensureActive()?.source)
        assertEquals("dl-ip-1", read(GeoDataSource.GEOIP))
    }

    @Test fun `install swaps atomically and keeps previous set for rollback`() {
        val s = store()
        s.ensureActive()
        assertTrue(s.install(stage(s, "dl-ip-1", "dl-site-1"), downloadMeta("dl-ip-1", "dl-site-1")))
        assertEquals("dl-ip-1", read(GeoDataSource.GEOIP))
        assertEquals("dl-site-1", read(GeoDataSource.GEOSITE))
        assertEquals(GeoDataStore.SOURCE_DOWNLOAD, s.meta()?.source)
        assertTrue(s.hasPrevious())

        assertTrue(s.rollback())
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
        assertEquals(GeoDataStore.SOURCE_ASSET, s.meta()?.source)
    }

    @Test fun `second install rolls back to the first download`() {
        val s = store()
        s.ensureActive()
        s.install(stage(s, "dl-ip-1", "dl-site-1"), downloadMeta("dl-ip-1", "dl-site-1"))
        s.install(stage(s, "dl-ip-2", "dl-site-2"), downloadMeta("dl-ip-2", "dl-site-2"))
        assertEquals("dl-ip-2", read(GeoDataSource.GEOIP))
        assertTrue(s.rollback())
        assertEquals("dl-ip-1", read(GeoDataSource.GEOIP))
        assertEquals("site-dl-site-1", s.meta()?.sha256?.get(GeoDataSource.GEOSITE))
    }

    @Test fun `incomplete staging is refused and nothing changes`() {
        val s = store()
        s.ensureActive()
        val staging = s.prepareStaging()
        File(staging, GeoDataSource.GEOIP).writeText("dl-ip-1")
        assertFalse(s.install(staging, downloadMeta("dl-ip-1", "x")))
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
        assertFalse(s.hasPrevious())
        assertFalse(s.rollback())
    }

    @Test fun `damaged downloaded set is restored from previous on next start`() {
        val s = store()
        s.ensureActive()
        s.install(stage(s, "dl-ip-1", "dl-site-1"), downloadMeta("dl-ip-1", "dl-site-1"))
        s.install(stage(s, "dl-ip-2", "dl-site-2"), downloadMeta("dl-ip-2", "dl-site-2"))
        File(active, GeoDataSource.GEOSITE).writeText("dl-s")         // truncated: size ≠ meta
        val meta = store().ensureActive()
        assertEquals("dl-ip-1", read(GeoDataSource.GEOIP))
        assertEquals("dl-site-1", read(GeoDataSource.GEOSITE))
        assertEquals(GeoDataStore.SOURCE_DOWNLOAD, meta?.source)
    }

    @Test fun `missing files without usable previous fall back to assets`() {
        val s = store()
        s.ensureActive()
        s.install(stage(s, "dl-ip-1", "dl-site-1"), downloadMeta("dl-ip-1", "dl-site-1"))
        File(work, "prev").deleteRecursively()
        File(active, GeoDataSource.GEOIP).delete()
        assertEquals(GeoDataStore.SOURCE_ASSET, store().ensureActive()?.source)
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
    }

    @Test fun `recover after Xray rejects files goes to previous, then to assets`() {
        val s = store()
        s.ensureActive()
        s.install(stage(s, "dl-ip-1", "dl-site-1"), downloadMeta("dl-ip-1", "dl-site-1"))
        s.install(stage(s, "dl-ip-2", "dl-site-2"), downloadMeta("dl-ip-2", "dl-site-2"))
        assertNotNull(s.recover())
        assertEquals("dl-ip-1", read(GeoDataSource.GEOIP))
        assertEquals(GeoDataStore.SOURCE_ASSET, s.recover()?.source)  // prev == active → assets
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
    }

    @Test fun `activeLooksDamaged only for wrong size or checksum`() {
        val s = store()
        s.ensureActive()
        assertFalse("bundled set, no hashes yet", s.activeLooksDamaged())
        val ip = "dl-ip-1"
        val site = "dl-site-1"
        val meta = GeoMeta(
            source = GeoDataStore.SOURCE_DOWNLOAD,
            sha256 = mapOf(
                GeoDataSource.GEOIP to GeoChecksum.sha256(ip.byteInputStream()),
                GeoDataSource.GEOSITE to GeoChecksum.sha256(site.byteInputStream()),
            ),
            sizes = mapOf(GeoDataSource.GEOIP to ip.length.toLong(), GeoDataSource.GEOSITE to site.length.toLong()),
        )
        assertTrue(s.install(stage(s, ip, site), meta))
        assertFalse(s.activeLooksDamaged())
        File(active, GeoDataSource.GEOIP).writeText("dl-ip-X")          // same size, other bytes
        assertTrue(s.activeLooksDamaged())
        File(active, GeoDataSource.GEOIP).writeText("dl-i")             // wrong size
        assertTrue(s.activeLooksDamaged())
    }

    @Test fun `no assets and no files leaves nothing active`() {
        assets.clear()
        assertNull(store().ensureActive())
    }

    @Test fun `engine downloads changed file, validates, installs`() = runTest {
        val s = store()
        s.ensureActive()
        val newIp = "new-geoip-content"
        val newIpSha = GeoChecksum.sha256(newIp.byteInputStream())
        val siteSha = GeoChecksum.sha256("asset-site".byteInputStream())
        var validatedDir: File? = null
        val engine = GeoUpdateEngine(
            store = s,
            fetchText = { url ->
                when {
                    url.contains("geoip.dat") -> "$newIpSha  geoip.dat"
                    else -> "$siteSha  geosite.dat"   // unchanged → no download
                }
            },
            download = { url, dest ->
                check(url.contains("geoip.dat")) { "geosite must not be downloaded" }
                dest.writeText(newIp)
                GeoChecksum.sha256(dest)
            },
            validator = object : GeoValidator {
                override suspend fun validate(dir: File): String? {
                    validatedDir = dir
                    assertTrue(File(dir, GeoDataSource.GEOSITE).isFile)  // staging is complete
                    return null
                }
            },
            nowMs = { 1000L },
            minBytes = 4,
        )
        assertEquals(GeoUpdateOutcome.UPDATED, engine.run().outcome)
        assertNotNull(validatedDir)
        assertEquals(newIp, read(GeoDataSource.GEOIP))
        assertEquals("asset-site", read(GeoDataSource.GEOSITE))
        assertEquals(newIpSha, s.meta()?.sha256?.get(GeoDataSource.GEOIP))
        assertFalse(s.stagingDir.exists())

        // Same checksums again → nothing to do.
        assertEquals(GeoUpdateOutcome.UP_TO_DATE, engine.run().outcome)
    }

    @Test fun `engine rejects checksum mismatch and invalid files, keeps active`() = runTest {
        val s = store()
        s.ensureActive()
        val wanted = "f".repeat(64)
        val mismatch = GeoUpdateEngine(
            store = s,
            fetchText = { url -> "$wanted  ${url.substringAfterLast('/').removeSuffix(".sha256sum")}" },
            download = { _, dest -> dest.writeText("tampered"); GeoChecksum.sha256(dest) },
            validator = object : GeoValidator { override suspend fun validate(dir: File): String? = null },
            minBytes = 4,
        )
        assertEquals(GeoUpdateOutcome.DOWNLOAD_FAILED, mismatch.run().outcome)
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))

        val invalid = GeoUpdateEngine(
            store = s,
            fetchText = { url ->
                val name = url.substringAfterLast('/').removeSuffix(".sha256sum")
                "${GeoChecksum.sha256("broken-$name".byteInputStream())}  $name"
            },
            download = { url, dest -> dest.writeText("broken-${url.substringAfterLast('/')}"); GeoChecksum.sha256(dest) },
            validator = object : GeoValidator { override suspend fun validate(dir: File) = "geodata: invalid" },
            minBytes = 4,
        )
        assertEquals(GeoUpdateOutcome.INVALID, invalid.run().outcome)
        assertEquals("asset-ip", read(GeoDataSource.GEOIP))
        assertFalse(s.hasPrevious())
    }

    @Test fun `engine reports unreachable when no mirror answers`() = runTest {
        val s = store()
        val engine = GeoUpdateEngine(
            store = s,
            fetchText = { throw java.io.IOException("blocked") },
            download = { _, _ -> error("no download expected") },
            validator = object : GeoValidator { override suspend fun validate(dir: File): String? = null },
            minBytes = 4,
        )
        assertEquals(GeoUpdateOutcome.UNREACHABLE, engine.run().outcome)
    }

    @Test fun `validation config references every routing tag`() {
        // XrayGeoValidator.testConfig uses org.json (real impl in unit tests).
        val cfg = XrayGeoValidator.testConfig()
        for (t in GeoDataSource.REQUIRED_GEOSITE_TAGS) assertTrue(t, cfg.contains("\"geosite:$t\""))
        for (t in GeoDataSource.REQUIRED_GEOIP_TAGS) assertTrue(t, cfg.contains("\"geoip:$t\""))
        assertTrue(cfg.contains("\"geosite:avito\"") && cfg.contains("\"geoip:ru\""))
    }
}
