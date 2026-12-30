package ir.ahramit.app

import java.io.Closeable

internal data class AhramitBrainPrediction(
    val intent: String,
    val intentConfidence: Float,
    val relevance: String,
    val relevanceConfidence: Float,
    val relevanceProbability: Float
)

internal interface AhramitBrainEngine : Closeable {
    fun predict(text: String): AhramitBrainPrediction
}
