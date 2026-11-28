package com.findmycat.app

import android.app.Application
import java.io.File
import java.util.concurrent.Executors

open class FindMyCatApp : Application() {
    val io = Executors.newSingleThreadExecutor()
    val session: CloudSession by lazy { createSession() }
    open fun createSession() = CloudSession(SecureStore(File(noBackupFilesDir, "cloud-session")))
}
