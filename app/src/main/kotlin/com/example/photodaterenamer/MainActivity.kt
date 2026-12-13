package com.example.photodaterenamer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    companion object {
        private const val WORK_NAME = "photo_rename_worker"
        private const val MANUAL_WORK_NAME = "manual_rename_worker"
        private const val MODE_KEY = "rename_mode"
        private const val THEME_KEY = "theme_mode"
    }

    private enum class PendingAction { NONE, START_AUTO, MANUAL_RENAME }

    private lateinit var toggleGroupMode: MaterialButtonToggleGroup
    private lateinit var btnRenameNow: MaterialButton
    private lateinit var btnAutoStart: MaterialButton
    private lateinit var btnAutoStop: MaterialButton
    private lateinit var cardFolder: MaterialCardView
    private lateinit var tvFolderValue: TextView
    private lateinit var actvDateFormat: MaterialAutoCompleteTextView
    private lateinit var tvFormatPreview: TextView
    private lateinit var ivStatusIcon: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var tvStatusHint: TextView
    private lateinit var progressIndicator: LinearProgressIndicator

    private val prefs by lazy { getSharedPreferences(PhotoRenameWorker.PREFS_NAME, MODE_PRIVATE) }
    private lateinit var dateFormatPatterns: Array<String>

    private var isAutoMode = false
    private var autoRunning = false
    private var manualRunning = false
    private var manualStopped = false
    private var lastManualResult: Data? = null
    private var lastManualError: String? = null
    private var pendingAction = PendingAction.NONE
    private var pendingFolderAction = PendingAction.NONE

    // SAF folder picker: user grants write access to the photo folder once
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) { }
            prefs.edit().putString(PhotoRenameWorker.TREE_URI_KEY, uri.toString()).apply()
            updateFolderLabel()
            val action = pendingFolderAction
            pendingFolderAction = PendingAction.NONE
            when (action) {
                PendingAction.MANUAL_RENAME -> ensurePermissionAndRun(PendingAction.MANUAL_RENAME)
                PendingAction.START_AUTO -> ensurePermissionAndRun(PendingAction.START_AUTO)
                else -> {
                    Toast.makeText(this, R.string.folder_selected_toast, Toast.LENGTH_SHORT).show()
                    refreshStatus()
                }
            }
        } else {
            pendingFolderAction = PendingAction.NONE
        }
    }

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val action = pendingAction
            pendingAction = PendingAction.NONE
            if (hasMediaPermission()) {
                when (action) {
                    PendingAction.START_AUTO -> startPeriodicWork()
                    PendingAction.MANUAL_RENAME -> enqueueManualRename()
                    else -> refreshStatus()
                }
            } else {
                lastManualError = null
                showStatus(
                    R.drawable.ic_error, R.color.status_error,
                    getString(R.string.status_no_permission),
                    getString(R.string.status_no_permission_hint)
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(
            prefs.getInt(THEME_KEY, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        toggleGroupMode = findViewById(R.id.toggleGroupMode)
        btnRenameNow = findViewById(R.id.btnRenameNow)
        btnAutoStart = findViewById(R.id.btnAutoStart)
        btnAutoStop = findViewById(R.id.btnAutoStop)
        cardFolder = findViewById(R.id.cardFolder)
        tvFolderValue = findViewById(R.id.tvFolderValue)
        actvDateFormat = findViewById(R.id.actvDateFormat)
        tvFormatPreview = findViewById(R.id.tvFormatPreview)
        ivStatusIcon = findViewById(R.id.ivStatusIcon)
        tvStatus = findViewById(R.id.tvStatus)
        tvStatusHint = findViewById(R.id.tvStatusHint)
        progressIndicator = findViewById(R.id.progressIndicator)

        findViewById<MaterialButton>(R.id.btnTheme).setOnClickListener { showThemeDialog() }

        isAutoMode = prefs.getBoolean(MODE_KEY, false)

        // Restore mode before attaching the listener to avoid a spurious callback
        toggleGroupMode.check(if (isAutoMode) R.id.btnAutoMode else R.id.btnManualMode)
        toggleGroupMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val auto = checkedId == R.id.btnAutoMode
            if (auto == isAutoMode) return@addOnButtonCheckedListener
            isAutoMode = auto
            prefs.edit().putBoolean(MODE_KEY, auto).apply()
            if (!auto) stopPeriodicWork()
            updateModeUI()
        }

        cardFolder.setOnClickListener {
            pendingFolderAction = PendingAction.NONE
            pickFolder.launch(null)
        }
        updateFolderLabel()

        setupDateFormatDropdown()

        btnRenameNow.setOnClickListener {
            if (manualRunning) {
                WorkManager.getInstance(this).cancelUniqueWork(MANUAL_WORK_NAME)
            } else {
                ensurePermissionAndRun(PendingAction.MANUAL_RENAME)
            }
        }

        btnAutoStart.setOnClickListener {
            ensurePermissionAndRun(PendingAction.START_AUTO)
        }

        btnAutoStop.setOnClickListener {
            stopPeriodicWork()
        }

        observeWork()
        updateModeUI()
    }

    private fun showThemeDialog() {
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )
        val labels = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val current = prefs.getInt(THEME_KEY, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val checked = modes.indexOf(current).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                prefs.edit().putInt(THEME_KEY, modes[which]).apply()
                AppCompatDelegate.setDefaultNightMode(modes[which])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setupDateFormatDropdown() {
        dateFormatPatterns = resources.getStringArray(R.array.date_format_patterns)
        val labels = resources.getStringArray(R.array.date_formats)
        actvDateFormat.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        )
        val savedPattern = prefs.getString(PhotoRenameWorker.DATE_FORMAT_KEY, PhotoRenameWorker.DEFAULT_DATE_FORMAT)
        val index = dateFormatPatterns.indexOf(savedPattern).coerceAtLeast(0)
        actvDateFormat.setText(labels[index], false)
        updateFormatPreview(dateFormatPatterns[index])

        actvDateFormat.setOnItemClickListener { _, _, position, _ ->
            val pattern = dateFormatPatterns[position]
            prefs.edit().putString(PhotoRenameWorker.DATE_FORMAT_KEY, pattern).apply()
            updateFormatPreview(pattern)
        }
    }

    private fun updateFormatPreview(pattern: String) {
        val example = try {
            SimpleDateFormat(pattern, Locale.US).format(Date()) + "_DSC_0001.jpg"
        } catch (_: Exception) {
            pattern
        }
        tvFormatPreview.text = getString(R.string.format_preview, example)
    }

    /** Single observer for the manual one-time work; survives mode switches. */
    private fun observeWork() {
        val wm = WorkManager.getInstance(this)

        wm.getWorkInfosForUniqueWorkLiveData(MANUAL_WORK_NAME).observe(this) { infos ->
            val info = infos.firstOrNull { !it.state.isFinished } ?: infos.firstOrNull()
            when (info?.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED -> {
                    manualRunning = true
                    manualStopped = false
                }
                WorkInfo.State.SUCCEEDED -> {
                    manualRunning = false
                    lastManualResult = info.outputData
                    lastManualError = null
                }
                WorkInfo.State.FAILED -> {
                    manualRunning = false
                    lastManualResult = null
                    lastManualError = info.outputData.getString("error")
                        ?: getString(R.string.status_error)
                }
                WorkInfo.State.CANCELLED -> {
                    if (manualRunning) manualStopped = true
                    manualRunning = false
                }
                null -> {
                    manualRunning = false
                }
            }
            if (!isAutoMode) refreshStatus()
        }

        wm.getWorkInfosForUniqueWorkLiveData(WORK_NAME).observe(this) { infos ->
            autoRunning = infos.any { !it.state.isFinished }
            btnAutoStart.isEnabled = !autoRunning
            btnAutoStop.isEnabled = autoRunning
            if (isAutoMode) refreshStatus()
        }
    }

    private fun hasMediaPermission(): Boolean {
        fun granted(p: String) =
            ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                granted(Manifest.permission.READ_MEDIA_IMAGES) ||
                    granted(Manifest.permission.READ_MEDIA_VIDEO) ||
                    granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                granted(Manifest.permission.READ_MEDIA_IMAGES) ||
                    granted(Manifest.permission.READ_MEDIA_VIDEO)
            else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    /** Checks folder + permission, then runs the requested action. */
    private fun ensurePermissionAndRun(action: PendingAction) {
        if (prefs.getString(PhotoRenameWorker.TREE_URI_KEY, null) == null) {
            pendingFolderAction = action
            Toast.makeText(this, R.string.folder_pick_first, Toast.LENGTH_LONG).show()
            pickFolder.launch(null)
            return
        }
        if (hasMediaPermission()) {
            when (action) {
                PendingAction.START_AUTO -> startPeriodicWork()
                PendingAction.MANUAL_RENAME -> enqueueManualRename()
                else -> { }
            }
        } else {
            pendingAction = action
            requestPermissions.launch(requiredPermissions())
        }
    }

    private fun enqueueManualRename() {
        val workRequest = OneTimeWorkRequest.Builder(PhotoRenameWorker::class.java)
            .setInputData(Data.Builder().putInt("DELAY_SECONDS", 2).build())
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            MANUAL_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            workRequest
        )
        manualRunning = true
        manualStopped = false
        refreshStatus()
    }

    private fun startPeriodicWork() {
        val workRequest = PeriodicWorkRequest.Builder(PhotoRenameWorker::class.java, 15, TimeUnit.MINUTES)
            .setInputData(Data.Builder().putInt("DELAY_SECONDS", 8).build())
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )
        autoRunning = true
        btnAutoStart.isEnabled = false
        btnAutoStop.isEnabled = true
        refreshStatus()
    }

    private fun stopPeriodicWork() {
        WorkManager.getInstance(this).cancelUniqueWork(WORK_NAME)
        autoRunning = false
        btnAutoStart.isEnabled = true
        btnAutoStop.isEnabled = false
    }

    private fun updateModeUI() {
        btnRenameNow.visibility = if (isAutoMode) View.GONE else View.VISIBLE
        btnAutoStart.visibility = if (isAutoMode) View.VISIBLE else View.GONE
        btnAutoStop.visibility = if (isAutoMode) View.VISIBLE else View.GONE
        btnAutoStart.isEnabled = !autoRunning
        btnAutoStop.isEnabled = autoRunning
        refreshStatus()
    }

    private fun updateFolderLabel() {
        val tree = prefs.getString(PhotoRenameWorker.TREE_URI_KEY, null)
        tvFolderValue.text = if (tree != null) {
            try {
                DocumentsContract.getTreeDocumentId(Uri.parse(tree))
                    .substringAfterLast(':')
                    .ifBlank { getString(R.string.folder_selected_toast) }
            } catch (_: Exception) {
                getString(R.string.folder_selected_toast)
            }
        } else {
            getString(R.string.folder_not_selected)
        }
    }

    private fun refreshStatus() {
        progressIndicator.visibility = View.GONE
        if (isAutoMode) {
            val tree = prefs.getString(PhotoRenameWorker.TREE_URI_KEY, null)
            when {
                tree == null -> showStatus(
                    R.drawable.ic_warning, R.color.status_warning,
                    getString(R.string.status_no_folder),
                    getString(R.string.status_no_folder_hint)
                )
                autoRunning -> showStatus(
                    R.drawable.ic_check_circle, R.color.status_success,
                    getString(R.string.status_auto_active),
                    getString(R.string.status_auto_active_hint)
                )
                else -> showStatus(
                    R.drawable.ic_info, R.color.on_surface_variant,
                    getString(R.string.status_auto_stopped),
                    getString(R.string.status_auto_stopped_hint)
                )
            }
            return
        }

        when {
            manualRunning -> {
                progressIndicator.visibility = View.VISIBLE
                showStatus(
                    R.drawable.ic_autorenew, R.color.brand_primary,
                    getString(R.string.status_renaming),
                    getString(R.string.status_renaming_hint)
                )
            }
            lastManualError != null -> showStatus(
                R.drawable.ic_error, R.color.status_error,
                getString(R.string.status_error), lastManualError!!
            )
            lastManualResult != null -> showManualResult(lastManualResult!!)
            manualStopped -> showStatus(
                R.drawable.ic_info, R.color.on_surface_variant,
                getString(R.string.status_stopped),
                getString(R.string.status_stopped_hint)
            )
            else -> showStatus(
                R.drawable.ic_info, R.color.brand_primary,
                getString(R.string.status_ready),
                getString(R.string.status_ready_hint)
            )
        }
    }

    private fun showManualResult(output: Data) {
        val permGranted = output.getBoolean("perm_granted", true)
        val found = output.getInt("found_count", 0)
        val renamed = output.getInt("renamed_count", 0)
        val skipped = output.getInt("skipped_count", 0)
        val noExif = output.getInt("no_exif_count", 0)
        val failed = output.getInt("failed_count", 0)

        when {
            !permGranted -> showStatus(
                R.drawable.ic_error, R.color.status_error,
                getString(R.string.status_no_permission),
                getString(R.string.status_no_permission_hint)
            )
            found == 0 -> showStatus(
                R.drawable.ic_info, R.color.on_surface_variant,
                getString(R.string.status_no_files),
                getString(R.string.status_no_files_hint)
            )
            else -> {
                val hint = if (failed > 0) {
                    output.getString("last_error") ?: getString(R.string.status_failed, failed)
                } else {
                    buildString {
                        if (skipped > 0) append(getString(R.string.status_skipped, skipped))
                        if (noExif > 0) {
                            if (isNotEmpty()) append(" · ")
                            append(getString(R.string.status_no_exif, noExif))
                        }
                    }
                }
                val icon = if (failed > 0) R.drawable.ic_warning else R.drawable.ic_check_circle
                val tint = if (failed > 0) R.color.status_warning else R.color.status_success
                showStatus(icon, tint, getString(R.string.status_result, found, renamed), hint)
            }
        }
    }

    private fun showStatus(iconRes: Int, tintRes: Int, title: String, hint: String) {
        ivStatusIcon.setImageResource(iconRes)
        ivStatusIcon.imageTintList = ContextCompat.getColorStateList(this, tintRes)
        tvStatus.text = title
        tvStatusHint.text = hint
        tvStatusHint.visibility = if (hint.isBlank()) View.GONE else View.VISIBLE
    }
}