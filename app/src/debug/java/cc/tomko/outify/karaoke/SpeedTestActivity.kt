package cc.tomko.outify.karaoke

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug builds only: can this phone take out the lead vocal while a song plays?
 *
 * Has its own icon, and needs no Spotify login. Over USB:
 * adb shell am start -n io.github.danielwoww.karaokify/cc.tomko.outify.karaoke.SpeedTestActivity --ez start true
 * and add --es only GPU (or CPU) to test just that.
 */
class SpeedTestActivity : ComponentActivity() {
    private var status by mutableStateOf<String?>(null)
    private val results = mutableStateListOf<SpeedResult>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
        if (savedInstanceState == null && intent.getBooleanExtra("start", false)) {
            val only = intent.getStringExtra("only")
            start(Kara2Hardware.entries.filter { only == null || it.name == only })
        }
    }

    private fun start(which: List<Kara2Hardware> = Kara2Hardware.entries) {
        if (status != null) return
        results.clear()
        status = "Starting"
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                SpeedTest.run(applicationContext, which, { runOnUiThread { status = it } }, { runOnUiThread { results += it } })
            } finally {
                runOnUiThread { status = null }
            }
        }
    }

    @Composable
    private fun Screen() {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Karaoke speed test", style = MaterialTheme.typography.headlineMedium)
            Text("${Build.MANUFACTURER} ${Build.MODEL}, ${SpeedTest.chip()}")
            Text(
                "Checks whether this phone can take out the lead vocal while a song plays. It takes about 3 minutes. " +
                    "Keep the app open, and unplug the charger for the most honest result."
            )
            val running = status
            Button({ start() }, Modifier.fillMaxWidth(), enabled = running == null) {
                Text(if (running != null) "Testing" else if (results.isEmpty()) "Start" else "Test again")
            }
            if (running != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(running)
            }
            results.forEach { Result(it) }
        }
    }

    @Composable
    private fun Result(result: SpeedResult) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(result.hardware.label, style = MaterialTheme.typography.titleMedium)
                when (result) {
                    is SpeedResult.Failed -> Text("Doesn't work here: ${result.reason}")
                    is SpeedResult.Done -> {
                        Text("%.1fx real time".format(Locale.US, result.speedAtEnd), style = MaterialTheme.typography.headlineSmall)
                        Text(verdict(result))
                        Text(
                            ("%.1fx on average, %.1fx at the end. A chunk takes %d ms (model %d, audio %d), the slowest %d ms. " +
                                "Ready in %d s. Same as the CPU's answer to %.0f dB. Heat: %s.").format(
                                Locale.US, result.speed, result.speedAtEnd, result.modelMs + result.audioMs, result.modelMs,
                                result.audioMs, result.slowestChunkMs, result.setupMs / 1000, result.similarityDb, result.heat,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    /** Playing the song and showing the app need time too, so it has to be clearly faster than real time. */
    private fun verdict(result: SpeedResult.Done) = when {
        !result.correct -> "Gives wrong results, so it can't be used"
        result.speedAtEnd >= 3 -> "Fast enough, also with a second model for the backing vocals"
        result.speedAtEnd >= 1.5 -> "Fast enough for the lead vocal"
        result.speedAtEnd >= 1 -> "Only just keeps up, so it may stutter"
        else -> "Too slow to do it live"
    }
}
