package ir.ahramit.app

import android.content.Context

internal object AhramitBrainFactory {
    fun load(context: Context): AhramitBrainEngine? {
        val files = AhramitBrainModelStore.install(context)
        return AhramitBrain(files)
    }
}
