package com.quickmerge.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.atomic.AtomicReference

object FastVideoMerger {

    data class MergeResult(
        val outputUri: Uri,
        val displayPath: String,
        val elapsedMs: Long,
        val usedFastRemux: Boolean
    )

    private data class TrackSignature(
        val videoMime: String?,
        val width: Int,
        val height: Int,
        val audioMime: String?,
        val sampleRate: Int,
        val channelCount: Int
    )

    fun canStreamCopy(context: Context, uris: List<Uri>): Boolean {
        if (uris.size < 2) return false
        val firstSig = readSignature(context, uris.first()) ?: return false
        if (firstSig.videoMime == null) return false
        for (i in 1 until uris.size) {
            val sig = readSignature(context, uris[i]) ?: return false
            if (sig != firstSig) return false
        }
        return true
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
                } else if (mime.startsWith("audio/") && aMime == null) {
                    aMime = mime
                    sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                }
            }
            TrackSignature(vMime, w, h, aMime, sr, ch)
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    fun merge(
        context: Context,
        items: List<VideoItem>,
        onProgress: (percent: Int, status: String) -> Unit
    ): MergeResult {
        val startMs = System.currentTimeMillis()
        val uris = items.map { it.uri }
        val totalBytes = items.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        val fileName = "Merged_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"

        if (canStreamCopy(context, uris)) {
            onProgress(1, "⚡ Fast Stream-Copy (0 temp files)...")
            val uri = mergeWithStreamCopy(context, items, totalBytes, fileName, onProgress)
            return MergeResult(
                outputUri = uri,
                displayPath = "Movies/QuickMerge/$fileName",
                elapsedMs = System.currentTimeMillis() - startMs,
                usedFastRemux = true
            )
        }

        // Mixed resolutions/codecs: use hardware-accelerated Media3 Transformer directly to a single output file
        onProgress(1, "🔄 Mixed formats detected — hardware-merging to single file...")
        val uri = mergeWithMedia3(context, uris, fileName, onProgress)
        return MergeResult(
            outputUri = uri,
            displayPath = "Movies/QuickMerge/$fileName",
            elapsedMs = System.currentTimeMillis() - startMs,
            usedFastRemux = false
        )
    }

    private fun mergeWithStreamCopy(
        context: Context,
        items: List<VideoItem>,
        totalBytes: Long,
        fileName: String,
        onProgress: (Int, String) -> Unit
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/QuickMerge")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val outputUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create output file in Movies/QuickMerge")

        var muxer: MediaMuxer? = null
        try {
            val pfd = resolver.openFileDescriptor(outputUri, "rw")
                ?: throw IllegalStateException("Could not open output file descriptor")

            pfd.use { outFd ->
                muxer = MediaMuxer(outFd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

                var outVideoTrack = -1
                var outAudioTrack = -1
                var muxerStarted = false

                // Single 2 MB reusable direct buffer in RAM — ZERO disk temp files
                val buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()

                var globalVideoOffsetUs = 0L
                var globalAudioOffsetUs = 0L
                var processedBytes = 0L

                for ((index, item) in items.withIndex()) {
                    val extractor = MediaExtractor()
                    try {
                        resolver.openFileDescriptor(item.uri, "r")?.use { inFd ->
                            extractor.setDataSource(inFd.fileDescriptor)
                        } ?: throw IllegalStateException("Cannot read ${item.name}")

                        var inVideoTrack = -1
                        var inAudioTrack = -1

                        for (t in 0 until extractor.trackCount) {
                            val fmt = extractor.getTrackFormat(t)
                            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                            if (mime.startsWith("video/") && inVideoTrack == -1) {
                                inVideoTrack = t
                                if (outVideoTrack == -1) {
                                    outVideoTrack = muxer!!.addTrack(fmt)
                                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                                        muxer!!.setOrientationHint(fmt.getInteger(MediaFormat.KEY_ROTATION))
                                    }
                                }
                            } else if (mime.startsWith("audio/") && inAudioTrack == -1) {
                                inAudioTrack = t
                                if (outAudioTrack == -1) {
                                    outAudioTrack = muxer!!.addTrack(fmt)
                                }
                            }
                        }

                        if (!muxerStarted) {
                            muxer!!.start()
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
                            val trackIdx = extractor.sampleTrackIndex
                            if (trackIdx < 0) break

                            buffer.clear()
                            val sampleSize = extractor.readSampleData(buffer, 0)
                            if (sampleSize < 0) break

                            val sampleTime = extractor.sampleTime
                            val flags = extractor.sampleFlags

                            if (trackIdx == inVideoTrack && outVideoTrack != -1) {
                                if (firstVideoPtsUs < 0) firstVideoPtsUs = sampleTime
                                val relPts = (sampleTime - firstVideoPtsUs).coerceAtLeast(0L)
                                if (relPts > maxVideoPtsUs) {
                                    lastVideoFrameDeltaUs = (relPts - maxVideoPtsUs).coerceIn(8_000L, 100_000L)
                                    maxVideoPtsUs = relPts
                                }
                                bufferInfo.set(0, sampleSize, globalVideoOffsetUs + relPts, flags)
                                muxer!!.writeSampleData(outVideoTrack, buffer, bufferInfo)
                            } else if (trackIdx == inAudioTrack && outAudioTrack != -1) {
                                if (firstAudioPtsUs < 0) firstAudioPtsUs = sampleTime
                                val relPts = (sampleTime - firstAudioPtsUs).coerceAtLeast(0L)
                                if (relPts > maxAudioPtsUs) {
                                    lastAudioFrameDeltaUs = (relPts - maxAudioPtsUs).coerceIn(5_000L, 100_000L)
                                    maxAudioPtsUs = relPts
                                }
                                bufferInfo.set(0, sampleSize, globalAudioOffsetUs + relPts, flags)
                                muxer!!.writeSampleData(outAudioTrack, buffer, bufferInfo)
                            }

                            processedBytes += sampleSize
                            val pct = ((processedBytes * 98) / totalBytes).toInt().coerceIn(1, 98)
                            if (processedBytes % (4 * 1024 * 1024) < sampleSize) {
                                onProgress(
                                    pct,
                                    "⚡ Combining clip ${index + 1}/${items.size} (${VideoAdapter.formatBytes(processedBytes)} / ${VideoAdapter.formatBytes(totalBytes)})"
                                )
                            }

                            extractor.advance()
                        }

                        globalVideoOffsetUs += maxVideoPtsUs + lastVideoFrameDeltaUs
                        globalAudioOffsetUs += maxAudioPtsUs + lastAudioFrameDeltaUs
                        // Keep A/V aligned at clip boundary if one track is slightly longer
                        val syncOffset = maxOf(globalVideoOffsetUs, globalAudioOffsetUs)
                        globalVideoOffsetUs = syncOffset
                        globalAudioOffsetUs = syncOffset
                    } finally {
                        extractor.release()
                    }
                }

                if (muxerStarted) {
                    muxer?.stop()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(outputUri, done, null, null)
            }
            onProgress(100, "Done!")
            return outputUri
        } catch (t: Throwable) {
            try {
                resolver.delete(outputUri, null, null)
            } catch (_: Exception) {}
            throw t
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {}
        }
    }

    private fun mergeWithMedia3(
        context: Context,
        uris: List<Uri>,
        fileName: String,
        onProgress: (Int, String) -> Unit
    ): Uri {
        val outDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir,
            "QuickMerge"
        ).apply { mkdirs() }
        val outFile = File(outDir, fileName)

        val latch = CountDownLatch(1)
        val errRef = AtomicReference<Throwable?>(null)
        val mainHandler = Handler(Looper.getMainLooper())
        val progressHolder = ProgressHolder()
        var transformer: Transformer? = null

        mainHandler.post {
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
                    val state = t.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progressHolder.progress.coerceIn(1, 99), "🔄 Hardware-merging (${progressHolder.progress}%)...")
                    }
                    mainHandler.postDelayed(this, 400L)
                }
            }
            mainHandler.postDelayed(poller, 400L)
        }

        latch.await()
        errRef.get()?.let {
            outFile.delete()
            throw it
        }

        // Move into MediaStore Movies/QuickMerge without leaving a duplicate copy
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/QuickMerge")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val mediaUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return Uri.fromFile(outFile)

        return try {
            resolver.openOutputStream(mediaUri)?.use { out ->
                outFile.inputStream().use { inp -> inp.copyTo(out) }
            }
            outFile.delete()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(mediaUri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            }
            onProgress(100, "Done!")
            mediaUri
        } catch (_: Exception) {
            Uri.fromFile(outFile)
        }
    }
}
