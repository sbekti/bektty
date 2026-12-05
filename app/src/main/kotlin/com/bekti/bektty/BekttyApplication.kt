package com.bekti.bektty

import android.app.Application
import android.os.Build
import com.bekti.bektty.data.Vault
import com.bekti.bektty.diag.DiagnosticsLog
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.Sessions
import com.bekti.bektty.session.Tailnet
import java.io.File

class BekttyApplication : Application() {
    val vault by lazy { Vault(this) }
    val sessions by lazy { Sessions(this, vault) }

    override fun onCreate() {
        super.onCreate()
        DiagnosticsLog.start(File(getExternalFilesDir(null) ?: filesDir, "logs"))
        val log = Logger("app")
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        log.info("start: BekTTY $version, Android SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}")
        Tailnet.start(this, vault.settings)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            DiagnosticsLog.crash(thread, error)
            previous?.uncaughtException(thread, error)
        }
    }
}
