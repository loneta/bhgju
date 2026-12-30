package ir.ahramit.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal data class AhramitBrainFiles(
    val model: File,
    val tokenizer: File,
    val config: File
)

internal object AhramitBrainModelStore {
    private const val ASSET_DIR = "models/e5"

    fun install(context: Context): AhramitBrainFiles {
        val manifest = context.assets.open("$ASSET_DIR/model_manifest.json")
            .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }

        val specifications = manifest.getJSONObject("files")
        val directory = File(context.filesDir, "ahramit-brain")
        check(directory.exists() || directory.mkdirs()) {
            "ساخت پوشه مدل هوشمند ممکن نشد"
        }

        fun installFile(name: String): File {
            val specification = specifications.getJSONObject(name)
            val expectedHash = specification.getString("sha256")
            val expectedSize = specification.getLong("size_bytes")
            val destination = File(directory, name)

            if (destination.isFile &&
                destination.length() == expectedSize &&
                sha256(destination) == expectedHash
            ) return destination

            val temporary = File(directory, "$name.part")
            context.assets.open("$ASSET_DIR/$name").use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output, 128 * 1024)
                    output.fd.sync()
                }
            }

            check(temporary.length() == expectedSize &&
                sha256(temporary) == expectedHash
            ) {
                "اعتبارسنجی فایل مدل ناموفق بود: $name"
            }

            if (destination.exists()) {
                check(destination.delete()) { "جایگزینی فایل مدل ممکن نشد" }
            }
            check(temporary.renameTo(destination)) {
                "ذخیره فایل مدل ناموفق بود: $name"
            }
            return destination
        }

        return AhramitBrainFiles(
            model = installFile("ahramit_e5_multitask.onnx"),
            tokenizer = installFile("tokenizer.json"),
            config = installFile("ahramit_model_config.json")
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
