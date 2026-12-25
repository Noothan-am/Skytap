package com.skytap.mobile

import android.app.Application
import com.skytap.mobile.controller.SkyTapController

class SkyTapApplication : Application() {
    lateinit var controller: SkyTapController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = SkyTapController(this)
    }
}
