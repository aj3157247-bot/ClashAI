package com.aiplayer.companion.engine

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Real Stockfish, run as a child process that talks UCI. The binary is built by the GitHub workflow and packed
 * as lib/arm64-v8a/libstockfish.so (Android lets an app run executables from its native library folder).
 * When the binary is missing or keeps failing, Chess falls back to the built-in engine, so the bot never stops.
 */
internal object StockfishEngine {

    @Volatile
    private var binary: File? = null

    private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private val lines = LinkedBlockingQueue<String>()

    @Volatile
    var lastDepth = 0
        private set

    @Volatile
    var lastScore = 0
        private set

    @Volatile
    private var failures = 0

    @Volatile
    private var lastFailAt = 0L

    @Volatile
    private var idName = "Stockfish"

    /** Why Stockfish is not playing (empty when it works). Shown in the chess log. */
    @Volatile
    var lastError: String = "هنوز تست نشده"
        private set

    private var candidates: List<File> = emptyList()
    private var idx = 0

    private fun fail(reason: String) {
        failures++
        lastFailAt = System.currentTimeMillis()
        lastError = reason
        // This build crashes on this phone: switch to the next build (plain ARMv8) at once.
        if (idx + 1 < candidates.size) {
            idx++
            binary = candidates[idx]
            failures = 0
            kill()
            lastError = reason + " ← نسخه‌ی سازگارتر امتحان می‌شود"
        }
    }

    private fun cpuHasDotprod(): Boolean = try {
        File("/proc/cpuinfo").readText().contains("asimddp")
    } catch (_: Throwable) {
        false
    }

    private fun exitInfo(): String {
        val p = proc ?: return ""
        return try {
            if (p.isAlive) "" else " (کد خروج ${p.exitValue()})"
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Looks in the native library folder. The fast dot-product build is tried first on phones that support it;
     * if it crashes, the plain ARMv8 build (works on every 64-bit phone) takes over automatically.
     */
    fun setDir(dir: File) {
        val std = File(dir, "libstockfish.so")
        val dp = File(dir, "libstockfish_dp.so")
        val list = ArrayList<File>()
        if (dp.exists() && cpuHasDotprod()) list.add(dp)
        list.add(std)
        candidates = list
        idx = 0
        setBinary(list[0])
    }

    /** The Stockfish executable in the app's native library folder (only the strongest build is shipped). */
    fun setBinary(f: File) {
        binary = f
        failures = 0
        lastError = if (f.exists()) "هنوز تست نشده" else "فایل Stockfish داخل برنامه نیست (${f.name})"
    }

    fun available(): Boolean {
        val b = binary ?: return false
        if (!b.exists()) {
            lastError = "فایل Stockfish داخل برنامه نیست (${b.name}) — بیلد GitHub را دوباره بگیر"
            return false
        }
        // After three failures, retry only every 30 seconds so the bot never waits on a broken engine.
        if (failures >= 3 && System.currentTimeMillis() - lastFailAt < 30_000L) return false
        return true
    }

    /**
     * Starts Stockfish once and lets it identify itself. Returns a one-line report in Persian.
     * Safe to call from a background thread.
     */
    @Synchronized
    fun selfTest(): String {
        if (binary == null) {
            lastError = "مسیر Stockfish تنظیم نشده"
            return lastError
        }
        val tries = if (candidates.isEmpty()) 1 else candidates.size
        for (attempt in 0 until tries) {
            val b = binary ?: break
            if (!b.exists()) {
                lastError = "فایل Stockfish داخل APK نیست (${b.name})"
                return lastError
            }
            kill()
            failures = 0
            if (ensureStarted() && testSearch()) {
                lastError = ""
                return "Stockfish آماده است ($idName، ${b.name})"
            }
        }
        return "Stockfish: " + lastError
    }

    /** A short real search: some builds start fine but crash as soon as they think (unsupported CPU instructions). */
    private fun testSearch(): Boolean {
        return try {
            lines.clear()
            send("position startpos")
            send("go depth 8")
            val end = System.currentTimeMillis() + 15000L
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                val l = lines.poll(left, TimeUnit.MILLISECONDS) ?: break
                if (l.startsWith("bestmove")) return true
            }
            fail("Stockfish هنگام فکر کردن بسته شد" + exitInfo())
            false
        } catch (e: Throwable) {
            fail("آزمایش Stockfish شکست خورد: " + (e.message ?: e.javaClass.simpleName) + exitInfo())
            false
        }
    }

    private fun send(cmd: String) {
        val w = writer ?: return
        w.write(cmd)
        w.write("\n")
        w.flush()
    }

    private fun waitFor(token: String, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return false
            val l = lines.poll(left, TimeUnit.MILLISECONDS) ?: return false
            if (l.startsWith(token)) return true
        }
    }

    private fun kill() {
        try {
            proc?.destroy()
        } catch (_: Throwable) {
        }
        proc = null
        writer = null
    }

    private fun ensureStarted(): Boolean {
        val p0 = proc
        if (p0 != null && p0.isAlive && writer != null) return true
        kill()
        val b = binary ?: return false
        try {
            b.setExecutable(true)
            val pb = ProcessBuilder(b.absolutePath).redirectErrorStream(true)
            // A build that links the shared C++ runtime finds it next to the executable.
            pb.environment()["LD_LIBRARY_PATH"] = b.parentFile?.absolutePath ?: ""
            val p = pb.start()
            proc = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream))
            lines.clear()
            val reader = BufferedReader(InputStreamReader(p.inputStream))
            val firstLines = StringBuilder()
            Thread {
                try {
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (firstLines.length < 300) firstLines.append(l).append(' ')
                        if (l.startsWith("id name ")) idName = l.substring(8).trim()
                        lines.offer(l)
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            send("uci")
            if (!waitFor("uciok", 10000)) {
                val alive = p.isAlive
                val code = if (alive) "" else " (کد خروج ${try { p.exitValue() } catch (_: Throwable) { -1 }})"
                val why = if (alive) "جواب نداد" else "فوراً بسته شد$code؛ احتمالاً پردازنده‌ی گوشی از این نسخه پشتیبانی نمی‌کند"
                fail("Stockfish $why ${firstLines.toString().take(120)}")
                kill()
                return false
            }
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            send("setoption name Threads value $threads")
            send("setoption name Hash value 128")
            send("setoption name Move Overhead value 150")
            send("isready")
            if (!waitFor("readyok", 15000)) {
                fail("Stockfish آماده نشد (بارگذاری شبکه‌ی عصبی)")
                kill()
                return false
            }
            return true
        } catch (e: Throwable) {
            fail("اجرای Stockfish ممکن نشد: " + (e.message ?: e.javaClass.simpleName))
            kill()
            return false
        }
    }

    @Synchronized
    fun newGame() {
        if (proc?.isAlive == true) {
            try {
                send("ucinewgame")
            } catch (_: Throwable) {
            }
        }
    }

    private fun fen(pos: ChessPos): String {
        val sb = StringBuilder()
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0..7) {
                val v = pos.sq[rank * 8 + file].toInt()
                if (v == 0) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    val c = "pnbrqk"[Math.abs(v) - 1]
                    sb.append(if (v > 0) c.uppercaseChar() else c)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        sb.append(if (pos.whiteToMove) " w " else " b ")
        var cs = ""
        if (pos.castle and 1 != 0) cs += "K"
        if (pos.castle and 2 != 0) cs += "Q"
        if (pos.castle and 4 != 0) cs += "k"
        if (pos.castle and 8 != 0) cs += "q"
        sb.append(if (cs.isEmpty()) "-" else cs)
        sb.append(' ')
        if (pos.ep in 0..63) {
            sb.append('a' + (pos.ep and 7)).append('1' + (pos.ep shr 3))
        } else {
            sb.append('-')
        }
        sb.append(" 0 1")
        return sb.toString()
    }

    /** Best move (engine Int format) or -1 when Stockfish is unavailable or gave no usable answer. */
    @Synchronized
    fun bestMove(pos: ChessPos, timeMs: Long): Int {
        if (!available()) return -1
        if (!ensureStarted()) return -1
        try {
            lines.clear()
            lastDepth = 0
            lastScore = 0
            send("position fen " + fen(pos))
            send("go movetime " + timeMs)
            val end = System.currentTimeMillis() + timeMs + 3000L
            var best: String? = null
            while (best == null) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                val l = lines.poll(left, TimeUnit.MILLISECONDS) ?: break
                if (l.startsWith("info") && " score " in l) parseInfo(l, pos.whiteToMove)
                if (l.startsWith("bestmove")) best = l
            }
            if (best == null) {
                send("stop")
                fail("Stockfish در زمان مقرر جواب نداد")
                kill()
                return -1
            }
            val parts = best.split(" ")
            if (parts.size < 2) return -1
            val m = parseMove(parts[1])
            if (m < 0) return -1
            // Only trust a move the built-in rules also accept.
            for (lm in Chess.legalMoves(pos)) {
                if (Chess.from(lm) == Chess.from(m) && Chess.to(lm) == Chess.to(m)) {
                    failures = 0
                    lastError = ""
                    return if (Chess.promo(lm) != 0) lm else m
                }
            }
            fail("حرکت Stockfish با قوانین برنامه نخواند")
            return -1
        } catch (e: Throwable) {
            val ex = exitInfo()
            fail("خطا در Stockfish: " + (e.message ?: e.javaClass.simpleName) + ex)
            kill()
            return -1
        }
    }

    private fun parseInfo(l: String, whiteToMove: Boolean) {
        val t = l.split(" ")
        var i = 0
        while (i < t.size - 1) {
            when (t[i]) {
                "depth" -> t[i + 1].toIntOrNull()?.let { lastDepth = it }
                "score" -> {
                    if (i + 2 < t.size) {
                        val v = t[i + 2].toIntOrNull()
                        if (v != null) {
                            lastScore = if (t[i + 1] == "mate") (if (v > 0) 99000 - v else -99000 - v) else v
                        }
                    }
                }
            }
            i++
        }
    }

    private fun parseMove(s: String): Int {
        if (s.length < 4) return -1
        val ff = s[0] - 'a'
        val fr = s[1] - '1'
        val tf = s[2] - 'a'
        val tr = s[3] - '1'
        if (ff !in 0..7 || fr !in 0..7 || tf !in 0..7 || tr !in 0..7) return -1
        val promo = if (s.length >= 5) {
            when (s[4]) {
                'n' -> Chess.N
                'b' -> Chess.B
                'r' -> Chess.R
                else -> Chess.Q
            }
        } else 0
        return (fr * 8 + ff) or ((tr * 8 + tf) shl 6) or (promo shl 12)
    }
}
