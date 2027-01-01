package com.atlas.app

import android.app.Application
import com.atlas.app.data.AtlasRepository

class AtlasApplication : Application() {
  lateinit var repository: AtlasRepository
    private set
  lateinit var uploadManager: AtlasUploadManager
    private set

  override fun onCreate() {
    super.onCreate()
    AtlasAppContext.init(this)
    repository = AtlasRepository(this)
    uploadManager = AtlasUploadManager(this, repository)
  }
}
