package com.atlas.app

import android.app.Application

class AtlasApplication : Application() {
  override fun onCreate() {
    super.onCreate()
    AtlasAppContext.init(this)
  }
}
