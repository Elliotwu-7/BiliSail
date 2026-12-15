package dev.bilisail.bilisail

import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private var downloadStorage: DownloadStorageHandler? = null
    private var imageExport: ImageExportHandler? = null
    private var windowBrightness: WindowBrightnessHandler? = null
    private var mobileWindow: MobileWindowHandler? = null
    private var carMedia: CarMediaBridge? = null
    private var credentialStorage: CredentialStorageHandler? = null
    private var lkStoreUpdateChecker: LkStoreUpdateChecker? = null
    private var pendingLkStoreUpdate: LkStoreUpdateChecker.UpdatePrompt? = null
    private var lkStoreUpdateDialog: AlertDialog? = null
    private var activityResumed = false

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        downloadStorage = DownloadStorageHandler(this, flutterEngine.dartExecutor.binaryMessenger)
        imageExport = ImageExportHandler(this, flutterEngine.dartExecutor.binaryMessenger)
        windowBrightness = WindowBrightnessHandler(this, flutterEngine.dartExecutor.binaryMessenger)
        mobileWindow = MobileWindowHandler(this, flutterEngine.dartExecutor.binaryMessenger)
        carMedia = CarMediaBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        credentialStorage = CredentialStorageHandler(this, flutterEngine.dartExecutor.binaryMessenger)
        scheduleLkStoreUpdateCheck()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        mobileWindow?.setResumed(true)
        maybeShowPendingLkStoreUpdate()
    }

    override fun onPause() {
        activityResumed = false
        mobileWindow?.setResumed(false)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mobileWindow?.reapplyFullScreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) mobileWindow?.reapplyFullScreen()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        downloadStorage?.onActivityResult(requestCode)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        imageExport?.onPermissionResult(requestCode, grantResults)
        downloadStorage?.onPermissionResult(requestCode)
    }

    override fun onDestroy() {
        dismissLkStoreUpdateDialog()
        super.onDestroy()
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        dismissLkStoreUpdateDialog()
        pendingLkStoreUpdate = null
        lkStoreUpdateChecker = null
        mobileWindow?.close()
        mobileWindow = null
        carMedia?.close()
        carMedia = null
        credentialStorage?.close()
        credentialStorage = null
        windowBrightness?.close()
        windowBrightness = null
        downloadStorage?.close()
        downloadStorage = null
        imageExport?.close()
        imageExport = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    private fun scheduleLkStoreUpdateCheck() {
        val checker = lkStoreUpdateChecker ?: LkStoreUpdateChecker(applicationContext).also {
            lkStoreUpdateChecker = it
        }
        Thread(
            {
                val prompt = checker.checkForUpdate() ?: return@Thread
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    pendingLkStoreUpdate = prompt
                    maybeShowPendingLkStoreUpdate()
                }
            },
            "bilisail.lkstore-update",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun maybeShowPendingLkStoreUpdate() {
        if (!activityResumed || isFinishing || isDestroyed) return
        if (lkStoreUpdateDialog?.isShowing == true) return
        val prompt = pendingLkStoreUpdate ?: return
        val checker = lkStoreUpdateChecker ?: return
        pendingLkStoreUpdate = null
        lkStoreUpdateDialog = LkStoreUpdateChecker.showUpdateDialog(this, prompt) { dismissedVc ->
            checker.markDismissed(dismissedVc)
        }
    }

    private fun dismissLkStoreUpdateDialog() {
        runCatching { lkStoreUpdateDialog?.dismiss() }
        lkStoreUpdateDialog = null
    }
}
