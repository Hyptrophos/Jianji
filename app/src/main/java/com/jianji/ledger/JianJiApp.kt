package com.jianji.ledger

import android.app.Application
import com.jianji.ledger.capture.AutoCaptureCoordinator

class JianJiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AutoCaptureCoordinator.recoverPendingTransactions(this)
    }
}
