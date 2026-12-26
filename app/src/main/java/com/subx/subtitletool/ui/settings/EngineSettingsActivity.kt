package com.subx.subtitletool.ui.settings

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.subx.subtitletool.R
import com.subx.subtitletool.core.model.EngineConfig
import com.subx.subtitletool.core.model.EngineProvider
import com.subx.subtitletool.data.local.AppPrefs
import com.subx.subtitletool.databinding.ActivityEngineSettingsBinding
import com.subx.subtitletool.domain.translator.ContextAwareTranslator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EngineSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEngineSettingsBinding
    private lateinit var prefs: AppPrefs
    private var selectedProvider = EngineProvider.GROQ

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEngineSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        prefs = AppPrefs(this)
        val cfg = prefs.loadEngineConfig()
        selectedProvider = cfg.provider

        when (cfg.provider) {
            EngineProvider.GROQ -> binding.chipGroq.isChecked = true
            EngineProvider.OPENROUTER -> binding.chipOpenRouter.isChecked = true
            EngineProvider.DASHSCOPE -> binding.chipDashScope.isChecked = true
            EngineProvider.CUSTOM -> binding.chipCustom.isChecked = true
        }
        binding.etEndpoint.setText(cfg.endpoint)
        binding.etApiKey.setText(cfg.apiKey)
        binding.etModel.setText(cfg.model)
        binding.etContextWindow.setText(cfg.contextWindow.toString())

        binding.chipGroupProvider.setOnCheckedStateChangeListener { _, checkedIds ->
            val p = when (checkedIds.firstOrNull()) {
                R.id.chipOpenRouter -> EngineProvider.OPENROUTER
                R.id.chipDashScope -> EngineProvider.DASHSCOPE
                R.id.chipCustom -> EngineProvider.CUSTOM
                else -> EngineProvider.GROQ
            }
            selectedProvider = p
            if (p != EngineProvider.CUSTOM) {
                binding.etEndpoint.setText(p.defaultEndpoint)
                binding.etModel.setText(p.defaultModel)
            }
        }

        binding.btnTestConnection.setOnClickListener { runConnectionTest() }
        binding.btnSaveSettings.setOnClickListener {
            prefs.saveEngineConfig(readConfigFromInputs())
            Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun readConfigFromInputs(): EngineConfig {
        val ctx = binding.etContextWindow.text?.toString()?.toIntOrNull() ?: 6
        return EngineConfig(
            provider = selectedProvider,
            endpoint = binding.etEndpoint.text?.toString().orEmpty().trim(),
            apiKey = binding.etApiKey.text?.toString().orEmpty().trim(),
            model = binding.etModel.text?.toString().orEmpty().trim(),
            contextWindow = ctx.coerceIn(1, 20)
        )
    }

    private fun runConnectionTest() {
        val cfg = readConfigFromInputs()
        binding.btnTestConnection.isEnabled = false
        binding.tvTestResult.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        binding.tvTestResult.setText(R.string.test_running)

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { ContextAwareTranslator(cfg).testConnection() }
            }
            binding.btnTestConnection.isEnabled = true
            res.onSuccess { (ms, reply) ->
                binding.tvTestResult.setTextColor(ContextCompat.getColor(this@EngineSettingsActivity, R.color.success))
                binding.tvTestResult.text = getString(R.string.test_success, ms, reply)
            }.onFailure { err ->
                binding.tvTestResult.setTextColor(ContextCompat.getColor(this@EngineSettingsActivity, R.color.danger))
                binding.tvTestResult.text = getString(R.string.test_failed, err.message ?: err.javaClass.simpleName)
            }
        }
    }
}
