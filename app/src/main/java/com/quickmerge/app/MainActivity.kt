package com.quickmerge.app

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.quickmerge.app.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: VideoAdapter
    private val selectedVideos = mutableListOf<VideoItem>()
    private val executor = Executors.newSingleThreadExecutor()
    private var lastOutputUri: Uri? = null
    private var autoOpenedPicker = false

    private val pickVideosLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            selectedVideos.add(readVideoMeta(uri))
        }
        refreshUI()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = VideoAdapter(
            onMoveUp = { idx ->
                if (idx > 0) {
                    val tmp = selectedVideos[idx - 1]
                    selectedVideos[idx - 1] = selectedVideos[idx]
                    selectedVideos[idx] = tmp
                    refreshUI()
                }
            },
            onMoveDown = { idx ->
                if (idx in 0 until selectedVideos.size - 1) {
                    val tmp = selectedVideos[idx + 1]
                    selectedVideos[idx + 1] = selectedVideos[idx]
                    selectedVideos[idx] = tmp
                    refreshUI()
                }
            },
            onRemove = { idx ->
                if (idx in selectedVideos.indices) {
                    selectedVideos.removeAt(idx)
                    refreshUI()
                }
            }
        )

        binding.rvVideos.layoutManager = LinearLayoutManager(this)
        binding.rvVideos.adapter = adapter

        binding.btnPickVideos.setOnClickListener {
            pickVideosLauncher.launch(arrayOf("video/*"))
        }

        binding.btnClearAll.setOnClickListener {
            selectedVideos.clear()
            binding.layoutResult.visibility = View.GONE
            refreshUI()
        }

        binding.btnMergeNow.setOnClickListener { startMerge() }

        binding.btnPlayOutput.setOnClickListener {
            val uri = lastOutputUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Play Merged Video"))
        }

        binding.btnShareOutput.setOnClickListener {
            val uri = lastOutputUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share Merged Video"))
        }

        refreshUI()

        // Open file picker immediately on launch so user can select videos right away
        if (!autoOpenedPicker && selectedVideos.isEmpty()) {
            autoOpenedPicker = true
            pickVideosLauncher.launch(arrayOf("video/*"))
        }
    }

    private fun readVideoMeta(uri: Uri): VideoItem {
        var name = "video.mp4"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }

        var durationMs = 0L
        var resolution = "Video"
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(this, uri)
            durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (!w.isNullOrBlank() && !h.isNullOrBlank()) {
                resolution = "${w}×${h}"
            }
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        return VideoItem(uri, name, size, durationMs, resolution)
    }

    private fun getAvailableStorageBytes(): Long {
        val stat = StatFs(Environment.getDataDirectory().path)
        return stat.availableBytes
    }

    private fun refreshUI() {
        adapter.submitList(selectedVideos)
        val totalBytes = selectedVideos.sumOf { it.sizeBytes }
        val freeBytes = getAvailableStorageBytes()

        if (selectedVideos.isEmpty()) {
            binding.tvStorageInfo.text =
                "Select 2 or more videos • Free space: ${VideoAdapter.formatBytes(freeBytes)}"
            binding.tvModeBadge.text =
                "⚡ Direct stream-copy: no temp files, only 1× output space needed"
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.btnMergeNow.isEnabled = false
            return
        }

        binding.tvStorageInfo.text =
            "${selectedVideos.size} videos • Output ~${VideoAdapter.formatBytes(totalBytes)} • Free: ${VideoAdapter.formatBytes(freeBytes)}"

        val hasEnoughSpace = freeBytes >= totalBytes + 5_000_000L
        if (!hasEnoughSpace) {
            binding.tvModeBadge.text =
                "⚠️ Not enough free space! Need ${VideoAdapter.formatBytes(totalBytes + 5_000_000L)}, have ${VideoAdapter.formatBytes(freeBytes)}"
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.danger))
            binding.btnMergeNow.isEnabled = false
            return
        }

        binding.btnMergeNow.isEnabled = selectedVideos.size >= 2
        if (selectedVideos.size < 2) {
            binding.tvModeBadge.text = "Select at least 1 more video to combine"
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.gold))
            return
        }

        val fastCompatible = FastVideoMerger.canStreamCopy(this, selectedVideos.map { it.uri })
        if (fastCompatible) {
            binding.tvModeBadge.text =
                "⚡ Fast Stream-Copy Ready: 0 temp files, finishes in seconds!"
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvModeBadge.text =
                "🔄 Mixed resolutions/codecs: will auto-merge via hardware encoder"
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.gold))
        }
    }

    private fun startMerge() {
        if (selectedVideos.size < 2) return
        val itemsSnapshot = selectedVideos.toList()

        binding.btnMergeNow.isEnabled = false
        binding.btnPickVideos.isEnabled = false
        binding.btnClearAll.isEnabled = false
        binding.layoutResult.visibility = View.GONE
        binding.layoutProgress.visibility = View.VISIBLE
        binding.progressMerge.progress = 0
        binding.tvProgressStatus.text = "Starting..."

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QuickMerge::MergeLock")
        wakeLock.acquire(30 * 60 * 1000L)

        executor.execute {
            try {
                val result = FastVideoMerger.merge(this, itemsSnapshot) { pct, msg ->
                    runOnUiThread {
                        binding.progressMerge.progress = pct
                        binding.tvProgressStatus.text = msg
                    }
                }
                runOnUiThread {
                    lastOutputUri = result.outputUri
                    binding.layoutProgress.visibility = View.GONE
                    binding.layoutResult.visibility = View.VISIBLE
                    val secs = String.format("%.1fs", result.elapsedMs / 1000.0)
                    val mode = if (result.usedFastRemux) "Fast Remux (0 temp)" else "Hardware Merge"
                    binding.tvResultInfo.text =
                        "✅ Combined in $secs ($mode)\nSaved: ${result.displayPath}"
                    binding.btnPickVideos.isEnabled = true
                    binding.btnClearAll.isEnabled = true
                    refreshUI()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    binding.layoutProgress.visibility = View.GONE
                    Toast.makeText(
                        this,
                        "Merge failed: ${e.message ?: "Unknown error"}",
                        Toast.LENGTH_LONG
                    ).show()
                    binding.btnPickVideos.isEnabled = true
                    binding.btnClearAll.isEnabled = true
                    refreshUI()
                }
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }
}
