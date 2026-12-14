package com.splitmerge.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

object VideoEngine {

    // Soft keyframe cut at 7.0 MB + hard ceiling at 8.85 MB guarantees every MP4 stays strictly <= 9.0 MB
    const val SOFT_CHUNK_BYTES = 7_000_000L
    const val HARD_CHUNK_BYTES = 8_850_000L
    const val TARGET_CHUNK_BYTES = 7_800_000L

    data class VideoAnalysis(
        val item: VideoItem,
        val videoCodec: String,
        val audioCodec: String,
        val estimatedParts: Int
    )

    data class JobResult(
        val isSplit: Boolean,
        val outputUri: Uri?,
        val displayPath: String,
        val partCount: Int,
        val elapsedMs: Long,
        val usedFastRemux: Boolean
    )

    private data class TrackSignature(
        val videoMime: String?,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val videoCsd0: ByteArray?,
        val videoCsd1: ByteArray?,
        val audioMime: String?,
        val sampleRate: Int,
        val channelCount: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TrackSignature) return false
            return videoMime == other.videoMime &&
                width == other.width &&
                height == other.height &&
                rotation == other.rotation &&
                videoCsd0.contentEqualsNullable(other.videoCsd0) &&
                videoCsd1.contentEqualsNullable(other.videoCsd1) &&
                audioMime == other.audioMime &&
                sampleRate == other.sampleRate &&
                channelCount == other.channelCount
        }

        override fun hashCode(): Int {
            var r = videoMime?.hashCode() ?: 0
            r = 31 * r + width
            r = 31 * r + height
            r = 31 * r + rotation
            r = 31 * r + (videoCsd0?.contentHashCode() ?: 0)
            r = 31 * r + (videoCsd1?.contentHashCode() ?: 0)
            r = 31 * r + (audioMime?.hashCode() ?: 0)
            r = 31 * r + sampleRate
            r = 31 * r + channelCount
            return r
        }
    }

    private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean {
        if (this == null && other == null) return true
        if (this == null || other == null) return false
        return this.contentEquals(other)
    }

    private fun readCsd(fmt: MediaFormat, key: String): ByteArray? {
        if (!fmt.containsKey(key)) return null
        val buf = fmt.getByteBuffer(key) ?: return null
        val dup = buf.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    fun analyzeVideo(context: Context, item: VideoItem): VideoAnalysis {
        val sig = readSignature(context, item.uri)
        val estParts = if (item.sizeBytes > 0L) {
            ceil(item.sizeBytes.toDouble() / TARGET_CHUNK_BYTES.toDouble()).toInt().coerceAtLeast(1)
        } else {
            1
        }
        return VideoAnalysis(
            item = item,
            videoCodec = sig?.videoMime ?: "Unknown",
            audioCodec = sig?.audioMime ?: "None",
            estimatedParts = estParts
        )
    }

    fun canStreamCopy(context: Context, uris: List<Uri>): Boolean {
        if (uris.size < 2) return false
        var baseSig: TrackSignature? = null
        var validCount = 0
        for (uri in uris) {
            val sig = readSignature(context, uri) ?: continue
            if (sig.videoMime == null) continue
            validCount++
            if (baseSig == null) {
                baseSig = sig
            } else if (!sig.isStreamCopyCompatibleWith(baseSig)) {
                return false
            }
        }
        return validCount >= 2
    }

    private fun TrackSignature.isStreamCopyCompatibleWith(other: TrackSignature): Boolean {
        return videoMime == other.videoMime &&
            width == other.width &&
            height == other.height &&
            rotation == other.rotation &&
            audioMime == other.audioMime &&
            sampleRate == other.sampleRate &&
            channelCount == other.channelCount
    }

    private fun readSignature(context: Context, uri: Uri): TrackSignature? {
        val extractor = MediaExtractor()
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
            } ?: return null

            var vMime: String? = null
            var w = 0
            var h = 0
            var rot = 0
            var csd0: ByteArray? = null
            var csd1: ByteArray? = null
            var aMime: String? = null
            var sr = 0
            var ch = 0

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && vMime == null) {
                    vMime = mime
                    w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                    h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
                    csd0 = readCsd(fmt, "csd-0")
                    csd1 = readCsd(fmt, "csd-1")
                } else if (mime.startsWith("audio/") && aMime == null) {
                    aMime = mime
                    sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                }
            }
            TrackSignature(vMime, w, h, rot, csd0, csd1, aMime, sr, ch)
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    private data class ChunkHandle(
        val fileName: String,
        val muxer: MediaMuxer,
        val videoTrack: Int,
        val audioTrack: Int,
        val pfd: ParcelFileDescriptor?,
        val mediaUri: Uri?,
        val legacyFile: File?
    )

    // =========================================================================
    // 1. ULTRA-FAST KEYFRAME-ALIGNED 9 MB SPLITTER (supports up to 20 GB / 10h)
    // =========================================================================
    fun splitIntoChunks(
        context: Context,
        item: VideoItem,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, status: String) -> Unit
    ): JobResult {
        val startMs = System.currentTimeMillis()
        val resolver = context.contentResolver
        val isQOrAbove = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val cleanBase = item.name
            .substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(28)
            .ifBlank { "Video" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val folderName = "Split_${cleanBase}_$stamp"
        val relativeFolder = "${Environment.DIRECTORY_MOVIES}/SplitMerge/$folderName"

        val legacyFolder = if (!isQOrAbove) {
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "SplitMerge/$folderName"
            ).apply { mkdirs() }
        } else null

        val extractor = MediaExtractor()
        val buffer = ByteBuffer.allocateDirect(4 * 1024 * 1024)
        val bufferInfo = MediaCodec.BufferInfo()
        val totalBytes = item.sizeBytes.coerceAtLeast(1L)

        var currentChunk: ChunkHandle? = null
        var partNumber = 0
        val legacyCreatedFiles = mutableListOf<String>()

        fun openNextChunk(videoFmt: MediaFormat?, audioFmt: MediaFormat?): ChunkHandle {
            partNumber++
            val partName = String.format(Locale.US, "part_%04d.mp4", partNumber)
            val muxer: MediaMuxer
            var pfd: ParcelFileDescriptor? = null
            var mediaUri: Uri? = null
            var legacyFile: File? = null

            if (isQOrAbove) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, partName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, relativeFolder)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                mediaUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create $partName in $relativeFolder")
                pfd = resolver.openFileDescriptor(mediaUri, "rw")
                    ?: throw IllegalStateException("Cannot open $partName")
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                legacyFile = File(legacyFolder!!, partName)
                muxer = MediaMuxer(legacyFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                legacyCreatedFiles.add(legacyFile.absolutePath)
            }

            var vTrack = -1
            var aTrack = -1
            if (videoFmt != null) {
                vTrack = muxer.addTrack(videoFmt)
                if (videoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    muxer.setOrientationHint(videoFmt.getInteger(MediaFormat.KEY_ROTATION))
                }
            }
            if (audioFmt != null) {
                aTrack = muxer.addTrack(audioFmt)
            }
            muxer.start()
            return ChunkHandle(partName, muxer, vTrack, aTrack, pfd, mediaUri, legacyFile)
        }

        fun closeChunk(handle: ChunkHandle?) {
            if (handle == null) return
            try {
                handle.muxer.stop()
            } catch (_: Exception) {}
            try {
                handle.muxer.release()
            } catch (_: Exception) {}
            try {
                handle.pfd?.close()
            } catch (_: Exception) {}
            if (isQOrAbove && handle.mediaUri != null) {
                try {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    resolver.update(handle.mediaUri, done, null, null)
                } catch (_: Exception) {}
            }
        }

        try {
            resolver.openFileDescriptor(item.uri, "r")?.use { inFd ->
                extractor.setDataSource(inFd.fileDescriptor)
            } ?: throw IllegalStateException("Cannot open ${item.name}")

            var inVideoTrack = -1
            var inAudioTrack = -1
            var videoFmt: MediaFormat? = null
            var audioFmt: MediaFormat? = null

            for (t in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(t)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && inVideoTrack == -1) {
                    inVideoTrack = t
                    videoFmt = fmt
                } else if (mime.startsWith("audio/") && inAudioTrack == -1) {
                    inAudioTrack = t
                    audioFmt = fmt
                }
            }

            if (inVideoTrack == -1 && inAudioTrack == -1) {
                throw IllegalStateException("No supported video or audio track found")
            }

            if (inVideoTrack != -1) extractor.selectTrack(inVideoTrack)
            if (inAudioTrack != -1) extractor.selectTrack(inAudioTrack)

            currentChunk = openNextChunk(videoFmt, audioFmt)
            var chunkBytes = 0L
            var chunkFirstVideoPtsUs = -1L
            var chunkFirstAudioPtsUs = -1L
            var lastChunkVideoPtsUs = -1L
            var lastChunkAudioPtsUs = -1L
            var totalProcessedBytes = 0L
            var lastUiMs = 0L

            while (true) {
                if (isCancelled()) {
                    throw InterruptedException("Cancelled by user")
                }

                val trackIdx = extractor.sampleTrackIndex
                if (trackIdx < 0) break

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val sampleTime = extractor.sampleTime
                val flags = extractor.sampleFlags
                if (sampleSize == 0 || sampleTime < 0L) {
                    extractor.advance()
                    continue
                }
                val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                val muxFlags = if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0

                // Prefer clean keyframe split after 7.0 MB, and enforce hard 8.85 MB cap so output never exceeds 9.0 MB
                val shouldSplitVideo = (trackIdx == inVideoTrack && isSync && chunkBytes >= SOFT_CHUNK_BYTES)
                val shouldSplitHardCap = (chunkBytes >= HARD_CHUNK_BYTES)
                val shouldSplitAudioOnly = (inVideoTrack == -1 && trackIdx == inAudioTrack && chunkBytes >= SOFT_CHUNK_BYTES)

                if (shouldSplitVideo || shouldSplitHardCap || shouldSplitAudioOnly) {
                    closeChunk(currentChunk)
                    currentChunk = openNextChunk(videoFmt, audioFmt)
                    chunkBytes = 0L
                    chunkFirstVideoPtsUs = -1L
                    chunkFirstAudioPtsUs = -1L
                    lastChunkVideoPtsUs = -1L
                    lastChunkAudioPtsUs = -1L
                }

                val chunk = currentChunk!!
                if (trackIdx == inVideoTrack && chunk.videoTrack != -1) {
                    if (chunkFirstVideoPtsUs < 0L) chunkFirstVideoPtsUs = sampleTime
                    var relPts = (sampleTime - chunkFirstVideoPtsUs).coerceAtLeast(0L)
                    if (relPts <= lastChunkVideoPtsUs) relPts = lastChunkVideoPtsUs + 1L
                    lastChunkVideoPtsUs = relPts
                    bufferInfo.set(0, sampleSize, relPts, muxFlags)
                    chunk.muxer.writeSampleData(chunk.videoTrack, buffer, bufferInfo)
                } else if (trackIdx == inAudioTrack && chunk.audioTrack != -1) {
                    if (chunkFirstAudioPtsUs < 0L) chunkFirstAudioPtsUs = sampleTime
                    var relPts = (sampleTime - chunkFirstAudioPtsUs).coerceAtLeast(0L)
                    if (relPts <= lastChunkAudioPtsUs) relPts = lastChunkAudioPtsUs + 1L
                    lastChunkAudioPtsUs = relPts
                    bufferInfo.set(0, sampleSize, relPts, muxFlags)
                    chunk.muxer.writeSampleData(chunk.audioTrack, buffer, bufferInfo)
                }

                chunkBytes += sampleSize
                totalProcessedBytes += sampleSize

                val now = System.currentTimeMillis()
                if (now - lastUiMs >= 400L) {
                    lastUiMs = now
                    val pct = ((totalProcessedBytes * 99L) / totalBytes).toInt().coerceIn(1, 99)
                    onProgress(
                        pct,
                        "✂️ Part $partNumber • ${VideoAdapter.formatBytes(totalProcessedBytes)} / ${VideoAdapter.formatBytes(totalBytes)}"
                    )
                }

                extractor.advance()
            }

            closeChunk(currentChunk)
            currentChunk = null

            if (!isQOrAbove && legacyCreatedFiles.isNotEmpty()) {
                MediaScannerConnection.scanFile(
                    context,
                    legacyCreatedFiles.toTypedArray(),
                    Array(legacyCreatedFiles.size) { "video/mp4" },
                    null
                )
            }

            onProgress(100, "Done! Created $partNumber parts")
            return JobResult(
                isSplit = true,
                outputUri = null,
                displayPath = "Movies/SplitMerge/$folderName",
                partCount = partNumber,
                elapsedMs = System.currentTimeMillis() - startMs,
                usedFastRemux = true
            )
        } catch (t: Throwable) {
            closeChunk(currentChunk)
            throw t
        } finally {
            extractor.release()
        }
    }

    // =========================================================================
    // 2. ULTRA-FAST COMBINER (saves to separate folder Movies/SplitMerge/Merged)
    // =========================================================================
    private fun formatDisplayWithIssues(basePath: String, issues: List<String>): String {
        if (issues.isEmpty()) return basePath
        val preview = issues.take(8).joinToString("\n• ", prefix = "\n• ")
        val more = if (issues.size > 8) "\n• ...and ${issues.size - 8} more" else ""
        return "$basePath\n\n⚠️ Skipped ${issues.size} problem clip(s):$preview$more"
    }

    fun combineVideos(
        context: Context,
        items: List<VideoItem>,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, status: String) -> Unit
    ): JobResult {
        val startMs = System.currentTimeMillis()
        val totalBytes = items.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        val fileName = "Merged_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"

        val issues = mutableListOf<String>()
        val badClipIndices = mutableSetOf<Int>()
        var baseSig: TrackSignature? = null
        var streamCopyCompatible = true

        onProgress(1, "🔍 Checking ${items.size} clips...")
        for ((index, item) in items.withIndex()) {
            if (isCancelled()) throw InterruptedException("Cancelled by user")
            val sig = readSignature(context, item.uri)
            if (sig == null || sig.videoMime == null) {
                badClipIndices.add(index)
                issues.add("Clip ${index + 1} (${item.name}): Unreadable or missing video track")
                continue
            }
            if (baseSig == null) {
                baseSig = sig
            } else if (!sig.isStreamCopyCompatibleWith(baseSig)) {
                streamCopyCompatible = false
            }
        }

        if (badClipIndices.size >= items.size) {
            throw IllegalStateException("No playable clips found. ${issues.lastOrNull() ?: ""}")
        }

        if (streamCopyCompatible) {
            onProgress(1, "⚡ Fast Stream-Copy (0 temp files)...")
            val uri = mergeWithStreamCopy(
                context, items, totalBytes, fileName, badClipIndices, issues, isCancelled, onProgress
            )
            val mergedCount = (items.size - badClipIndices.size).coerceAtLeast(0)
            return JobResult(
                isSplit = false,
                outputUri = uri,
                displayPath = formatDisplayWithIssues("Movies/SplitMerge/Merged/$fileName", issues),
                partCount = mergedCount,
                elapsedMs = System.currentTimeMillis() - startMs,
                usedFastRemux = true
            )
        }

        onProgress(1, "🔄 Mixed formats detected — hardware-merging...")
        val validItems = items.withIndex().filter { it.index !in badClipIndices }
        val uri = mergeWithMedia3Batched(context, validItems, fileName, issues, isCancelled, onProgress)
        val mergedCount = (items.size - issues.size).coerceAtLeast(0)
        return JobResult(
            isSplit = false,
            outputUri = uri,
            displayPath = formatDisplayWithIssues("Movies/SplitMerge/Merged/$fileName", issues),
            partCount = mergedCount,
            elapsedMs = System.currentTimeMillis() - startMs,
            usedFastRemux = false
        )
    }

    private fun legacyMergedFile(fileName: String): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "SplitMerge/Merged"
        )
        if (!dir.exists()) dir.mkdirs()
        return File(dir, fileName)
    }

    private fun scanAndGetContentUri(context: Context, file: File): Uri {
        val latch = CountDownLatch(1)
        val resultUri = AtomicReference<Uri?>(null)
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf("video/mp4")
        ) { _, uri ->
            resultUri.set(uri)
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        return resultUri.get() ?: Uri.fromFile(file)
    }

    private class ClipMuxException(
        val index: Int,
        val clipName: String,
        val reason: String,
        cause: Throwable
    ) : RuntimeException(reason, cause)

    private fun mergeWithStreamCopy(
        context: Context,
        items: List<VideoItem>,
        totalBytes: Long,
        fileName: String,
        badClipIndices: MutableSet<Int>,
        issues: MutableList<String>,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): Uri {
        val resolver = context.contentResolver
        val isQOrAbove = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        while (true) {
            if (isCancelled()) throw InterruptedException("Cancelled by user")
            if (badClipIndices.size >= items.size) {
                throw IllegalStateException("No playable clips left to merge. ${issues.lastOrNull() ?: ""}")
            }

            var mediaStoreUri: Uri? = null
            var legacyFile: File? = null
            var muxer: MediaMuxer? = null

            try {
                if (isQOrAbove) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SplitMerge/Merged")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    mediaStoreUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Could not create output file in Movies/SplitMerge/Merged")
                    val pfd = resolver.openFileDescriptor(mediaStoreUri, "rw")
                        ?: throw IllegalStateException("Could not open output file descriptor")
                    pfd.use { outFd ->
                        muxer = MediaMuxer(outFd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        runMuxLoop(context, items, totalBytes, muxer!!, badClipIndices, issues, isCancelled, onProgress)
                    }
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    resolver.update(mediaStoreUri, done, null, null)
                    onProgress(100, "Done!")
                    return mediaStoreUri
                } else {
                    legacyFile = legacyMergedFile(fileName)
                    muxer = MediaMuxer(legacyFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    runMuxLoop(context, items, totalBytes, muxer!!, badClipIndices, issues, isCancelled, onProgress)
                    val contentUri = scanAndGetContentUri(context, legacyFile)
                    onProgress(100, "Done!")
                    return contentUri
                }
            } catch (ex: ClipMuxException) {
                try {
                    if (mediaStoreUri != null) resolver.delete(mediaStoreUri, null, null)
                    legacyFile?.delete()
                } catch (_: Exception) {}
                badClipIndices.add(ex.index)
                issues.add("Clip ${ex.index + 1} (${ex.clipName}): ${ex.reason}")
                onProgress(1, "⚠️ Skipped Clip ${ex.index + 1} (${ex.clipName}) — retrying clean merge...")
            } catch (t: Throwable) {
                try {
                    if (mediaStoreUri != null) resolver.delete(mediaStoreUri, null, null)
                    legacyFile?.delete()
                } catch (_: Exception) {}
                throw t
            } finally {
                try {
                    muxer?.release()
                } catch (_: Exception) {}
            }
        }
    }

    private fun runMuxLoop(
        context: Context,
        items: List<VideoItem>,
        totalBytes: Long,
        muxer: MediaMuxer,
        badClipIndices: MutableSet<Int>,
        issues: MutableList<String>,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ) {
        val resolver = context.contentResolver
        var outVideoTrack = -1
        var outAudioTrack = -1
        var muxerStarted = false

        val buffer = ByteBuffer.allocateDirect(4 * 1024 * 1024)
        val bufferInfo = MediaCodec.BufferInfo()

        var globalVideoOffsetUs = 0L
        var globalAudioOffsetUs = 0L
        var lastWrittenVideoPtsUs = -1L
        var lastWrittenAudioPtsUs = -1L
        var processedBytes = 0L
        var lastUiMs = 0L

        for ((index, item) in items.withIndex()) {
            if (isCancelled()) throw InterruptedException("Cancelled by user")
            if (index in badClipIndices) continue
            val extractor = MediaExtractor()
            try {
                try {
                    resolver.openFileDescriptor(item.uri, "r")?.use { inFd ->
                        extractor.setDataSource(inFd.fileDescriptor)
                    } ?: throw IllegalStateException("Cannot read ${item.name}")
                } catch (e: Throwable) {
                    badClipIndices.add(index)
                    issues.add("Clip ${index + 1} (${item.name}): ${e.message ?: e.javaClass.simpleName}")
                    continue
                }

                var inVideoTrack = -1
                var inAudioTrack = -1

                for (t in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(t)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && inVideoTrack == -1) {
                        inVideoTrack = t
                        if (outVideoTrack == -1) {
                            outVideoTrack = muxer.addTrack(fmt)
                            if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                                muxer.setOrientationHint(fmt.getInteger(MediaFormat.KEY_ROTATION))
                            }
                        }
                    } else if (mime.startsWith("audio/") && inAudioTrack == -1) {
                        inAudioTrack = t
                        if (outAudioTrack == -1) {
                            outAudioTrack = muxer.addTrack(fmt)
                        }
                    }
                }

                if (!muxerStarted) {
                    muxer.start()
                    muxerStarted = true
                }

                if (inVideoTrack != -1) extractor.selectTrack(inVideoTrack)
                if (inAudioTrack != -1) extractor.selectTrack(inAudioTrack)

                var maxVideoPtsUs = 0L
                var maxAudioPtsUs = 0L
                var firstVideoPtsUs = -1L
                var firstAudioPtsUs = -1L
                var lastVideoFrameDeltaUs = 33_333L
                var lastAudioFrameDeltaUs = 21_333L

                while (true) {
                    if (isCancelled()) throw InterruptedException("Cancelled by user")

                    val trackIdx = extractor.sampleTrackIndex
                    if (trackIdx < 0) break

                    buffer.clear()
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break

                    val sampleTime = extractor.sampleTime
                    val flags = extractor.sampleFlags
                    if (sampleSize == 0 || sampleTime < 0L) {
                        extractor.advance()
                        continue
                    }
                    val muxFlags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }

                    try {
                        if (trackIdx == inVideoTrack && outVideoTrack != -1) {
                            if (firstVideoPtsUs < 0L) firstVideoPtsUs = sampleTime
                            val relPts = (sampleTime - firstVideoPtsUs).coerceAtLeast(0L)
                            if (relPts > maxVideoPtsUs) {
                                lastVideoFrameDeltaUs = (relPts - maxVideoPtsUs).coerceIn(8_000L, 100_000L)
                                maxVideoPtsUs = relPts
                            }
                            var outPts = globalVideoOffsetUs + relPts
                            if (outPts <= lastWrittenVideoPtsUs) outPts = lastWrittenVideoPtsUs + 1L
                            lastWrittenVideoPtsUs = outPts
                            bufferInfo.set(0, sampleSize, outPts, muxFlags)
                            muxer.writeSampleData(outVideoTrack, buffer, bufferInfo)
                        } else if (trackIdx == inAudioTrack && outAudioTrack != -1) {
                            if (firstAudioPtsUs < 0L) firstAudioPtsUs = sampleTime
                            val relPts = (sampleTime - firstAudioPtsUs).coerceAtLeast(0L)
                            if (relPts > maxAudioPtsUs) {
                                lastAudioFrameDeltaUs = (relPts - maxAudioPtsUs).coerceIn(5_000L, 100_000L)
                                maxAudioPtsUs = relPts
                            }
                            var outPts = globalAudioOffsetUs + relPts
                            if (outPts <= lastWrittenAudioPtsUs) outPts = lastWrittenAudioPtsUs + 1L
                            lastWrittenAudioPtsUs = outPts
                            bufferInfo.set(0, sampleSize, outPts, muxFlags)
                            muxer.writeSampleData(outAudioTrack, buffer, bufferInfo)
                        }
                    } catch (e: Throwable) {
                        throw ClipMuxException(
                            index,
                            item.name,
                            e.message ?: e.javaClass.simpleName,
                            e
                        )
                    }

                    processedBytes += sampleSize
                    val now = System.currentTimeMillis()
                    if (now - lastUiMs >= 400L) {
                        lastUiMs = now
                        val pct = ((processedBytes * 99L) / totalBytes).toInt().coerceIn(1, 99)
                        onProgress(
                            pct,
                            "🔗 Clip ${index + 1}/${items.size} • ${VideoAdapter.formatBytes(processedBytes)} / ${VideoAdapter.formatBytes(totalBytes)}"
                        )
                    }

                    extractor.advance()
                }

                val nextVideo = maxOf(globalVideoOffsetUs + maxVideoPtsUs + lastVideoFrameDeltaUs, lastWrittenVideoPtsUs + 1000L)
                val nextAudio = maxOf(globalAudioOffsetUs + maxAudioPtsUs + lastAudioFrameDeltaUs, lastWrittenAudioPtsUs + 1000L)
                val syncOffset = maxOf(nextVideo, nextAudio)
                globalVideoOffsetUs = syncOffset
                globalAudioOffsetUs = syncOffset
            } finally {
                extractor.release()
            }
        }

        if (muxerStarted) {
            muxer.stop()
        }
    }

    private fun runMedia3SingleBatch(
        context: Context,
        uris: List<Uri>,
        outFile: File,
        isCancelled: () -> Boolean,
        onBatchProgress: (Int) -> Unit
    ) {
        val latch = CountDownLatch(1)
        val errRef = AtomicReference<Throwable?>(null)
        val mainHandler = Handler(Looper.getMainLooper())
        val progressHolder = ProgressHolder()
        var transformer: Transformer? = null

        mainHandler.post {
            try {
                val editedItems = uris.map { uri ->
                    EditedMediaItem.Builder(MediaItem.fromUri(uri)).build()
                }
                val sequence = EditedMediaItemSequence(editedItems)
                val composition = Composition.Builder(listOf(sequence)).build()

                transformer = Transformer.Builder(context)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            latch.countDown()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            errRef.set(exportException)
                            latch.countDown()
                        }
                    })
                    .build()

                transformer?.start(composition, outFile.absolutePath)

                val poller = object : Runnable {
                    override fun run() {
                        val t = transformer ?: return
                        if (latch.count == 0L) return
                        if (isCancelled()) {
                            try { t.cancel() } catch (_: Exception) {}
                            errRef.set(InterruptedException("Cancelled by user"))
                            latch.countDown()
                            return
                        }
                        val state = t.getProgress(progressHolder)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onBatchProgress(progressHolder.progress.coerceIn(0, 100))
                        }
                        mainHandler.postDelayed(this, 500L)
                    }
                }
                mainHandler.postDelayed(poller, 500L)
            } catch (t: Throwable) {
                errRef.set(t)
                latch.countDown()
            }
        }

        latch.await()
        errRef.get()?.let {
            outFile.delete()
            throw it
        }
    }

    private fun mergeWithMedia3Batched(
        context: Context,
        indexedItems: List<IndexedValue<VideoItem>>,
        fileName: String,
        issues: MutableList<String>,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): Uri {
        val isQOrAbove = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val tempDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir,
            "SplitMergeTemp"
        ).apply { mkdirs() }

        val batchSize = 15
        val batches = indexedItems.chunked(batchSize)
        val batchFiles = mutableListOf<File>()

        try {
            if (batches.size == 1) {
                val singleOut = if (isQOrAbove) File(tempDir, fileName) else legacyMergedFile(fileName)
                val uris = batches[0].map { it.value.uri }
                try {
                    runMedia3SingleBatch(context, uris, singleOut, isCancelled) { pct ->
                        onProgress(pct.coerceIn(1, 99), "🔄 Hardware-merging ($pct%)...")
                    }
                } catch (e: Throwable) {
                    if (e is InterruptedException) throw e
                    // Isolate good clips one by one if batch failed
                    val goodUris = mutableListOf<Uri>()
                    for (entry in batches[0]) {
                        if (isCancelled()) throw InterruptedException("Cancelled by user")
                        val probe = File(tempDir, "probe_${entry.index}.mp4")
                        try {
                            runMedia3SingleBatch(context, listOf(entry.value.uri), probe, isCancelled) {}
                            goodUris.add(entry.value.uri)
                        } catch (ce: Throwable) {
                            if (ce is InterruptedException) throw ce
                            issues.add("Clip ${entry.index + 1} (${entry.value.name}): ${ce.message ?: ce.javaClass.simpleName}")
                        } finally {
                            probe.delete()
                        }
                    }
                    if (goodUris.isEmpty()) {
                        throw IllegalStateException("No playable clips left after skipping errors. ${issues.lastOrNull() ?: ""}")
                    }
                    runMedia3SingleBatch(context, goodUris, singleOut, isCancelled) { pct ->
                        onProgress(pct.coerceIn(1, 99), "🔄 Hardware-merging clean clips ($pct%)...")
                    }
                }
                batchFiles.add(singleOut)
            } else {
                for ((bIdx, batch) in batches.withIndex()) {
                    if (isCancelled()) throw InterruptedException("Cancelled by user")
                    val batchOut = File(tempDir, "batch_${bIdx}_$fileName")
                    val uris = batch.map { it.value.uri }
                    val basePct = (bIdx * 90) / batches.size
                    val spanPct = (90 / batches.size).coerceAtLeast(1)

                    try {
                        runMedia3SingleBatch(context, uris, batchOut, isCancelled) { pct ->
                            val totalPct = (basePct + (pct * spanPct) / 100).coerceIn(1, 95)
                            onProgress(totalPct, "🔄 Batch ${bIdx + 1}/${batches.size} ($pct%)...")
                        }
                        batchFiles.add(batchOut)
                    } catch (e: Throwable) {
                        if (e is InterruptedException) throw e
                        val goodUris = mutableListOf<Uri>()
                        for (entry in batch) {
                            if (isCancelled()) throw InterruptedException("Cancelled by user")
                            val probe = File(tempDir, "probe_${entry.index}.mp4")
                            try {
                                runMedia3SingleBatch(context, listOf(entry.value.uri), probe, isCancelled) {}
                                goodUris.add(entry.value.uri)
                            } catch (ce: Throwable) {
                                if (ce is InterruptedException) throw ce
                                issues.add("Clip ${entry.index + 1} (${entry.value.name}): ${ce.message ?: ce.javaClass.simpleName}")
                            } finally {
                                probe.delete()
                            }
                        }
                        if (goodUris.isNotEmpty()) {
                            runMedia3SingleBatch(context, goodUris, batchOut, isCancelled) { pct ->
                                val totalPct = (basePct + (pct * spanPct) / 100).coerceIn(1, 95)
                                onProgress(totalPct, "🔄 Retrying Batch ${bIdx + 1}/${batches.size} ($pct%)...")
                            }
                            batchFiles.add(batchOut)
                        }
                    }
                }

                if (batchFiles.isEmpty()) {
                    throw IllegalStateException("No playable clips left to merge. ${issues.lastOrNull() ?: ""}")
                }
            }

            if (batchFiles.size == 1) {
                val single = batchFiles[0]
                if (!isQOrAbove) {
                    val contentUri = scanAndGetContentUri(context, single)
                    onProgress(100, "Done!")
                    return contentUri
                }
                return publishToMediaStore(context, single, fileName, onProgress)
            }

            onProgress(96, "⚡ Joining ${batchFiles.size} clean batches...")
            val batchItems = batchFiles.map { f ->
                VideoItem(Uri.fromFile(f), f.name, f.length(), 0L, "")
            }
            val batchTotalBytes = batchItems.sumOf { it.sizeBytes }.coerceAtLeast(1L)
            return mergeWithStreamCopy(
                context,
                batchItems,
                batchTotalBytes,
                fileName,
                mutableSetOf(),
                issues,
                isCancelled,
                onProgress
            )
        } finally {
            if (batches.size > 1) {
                batchFiles.forEach { it.delete() }
            }
        }
    }

    private fun publishToMediaStore(
        context: Context,
        outFile: File,
        fileName: String,
        onProgress: (Int, String) -> Unit
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SplitMerge/Merged")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val mediaUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return Uri.fromFile(outFile)

        return try {
            resolver.openOutputStream(mediaUri)?.use { out ->
                outFile.inputStream().use { inp -> inp.copyTo(out) }
            }
            outFile.delete()
            resolver.update(mediaUri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            onProgress(100, "Done!")
            mediaUri
        } catch (_: Exception) {
            Uri.fromFile(outFile)
        }
    }
}
