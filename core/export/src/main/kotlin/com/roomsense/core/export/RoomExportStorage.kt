package com.roomsense.core.export

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.roomsense.core.common.IoReplayDispatcher
import com.roomsense.core.spatial.BaselineSnapshot
import com.roomsense.core.spatial.ExportedVoxelData
import com.roomsense.core.spatial.RoomMapSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zero-extra-permission offline file storage helper rooted in app-private external storage
 * (`Android/data/com.roomsense/files/{exports,recordings}/`, falling back to internal `filesDir`).
 *
 * Also bridges Android Storage Access Framework (`CreateDocument` / `OpenDocument`) URIs and
 * `FileProvider` (`${applicationId}.fileprovider`) for strictly local offline sharing (e.g. USB,
 * Nearby/Quick Share, or local file manager — `INTERNET` permission is stripped from the APK).
 */
@Singleton
class RoomExportStorage @Inject constructor(
    @ApplicationContext private val context: Context,
    @param:IoReplayDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    val exportsDir: File
        get() = resolveDir("exports")

    val recordingsDir: File
        get() = resolveDir("recordings")

    val deviceLabel: String
        get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "Android" }

    fun displayStorageHint(): String {
        val ext = context.getExternalFilesDir(null)
        return if (ext != null) {
            "Android/data/${context.packageName}/files/{exports,recordings}/"
        } else {
            "Internal app storage/{exports,recordings}/"
        }
    }

    fun defaultRoomName(epochMillis: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(epochMillis))
        return "room-$stamp"
    }

    fun defaultSessionName(epochMillis: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(epochMillis))
        return "scan-$stamp"
    }

    fun allocateRecordingFile(sessionName: String): File {
        val stem = sanitizeFileStem(sessionName, defaultSessionName())
        return uniqueFile(recordingsDir, stem, ".rslg")
    }

    fun allocateExportFile(roomName: String, suffix: String): File {
        val stem = sanitizeFileStem(roomName, defaultRoomName())
        return uniqueFile(exportsDir, stem, suffix)
    }

    suspend fun exportJson(
        roomName: String,
        snapshot: RoomMapSnapshot,
        voxelData: ExportedVoxelData,
        baseline: BaselineSnapshot?,
        options: ExportOptions,
        epochMillis: Long,
    ): Result<ExportArtifact> = withContext(ioDispatcher) {
        runCatching {
            val archive = RoomJsonExporter.buildArchive(
                roomName = roomName.ifBlank { defaultRoomName(epochMillis) },
                snapshot = snapshot,
                voxelData = voxelData,
                baseline = baseline,
                options = options,
                exportedAtEpochMillis = epochMillis,
            )
            val file = allocateExportFile(roomName, ".roomsense.json")
            BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { bos ->
                RoomJsonExporter.writeToStream(archive, bos, prettyPrint = options.prettyPrintJson)
            }
            val entry = SavedFileEntry(
                name = file.name,
                path = file.absolutePath,
                sizeBytes = file.length(),
                lastModifiedMillis = file.lastModified(),
                kind = SavedFileKind.JSON_ARCHIVE,
            )
            ExportArtifact(
                entry = entry,
                summary = "Saved ${file.name} (${formatByteSize(entry.sizeBytes)} · ${voxelData.size} vox)",
            )
        }
    }

    suspend fun exportGltf(
        roomName: String,
        snapshot: RoomMapSnapshot,
        format: GltfFormat,
        options: ExportOptions,
        epochMillis: Long,
    ): Result<ExportArtifact> = withContext(ioDispatcher) {
        runCatching {
            val file = allocateExportFile(roomName, ".${format.extension}")
            val stats = try {
                BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { bos ->
                    RoomGltfExporter.export(
                        snapshot = snapshot,
                        roomName = roomName.ifBlank { defaultRoomName(epochMillis) },
                        output = bos,
                        format = format,
                        options = options,
                        exportedAtEpochMillis = epochMillis,
                    ).getOrThrow()
                }
            } catch (t: Throwable) {
                file.delete()
                throw t
            }
            val kind = if (format == GltfFormat.GLB) SavedFileKind.GLB else SavedFileKind.GLTF
            val entry = SavedFileEntry(
                name = file.name,
                path = file.absolutePath,
                sizeBytes = file.length(),
                lastModifiedMillis = file.lastModified(),
                kind = kind,
            )
            ExportArtifact(
                entry = entry,
                summary = "Saved ${file.name} (${formatByteSize(entry.sizeBytes)} · ${stats.triangleCount} tris · ${stats.nodeCount} nodes)",
            )
        }
    }

    suspend fun readJsonArchiveFile(filePath: String): Result<RestoredArchivePayload> = withContext(ioDispatcher) {
        runCatching {
            val file = File(filePath)
            require(file.isFile) { "Archive file not found" }
            FileInputStream(file).use { fis -> RoomJsonExporter.readFromStream(fis).getOrThrow() }
        }
    }

    suspend fun readJsonArchiveUri(uri: Uri): Result<RestoredArchivePayload> = withContext(ioDispatcher) {
        runCatching {
            val stream = context.contentResolver.openInputStream(uri)
                ?: error("Could not open selected archive")
            stream.use { RoomJsonExporter.readFromStream(it).getOrThrow() }
        }
    }

    suspend fun importRecordingUri(uri: Uri): Result<SavedFileEntry> = withContext(ioDispatcher) {
        runCatching {
            val dest = allocateRecordingFile("imported-${defaultSessionName()}")
            val stream = context.contentResolver.openInputStream(uri)
                ?: error("Could not open selected .rslg recording")
            stream.use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output, bufferSize = 32 * 1024) }
            }
            // Validate header immediately so bogus files are not left in the library.
            SensorLogCodec.inspectFile(dest).onFailure { dest.delete() }.getOrThrow()
            SavedFileEntry(
                name = dest.name,
                path = dest.absolutePath,
                sizeBytes = dest.length(),
                lastModifiedMillis = dest.lastModified(),
                kind = SavedFileKind.SENSOR_LOG,
            )
        }
    }

    suspend fun generateSampleRecording(epochMillis: Long): Result<SensorLogSummary> = withContext(ioDispatcher) {
        runCatching {
            val name = "sample-studio-walk"
            val file = allocateRecordingFile(name)
            BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { bos ->
                SensorLogCodec.generateSyntheticSampleLog(
                    output = bos,
                    sessionName = name,
                    createdEpochMillis = epochMillis,
                    deviceLabel = "Synthetic Replay ($deviceLabel)",
                )
            }
            SensorLogCodec.inspectFile(file).getOrThrow()
        }
    }

    suspend fun copyFileToUri(sourcePath: String, destinationUri: Uri): Result<Long> = withContext(ioDispatcher) {
        runCatching {
            val src = File(sourcePath)
            require(src.isFile) { "Source file no longer exists" }
            val out = context.contentResolver.openOutputStream(destinationUri)
                ?: error("Could not write to selected destination")
            var copied: Long
            FileInputStream(src).use { input ->
                out.use { output -> copied = input.copyTo(output, bufferSize = 64 * 1024) }
            }
            copied
        }
    }

    suspend fun listExports(): List<SavedFileEntry> = withContext(ioDispatcher) {
        val files = exportsDir.listFiles().orEmpty()
        files.filter { it.isFile }
            .mapNotNull { f ->
                val lower = f.name.lowercase(Locale.US)
                val kind = when {
                    lower.endsWith(".glb") -> SavedFileKind.GLB
                    lower.endsWith(".gltf") -> SavedFileKind.GLTF
                    lower.endsWith(".json") -> SavedFileKind.JSON_ARCHIVE
                    else -> null
                } ?: return@mapNotNull null
                SavedFileEntry(f.name, f.absolutePath, f.length(), f.lastModified(), kind)
            }
            .sortedByDescending { it.lastModifiedMillis }
    }

    suspend fun listRecordings(): List<SensorLogSummary> = withContext(ioDispatcher) {
        val files = recordingsDir.listFiles().orEmpty()
        files.filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".rslg") }
            .sortedByDescending { it.lastModified() }
            .mapNotNull { f -> SensorLogCodec.inspectFile(f).getOrNull() }
    }

    suspend fun deleteFile(path: String): Boolean = withContext(ioDispatcher) {
        runCatching { File(path).delete() }.getOrDefault(false)
    }

    /** Builds a local `Intent.ACTION_SEND` chooser backed by `FileProvider` (read-only URI grant). */
    fun buildShareIntent(filePath: String, mimeType: String, title: String): Result<Intent> = runCatching {
        val file = File(filePath)
        require(file.isFile) { "File not found" }
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intent.createChooser(send, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun resolveDir(sub: String): File {
        val base = context.getExternalFilesDir(sub) ?: File(context.filesDir, sub)
        if (!base.exists()) base.mkdirs()
        return base
    }

    private fun uniqueFile(dir: File, stem: String, suffix: String): File {
        var candidate = File(dir, "$stem$suffix")
        var n = 2
        while (candidate.exists()) {
            candidate = File(dir, "$stem-$n$suffix")
            n++
        }
        return candidate
    }
}
