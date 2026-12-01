package com.doccontrol.app
import android.Manifest
import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val OVERDUE_CHANNEL_ID = "overdue_alarm_channel_v1"
private const val REMINDER_3D_CHANNEL_ID = "reminder_3d_channel_v1"

private const val ALARM_TYPE_OVERDUE = "OVERDUE"
private const val ALARM_TYPE_REMINDER_3D = "REMINDER_3D"

private const val ONE_DAY_MS = 24L * 60 * 60 * 1000L
private const val THREE_DAYS_MS = 3L * ONE_DAY_MS

data class DocItem(
    val id: Long,
    val title: String,
    val note: String,
    val deadlineMillis: Long,
    val filePath: String?,
    val mimeType: String?,
    val isCompleted: Boolean
)

object DocStorage {
    private fun dbFile(context: Context) = File(context.filesDir, "documents.json")

    fun load(context: Context): List<DocItem> {
        val file = dbFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DocItem(
                    id = o.getLong("id"),
                    title = o.getString("title"),
                    note = o.optString("note", ""),
                    deadlineMillis = o.getLong("deadlineMillis"),
                    filePath = o.optString("filePath", "").ifEmpty { null },
                    mimeType = o.optString("mimeType", "").ifEmpty { null },
                    isCompleted = o.optBoolean("isCompleted", false)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, list: List<DocItem>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id)
                put("title", d.title)
                put("note", d.note)
                put("deadlineMillis", d.deadlineMillis)
                put("filePath", d.filePath ?: "")
                put("mimeType", d.mimeType ?: "")
                put("isCompleted", d.isCompleted)
            })
        }
        dbFile(context).writeText(arr.toString())
    }
}

object AlarmHelper {
    private fun requestCode(docId: Long, alarmType: String): Int {
        val base = docId.hashCode() * 31
        return if (alarmType == ALARM_TYPE_REMINDER_3D) base + 1 else base + 2
    }

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (manager.getNotificationChannel(OVERDUE_CHANNEL_ID) == null) {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val alarmAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val overdueChannel = NotificationChannel(
                OVERDUE_CHANNEL_ID,
                "Просрочка документов",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Звуковой сигнал при наступлении просрочки документа"
                setSound(alarmUri, alarmAttrs)
                enableVibration(true)
            }
            manager.createNotificationChannel(overdueChannel)
        }

        if (manager.getNotificationChannel(REMINDER_3D_CHANNEL_ID) == null) {
            val notifUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val notifAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val reminderChannel = NotificationChannel(
                REMINDER_3D_CHANNEL_ID,
                "Напоминания за 3 дня",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Предварительное напоминание за 3 суток до срока исполнения"
                setSound(notifUri, notifAttrs)
                enableVibration(true)
            }
            manager.createNotificationChannel(reminderChannel)
        }
    }

    fun schedule(context: Context, doc: DocItem) {
        cancel(context, doc.id)
        if (doc.isCompleted) return

        val now = System.currentTimeMillis()

        // 1. Предварительное напоминание за 3 дня (если до него ещё есть время)
        val reminderAt = doc.deadlineMillis - THREE_DAYS_MS
        if (reminderAt > now) {
            scheduleSingleAlarm(
                context = context,
                doc = doc,
                triggerAt = reminderAt,
                alarmType = ALARM_TYPE_REMINDER_3D
            )
        }

        // 2. Основной сигнал при наступлении просрочки
        val overdueAt = maxOf(doc.deadlineMillis, now + 1500L)
        scheduleSingleAlarm(
            context = context,
            doc = doc,
            triggerAt = overdueAt,
            alarmType = ALARM_TYPE_OVERDUE
        )
    }

    private fun scheduleSingleAlarm(
        context: Context,
        doc: DocItem,
        triggerAt: Long,
        alarmType: String
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, OverdueAlarmReceiver::class.java).apply {
            putExtra("doc_id", doc.id)
            putExtra("doc_title", doc.title)
            putExtra("deadline_millis", doc.deadlineMillis)
            putExtra("alarm_type", alarmType)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode(doc.id, alarmType),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    fun cancel(context: Context, docId: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        listOf(ALARM_TYPE_REMINDER_3D, ALARM_TYPE_OVERDUE).forEach { type ->
            val reqCode = requestCode(docId, type)
            val intent = Intent(context, OverdueAlarmReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pi)
            nm.cancel(reqCode)
        }
    }

    fun showNotification(
        context: Context,
        docId: Long,
        title: String,
        deadlineMillis: Long,
        alarmType: String
    ) {
        ensureChannels(context)
        val reqCode = requestCode(docId, alarmType)
        val openIntent = Intent(context, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            context,
            reqCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dateStr = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
            .format(Date(deadlineMillis))

        val notification = if (alarmType == ALARM_TYPE_REMINDER_3D) {
            val notifUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            NotificationCompat.Builder(context, REMINDER_3D_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("До срока осталось 3 дня")
                .setContentText("$title (срок: $dateStr)")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setSound(notifUri)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
        } else {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            NotificationCompat.Builder(context, OVERDUE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Просрочен документ!")
                .setContentText("$title (срок истёк: $dateStr)")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setSound(alarmUri)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(reqCode, notification)
    }
}

class OverdueAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            DocStorage.load(context).filter { !it.isCompleted }.forEach {
                AlarmHelper.schedule(context, it)
            }
            return
        }
        val docId = intent.getLongExtra("doc_id", -1L)
        val title = intent.getStringExtra("doc_title") ?: "Контрольный документ"
        val deadlineMillis = intent.getLongExtra("deadline_millis", System.currentTimeMillis())
        val alarmType = intent.getStringExtra("alarm_type") ?: ALARM_TYPE_OVERDUE

        val doc = DocStorage.load(context).find { it.id == docId }
        if (doc != null && !doc.isCompleted) {
            AlarmHelper.showNotification(context, docId, doc.title, doc.deadlineMillis, alarmType)
        } else if (doc == null && docId == -1L) {
            AlarmHelper.showNotification(context, docId, title, deadlineMillis, alarmType)
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlarmHelper.ensureChannels(this)
        setContent {
            MaterialTheme {
                DocControlScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocControlScreen() {
    val context = LocalContext.current
    var docs by remember { mutableStateOf(DocStorage.load(context)) }
    var filterOverdueOnly by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun updateDocs(newList: List<DocItem>) {
        docs = newList.sortedWith(compareBy<DocItem> { it.isCompleted }.thenBy { it.deadlineMillis })
        DocStorage.save(context, docs)
        nowMillis = System.currentTimeMillis()
    }

    val displayed = if (filterOverdueOnly) {
        docs.filter { !it.isCompleted && it.deadlineMillis < nowMillis }
    } else {
        docs
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Контроль сроков документов") })
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = { showAddDialog = true }) {
                Text("+ Документ")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !filterOverdueOnly,
                    onClick = { filterOverdueOnly = false; nowMillis = System.currentTimeMillis() },
                    label = { Text("Все (${docs.size})") }
                )
                val overdueCount = docs.count { !it.isCompleted && it.deadlineMillis < nowMillis }
                FilterChip(
                    selected = filterOverdueOnly,
                    onClick = { filterOverdueOnly = true; nowMillis = System.currentTimeMillis() },
                    label = { Text("Просроченные ($overdueCount)") }
                )
            }

            if (displayed.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Список пуст. Нажмите «+ Документ».")
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 88.dp)
                ) {
                    items(displayed, key = { it.id }) { doc ->
                        DocCard(
                            doc = doc,
                            nowMillis = nowMillis,
                            onToggleDone = {
                                val updated = doc.copy(isCompleted = !doc.isCompleted)
                                if (updated.isCompleted) AlarmHelper.cancel(context, updated.id)
                                else AlarmHelper.schedule(context, updated)
                                updateDocs(docs.map { if (it.id == doc.id) updated else it })
                            },
                            onDelete = {
                                AlarmHelper.cancel(context, doc.id)
                                doc.filePath?.let { File(it).delete() }
                                updateDocs(docs.filterNot { it.id == doc.id })
                            },
                            onOpenAttachment = { openAttachment(context, doc) }
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddDocDialog(
            onDismiss = { showAddDialog = false },
            onSave = { newDoc ->
                AlarmHelper.schedule(context, newDoc)
                updateDocs(docs + newDoc)
                showAddDialog = false
            }
        )
    }
}

@Composable
fun DocCard(
    doc: DocItem,
    nowMillis: Long,
    onToggleDone: () -> Unit,
    onDelete: () -> Unit,
    onOpenAttachment: () -> Unit
) {
    val timeLeft = doc.deadlineMillis - nowMillis
    val isOverdue = !doc.isCompleted && timeLeft < 0
    val isLess24h = !doc.isCompleted && timeLeft in 0..ONE_DAY_MS
    val isLess3d = !doc.isCompleted && timeLeft in (ONE_DAY_MS + 1)..THREE_DAYS_MS

    val statusColor = when {
        doc.isCompleted -> Color(0xFF2E7D32)
        isOverdue -> Color(0xFFC62828)
        isLess24h -> Color(0xFFD84315)
        isLess3d -> Color(0xFFEF6C00)
        else -> Color(0xFF1565C0)
    }
    val statusText = when {
        doc.isCompleted -> "Исполнено"
        isOverdue -> "ПРОСРОЧЕНО"
        isLess24h -> "Срок < 24 ч"
        isLess3d -> "Срок < 3 дн."
        else -> "В работе"
    }
    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = doc.title,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(statusText, color = statusColor, fontWeight = FontWeight.Bold)
            }
            if (doc.note.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(doc.note, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(6.dp))
            Text("Срок: ${dateFmt.format(Date(doc.deadlineMillis))}")
            if (!doc.isCompleted && timeLeft > THREE_DAYS_MS) {
                val remDate = dateFmt.format(Date(doc.deadlineMillis - THREE_DAYS_MS))
                Text(
                    text = "Напоминание за 3 дня: $remDate",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray
                )
            }

            if (doc.filePath != null && File(doc.filePath).exists()) {
                Spacer(Modifier.height(8.dp))
                if (doc.mimeType?.startsWith("image/") == true) {
                    val bitmap = remember(doc.filePath) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeFile(doc.filePath, opts)
                    }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Скан документа",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp)
                                .clickable { onOpenAttachment() },
                            contentScale = ContentScale.Crop
                        )
                    }
                }
                TextButton(onClick = onOpenAttachment) {
                    Text("Открыть прикреплённый скан / документ")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onToggleDone) {
                    Text(if (doc.isCompleted) "Вернуть в работу" else "Отметить исполненным")
                }
                TextButton(onClick = onDelete) {
                    Text("Удалить", color = Color(0xFFC62828))
                }
            }
        }
    }
}

@Composable
fun AddDocDialog(onDismiss: () -> Unit, onSave: (DocItem) -> Unit) {
    val context = LocalContext.current
    var title by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }
    var deadlineMillis by rememberSaveable {
        mutableStateOf(System.currentTimeMillis() + 5 * ONE_DAY_MS)
    }
    var attachedPath by rememberSaveable { mutableStateOf<String?>(null) }
    var attachedMime by rememberSaveable { mutableStateOf<String?>(null) }
    var tempCameraPath by rememberSaveable { mutableStateOf<String?>(null) }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok && tempCameraPath != null) {
            attachedPath = tempCameraPath
            attachedMime = "image/jpeg"
        }
    }

    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
            val scansDir = File(context.filesDir, "scans").apply { mkdirs() }
            val dest = File(scansDir, "scan_${System.currentTimeMillis()}.$ext")
            context.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            attachedPath = dest.absolutePath
            attachedMime = mime
        }
    }

    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Новый документ") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Номер / название документа *") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Описание / ответственный") }
                )
                OutlinedButton(
                    onClick = {
                        val cal = Calendar.getInstance().apply { timeInMillis = deadlineMillis }
                        DatePickerDialog(
                            context,
                            { _, y, m, d ->
                                TimePickerDialog(
                                    context,
                                    { _, h, min ->
                                        cal.set(y, m, d, h, min, 0)
                                        deadlineMillis = cal.timeInMillis
                                    },
                                    cal.get(Calendar.HOUR_OF_DAY),
                                    cal.get(Calendar.MINUTE),
                                    true
                                ).show()
                            },
                            cal.get(Calendar.YEAR),
                            cal.get(Calendar.MONTH),
                            cal.get(Calendar.DAY_OF_MONTH)
                        ).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Срок: ${dateFmt.format(Date(deadlineMillis))}")
                }

                Text(
                    text = if (deadlineMillis - System.currentTimeMillis() > THREE_DAYS_MS) {
                        "Предварительный сигнал сработает за 3 дня (${dateFmt.format(Date(deadlineMillis - THREE_DAYS_MS))})"
                    } else {
                        "До срока менее 3 дней — сработает сигнал в момент дедлайна"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val scansDir = File(context.filesDir, "scans").apply { mkdirs() }
                            val photoFile = File(scansDir, "photo_${System.currentTimeMillis()}.jpg")
                            tempCameraPath = photoFile.absolutePath
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                photoFile
                            )
                            cameraLauncher.launch(uri)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Камера")
                    }
                    OutlinedButton(
                        onClick = { fileLauncher.launch(arrayOf("image/*", "application/pdf")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Файл / Скан")
                    }
                }
                if (attachedPath != null) {
                    Text("Скан прикреплён", color = Color(0xFF2E7D32))
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank(),
                onClick = {
                    onSave(
                        DocItem(
                            id = System.currentTimeMillis(),
                            title = title.trim(),
                            note = note.trim(),
                            deadlineMillis = deadlineMillis,
                            filePath = attachedPath,
                            mimeType = attachedMime,
                            isCompleted = false
                        )
                    )
                }
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

private fun openAttachment(context: Context, doc: DocItem) {
    val path = doc.filePath ?: return
    val file = File(path)
    if (!file.exists()) return
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, doc.mimeType ?: "*/*")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Нет приложения для открытия файла", Toast.LENGTH_SHORT).show()
    }
}
