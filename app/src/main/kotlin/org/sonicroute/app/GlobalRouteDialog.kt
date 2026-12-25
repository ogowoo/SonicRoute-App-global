package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.widget.ArrayAdapter
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.platform.GlobalExceptionApp
import org.sonicroute.platform.SonicRouteRuntime

/** Global rule setup: default output for all apps, exclusive output for exception apps. */
internal class GlobalRouteDialog(private val activity: Activity, private val runtime: SonicRouteRuntime) {

    fun show() {
        val devices = runtime.nativeAppOutputs().mediaFirst()
        if (devices.isEmpty()) {
            Toast.makeText(activity, R.string.global_route_no_devices, Toast.LENGTH_LONG).show()
            return
        }
        val state = runtime.currentSnapshot().globalRoute
        val labels = activity.nativeOutputLabels(devices)
        val exceptions = state.exceptions.toMutableList()
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        root.addView(TextView(activity).apply { setText(R.string.global_route_desc) })
        root.addView(TextView(activity).apply {
            text = statusText(state.status, state.activePackage, state.enabled)
            setPadding(0, dp(10), 0, 0)
        })

        fun deviceSpinner(titleRes: Int, savedLabel: String): Spinner {
            root.addView(TextView(activity).apply {
                setText(titleRes)
                setPadding(0, dp(14), 0, dp(4))
            })
            val spinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, labels)
                val index = labels.indexOf(savedLabel)
                if (index >= 0) setSelection(index)
            }
            root.addView(spinner)
            return spinner
        }
        val defaultSpinner = deviceSpinner(R.string.global_route_default, state.defaultLabel)
        val exclusiveSpinner = deviceSpinner(R.string.global_route_exclusive, state.exclusiveLabel)
        if (state.defaultLabel.isEmpty()) {
            // Sensible first-run defaults: speaker for others, first Bluetooth for exceptions.
            val speaker = devices.indexOfFirst { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker >= 0) defaultSpinner.setSelection(speaker)
            val bluetooth = devices.indexOfFirst {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
            if (bluetooth >= 0) exclusiveSpinner.setSelection(bluetooth)
        }

        val exceptionsButton = Button(activity)
        fun refreshExceptionsButton() {
            exceptionsButton.text = activity.getString(R.string.global_route_exceptions, exceptions.size) +
                if (exceptions.isEmpty()) "" else ": " + exceptions.joinToString { it.label }
        }
        refreshExceptionsButton()
        exceptionsButton.setOnClickListener { pickExceptions(exceptions) { refreshExceptionsButton() } }
        root.addView(exceptionsButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })

        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.global_route_title)
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton(R.string.global_route_enable) { _, _ ->
                val d = devices[defaultSpinner.selectedItemPosition]
                val e = devices[exclusiveSpinner.selectedItemPosition]
                val ok = runtime.configureGlobalRoute(
                    d, labels[defaultSpinner.selectedItemPosition],
                    e, labels[exclusiveSpinner.selectedItemPosition],
                    exceptions.toList(), enable = true)
                Toast.makeText(activity,
                    if (ok) R.string.global_route_saved else R.string.global_route_failed,
                    Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(R.string.audio_close, null)
        if (state.enabled) {
            builder.setNeutralButton(R.string.global_route_disable) { _, _ ->
                runtime.setGlobalRouteEnabled(false)
            }
        }
        builder.show()
    }

    private fun statusText(status: String, activePackage: String, enabled: Boolean): String = when {
        !enabled -> activity.getString(R.string.global_route_status_off)
        status == "routing" -> activity.getString(R.string.global_route_status_routing, activePackage)
        status == "satisfied" -> activity.getString(R.string.global_route_status_satisfied)
        status == "backend_required" -> activity.getString(R.string.global_route_status_backend)
        status == "waiting_device" -> activity.getString(R.string.global_route_status_device)
        status.startsWith("error:") ->
            activity.getString(R.string.global_route_status_error, status.removePrefix("error:"))
        else -> activity.getString(R.string.global_route_status_waiting)
    }

    private fun pickExceptions(current: MutableList<GlobalExceptionApp>, done: () -> Unit) {
        val pm = activity.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != activity.packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
        // Selection is keyed by package name so it survives search filtering.
        val selected = current.map { it.packageName }.toMutableSet()
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val search = EditText(activity).apply {
            setHint(R.string.global_route_search_apps)
            setSingleLine(true)
        }
        val list = ListView(activity).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
        }
        var shown = apps
        fun refresh(query: String) {
            val q = query.trim().lowercase()
            shown = if (q.isEmpty()) apps else apps.filter {
                it.second.lowercase().contains(q) || it.first.lowercase().contains(q)
            }
            list.adapter = object : ArrayAdapter<Pair<String, String>>(
                activity, android.R.layout.simple_list_item_multiple_choice, shown) {
                override fun getView(position: Int, convertView: android.view.View?,
                                     parent: android.view.ViewGroup): android.view.View {
                    val view = super.getView(position, convertView, parent) as CheckedTextView
                    val app = shown[position]
                    view.text = app.second
                    return view
                }
            }
            shown.forEachIndexed { i, app -> list.setItemChecked(i, app.first in selected) }
        }
        refresh("")
        list.setOnItemClickListener { _, _, position, _ ->
            val pkg = shown[position].first
            if (!selected.remove(pkg)) selected += pkg
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh(s?.toString().orEmpty())
        })

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(search)
            addView(list, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(360)))
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.global_route_pick_apps)
            .setView(root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                current.clear()
                apps.forEach { app -> if (app.first in selected) current += GlobalExceptionApp(app.first, app.second) }
                done()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
