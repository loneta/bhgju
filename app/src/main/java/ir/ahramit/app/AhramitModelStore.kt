package ir.ahramit.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream

internal data class AhramitModelFiles(val recognizer: File, val vad: File)

/** Copies the bundled offline model to app-private storage on first launch. */
internal object AhramitModelStore {
    fun install(context: Context): AhramitModelFiles {
        val directory = File(context.filesDir, "ahramit-models")
        if (!directory.exists() && !directory.mkdirs()) {
            error("ساخت پوشه مدل‌ها ممکن نشد")
        }
        val recognizer = File(directory, "en-fa.tzf")
        val vad = File(directory, "silero_vad.onnx")
        copyIfNeeded(context, "models/en-fa.tzf", recognizer)
        copyIfNeeded(context, "models/silero_vad.onnx", vad)
        require(recognizer.length() > 1024L && vad.length() > 1024L) {
            "فایل‌های مدل فارسی کامل نیستند"
        }
        recognizer.inputStream().use { input ->
            val header = ByteArray(3)
            require(input.read(header) == 3 && String(header, Charsets.US_ASCII) == "TZF") {
                "قالب مدل فارسی معتبر نیست"
            }
        }
        return AhramitModelFiles(recognizer, vad)
    }

    private fun copyIfNeeded(context: Context, asset: String, destination: File) {
        if (destination.isFile && destination.length() > 0L) return
        val temporary = File(destination.parentFile, destination.name + ".part")
        context.assets.open(asset).use { input ->
            FileOutputStream(temporary).use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (destination.exists() && !destination.delete()) {
            temporary.delete()
            error("جایگزینی فایل مدل ممکن نشد")
        }
        if (!temporary.renameTo(destination)) {
            temporary.delete()
            error("ذخیره فایل مدل ممکن نشد")
        }
    }
}
