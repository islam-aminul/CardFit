package `in`.firm.consultancy.bayaan.cardfit

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import `in`.firm.consultancy.bayaan.cardfit.data.ScratchFiles
import `in`.firm.consultancy.bayaan.cardfit.data.history.AndroidHistoryStore
import `in`.firm.consultancy.bayaan.cardfit.data.history.HistoryCleanupJob
import `in`.firm.consultancy.bayaan.cardfit.ui.navigation.CardFitNavGraph
import `in`.firm.consultancy.bayaan.cardfit.ui.navigation.Routes
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.CardFitTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    // Route requested by a long-press launcher shortcut (null for a normal launch); read reactively
    // so a warm-start shortcut tap (onNewIntent) re-navigates.
    private var shortcutRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        shortcutRoute = routeForIntent(intent)
        // A fresh start has no flow in progress: delete scans and photos left by an unfinished one.
        // (After Android stopped the app, savedInstanceState is set and the flow is restored instead.)
        if (savedInstanceState == null) {
            lifecycleScope.launch(Dispatchers.IO) { runCatching { ScratchFiles.cleanUpAtLaunch(applicationContext) } }
        }
        // History: delete anything past its keep period now, and keep the daily clean-up scheduled.
        HistoryCleanupJob.schedule(applicationContext)
        lifecycleScope.launch {
            runCatching { AndroidHistoryStore.get(applicationContext).purgeExpired() }
        }
        setContent {
            CardFitTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    CardFitNavGraph(
                        shortcutRoute = shortcutRoute,
                        onShortcutHandled = { shortcutRoute = null },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        shortcutRoute = routeForIntent(intent)
    }

    private fun routeForIntent(intent: Intent?): String? = when (intent?.action) {
        ACTION_SCAN -> Routes.CARD_TYPE
        ACTION_PHOTO -> Routes.PHOTO_SOURCE
        ACTION_TASK -> Routes.TASK_LIST
        else -> null
    }

    companion object {
        const val ACTION_SCAN = "in.firm.consultancy.bayaan.cardfit.SHORTCUT_SCAN"
        const val ACTION_PHOTO = "in.firm.consultancy.bayaan.cardfit.SHORTCUT_PHOTO"
        const val ACTION_TASK = "in.firm.consultancy.bayaan.cardfit.SHORTCUT_TASK"
    }
}
