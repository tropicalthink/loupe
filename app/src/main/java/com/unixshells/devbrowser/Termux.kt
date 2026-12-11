package com.unixshells.devbrowser

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.widget.Toast
import org.json.JSONArray

/** Runs shell commands in Termux through its RUN_COMMAND intent. */
object Termux {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val PREFIX = "/data/data/com.termux/files"

    fun isInstalled(activity: Activity) = try {
        activity.packageManager.getPackageInfo(PACKAGE, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun recent(prefs: SharedPreferences): List<String> = try {
        val a = JSONArray(prefs.getString("termux_recent", "[]"))
        (0 until a.length()).map { a.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }

    private fun remember(prefs: SharedPreferences, cmd: String) {
        val list = (listOf(cmd) + recent(prefs).filter { it != cmd }).take(10)
        prefs.edit().putString("termux_recent", JSONArray(list).toString()).apply()
    }

    fun open(activity: Activity) {
        activity.packageManager.getLaunchIntentForPackage(PACKAGE)?.let { activity.startActivity(it) }
            ?: Toast.makeText(activity, "Termux is not installed", Toast.LENGTH_LONG).show()
    }

    /** Returns false if Termux is missing or the permission had to be requested first. */
    fun run(activity: Activity, prefs: SharedPreferences, cmd: String): Boolean {
        if (!isInstalled(activity)) {
            Toast.makeText(activity, "Termux is not installed", Toast.LENGTH_LONG).show()
            return false
        }
        if (activity.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(activity, "Allow Termux access, then run the command again", Toast.LENGTH_LONG).show()
            activity.requestPermissions(arrayOf(PERMISSION), 42)
            return false
        }
        val intent = Intent("com.termux.RUN_COMMAND")
            .setClassName(PACKAGE, "com.termux.app.RunCommandService")
            .putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/usr/bin/bash")
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", cmd))
            .putExtra("com.termux.RUN_COMMAND_WORKDIR", "$PREFIX/home")
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
            .putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
        return try {
            activity.startService(intent)
            remember(prefs, cmd)
            Toast.makeText(activity, "Running in Termux: $cmd", Toast.LENGTH_SHORT).show()
            true
        } catch (e: Exception) {
            Toast.makeText(activity,
                "Termux refused. Set allow-external-apps=true in ~/.termux/termux.properties",
                Toast.LENGTH_LONG).show()
            false
        }
    }
}
