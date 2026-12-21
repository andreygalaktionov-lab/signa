package uz.signa.tsd

import android.app.Application
import uz.signa.tsd.data.Repository
import uz.signa.tsd.data.SignaDb

class App : Application() {
    val repo: Repository by lazy { Repository(SignaDb.open(this)) }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
