package com.callrecordlab.poc

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Minimal, compliant AccessibilityService used exclusively to test Android 10+ (API 29-35)
 * concurrent audio capture eligibility with MediaRecorder.AudioSource.VOICE_RECOGNITION
 * on Honor X9d (MagicOS / Android 14-16).
 */
class CallRecordAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        _isConnected.value = true
        CallRecordStateStore.appendLog("AccessibilityService [Call Record Helper] connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Minimal no-op: required by AccessibilityService contract; does not inspect UI content.
    }

    override fun onInterrupt() {
        CallRecordStateStore.appendLog("AccessibilityService interrupted by system.")
    }

    override fun onDestroy() {
        _isConnected.value = false
        super.onDestroy()
    }

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val expectedComponentName = ComponentName(context, CallRecordAccessibilityService::class.java)
            val enabledServicesSetting = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val colonSplitter = TextUtils.SimpleStringSplitter(':')
            colonSplitter.setString(enabledServicesSetting)
            while (colonSplitter.hasNext()) {
                val componentNameString = colonSplitter.next()
                val enabledComponent = ComponentName.unflattenFromString(componentNameString)
                if (enabledComponent != null && enabledComponent == expectedComponentName) {
                    return true
                }
            }
            return _isConnected.value
        }
    }
}
