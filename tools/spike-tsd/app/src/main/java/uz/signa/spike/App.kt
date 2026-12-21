package uz.signa.spike

import android.app.Application
import uz.signa.spike.data.PickRepository
import uz.signa.spike.data.SpikeDb

class App : Application() {
    val repo: PickRepository by lazy { PickRepository(SpikeDb.open(this)) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        CrashLog.install(this)
    }

    companion object {
        lateinit var instance: App
            private set

        /** Первый кадр стартового экрана в этом процессе ещё не нарисован — его и меряем как холодный старт. */
        var coldStartPending = true

        /** Прошлый запуск уже прочитан в этом процессе. */
        var previousExitChecked = false
    }
}
