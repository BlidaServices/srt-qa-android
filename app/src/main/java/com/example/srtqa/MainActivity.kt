package com.example.srtqa

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.content.pm.ServiceInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureChannel(this)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { AppScreen() }
            }
        }
    }
}

data class UiState(
    val keysPath: String = "/storage/emulated/0/Download/gemini_keys.txt",
    val srtPath: String = "/storage/emulated/0/Download/srt",
    val status: String = "جاهز",
    val running: Boolean = false,
    val logs: List<String> = emptyList()
)

class MainViewModel : ViewModel() {
    var state by mutableStateOf(UiState())
        private set
    fun updateKeys(v: String) { state = state.copy(keysPath = v) }
    fun updateSrt(v: String) { state = state.copy(srtPath = v) }
    fun setStatus(v: String) { state = state.copy(status = v) }
    fun setRunning(v: Boolean) { state = state.copy(running = v) }
    fun addLog(v: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        state = state.copy(logs = (listOf("[$ts] $v") + state.logs).take(200))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreen(vm: MainViewModel = viewModel()) {
    val ctx = LocalContext.current
    val workInfo by WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkLiveData("srtqa").observeAsState(initial = emptyList())
    val info = workInfo.firstOrNull()
    LaunchedEffect(info?.state, info?.progress) {
        val p = info?.progress
        val msg = p?.getString("msg")
        if (!msg.isNullOrBlank()) vm.addLog(msg)
        when (info?.state) {
            WorkInfo.State.RUNNING -> { vm.setRunning(true); vm.setStatus(msg ?: "يعمل...") }
            WorkInfo.State.SUCCEEDED -> { vm.setRunning(false); vm.setStatus("اكتمل") }
            WorkInfo.State.FAILED -> { vm.setRunning(false); vm.setStatus("فشل") }
            WorkInfo.State.CANCELLED -> { vm.setRunning(false); vm.setStatus("تم الإيقاف") }
            else -> {}
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("SRT QA Processor") }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(vm.state.keysPath, { vm.updateKeys(it) }, label = { Text("مسار ملف المفاتيح") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(vm.state.srtPath, { vm.updateSrt(it) }, label = { Text("مسار مجلد SRT") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Text("الحالة: ${vm.state.status}", style = MaterialTheme.typography.bodyLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { startWork(ctx, vm.state.keysPath, vm.state.srtPath); vm.setRunning(true); vm.setStatus("بدأ...") }, enabled = !vm.state.running) { Text("ابدأ") }
                OutlinedButton(onClick = { WorkManager.getInstance(ctx).cancelUniqueWork("srtqa"); vm.setRunning(false); vm.setStatus("تم الإيقاف") }) { Text("إيقاف") }
            }
            Text("السجل", style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.fillMaxSize()) {
                items(vm.state.logs) { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

fun startWork(ctx: Context, keysPath: String, srtPath: String) {
    val req = OneTimeWorkRequestBuilder<SrtQaWorker>()
        .setInputData(workDataOf("keysPath" to keysPath, "srtPath" to srtPath))
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .build()
    WorkManager.getInstance(ctx).enqueueUniqueWork("srtqa", ExistingWorkPolicy.REPLACE, req)
}

fun ensureChannel(ctx: Context) {
    if (Build.VERSION.SDK_INT >= 26) {
        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.createNotificationChannel(NotificationChannel("srtqa", "SRT QA", NotificationManager.IMPORTANCE_LOW))
    }
}

class SrtQaWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val keysPath = inputData.getString("keysPath").orEmpty()
        val srtPath = inputData.getString("srtPath").orEmpty()
        val keys = File(keysPath).takeIf { it.exists() }?.readLines()?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
        if (keys.isEmpty()) return@withContext fail("لا توجد مفاتيح في $keysPath")
        val dir = File(srtPath)
        val files = dir.walkTopDown().filter { it.isFile && (it.extension.lowercase() == "srt" || it.extension.lowercase() == "vtt") }.sortedBy { it.name }.toList()
        if (files.isEmpty()) return@withContext fail("لا توجد ملفات SRT في $srtPath")
        val outDir = File(dir, "_qa_out").apply { mkdirs() }
        val stateFile = File(outDir, "state.json")
        val done = mutableSetOf<String>()
        if (stateFile.exists()) {
            runCatching { JSONObject(stateFile.readText()).optJSONArray("done")?.let { arr -> for (i in 0 until arr.length()) done += arr.optString(i) } }
        }

        var keyIndex = 0
        var ok = 0
        val total = files.size
        for (file in files) {
            if (isStopped) break
            if (done.contains(file.name)) continue
            val srt = runCatching { file.readText().take(40000) }.getOrDefault("")
            if (srt.isBlank()) { markDone(stateFile, done, file.name); continue }
            setForegroundSafe("يعالج ${file.name} ($ok/$total)")
            setProgress(workDataOf("msg" to "يعالج ${file.name}"))

            var success = false
            var attempts = 0
            while (!success && attempts < keys.size) {
                val key = keys[keyIndex % keys.size]
                keyIndex++
                attempts++
                val res = callGemini(key, file.nameWithoutExtension, srt)
                when {
                    res.code == 200 && res.text != null -> {
                        File(outDir, file.nameWithoutExtension + ".json").writeText(res.text)
                        ok++
                        done += file.name
                        saveState(stateFile, done)
                        setProgress(workDataOf("msg" to "OK ${file.name}"))
                        notify("OK", "${file.name} تم")
                        success = true
                    }
                    res.code == 429 -> {
                        setProgress(workDataOf("msg" to "429 تبديل مفتاح"))
                        continue
                    }
                    res.code == 503 -> {
                        Thread.sleep(2000)
                        continue
                    }
                    else -> {
                        setProgress(workDataOf("msg" to "ERR ${file.name} code=${res.code}"))
                        break
                    }
                }
            }
            if (!success) {
                setProgress(workDataOf("msg" to "تخطي ${file.name}"))
            }
        }
        saveState(stateFile, done)
        setProgress(workDataOf("msg" to "اكتمل: $ok/$total"))
        notify("SRT QA", "اكتمل: $ok/$total")
        Result.success(workDataOf("msg" to "اكتمل: $ok/$total"))
    }

    private fun markDone(stateFile: File, done: MutableSet<String>, name: String) { done += name; saveState(stateFile, done) }
    private fun saveState(stateFile: File, done: Set<String>) {
        val arr = org.json.JSONArray()
        done.forEach { arr.put(it) }
        stateFile.writeText(JSONObject().put("done", arr).toString())
    }

    private data class GRes(val code: Int, val text: String?)
    private fun callGemini(key: String, title: String, srt: String): GRes {
        return try {
            val prompt = buildPrompt(title, srt)
            val body = JSONObject()
                .put("contents", org.json.JSONArray().put(JSONObject().put("parts", org.json.JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("temperature", 0.4).put("maxOutputTokens", 8192))
                .toString()
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$key")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                connectTimeout = 30000
                readTimeout = 120000
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.readText()
            if (code !in 200..299) return GRes(code, raw)
            val root = JSONObject(raw ?: "{}")
            val text = root.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optString("text")
            GRes(code, text)
        } catch (e: Exception) {
            GRes(0, e.message)
        }
    }

    private fun buildPrompt(title: String, srt: String): String = """
أنت خبير SEO عربي لمحتوى يوتيوب. ستتلقى ملف ترجمة SRT لمقطع.
المطلوب: استخراج كل المسائل/الأسئلة المذكورة مع توقيتها.
أعد JSON صالحًا مضغوطًا minified فقط بدون شرح بهذا الشكل:
{"items":[{"question":"...","answer":"...","start":"HH:MM:SS","l1":"...","l2":"...","variants":["..."]}]}
قواعد: استخرج كل المسائل. لكل عنصر 10-20 variants متنوعة نفس المعنى. answer من المقطع فقط.

العنوان: $title

SRT:
$srt
""".trimIndent()

    private suspend fun setForegroundSafe(msg: String) {
        val notif = NotificationCompat.Builder(applicationContext, "srtqa")
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setContentTitle("SRT QA")
            .setContentText(msg)
            .setOngoing(true)
            .build()
        try {
            setForeground(if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(1, notif))
        } catch (_: Exception) {}
    }

    private fun notify(title: String, msg: String) {
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(applicationContext, "srtqa")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(msg)
            .build()
        mgr.notify((System.currentTimeMillis() % 100000).toInt(), notif)
    }

    private suspend fun fail(msg: String): Result {
        setProgress(workDataOf("msg" to msg))
        notify("SRT QA فشل", msg)
        return Result.failure(workDataOf("msg" to msg))
    }
}
