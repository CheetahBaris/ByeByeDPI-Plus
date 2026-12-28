package io.github.romanvht.byedpi.utility

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import io.github.romanvht.byedpi.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

/**
 * Диалоги in-app обновлений: автопроверка при запуске (MainActivity) и ручная
 * проверка из настроек. Одна реализация — поведение двух точек входа не
 * разъезжается. Все публичные функции ждут вызова из корутины main-потока.
 */
object UpdateDialogs {

    private const val TAG = "UpdateDialogs"

    /** Сводка «что нового» при запуске после обновления (в т.ч. ручного). */
    suspend fun showWhatsNewAfterUpdate(activity: ComponentActivity, prefs: SharedPreferences) {
        val current = UpdateChecker.currentVersion()
        val lastSeen = prefs.getStringNotNull("last_seen_version", "")
        if (lastSeen == current) return
        prefs.edit { putString("last_seen_version", current) }
        if (lastSeen.isEmpty()) return // первый запуск после introducing фичи — без диалога
        val changelog = UpdateChecker.changelogForVersion(current) ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        showScrollableDialog(
            activity,
            activity.getString(R.string.whats_new_title, current),
            changelog,
        )
    }

    /** Автопроверка при запуске: диалог только при новой версии и пока её не скрывали. */
    suspend fun showUpdateAvailable(activity: ComponentActivity, prefs: SharedPreferences) {
        val update =
            (UpdateChecker.checkWithResult() as? UpdateChecker.CheckResult.Available)?.update ?: return
        if (update.version == prefs.getString("update_dismissed_version", null)) return
        if (activity.isFinishing || activity.isDestroyed) return
        showUpdateDialog(activity, prefs, update)
    }

    /** Ручная проверка из настроек: прогресс-диалог + явный ответ на любой исход. */
    suspend fun checkManually(activity: ComponentActivity, prefs: SharedPreferences) {
        val progress = AlertDialog.Builder(activity)
            .setTitle(R.string.update_checking_title)
            .setView(ProgressBar(activity).apply { isIndeterminate = true })
            .setCancelable(false)
            .create()
        progress.show()
        try {
            when (val result = UpdateChecker.checkWithResult()) {
                is UpdateChecker.CheckResult.Available -> {
                    progress.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showUpdateDialog(activity, prefs, result.update)
                    }
                }

                UpdateChecker.CheckResult.UpToDate -> {
                    progress.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AlertDialog.Builder(activity)
                            .setTitle(R.string.update_up_to_date_title)
                            .setMessage(
                                activity.getString(
                                    R.string.update_up_to_date_message,
                                    UpdateChecker.currentVersion(),
                                )
                            )
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }

                is UpdateChecker.CheckResult.Failed -> {
                    progress.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showCheckFailed(activity, result.error)
                    }
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.w(TAG, "Manual update check failed", exception)
        } finally {
            runCatching { progress.dismiss() }
        }
    }

    // ---- internals ----

    private fun showCheckFailed(activity: ComponentActivity, error: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_failed_title)
            .setMessage(error)
            .setNeutralButton(R.string.update_open_release) { _, _ ->
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.releasesUrl))
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showUpdateDialog(
        activity: ComponentActivity,
        prefs: SharedPreferences,
        update: UpdateChecker.AppUpdate,
    ) {
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available_title, update.version))
            .setView(buildScrollableText(activity, update.changelog))
            .setNegativeButton(R.string.update_dismiss) { _, _ ->
                prefs.edit { putString("update_dismissed_version", update.version) }
            }
            .setPositiveButton(R.string.update_download) { _, _ -> installUpdate(activity, update) }
            .show()
    }

    private fun installUpdate(activity: ComponentActivity, update: UpdateChecker.AppUpdate) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(activity, R.string.update_install_permission, Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}"),
                ),
            )
            return
        }

        val progressText = TextView(activity).apply {
            setPadding(
                (24 * activity.resources.displayMetrics.density).toInt(),
                (16 * activity.resources.displayMetrics.density).toInt(),
                (24 * activity.resources.displayMetrics.density).toInt(),
                (16 * activity.resources.displayMetrics.density).toInt(),
            )
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.update_downloading)
            .setView(progressText)
            .setCancelable(false)
            .create()
        dialog.show()

        activity.lifecycleScope.launch {
            try {
                val file = UpdateChecker.download(activity, update) { percent ->
                    activity.runOnUiThread {
                        progressText.text =
                            activity.getString(R.string.update_downloading_progress, percent)
                    }
                }
                dialog.dismiss()
                openInstaller(activity, file)
            } catch (exception: Exception) {
                Log.e(TAG, "Update download failed", exception)
                // Недокачанный файл не должен занимать память.
                UpdateChecker.cleanDownloadedApks(activity)
                dialog.dismiss()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showUpdateError(activity, update, exception.message ?: "")
                }
            }
        }
    }

    private fun openInstaller(activity: ComponentActivity, file: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
        } catch (exception: Exception) {
            Log.e(TAG, "Failed to open installer", exception)
        }
    }

    private fun showUpdateError(
        activity: ComponentActivity,
        update: UpdateChecker.AppUpdate,
        error: String,
    ) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_failed_title)
            .setMessage(error)
            .setNeutralButton(R.string.update_open_release) { _, _ ->
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.releaseUrl)))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showScrollableDialog(activity: ComponentActivity, title: String, body: String) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(buildScrollableText(activity, body))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun buildScrollableText(activity: ComponentActivity, text: String): View {
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val textView = TextView(activity).apply {
            this.text = text
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        return ScrollView(activity).apply { addView(textView) }
    }
}