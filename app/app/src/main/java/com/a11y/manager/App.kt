package com.a11y.manager

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        ShizukuHelper.init()
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
