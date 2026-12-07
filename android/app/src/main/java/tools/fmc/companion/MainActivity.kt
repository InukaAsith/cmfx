package tools.fmc.companion

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private val nav = Nav()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) Analytics.start(this)
        if (savedInstanceState == null) handle(intent)
        if (model.services) RpcService.start(this)
        setContent { app.cmfx.Theme { app.cmfx.CmfxApp(model, nav) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** A link to a face opens it. */
    private fun handle(intent: Intent) {
        intent.data?.takeIf { it.scheme == "cmfx" && it.host == "spotify" }?.let { tools.fmc.companion.hub.Spotify.redirected(it); return }
        intent.data?.takeIf { it.scheme == "app.cmfx.android" }?.let { tools.fmc.companion.hub.Mail.gmail.redirected(it); return }
        intent.dataString?.let(FaceLink::watchface)?.let {
            nav.tab = app.cmfx.Tabs.FACES
            nav.signingIn = false
            nav.face = it
        }
        // the ask notification (with the package) and the service's (without); in DEBUG also for screenshots:
        // adb shell am start -n … --ez apps true [--es app <package>]
        if (intent.getBooleanExtra("apps", false)) {
            nav.root()
            nav.tab = app.cmfx.Tabs.MORE
            nav.sub = "apps"
            nav.app = intent.getStringExtra("app")
        }
        // Screenshots and manual checks: adb shell am start -n … --ei tab 1 --ez check true
        if (BuildConfig.DEBUG) {
            if (intent.hasExtra("tab")) nav.tab = intent.getIntExtra("tab", 0)
            if (intent.getBooleanExtra("signin", false)) nav.signingIn = true
            if (intent.getBooleanExtra("check", false)) model.check()
        }
    }
}
