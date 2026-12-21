package uz.signa.spike.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.IntentCompat
import java.io.File

/** Итог установки (из PackageInstaller). */
sealed interface InstallResult {
    /** Система показала окно подтверждения — ждём человека. */
    data object WaitingForUser : InstallResult
    data object Success : InstallResult
    /** Человек нажал «Отмена» (STATUS_FAILURE_ABORTED). */
    data object Cancelled : InstallResult
    /** [status] — PackageInstaller.STATUS_*, [message] — EXTRA_STATUS_MESSAGE системы. */
    data class Failed(val status: Int, val message: String) : InstallResult
}

/**
 * Установка APK через сессию PackageInstaller (без FileProvider и ACTION_VIEW): APK пишется в сессию, commit с
 * PendingIntent на [InstallResultReceiver] (объявлен в манифесте, exported=false — R8 сохраняет его по манифесту).
 * Нужно разрешение REQUEST_INSTALL_PACKAGES и «Установка из неизвестных источников» для приложения.
 * При успешной установке своего же пакета процесс завершается системой — Success может не прийти.
 */
object ApkInstaller {
    private const val TAG = "signa-update"
    private const val ACTION = "uz.signa.update.INSTALL_STATUS"

    /** Слушатель итогов (экран обновления); вызывается на главном потоке. */
    @Volatile var listener: ((InstallResult) -> Unit)? = null

    /** Последний итог — экран, открытый заново, может его показать. */
    @Volatile var last: InstallResult? = null
        private set

    /** Можно ли ставить APK (API 26+: «Установка неизвестных приложений» для этого приложения). */
    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Экран системных настроек «Установка неизвестных приложений» для этого приложения. */
    fun unknownSourcesSettingsIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))

    /** Блокирующая запись в сессию — с фонового потока. Ошибка записи — исключение (сессия отменяется). */
    fun install(ctx: Context, apk: File) {
        val app = ctx.applicationContext
        val pi = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            // Если установщик записи — мы сами, Android 12+ обновит без окна подтверждения.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        val session = pi.openSession(id)
        try {
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                session.fsync(out)
            }
            val intent = Intent(app, InstallResultReceiver::class.java).setAction(ACTION).setPackage(app.packageName)
            // Система дописывает в intent EXTRA_STATUS — PendingIntent должен быть изменяемым (явный компонент — можно).
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val sender = PendingIntent.getBroadcast(app, id, intent, flags).intentSender
            last = null
            session.commit(sender)
            Log.i(TAG, "session $id committed (${apk.length()} bytes)")
        } catch (t: Throwable) {
            session.abandon()
            throw t
        } finally {
            session.close()
        }
    }

    internal fun deliver(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        Log.i(TAG, "install status $status $msg")
        val r = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm == null) {
                    InstallResult.Failed(status, "no confirmation intent")
                } else try {
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    InstallResult.WaitingForUser
                } catch (e: Exception) {
                    InstallResult.Failed(status, "${e.javaClass.simpleName}: ${e.message}")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> InstallResult.Success
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallResult.Cancelled
            else -> InstallResult.Failed(status, msg)
        }
        last = r
        listener?.invoke(r)
    }

    /** Имя статуса для журнала и текста ошибки. */
    fun statusName(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE -> "FAILURE"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "BLOCKED"
        PackageInstaller.STATUS_FAILURE_ABORTED -> "ABORTED"
        PackageInstaller.STATUS_FAILURE_INVALID -> "INVALID"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "CONFLICT"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "STORAGE"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "INCOMPATIBLE"
        PackageInstaller.STATUS_PENDING_USER_ACTION -> "PENDING_USER_ACTION"
        else -> "STATUS_$status"
    }
}

/** Итог сессии PackageInstaller. Объявлен в манифесте (exported=false): R8 сохраняет класс по манифесту. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ApkInstaller.deliver(context, intent)
}
