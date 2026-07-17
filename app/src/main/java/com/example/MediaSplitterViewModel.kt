package com.example

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

// Data models
data class MediaFile(
    val id: String = UUID.randomUUID().toString(),
    val uri: Uri,
    val name: String,
    val size: Long,
    val sizeStr: String,
    val durationMs: Long,
    val durationStr: String,
    val isVideo: Boolean,
    val mimeType: String?
)

data class SplitSegment(
    val file: File,
    val originalFileName: String,
    val durationMs: Long,
    val sizeStr: String,
    val isVideo: Boolean,
    val createdTime: Long = System.currentTimeMillis()
)

data class HistoryItem(
    val id: String = UUID.randomUUID().toString(),
    val dateStr: String,
    val originalFilesCount: Int,
    val totalSegmentsCreated: Int,
    val status: String, // "SUCCESS" or "FAILED"
    val durationPreset: String,
    val details: String
)

sealed class BatchState {
    object Idle : BatchState()
    data class Processing(
        val currentFileIndex: Int,
        val totalFiles: Int,
        val currentFileName: String,
        val fileProgress: Float,
        val segmentsCreated: Int
    ) : BatchState()
    data class Completed(val segmentsCreated: Int) : BatchState()
    data class Failed(val errorMsg: String) : BatchState()
}

class MediaSplitterViewModel : ViewModel() {

    private val TAG = "MediaSplitterViewModel"

    // Configuration Settings
    val durationPreset = MutableStateFlow("30") // "30", "60", "custom"
    val customDurationSeconds = MutableStateFlow("45")
    val autoBatchExport = MutableStateFlow(true)
    val matchOriginalQuality = MutableStateFlow(true)

    // Operation mode: "split" (batch split) or "trim" (trim single file)
    val operationMode = MutableStateFlow("split")
    val trimStartTimeSec = MutableStateFlow(0f)
    val trimEndTimeSec = MutableStateFlow(30f)

    // Current Tab
    val activeTab = MutableStateFlow("split") // "split", "history", "output"

    // Selected Files
    private val _selectedFiles = MutableStateFlow<List<MediaFile>>(emptyList())
    val selectedFiles: StateFlow<List<MediaFile>> = _selectedFiles.asStateFlow()

    // Active Processing State
    private val _batchState = MutableStateFlow<BatchState>(BatchState.Idle)
    val batchState: StateFlow<BatchState> = _batchState.asStateFlow()

    // Generated Segments (Output folder)
    private val _outputSegments = MutableStateFlow<List<SplitSegment>>(emptyList())
    val outputSegments: StateFlow<List<SplitSegment>> = _outputSegments.asStateFlow()

    // Processing History
    private val _history = MutableStateFlow<List<HistoryItem>>(emptyList())
    val history: StateFlow<List<HistoryItem>> = _history.asStateFlow()

    // Built-in Audio Player for previewing output files
    private var mediaPlayer: MediaPlayer? = null
    private val _playerState = MutableStateFlow<PlayerState>(PlayerState.Idle)
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()
    private var playerProgressJob: Job? = null

    sealed class PlayerState {
        object Idle : PlayerState()
        data class Playing(
            val file: File,
            val progress: Float, // 0f to 1f
            val currentPosMs: Int,
            val durationMs: Int
        ) : PlayerState()
        data class Paused(
            val file: File,
            val progress: Float,
            val currentPosMs: Int,
            val durationMs: Int
        ) : PlayerState()
    }

    // Initialize directories and load historical records
    fun init(context: Context) {
        viewModelScope.launch {
            loadOutputSegments(context)
            loadHistory(context)
        }
    }

    // Format duration helper
    private fun formatDuration(ms: Long): String {
        val seconds = (ms / 1000) % 60
        val minutes = (ms / (1000 * 60)) % 60
        val hours = (ms / (1000 * 60 * 60)) % 24
        return if (hours > 0) {
            String.format(Locale.getDefault(), "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
        }
    }

    // Format size helper
    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
        return String.format(
            Locale.getDefault(),
            "%.1f %s",
            bytes / Math.pow(1024.0, digitGroups.toDouble()),
            units[digitGroups]
        )
    }

    // Add selected media files
    fun addSelectedFiles(context: Context, uris: List<Uri>) {
        viewModelScope.launch {
            val updatedList = _selectedFiles.value.toMutableList()
            for (uri in uris) {
                try {
                    val metadata = getFileMetadata(context, uri)
                    updatedList.add(metadata)
                } catch (e: Exception) {
                    Log.e(TAG, "Error getting metadata for Uri: $uri", e)
                }
            }
            _selectedFiles.value = updatedList
        }
    }

    // Remove file from selected list
    fun removeSelectedFile(file: MediaFile) {
        _selectedFiles.value = _selectedFiles.value.filter { it.id != file.id }
    }

    // Clear all selected files
    fun clearSelectedFiles() {
        _selectedFiles.value = emptyList()
    }

    // Query file metadata securely
    private fun getFileMetadata(context: Context, uri: Uri): MediaFile {
        var name = "unknown_file"
        var size = 0L
        val contentResolver = context.contentResolver

        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1) {
                        name = cursor.getString(nameIndex) ?: name
                    }
                    if (sizeIndex != -1) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } else if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            name = f.name
            size = f.length()
        }

        // Determine Mime Type and Duration
        val retriever = MediaMetadataRetriever()
        var durationMs = 0L
        var isVideo = false
        var mimeType: String? = null
        try {
            retriever.setDataSource(context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            isVideo = mimeType?.startsWith("video/") == true
        } catch (e: Exception) {
            Log.e(TAG, "Metadata extraction failed for $name", e)
            // fallback estimation using file extension
            val ext = name.substringAfterLast(".", "").lowercase()
            isVideo = ext == "mp4" || ext == "mkv" || ext == "mov" || ext == "3gp"
        } finally {
            retriever.release()
        }

        return MediaFile(
            uri = uri,
            name = name,
            size = size,
            sizeStr = formatSize(size),
            durationMs = durationMs,
            durationStr = formatDuration(durationMs),
            isVideo = isVideo,
            mimeType = mimeType
        )
    }

    // Scan output directory to load split segments
    fun loadOutputSegments(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val outDir = getSplitsOutputDir(context)
            val files = outDir.listFiles() ?: emptyArray()
            val segments = files.map { file ->
                val ext = file.extension.lowercase()
                val isVideo = ext == "mp4" || ext == "mkv" || ext == "mov"
                val retriever = MediaMetadataRetriever()
                var durationMs = 0L
                try {
                    retriever.setDataSource(file.absolutePath)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (e: Exception) {
                    Log.e(TAG, "Failed reading output segment duration for ${file.name}", e)
                } finally {
                    retriever.release()
                }

                SplitSegment(
                    file = file,
                    originalFileName = file.name,
                    durationMs = durationMs,
                    sizeStr = formatSize(file.length()),
                    isVideo = isVideo,
                    createdTime = file.lastModified()
                )
            }.sortedByDescending { it.createdTime }

            _outputSegments.value = segments
        }
    }

    // Get output directory for split clips
    fun getSplitsOutputDir(context: Context): File {
        val dir = File(context.filesDir, "splits")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    // Load Split History from local storage
    private fun loadHistory(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val historyFile = File(context.filesDir, "history.txt")
            if (historyFile.exists()) {
                val lines = historyFile.readLines()
                val list = lines.mapNotNull { line ->
                    val parts = line.split("|")
                    if (parts.size >= 6) {
                        HistoryItem(
                            id = parts[0],
                            dateStr = parts[1],
                            originalFilesCount = parts[2].toIntOrNull() ?: 1,
                            totalSegmentsCreated = parts[3].toIntOrNull() ?: 0,
                            status = parts[4],
                            durationPreset = parts[5],
                            details = if (parts.size > 6) parts[6] else ""
                        )
                    } else null
                }.sortedByDescending { it.dateStr }
                _history.value = list
            }
        }
    }

    // Save history item
    private fun saveHistoryItem(context: Context, item: HistoryItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val historyFile = File(context.filesDir, "history.txt")
            val line = "${item.id}|${item.dateStr}|${item.originalFilesCount}|${item.totalSegmentsCreated}|${item.status}|${item.durationPreset}|${item.details}\n"
            try {
                FileOutputStream(historyFile, true).use { fos ->
                    fos.write(line.toByteArray())
                }
                loadHistory(context)
            } catch (e: Exception) {
                Log.e(TAG, "Error saving history line", e)
            }
        }
    }

    // Clear all history
    fun clearHistory(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val historyFile = File(context.filesDir, "history.txt")
            if (historyFile.exists()) {
                historyFile.delete()
            }
            _history.value = emptyList()
        }
    }

    // Delete output segment
    fun deleteSegment(context: Context, segment: SplitSegment) {
        viewModelScope.launch(Dispatchers.IO) {
            if (segment.file.exists()) {
                segment.file.delete()
            }
            // Stop media player if deleting the active file
            val activeState = _playerState.value
            if (activeState is PlayerState.Playing && activeState.file.absolutePath == segment.file.absolutePath) {
                stopPlayback()
            } else if (activeState is PlayerState.Paused && activeState.file.absolutePath == segment.file.absolutePath) {
                stopPlayback()
            }
            loadOutputSegments(context)
        }
    }

    // Clear all segments
    fun clearAllSegments(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            stopPlayback()
            val outDir = getSplitsOutputDir(context)
            outDir.listFiles()?.forEach { it.delete() }
            loadOutputSegments(context)
        }
    }

    // Start Sequential Batch Processing
    fun startBatchProcessing(context: Context) {
        val filesToProcess = _selectedFiles.value
        if (filesToProcess.isEmpty()) {
            _batchState.value = BatchState.Failed("No media files selected.")
            return
        }

        val splitSeconds = if (durationPreset.value == "custom") {
            customDurationSeconds.value.toIntOrNull() ?: 30
        } else {
            durationPreset.value.toIntOrNull() ?: 30
        }

        viewModelScope.launch {
            _batchState.value = BatchState.Processing(
                currentFileIndex = 0,
                totalFiles = filesToProcess.size,
                currentFileName = filesToProcess[0].name,
                fileProgress = 0f,
                segmentsCreated = 0
            )

            var overallSegmentsCreated = 0
            var hasFailure = false
            val failedFiles = mutableListOf<String>()

            val outputDir = getSplitsOutputDir(context)

            withContext(Dispatchers.IO) {
                for (index in filesToProcess.indices) {
                    val file = filesToProcess[index]
                    try {
                        _batchState.value = BatchState.Processing(
                            currentFileIndex = index,
                            totalFiles = filesToProcess.size,
                            currentFileName = file.name,
                            fileProgress = 0f,
                            segmentsCreated = overallSegmentsCreated
                        )

                        var fileSegmentsCount = 0

                        if (file.isVideo) {
                            splitMp4(
                                context = context,
                                inputUri = file.uri,
                                outputDir = outputDir,
                                segmentDurationUs = splitSeconds * 1_000_000L,
                                onProgress = { progress ->
                                    _batchState.value = BatchState.Processing(
                                        currentFileIndex = index,
                                        totalFiles = filesToProcess.size,
                                        currentFileName = file.name,
                                        fileProgress = progress,
                                        segmentsCreated = overallSegmentsCreated + fileSegmentsCount
                                    )
                                },
                                onSegmentCreated = { segmentFile ->
                                    fileSegmentsCount++
                                    overallSegmentsCreated++
                                    Log.d(TAG, "Segment created: ${segmentFile.name}")
                                }
                            )
                        } else {
                            splitAudio(
                                context = context,
                                inputUri = file.uri,
                                outputDir = outputDir,
                                segmentDurationMs = splitSeconds * 1000L,
                                onProgress = { progress ->
                                    _batchState.value = BatchState.Processing(
                                        currentFileIndex = index,
                                        totalFiles = filesToProcess.size,
                                        currentFileName = file.name,
                                        fileProgress = progress,
                                        segmentsCreated = overallSegmentsCreated + fileSegmentsCount
                                    )
                                },
                                onSegmentCreated = { segmentFile ->
                                    fileSegmentsCount++
                                    overallSegmentsCreated++
                                    Log.d(TAG, "Segment created: ${segmentFile.name}")
                                }
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error splitting file: ${file.name}", e)
                        hasFailure = true
                        failedFiles.add(file.name)
                    }
                }
            }

            val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            val dateStr = format.format(Date())

            val historyItem = HistoryItem(
                dateStr = dateStr,
                originalFilesCount = filesToProcess.size,
                totalSegmentsCreated = overallSegmentsCreated,
                status = if (hasFailure) "FAILED" else "SUCCESS",
                durationPreset = "${splitSeconds}s",
                details = if (hasFailure) "Failed files: ${failedFiles.joinToString()}" else "Successfully processed all files"
            )
            saveHistoryItem(context, historyItem)

            if (hasFailure) {
                _batchState.value = BatchState.Failed("Completed with some errors. Failed: ${failedFiles.joinToString()}")
            } else {
                _batchState.value = BatchState.Completed(overallSegmentsCreated)
            }

            // Reload segments and clear list of active selected files
            loadOutputSegments(context)
            _selectedFiles.value = emptyList()
        }
    }

    // Reset processing state back to Idle
    fun resetBatchState() {
        _batchState.value = BatchState.Idle
    }

    // Video/Audio Split engine using Native MediaExtractor & MediaMuxer
    private fun splitMp4(
        context: Context,
        inputUri: Uri,
        outputDir: File,
        segmentDurationUs: Long,
        onProgress: (Float) -> Unit,
        onSegmentCreated: (File) -> Unit
    ) {
        val pfd = context.contentResolver.openFileDescriptor(inputUri, "r") 
            ?: throw Exception("Failed to open file descriptor")
        val extractor = MediaExtractor()
        extractor.setDataSource(pfd.fileDescriptor)

        val trackCount = extractor.trackCount
        val tracks = mutableListOf<TrackInfo>()
        var mainVideoTrackIndex = -1
        var maxDurationUs = 0L

        for (i in 0 until trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            if (duration > maxDurationUs) {
                maxDurationUs = duration
            }
            if (mime.startsWith("video/")) {
                mainVideoTrackIndex = i
                tracks.add(TrackInfo(i, format, isVideo = true))
            } else if (mime.startsWith("audio/")) {
                tracks.add(TrackInfo(i, format, isVideo = false))
            }
        }

        if (tracks.isEmpty()) {
            extractor.release()
            pfd.close()
            throw Exception("No usable media tracks found in MP4 file")
        }

        // Select all tracks
        for (track in tracks) {
            extractor.selectTrack(track.index)
        }

        val totalDurationUs = if (maxDurationUs > 0) maxDurationUs else 1L
        val maxSampleSize = 1 * 1024 * 1024 // 1MB buffer
        val buffer = ByteBuffer.allocateDirect(maxSampleSize)
        val bufferInfo = MediaCodec.BufferInfo()

        var currentSegmentIndex = 0
        var segmentStartTimeUs = 0L
        var muxer: MediaMuxer? = null
        var segmentFile: File? = null
        val tracksInMuxer = HashMap<Int, Int>()
        var isMuxerStarted = false

        // Extract original file name
        var originalName = "video"
        if (inputUri.scheme == "content") {
            context.contentResolver.query(inputUri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex != -1) {
                    originalName = cursor.getString(nameIndex) ?: originalName
                }
            }
        } else if (inputUri.scheme == "file") {
            originalName = File(inputUri.path ?: "").name
        }

        val baseName = originalName.substringBeforeLast(".")

        try {
            while (true) {
                val sampleTime = extractor.sampleTime
                val sampleTrackIndex = extractor.sampleTrackIndex
                val sampleFlags = extractor.sampleFlags

                if (sampleTrackIndex < 0) {
                    break // EOS
                }

                val currentSegmentEndTimeUs = segmentStartTimeUs + segmentDurationUs
                // Roll over logic: split on keyframes to ensure playability
                val shouldRollOver = sampleTime >= currentSegmentEndTimeUs && 
                        (mainVideoTrackIndex == -1 || (sampleTrackIndex == mainVideoTrackIndex && (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0))

                if (shouldRollOver || muxer == null) {
                    // Close current muxer
                    if (muxer != null) {
                        if (isMuxerStarted) {
                            try {
                                muxer.stop()
                            } catch (e: Exception) {
                                Log.e(TAG, "Muxer stop failed", e)
                            }
                        }
                        muxer.release()
                        muxer = null
                        segmentFile?.let { onSegmentCreated(it) }
                    }

                    // Create new output segment
                    currentSegmentIndex++
                    segmentStartTimeUs = if (shouldRollOver) sampleTime else 0L

                    val outName = "${baseName}_part${currentSegmentIndex}.mp4"
                    segmentFile = File(outputDir, outName)
                    muxer = MediaMuxer(segmentFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    tracksInMuxer.clear()
                    isMuxerStarted = false

                    // Add all tracks to new muxer
                    for (track in tracks) {
                        val newTrackIndex = muxer.addTrack(track.format)
                        tracksInMuxer[track.index] = newTrackIndex
                    }
                    muxer.start()
                    isMuxerStarted = true
                }

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) {
                    break
                }

                val adjustedPresentationTimeUs = sampleTime - segmentStartTimeUs
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = if (adjustedPresentationTimeUs > 0) adjustedPresentationTimeUs else 0L
                bufferInfo.flags = sampleFlags

                val muxerTrackIndex = tracksInMuxer[sampleTrackIndex]
                if (muxerTrackIndex != null && isMuxerStarted) {
                    muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                }

                onProgress((sampleTime.toFloat() / totalDurationUs).coerceIn(0f, 1f))
                extractor.advance()
            }

            // Close last muxer
            if (muxer != null) {
                if (isMuxerStarted) {
                    try {
                        muxer.stop()
                    } catch (e: Exception) {
                        Log.e(TAG, "Final Muxer stop failed", e)
                    }
                }
                muxer.release()
                segmentFile?.let { onSegmentCreated(it) }
            }
        } finally {
            extractor.release()
            pfd.close()
        }
    }

    // Audio-Only Split Engine (High compatibility byte stream splitter)
    private fun splitAudio(
        context: Context,
        inputUri: Uri,
        outputDir: File,
        segmentDurationMs: Long,
        onProgress: (Float) -> Unit,
        onSegmentCreated: (File) -> Unit
    ) {
        val resolver = context.contentResolver

        // Get total duration
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, inputUri)
        } catch (e: Exception) {
            throw Exception("Failed to parse audio metadata: ${e.message}")
        }
        val totalDurationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        retriever.release()

        if (totalDurationMs <= 0) {
            throw Exception("Unable to extract valid audio duration")
        }

        // Get total size
        val pfd = resolver.openFileDescriptor(inputUri, "r") ?: throw Exception("Failed to open audio file")
        val totalSize = pfd.statSize
        val fis = FileInputStream(pfd.fileDescriptor)

        val totalDurationSec = totalDurationMs / 1000.0
        val bytesPerSec = totalSize / totalDurationSec
        val segmentSize = (bytesPerSec * (segmentDurationMs / 1000.0)).toLong()

        val buffer = ByteArray(64 * 1024) // 64KB buffer
        var bytesReadTotal = 0L
        var segmentIndex = 1
        var currentSegmentBytes = 0L
        var fos: FileOutputStream? = null
        var segmentFile: File? = null

        // Get file name and extension
        var originalName = "audio.mp3"
        if (inputUri.scheme == "content") {
            resolver.query(inputUri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex != -1) {
                    originalName = cursor.getString(nameIndex) ?: originalName
                }
            }
        } else if (inputUri.scheme == "file") {
            originalName = File(inputUri.path ?: "").name
        }

        val baseName = originalName.substringBeforeLast(".")
        val ext = originalName.substringAfterLast(".", "mp3")

        try {
            while (true) {
                val read = fis.read(buffer)
                if (read == -1) break

                bytesReadTotal += read
                var offset = 0
                var remaining = read

                while (remaining > 0) {
                    if (fos == null) {
                        val outName = "${baseName}_part${segmentIndex}.$ext"
                        segmentFile = File(outputDir, outName)
                        fos = FileOutputStream(segmentFile)
                        currentSegmentBytes = 0L
                    }

                    val spaceInSegment = segmentSize - currentSegmentBytes
                    val toWrite = Math.min(remaining.toLong(), spaceInSegment).toInt()

                    if (toWrite > 0) {
                        fos.write(buffer, offset, toWrite)
                        offset += toWrite
                        remaining -= toWrite
                        currentSegmentBytes += toWrite
                    }

                    if (currentSegmentBytes >= segmentSize) {
                        fos.flush()
                        fos.close()
                        fos = null
                        segmentFile?.let { onSegmentCreated(it) }
                        segmentIndex++
                    }
                }

                onProgress((bytesReadTotal.toFloat() / totalSize).coerceIn(0f, 1f))
            }

            // Flush and close last segment
            if (fos != null) {
                fos.flush()
                fos.close()
                segmentFile?.let { onSegmentCreated(it) }
            }
        } finally {
            fis.close()
            pfd.close()
        }
    }

    // --- Audio Player Controller ---
    fun togglePlayback(segment: SplitSegment) {
        val currentState = _playerState.value
        when {
            currentState is PlayerState.Playing && currentState.file.absolutePath == segment.file.absolutePath -> {
                // Pause current file
                mediaPlayer?.pause()
                playerProgressJob?.cancel()
                _playerState.value = PlayerState.Paused(
                    file = segment.file,
                    progress = currentState.progress,
                    currentPosMs = mediaPlayer?.currentPosition ?: 0,
                    durationMs = mediaPlayer?.duration ?: 0
                )
            }
            currentState is PlayerState.Paused && currentState.file.absolutePath == segment.file.absolutePath -> {
                // Resume current file
                mediaPlayer?.start()
                startProgressTracker(segment.file)
            }
            else -> {
                // Play new file
                try {
                    mediaPlayer?.release()
                    mediaPlayer = MediaPlayer().apply {
                        setDataSource(segment.file.absolutePath)
                        prepare()
                        start()
                    }
                    startProgressTracker(segment.file)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to play file", e)
                }
            }
        }
    }

    private fun startProgressTracker(file: File) {
        playerProgressJob?.cancel()
        playerProgressJob = viewModelScope.launch {
            val mp = mediaPlayer ?: return@launch
            val duration = mp.duration
            while (mp.isPlaying) {
                val current = mp.currentPosition
                val progress = (current.toFloat() / duration).coerceIn(0f, 1f)
                _playerState.value = PlayerState.Playing(
                    file = file,
                    progress = progress,
                    currentPosMs = current,
                    durationMs = duration
                )
                delay(200)
            }
            // Finished playing
            if (mp.currentPosition >= duration - 500) {
                stopPlayback()
            }
        }
    }

    fun stopPlayback() {
        mediaPlayer?.stop()
        mediaPlayer?.release()
        mediaPlayer = null
        playerProgressJob?.cancel()
        _playerState.value = PlayerState.Idle
    }

    override fun onCleared() {
        super.onCleared()
        mediaPlayer?.release()
        playerProgressJob?.cancel()
    }

    // Video Trimming Engine
    fun trimMp4(
        context: Context,
        inputUri: Uri,
        outputDir: File,
        startTimeMs: Long,
        endTimeMs: Long,
        onProgress: (Float) -> Unit,
        onCompleted: (File) -> Unit
    ) {
        val pfd = context.contentResolver.openFileDescriptor(inputUri, "r") 
            ?: throw Exception("Failed to open file descriptor")
        val extractor = MediaExtractor()
        extractor.setDataSource(pfd.fileDescriptor)

        val trackCount = extractor.trackCount
        val tracks = mutableListOf<TrackInfo>()
        for (i in 0 until trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) {
                tracks.add(TrackInfo(i, format, isVideo = true))
            } else if (mime.startsWith("audio/")) {
                tracks.add(TrackInfo(i, format, isVideo = false))
            }
        }

        if (tracks.isEmpty()) {
            extractor.release()
            pfd.close()
            throw Exception("No usable media tracks found in MP4 file")
        }

        // Select all tracks
        for (track in tracks) {
            extractor.selectTrack(track.index)
        }

        val startTimeUs = startTimeMs * 1000L
        val endTimeUs = endTimeMs * 1000L
        val trimDurationUs = endTimeUs - startTimeUs

        extractor.seekTo(startTimeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val maxSampleSize = 1 * 1024 * 1024 // 1MB buffer
        val buffer = ByteBuffer.allocateDirect(maxSampleSize)
        val bufferInfo = MediaCodec.BufferInfo()

        // Extract original file name
        var originalName = "video"
        if (inputUri.scheme == "content") {
            context.contentResolver.query(inputUri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex != -1) {
                    originalName = cursor.getString(nameIndex) ?: originalName
                }
            }
        } else if (inputUri.scheme == "file") {
            originalName = File(inputUri.path ?: "").name
        }

        val baseName = originalName.substringBeforeLast(".")
        val ext = originalName.substringAfterLast(".", "mp4")
        val outName = "${baseName}_trimmed_${System.currentTimeMillis()}.$ext"
        val segmentFile = File(outputDir, outName)

        val muxer = MediaMuxer(segmentFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val tracksInMuxer = HashMap<Int, Int>()
        for (track in tracks) {
            val newTrackIndex = muxer.addTrack(track.format)
            tracksInMuxer[track.index] = newTrackIndex
        }
        muxer.start()

        var firstSampleTimeUs = -1L
        try {
            while (true) {
                val sampleTime = extractor.sampleTime
                val sampleTrackIndex = extractor.sampleTrackIndex
                val sampleFlags = extractor.sampleFlags

                if (sampleTrackIndex < 0) {
                    break // EOS
                }

                if (sampleTime > endTimeUs) {
                    break // Exceeded trimmed range
                }

                if (firstSampleTimeUs == -1L) {
                    firstSampleTimeUs = sampleTime
                }

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) {
                    break
                }

                val adjustedPresentationTimeUs = sampleTime - firstSampleTimeUs
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = if (adjustedPresentationTimeUs > 0) adjustedPresentationTimeUs else 0L
                bufferInfo.flags = sampleFlags

                val muxerTrackIndex = tracksInMuxer[sampleTrackIndex]
                if (muxerTrackIndex != null) {
                    muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                }

                val progress = if (trimDurationUs > 0) {
                    ((sampleTime - startTimeUs).toFloat() / trimDurationUs).coerceIn(0f, 1f)
                } else {
                    1f
                }
                onProgress(progress)
                extractor.advance()
            }

            try {
                muxer.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Muxer stop failed during trim", e)
            }
            onCompleted(segmentFile)
        } finally {
            muxer.release()
            extractor.release()
            pfd.close()
        }
    }

    fun startTrimProcessing(context: Context, file: MediaFile) {
        val startSec = trimStartTimeSec.value
        val endSec = trimEndTimeSec.value
        if (startSec >= endSec) {
            _batchState.value = BatchState.Failed("開始時間必須小於結束時間")
            return
        }

        viewModelScope.launch {
            _batchState.value = BatchState.Processing(
                currentFileIndex = 0,
                totalFiles = 1,
                currentFileName = file.name,
                fileProgress = 0f,
                segmentsCreated = 0
            )

            val outputDir = getSplitsOutputDir(context)
            try {
                withContext(Dispatchers.IO) {
                    trimMp4(
                        context = context,
                        inputUri = file.uri,
                        outputDir = outputDir,
                        startTimeMs = (startSec * 1000).toLong(),
                        endTimeMs = (endSec * 1000).toLong(),
                        onProgress = { progress ->
                            _batchState.value = BatchState.Processing(
                                currentFileIndex = 0,
                                totalFiles = 1,
                                currentFileName = file.name,
                                fileProgress = progress,
                                segmentsCreated = if (progress >= 1f) 1 else 0
                            )
                        },
                        onCompleted = { outFile ->
                            // Done
                        }
                    )
                }

                val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                val dateStr = format.format(Date())

                val historyItem = HistoryItem(
                    dateStr = dateStr,
                    originalFilesCount = 1,
                    totalSegmentsCreated = 1,
                    status = "SUCCESS",
                    durationPreset = "剪輯 (${String.format(java.util.Locale.getDefault(), "%.1f", startSec)}s - ${String.format(java.util.Locale.getDefault(), "%.1f", endSec)}s)",
                    details = "成功剪輯視訊：${file.name}"
                )
                saveHistoryItem(context, historyItem)

                _batchState.value = BatchState.Completed(1)

                // Reload segments and clear selection
                loadOutputSegments(context)
                _selectedFiles.value = emptyList()
            } catch (e: Exception) {
                Log.e(TAG, "Error trimming file: ${file.name}", e)
                _batchState.value = BatchState.Failed("裁剪失敗: ${e.message}")
            }
        }
    }

    private class TrackInfo(
        val index: Int,
        val format: MediaFormat,
        val isVideo: Boolean
    )
}
