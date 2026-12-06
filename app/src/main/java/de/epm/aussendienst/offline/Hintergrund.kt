package de.epm.aussendienst.offline

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import de.epm.aussendienst.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Hintergrund-Aufgaben (laufen auch, wenn die App geschlossen ist):
 *  - Uebertragung: sobald Netz da ist, sofort; zusaetzlich alle 15 Minuten (Minimum von Android).
 *  - Erinnerung: jede Stunde, solange Faelle nicht uebertragen sind.
 * Schichtende und Uebertragung haben nichts miteinander zu tun: die Uebertragung laeuft einfach
 * weiter, z. B. zu Hause im WLAN.
 */
object Hintergrund {
    private const val SYNC_SOFORT = "parkguard-sync-sofort"
    private const val SYNC_REGELMAESSIG = "parkguard-sync-regelmaessig"
    private const val ERINNERUNG = "parkguard-erinnerung"
    const val KANAL = "uebertragung"

    private val mitNetz = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Beim App-Start aufrufen: richtet die regelmaessigen Aufgaben ein (idempotent). */
    fun einrichten(ctx: Context) {
        kanalAnlegen(ctx)
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork(
            SYNC_REGELMAESSIG, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<UebertragungsArbeit>(15, TimeUnit.MINUTES).setConstraints(mitNetz).build()
        )
        wm.enqueueUniquePeriodicWork(
            ERINNERUNG, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ErinnerungsArbeit>(1, TimeUnit.HOURS).build()
        )
    }

    /** Sofort uebertragen, sobald Netz da ist (z. B. nach Fallabschluss oder Netzwechsel). */
    fun jetztUebertragen(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            SYNC_SOFORT, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<UebertragungsArbeit>().setConstraints(mitNetz).build()
        )
    }

    private fun kanalAnlegen(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(KANAL, "Übertragung", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Erinnerung an noch nicht übertragene Fälle"
                }
            )
        }
    }

    fun erinnern(ctx: Context, wartend: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val oeffnen = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, KANAL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Parkguard: $wartend Fall/Fälle nicht übertragen")
            .setContentText("Bitte mit dem WLAN verbinden – die Übertragung startet automatisch.")
            .setContentIntent(oeffnen)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(ctx).notify(4711, n)
    }
}

class UebertragungsArbeit(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val e = Uebertragung(applicationContext).lauf()
        if (e.fehler > 0) Result.retry() else Result.success()
    }
}

class ErinnerungsArbeit(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val wartend = Warteschlange(applicationContext).anzahlWartend()
        if (wartend > 0) {
            // Vor der Erinnerung noch einmal selbst versuchen, vielleicht ist ja Netz da.
            try { Uebertragung(applicationContext).lauf() } catch (_: Exception) {}
            val rest = Warteschlange(applicationContext).anzahlWartend()
            if (rest > 0) Hintergrund.erinnern(applicationContext, rest)
        }
        Result.success()
    }
}
