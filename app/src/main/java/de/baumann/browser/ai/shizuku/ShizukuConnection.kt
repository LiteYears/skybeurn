package de.baumann.browser.ai.shizuku

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * Owns the Shizuku Binder lifecycle and user-consent flow.
 *
 * This class deliberately does not expose a shell-command API. Device actions
 * must be implemented as typed, allow-listed capabilities in DeviceActionExecutor.
 */
class ShizukuConnection(
    private val onStateChanged: (State) -> Unit
) {
    enum class State {
        UNAVAILABLE,
        BINDER_CONNECTED,
        PERMISSION_REQUIRED,
        PERMISSION_DENIED,
        READY,
        BINDER_DEAD,
        UNSUPPORTED_VERSION
    }

    @Volatile
    var state: State = State.UNAVAILABLE
        private set

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDead = Shizuku.OnBinderDeadListener {
        publish(State.BINDER_DEAD)
    }

    private val permissionResult = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            publish(
                if (grantResult == PackageManager.PERMISSION_GRANTED) State.READY
                else State.PERMISSION_DENIED
            )
        }
    }

    fun register() {
        Shizuku.addBinderReceivedListener(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        refreshState()
    }

    fun unregister() {
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
    }

    fun requestAccess() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            publish(State.UNAVAILABLE)
            return
        }
        if (Shizuku.isPreV11()) {
            publish(State.UNSUPPORTED_VERSION)
            return
        }
        when (Shizuku.checkSelfPermission()) {
            PackageManager.PERMISSION_GRANTED -> publish(State.READY)
            else -> {
                publish(State.PERMISSION_REQUIRED)
                Shizuku.requestPermission(REQUEST_CODE)
            }
        }
    }

    fun hasGrantedAccess(): Boolean {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return false
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) return false
        return runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun uid(): Int {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return -1
        return runCatching { Shizuku.getUid() }.getOrDefault(-1)
    }

    fun privilegeLevel(): PrivilegeLevel = when (uid()) {
        0 -> PrivilegeLevel.ROOT
        2000 -> PrivilegeLevel.ADB_SHELL
        -1 -> PrivilegeLevel.NONE
        else -> PrivilegeLevel.CUSTOM_UID
    }

    fun statusLabel(): String = when (state) {
        State.READY -> when (privilegeLevel()) {
            PrivilegeLevel.ROOT -> "Ready (Root)"
            PrivilegeLevel.ADB_SHELL -> "Ready (ADB)"
            else -> "Ready"
        }
        State.BINDER_CONNECTED -> "Tap to Grant"
        State.PERMISSION_REQUIRED -> "Approval Needed"
        State.PERMISSION_DENIED -> "Denied"
        State.BINDER_DEAD -> "Disconnected"
        State.UNSUPPORTED_VERSION -> "Unsupported"
        State.UNAVAILABLE -> "Unavailable"
    }

    enum class PrivilegeLevel {
        NONE,
        ADB_SHELL,
        ROOT,
        CUSTOM_UID
    }

    private fun refreshState() {
        val connected = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!connected) {
            publish(State.UNAVAILABLE)
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            publish(State.UNSUPPORTED_VERSION)
            return
        }
        publish(
            if (runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                    .getOrDefault(false)) State.READY
            else State.BINDER_CONNECTED
        )
    }

    private fun publish(next: State) {
        state = next
        onStateChanged(next)
    }

    companion object {
        const val REQUEST_CODE = 0x5348
    }
}
