package ir.ahramit.app

/** Minimal JNI surface for the GPL TinyASR C API. All calls are serialized by AhramitActivity. */
internal class AhramitNative private constructor() {
    companion object {
        init {
            System.loadLibrary("ahramit_tinyasr_jni")
        }

        @JvmStatic external fun nativeVersion(): Int
        @JvmStatic external fun nativeLoadPaths(modelPath: String, vadPath: String, threads: Int): Long
        @JvmStatic external fun nativeFree(models: Long)
        @JvmStatic external fun nativeSessionNew(models: Long, languages: String, startLanguage: String, beam: Int): Long
        @JvmStatic external fun nativeSessionPush(session: Long, pcm: FloatArray, samples: Int): String?
        @JvmStatic external fun nativeSessionFinish(session: Long): String?
        @JvmStatic external fun nativeSessionFree(session: Long)
        @JvmStatic external fun nativeParseTask(input: String): String?
        @JvmStatic external fun nativeParseTasks(input: String, currentWeekday: Int): String?
        @JvmStatic external fun nativeRecommend(input: String): String?
        @JvmStatic external fun nativeLoadTokenizer(path: String): Long
        @JvmStatic external fun nativeTokenizerEncode(handle: Long, input: String): String?
        @JvmStatic external fun nativeFreeTokenizer(handle: Long)
    }
}
