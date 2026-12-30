package ir.ahramit.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.widget.NumberPicker
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Build
import android.view.WindowInsets
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

class AhramitActivity : Activity() {
    private lateinit var pageHost: FrameLayout
    private lateinit var voiceStatus: TextView
    private lateinit var transcriptText: TextView
    private lateinit var repository: AhramitRepository
    private var selectedPeriod = "روز"
    private var viewAnchorMillis = System.currentTimeMillis()
    private var selectedCategoryId: String? = null
    private var downX = 0f
    private var downY = 0f
    private var selectedProfileImage: String? = null

    private val ui = Handler(Looper.getMainLooper())
    private val mic = AhramitMicrophone()
    private val engineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ahramit-native-engine").apply { isDaemon = true }
    }
    private val brainExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ahramit-neural-brain").apply { isDaemon = true }
    }
    @Volatile private var brainEngine: AhramitBrainEngine? = null
    @Volatile private var brainError: String? = null

    private val queuedChunks = AtomicInteger(0)
    @Volatile private var voiceActive = false
    @Volatile private var voiceSession = 0L
    @Volatile private var lastSpeechAt = 0L
    @Volatile private var nativeModels = 0L
    private var modelFiles: AhramitModelFiles? = null
    private var modelReady = false
    private var modelError: String? = null
    private val committedText = StringBuilder()
    private var partialText = ""

    private val silenceWatcher = object : Runnable {
        override fun run() {
            if (!voiceActive) return
            val silenceMs = SystemClock.elapsedRealtime() - lastSpeechAt
            if (silenceMs >= 10_000L) {
                finishVoice(true)
                return
            }
            voiceStatus.text = if (silenceMs >= 3_000L) "تمومه؟!  ادامه بده یا مکالمه را تمام کن" else "در حال گوش دادن… برای پایان، روی گوی بزن"
            ui.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = AhramitRepository(this)
        window.statusBarColor = Color.rgb(15, 23, 42)
        window.navigationBarColor = Color.rgb(15, 23, 42)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.rgb(15, 23, 42))
        // Android 15/16 enforce edge-to-edge for newer target SDKs. Keep app
        // controls clear of status/navigation bars on both new and old phones.
        root.setOnApplyWindowInsetsListener { view, insets ->
            val left: Int
            val top: Int
            val right: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                left = safe.left; top = safe.top; right = safe.right; bottom = safe.bottom
            } else {
                left = insets.systemWindowInsetLeft; top = insets.systemWindowInsetTop
                right = insets.systemWindowInsetRight; bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(left, top, right, bottom)
            insets
        }
        root.addView(CheckerboardView(this), FrameLayout.LayoutParams(-1, -1))
        pageHost = FrameLayout(this)
        root.addView(pageHost, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        showVoicePage()
        prepareOfflineModel()
        prepareBrainModel()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (abs(dx) > dp(76) && abs(dx) > abs(dy) * 1.25f) {
                    if (dx > 0) showManagementPage() else showVoicePage()
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun showVoicePage() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(10), dp(18), dp(22))
        }
        page.addView(makeHeader(), LinearLayout.LayoutParams(-1, dp(58)))
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val orb = VoiceOrbView(this).apply {
            contentDescription = "برای شروع یا پایان صحبت ضربه بزن"
            setOnClickListener { toggleVoice() }
        }
        center.addView(orb, LinearLayout.LayoutParams(dp(276), dp(276)))
        val title = label("هر چیزی توی ذهنت هست، بگو", 19f, C_TEXT, true).apply { gravity = Gravity.CENTER }
        val titleParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) }
        center.addView(title, titleParams)
        val subtitle = label("اهرمیت، برای مرتب‌کردن فکرهایت آماده است", 13f, C_MUTED, false).apply { gravity = Gravity.CENTER }
        center.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        voiceStatus = label(if (modelReady) "آماده‌ام؛ برای صحبت روی گوی بزن" else "در حال آماده‌سازی مدل گفتار فارسی…", 13f, C_MINT, true).apply { gravity = Gravity.CENTER }
        center.addView(voiceStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        transcriptText = label("", 16f, C_TEXT, false).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_RTL
            maxLines = 5
        }
        center.addView(transcriptText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        page.addView(center, LinearLayout.LayoutParams(-1, 0, 1f))
        val hint = label("با ضربه روی گوی صحبت کن؛ با کشیدن صفحه به راست وارد مدیریت دستی شو", 12f, C_MUTED, false).apply { gravity = Gravity.CENTER }
        page.addView(hint, LinearLayout.LayoutParams(-1, dp(34)))
        pageHost.removeAllViews()
        pageHost.addView(page, FrameLayout.LayoutParams(-1, -1))
    }

    private fun prepareOfflineModel() {
        Thread({
            try {
                modelFiles = AhramitModelStore.install(this)
                modelReady = modelFiles != null
                if (!modelReady) modelError = "مدل فارسی یا فایل تشخیص سکوت پیدا نشد"
            } catch (t: Throwable) {
                modelError = t.message ?: "خطا در آماده‌سازی مدل گفتار"
            }
            ui.post {
                if (!isFinishing && ::voiceStatus.isInitialized) {
                    voiceStatus.text = when {
                        !modelReady -> modelError ?: "مدل گفتار آماده نیست"
                        brainEngine != null -> "گفتار و مغز هوشمند آماده‌اند؛ برای صحبت روی گوی بزن"
                        brainError != null -> "گفتار آماده است؛ بارگذاری مغز هوشمند ناموفق بود"
                        else -> "آماده‌ام؛ برای صحبت روی گوی بزن"
                    }
                }
            }
        }, "ahramit-model-setup").start()
    }


    private fun prepareBrainModel() {
        brainExecutor.execute {
            try {
                val loaded = AhramitBrainFactory.load(applicationContext)
                brainEngine = loaded
                brainError = null

                if (loaded != null) {
                    ui.post {
                        if (!isFinishing && ::voiceStatus.isInitialized && modelReady) {
                            voiceStatus.text =
                                "گفتار و مغز هوشمند آماده‌اند؛ برای صحبت روی گوی بزن"
                        }
                    }
                }
            } catch (t: Throwable) {
                brainEngine = null
                brainError = t.message ?: "خطای بارگذاری مدل هوشمند"
                android.util.Log.e("AhramitBrain", "E5 initialization failed", t)

                ui.post {
                    if (!isFinishing && ::voiceStatus.isInitialized && modelReady) {
                        voiceStatus.text =
                            "گفتار آماده است؛ مغز هوشمند بارگذاری نشد"
                    }
                }
            }
        }
    }

    private fun toggleVoice() {
        if (voiceActive) { finishVoice(false); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        startVoice()
    }

    @Deprecated("Deprecated in Android API 33; retained for minSdk 23 compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startVoice()
            else if (::voiceStatus.isInitialized) voiceStatus.text = "برای دریافت صدای فارسی، اجازه میکروفون لازم است"
        }
    }

    private fun startVoice() {
        if (!modelReady) { voiceStatus.text = modelError ?: "مدل فارسی هنوز آماده نشده است"; return }
        val files = modelFiles ?: run { voiceStatus.text = "فایل‌های مدل گفتار در دسترس نیستند"; return }
        committedText.setLength(0)
        partialText = ""
        transcriptText.text = ""
        voiceActive = true
        voiceSession = 0L
        lastSpeechAt = SystemClock.elapsedRealtime()
        voiceStatus.text = "در حال آماده‌سازی میکروفون…"
        engineExecutor.execute {
            try {
                if (nativeModels == 0L) {
                    val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(1).coerceAtMost(2)
                    nativeModels = AhramitNative.nativeLoadPaths(files.recognizer.absolutePath, files.vad.absolutePath, threads)
                    check(nativeModels != 0L) { "بارگذاری مدل تشخیص گفتار ناموفق بود" }
                }
                val session = AhramitNative.nativeSessionNew(nativeModels, "fa", "fa", 0)
                check(session != 0L) { "موتور تشخیص گفتار شروع نشد" }
                voiceSession = session
                ui.post {
                    if (!voiceActive) {
                        engineExecutor.execute {
                            AhramitNative.nativeSessionFinish(session)
                            AhramitNative.nativeSessionFree(session)
                            if (voiceSession == session) voiceSession = 0L
                        }
                        return@post
                    }
                    try {
                        mic.start { pcm, length, level -> onMicrophoneChunk(pcm, length, level) }
                        ui.removeCallbacks(silenceWatcher)
                        ui.post(silenceWatcher)
                        voiceStatus.text = "در حال گوش دادن…"
                    } catch (t: Throwable) {
                        voiceStatus.text = "خطا در دسترسی به میکروفون: ${t.message ?: "نامشخص"}"
                        finishVoice(false)
                    }
                }
            } catch (t: Throwable) {
                voiceActive = false
                ui.post { if (::voiceStatus.isInitialized) voiceStatus.text = "خطای موتور گفتار: ${t.message ?: "نامشخص"}" }
            }
        }
    }

    private fun onMicrophoneChunk(pcm: ByteArray, length: Int, level: Float) {
        if (!voiceActive) return
        if (level >= 0.10f) lastSpeechAt = SystemClock.elapsedRealtime()
        val session = voiceSession
        if (session == 0L || queuedChunks.incrementAndGet() > 8) { queuedChunks.decrementAndGet(); return }
        val samples = pcm16ToFloat(pcm, length)
        engineExecutor.execute {
            try {
                if (voiceSession == session) consumeSpeechEvents(AhramitNative.nativeSessionPush(session, samples, samples.size))
            } finally { queuedChunks.decrementAndGet() }
        }
    }

    private fun pcm16ToFloat(bytes: ByteArray, length: Int): FloatArray {
        val count = length / 2
        return FloatArray(count) { index ->
            val low = bytes[index * 2].toInt() and 0xff
            val high = bytes[index * 2 + 1].toInt()
            (((high shl 8) or low).toShort()) / 32768f
        }
    }

    private fun consumeSpeechEvents(json: String?) {
        try {
            val update = AhramitTranscript.apply(json, committedText.toString(), partialText)
            committedText.setLength(0); committedText.append(update.committed); partialText = update.partial
            val display = buildString {
                append(committedText)
                if (partialText.isNotBlank()) { if (isNotEmpty()) append(' '); append(partialText) }
            }
            ui.post { if (!isFinishing && ::transcriptText.isInitialized) transcriptText.text = display }
        } catch (_: Exception) { /* retain last stable text */ }
    }

    private fun finishVoice(automatic: Boolean) {
        if (!voiceActive && voiceSession == 0L) return
        voiceActive = false
        ui.removeCallbacks(silenceWatcher)
        mic.stop()

        val session = voiceSession
        if (session == 0L) {
            voiceStatus.text = if (committedText.isNotEmpty()) "گفتار دریافت شد" else "صدایی دریافت نشد"
            return
        }

        voiceStatus.text = "در حال نهایی‌کردن متن…"

        engineExecutor.execute {
            try {
                consumeSpeechEvents(AhramitNative.nativeSessionFinish(session))
            } finally {
                AhramitNative.nativeSessionFree(session)
                if (voiceSession == session) voiceSession = 0L
            }

            val text = committedText.toString().trim()

            // Schedule neural inference first. The Rust parser continues independently.
            val brainResult = AtomicReference<AhramitBrainPrediction?>(null)
            val brainFinished = CountDownLatch(1)
            val brainScheduled = text.isNotEmpty() && brainEngine != null

            if (brainScheduled) {
                try {
                    brainExecutor.execute {
                        try {
                            brainResult.set(brainEngine?.predict(text))
                        } catch (t: Throwable) {
                            android.util.Log.e("AhramitBrain", "E5 inference failed", t)
                        } finally {
                            brainFinished.countDown()
                        }
                    }
                } catch (t: Throwable) {
                    brainFinished.countDown()
                }
            } else {
                brainFinished.countDown()
            }

            // Existing Rust parser keeps extracting title, description, date and time.
            val parsedJson = if (text.isNotEmpty()) runCatching {
                val currentWeekday = (
                    PersianCalendar.calendar().get(Calendar.DAY_OF_WEEK) -
                        Calendar.SATURDAY + 7
                ) % 7
                AhramitNative.nativeParseTasks(text, currentWeekday)
            }.getOrNull() else null

            // Wait off the UI thread; parser and E5 have already worked in parallel.
            val brainPrediction = if (
                brainScheduled &&
                runCatching { brainFinished.await(30, TimeUnit.SECONDS) }.getOrDefault(false)
            ) brainResult.get() else null

            val finalParsedJson = mergeBrainIntent(parsedJson, brainPrediction)

            val isSuggestion = runCatching {
                JSONObject(finalParsedJson ?: "{}").optString("intent") == "suggest_now"
            }.getOrDefault(false)

            // The existing local planner remains responsible for task selection for now.
            val plannerJson = if (isSuggestion) runCatching {
                AhramitNative.nativeRecommend(buildPlannerRequest(text).toString())
            }.getOrNull() else null

            ui.post {
                if (!isFinishing && ::voiceStatus.isInitialized) {
                    if (text.isEmpty()) {
                        voiceStatus.text = "گفتاری تشخیص داده نشد؛ دوباره امتحان کن"
                    } else {
                        val result = applyVoiceIntent(text, finalParsedJson, plannerJson)

                        val baseStatus = when (result) {
                            "task" -> if (automatic) "کار ثبت شد ✓" else "انجام شد ✓"
                            "plan_today" -> "برنامه امروز آماده نمایش است ✓"
                            "plan_week" -> "برنامه این هفته آماده نمایش است ✓"
                            "suggest_now" -> "پیشنهاد آماده شد ✓"
                            "create_category" -> "دسته‌بندی ساخته شد ✓"
                            else -> "گفتار دریافت شد ✓"
                        }

                        val brainStatus = brainPrediction?.let {
                            val label = when (it.intent) {
                                "task" -> "ثبت وظیفه"
                                "create_category" -> "ساخت دسته"
                                "plan_today" -> "برنامه امروز"
                                "plan_week" -> "برنامه هفتگی"
                                "suggest_now" -> "پیشنهاد کار"
                                else -> it.intent
                            }
                            val percent = (it.intentConfidence * 100f).toInt()
                            val source = if (it.intentConfidence >= 0.60f) {
                                "استفاده شد"
                            } else {
                                "Parser جایگزین شد"
                            }
                            " · E5: $label، $percent٪ ($source)"
                        } ?: if (brainError != null) {
                            " · مدل E5 آماده نیست"
                        } else ""

                        voiceStatus.text = baseStatus + brainStatus
                    }
                }
            }
        }
    }

    private fun mergeBrainIntent(
        parserJson: String?,
        prediction: AhramitBrainPrediction?
    ): String? {
        if (prediction == null || prediction.intentConfidence < 0.60f) {
            return parserJson
        }

        return runCatching {
            JSONObject(parserJson ?: "{}")
                .put("intent", prediction.intent)
                .toString()
        }.getOrDefault(parserJson)
    }

private fun buildPlannerRequest(query: String): JSONObject {
        val nowMillis = System.currentTimeMillis()
        val now = PersianCalendar.calendar(nowMillis)
        val todayStart = PersianCalendar.startOfDay(nowMillis)
        val categories = repository.categories().associate { it.id to it.name }
        val taskArray = JSONArray()

        val activeTasks = repository.tasks()
            .filter { it.state == AhramitTaskState.ACTIVE }
            .sortedBy { it.dueAtMillis }
            .take(200)

        activeTasks.forEach { task ->
            val taskDayStart = PersianCalendar.startOfDay(task.dueAtMillis)
            val dayOffset = ((taskDayStart - todayStart) / 86_400_000L)
                .toInt().coerceIn(-365, 365)
            val item = JSONObject().apply {
                put("id", task.id)
                put("title", task.title)
                put("description", task.description)
                put("state", task.state.name)
                put("hasTime", task.hasTime)
                put("dueDayOffset", dayOffset)
                put("durationMinutes", task.durationMinutes ?: JSONObject.NULL)
                put("categoryName", categories[task.categoryId] ?: "")
            }

            if (task.hasTime) {
                val due = PersianCalendar.calendar(task.dueAtMillis)
                item.put(
                    "dueMinuteOfDay",
                    due.get(Calendar.HOUR_OF_DAY) * 60 + due.get(Calendar.MINUTE)
                )
            }
            taskArray.put(item)
        }

        val storedProfile = repository.profile()
        val profile = JSONObject().apply {
            put("name", storedProfile.optString("name", ""))
            put("age", storedProfile.optString("age", ""))
            put("interests", storedProfile.optString("interests", ""))
            put("experience", storedProfile.optString("experience", ""))
            put("boundaries", storedProfile.optString("boundaries", ""))
            put("extra", storedProfile.optString("extra", ""))
        }

        return JSONObject().apply {
            put("query", query)
            put("profile", profile)
            put(
                "nowMinuteOfDay",
                now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            )
            put("tasks", taskArray)
        }
    }

    private fun applyVoiceIntent(
        originalText: String,
        json: String?,
        plannerJson: String? = null
    ): String {

        val parsed = runCatching { JSONObject(json ?: "{}") }.getOrElse { JSONObject() }
        val intent = parsed.optString("intent", "task")
        when (intent) {
            "create_category" -> {
                val categoryName = parsed.optString("categoryName", "").trim()
                if (categoryName.isBlank()) {
                    toast("نام دسته‌بندی مشخص نشد؛ برای ساخت دستی نام و رنگ را انتخاب کن")
                } else {
                    runCatching { repository.addCategory(categoryName, C_PURPLE) }
                        .onSuccess { toast("دسته‌بندی «$categoryName» ساخته شد ✓") }
                        .onFailure { toast(it.message ?: "ساخت دسته‌بندی انجام نشد") }
                }
                return intent
            }
            "plan_today" -> {
                selectedCategoryId = null
                selectedPeriod = "روز"
                showManagementPage()
                return intent
            }
            "plan_week" -> {
                selectedCategoryId = null
                selectedPeriod = "هفته"
                showManagementPage()
                return intent
            }
            "suggest_now" -> {
                val recommendation = runCatching {
                    JSONObject(plannerJson ?: "{}")
                }.getOrElse { JSONObject() }

                val reason = recommendation.optString("reason", "")
                val taskId = recommendation.optString("recommendTaskId", "")
                    .takeIf { it.isNotBlank() && it != "null" }

                when {
                    reason == "profile_boundary" ->
                        toast("طبق خط قرمزی که در پروفایلت ثبت کردی، الان کاری پیشنهاد نمی‌کنم.")

                    reason == "no_active_tasks" ->
                        toast("فعلاً کار فعال و قابل‌پیشنهادی نداری.")

                    taskId == null ->
                        toast("فعلاً نتوانستم کار مناسبی پیشنهاد بدهم؛ دوباره امتحان کن.")

                    else -> {
                        val selected = repository.tasks().firstOrNull {
                            it.id == taskId && it.state == AhramitTaskState.ACTIVE
                        }
                        if (selected == null) {
                            toast("کار پیشنهادی دیگر فعال نیست؛ دوباره درخواست بده.")
                        } else {
                            toast("پیشنهاد اهرمیت: ${selected.title}")
                        }
                    }
                }
                return intent
            }
        }
        val taskArray = parsed.optJSONArray("tasks")
        if (taskArray != null) {
            val savedTitles = mutableListOf<String>()
            for (index in 0 until taskArray.length()) {
                val item = taskArray.optJSONObject(index) ?: continue
                val savedTitle = saveParsedTask(item, "")
                if (savedTitle.isNotBlank()) savedTitles += savedTitle
            }

            if (savedTitles.isEmpty()) {
                val fallbackTitle = saveParsedTask(parsed, originalText)
                toast("«$fallbackTitle» ثبت شد ✓")
            } else if (savedTitles.size == 1) {
                toast("«${savedTitles.first()}» ثبت شد ✓")
            } else {
                toast("${PersianCalendar.fa(savedTitles.size)} کار مستقل ثبت شد ✓")
            }
            return "task"
        }

        val title = saveParsedTask(parsed, originalText)
        toast("«$title» ثبت شد ✓")
        return "task"
    }

    private fun saveParsedTask(parsed: JSONObject, fallbackTitle: String): String {
        val title = parsed.optString("title", "").trim().ifBlank { fallbackTitle }.trim()
        if (title.isBlank()) return ""

        val description = parsed.optString("description", "")
        val dayOffset = if (parsed.isNull("dayOffset")) 0 else
            parsed.optInt("dayOffset", 0).coerceIn(-7, 365)

        val dueAt = PersianCalendar.dayOffset(dayOffset).let { dayStart ->
            val hour = if (parsed.isNull("hour")) null else
                parsed.optInt("hour", 0).coerceIn(0, 23)
            val minute = if (parsed.isNull("minute")) 0 else
                parsed.optInt("minute", 0).coerceIn(0, 59)

            if (hour == null) dayStart else PersianCalendar.calendar(dayStart).apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        val hasTime = !parsed.isNull("hour")
        val duration = if (parsed.isNull("durationMinutes")) null else
            parsed.optInt("durationMinutes").coerceIn(1, 1440)

        repository.saveTask(AhramitTask(
            id = UUID.randomUUID().toString(),
            title = title,
            description = description,
            dueAtMillis = dueAt,
            hasTime = hasTime,
            durationMinutes = duration,
            categoryId = autoCategory(title),
            state = AhramitTaskState.ACTIVE,
            createdAtMillis = System.currentTimeMillis()
        ))

        return title
    }

    override fun onDestroy() {
        voiceActive = false
        ui.removeCallbacks(silenceWatcher)
        mic.stop()
        if (!engineExecutor.isShutdown) {
            engineExecutor.execute {
                val session = voiceSession
                if (session != 0L) {
                    AhramitNative.nativeSessionFinish(session)
                    AhramitNative.nativeSessionFree(session)
                    voiceSession = 0L
                }
                if (nativeModels != 0L) { AhramitNative.nativeFree(nativeModels); nativeModels = 0L }
            }
            engineExecutor.shutdown()
        }
        if (!brainExecutor.isShutdown) {
            brainExecutor.execute {
                runCatching { brainEngine?.close() }
                brainEngine = null
            }
            brainExecutor.shutdown()
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Timeline and manual task management
    // ---------------------------------------------------------------------

    private fun showManagementPage() {
        if (voiceActive) finishVoice(false)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        page.addView(makeHeader("تایم‌لاین"), LinearLayout.LayoutParams(-1, dp(58)))
        page.addView(periodSelector(), LinearLayout.LayoutParams(-1, dp(48)))
        page.addView(dateNavigator(), LinearLayout.LayoutParams(-1, dp(46)))

        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(2), dp(10), dp(2), dp(18))
        }
        val now = PersianCalendar.startOfDay(viewAnchorMillis)
        val (rangeStart, rangeEnd) = PersianCalendar.periodRange(selectedPeriod, now)
        val title = when (selectedPeriod) {
            "سال" -> PersianCalendar.dateLabel(now).substringBefore(' ')
            "ماه" -> PersianCalendar.monthTitle(now)
            "هفته" -> "هفتهٔ ${PersianCalendar.dateLabel(PersianCalendar.startOfWeek(now))} · شروع از شنبه"
            else -> PersianCalendar.dateLabel(now, true)
        }
        body.addView(label(title, 21f, C_TEXT, true))
        val archiveCategory = selectedCategoryId == "done" || selectedCategoryId == "trash"
        val tasks = repository.tasks().filter { task ->
            taskMatchesCurrentCategory(task) && (archiveCategory || (task.dueAtMillis >= rangeStart && task.dueAtMillis < rangeEnd))
        }.sortedWith(compareBy<AhramitTask>({ if (it.hasTime) 1 else 0 }, { if (it.hasTime) it.dueAtMillis else 0L }, { it.createdAtMillis }))

        val untimed = tasks.filterNot { it.hasTime }
        val timed = tasks.filter { it.hasTime }
        val sectionGap = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }
        body.addView(sectionTitle(if (selectedCategoryId == "done") "کارهای انجام‌شده" else if (selectedCategoryId == "trash") "سطل زباله" else "کارهای بدون ساعت"), sectionGap)
        if (untimed.isEmpty()) body.addView(emptyLine("کار بدون ساعت در این بازه نداری"))
        else untimed.forEach { body.addView(taskRow(it), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }) }

        val dashed = DashedDivider(this)
        body.addView(dashed, LinearLayout.LayoutParams(-1, dp(22)).apply { topMargin = dp(12); bottomMargin = dp(4) })
        body.addView(sectionTitle("برنامه زمان‌بندی‌شده"))
        if (timed.isEmpty()) body.addView(emptyLine("زمان‌بندی‌ای برای این بازه ثبت نشده"))
        else timed.forEach { body.addView(scheduledTaskRow(it), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }) }

        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val add = actionButton("+  افزودن کار", C_PURPLE)
        add.setOnClickListener { showTaskDialog() }
        actions.addView(add, LinearLayout.LayoutParams(0, dp(52), 1f))
        page.addView(actions, LinearLayout.LayoutParams(-1, dp(58)))
        pageHost.removeAllViews(); pageHost.addView(page, FrameLayout.LayoutParams(-1, -1))
    }

    private fun dateNavigator(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val previous = smallButton("‹").apply { setOnClickListener { shiftView(-1) }; contentDescription = "بازه قبلی" }
        val next = smallButton("›").apply { setOnClickListener { shiftView(1) }; contentDescription = "بازه بعدی" }
        row.addView(previous, LinearLayout.LayoutParams(dp(42), dp(40)))
        row.addView(label("${PersianCalendar.dateLabel(PersianCalendar.startOfDay(viewAnchorMillis))}", 12f, C_MUTED, false).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(next, LinearLayout.LayoutParams(dp(42), dp(40)))
        return row
    }

    private fun shiftView(amount: Int) {
        viewAnchorMillis = PersianCalendar.calendar(viewAnchorMillis).apply {
            when (selectedPeriod) {
                "سال" -> add(Calendar.YEAR, amount)
                "ماه" -> add(Calendar.MONTH, amount)
                "هفته" -> add(Calendar.DAY_OF_MONTH, 7 * amount)
                else -> add(Calendar.DAY_OF_MONTH, amount)
            }
        }.timeInMillis
        showManagementPage()
    }

    private fun taskMatchesCurrentCategory(task: AhramitTask): Boolean = when (selectedCategoryId) {
        null -> task.state == AhramitTaskState.ACTIVE
        "done" -> task.state == AhramitTaskState.DONE
        "trash" -> task.state == AhramitTaskState.TRASH
        else -> task.state == AhramitTaskState.ACTIVE && task.categoryId == selectedCategoryId
    }

    private fun periodSelector(): View {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        listOf("سال", "ماه", "هفته", "روز").forEach { period ->
            val chip = TextView(this).apply {
                text = period; gravity = Gravity.CENTER; textSize = 13f; setTextColor(if (period == selectedPeriod) Color.WHITE else C_MUTED)
                background = rounded(if (period == selectedPeriod) C_PURPLE else Color.argb(110, 30, 41, 59), dp(14), if (period == selectedPeriod) C_PURPLE else Color.argb(70, 148, 163, 184))
                isClickable = true; isFocusable = true
                setOnClickListener { selectedPeriod = period; showManagementPage() }
            }
            bar.addView(chip, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(4); marginStart = dp(4) })
        }
        return bar
    }

    private fun scheduledTaskRow(task: AhramitTask): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        // A compact right-hand time ruler: the label and tick stay on the
        // right edge in RTL, while the task card sits to its left.
        val axis = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, dp(2), 0, 0)
        }
        axis.addView(label(PersianCalendar.timeLabel(task.dueAtMillis), 11f, C_MINT, true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.argb(135, 30, 41, 59), dp(8), Color.argb(120, 52, 211, 153))
            setPadding(dp(3), dp(5), dp(3), dp(5))
        }, LinearLayout.LayoutParams(-1, -2))
        val tick = View(this).apply { setBackgroundColor(Color.argb(165, 124, 58, 237)) }
        axis.addView(tick, LinearLayout.LayoutParams(dp(2), dp(38)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        row.addView(axis, LinearLayout.LayoutParams(dp(66), -2).apply { marginEnd = dp(5) })
        row.addView(taskRow(task, showTime = false), LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun taskRow(task: AhramitTask, showTime: Boolean = true): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = rounded(Color.argb(190, 22, 34, 57), dp(15), Color.argb(80, 148, 163, 184))
            setPadding(dp(10), dp(10), dp(8), dp(10))
            setOnClickListener { showTaskDialog(task) }
            setOnLongClickListener { confirmMoveToTrash(task); true }
        }
        val category = repository.categories().firstOrNull { it.id == task.categoryId }
        val dot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(category?.color ?: C_PURPLE) } }
        row.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginStart = dp(10) })
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        info.addView(label(task.title, 15f, C_TEXT, true))
        val detail = buildString {
            append(category?.name ?: "انبار شهر")
            append(" · ")
            append(PersianCalendar.dateLabel(task.dueAtMillis))
            if (task.hasTime && showTime) append(" · ${PersianCalendar.timeLabel(task.dueAtMillis)}")
            if (task.durationMinutes != null) append(" · ${PersianCalendar.fa(task.durationMinutes)} دقیقه")
        }
        info.addView(label(detail, 11f, C_MUTED, false), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        val state = when (task.state) {
            AhramitTaskState.ACTIVE -> "✓"
            AhramitTaskState.DONE -> "↶"
            AhramitTaskState.TRASH -> "×"
        }
        val done = smallButton(state).apply {
            setTextColor(if (task.state == AhramitTaskState.ACTIVE) C_MINT else C_TEXT)
            setOnClickListener {
                when (task.state) {
                    AhramitTaskState.ACTIVE -> repository.updateState(task.id, AhramitTaskState.DONE)
                    AhramitTaskState.DONE -> repository.updateState(task.id, AhramitTaskState.ACTIVE)
                    AhramitTaskState.TRASH -> repository.deletePermanently(task.id)
                }
                showManagementPage()
            }
            contentDescription = when (task.state) { AhramitTaskState.ACTIVE -> "انجام شد"; AhramitTaskState.DONE -> "بازگردانی"; AhramitTaskState.TRASH -> "حذف دائمی" }
        }
        row.addView(done, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(4) })
        return row
    }

    private fun showJalaliDatePicker(initialMillis: Long, onSelected: (Triple<Int, Int, Int>) -> Unit) {
        val current = PersianCalendar.jalaliParts(initialMillis)
        val yearPicker = NumberPicker(this).apply { minValue = 1300; maxValue = 1500; value = current.first }
        val monthPicker = NumberPicker(this).apply {
            minValue = 1; maxValue = 12; value = current.second
            displayedValues = PersianCalendar.monthNames.toTypedArray()
        }
        val dayPicker = NumberPicker(this).apply { minValue = 1; maxValue = PersianCalendar.daysInJalaliMonth(current.first, current.second); value = current.third }
        fun refreshDays() {
            val oldDay = dayPicker.value
            dayPicker.displayedValues = null
            dayPicker.minValue = 1
            dayPicker.maxValue = PersianCalendar.daysInJalaliMonth(yearPicker.value, monthPicker.value)
            dayPicker.value = oldDay.coerceAtMost(dayPicker.maxValue)
            dayPicker.displayedValues = (1..dayPicker.maxValue).map { PersianCalendar.fa(it) }.toTypedArray()
        }
        yearPicker.displayedValues = (yearPicker.minValue..yearPicker.maxValue).map { PersianCalendar.fa(it) }.toTypedArray()
        dayPicker.displayedValues = (1..dayPicker.maxValue).map { PersianCalendar.fa(it) }.toTypedArray()
        yearPicker.setOnValueChangedListener { _, _, _ -> refreshDays() }
        monthPicker.setOnValueChangedListener { _, _, _ -> refreshDays() }
        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER
            addView(dayPicker, LinearLayout.LayoutParams(0, dp(150), 1f))
            addView(monthPicker, LinearLayout.LayoutParams(0, dp(150), 1.4f))
            addView(yearPicker, LinearLayout.LayoutParams(0, dp(150), 1f))
        }
        AlertDialog.Builder(this).setTitle("انتخاب تاریخ شمسی").setView(columns)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("تأیید") { _, _ -> onSelected(Triple(yearPicker.value, monthPicker.value, dayPicker.value)) }
            .show()
    }

    private fun showTaskDialog(existing: AhramitTask? = null, initialTitle: String = "") {
        val editing = existing != null
        val titleInput = editField("عنوان کار", existing?.title ?: initialTitle).apply { textSize = 16f }
        val descriptionInput = editField("توضیحات (اختیاری)", existing?.description ?: "").apply { minLines = 2; gravity = Gravity.TOP or Gravity.RIGHT }
        var dueAt = existing?.dueAtMillis ?: PersianCalendar.startOfDay(viewAnchorMillis)
        var hasTime = existing?.hasTime ?: false
        var duration = existing?.durationMinutes
        val dateButton = actionButton("تاریخ: ${PersianCalendar.dateLabel(dueAt)}", Color.rgb(51, 65, 85))
        val timeButton = actionButton(if (hasTime) "ساعت: ${PersianCalendar.timeLabel(dueAt)}" else "افزودن ساعت", Color.rgb(51, 65, 85))
        val timedCheck = CheckBox(this).apply { text = "این کار ساعت مشخص دارد"; setTextColor(C_TEXT); isChecked = hasTime }
        val durationInput = editField("مدت به دقیقه (اختیاری)", duration?.toString() ?: "").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        dateButton.setOnClickListener {
            showJalaliDatePicker(dueAt) { selectedDate ->
                val oldClock = PersianCalendar.calendar(dueAt)
                dueAt = PersianCalendar.fromJalali(selectedDate.first, selectedDate.second, selectedDate.third).let { midnight ->
                    if (!hasTime) midnight else PersianCalendar.calendar(midnight).apply {
                        set(Calendar.HOUR_OF_DAY, oldClock.get(Calendar.HOUR_OF_DAY))
                        set(Calendar.MINUTE, oldClock.get(Calendar.MINUTE))
                    }.timeInMillis
                }
                dateButton.text = "تاریخ: ${PersianCalendar.dateLabel(dueAt)}"
            }
        }
        timeButton.setOnClickListener {
            val c = PersianCalendar.calendar(dueAt)
            TimePickerDialog(this, { _, hour, minute ->
                dueAt = PersianCalendar.calendar(dueAt).apply { set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
                hasTime = true; timedCheck.isChecked = true
                timeButton.text = "ساعت: ${PersianCalendar.timeLabel(dueAt)}"
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true).show()
        }
        timedCheck.setOnCheckedChangeListener { _, checked -> hasTime = checked }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL; setPadding(dp(18), dp(8), dp(18), dp(4))
            addView(titleInput, LinearLayout.LayoutParams(-1, dp(54)))
            addView(descriptionInput, LinearLayout.LayoutParams(-1, dp(82)).apply { topMargin = dp(8) })
            addView(dateButton, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(10) })
            addView(timedCheck, LinearLayout.LayoutParams(-1, dp(44)))
            addView(timeButton, LinearLayout.LayoutParams(-1, dp(44)))
            addView(durationInput, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(6) })
            addView(label("دسته‌بندی به‌صورت خودکار انتخاب می‌شود", 11f, C_MUTED, false), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        val dialog = AlertDialog.Builder(this).setTitle(if (editing) "ویرایش کار" else "کار جدید").setView(content)
            .setNegativeButton("انصراف", null)
            .setPositiveButton(if (editing) "ذخیره تغییرات" else "ثبت کار", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cleanTitle = titleInput.text.toString().trim()
                if (cleanTitle.isEmpty()) { titleInput.error = "عنوان کار را وارد کن"; return@setOnClickListener }
                if (!hasTime) dueAt = PersianCalendar.startOfDay(dueAt)
                val durationValue = durationInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 1440)
                val task = AhramitTask(
                    id = existing?.id ?: UUID.randomUUID().toString(), title = cleanTitle,
                    description = descriptionInput.text.toString().trim(), dueAtMillis = dueAt,
                    hasTime = hasTime, durationMinutes = durationValue,
                    categoryId = existing?.categoryId ?: autoCategory(cleanTitle),
                    state = existing?.state ?: AhramitTaskState.ACTIVE,
                    createdAtMillis = existing?.createdAtMillis ?: System.currentTimeMillis()
                )
                repository.saveTask(task)
                dialog.dismiss()
                showManagementPage()
                toast(if (editing) "تغییرات ذخیره شد ✓" else "کار ثبت شد ✓")
            }
        }
        dialog.show()
    }

    private fun autoCategory(title: String): String {
        val normalized = title.replace('ي', 'ی').replace('ك', 'ک')
        return if (normalized.contains("جلسه") || normalized.contains("قرار") || normalized.contains("تماس")) "gate" else "storage"
    }

    private fun confirmMoveToTrash(task: AhramitTask) {
        AlertDialog.Builder(this).setTitle("انتقال به سطل زباله").setMessage("«${task.title}» به سطل زباله منتقل شود؟")
            .setNegativeButton("انصراف", null).setPositiveButton("انتقال") { _, _ -> repository.updateState(task.id, AhramitTaskState.TRASH); showManagementPage() }.show()
    }

    // ---------------------------------------------------------------------
    // Category drawer, search, profile and settings
    // ---------------------------------------------------------------------

    private fun makeHeader(heading: String = "اهرمیت"): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val menuButton = smallButton("☰").apply { contentDescription = "منوی دسته‌بندی‌ها"; setOnClickListener { openMenu() } }
        row.addView(menuButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        val name = label(heading, 19f, C_TEXT, true)
        row.addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        val profile = FrameLayout(this).apply {
            background = rounded(Color.rgb(51, 65, 85), dp(24), Color.rgb(124, 58, 237))
            clipToOutline = true
            contentDescription = "پروفایل"
            val avatar = ImageView(this@AhramitActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                val uriText = selectedProfileImage ?: repository.profile().optString("imageUri")
                if (uriText.isNotBlank()) runCatching {
                    contentResolver.openInputStream(android.net.Uri.parse(uriText))?.use { setImageBitmap(BitmapFactory.decodeStream(it)) }
                }
            }
            addView(avatar, FrameLayout.LayoutParams(-1, -1))
            if (avatar.drawable == null) {
                val fallback = label("پ", 19f, C_TEXT, true).apply { gravity = Gravity.CENTER }
                addView(fallback, FrameLayout.LayoutParams(-1, -1))
            }
            setOnClickListener { showProfileDialog() }
        }
        row.addView(profile, LinearLayout.LayoutParams(dp(48), dp(48)))
        return row
    }

    private fun openMenu() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL; setPadding(dp(18), dp(14), dp(18), dp(14)) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val profileQuick = FrameLayout(this).apply {
            background = rounded(Color.rgb(51, 65, 85), dp(22), C_PURPLE)
            clipToOutline = true
            val avatar = ImageView(this@AhramitActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                val uriText = selectedProfileImage ?: repository.profile().optString("imageUri")
                if (uriText.isNotBlank()) runCatching {
                    contentResolver.openInputStream(android.net.Uri.parse(uriText))?.use { setImageBitmap(BitmapFactory.decodeStream(it)) }
                }
            }
            addView(avatar, FrameLayout.LayoutParams(-1, -1))
            if (avatar.drawable == null) addView(label("پ", 17f, C_TEXT, true).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
            contentDescription = "پروفایل"
            setOnClickListener { menuDialog?.dismiss(); showProfileDialog() }
        }
        top.addView(profileQuick, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(5) })
        top.addView(smallButton("⌕").apply { contentDescription = "جست‌وجو"; setOnClickListener { searchTasks(); menuDialog?.dismiss() } }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(5) })
        top.addView(smallButton("＋").apply { contentDescription = "افزودن دسته‌بندی"; setOnClickListener { menuDialog?.dismiss(); showAddCategoryDialog() } }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(5) })
        top.addView(smallButton("⚙").apply { contentDescription = "تنظیمات"; setOnClickListener { menuDialog?.dismiss(); showSettingsDialog() } }, LinearLayout.LayoutParams(0, dp(44), 1f))
        panel.addView(top)
        panel.addView(label("دسته‌بندی‌ها", 17f, C_TEXT, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18); bottomMargin = dp(8) })
        val defaults = repository.categories().filter { it.system }
        val systemFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = rounded(Color.argb(55, 239, 68, 68), dp(17), Color.argb(205, 239, 68, 68))
        }
        defaults.forEach { category -> systemFrame.addView(categoryRow(category, true)) }
        panel.addView(systemFrame, LinearLayout.LayoutParams(-1, -2))
        panel.addView(DashedDivider(this), LinearLayout.LayoutParams(-1, dp(20)).apply { topMargin = dp(4); bottomMargin = dp(4) })
        repository.categories().filterNot { it.system }.forEach { category -> panel.addView(categoryRow(category, false)) }
        panel.addView(actionButton("افزودن دسته‌بندی", C_PURPLE).apply { setOnClickListener { menuDialog?.dismiss(); showAddCategoryDialog() } }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })
        panel.addView(actionButton("پروفایل و اطلاعات فردی", Color.rgb(51, 65, 85)).apply { setOnClickListener { menuDialog?.dismiss(); showProfileDialog() } }, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(8) })
        menuDialog = AlertDialog.Builder(this).setView(panel).setNegativeButton("بستن", null).create()
        menuDialog?.show()
    }

    private var menuDialog: AlertDialog? = null

    private fun categoryRow(category: AhramitCategory, system: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (system) rounded(Color.argb(75, 30, 41, 59), dp(10), Color.argb(0, 0, 0, 0))
                else rounded(Color.argb(130, 30, 41, 59), dp(12), Color.argb(65, 148, 163, 184))
            setOnClickListener { selectedCategoryId = category.id; menuDialog?.dismiss(); showManagementPage() }
        }
        val dot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(category.color) } }
        row.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginStart = dp(10) })
        row.addView(label(category.name, 14f, C_TEXT, system), LinearLayout.LayoutParams(0, -2, 1f))
        val count = when (category.id) {
            "done" -> repository.tasks().count { it.state == AhramitTaskState.DONE }
            "trash" -> repository.tasks().count { it.state == AhramitTaskState.TRASH }
            else -> repository.tasks().count { it.state == AhramitTaskState.ACTIVE && it.categoryId == category.id }
        }
        row.addView(label(PersianCalendar.fa(count), 12f, C_MUTED, false))
        return row
    }

    private fun showAddCategoryDialog() {
        val name = editField("نام دسته‌بندی", "")
        val colors = listOf(0xFF7C3AED.toInt(), 0xFF34D399.toInt(), 0xFF06B6D4.toInt(), 0xFFF59E0B.toInt(), 0xFFF472B6.toInt(), 0xFF60A5FA.toInt())
        var chosen = colors.first()
        val palette = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        colors.forEach { color ->
            val chip = TextView(this).apply {
                text = if (color == chosen) "✓" else "●"; gravity = Gravity.CENTER; textSize = 20f; setTextColor(color)
                setOnClickListener { chosen = color; for (i in 0 until palette.childCount) (palette.getChildAt(i) as TextView).text = if (colors[i] == chosen) "✓" else "●" }
            }
            palette.addView(chip, LinearLayout.LayoutParams(0, dp(46), 1f))
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(4)); addView(name); addView(label("رنگ", 12f, C_MUTED, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }); addView(palette) }
        val dialog = AlertDialog.Builder(this).setTitle("دسته‌بندی تازه").setView(content).setNegativeButton("انصراف", null).setPositiveButton("ساخت", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try { repository.addCategory(name.text.toString(), chosen); dialog.dismiss(); showManagementPage(); toast("دسته‌بندی ساخته شد ✓") }
                catch (t: Throwable) { name.error = t.message ?: "نام معتبر نیست" }
            }
        }
        dialog.show()
    }

    private fun searchTasks() {
        val query = editField("جست‌وجو در همه کارها", "")
        AlertDialog.Builder(this).setTitle("جست‌وجو").setView(query).setNegativeButton("بستن", null)
            .setPositiveButton("جست‌وجو") { _, _ ->
                val q = query.text.toString().trim()
                val results = repository.tasks().filter { it.title.contains(q, true) || it.description.contains(q, true) }
                val text = if (results.isEmpty()) "نتیجه‌ای پیدا نشد" else results.joinToString("\n\n") { "• ${it.title} — ${PersianCalendar.dateLabel(it.dueAtMillis)}" }
                AlertDialog.Builder(this).setTitle("نتایج جست‌وجو").setMessage(text).setPositiveButton("باشه", null).show()
            }.show()
    }

    private fun showProfileDialog() {
        val old = repository.profile()
        val name = editField("نام", old.optString("name"))
        val age = editField("سن", old.optString("age")).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val interests = editField("علایق", old.optString("interests"))
        val experience = editField("تجربیات", old.optString("experience"))
        val boundaries = editField("خط قرمزهای زندگی", old.optString("boundaries"))
        val extra = editField("اطلاعات بیشتر", old.optString("extra")).apply { minLines = 3; gravity = Gravity.TOP or Gravity.RIGHT }
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL; setPadding(dp(12), dp(4), dp(12), dp(4)) }
        val avatar = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.rgb(51, 65, 85), dp(32), Color.rgb(124, 58, 237))
            val uriText = selectedProfileImage ?: old.optString("imageUri")
            if (uriText.isNotBlank()) runCatching { contentResolver.openInputStream(android.net.Uri.parse(uriText))?.use { setImageBitmap(BitmapFactory.decodeStream(it)) } }
            setOnClickListener { val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }; startActivityForResult(pick, REQ_PROFILE_IMAGE) }
        }
        form.addView(avatar, LinearLayout.LayoutParams(dp(76), dp(76)).apply { gravity = Gravity.CENTER; bottomMargin = dp(8) })
        form.addView(label("برای انتخاب تصویر پروفایل روی عکس بزن", 11f, C_MUTED, false).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        form.addField("نام", name); form.addField("سن", age); form.addField("علایق", interests); form.addField("تجربیات", experience); form.addField("خط قرمزهای زندگی", boundaries); form.addField("اطلاعات بیشتر", extra)
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(form) }
        AlertDialog.Builder(this).setTitle("اطلاعات فردی").setView(scroll).setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره") { _, _ ->
                repository.saveProfile(JSONObject().put("name", name.text.toString()).put("age", age.text.toString())
                    .put("interests", interests.text.toString()).put("experience", experience.text.toString())
                    .put("boundaries", boundaries.text.toString()).put("extra", extra.text.toString()).put("imageUri", selectedProfileImage ?: old.optString("imageUri")))
                toast("اطلاعات ذخیره شد ✓")
            }.show()
    }

    private fun showSettingsDialog() {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL; setPadding(dp(18), dp(8), dp(18), dp(4)) }
        content.addView(actionButton("خروجی پشتیبان", C_PURPLE).apply { setOnClickListener { launchBackupExport() } }, LinearLayout.LayoutParams(-1, dp(48)))
        content.addView(actionButton("وارد کردن پشتیبان", Color.rgb(51, 65, 85)).apply { setOnClickListener { launchBackupImport() } }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
        content.addView(label("صدای اعلان‌ها و زنگ هشدار", 14f, C_TEXT, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        val sounds = listOf("پیش‌فرض", "ملایم", "بدون صدا")
        sounds.forEach { sound ->
            val button = Button(this).apply { text = if (repository.setting("sound", "پیش‌فرض") == sound) "✓  $sound" else sound; setOnClickListener { repository.setSetting("sound", sound); toast("صدای اعلان ذخیره شد") } }
            content.addView(button, LinearLayout.LayoutParams(-1, dp(44)))
        }
        content.addView(DashedDivider(this), LinearLayout.LayoutParams(-1, dp(18)).apply { topMargin = dp(10) })
        content.addView(label("درباره ما", 14f, C_TEXT, true))
        content.addView(label("این اپ ساخته شده‌ با عشق توسط تیم اهرمیت برای هموطن های عزیزمون. امیدواریم اندکی کمک کرده باشیم.", 12f, C_MUTED, false), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(content) }
        AlertDialog.Builder(this).setTitle("تنظیمات").setView(scroll).setPositiveButton("بستن", null).show()
    }

    private fun launchBackupExport() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"; putExtra(Intent.EXTRA_TITLE, "ahramit-backup.json")
        }
        startActivityForResult(intent, REQ_EXPORT)
    }

    private fun launchBackupImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/json" }
        startActivityForResult(intent, REQ_IMPORT)
    }

    @Deprecated("Deprecated in Android API 33; retained for minSdk 23 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data ?: return
        try {
            when (requestCode) {
                REQ_EXPORT -> contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(repository.exportJson()) }
                REQ_IMPORT -> {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: error("فایل خوانده نشد")
                    repository.importJson(text)
                    toast("پشتیبان بازیابی شد ✓")
                    showManagementPage()
                }
                REQ_PROFILE_IMAGE -> {
                    selectedProfileImage = uri.toString()
                    runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    val profile = repository.profile().put("imageUri", selectedProfileImage)
                    repository.saveProfile(profile)
                    toast("تصویر پروفایل انتخاب شد ✓")
                }
            }
        } catch (t: Throwable) { toast("خطا: ${t.message ?: "عملیات انجام نشد"}") }
    }

    // ---------------------------------------------------------------------
    // View helpers
    // ---------------------------------------------------------------------

    private fun sectionTitle(text: String): TextView = label(text, 14f, C_MINT, true)
    private fun emptyLine(text: String): View = label(text, 12f, C_MUTED, false).apply { setPadding(dp(4), dp(10), dp(4), dp(10)) }
    private fun actionButton(text: String, color: Int): TextView = TextView(this).apply {
        this.text = text; gravity = Gravity.CENTER; textSize = 14f; setTextColor(Color.WHITE); typeface = regularFont
        background = rounded(color, dp(15), Color.argb(100, 203, 213, 225)); isClickable = true; isFocusable = true
    }
    private fun smallButton(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 21f; gravity = Gravity.CENTER; includeFontPadding = false; setTextColor(C_TEXT); typeface = regularFont
        background = rounded(Color.argb(155, 30, 41, 59), dp(16), Color.argb(100, 148, 163, 184)); isClickable = true; isFocusable = true
    }
    private val regularFont: Typeface by lazy { runCatching { Typeface.createFromAsset(assets, "fonts/Vazirmatn-Regular.ttf") }.getOrDefault(Typeface.create("sans-serif", Typeface.NORMAL)) }
    private val boldFont: Typeface by lazy { runCatching { Typeface.createFromAsset(assets, "fonts/Vazirmatn-Bold.ttf") }.getOrDefault(Typeface.create("sans-serif", Typeface.BOLD)) }

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); textDirection = View.TEXT_DIRECTION_RTL
        typeface = if (bold) boldFont else regularFont
        includeFontPadding = false
    }
    private fun editField(hint: String, value: String): EditText = EditText(this).apply {
        this.hint = hint; setText(value); setTextColor(C_TEXT); setHintTextColor(C_MUTED); textDirection = View.TEXT_DIRECTION_RTL
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START; background = rounded(Color.argb(145, 30, 41, 59), dp(12), Color.argb(100, 148, 163, 184))
        setPadding(dp(12), dp(6), dp(12), dp(6)); setSingleLine(false); typeface = regularFont
    }
    private fun LinearLayout.addField(caption: String, field: EditText) {
        addView(label(caption, 12f, C_MUTED, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addView(field, LinearLayout.LayoutParams(-1, if (field.minLines > 1) dp(90) else dp(50)).apply { topMargin = dp(4) })
    }
    private fun rounded(fill: Int, radius: Int, stroke: Int): GradientDrawable = GradientDrawable().apply { setColor(fill); cornerRadius = radius.toFloat(); setStroke(dp(1), stroke) }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val REQ_MIC = 410
        private const val REQ_EXPORT = 411
        private const val REQ_IMPORT = 412
        private const val REQ_PROFILE_IMAGE = 413
        private const val C_TEXT = 0xFFF8FAFC.toInt()
        private const val C_MUTED = 0xFF94A3B8.toInt()
        private const val C_PURPLE = 0xFF7C3AED.toInt()
        private const val C_MINT = 0xFF34D399.toInt()
    }
}

private class CheckerboardView(context: android.content.Context) : View(context) {
    private val paint = Paint()
    private val tile = (30 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        var y = 0; var row = 0
        while (y < height) {
            var x = 0; var col = 0
            while (x < width) {
                paint.color = if ((row + col) % 2 == 0) Color.rgb(16, 27, 48) else Color.rgb(14, 24, 43)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + tile).toFloat(), (y + tile).toFloat(), paint)
                x += tile; col++
            }
            y += tile; row++
        }
    }
}

private class VoiceOrbView(context: android.content.Context) : View(context) {
    init { isClickable = true; isFocusable = true }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private val density = resources.displayMetrics.density
    private val frame = object : Runnable { override fun run() { phase += 0.055f; invalidate(); postDelayed(this, 60L) } }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(frame) }
    override fun onDetachedFromWindow() { removeCallbacks(frame); super.onDetachedFromWindow() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f; val cy = height / 2f
        val base = min(width, height) * 0.34f
        val radius = base * (1f + 0.025f * sin(phase.toDouble()).toFloat())
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(cx, cy, radius * 1.65f,
            intArrayOf(Color.argb(0, 124, 58, 237), Color.argb(42, 124, 58, 237), Color.argb(0, 124, 58, 237)),
            floatArrayOf(0.35f, 0.76f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, radius * 1.65f, paint)
        paint.shader = RadialGradient(cx - radius * 0.28f, cy - radius * 0.34f, radius * 1.35f,
            intArrayOf(Color.rgb(196, 160, 255), Color.rgb(124, 58, 237), Color.rgb(49, 25, 100)),
            floatArrayOf(0f, 0.48f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, radius, paint); paint.shader = null
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.2f * density; paint.color = Color.argb(120, 221, 204, 255)
        canvas.drawCircle(cx, cy, radius * 0.94f, paint); paint.style = Paint.Style.FILL
        for (i in 0 until 72) {
            val angle = i * 2.399963f + phase * 0.10f
            val fraction = 0.14f + ((i * 37) % 100) / 100f * 0.74f
            val rr = radius * fraction
            val x = cx + kotlin.math.cos(angle.toDouble()).toFloat() * rr
            val y = cy + kotlin.math.sin(angle.toDouble()).toFloat() * rr
            paint.color = Color.argb(24 + (i % 5) * 13, 238, 226, 255)
            canvas.drawCircle(x, y, (0.7f + (i % 3) * 0.25f) * density, paint)
        }
    }
}

private class DashedDivider(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 148, 163, 184); strokeWidth = 1.5f * resources.displayMetrics.density
        style = Paint.Style.STROKE; pathEffect = android.graphics.DashPathEffect(floatArrayOf(7f, 6f), 0f)
    }
    override fun onDraw(canvas: Canvas) { super.onDraw(canvas); canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, paint) }
}
