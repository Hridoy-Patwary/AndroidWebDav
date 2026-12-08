package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.DavShareScreen
import com.example.ui.MainViewModel
import com.example.ui.theme.DAVShareTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DAVShareTheme {
                val mainViewModel: MainViewModel = viewModel()
                DavShareScreen(viewModel = mainViewModel)
            }
        }
    }
}
