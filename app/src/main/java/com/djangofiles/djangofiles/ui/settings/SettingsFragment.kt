package com.djangofiles.djangofiles.ui.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavOptions
import androidx.navigation.fragment.findNavController
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import androidx.work.WorkManager
import com.djangofiles.djangofiles.R
import com.djangofiles.djangofiles.api.FeedbackApi
import com.djangofiles.djangofiles.db.Server
import com.djangofiles.djangofiles.db.ServerDao
import com.djangofiles.djangofiles.db.ServerDatabase
import com.djangofiles.djangofiles.db.ServerRepository
import com.djangofiles.djangofiles.work.enqueueWorkRequest
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : PreferenceFragmentCompat() {

    private lateinit var dao: ServerDao

    private var renderedUrls: List<String>? = null
    private var renderedSavedUrl: String? = null

    private val navController by lazy { findNavController() }

    override fun onStart() {
        super.onStart()
        Log.d("Settings[onStart]", "onStart: $arguments")
        if (arguments?.getBoolean("hide_bottom_nav") == true) {
            Log.d("Settings[onStart]", "BottomNavigationView = View.GONE")
            requireActivity().findViewById<BottomNavigationView>(R.id.bottom_nav).visibility =
                View.GONE
        }
    }

    override fun onStop() {
        Log.d("Login[onStop]", "onStop - Show UI")
        requireActivity().findViewById<BottomNavigationView>(R.id.bottom_nav).visibility =
            View.VISIBLE
        super.onStop()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServerRepository.servers.collect { servers ->
                    Log.d("SettingsFragment", "servers emitted: ${servers.size}")
                    populateServerList(servers)
                }
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            Log.d("ViewCompat", "top: ${bars.top}")
            v.updatePadding(top = bars.top)

            if (arguments?.getBoolean("hide_bottom_nav") == true) {
                Log.d("ViewCompat", "bottom: ${bars.bottom}")
                v.updatePadding(bottom = bars.bottom)
            }
            insets
        }
    }

    @SuppressLint("BatteryLife")
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        Log.d("SettingsFragment", "rootKey: $rootKey")
        setPreferencesFromResource(R.xml.preferences, rootKey)

        val ctx = requireContext()

        // Start Destination
        val startDestination = findPreference<ListPreference>("start_destination")
        startDestination?.summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()

        // Files Per Page
        val filesPerPage = preferenceManager.sharedPreferences?.getInt("files_per_page", 30)
        Log.d("onCreatePreferences", "filesPerPage: $filesPerPage")
        val seekBar = findPreference<SeekBarPreference>("files_per_page")
        seekBar?.summary = "Current Value: $filesPerPage"
        seekBar?.apply {
            setOnPreferenceChangeListener { pref, newValue ->
                val intValue = (newValue as Int)
                var stepped = ((intValue + 2) / 5) * 5
                if (stepped < 10) stepped = 10
                Log.d("onCreatePreferences", "stepped: $stepped")
                value = stepped
                pref.summary = "Current Value: $stepped"
                false
            }
        }

        // Update Interval
        val workInterval = findPreference<ListPreference>("work_interval")
        updateWorkIntervalSettings(workInterval?.value)
        workInterval?.summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        workInterval?.setOnPreferenceChangeListener { _, newValue ->
            Log.d("work_interval", "newValue: ${newValue as String}")
            updateWorkIntervalSettings(newValue)
            ctx.updateWorkManager(newValue, workInterval.value)
        }

        // Updates on Metered Connection
        val workMeteredPref = findPreference<SwitchPreferenceCompat>("work_metered")
        workMeteredPref?.setOnPreferenceChangeListener { _, newValue ->
            Log.d("work_metered", "newValue: $newValue")
            val result = newValue as Boolean
            Log.d("work_metered", "result: $result")
            workMeteredPref.isChecked = result
            ctx.enqueueWorkRequest()
            false
        }

        // Background Restriction
        Log.i("onCreatePreferences", "ctx.packageName: ${ctx.packageName}")
        val pm = ctx.getSystemService(PowerManager::class.java)
        val batteryRestrictedButton = findPreference<Preference>("battery_unrestricted")
        fun checkBackground(): Boolean {
            val isIgnoring = pm.isIgnoringBatteryOptimizations(ctx.packageName)
            Log.i("onCreatePreferences", "isIgnoring: $isIgnoring")
            if (isIgnoring) {
                Log.i("onCreatePreferences", "DISABLING BACKGROUND BUTTON")
                batteryRestrictedButton?.setSummary("Permission Already Granted")
                batteryRestrictedButton?.isEnabled = false
            }
            return isIgnoring
        }
        checkBackground()
        batteryRestrictedButton?.setOnPreferenceClickListener {
            Log.d("onCreatePreferences", "batteryRestrictedButton?.setOnPreferenceClickListener")
            if (!checkBackground()) {
                val uri = "package:${ctx.packageName}".toUri()
                Log.d("onCreatePreferences", "uri: $uri")
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = uri
                }
                Log.d("onCreatePreferences", "intent: $intent")
                startActivity(intent)
            }
            false
        }

        // Add Server Button
        findPreference<Preference>("add_server_btn")?.setOnPreferenceClickListener {
            Log.d("onCreatePreferences", "addServerBtn: $it")
            navController.navigate(R.id.nav_item_settings_action_login)
            false
        }

        // Server List
        dao = ServerDatabase.getInstance(ctx).serverDao()
        buildServerList()

        // Widget Settings
        findPreference<Preference>("open_widget_settings")?.setOnPreferenceClickListener {
            Log.d("open_widget_settings", "setOnPreferenceClickListener")
            navController.navigate(R.id.nav_action_settings_widget, arguments)
            false
        }

        // Toggle Analytics
        val analyticsEnabled = findPreference<SwitchPreferenceCompat>("analytics_enabled")
        analyticsEnabled?.setOnPreferenceChangeListener { _, newValue ->
            Log.d("analyticsEnabled", "analytics_enabled: $newValue")
            ctx.toggleAnalytics(analyticsEnabled, newValue)
            false
        }

        // Toggle Crashlytics
        val crashlyticsEnabled = findPreference<SwitchPreferenceCompat>("crashlytics_enabled")
        crashlyticsEnabled?.setOnPreferenceChangeListener { _, newValue ->
            Log.d("crashlyticsEnabled", "crashlytics_enabled: $newValue")
            ctx.toggleCrashlytics(crashlyticsEnabled, newValue)
            false
        }

        // Send Feedback
        val sendFeedback = findPreference<Preference>("send_feedback")
        sendFeedback?.setOnPreferenceClickListener {
            Log.d("sendFeedback", "setOnPreferenceClickListener")
            ctx.showFeedbackDialog()
            false
        }

        // Show App Info
        findPreference<Preference>("app_info")?.setOnPreferenceClickListener {
            Log.d("app_info", "showAppInfoDialog")
            ctx.showAppInfoDialog()
            false
        }

        // Privacy Policy
        findPreference<Preference>("privacy_policy")?.setOnPreferenceClickListener {
            Log.d("privacy_policy", "setOnPreferenceClickListener")
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    "https://github.com/django-files/android-client/blob/master/PRIVACY.md".toUri()
                )
            )
            false
        }

        // Open App Settings
        findPreference<Preference>("android_settings")?.setOnPreferenceClickListener {
            Log.d("android_settings", "setOnPreferenceClickListener")
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", ctx.packageName, null)
            }
            startActivity(intent)
            false
        }
    }

    private fun buildServerList(force: Boolean = false) {
        populateServerList(ServerRepository.servers.value, force)
    }

    private fun populateServerList(servers: List<Server>, force: Boolean = false) {
        val savedUrl = preferenceManager.sharedPreferences?.getString("saved_url", "")
        // Rows only render the url plus the active highlight, so a write that touches
        // token, stats or active alone must not tear down and rebuild every row.
        val urls = servers.map { it.url }
        if (!force && urls == renderedUrls && savedUrl == renderedSavedUrl) {
            Log.d("populateServerList", "UNCHANGED - SKIP")
            return
        }
        renderedUrls = urls
        renderedSavedUrl = savedUrl
        Log.d("populateServerList", "servers: $servers")

        val category = findPreference<PreferenceCategory>("server_list") ?: return
        category.removeAll()

        Log.d("populateServerList", "savedUrl: $savedUrl")

        servers.forEach { server ->
            val pref = ServerPreference(
                requireContext(),
                server = server,
                onEdit = { s -> activateServer(s, savedUrl) },
                onDelete = { s -> requireContext().showDeleteDialog(s) },
                savedUrl = savedUrl
            )
            category.addPreference(pref)
        }
    }

    private fun activateServer(server: Server, savedUrl: String?) {
        Log.d("activateServer", "server.url: ${server.url}")
        // Rows are not rebuilt when only the token changes, so resolve it live instead
        // of trusting the token captured when this row was rendered.
        val token = ServerRepository.servers.value.firstOrNull { it.url == server.url }?.token
            ?: server.token
        Log.d("activateServer", "server.token: $token")
        if (server.url == savedUrl) {
            Log.d("activateServer", "server ALREADY ACTIVE - RETURN")
            return
        }
        preferenceManager.sharedPreferences?.edit()?.apply {
            putString("saved_url", server.url)
            putString("auth_token", token)
            apply()
        }
        // Only SharedPreferences changed here, so Room emits nothing. Force a re-render so
        // the active highlight and the captured savedUrl in each row move to the new server.
        buildServerList(force = true)
    }

    private fun updateWorkIntervalSettings(selectedValue: String?) {
        Log.d("updateWorkIntervalSettings", "selectedValue: $selectedValue")
        if (selectedValue != null) {
            val enabled = selectedValue != "0"
            Log.d("updateWorkIntervalSettings", "enabled: $enabled")
            findPreference<SwitchPreferenceCompat>("work_metered")?.isEnabled = enabled
        }
    }

    private fun Context.updateWorkManager(newValue: String?, curValue: String? = null): Boolean {
        Log.i("updateWorkManager", "newValue: $newValue - curValue: $curValue")
        if (newValue.isNullOrEmpty()) {
            Log.w("updateWorkManager", "newValue.isNullOrEmpty() - false")
            return false
        } else if (curValue == newValue) {
            Log.i("updateWorkManager", "curValue == newValue - false")
            return false
        } else {
            Log.d("updateWorkManager", "ELSE - RESCHEDULING WORK - true")
            if (newValue == "0" || newValue.toLongOrNull() == null) {
                Log.i("updateWorkManager", "DISABLING WORK - newValue is 0 or null")
                WorkManager.getInstance(this).cancelUniqueWork("daily_worker")
                return true
            } else {
                enqueueWorkRequest(newValue)
                return true
            }
        }
    }

//    fun Context.updateWorkManager(listPref: ListPreference, newValue: Any): Boolean {
//        Log.d("updateWorkManager", "listPref: ${listPref.value} - newValue: $newValue")
//        val value = newValue as? String
//        Log.d("updateWorkManager", "String value: $value")
//        if (value.isNullOrEmpty()) {
//            Log.w("updateWorkManager", "NULL OR EMPTY - false")
//            return false
//        } else if (listPref.value == value) {
//            Log.i("updateWorkManager", "NO CHANGE - false")
//            return false
//        } else {
//            Log.i("updateWorkManager", "RESCHEDULING WORK - true")
//            val interval = value.toLongOrNull()
//            Log.i("updateWorkManager", "interval: $interval")
//            if (interval == null || interval == 0L) {
//                Log.i("updateWorkManager", "DISABLING WORK")
//                WorkManager.getInstance(this).cancelUniqueWork("daily_worker")
//                return true
//            } else {
//                val newRequest =
//                    PeriodicWorkRequestBuilder<DailyWorker>(interval, TimeUnit.MINUTES)
//                        .setInitialDelay(1, TimeUnit.MINUTES)
//                        .setConstraints(DAILY_WORKER_CONSTRAINTS)
//                        .build()
//                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
//                    "daily_worker",
//                    ExistingPeriodicWorkPolicy.REPLACE,
//                    newRequest
//                )
//                return true
//            }
//        }
//    }

    fun Context.toggleAnalytics(switchPreference: SwitchPreferenceCompat, newValue: Any) {
        Log.d("toggleAnalytics", "newValue: $newValue")
        if (newValue as Boolean) {
            Log.d("toggleAnalytics", "ENABLE Analytics")
            Firebase.analytics.setAnalyticsCollectionEnabled(true)
            switchPreference.isChecked = true
        } else {
            Log.d("toggleAnalytics", "DISABLE Analytics")
            Firebase.analytics.logEvent("disable_analytics", null)
            Firebase.analytics.setAnalyticsCollectionEnabled(false)
            switchPreference.isChecked = false
        }
    }

    fun Context.toggleCrashlytics(switchPreference: SwitchPreferenceCompat, newValue: Any) {
        Log.d("toggleCrashlytics", "newValue: $newValue")
        if (newValue as Boolean) {
            Log.d("toggleCrashlytics", "ENABLE Crashlytics")
            FirebaseCrashlytics.getInstance().isCrashlyticsCollectionEnabled = true
            switchPreference.isChecked = true
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("Please Reconsider")
                .setMessage("Reports are only sent when the app crashes. This helps fix bugs and no personal data is sent.")
                .setPositiveButton("Disable Anyway") { _, _ ->
                    Log.d("toggleCrashlytics", "DISABLE Crashlytics")
                    Firebase.analytics.logEvent("disable_crashlytics", null)
                    FirebaseCrashlytics.getInstance().isCrashlyticsCollectionEnabled = false
                    switchPreference.isChecked = false
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun Context.showDeleteDialog(server: Server) {
        MaterialAlertDialogBuilder(this, R.style.AlertDialogTheme)
            .setTitle("Delete Server?")
            .setIcon(R.drawable.md_delete_24px)
            .setMessage("Are you sure you want to delete this server?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    val servers = withContext(Dispatchers.IO) {
                        dao.delete(server)
                        val remaining = dao.getAll()
                        remaining.firstOrNull()?.let { dao.activate(it.url) }
                        remaining
                    }
                    if (servers.isEmpty()) {
                        Log.d("showDeleteDialog", "NO SERVERS - LOCK OUT")
                        // TODO: Confirm this removes history and locks user to login
                        preferenceManager.sharedPreferences?.edit {
                            putString("saved_url", "")
                            putString("auth_token", "")
                        }
                        navController.navigate(
                            R.id.nav_item_login, null, NavOptions.Builder()
                                .setPopUpTo(navController.graph.id, true)
                                .build()
                        )
                        return@launch
                    }
                    Log.d("showDeleteDialog", "ACTIVATE FIRST SERVER")
                    val newServer = servers.first()
                    Log.d("showDeleteDialog", "newServer: $newServer")
                    preferenceManager.sharedPreferences?.edit {
                        putString("saved_url", newServer.url)
                        putString("auth_token", newServer.token)
                    }
                    // `servers` was read before dao.activate ran, so re-render off the live
                    // cache instead. This runs after the saved_url write above, so it is the
                    // last render and cannot be overwritten by an in flight Room emission.
                    buildServerList(force = true)
                }
            }
            .show()
    }

    private fun Context.showFeedbackDialog() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.dialog_feedback, null)

        val input = view.findViewById<EditText>(R.id.feedback_input)
        val websiteLink = view.findViewById<TextView>(R.id.website_link)
        val githubLink = view.findViewById<TextView>(R.id.github_link)

        websiteLink.paint?.isUnderlineText = true
        websiteLink.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, websiteLink.tag.toString().toUri()))
        }
        githubLink.paint?.isUnderlineText = true
        githubLink.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, githubLink.tag.toString().toUri()))
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Send", null)
            .create()

        dialog.setOnShowListener {
            val sendButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            sendButton.setOnClickListener {
                sendButton.isEnabled = false
                val message = input.text.toString().trim()
                Log.d("showFeedbackDialog", "message: $message")
                if (message.isNotEmpty()) {
                    val api = FeedbackApi(this)
                    lifecycleScope.launch {
                        val response = withContext(Dispatchers.IO) { api.sendFeedback(message) }
                        Log.d("showFeedbackDialog", "response: $response")
                        val msg = if (response.isSuccessful) {
                            findPreference<Preference>("send_feedback")?.isEnabled = false
                            dialog.dismiss()
                            "Feedback Sent. Thank You!"
                        } else {
                            sendButton.isEnabled = true
                            val params = Bundle().apply {
                                putString("message", response.message())
                                putString("code", response.code().toString())
                            }
                            Firebase.analytics.logEvent("feedback_failed", params)
                            "Error: ${response.code()}"
                        }
                        Log.d("showFeedbackDialog", "msg: $msg")
                        Toast.makeText(this@showFeedbackDialog, msg, Toast.LENGTH_LONG).show()
                    }
                } else {
                    sendButton.isEnabled = true
                    input.error = "Feedback is Required"
                }
            }
            // NOTE: Since were not showing keyboard (below) do not the focus field?
            // input.requestFocus()
        }
        // NOTE: Keyboard can cover the bottom of dialog on small (1280px) devices
        //dialog.showKeyboard()
        dialog.show()
    }

    private fun Context.showAppInfoDialog() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.dialog_app_info, null)

        val appId = view.findViewById<TextView>(R.id.app_identifier)
        val versionName = view.findViewById<TextView>(R.id.version_name)
        val githubLink = view.findViewById<TextView>(R.id.github_link)
        val websiteLink = view.findViewById<TextView>(R.id.website_link)

        githubLink.paint?.isUnderlineText = true
        githubLink.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, githubLink.tag.toString().toUri()))
        }
        websiteLink.paint?.isUnderlineText = true
        websiteLink.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, websiteLink.tag.toString().toUri()))
        }

        val packageInfo = this.packageManager.getPackageInfo(this.packageName, 0)
        val formattedVersion = getString(
            R.string.version_code_string,
            packageInfo.versionName,
            PackageInfoCompat.getLongVersionCode(packageInfo).toString()
        )
        Log.d("showAppInfoDialog", "formattedVersion: $formattedVersion")

        appId.text = this.packageName
        versionName.text = formattedVersion

        MaterialAlertDialogBuilder(this)
            .setView(view)
            .setNegativeButton("Close", null)
            .create()
            .show()
    }
}

//val pm = ctx.getSystemService(PowerManager::class.java)
//val isIgnoring = pm.isIgnoringBatteryOptimizations(packageName)
//Log.d("Main[onCreate]", "isIgnoring: $isIgnoring")
//val batteryRestrictedButton = findPreference<Preference>("battery_unrestricted")
//val category = findPreference<PreferenceCategory>("app_options")
//if (batteryRestrictedButton != null && isIgnoring) {
//    Log.i("Main[onCreate]", "REMOVING IT")
//    category?.removePreference(batteryRestrictedButton)
//}
//batteryRestrictedButton?.setOnPreferenceClickListener {
//    val uri = "package:$packageName".toUri()
//    Log.i("Main[onCreate]", "uri: $uri")
//    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
//        data = uri
//    }
//    Log.i("Main[onCreate]", "intent: $intent")
//    startActivity(intent)
//    false
//}
