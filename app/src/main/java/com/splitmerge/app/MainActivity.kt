package com.splitmerge.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import com.splitmerge.app.databinding.ActivityMainBinding
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: VideoAdapter

    private var activeTabSplit = true
    private var splitAnalysis: VideoEngine.VideoAnalysis? = null
    private val combineVideos = mutableListOf<VideoItem>()
    private var lastOutputUri: Uri? = null

    private val pickSplitVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        takeReadPermission(uri)
        val item = readVideoMeta(uri)
        splitAnalysis = VideoEngine.analyzeVideo(this, item)
        refreshSplitterUI()
    }

    private val pickCombineFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        for (uri in uris) {
            takeReadPermission(uri)
            combineVideos.add(readVideoMeta(uri))
        }
        refreshCombinerUI()
    }

    private val pickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri == null) return@registerForActivityResult
        takeReadPermission(treeUri)
        val dir = DocumentFile.fromTreeUri(this, treeUri) ?: return@registerForActivityResult
        val videoFiles = dir.listFiles()
            .filter { f ->
                f.isFile && (
                    (f.type?.startsWith("video/") == true) ||
                        (f.name?.lowercase(Locale.US)?.endsWith(".mp4") == true) ||
                        (f.name?.lowercase(Locale.US)?.endsWith(".mkv") == true) ||
                        (f.name?.lowercase(Locale.US)?.endsWith(".mov") == true)
                    )
            }
            .sortedWith(compareBy { naturalSortKey(it.name ?: "") })

        if (videoFiles.isEmpty()) {
            Toast.makeText(this, "No video files found in that folder", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }

        combineVideos.clear()
        for (vf in videoFiles) {
            val size = vf.length().coerceAtLeast(0L)
            combineVideos.add(
                VideoItem(
                    uri = vf.uri,
                    name = vf.name ?: "part.mp4",
                    sizeBytes = size,
                    durationMs = 0L,
                    resolution = "Folder Clip"
                )
            )
        }
        Toast.makeText(this, "Loaded ${combineVideos.size} clips in order", Toast.LENGTH_SHORT).show()
        refreshCombinerUI()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.WRITE_EXTERNAL_STORAGE] == false) {
            Toast.makeText(
                this,
                "Please allow Storage permission in App Info to save files",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = VideoAdapter(
            onMoveUp = { idx ->
                if (idx > 0) {
                    val tmp = combineVideos[idx - 1]
                    combineVideos[idx - 1] = combineVideos[idx]
                    combineVideos[idx] = tmp
                    refreshCombinerUI()
                }
            },
            onMoveDown = { idx ->
                if (idx in 0 until combineVideos.size - 1) {
                    val tmp = combineVideos[idx + 1]
                    combineVideos[idx + 1] = combineVideos[idx]
                    combineVideos[idx] = tmp
                    refreshCombinerUI()
                }
            },
            onRemove = { idx ->
                if (idx in combineVideos.indices) {
                    combineVideos.removeAt(idx)
                    refreshCombinerUI()
                }
            }
        )

        binding.rvVideos.layoutManager = LinearLayoutManager(this)
        binding.rvVideos.adapter = adapter

        binding.btnTabSplitter.setOnClickListener { switchTab(split = true) }
        binding.btnTabCombiner.setOnClickListener { switchTab(split = false) }

        binding.btnPickSplitVideo.setOnClickListener {
            pickSplitVideoLauncher.launch(arrayOf("video/*"))
        }
        binding.btnSplitNow.setOnClickListener { startSplitJob() }

        binding.btnPickFolder.setOnClickListener {
            pickFolderLauncher.launch(null)
        }
        binding.btnPickCombineFiles.setOnClickListener {
            pickCombineFilesLauncher.launch(arrayOf("video/*"))
        }
        binding.btnClearCombine.setOnClickListener {
            combineVideos.clear()
            SplitMergeService.resetToIdle()
            binding.layoutResult.visibility = View.GONE
            refreshCombinerUI()
        }
        binding.btnCombineNow.setOnClickListener { startCombineJob() }

        binding.btnCancelJob.setOnClickListener {
            SplitMergeService.requestCancel()
            Toast.makeText(this, "Cancelling...", Toast.LENGTH_SHORT).show()
        }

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

        requestNeededPermissions()
        ensureBackgroundAllowed()
        switchTab(split = true)
        refreshStorageHeader()
    }

    override fun onStart() {
        super.onStart()
        SplitMergeService.listener = { status ->
            runOnUiThread { applyServiceStatus(status) }
        }
        applyServiceStatus(SplitMergeService.currentStatus)
    }

    override fun onStop() {
        SplitMergeService.listener = null
        super.onStop()
    }

    private fun switchTab(split: Boolean) {
        activeTabSplit = split
        binding.layoutSplitter.visibility = if (split) View.VISIBLE else View.GONE
        binding.layoutCombiner.visibility = if (split) View.GONE else View.VISIBLE

        val accent = ContextCompat.getColor(this, R.color.accent)
        val dark = ContextCompat.getColor(this, R.color.bg)
        val light = ContextCompat.getColor(this, R.color.text_primary)
        val card = ContextCompat.getColor(this, R.color.card)

        if (split) {
            binding.btnTabSplitter.backgroundTintList = ColorStateList.valueOf(accent)
            binding.btnTabSplitter.setTextColor(dark)
            binding.btnTabCombiner.backgroundTintList = ColorStateList.valueOf(card)
            binding.btnTabCombiner.setTextColor(light)
            refreshSplitterUI()
        } else {
            binding.btnTabCombiner.backgroundTintList = ColorStateList.valueOf(accent)
            binding.btnTabCombiner.setTextColor(dark)
            binding.btnTabSplitter.backgroundTintList = ColorStateList.valueOf(card)
            binding.btnTabSplitter.setTextColor(light)
            refreshCombinerUI()
        }
    }

    private fun takeReadPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
    }

    private fun naturalSortKey(name: String): String {
        return Regex("\\d+").replace(name.lowercase(Locale.US)) { m ->
            m.value.padStart(10, '0')
        }
    }

    private fun ensureBackgroundAllowed() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (_: Exception) {}
    }

    private fun requestNeededPermissions() {
        val toRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (toRequest.isNotEmpty()) {
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun hasWritePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        val ok = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!ok) {
            permissionLauncher.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
        return ok
    }

    private fun getAvailableStorageBytes(): Long {
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        return stat.availableBytes
    }

    private fun refreshStorageHeader() {
        val freeBytes = getAvailableStorageBytes()
        binding.tvStorageInfo.text = "Free storage: ${VideoAdapter.formatBytes(freeBytes)} • Zero-temp stream engine"
    }

    private fun refreshSplitterUI() {
        refreshStorageHeader()
        val analysis = splitAnalysis
        val isRunning = SplitMergeService.currentStatus is SplitMergeService.Companion.Status.Running
        if (analysis == null) {
            binding.layoutSplitAnalysis.visibility = View.GONE
            binding.btnSplitNow.isEnabled = false
            return
        }

        val item = analysis.item
        val freeBytes = getAvailableStorageBytes()
        val enoughSpace = freeBytes >= item.sizeBytes + 32_000_000L

        binding.layoutSplitAnalysis.visibility = View.VISIBLE
        binding.tvSplitFileName.text = item.name
        binding.tvSplitDetails.text =
            "Size: ${VideoAdapter.formatBytes(item.sizeBytes)} • Duration: ${VideoAdapter.formatDuration(item.durationMs)}\n" +
                "Resolution: ${item.resolution} • Video: ${analysis.videoCodec} • Audio: ${analysis.audioCodec}\n" +
                "Estimated ~9 MB parts: ${analysis.estimatedParts} files\n" +
                "Output folder: Movies/SplitMerge/Split_.../"

        if (enoughSpace) {
            binding.tvSplitStorageStatus.text = "✅ Ready (Free: ${VideoAdapter.formatBytes(freeBytes)})"
            binding.tvSplitStorageStatus.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvSplitStorageStatus.text =
                "⚠️ Low space! Need ${VideoAdapter.formatBytes(item.sizeBytes + 32_000_000L)}, have ${VideoAdapter.formatBytes(freeBytes)}"
            binding.tvSplitStorageStatus.setTextColor(ContextCompat.getColor(this, R.color.danger))
        }

        binding.btnSplitNow.isEnabled = enoughSpace && !isRunning
    }

    private fun refreshCombinerUI() {
        refreshStorageHeader()
        adapter.submitList(combineVideos)
        val isRunning = SplitMergeService.currentStatus is SplitMergeService.Companion.Status.Running

        if (combineVideos.isEmpty()) {
            binding.tvCombineModeBadge.text =
                "Pick a split folder or 2+ videos • Output saves to Movies/SplitMerge/Merged/"
            binding.tvCombineModeBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.btnCombineNow.isEnabled = false
            return
        }

        val totalBytes = combineVideos.sumOf { it.sizeBytes }
        val freeBytes = getAvailableStorageBytes()
        val enoughSpace = freeBytes >= totalBytes + 32_000_000L

        if (!enoughSpace) {
            binding.tvCombineModeBadge.text =
                "⚠️ Need ${VideoAdapter.formatBytes(totalBytes + 32_000_000L)}, have ${VideoAdapter.formatBytes(freeBytes)}"
            binding.tvCombineModeBadge.setTextColor(ContextCompat.getColor(this, R.color.danger))
            binding.btnCombineNow.isEnabled = false
            return
        }

        if (combineVideos.size < 2) {
            binding.tvCombineModeBadge.text = "Select at least 1 more video to combine"
            binding.tvCombineModeBadge.setTextColor(ContextCompat.getColor(this, R.color.gold))
            binding.btnCombineNow.isEnabled = false
            return
        }

        // Check first two clips for instant badge feedback (full check runs in VideoEngine)
        val fastCompatible = VideoEngine.canStreamCopy(this, combineVideos.take(2).map { it.uri })
        if (fastCompatible) {
            binding.tvCombineModeBadge.text =
                "⚡ ${combineVideos.size} clips (${VideoAdapter.formatBytes(totalBytes)}) • Fast Stream-Copy Ready → Movies/SplitMerge/Merged/"
            binding.tvCombineModeBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvCombineModeBadge.text =
                "🔄 ${combineVideos.size} clips (${VideoAdapter.formatBytes(totalBytes)}) • Mixed formats (Hardware Merge) → Movies/SplitMerge/Merged/"
            binding.tvCombineModeBadge.setTextColor(ContextCompat.getColor(this, R.color.gold))
        }
        binding.btnCombineNow.isEnabled = !isRunning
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

    private fun startSplitJob() {
        val item = splitAnalysis?.item ?: return
        if (!hasWritePermission()) return
        SplitMergeService.pendingSplitItem = item
        val intent = Intent(this, SplitMergeService::class.java).apply {
            action = SplitMergeService.ACTION_SPLIT
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun startCombineJob() {
        if (combineVideos.size < 2) return
        if (!hasWritePermission()) return
        SplitMergeService.pendingCombineItems = combineVideos.toList()
        val intent = Intent(this, SplitMergeService::class.java).apply {
            action = SplitMergeService.ACTION_COMBINE
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun applyServiceStatus(status: SplitMergeService.Companion.Status) {
        when (status) {
            is SplitMergeService.Companion.Status.Idle -> Unit
            is SplitMergeService.Companion.Status.Running -> {
                binding.btnSplitNow.isEnabled = false
                binding.btnCombineNow.isEnabled = false
                binding.btnPickSplitVideo.isEnabled = false
                binding.btnPickFolder.isEnabled = false
                binding.btnPickCombineFiles.isEnabled = false
                binding.layoutResult.visibility = View.GONE
                binding.layoutProgress.visibility = View.VISIBLE
                binding.progressBar.progress = status.percent
                binding.tvProgressStatus.text = status.message
            }
            is SplitMergeService.Companion.Status.Success -> {
                val res = status.result
                lastOutputUri = res.outputUri
                binding.layoutProgress.visibility = View.GONE
                binding.layoutResult.visibility = View.VISIBLE
                val secs = String.format(Locale.US, "%.1fs", res.elapsedMs / 1000.0)
                if (res.isSplit) {
                    binding.tvResultInfo.text =
                        "✅ Split into ${res.partCount} parts (~9 MB each) in $secs\nFolder: ${res.displayPath}"
                    binding.layoutResultActions.visibility = View.GONE
                } else {
                    val mode = if (res.usedFastRemux) "Fast Remux (0 temp)" else "Hardware Merge"
                    binding.tvResultInfo.text =
                        "✅ Combined ${res.partCount} clips in $secs ($mode)\nSaved: ${res.displayPath}"
                    binding.layoutResultActions.visibility = View.VISIBLE
                }
                binding.btnPickSplitVideo.isEnabled = true
                binding.btnPickFolder.isEnabled = true
                binding.btnPickCombineFiles.isEnabled = true
                refreshSplitterUI()
                refreshCombinerUI()
            }
            is SplitMergeService.Companion.Status.Error -> {
                binding.layoutProgress.visibility = View.GONE
                Toast.makeText(this, "Error: ${status.message}", Toast.LENGTH_LONG).show()
                binding.btnPickSplitVideo.isEnabled = true
                binding.btnPickFolder.isEnabled = true
                binding.btnPickCombineFiles.isEnabled = true
                SplitMergeService.resetToIdle()
                refreshSplitterUI()
                refreshCombinerUI()
            }
        }
    }
}
