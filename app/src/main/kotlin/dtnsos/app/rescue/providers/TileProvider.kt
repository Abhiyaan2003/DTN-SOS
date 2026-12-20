package dtnsos.app.rescue.providers

import android.content.Context
import dtnsos.app.data.OfflineRegionEntity
import dtnsos.app.data.RescueDao
import dtnsos.core.GeoBounds
import dtnsos.core.GeoMath
import dtnsos.core.LatLon
import dtnsos.core.PmTilesPackSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

sealed class PackDownloadState {
    data class Progress(val percent: Int, val bytesDownloaded: Long, val totalBytes: Long) : PackDownloadState()
    data class Ready(val region: OfflineRegionEntity) : PackDownloadState()
    data class Error(val message: String) : PackDownloadState()
}

interface TileProvider {
    fun catalog(): List<PmTilesPackSpec>
    fun findPacksCovering(bounds: GeoBounds): List<PmTilesPackSpec>
    fun downloadPack(pack: PmTilesPackSpec): Flow<PackDownloadState>
    fun listLocalPacks(): Flow<List<OfflineRegionEntity>>
    suspend fun deletePack(regionId: String)
    fun pmtilesUriFor(region: OfflineRegionEntity): String?
}

/**
 * Downloads pre-built regional .pmtiles packs into app internal storage and serves them
 * to MapLibre Native Android (>= 11.7.0) via `pmtiles://file://...`.
 *
 * Data attribution: Protomaps / © OpenStreetMap contributors (ODbL).
 */
class PmTilesPackProvider(
    private val context: Context,
    private val dao: RescueDao,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val packCatalog: List<PmTilesPackSpec> = defaultDemoCatalog()
) : TileProvider {

    private val pmtilesDir: File
        get() = File(context.filesDir, "pmtiles").apply { if (!exists()) mkdirs() }

    override fun catalog(): List<PmTilesPackSpec> = packCatalog

    override fun findPacksCovering(bounds: GeoBounds): List<PmTilesPackSpec> =
        GeoMath.findMatchingPacks(bounds, packCatalog)

    override fun listLocalPacks(): Flow<List<OfflineRegionEntity>> = dao.observeRegions()

    override fun pmtilesUriFor(region: OfflineRegionEntity): String? {
        val f = File(region.localFilePath)
        return if (f.exists() && f.length() > 0L) "pmtiles://file://${f.absolutePath}" else null
    }

    override suspend fun deletePack(regionId: String) {
        val existing = dao.getRegion(regionId)
        if (existing != null) {
            File(existing.localFilePath).delete()
        }
        dao.deleteRegion(regionId)
    }

    override fun downloadPack(pack: PmTilesPackSpec): Flow<PackDownloadState> = flow {
        val destFile = File(pmtilesDir, "${pack.id}.pmtiles")
        val tempFile = File(pmtilesDir, "${pack.id}.pmtiles.part")
        val nowMs = System.currentTimeMillis()

        val initialEntity = OfflineRegionEntity(
            regionId = pack.id,
            name = pack.name,
            minLat = pack.bounds.minLat,
            minLon = pack.bounds.minLon,
            maxLat = pack.bounds.maxLat,
            maxLon = pack.bounds.maxLon,
            minZoom = pack.minZoom,
            maxZoom = pack.maxZoom,
            status = "DOWNLOADING",
            progressPct = 0,
            sizeBytes = pack.estimatedSizeBytes,
            localFilePath = destFile.absolutePath,
            createdAtMs = nowMs
        )
        dao.upsertRegion(initialEntity)
        emit(PackDownloadState.Progress(0, 0L, pack.estimatedSizeBytes))

        try {
            val request = Request.Builder().url(pack.downloadUrl).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val err = "HTTP ${response.code} downloading ${pack.name}"
                    dao.upsertRegion(initialEntity.copy(status = "FAILED"))
                    emit(PackDownloadState.Error(err))
                    return@flow
                }
                val body = response.body ?: throw IllegalStateException("Empty response body")
                val total = if (body.contentLength() > 0L) body.contentLength() else pack.estimatedSizeBytes
                var downloaded = 0L
                var lastPct = 0

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val pct = ((downloaded * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                            if (pct >= lastPct + 5) {
                                lastPct = pct
                                emit(PackDownloadState.Progress(pct, downloaded, total))
                            }
                        }
                    }
                }

                if (destFile.exists()) destFile.delete()
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }

                val readyEntity = initialEntity.copy(
                    status = "READY",
                    progressPct = 100,
                    sizeBytes = destFile.length()
                )
                dao.upsertRegion(readyEntity)
                emit(PackDownloadState.Ready(readyEntity))
            }
        } catch (t: Throwable) {
            tempFile.delete()
            dao.upsertRegion(initialEntity.copy(status = "FAILED"))
            emit(PackDownloadState.Error(t.message ?: "Download failed"))
        }
    }.flowOn(Dispatchers.IO)

    fun setCustomPackUrl(url: String) {
        context.getSharedPreferences("dtnsos_prefs", Context.MODE_PRIVATE)
            .edit().putString("pmtiles_custom_url", url.trim()).apply()
    }

    fun getCustomPackUrl(): String =
        context.getSharedPreferences("dtnsos_prefs", Context.MODE_PRIVATE)
            .getString("pmtiles_custom_url", "")?.trim().orEmpty()

    /**
     * MapLibre Native does not support `pmtiles://asset://`. If a .pmtiles pack is bundled
     * under assets/pmtiles/, copy it into internal storage and register it for `pmtiles://file://`.
     */
    suspend fun installBundledAssetIfPresent(
        assetPath: String,
        regionId: String,
        name: String,
        bounds: GeoBounds
    ): OfflineRegionEntity? {
        val destFile = File(pmtilesDir, "$regionId.pmtiles")
        return try {
            if (!destFile.exists()) {
                context.assets.open(assetPath).use { input ->
                    FileOutputStream(destFile).use { output -> input.copyTo(output) }
                }
            }
            val entity = OfflineRegionEntity(
                regionId = regionId,
                name = name,
                minLat = bounds.minLat,
                minLon = bounds.minLon,
                maxLat = bounds.maxLat,
                maxLon = bounds.maxLon,
                minZoom = 8,
                maxZoom = 15,
                status = "READY",
                progressPct = 100,
                sizeBytes = destFile.length(),
                localFilePath = destFile.absolutePath,
                createdAtMs = System.currentTimeMillis()
            )
            dao.upsertRegion(entity)
            entity
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        fun buildPmTilesUri(file: File): String? =
            if (file.exists() && file.length() > 0L) "pmtiles://file://${file.absolutePath}" else null

        /**
         * Configurable regional catalog. Supply real .pmtiles URLs via Settings / OfflineRegionsSheet.
         */
        fun defaultDemoCatalog(): List<PmTilesPackSpec> = emptyList()
    }
}

