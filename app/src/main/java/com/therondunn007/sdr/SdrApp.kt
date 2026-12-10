package com.therondunn007.sdr

import android.app.Application
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Minimal crash handler: writes a report to Downloads/SdrRadio so Theron
 * can send it. M22: the old getExternalStoragePublicDirectory() write is
 * dead on Android 10+ (scoped storage) — the report now goes through
 * MediaStore Downloads, with getExternalFilesDir() below Android 10, and a
 * write failure is logged instead of swallowed.
 */
class SdrApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val name = "SdrRadio-crash-$ts.txt"
                val report = "SDR Radio v1.0 (code 1) crash $ts\nThread ${t.name}\n${e.stackTraceToString()}\n"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SdrRadio")
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    )
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use {
                            it.write(report.toByteArray(Charsets.UTF_8))
                        }
                    } else {
                        Log.e("SdrApp", "Crash report MediaStore insert failed")
                    }
                } else {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir
                    File(dir, name).writeText(report)
                }
            } catch (writeErr: Exception) {
                Log.e("SdrApp", "Could not write crash report", writeErr)
            }
            try {
                prev?.uncaughtException(t, e)
            } catch (_: Exception) {
            }
        }
    }
}
