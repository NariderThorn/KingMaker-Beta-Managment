package com.statelandledger.app

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File

// The whole app is the web build in assets/ (index.html, style.css, app.js, manifest.json,
// assets/*.png) running inside a single WebView. There's no native UI beyond this -- all game
// logic, state, and persistence live in app.js, using WebView's localStorage for saves.
//
// The one thing JS genuinely can't do on its own is trigger Android's package installer, so
// this activity exposes a small bridge (UpdateBridge, reachable in JS as window.AndroidUpdater)
// that downloads a given APK URL and hands it to the system installer -- the same thing every
// non-Play-Store updater (Epic's launcher, F-Droid, etc.) does under the hood.
//
// A bare WebView also can't open a file picker, save a download or show alert/confirm boxes,
// so FilesBridge (window.AndroidFiles) saves backups and the WebChromeClient below opens the
// file picker for "Load from a backup file" (and shows any alert/confirm natively).
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingDownloadId: Long = -1L
    private var pendingApkFile: File? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    // "Load from a backup file": the picked file goes back to the page's <input type=file>.
    private val pickBackupFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
        filePathCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        filePathCallback = null
    }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            val file = pendingApkFile
            if (id == pendingDownloadId && file != null) {
                installApk(file)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true // required -- the app saves your kingdom via localStorage
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = true
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                // Backups are often labelled octet-stream or text by file managers, so don't
                // filter by type -- the app checks the file's contents itself.
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                return try {
                    pickBackupFile.launch(Intent.createChooser(intent, "Load a kingdom backup"))
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    false
                }
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }
        webView.addJavascriptInterface(UpdateBridge(), "AndroidUpdater")
        webView.addJavascriptInterface(FilesBridge(), "AndroidFiles")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(downloadReceiver)
        } catch (e: Exception) {
            // already unregistered, or never registered -- safe to ignore
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun installApk(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                this,
                "Allow \"install unknown apps\" for this app, then tap Update again.",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(settingsIntent)
            return
        }
        val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(installIntent)
    }

    inner class FilesBridge {
        // When this install happened. The page compares it with the value it saw last time and
        // drops any quick update saved before a newer app was installed.
        @JavascriptInterface
        fun installedAt(): String {
            return try {
                packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
            } catch (e: Exception) {
                ""
            }
        }

        // Saves a kingdom backup. Android 10+: straight into Downloads/Kingdom Ledger.
        // Older phones: opens the share sheet (Drive, email, Files...). Returns a message for the
        // page to show, or "" when the share sheet takes over.
        @JavascriptInterface
        fun saveText(fileName: String, text: String): String {
            val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "kingdom.json" }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Kingdom Ledger")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Downloads isn't available")
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: throw IllegalStateException("couldn't open the file")
                    "Backup saved to Downloads > Kingdom Ledger > $safeName"
                } else {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: throw IllegalStateException("storage isn't available")
                    val file = File(dir, safeName)
                    file.writeText(text, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri(safeName, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runOnUiThread { startActivity(Intent.createChooser(share, "Save or send the backup")) }
                    ""
                }
            } catch (e: Exception) {
                "Could not save the backup: " + (e.message ?: "unknown error")
            }
        }
    }

    inner class UpdateBridge {
        @JavascriptInterface
        fun downloadAndInstall(apkUrl: String) {
            runOnUiThread {
                try {
                    val fileName = "kingdom-ledger-update.apk"
                    val destDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    val destFile = File(destDir, fileName)
                    if (destFile.exists()) destFile.delete()

                    val request = DownloadManager.Request(Uri.parse(apkUrl)).apply {
                        setTitle("Kingdom Ledger update")
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, fileName)
                        setAllowedOverMetered(true)
                        setAllowedOverRoaming(true)
                    }
                    val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    pendingApkFile = destFile
                    pendingDownloadId = downloadManager.enqueue(request)
                    Toast.makeText(this@MainActivity, "Downloading update...", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Update download failed: " + e.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
