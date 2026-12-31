package com.atlas.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import com.atlas.app.ui.AtlasApp
import com.atlas.app.ui.theme.AtlasTheme

class MainActivity : FragmentActivity() {
  private val viewModel: AtlasViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      AtlasTheme {
        AtlasApp(viewModel)
      }
    }
  }
}
