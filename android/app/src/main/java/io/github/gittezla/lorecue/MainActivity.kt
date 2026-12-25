package io.github.gittezla.lorecue

import android.Manifest
import android.app.SearchManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import io.github.gittezla.lorecue.data.Theme
import io.github.gittezla.lorecue.ui.Shell

/** The only activity. Everything on screen is in [Shell]; this class handles permissions, the theme and the back key. */
class MainActivity : AppCompatActivity() {
    private lateinit var shell: Shell

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val askLocalNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) shell.retry()
        askForNotifications()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme(Lorecue.get(this).prefs.theme)
        super.onCreate(savedInstanceState)
        val bars = if (resources.getBoolean(R.bool.light)) SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT) else SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        shell = Shell(this, savedInstanceState?.getStringArrayList(ROUTES).orEmpty())
        setContentView(shell)
        onBackPressedDispatcher.addCallback(this) {
            if (!shell.onBack()) moveTaskToBack(true)
        }
        if (savedInstanceState != null) return
        playFromSearch(intent)
        // From Android 17 on, talking to a server in the home network needs this permission
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            askLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else {
            askForNotifications()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        playFromSearch(intent)
    }

    private fun playFromSearch(intent: Intent) {
        if (intent.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH || !Lorecue.get(this).hasAccount) return
        shell.player.playSearch(intent.getStringExtra(SearchManager.QUERY).orEmpty())
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        shell.onStart()
    }

    override fun onStop() {
        shell.onStop()
        super.onStop()
    }

    /** The process can live on for the playback. Otherwise nobody would release the text that is open. */
    override fun onDestroy() {
        shell.onDestroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(ROUTES, ArrayList(shell.routes()))
    }

    companion object {
        private const val ROUTES = "routes"

        fun applyTheme(theme: Theme) = AppCompatDelegate.setDefaultNightMode(
            when (theme) {
                Theme.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Theme.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                Theme.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            },
        )
    }
}
