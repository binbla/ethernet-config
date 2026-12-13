package com.ethconfig.app.ui

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import com.ethconfig.app.data.ProfileStorage
import com.ethconfig.app.net.EthernetHelper
import com.ethconfig.app.ui.screens.MainScreen
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: MainViewModel

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == 1001) {
            viewModel.onShizukuPermissionResult(grantResult == PackageManager.PERMISSION_GRANTED)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val ethernetHelper = EthernetHelper(this)
        val profileStorage = ProfileStorage(this)

        viewModel = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return MainViewModel(applicationContext, ethernetHelper, profileStorage) as T
            }
        })[MainViewModel::class.java]

        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(viewModel)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStatus()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        super.onDestroy()
    }
}
