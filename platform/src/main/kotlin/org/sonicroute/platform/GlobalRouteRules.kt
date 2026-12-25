package org.sonicroute.platform

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import org.json.JSONArray
import org.json.JSONObject
import org.sonicroute.core.AppCatalogEntry
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.core.NativeSavedRoute
import org.sonicroute.core.PermissionSnapshot

data class GlobalExceptionApp(val packageName: String, val label: String)

data class GlobalRouteState(
    val enabled: Boolean = false,
    val defaultLabel: String = "",
    val exclusiveLabel: String = "",
    val exceptions: List<GlobalExceptionApp> = emptyList(),
    val activePackage: String = "",
    val status: String = "idle"
)

/**
 * Global routing rule on top of the single-route engine:
 * exception apps are routed to the exclusive output, every other playing app
 * (including newly installed ones) is routed to the default output.
 * Exception apps win when several apps play at once; the rest then follow the
 * system media output, so pointing the system output at the default device
 * makes simultaneous playback land correctly too.
 */
internal class GlobalRouteRules(
    private val context: Context,
    private val routing: NativeAppRouting,
    private val permissions: () -> PermissionSnapshot,
    private val changed: () -> Unit
) {
    private val prefs = context.getSharedPreferences("global_route_rules", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)

    private var enabled = false
    private var defaultKey = ""
    private var defaultLabel = ""
    private var exclusiveKey = ""
    private var exclusiveLabel = ""
    private var exceptions = emptyList<GlobalExceptionApp>()
    private var signers = emptyMap<String, String>()

    private var monitoring = false
    private var mediaPlaying: List<String> = emptyList()
    private var configUids: Set<Int> = emptySet()
    private var ownsRoute = false
    private var ownedKey = ""
    private var satisfiedKey = ""
    private var satisfiedSignature = ""
    private var failedKey = ""
    private var failedSignature = ""
    private var status = "idle"
    private val check = Runnable { evaluate() }

    val active get() = enabled
    val state get() = GlobalRouteState(enabled, defaultLabel, exclusiveLabel, exceptions,
        if (ownsRoute) ownedKey.substringBefore('|') else "", status)

    init {
        enabled = prefs.getBoolean("enabled", false)
        defaultKey = prefs.getString("default_key", "") ?: ""
        defaultLabel = prefs.getString("default_label", "") ?: ""
        exclusiveKey = prefs.getString("exclusive_key", "") ?: ""
        exclusiveLabel = prefs.getString("exclusive_label", "") ?: ""
        runCatching {
            val rows = JSONArray(prefs.getString("exceptions", "[]"))
            val apps = ArrayList<GlobalExceptionApp>()
            val sigs = HashMap<String, String>()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val pkg = row.getString("pkg")
                if (!NativeAppRoutingPipe.validPackage(pkg)) continue
                apps += GlobalExceptionApp(pkg, row.optString("label", pkg).take(160))
                row.optString("signer").takeIf { it.matches(Regex("[0-9a-f]{64}")) }?.let { sigs[pkg] = it }
            }
            exceptions = apps
            signers = sigs
        }
        if (enabled && (defaultKey.isEmpty() || exclusiveKey.isEmpty())) enabled = false
        if (enabled) startMonitoring()
    }

    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val uids = configs.orEmpty().filter(::mediaCandidate).mapNotNull(::clientUid).toSet()
            if (uids != configUids) { configUids = uids; schedule() }
        }
    }

    /** Save a full rule. Returns false when a device identity cannot be pinned down. */
    fun configure(defaultOutput: NativeAppOutput, defaultName: String,
                  exclusiveOutput: NativeAppOutput, exclusiveName: String,
                  apps: List<GlobalExceptionApp>, enable: Boolean): Boolean {
        val devices = routing.physicalOutputs()
        val dKey = stableKey(defaultOutput) ?: return false
        val eKey = stableKey(exclusiveOutput) ?: return false
        if (dKey == eKey) return false
        if (devices.count { stableKey(it) == dKey } != 1 || devices.count { stableKey(it) == eKey } != 1) return false
        val sigs = HashMap<String, String>()
        for (app in apps) {
            val id = identity(app.packageName) ?: return false
            sigs[app.packageName] = id.second
        }
        defaultKey = dKey; defaultLabel = defaultName.take(160)
        exclusiveKey = eKey; exclusiveLabel = exclusiveName.take(160)
        exceptions = apps.distinctBy { it.packageName }
        signers = sigs
        val rows = JSONArray()
        for (app in exceptions) rows.put(JSONObject().put("pkg", app.packageName)
            .put("label", app.label.take(160)).put("signer", sigs[app.packageName]))
        prefs.edit().putString("default_key", dKey).putString("default_label", defaultLabel)
            .putString("exclusive_key", eKey).putString("exclusive_label", exclusiveLabel)
            .putString("exceptions", rows.toString()).apply()
        satisfiedKey = ""; failedKey = ""
        setEnabled(enable)
        changed()
        return true
    }

    fun setEnabled(value: Boolean): Boolean {
        if (value && (defaultKey.isEmpty() || exclusiveKey.isEmpty())) return false
        if (enabled == value) { if (value) schedule(); return true }
        enabled = value
        prefs.edit().putBoolean("enabled", value).apply()
        if (value) {
            startMonitoring()
        } else {
            stopMonitoring()
            status = "idle"
            if (ownsRoute && routing.state.active) routing.restore()
            ownsRoute = false; ownedKey = ""
        }
        changed()
        return true
    }

    fun disable() { if (enabled) setEnabled(false) }

    fun mediaChanged(playingPackages: List<String>) {
        val next = playingPackages.distinct()
        if (next == mediaPlaying) return
        mediaPlaying = next
        schedule()
    }

    fun outputsChanged() {
        if (!enabled) return
        satisfiedKey = ""; failedKey = ""
        schedule()
    }

    fun backendChanged() = schedule()

    fun routeChanged() {
        if (!ownsRoute) return
        val s = routing.state
        if (s.active) return
        ownsRoute = false
        when (s.reason) {
            "already_on_output" -> { satisfiedKey = ownedKey; satisfiedSignature = signature(); status = "satisfied" }
            "no_active_media", "playback_ended", "target_disconnected", "restored", "operation_canceled" ->
                status = "waiting"
            else -> { failedKey = ownedKey; failedSignature = signature(); status = "error:${s.reason}" }
        }
        ownedKey = ""
        changed()
        schedule()
    }

    private fun startMonitoring() {
        if (monitoring) { schedule(); return }
        try {
            audio.registerAudioPlaybackCallback(playback, main)
            configUids = audio.activePlaybackConfigurations.filter(::mediaCandidate).mapNotNull(::clientUid).toSet()
            monitoring = true
        } catch (_: RuntimeException) { monitoring = false }
        schedule()
    }

    private fun stopMonitoring() {
        if (!monitoring) return
        monitoring = false
        main.removeCallbacks(check)
        runCatching { audio.unregisterAudioPlaybackCallback(playback) }
    }

    private fun schedule() {
        if (!enabled) return
        main.removeCallbacks(check)
        main.postDelayed(check, 300)
    }

    private fun playingPackages(): List<String> {
        val fromConfigs = configUids.mapNotNull { uid ->
            if (uid == Process.myUid()) null
            else context.packageManager.getPackagesForUid(uid)?.singleOrNull()
        }
        return (mediaPlaying + fromConfigs).distinct()
            .filter { it != context.packageName && NativeAppRoutingPipe.validPackage(it) }
    }

    private fun signature() = playingPackages().sorted().joinToString(",")

    private fun evaluate() {
        if (!enabled) return
        val s = permissions()
        if (s.active == Backend.STANDARD || s.backends[s.active]?.status != BackendStatus.READY) {
            if (status != "backend_required") { status = "backend_required"; changed() }
            return
        }
        val playing = playingPackages()
        val exception = exceptions.firstOrNull { it.packageName in playing }
        val desired = when {
            exception != null -> exception.packageName to exclusiveKey
            playing.isNotEmpty() -> playing.first() to defaultKey
            else -> null
        }
        if (routing.state.active) {
            if (ownsRoute && desired != null && ownedKey == "${desired.first}|${desired.second}") {
                if (status != "routing") { status = "routing"; changed() }
            } else if (ownsRoute) {
                routing.restore()
            }
            return
        }
        ownsRoute = false; ownedKey = ""
        if (desired == null) {
            if (status != "waiting") { status = "waiting"; changed() }
            return
        }
        val key = "${desired.first}|${desired.second}"
        val sig = signature()
        if (key == satisfiedKey && sig == satisfiedSignature) {
            if (status != "satisfied") { status = "satisfied"; changed() }
            return
        }
        if (key == failedKey && sig == failedSignature) return
        val output = routing.physicalOutputs().singleOrNull { stableKey(it) == desired.second }
        if (output == null) {
            if (status != "waiting_device") { status = "waiting_device"; changed() }
            return
        }
        val id = identity(desired.first) ?: run {
            failedKey = key; failedSignature = sig; status = "error:ambiguous_app_identity"; changed(); return
        }
        val signer = signers[desired.first]
        if (signer != null && signer != id.second) {
            failedKey = key; failedSignature = sig; status = "error:ambiguous_app_identity"; changed(); return
        }
        val label = exceptions.firstOrNull { it.packageName == desired.first }?.label
            ?: runCatching { context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(desired.first, 0)).toString() }.getOrDefault(desired.first)
        ownsRoute = true
        ownedKey = key
        status = "routing"
        routing.apply(AppCatalogEntry(desired.first, label.take(160), id.first), output, s, signer)
        changed()
    }

    private fun mediaCandidate(config: AudioPlaybackConfiguration): Boolean = when (config.audioAttributes.usage) {
        AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN -> true
        else -> false
    }

    private fun clientUid(config: AudioPlaybackConfiguration): Int? = runCatching {
        (AudioPlaybackConfiguration::class.java.getMethod("getClientUid").invoke(config) as Int)
            .takeIf { it > 0 }
    }.getOrNull()

    private fun identity(pkg: String): Pair<Int, String>? = runCatching {
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(pkg, 0).uid
        require(uid != Process.myUid() && UserHandle.getUserHandleForUid(uid) == Process.myUserHandle() &&
            pm.getPackagesForUid(uid)?.singleOrNull() == pkg)
        uid to NativeAppRoutingIdentity.packageSigner(context, pkg)
    }.getOrNull()

    private fun stableKey(output: NativeAppOutput): String? = when (output.type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "builtin/${output.type}"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID ->
            NativeSavedRoute.bondedOutput(output.type, output.address) { address ->
                if (Build.VERSION.SDK_INT >= 31 &&
                    context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                    return@bondedOutput false
                runCatching { context.getSystemService(BluetoothManager::class.java).adapter?.bondedDevices.orEmpty()
                    .any { it.address.equals(address, true) } }.getOrDefault(false)
            }
        else -> null
    }
}
