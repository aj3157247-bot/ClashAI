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
        Chess.useStockfish(File(applicationInfo.nativeLibraryDir, "libstockfish.so"))
        GameRegistry.register(RacingModule())
        GameRegistry.register(LudoModule())
        GameRegistry.register(ChessModule())
        GameRegistry.register(GrokGameModule())
    }
}
