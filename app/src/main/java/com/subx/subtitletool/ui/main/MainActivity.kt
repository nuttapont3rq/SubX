package com.subx.subtitletool.ui.main

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.subx.subtitletool.R
import com.subx.subtitletool.core.i18n.LocaleHelper
import com.subx.subtitletool.core.model.JobStage
import com.subx.subtitletool.core.model.SrtExportMode
import com.subx.subtitletool.core.model.ThaiToneStyle
import com.subx.subtitletool.data.local.AppPrefs
import com.subx.subtitletool.data.repository.ModelRepository
import com.subx.subtitletool.data.srt.SrtCodec
import com.subx.subtitletool.databinding.ActivityMainBinding
import com.subx.subtitletool.service.SubtitleJobService
import com.subx.subtitletool.ui.settings.EngineSettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var modelRepo: ModelRepository
    private val viewModel: MainViewModel by viewModels()
    private val cueAdapter = CuePreviewAdapter()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            viewModel.setMediaUri(uri)
        }
    }

    private val importModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importModelAsset(uri, isTokens = false)
    }

    private val importTokensLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importModelAsset(uri, isTokens = true)
    }

    private val exportSrtLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { uri ->
        if (uri != null) exportCuesToUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        prefs = AppPrefs(this)
        modelRepo = ModelRepository(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setupRecycler()
        setupOptions()
        setupButtons()
        refreshModelStatus()
        handleIncomingIntent(intent)
        observeState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_language -> {
                showLanguageDialog()
                true
            }
            R.id.action_engine_settings -> {
                startActivity(Intent(this, EngineSettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun setupRecycler() {
        binding.rvCuePreview.layoutManager = LinearLayoutManager(this)
        binding.rvCuePreview.adapter = cueAdapter
    }

    private fun setupOptions() {
        when (prefs.loadSrtMode()) {
            SrtExportMode.TRANSLATED_ONLY -> binding.chipModeThOnly.isChecked = true
            SrtExportMode.BILINGUAL_ORIG_TOP -> binding.chipModeOrigTop.isChecked = true
            SrtExportMode.BILINGUAL_TH_TOP -> binding.chipModeThTop.isChecked = true
        }
        binding.chipGroupSrtMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chipModeThOnly -> SrtExportMode.TRANSLATED_ONLY
                R.id.chipModeThTop -> SrtExportMode.BILINGUAL_TH_TOP
                else -> SrtExportMode.BILINGUAL_ORIG_TOP
            }
            prefs.saveSrtMode(mode)
        }

        when (prefs.loadThaiStyle()) {
            ThaiToneStyle.STANDARD -> binding.chipStyleStandard.isChecked = true
            ThaiToneStyle.CASUAL -> binding.chipStyleCasual.isChecked = true
            ThaiToneStyle.NATURAL_DRAMA -> binding.chipStyleNatural.isChecked = true
        }
        binding.chipGroupThaiStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            val style = when (checkedIds.firstOrNull()) {
                R.id.chipStyleStandard -> ThaiToneStyle.STANDARD
                R.id.chipStyleNatural -> ThaiToneStyle.NATURAL_DRAMA
                else -> ThaiToneStyle.CASUAL
            }
            prefs.saveThaiStyle(style)
        }
    }

    private fun setupButtons() {
        binding.btnPickMedia.setOnClickListener {
            pickMediaLauncher.launch(arrayOf("video/*", "audio/*"))
        }
        binding.btnImportModel.setOnClickListener {
            importModelLauncher.launch(arrayOf("*/*"))
        }
        binding.btnImportTokens.setOnClickListener {
            importTokensLauncher.launch(arrayOf("text/plain", "*/*"))
        }
        binding.btnStartJob.setOnClickListener {
            val mediaUri = viewModel.selectedMediaUri.value
            if (mediaUri == null) {
                Toast.makeText(this, R.string.toast_pick_media_first, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!modelRepo.isReady()) {
                Toast.makeText(this, R.string.toast_model_missing, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            SubtitleJobService.start(this, mediaUri)
        }
        binding.btnCancelJob.setOnClickListener {
            SubtitleJobService.cancel(this)
        }
        binding.btnExportSrt.setOnClickListener {
            if (viewModel.jobState.value.cues.isEmpty()) {
                Toast.makeText(this, R.string.toast_no_cues, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            exportSrtLauncher.launch("subx_output.srt")
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.selectedMediaUri.collect { uri ->
                        binding.tvMediaName.text = uri?.let { queryDisplayName(it) } ?: getString(R.string.media_none)
                    }
                }
                launch {
                    viewModel.jobState.collect { st ->
                        val running = st.stage == JobStage.DECODING ||
                            st.stage == JobStage.TRANSCRIBING ||
                            st.stage == JobStage.TRANSLATING

                        binding.tvStatusPill.text = st.message.ifBlank { getString(R.string.status_idle) }
                        binding.progressBar.visibility = if (running) View.VISIBLE else View.GONE
                        binding.progressBar.setProgressCompat(st.progress, true)
                        binding.btnStartJob.isEnabled = !running
                        binding.btnCancelJob.visibility = if (running) View.VISIBLE else View.GONE
                        cueAdapter.submitList(st.cues)
                    }
                }
            }
        }
    }

    private fun refreshModelStatus() {
        if (modelRepo.isReady()) {
            binding.tvModelStatus.text = getString(R.string.model_ready)
            binding.tvModelStatus.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvModelStatus.text = getString(R.string.model_missing)
            binding.tvModelStatus.setTextColor(ContextCompat.getColor(this, R.color.warning))
        }
    }

    private fun importModelAsset(uri: Uri, isTokens: Boolean) {
        val target = if (isTokens) modelRepo.tokensFile() else modelRepo.modelOnnxFile()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { modelRepo.importFile(uri, target) }
            refreshModelStatus()
            val msg = if (ok) getString(R.string.toast_imported, target.name) else "Import failed"
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun exportCuesToUri(uri: Uri) {
        val cues = viewModel.jobState.value.cues
        val mode = prefs.loadSrtMode()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val srt = SrtCodec.encode(cues, mode)
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(srt.toByteArray(Charsets.UTF_8))
                    } ?: return@runCatching false
                    true
                }.getOrDefault(false)
            }
            if (ok) {
                Toast.makeText(this@MainActivity, R.string.toast_saved, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
        if (uri != null) viewModel.setMediaUri(uri)
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return uri.lastPathSegment ?: uri.toString()
    }

    private fun showLanguageDialog() {
        val labels = arrayOf(
            getString(R.string.lang_system),
            getString(R.string.lang_en),
            getString(R.string.lang_th),
            getString(R.string.lang_zh)
        )
        val tags = arrayOf("", "en", "th", "zh-CN")
        val current = LocaleHelper.currentLanguageTag()
        val selected = tags.indexOf(current).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(R.string.lang_dialog_title)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                LocaleHelper.applyLanguageTag(tags[which])
                dialog.dismiss()
            }
            .show()
    }
}
