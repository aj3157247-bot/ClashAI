package com.aiplayer.companion

import android.app.Application
import com.aiplayer.companion.engine.Chess
import java.io.File

/**
 * Runs at every process start, also when only the accessibility service is started by the system.
 * Game modules must be registered here, not only in the activity.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        AiSettings.init(this)
        PieceClassifier.load(this)
        Chess.useStockfishFrom(File(applicationInfo.nativeLibraryDir))
        // Start Stockfish now (loads its network) and report whether it works.
        Thread {
            val report = Chess.selfTestStockfish()
            AdviceLog.info(report)
        }.apply {
            isDaemon = true
            start()
        }
        GameRegistry.register(RacingModule())
        GameRegistry.register(LudoModule())
        GameRegistry.register(ChessModule())
        GameRegistry.register(GrokGameModule())
    }
}
