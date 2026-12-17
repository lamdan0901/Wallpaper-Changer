package com.wallcgz.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.wallcgz.app.ui.theme.WallcgzTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WallpaperScheduler.syncFolderScanSchedule(this)
        enableEdgeToEdge()
        setContent {
            WallcgzTheme {
                WallpaperChangerScreen()
            }
        }
    }
}
