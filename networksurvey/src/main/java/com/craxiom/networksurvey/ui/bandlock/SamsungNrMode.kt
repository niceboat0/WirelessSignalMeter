package com.craxiom.networksurvey.ui.bandlock

import android.app.Application
import android.os.Build
import com.craxiom.networksurvey.ui.rootdiag.SimTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

internal suspend fun samsungNrMode(
    app: Application, target: SimTarget, requested: NrDeployment?, report: (String) -> Unit,
): NrDeployment? = withContext(Dispatchers.IO) {
    if (!Build.MANUFACTURER.equals("samsung", true) || !target.isActive(app)) return@withContext null
    val apk = app.applicationInfo.sourceDir.replace("'", "'\\''")
    val command = "CLASSPATH='$apk' exec app_process /system/bin " +
        "com.craxiom.networksurvey.ui.bandlock.SamsungNrBridge " +
        "${target.slot - 1} ${target.subscriptionId} ${requested?.code ?: -1}"
    try {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                report("sem timeout")
                return@withContext null
            }
            val value = process.inputStream.bufferedReader().useLines { lines ->
                lines.firstOrNull { it.startsWith("SEM_NR=") }?.substringAfter('=')?.toIntOrNull()
            }
            report("sem requested=$requested value=$value exit=${process.exitValue()}")
            NrDeployment.fromCode(value)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    } catch (error: IOException) {
        report("sem error=${error.javaClass.simpleName}")
        null
    }
}
