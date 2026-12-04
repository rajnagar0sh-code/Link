package com.example

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.navigation.FolioDeskApp

class MainActivity : ComponentActivity() {

    private lateinit var container: WorkspaceContainer
    private var incomingExternalPdfUri by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        container = WorkspaceContainer(applicationContext)
        extractViewPdfUri(intent)?.let { incomingExternalPdfUri = it }

        setContent {
            FolioDeskApp(
                container = container,
                initialExternalPdfUri = incomingExternalPdfUri,
                onConsumeExternalUri = { incomingExternalPdfUri = null }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractViewPdfUri(intent)?.let { incomingExternalPdfUri = it }
    }

    private fun extractViewPdfUri(intent: Intent?): Uri? {
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            return intent.data
        }
        return null
    }
}
