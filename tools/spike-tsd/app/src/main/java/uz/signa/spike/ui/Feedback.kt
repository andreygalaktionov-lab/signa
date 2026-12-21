package uz.signa.spike.ui

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/** Звук и вибрация скана. ToneGenerator — без загрузки файлов, задержка ниже, чем у MediaPlayer. */
class Feedback(context: Context) {
    private val tone: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, 100)
    } catch (e: RuntimeException) {
        Log.w("signa", "ToneGenerator unavailable", e)
        null
    }

    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else @Suppress("DEPRECATION") (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)

    /** Короткий высокий сигнал. */
    fun ok() {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
    }

    /** Двойной низкий сигнал и вибрация. */
    fun error() {
        tone?.startTone(ToneGenerator.TONE_PROP_NACK, 300)
        vibrator?.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** Повтор (код маркировки уже учтён): средний сигнал и короткая вибрация. */
    fun warn() {
        tone?.startTone(ToneGenerator.TONE_PROP_PROMPT, 200)
        vibrator?.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** Новый код в групповом режиме: очень короткий щелчок (частоту ограничивает вызывающий). */
    fun tick() {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 35)
    }

    /** Цель группового считывания достигнута: длинный сигнал подтверждения и вибрация. */
    fun done() {
        tone?.startTone(ToneGenerator.TONE_CDMA_CONFIRM, 500)
        vibrator?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    fun release() {
        tone?.release()
    }
}
