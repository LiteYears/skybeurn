package de.baumann.browser.ai.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import de.baumann.browser.R
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.ProviderPreset
import de.baumann.browser.ai.model.TypingSpeed
import de.baumann.browser.ai.runtime.AgentTaskRunner

/**
 * Settings dialog for configuring NVIDIA NIM / OpenAI-compatible AI endpoints,
 * execution budgets, background service notifications, vision grounding, and Shizuku access.
 */
object AgentSettingsDialog {

    fun show(context: Context, runner: AgentTaskRunner) {
        val current = runner.uiState.value.config
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_sky_agent_settings, null)

        val spinner: Spinner = view.findViewById(R.id.settings_provider_spinner)
        val typingSpinner: Spinner = view.findViewById(R.id.settings_typing_speed_spinner)
        val baseUrlInput: TextInputEditText = view.findViewById(R.id.settings_base_url)
        val apiKeyInput: TextInputEditText = view.findViewById(R.id.settings_api_key)
        val modelInput: TextInputEditText = view.findViewById(R.id.settings_model)
        val maxStepsInput: TextInputEditText = view.findViewById(R.id.settings_max_steps)
        val maxRetriesInput: TextInputEditText = view.findViewById(R.id.settings_max_retries)
        val deviceSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_device)
        val bgSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_background)
        val ocrSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_ocr)
        val visionSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_vision)
        val cursorSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_cursor)
        val autoPeekSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_auto_peek)
        val remotePwSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_remote_pw)
        val remotePwAutoSwitch: MaterialSwitch = view.findViewById(R.id.settings_switch_remote_pw_auto)
        val remotePwEndpointInput: TextInputEditText = view.findViewById(R.id.settings_remote_pw_endpoint)
        val remotePwTokenInput: TextInputEditText = view.findViewById(R.id.settings_remote_pw_token)
        val testBtn: MaterialButton = view.findViewById(R.id.settings_btn_test)
        val testStatus: TextView = view.findViewById(R.id.settings_test_status)
        val shizukuInfo: TextView = view.findViewById(R.id.settings_shizuku_info)
        val shizukuBtn: MaterialButton = view.findViewById(R.id.settings_btn_shizuku)
        val clearHistoryBtn: MaterialButton = view.findViewById(R.id.settings_btn_clear_history)

        val presets = ProviderPreset.entries
        spinner.setPopupBackgroundResource(R.drawable.bg_card_modern)
        spinner.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.displayName }
        )

        val typingSpeeds = TypingSpeed.entries
        typingSpinner.setPopupBackgroundResource(R.drawable.bg_card_modern)
        typingSpinner.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            typingSpeeds.map { it.displayName }
        )

        var suppressSpinner = true
        spinner.setSelection(presets.indexOf(current.preset).coerceAtLeast(0))
        typingSpinner.setSelection(typingSpeeds.indexOf(current.typingSpeed).coerceAtLeast(0))
        baseUrlInput.setText(current.baseUrl)
        apiKeyInput.setText(current.apiKey)
        modelInput.setText(current.model)
        maxStepsInput.setText(current.maxSteps.toString())
        maxRetriesInput.setText(current.maxRetriesPerStep.toString())
        deviceSwitch.isChecked = current.enableDeviceAgent
        bgSwitch.isChecked = current.enableBackgroundService
        ocrSwitch.isChecked = current.enableOcrGrounding
        visionSwitch.isChecked = current.enableVisionGrounding
        cursorSwitch.isChecked = current.showLiveCursor
        autoPeekSwitch.isChecked = current.autoPeekBrowser
        remotePwSwitch.isChecked = current.remotePlaywrightEnabled
        remotePwAutoSwitch.isChecked = current.remotePlaywrightAutoEscalate
        remotePwEndpointInput.setText(current.remotePlaywrightEndpoint)
        remotePwTokenInput.setText(current.remotePlaywrightApiKey)
        ocrSwitch.text = "On-Device OCR Fallback (ML Kit)"

        val stateSnapshot = runner.uiState.value
        val uidText = if (stateSnapshot.shizukuUid >= 0) "UID ${stateSnapshot.shizukuUid}" else "No Binder"
        shizukuInfo.text = "Status: ${stateSnapshot.shizukuLabel} ($uidText)\n" +
            "Allow-listed capabilities only. Arbitrary shell commands are disabled."

        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                if (suppressSpinner) {
                    suppressSpinner = false
                    return
                }
                val chosen = presets[position]
                baseUrlInput.setText(chosen.defaultBaseUrl)
                modelInput.setText(chosen.defaultModel)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        fun collectConfig(): AgentConfig {
            val chosenPreset = presets.getOrElse(spinner.selectedItemPosition) { ProviderPreset.NVIDIA_NIM }
            val parsedLimit = maxStepsInput.text?.toString()?.toIntOrNull() ?: 0
            return AgentConfig(
                preset = chosenPreset,
                baseUrl = baseUrlInput.text?.toString()?.trim().orEmpty().ifBlank { chosenPreset.defaultBaseUrl },
                apiKey = apiKeyInput.text?.toString()?.trim().orEmpty(),
                model = modelInput.text?.toString()?.trim().orEmpty().ifBlank { chosenPreset.defaultModel },
                maxSteps = if (parsedLimit <= 0) 0 else parsedLimit.coerceIn(3, 500),
                maxRetriesPerStep = maxRetriesInput.text?.toString()?.toIntOrNull()?.coerceIn(0, 5) ?: 2,
                enableDeviceAgent = deviceSwitch.isChecked,
                enableBackgroundService = bgSwitch.isChecked,
                enableOcrGrounding = ocrSwitch.isChecked,
                enableVisionGrounding = visionSwitch.isChecked,
                showLiveCursor = cursorSwitch.isChecked,
                autoPeekBrowser = autoPeekSwitch.isChecked,
                typingSpeed = typingSpeeds.getOrElse(typingSpinner.selectedItemPosition) { TypingSpeed.NATURAL },
                remotePlaywrightEnabled = remotePwSwitch.isChecked,
                remotePlaywrightEndpoint = remotePwEndpointInput.text?.toString()?.trim().orEmpty(),
                remotePlaywrightApiKey = remotePwTokenInput.text?.toString()?.trim().orEmpty(),
                remotePlaywrightAutoEscalate = remotePwAutoSwitch.isChecked
            )
        }

        testBtn.setOnClickListener {
            val draft = collectConfig()
            testStatus.text = "Testing…"
            testBtn.isEnabled = false
            runner.testProviderConnection(draft) { res ->
                testBtn.isEnabled = true
                res.onSuccess { msg -> testStatus.text = "✓ $msg" }
                    .onFailure { err -> testStatus.text = "✗ ${err.message?.take(80) ?: "Failed"}" }
            }
        }

        shizukuBtn.setOnClickListener {
            runner.requestShizukuPermission()
            Toast.makeText(context, "Requesting Shizuku permission…", Toast.LENGTH_SHORT).show()
        }

        clearHistoryBtn.setOnClickListener {
            runner.clearHistory()
            Toast.makeText(context, "Agent history cleared", Toast.LENGTH_SHORT).show()
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("SkyBrowser AI Settings")
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                runner.saveConfig(collectConfig())
                Toast.makeText(context, "AI settings saved", Toast.LENGTH_SHORT).show()
            }
            .create()
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
    }
}
