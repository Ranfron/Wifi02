package wifip2p.ui.app

import android.app.Application
import android.content.Context
import wifip2p.ui.app.hub.TransferHub
import wifip2p.ui.app.service.TransferService
import wifip2p.ui.app.storage.DownloadsMedium
import wifip2p.ui.app.storage.UriSendSource
import wifip2p.ui.app.transfer.FileIncomingStore
import wifip2p.ui.app.transfer.ThreadTuning
import wifip2p.ui.app.transfer.HistoryLog
import wifip2p.ui.app.transfer.OutgoingLedger
import wifip2p.ui.app.util.Diag
import wifip2p.ui.app.util.Settings
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.io.File

class App : Application() {

    lateinit var hub: TransferHub
        private set

    override fun onCreate() {
        super.onCreate()
        // English unless the user chose otherwise (the phone language is not followed)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(Settings.language(this)))
        TransferService.ensureChannel(this)
        Diag.init(this)
        Diag.log("APP", "start " + Diag.report(this).lineSequence().take(3).joinToString(" | "))
        // an uncaught exception is written to the diagnostics log first, then handled as Android would have
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            Diag.crash(thread.name, error)
            previous?.uncaughtException(thread, error)
        }
        // The threads that move the bytes get a more favourable priority, so that Android does not leave them on a
        // little core while the screen is dim (the phones are often put down during a big transfer).
        ThreadTuning.boost = Runnable {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        }
        // Files that had to be staged for a previous (killed) session are useless now.
        UriSendSource.clearStaging(this)
        hub = TransferHub(
            app = this,
            ledger = OutgoingLedger(File(filesDir, "outgoing.log"), deferRemovalWritesMs = 500),
            history = HistoryLog(File(filesDir, "history.log")),
            // received files are written once, straight into Downloads/WifiP2P
            incoming = FileIncomingStore(File(filesDir, "incoming-meta"), DownloadsMedium(this))
        )
    }
}

/** The process-wide transfer session controller. */
fun Context.transferHub(): TransferHub = (applicationContext as App).hub
