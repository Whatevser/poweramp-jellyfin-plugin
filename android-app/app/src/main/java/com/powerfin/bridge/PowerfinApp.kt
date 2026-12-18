package com.powerfin.bridge

import android.app.Application
import com.powerfin.bridge.data.PowerfinDatabase

class PowerfinApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Ensure WAL-mode SQLite schema is initialized before any provider/worker runs.
        PowerfinDatabase.getInstance(this)
    }
}
