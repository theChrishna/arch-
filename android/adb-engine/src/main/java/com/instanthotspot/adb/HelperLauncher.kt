package com.instanthotspot.adb

import android.content.Context
import android.os.Process
import com.flyfishxu.kadb.Kadb
import com.instanthotspot.protocol.HelperPing
import com.instanthotspot.protocol.HelperProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Connects over local Wireless Debugging ONCE, pushes ih_helper.jar,
 * stops any previous helper instance, launches HotspotHelperMain completely
 * detached from ADB, closes ADB, and waits for the helper to hand back its Binder.
 */
class HelperLauncher(
    private val context: Context,
    private val helperClient: HelperClient,
) {
    suspend fun startDetached(host: String, connectPort: Int): Result<HelperPing> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanHost = host.trim().ifEmpty { "127.0.0.1" }
                require(connectPort in 1..65535) { "Invalid connect port: $connectPort" }

                // Ask any reachable old helper to exit cleanly.
                if (HelperBinderHolder.getAliveBinder() != null) {
                    helperClient.stopHelper()
                    delay(300)
                }

                // Extract packaged ih_helper.jar from app assets into cache dir.
                val localJar = File(context.cacheDir, "ih_helper.jar")
                context.assets.open("ih_helper.jar").use { input ->
                    localJar.outputStream().use { output -> input.copyTo(output) }
                }

                val appUid = Process.myUid()
                val remoteJar = HelperProtocol.REMOTE_HELPER_JAR
                val remoteLog = HelperProtocol.REMOTE_LOG_FILE
                val mainClass = HelperProtocol.HELPER_MAIN_CLASS

                // One-shot ADB bootstrap: close immediately after spawning the detached helper.
                var helperLogTail = ""
                Kadb.create(cleanHost, connectPort, connectTimeout = 8000, socketTimeout = 15000).use { kadb ->
                    // Grant WRITE_SECURE_SETTINGS via the official shell command so reboot auto-start
                    // can toggle adb_wifi_enabled without any hidden permission-manager API guessing.
                    val pkg = context.packageName
                    kadb.shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true")

                    kadb.push(localJar, remoteJar, mode = 420) // 0644

                    // Stop any old HotspotHelperMain by inspecting only app_process cmdlines
                    // (never pkill -f, which can match the sh -c launch command itself and send SIGTERM/143).
                    val stopOldCmd =
                        "for p in \$(pidof app_process64 app_process 2>/dev/null); do " +
                            "cmdline=\$(tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null); " +
                            "case \"\$cmdline\" in *HotspotHelperMain*) kill \$p 2>/dev/null || true ;; esac; " +
                            "done; rm -f /data/local/tmp/.ih_tok $remoteLog; true"
                    kadb.shell(stopOldCmd)

                    val launchCmd = buildString {
                        append("setsid nohup env CLASSPATH=").append(remoteJar)
                        append(" app_process /system/bin ").append(mainClass)
                        append(' ').append(appUid)
                        append(" >").append(remoteLog).append(" 2>&1 </dev/null &")
                    }
                    val resp = kadb.shell(launchCmd)
                    if (resp.exitCode != 0) {
                        val details = buildString {
                            append("endpoint=").append(cleanHost).append(':').append(connectPort)
                            append(" exit=").append(resp.exitCode)
                            if (resp.output.isNotBlank()) append(" stdout=").append(resp.output.trim())
                            if (resp.errorOutput.isNotBlank()) append(" stderr=").append(resp.errorOutput.trim())
                        }
                        error("Launch shell failed ($details)")
                    }
                }

                // ADB is now completely closed. Wait for the helper to hand us its Binder.
                var lastErr: Throwable? = null
                repeat(24) {
                    delay(250)
                    if (HelperBinderHolder.getAliveBinder() != null) {
                        val ping = helperClient.ping()
                        if (ping.isSuccess) return@runCatching ping.getOrThrow()
                        lastErr = ping.exceptionOrNull()
                    }
                }

                // Best-effort read of the helper log so the app shows the exact failure reason.
                helperLogTail = runCatching {
                    Kadb.create(cleanHost, connectPort, connectTimeout = 4000, socketTimeout = 5000).use { kadb ->
                        kadb.shell("tail -n 12 $remoteLog 2>&1").allOutput.trim()
                    }
                }.getOrElse { "could not read log: ${it.javaClass.simpleName}: ${it.message}" }

                error(
                    buildString {
                        append("Helper did not deliver Binder (endpoint=").append(cleanHost).append(':').append(connectPort).append(")")
                        lastErr?.let { append(" | pingErr=").append(it.javaClass.simpleName).append(": ").append(it.message) }
                        if (helperLogTail.isNotBlank()) append(" | log=").append(helperLogTail)
                    },
                )
            }
        }
}
