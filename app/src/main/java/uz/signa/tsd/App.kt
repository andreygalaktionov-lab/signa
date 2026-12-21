package uz.signa.tsd

import android.app.Activity
import android.app.Application
import android.os.Bundle
import uz.signa.tsd.data.Repository
import uz.signa.tsd.data.SignaDb
import uz.signa.tsd.sync.Conn
import uz.signa.tsd.sync.NetLoop
import uz.signa.tsd.sync.SyncWorker

class App : Application() {
    val repo: Repository by lazy { Repository(SignaDb.open(this)) }
    private var resumed = 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        NetLoop.init(this, repo)
        if (Conn.paired(this)) SyncWorker.schedule(this)
        // Пока приложение на экране — обмен каждые несколько секунд; свёрнуто — WorkManager.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) {
                if (resumed++ == 0) NetLoop.foreground(true)
            }

            override fun onActivityPaused(a: Activity) {
                if (--resumed == 0) NetLoop.foreground(false)
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
