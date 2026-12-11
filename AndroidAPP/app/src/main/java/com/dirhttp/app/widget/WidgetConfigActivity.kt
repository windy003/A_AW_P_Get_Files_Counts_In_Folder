package com.dirhttp.app.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import com.dirhttp.app.R
import com.dirhttp.app.databinding.ActivityWidgetConfigBinding
import com.dirhttp.app.server.ServerService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale

class WidgetConfigActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWidgetConfigBinding
    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    private val configs = mutableListOf<WidgetConfig>()
    private var selectedIndex = 0
    private var globalFontSizeSp = WidgetConfig.DEFAULT_FONT_SIZE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)

        appWidgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        binding = ActivityWidgetConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val loadedSet = WidgetConfigStore.loadSet(this, appWidgetId)
        if (loadedSet != null) {
            configs.addAll(loadedSet.configs)
            selectedIndex = loadedSet.activeIndex.coerceIn(0, configs.lastIndex)
        } else {
            configs.addAll(WidgetConfigStore.defaultSet().configs)
            selectedIndex = 0
        }
        globalFontSizeSp = configs.firstOrNull()?.fontSizeSp
            ?: WidgetConfig.DEFAULT_FONT_SIZE
        binding.toolbar.title = getString(
            if (loadedSet != null) R.string.widget_edit_title else R.string.widget_config_title
        )

        setupListeners()
        refreshConfigSelector()
        populateFields()
        applyGlobalFontToSlider()
    }

    private fun setupListeners() {
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.cancelButton.setOnClickListener { finish() }
        binding.addConfigButton.setOnClickListener { addConfig() }
        binding.deleteConfigButton.setOnClickListener { confirmDeleteConfig() }
        binding.fillLocalButton.setOnClickListener { fillLocalApi() }
        binding.saveButton.setOnClickListener { saveAndFinish() }

        binding.configSelector.setOnClickListener {
            binding.configSelector.showDropDown()
        }
        binding.configSelector.setOnItemClickListener { _, _, position, _ ->
            if (position in configs.indices && position != selectedIndex) {
                commitCurrentFields()
                selectedIndex = position
                refreshConfigSelector()
                populateFields()
            }
        }

        binding.fontSizeSeek.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: android.widget.SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    globalFontSizeSp = progress.toFloat()
                    updateFontSizeLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
            }
        )
    }

    private fun refreshConfigSelector() {
        val labels = configs.mapIndexed { index, config ->
            getString(
                R.string.widget_config_selector_item,
                index + 1,
                config.name.ifBlank { getString(R.string.widget_unnamed_config) }
            )
        }
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_dropdown_item_1line,
            labels
        )
        binding.configSelector.setAdapter(adapter)
        val selectedLabel = labels.getOrElse(selectedIndex) { "" }
        binding.configSelector.setText(selectedLabel, false)
        binding.deleteConfigButton.isEnabled = configs.size > 1
    }

    private fun populateFields() {
        if (selectedIndex !in configs.indices) return
        val config = configs[selectedIndex]
        binding.nameInput.setText(config.name)
        binding.apiUrlInput.setText(config.apiUrl)
        binding.nameLayout.error = null
        binding.apiUrlLayout.error = null
    }

    private fun applyGlobalFontToSlider() {
        val progress = globalFontSizeSp.toInt().coerceIn(
            binding.fontSizeSeek.min.coerceAtLeast(WidgetConfig.MIN_FONT_SIZE.toInt()),
            binding.fontSizeSeek.max.coerceAtMost(WidgetConfig.MAX_FONT_SIZE.toInt())
        )
        globalFontSizeSp = progress.toFloat()
        binding.fontSizeSeek.progress = progress
        updateFontSizeLabel(progress)
    }

    private fun commitCurrentFields() {
        if (selectedIndex !in configs.indices) return
        configs[selectedIndex] = WidgetConfig(
            name = binding.nameInput.text?.toString()?.trim().orEmpty(),
            apiUrl = binding.apiUrlInput.text?.toString()?.trim().orEmpty(),
            fontSizeSp = globalFontSizeSp
        )
    }

    private fun addConfig() {
        commitCurrentFields()
        val source = configs.getOrNull(selectedIndex)
        configs.add(
            WidgetConfig(
                name = nextConfigName(),
                apiUrl = source?.apiUrl ?: WidgetConfig.DEFAULT_API_URL,
                fontSizeSp = globalFontSizeSp
            )
        )
        selectedIndex = configs.lastIndex
        refreshConfigSelector()
        populateFields()
        binding.nameInput.requestFocus()
        binding.nameInput.setSelection(0, binding.nameInput.text?.length ?: 0)
    }

    private fun confirmDeleteConfig() {
        if (configs.size <= 1) return
        val target = configs[selectedIndex]
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.widget_delete_config_title)
            .setMessage(
                getString(
                    R.string.widget_delete_config_message,
                    target.name.ifBlank { getString(R.string.widget_unnamed_config) }
                )
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete_config_action) { _, _ ->
                configs.removeAt(selectedIndex)
                selectedIndex = selectedIndex.coerceAtMost(configs.lastIndex)
                refreshConfigSelector()
                populateFields()
            }
            .show()
    }

    private fun nextConfigName(): String {
        var number = configs.size + 1
        while (true) {
            val candidate = getString(R.string.widget_new_config_name, number)
            if (configs.none { it.name == candidate }) return candidate
            number++
        }
    }

    private fun updateFontSizeLabel(sizeSp: Int) {
        binding.fontSizeValue.text = getString(R.string.widget_font_size_value, sizeSp)
    }

    private fun fillLocalApi() {
        binding.apiUrlInput.setText(ServerService.localApiUrl(this))
        binding.apiUrlLayout.error = null
    }

    private fun saveAndFinish() {
        commitCurrentFields()
        val sharedFontSize = globalFontSizeSp.coerceIn(
            WidgetConfig.MIN_FONT_SIZE,
            WidgetConfig.MAX_FONT_SIZE
        )
        globalFontSizeSp = sharedFontSize

        for (index in configs.indices) {
            val config = configs[index]
            val name = config.name.trim()
            if (name.isEmpty()) {
                showConfigError(index)
                binding.nameLayout.error = getString(R.string.widget_name_required)
                binding.nameInput.requestFocus()
                return
            }
            val normalizedUrl = normalizeUrl(config.apiUrl)
            if (normalizedUrl == null) {
                showConfigError(index)
                binding.apiUrlLayout.error = getString(R.string.widget_url_invalid)
                binding.apiUrlInput.requestFocus()
                return
            }
            configs[index] = config.copy(
                name = name.take(80),
                apiUrl = normalizedUrl,
                fontSizeSp = sharedFontSize
            )
        }
        binding.nameLayout.error = null
        binding.apiUrlLayout.error = null
        refreshConfigSelector()

        WidgetConfigStore.saveSet(
            this,
            appWidgetId,
            WidgetConfigSet(
                configs = configs.toList(),
                activeIndex = selectedIndex
            )
        )
        WidgetConfigStore.clearCache(this, appWidgetId)

        setResult(
            RESULT_OK,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        )
        DirWidgetProvider.requestRefresh(this, appWidgetId)
        finish()
    }

    private fun showConfigError(index: Int) {
        selectedIndex = index.coerceIn(0, configs.lastIndex)
        refreshConfigSelector()
        populateFields()
    }

    private fun normalizeUrl(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty()) return null
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            value = "http://$value"
        }
        val uri = Uri.parse(value)
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
            return null
        }
        return value
    }
}
