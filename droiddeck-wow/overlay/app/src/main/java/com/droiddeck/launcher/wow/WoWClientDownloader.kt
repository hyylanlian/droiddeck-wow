package com.droiddeck.launcher.wow

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Inflater
import javax.net.ssl.SSLException

/**
 * Installs and updates Blizzard's Windows ARM64 client (`wowf`, the "Forever" flavor) from the public patch
 * server: build/CDN configs, archive indexes, then the client binaries; `.build.info` is written last so an
 * interrupted install is resumed instead of restarted. Game data streams from the CDN while playing.
 *
 * Ported from wow-forever's WowClientDownloader; the HTTP layer uses [HttpURLConnection] so the overlay adds no
 * dependency to the upstream app.
 */
object WoWClientDownloader {
    private const val TAG = "WoWClient"
    const val FLAVOR_DIR = WoWPaths.FLAVOR
    const val EXE_NAME = WoWPaths.EXE
    const val TARGET_PRODUCT = "wowf"
    const val BUILD_INFO = WoWPaths.BUILD_INFO

    private const val PLATFORM_ARCH = "arm64"
    private const val EXCLUDED_ARCH = "x86_64"
    // Lists every region's build, like the plain-HTTP patch server on port 1119 it replaces.
    private const val PATCH_URL = "https://us.version.battle.net/v2/products/$TARGET_PRODUCT"
    // NetEase runs China's realms, patch table and CDN on their own hosts; the global table has no cn row.
    private const val CN_PATCH_URL = "https://cn.version.battlenet.com.cn/v2/products/$TARGET_PRODUCT"
    private const val DEFAULT_CDN_PATH = "tpr/wow"
    private val DEFAULT_CDN_HOSTS = listOf("level3.blizzard.com", "us.cdn.blizzard.com")
    private const val INDEX_DOWNLOAD_THREADS = 8

    private val BUILD_INFO_HEADER = listOf(
        "Branch!STRING:0", "Active!DEC:1", "Build Key!HEX:16", "CDN Key!HEX:16", "Install Key!HEX:16", "IM Size!DEC:4",
        "CDN Path!STRING:0", "CDN Hosts!STRING:0", "CDN Servers!STRING:0", "Tags!STRING:0", "Armadillo!STRING:0",
        "Last Activated!STRING:0", "Version!STRING:0", "KeyRing!HEX:16", "Product!STRING:0",
    ).joinToString("|")

    /** A client build the launcher can reinstall, with the two CDN keys that name it. */
    internal data class KnownBuild(val version: String, val buildConfig: String, val cdnConfig: String)

    /**
     * Recent builds, newest first. A freshly published build can be refused at the login screen for a while, so
     * the store lets the player fall back to an earlier one; the CDN keeps serving them.
     */
    internal val KNOWN_BUILDS = listOf(
        KnownBuild("1.60.1.70959", "ad887adcf63b8746155dd40e1930b80f", "96bea67d7d87c3dacb917be74097eaa6"),
        KnownBuild("1.60.1.70938", "3627b099867bfde3e37a17cf44f69cdc", "3363ac656da5f261cdc675ab28b2744c"),
        KnownBuild("1.60.1.70888", "0597e74b01a3f779d849ffe9b3270196", "8ecf609471cb2ea16667be9cc2b7a555"),
        KnownBuild("1.60.1.70862", "5ada954223f7c409ea172361f5c9e565", "55a5dda25b026279080cad451b6cbf73"),
        KnownBuild("1.60.1.70840", "6ca8f0e6eae877c8346388d55601a1bc", "6aee492112bf17a47b7aae8e30447df2"),
        KnownBuild("1.60.1.70790", "9006ba6948388dd0d4a0578e64b8a92e", "b19054257ba969b8b65cbc3cf5aa1556"),
    )

    data class VersionCheckResult(
        val localVersion: String,
        val remoteVersion: String,
        val isOutdated: Boolean,
        val remoteBuildConfig: String = "",
        val remoteCdnConfig: String = "",
        val remoteCdnHosts: List<String> = emptyList(),
        val remoteCdnPath: String = DEFAULT_CDN_PATH,
        val remoteCdnServers: List<String> = emptyList(),
        val region: String = "",
    )

    fun readBuildInfo(buildInfo: File): Map<String, String>? =
        runCatching { activeBuild(buildInfo) }.getOrNull()

    fun installedProducts(buildInfo: File): Set<String> =
        runCatching { parsePsv(buildInfo.readText()).mapNotNull { it["Product"] }.toSet() }.getOrDefault(emptySet())

    /** Compares the install against the live build for [region] ("us", "cn", ...); null when it cannot be read. */
    fun check(gameRoot: File, region: String): VersionCheckResult? {
        val row = runCatching { activeBuild(File(gameRoot, BUILD_INFO)) }.getOrElse {
            Log.w(TAG, "check: no readable $BUILD_INFO in $gameRoot")
            return null
        }
        val product = row["Product"]?.takeIf { it.isNotBlank() } ?: TARGET_PRODUCT
        if (product != TARGET_PRODUCT) {
            Log.w(TAG, "check: wrong product '$product', expected '$TARGET_PRODUCT'")
            return null
        }
        val localVersion = row["Version"] ?: return null
        val localBuildKey = row["Build Key"] ?: return null
        val remote = fetchRemote(region, row) ?: return null
        val isOutdated = localVersion != remote.remoteVersion ||
            (remote.remoteBuildConfig.isNotBlank() && localBuildKey != remote.remoteBuildConfig)
        return remote.copy(localVersion = localVersion, isOutdated = isOutdated)
    }

    internal fun patchUrl(region: String) =
        if (region.equals("cn", ignoreCase = true)) CN_PATCH_URL else PATCH_URL

    /** The install record's version, e.g. "1.60.1.70959"; null when the file is missing. */
    fun installedVersion(gameRoot: File): String? =
        readBuildInfo(File(gameRoot, BUILD_INFO))?.get("Version")?.takeIf { it.isNotBlank() }

    /** The numeric client build the session login asks Battle.net for. */
    fun buildNumber(gameRoot: File): Int? =
        installedVersion(gameRoot)?.substringAfterLast('.')?.toIntOrNull()?.takeIf { it > 0 }

    private fun fetchRemote(region: String, localRow: Map<String, String>? = null): VersionCheckResult? {
        val patchServer = patchUrl(region)
        val versions = runCatching { fetchText("$patchServer/versions") }.getOrElse {
            Log.w(TAG, "fetchRemote: http call failed", it)
            return null
        } ?: run {
            Log.w(TAG, "fetchRemote: response body is null or unsuccessful")
            return null
        }
        val remoteRow = regionRow(parsePsv(versions), "Region", region) ?: run {
            Log.w(TAG, "fetchRemote: no remote row")
            return null
        }
        val remoteVersion = remoteRow["VersionsName"] ?: remoteRow["VersionName"] ?: remoteRow["Version"] ?: return null
        val cdns = runCatching { fetchText("$patchServer/cdns") }.getOrNull()?.let(::parsePsv).orEmpty()
        val cdnsRow = regionRow(cdns, "Name", region)
        return VersionCheckResult(
            localVersion = "",
            remoteVersion = remoteVersion,
            isOutdated = true,
            remoteBuildConfig = remoteRow["BuildConfig"].orEmpty(),
            remoteCdnConfig = remoteRow["CDNConfig"].orEmpty(),
            remoteCdnHosts = (cdnsRow?.get("Hosts") ?: localRow?.get("CDN Hosts"))?.let(::splitHosts) ?: DEFAULT_CDN_HOSTS,
            remoteCdnPath = cdnsRow?.get("Path") ?: localRow?.get("CDN Path") ?: DEFAULT_CDN_PATH,
            remoteCdnServers = (cdnsRow?.get("Servers") ?: localRow?.get("CDN Servers"))?.let(::splitHosts).orEmpty(),
            region = remoteRow["Region"].orEmpty(),
        )
    }

    /** Realms only accept their own region's build, so an unknown region row falls back to us, then to the first. */
    internal fun regionRow(rows: List<Map<String, String>>, column: String, region: String): Map<String, String>? =
        rows.firstOrNull { it[column].equals(region, ignoreCase = true) }
            ?: rows.firstOrNull { it[column].equals("us", ignoreCase = true) }
            ?: rows.firstOrNull()

    /** Sets up the client in [gameRoot]: a new install, or an in-place upgrade that keeps the shared data. */
    fun install(
        gameRoot: File,
        region: String,
        progress: (String) -> Unit,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ) {
        progress("检查最新客户端版本…")
        val target = fetchRemote(region) ?: throw IOException("无法连接暴雪补丁服务器，请检查网络")
        check(target.remoteBuildConfig.isNotBlank()) { "暴雪补丁服务器没有返回构建信息" }
        listOf("Data/data", "Data/indices", "Data/config").forEach { File(gameRoot, it).mkdirs() }
        updateGame(gameRoot, target, progress, onBytes)
    }

    /**
     * Brings the install up to [region]'s live build. Returns null when the patch server cannot be reached, so the
     * caller can still start the installed client; throws when the download itself fails.
     */
    fun update(
        gameRoot: File,
        region: String,
        progress: (String) -> Unit,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ): VersionCheckResult? {
        val result = check(gameRoot, region) ?: run {
            progress("无法检查更新，使用已安装的版本")
            return null
        }
        if (!result.isOutdated) {
            progress("已是最新版本 ${result.localVersion}")
            return result
        }
        progress("更新到 ${result.remoteVersion}…")
        updateGame(gameRoot, result, progress, onBytes)
        return result
    }

    /** The update that reinstalls a known-good build with this install's CDN settings, or null when nothing to do. */
    internal fun rollbackTarget(buildInfo: File, version: String): VersionCheckResult? {
        val known = KNOWN_BUILDS.firstOrNull { it.version == version } ?: return null
        val row = runCatching { activeBuild(buildInfo) }.getOrNull() ?: return null
        val localVersion = row["Version"] ?: return null
        if (localVersion == version) return null
        return VersionCheckResult(
            localVersion = localVersion,
            remoteVersion = version,
            isOutdated = false,
            remoteBuildConfig = known.buildConfig,
            remoteCdnConfig = known.cdnConfig,
            remoteCdnHosts = splitHosts(row["CDN Hosts"].orEmpty()),
            remoteCdnPath = row["CDN Path"]?.takeIf { it.isNotBlank() } ?: DEFAULT_CDN_PATH,
            remoteCdnServers = splitHosts(row["CDN Servers"].orEmpty()),
            region = "",
        )
    }

    fun installKnownBuild(
        gameRoot: File,
        version: String,
        progress: (String) -> Unit,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ) {
        val target = rollbackTarget(File(gameRoot, BUILD_INFO), version)
            ?: throw IOException("没有可回退的构建 $version")
        progress("回退到 $version…")
        updateGame(gameRoot, target, progress, onBytes)
    }

    fun updateGame(
        gameRoot: File,
        target: VersionCheckResult,
        progress: (String) -> Unit,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ) {
        val cdn = Cdn(
            servers = httpsServers(target.remoteCdnServers, target.remoteCdnHosts),
            path = target.remoteCdnPath.ifEmpty { DEFAULT_CDN_PATH },
            onBytes = onBytes,
        )
        progress("获取 ${target.remoteVersion} 清单…")
        val buildConfigRaw = cdn.require("config", target.remoteBuildConfig)
        val cdnConfigRaw = target.remoteCdnConfig.takeIf { it.isNotBlank() }?.let { cdn.require("config", it) }

        saveConfig(gameRoot, target.remoteBuildConfig, buildConfigRaw)
        cdnConfigRaw?.let { saveConfig(gameRoot, target.remoteCdnConfig, it) }

        val cdnConfig = cdnConfigRaw?.let { parseConfig(String(it)) }
        cdnConfig?.let { syncIndices(gameRoot, cdn, it, progress) }
        syncClient(
            gameRoot = gameRoot,
            cdn = cdn,
            buildConfig = parseConfig(String(buildConfigRaw)),
            archives = lazy { cdnConfig?.let { ArchiveLocator(cdn, gameRoot, it.getValue("archives")) } },
            progress = progress,
        )

        progress("写入构建信息…")
        upsertBuildInfo(File(gameRoot, BUILD_INFO), target)
    }

    private fun syncClient(
        gameRoot: File,
        cdn: Cdn,
        buildConfig: Map<String, List<String>>,
        archives: Lazy<ArchiveLocator?>,
        progress: (String) -> Unit,
    ) {
        val files = parseInstall(blteDecode(cdn.require("data", buildConfig.getValue("install")[1])))
            .filter { it.isClientBinary() }
        check(files.isNotEmpty()) { "该构建没有 Windows ARM64 客户端文件" }

        val clientDir = File(gameRoot, FLAVOR_DIR)
        val pending = files.filter { md5Hex(File(clientDir, it.relativePath)) != it.ckey }
        if (pending.isEmpty()) return

        progress("查找客户端文件…")
        val ekeys = EncodingLookup(cdn, buildConfig.getValue("encoding")[1]).find(pending.map { it.ckey }.toSet())
        pending.forEachIndexed { index, entry ->
            progress("下载 ${entry.name}（${index + 1}/${pending.size}）…")
            val ekey = ekeys[entry.ckey] ?: throw IOException("${entry.name} 不在编码表中")
            val encoded = cdn.fetch("data", ekey) ?: archives.value?.read(ekey) ?: throw IOException("CDN 上没有 ${entry.name}")
            writeVerified(File(clientDir, entry.relativePath), entry, encoded)
        }
    }

    private fun writeVerified(dest: File, entry: InstallEntry, encoded: ByteArray) {
        dest.parentFile?.mkdirs()
        val temp = File(dest.parentFile, "${dest.name}.download")
        val digest = MessageDigest.getInstance("MD5")
        DigestOutputStream(temp.outputStream().buffered(), digest).use { blteDecode(encoded, it) }
        if (hex(digest.digest(), 0, 16) != entry.ckey) {
            temp.delete()
            throw IOException("${entry.name} 校验失败")
        }
        dest.delete()
        check(temp.renameTo(dest)) { "无法写入 ${dest.path}" }
    }

    private fun saveConfig(gameRoot: File, key: String, bytes: ByteArray) =
        writeAtomically(File(gameRoot, "Data/config/${key.substring(0, 2)}/${key.substring(2, 4)}/$key"), bytes)

    private fun syncIndices(gameRoot: File, cdn: Cdn, cdnConfig: Map<String, List<String>>, progress: (String) -> Unit) {
        val required = cdnConfig["archives"].orEmpty() + cdnConfig["file-index"].orEmpty()
        val missing = required.distinct().filter { !File(gameRoot, "Data/indices/$it.index").isFile }
        if (missing.isEmpty()) return
        val done = AtomicInteger()
        val pool = Executors.newFixedThreadPool(INDEX_DOWNLOAD_THREADS)
        try {
            missing.map { hash ->
                pool.submit {
                    cdn.fetch("data", "$hash.index")?.let { writeAtomically(File(gameRoot, "Data/indices/$hash.index"), it) }
                    progress("同步索引（${done.incrementAndGet()}/${missing.size}）…")
                }
            }.forEach { it.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdownNow()
        }
    }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val temp = File(dest.parentFile, "${dest.name}.download")
        temp.writeBytes(bytes)
        dest.delete()
        check(temp.renameTo(dest)) { "无法写入 ${dest.path}" }
    }

    /**
     * Points the [TARGET_PRODUCT] row of [buildInfo] at [target], adding the row (and the file) when missing.
     * The game streams missing assets from the "CDN Servers" URLs and refuses to start when there are none.
     */
    internal fun upsertBuildInfo(buildInfo: File, target: VersionCheckResult) {
        val lines = buildInfo.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.ifEmpty { null }
            ?: listOf(BUILD_INFO_HEADER)
        val header = psvHeader(lines.first())
        val updates = mapOf(
            "Active" to "1",
            "Version" to target.remoteVersion,
            "Build Key" to target.remoteBuildConfig,
            "CDN Key" to target.remoteCdnConfig,
            "CDN Hosts" to target.remoteCdnHosts.joinToString(" "),
            "CDN Path" to target.remoteCdnPath,
            "CDN Servers" to target.remoteCdnServers.joinToString(" "),
            "Product" to TARGET_PRODUCT,
        ).filterValues { it.isNotBlank() }

        val rows = lines.drop(1).map { line -> header.zip(line.split("|")).toMap() }
        val existing = rows.indexOfFirst { it["Product"] == TARGET_PRODUCT }
        val updated = if (existing >= 0) {
            rows.mapIndexed { idx, row ->
                when {
                    idx != existing -> row
                    target.region.isBlank() -> row + updates
                    else -> row + regionColumns(target.region, row["Tags"]) + updates
                }
            }
        } else {
            val branch = target.region.ifBlank { null }
                ?: rows.firstOrNull { it["Product"] == "wow_classic_beta" }?.get("Branch")?.takeIf { it.isNotBlank() }
                ?: defaultBranch()
            rows + (regionColumns(branch, null) + updates)
        }
        val text = (listOf(lines.first()) + updated.map { row -> header.joinToString("|") { row[it].orEmpty() } })
            .joinToString("\n") + "\n"
        writeAtomically(buildInfo, text.toByteArray())
    }

    private fun regionColumns(branch: String, tags: String?): Map<String, String> {
        val region = branch.uppercase(Locale.ROOT)
        // The CN client is the Chinese build; enUS asks for assets the CN data doesn't carry.
        val language = if (region == "CN") "zhCN" else "enUS"
        val regionTags = tags?.takeIf { it.isNotBlank() }?.replace(REGION_TAG, "$region?")
            ?.replace(EN_US_TAG, language)
            ?: listOf("speech", "text").joinToString(":") { "Windows $PLATFORM_ARCH $region? $language $it?" }
        return mapOf("Branch" to branch, "Tags" to regionTags)
    }

    private val REGION_TAG = Regex("""\b[A-Z]{2}\?""")
    private val EN_US_TAG = Regex("""\benUS\b""")

    internal fun defaultBranch() = WoWRegion.deviceDefault().patchRegion

    private data class InstallEntry(val name: String, val ckey: String, val tags: Set<String>) {
        val relativePath get() = name.replace('\\', '/')

        fun isClientBinary(): Boolean {
            if ("Windows" !in tags || PLATFORM_ARCH !in tags || EXCLUDED_ARCH in tags) return false
            val lower = name.lowercase()
            return !lower.startsWith("utils\\") || "exceptionhandler" in lower
        }
    }

    /** [servers] are HTTPS base URLs, e.g. "https://level3.ssl.blizzard.com". */
    private class Cdn(
        val servers: List<String>,
        val path: String,
        private val onBytes: (Long, Long) -> Unit = { _, _ -> },
    ) {
        // Hosts whose TLS handshake failed (Korea's gcdn host has an expired self-signed cert) are skipped.
        private val untrusted = ConcurrentHashMap.newKeySet<String>()

        fun require(kind: String, key: String): ByteArray {
            val bytes = fetch(kind, key) ?: throw IOException("CDN 缺少 $kind/$key")
            if (kind == "config") verifyConfigDigest(key, bytes)
            return bytes
        }

        fun fetch(kind: String, key: String, range: LongRange? = null): ByteArray? {
            var failure: IOException? = null
            var missing = false
            for (server in servers) {
                if (server in untrusted) continue
                val url = "$server/$path/$kind/${key.substring(0, 2)}/${key.substring(2, 4)}/$key"
                val connection = try {
                    (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        if (range != null) setRequestProperty("Range", "bytes=${range.first}-${range.last}")
                    }
                } catch (e: IOException) {
                    failure = e
                    continue
                }
                try {
                    val code = connection.responseCode
                    when {
                        // A server that ignores Range answers 200 with the whole file, which isn't the bytes asked for.
                        code == (if (range != null) 206 else 200) -> {
                            val body = connection.inputStream.use { it.readBytes() }
                            onBytes(body.size.toLong(), body.size.toLong())
                            return body
                        }
                        code == 403 || code == 404 -> missing = true
                        else -> failure = IOException("$server 返回 HTTP $code")
                    }
                } catch (e: SSLException) {
                    untrusted += server
                    failure = e
                } catch (e: IOException) {
                    failure = e
                } finally {
                    connection.disconnect()
                }
            }
            // The servers mirror each other, so one 404 settles it even if another failed.
            if (missing) return null
            throw failure ?: IOException("没有可用的 CDN 服务器")
        }
    }

    internal fun verifyConfigDigest(key: String, bytes: ByteArray) {
        if (!hex(MessageDigest.getInstance("MD5").digest(bytes), 0, 16).equals(key, ignoreCase = true)) {
            throw IOException("配置 $key 校验失败")
        }
    }

    /** The HTTPS servers among the patch server's "Servers" URLs, else the "Hosts" over HTTPS. */
    internal fun httpsServers(servers: List<String>, hosts: List<String>): List<String> {
        val https = servers.filter { it.startsWith("https://", ignoreCase = true) }
            .map { it.substringBefore("?").trimEnd('/') }
        return https.distinct().ifEmpty {
            hosts.ifEmpty { DEFAULT_CDN_HOSTS }.map { host ->
                "https://" + if (host.equals("level3.blizzard.com", ignoreCase = true)) "level3.ssl.blizzard.com" else host
            }
        }
    }

    private class EncodingLookup(private val cdn: Cdn, private val ekey: String) {
        private data class Chunk(val encodedOffset: Long, val encodedSize: Int, val decodedOffset: Long, val decodedSize: Int)

        private val chunks: List<Chunk> = parseChunkTable(ByteBuffer.wrap(fetchEncoded(0, 8)).getInt(4))

        private fun parseChunkTable(headerSize: Int): List<Chunk> {
            val header = ByteBuffer.wrap(fetchEncoded(0, headerSize))
            val count = header.getInt(8) and 0xFFFFFF
            var encoded = headerSize.toLong()
            var decoded = 0L
            return (0 until count).map { i ->
                val compressedSize = header.getInt(12 + i * 24)
                val decompressedSize = header.getInt(16 + i * 24)
                Chunk(encoded, compressedSize, decoded, decompressedSize).also {
                    encoded += compressedSize
                    decoded += decompressedSize
                }
            }
        }

        private var cachedChunk: Chunk? = null
        private var cachedData: ByteArray = ByteArray(0)

        private fun read(start: Long, length: Int): ByteArray {
            val out = ByteArray(length)
            var written = 0
            for (chunk in chunks) {
                val chunkEnd = chunk.decodedOffset + chunk.decodedSize
                if (chunkEnd <= start || chunk.decodedOffset >= start + length) continue
                val from = maxOf(start, chunk.decodedOffset) - chunk.decodedOffset
                val count = (minOf(start + length, chunkEnd) - chunk.decodedOffset - from).toInt()
                val mode = fetchEncoded(chunk.encodedOffset, 1)[0].toInt().toChar()
                val bytes = if (mode == 'N') {
                    fetchEncoded(chunk.encodedOffset + 1 + from, count)
                } else {
                    decodedChunk(chunk).copyOfRange(from.toInt(), from.toInt() + count)
                }
                bytes.copyInto(out, written)
                written += count
            }
            return out
        }

        private fun decodedChunk(chunk: Chunk): ByteArray {
            if (cachedChunk != chunk) {
                cachedData = decodeChunk(fetchEncoded(chunk.encodedOffset, chunk.encodedSize))
                cachedChunk = chunk
            }
            return cachedData
        }

        private fun fetchEncoded(offset: Long, size: Int) =
            cdn.fetch("data", ekey, offset until offset + size) ?: throw IOException("编码文件缺失")

        fun find(wanted: Set<String>): Map<String, String> {
            val header = ByteBuffer.wrap(read(0, 22))
            val ckeySize = header.get(3).toInt()
            val ekeySize = header.get(4).toInt()
            val pageSize = (header.getShort(5).toInt() and 0xFFFF) * 1024
            val pageCount = header.getInt(9)
            val especSize = header.getInt(18)
            val indexStart = 22L + especSize
            val indexEntrySize = ckeySize + 16
            val index = read(indexStart, pageCount * indexEntrySize)
            val firstKeys = (0 until pageCount).map { hex(index, it * indexEntrySize, ckeySize) }
            val pagesStart = indexStart + pageCount.toLong() * indexEntrySize

            val found = mutableMapOf<String, String>()
            wanted.groupBy { ckey -> firstKeys.binarySearch(ckey).let { if (it >= 0) it else -it - 2 } }
                .filterKeys { it >= 0 }
                .forEach { (page, ckeys) ->
                    val data = read(pagesStart + page.toLong() * pageSize, pageSize)
                    var pos = 0
                    while (pos + 6 + ckeySize <= data.size && data[pos].toInt() != 0) {
                        val keyCount = data[pos].toInt() and 0xFF
                        val ckey = hex(data, pos + 6, ckeySize)
                        if (ckey in ckeys) found[ckey] = hex(data, pos + 6 + ckeySize, ekeySize)
                        pos += 6 + ckeySize + keyCount * ekeySize
                    }
                }
            return found
        }
    }

    private class ArchiveLocator(private val cdn: Cdn, private val gameRoot: File, private val archives: List<String>) {
        fun read(ekey: String): ByteArray? {
            for (archive in archives) {
                val local = File(gameRoot, "Data/indices/$archive.index")
                val index = if (local.isFile) {
                    local.readBytes()
                } else {
                    cdn.fetch("data", "$archive.index")?.also { writeAtomically(local, it) } ?: continue
                }
                val buffer = ByteBuffer.wrap(index)
                for (block in 0 until index.size / 4096 * 4096 step 4096) {
                    var pos = block
                    while (pos <= block + 4096 - 24) {
                        if (hex(index, pos, 16) == ekey) {
                            val size = buffer.getInt(pos + 16).toLong() and 0xFFFFFFFFL
                            val offset = buffer.getInt(pos + 20).toLong() and 0xFFFFFFFFL
                            return cdn.fetch("data", archive, offset until offset + size)
                        }
                        pos += 24
                    }
                }
            }
            return null
        }
    }

    private fun fetchText(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 6_000
            connection.readTimeout = 6_000
            if (connection.responseCode == 200) connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) } else null
        } finally {
            connection.disconnect()
        }
    }

    private fun activeBuild(buildInfo: File): Map<String, String> {
        check(buildInfo.isFile) { "缺少 ${buildInfo.parent} 下的 $BUILD_INFO" }
        val rows = parsePsv(buildInfo.readText())
        return rows.firstOrNull { it["Product"] == TARGET_PRODUCT && it["Active"] == "1" }
            ?: rows.firstOrNull { it["Product"] == TARGET_PRODUCT }
            ?: rows.firstOrNull { it["Active"] == "1" }
            ?: rows.firstOrNull()
            ?: throw IllegalStateException("$BUILD_INFO 中没有构建")
    }

    private fun parsePsv(text: String): List<Map<String, String>> {
        val lines = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        val header = psvHeader(lines.firstOrNull() ?: return emptyList())
        return lines.drop(1).map { header.zip(it.split("|")).toMap() }
    }

    private fun psvHeader(line: String) = line.split("|").map { it.substringBefore("!") }

    private fun splitHosts(hosts: String) = hosts.split(" ").filter { it.isNotBlank() }

    private fun parseConfig(text: String): Map<String, List<String>> =
        text.lines().filter { "=" in it && !it.startsWith("#") }.associate { line ->
            line.substringBefore("=").trim() to line.substringAfter("=").trim().split(" ").filter { it.isNotEmpty() }
        }

    private fun parseInstall(data: ByteArray): List<InstallEntry> {
        check(data[0] == 'I'.code.toByte() && data[1] == 'N'.code.toByte()) { "安装清单格式无效" }
        val buffer = ByteBuffer.wrap(data)
        val hashSize = data[3].toInt()
        val tagCount = buffer.getShort(4).toInt() and 0xFFFF
        val entryCount = buffer.getInt(6)
        val maskSize = (entryCount + 7) / 8
        var pos = 10

        fun readString(): String {
            val end = (pos until data.size).first { data[it].toInt() == 0 }
            return String(data, pos, end - pos).also { pos = end + 1 }
        }

        val tags = (0 until tagCount).map {
            val name = readString()
            pos += 2
            (name to data.copyOfRange(pos, pos + maskSize)).also { pos += maskSize }
        }
        return (0 until entryCount).map { i ->
            val name = readString()
            val ckey = hex(data, pos, hashSize)
            pos += hashSize + 4
            val entryTags = tags.filter { (_, mask) -> mask[i / 8].toInt() and (0x80 ushr (i % 8)) != 0 }
                .map { it.first }.toSet()
            InstallEntry(name, ckey, entryTags)
        }
    }

    private fun blteDecode(data: ByteArray) = ByteArrayOutputStream(data.size).also { blteDecode(data, it) }.toByteArray()

    private fun blteDecode(data: ByteArray, out: OutputStream) {
        check(String(data, 0, 4) == "BLTE") { "不是 BLTE 数据" }
        val buffer = ByteBuffer.wrap(data)
        val headerSize = buffer.getInt(4)
        if (headerSize == 0) {
            out.write(decodeChunk(data.copyOfRange(8, data.size)))
            return
        }
        val count = buffer.getInt(8) and 0xFFFFFF
        var offset = headerSize
        for (i in 0 until count) {
            val compressedSize = buffer.getInt(12 + i * 24)
            out.write(decodeChunk(data.copyOfRange(offset, offset + compressedSize)))
            offset += compressedSize
        }
    }

    private fun decodeChunk(chunk: ByteArray): ByteArray {
        val body = chunk.copyOfRange(1, chunk.size)
        return when (chunk[0].toInt().toChar()) {
            'N' -> body
            'Z' -> inflate(body)
            'F' -> blteDecode(body)
            else -> throw IOException("不支持的 BLTE 分块 ${chunk[0].toInt().toChar()}")
        }
    }

    private fun inflate(body: ByteArray): ByteArray {
        val inflater = Inflater()
        inflater.setInput(body)
        val out = ByteArrayOutputStream(body.size * 2)
        val buffer = ByteArray(64 * 1024)
        try {
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) throw IOException("zlib 分块被截断")
                out.write(buffer, 0, n)
            }
        } finally {
            inflater.end()
        }
        return out.toByteArray()
    }

    private fun md5Hex(file: File): String? {
        if (!file.isFile) return null
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest(), 0, 16)
    }

    private fun hex(data: ByteArray, offset: Int, size: Int): String {
        val chars = CharArray(size * 2)
        for (i in 0 until size) {
            val v = data[offset + i].toInt() and 0xFF
            chars[i * 2] = HEX[v ushr 4]
            chars[i * 2 + 1] = HEX[v and 0xF]
        }
        return String(chars)
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
