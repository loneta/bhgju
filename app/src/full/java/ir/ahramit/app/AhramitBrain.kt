package ir.ahramit.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class AhramitBrain(
    files: AhramitBrainFiles,
    threads: Int = 2
) : AhramitBrainEngine {
    private val environment = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions()
    private val session: OrtSession
    private var tokenizerHandle = 0L
    private var closed = false

    init {
        options.setIntraOpNumThreads(threads.coerceIn(1, 4))
        options.setInterOpNumThreads(1)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)

        session = environment.createSession(files.model.absolutePath, options)

        try {
            check(session.inputNames.containsAll(
                setOf("input_ids", "attention_mask")
            )) { "ورودی‌های مدل ONNX با انتظار اهرمیت یکسان نیستند" }

            check(session.outputNames.containsAll(
                setOf("intent_logits", "relevance_logits")
            )) { "خروجی‌های مدل ONNX با انتظار اهرمیت یکسان نیستند" }

            tokenizerHandle =
                AhramitNative.nativeLoadTokenizer(files.tokenizer.absolutePath)

            check(tokenizerHandle != 0L) {
                "بارگذاری توکن‌ساز فارسی ناموفق بود"
            }
        } catch (error: Throwable) {
            session.close()
            options.close()
            throw error
        }
    }

    @Synchronized
    override fun predict(text: String): AhramitBrainPrediction {
        check(!closed) { "مدل هوشمند بسته شده است" }
        require(text.isNotBlank()) { "متن ورودی خالی است" }

        val normalizedText = text
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .trim()
            .replace(Regex("\\s+"), " ")

        val classifierInput =
            "وظیفه: تشخیص منظور کاربر\nدرخواست: $normalizedText"

        val encodedJson = AhramitNative.nativeTokenizerEncode(
            tokenizerHandle, classifierInput
        ) ?: error("توکن‌سازی متن ناموفق بود")

        val encoded = JSONObject(encodedJson)
        val ids = encoded.getJSONArray("input_ids").toLongArray()
        val mask = encoded.getJSONArray("attention_mask").toLongArray()

        require(ids.isNotEmpty() && ids.size == mask.size && ids.size <= 192) {
            "خروجی توکن‌ساز معتبر نیست"
        }

        val shape = longArrayOf(1L, ids.size.toLong())
        val idsTensor = makeTensor(ids, shape)
        val maskTensor = makeTensor(mask, shape)

        try {
            session.run(
                mapOf(
                    "input_ids" to idsTensor,
                    "attention_mask" to maskTensor
                )
            ).use { result ->
                val intentTensor = result.get("intent_logits").orElseThrow {
                    IllegalStateException("خروجی تشخیص نیت پیدا نشد")
                } as OnnxTensor

                val relevanceTensor = result.get("relevance_logits").orElseThrow {
                    IllegalStateException("خروجی ارتباط معنایی پیدا نشد")
                } as OnnxTensor

                val intentLogits =
                    ((intentTensor.value as Array<*>)[0] as FloatArray)
                val relevanceLogits =
                    ((relevanceTensor.value as Array<*>)[0] as FloatArray)

                require(intentLogits.size == 5 && relevanceLogits.size == 2) {
                    "ابعاد خروجی مدل غیرمنتظره است"
                }

                val intentProbabilities = softmax(intentLogits)
                val relevanceProbabilities = softmax(relevanceLogits)

                val intentNames = arrayOf(
                    "task", "create_category", "plan_today",
                    "plan_week", "suggest_now"
                )

                val intentIndex = argmax(intentProbabilities)
                val relevanceIndex = argmax(relevanceProbabilities)

                return AhramitBrainPrediction(
                    intent = intentNames[intentIndex],
                    intentConfidence = intentProbabilities[intentIndex],
                    relevance = if (relevanceIndex == 1) "relevant" else "irrelevant",
                    relevanceConfidence = relevanceProbabilities[relevanceIndex],
                    relevanceProbability = relevanceProbabilities[1]
                )
            }
        } finally {
            idsTensor.close()
            maskTensor.close()
        }
    }

    private fun makeTensor(values: LongArray, shape: LongArray): OnnxTensor {
        val buffer = ByteBuffer.allocateDirect(values.size * Long.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asLongBuffer()
        buffer.put(values)
        buffer.flip()
        return OnnxTensor.createTensor(environment, buffer, shape)
    }

    private fun softmax(values: FloatArray): FloatArray {
        val max = values.maxOrNull() ?: return FloatArray(0)
        val exponentials = FloatArray(values.size) {
            kotlin.math.exp((values[it] - max).toDouble()).toFloat()
        }
        val sum = exponentials.sum().coerceAtLeast(1e-12f)
        return FloatArray(values.size) { exponentials[it] / sum }
    }

    private fun argmax(values: FloatArray): Int =
        values.indices.maxByOrNull { values[it] } ?: 0

    private fun org.json.JSONArray.toLongArray(): LongArray =
        LongArray(length()) { getLong(it) }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        if (tokenizerHandle != 0L) {
            AhramitNative.nativeFreeTokenizer(tokenizerHandle)
            tokenizerHandle = 0L
        }
        session.close()
        options.close()
    }
}
