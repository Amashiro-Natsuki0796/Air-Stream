package io.airstrem.root

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class RootProbe(val available: Boolean, val detail: String)

/**
 * Root only changes Unix credentials. It does not grant this APK Android's
 * signature-only CAPTURE_AUDIO_OUTPUT permission, so it cannot substitute for
 * an Android media-projection token.
 */
object RootAccess {
    /**
     * Prepares the AirMusic privileged REMOTE_SUBMIX companion. This is called
     * only after the user explicitly starts root mode, so the su prompt is never
     * shown merely by opening Air Stream.
     */
    fun prepareSystemMixService(): RootProbe {
        val command = """
            if [ "$(id -u)" != "0" ]; then echo ROOT_REQUIRED; exit 1; fi
            if pm path app.airmusic.amrscservice >/dev/null 2>&1; then
              am force-stop --user 0 app.airmusic.amrscservice >/dev/null 2>&1 || true
              pm grant --user 0 app.airmusic.amrscservice android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
              appops set --user 0 app.airmusic.amrscservice RECORD_AUDIO allow >/dev/null 2>&1 || true
              am startservice --user 0 -n app.airmusic.amrscservice/.AMRSCService >/dev/null 2>&1 || true
              echo READY_AIRMUSIC
            else
              echo AIRMUSIC_MODULE_SERVICE_NOT_FOUND
              exit 2
            fi
        """.trimIndent()
        val result = runRoot(command, 30)
        return if (result.available && result.detail.contains("READY_AIRMUSIC")) {
            RootProbe(true, result.detail)
        } else {
            RootProbe(false, result.detail)
        }
    }

    private fun runRoot(command: String, timeoutSeconds: Long): RootProbe {
        return try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return RootProbe(false, "su did not respond within ${timeoutSeconds}s")
            }
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText().trim() }
            if (process.exitValue() == 0) RootProbe(true, output.ifBlank { "Root command completed" })
            else RootProbe(false, output.ifBlank { "su access was denied" })
        } catch (error: Exception) {
            RootProbe(false, error.message ?: "No su binary was available")
        }
    }
}
