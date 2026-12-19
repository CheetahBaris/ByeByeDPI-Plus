package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Экспорт текстовых логов/отчётов файлом: запись в cache/logs + шаринг через
 * FileProvider (authority `<package>.fileprovider`, см. AndroidManifest.xml и
 * res/xml/file_paths.xml). Общий хелпер для журнала AI Lab и отчёта
 * StatsActivity — полный текст не режется лимитом Binder EXTRA_TEXT и читается
 * с телефона как обычный .txt.
 */
object ExportUtils {

    /** Пишет текст в cache/logs/<prefix>_<yyyyMMdd_HHmmss>.txt, возвращает файл. */
    fun writeLog(context: Context, prefix: String, text: String): File {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "${prefix}_$stamp.txt")
        file.writeText(text, Charsets.UTF_8)
        return file
    }

    /** Отдаёт файл через ACTION_SEND (chooser). Вызывать из Activity. */
    fun shareFile(context: Context, title: String, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, title))
    }
}