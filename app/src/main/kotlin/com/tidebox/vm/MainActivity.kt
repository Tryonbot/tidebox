package com.tidebox.vm

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tidebox.vm.ui.TideBoxApp
import com.tidebox.vm.ui.theme.TideBoxTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TideBoxTheme {
                TideBoxApp()
            }
        }
    }
}
