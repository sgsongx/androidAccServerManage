package com.a11y.manager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private val _shizukuState = mutableStateOf(ShizukuState.NOT_INSTALLED)
    private val _services = mutableStateListOf<A11yManager.ServiceInfo>()
    private val _serviceStatus = mutableStateMapOf<String, Boolean>()
    private val _isWatchMode = mutableStateOf(false)
    private val _log = mutableStateListOf<String>()
    private val _isOperating = mutableStateOf(false)

    private val shizukuReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshShizukuState()
        }
    }

    private val shizukuListener = object : Shizuku.OnRequestPermissionResultListener {
        override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
            if (requestCode == ShizukuHelper.SHIZUKU_REQUEST_CODE) {
                refreshShizukuState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Shizuku.addRequestPermissionResultListener(shizukuListener)
        refreshShizukuState()
        loadServices()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme()
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshShizukuState()
        refreshServiceStatus()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuListener)
        stopWatchMode()
        super.onDestroy()
    }

    private fun refreshShizukuState() {
        _shizukuState.value = when {
            !ShizukuHelper.isShizukuAvailable() -> ShizukuState.NOT_INSTALLED
            ShizukuHelper.hasPermission() -> ShizukuState.READY
            else -> ShizukuState.PERMISSION_NEEDED
        }
    }

    private fun loadServices() {
        _services.clear()
        _services.addAll(A11yManager.getAllServices())
        refreshServiceStatus()
    }

    private fun refreshServiceStatus() {
        if (_shizukuState.value != ShizukuState.READY) return
        for (s in _services) {
            _serviceStatus[s.id] = A11yManager.isServiceEnabled(s)
        }
    }

    private fun toggleService(service: A11yManager.ServiceInfo) {
        if (_shizukuState.value != ShizukuState.READY) {
            addLog("Shizuku not ready")
            return
        }
        _isOperating.value = true
        lifecycleScope.launch {
            try {
                val enabled = _serviceStatus[service.id] == true
                val result = if (enabled) {
                    A11yManager.disableServices(listOf(service))
                } else {
                    A11yManager.enableServices(listOf(service))
                }
                addLog(if (result.success) {
                    "${if (enabled) "Disabled" else "Enabled"}: ${service.label}"
                } else {
                    "Failed: ${service.label} - ${result.message}"
                })
                refreshServiceStatus()
            } finally {
                _isOperating.value = false
            }
        }
    }

    private fun enableAll() {
        if (_shizukuState.value != ShizukuState.READY) {
            addLog("Shizuku not ready")
            return
        }
        _isOperating.value = true
        lifecycleScope.launch {
            try {
                val result = A11yManager.enableServices(_services.toList())
                addLog(if (result.success) "All enabled" else "Failed: ${result.message}")
                refreshServiceStatus()
            } finally {
                _isOperating.value = false
            }
        }
    }

    private var watchJob: kotlinx.coroutines.Job? = null

    private fun startWatchMode() {
        _isWatchMode.value = true
        addLog("Watch mode started (check every 15s)")
        watchJob = lifecycleScope.launch {
            while (_isWatchMode.value) {
                delay(15_000)
                if (_shizukuState.value != ShizukuState.READY) continue
                val disabled = _services.filter { _serviceStatus[it.id] != true }
                if (disabled.isNotEmpty()) {
                    addLog("Watch: ${disabled.size} service(s) disabled, re-enabling...")
                    A11yManager.enableServices(disabled)
                    refreshServiceStatus()
                }
            }
        }
    }

    private fun stopWatchMode() {
        _isWatchMode.value = false
        watchJob?.cancel()
        watchJob = null
        addLog("Watch mode stopped")
    }

    private fun addCustomService(label: String, pkg: String, cls: String) {
        A11yManager.addCustomService(label, pkg, cls)
        loadServices()
        addLog("Added: $label")
    }

    private fun removeService(service: A11yManager.ServiceInfo) {
        if (A11yManager.removeService(service)) {
            _serviceStatus.remove(service.id)
            loadServices()
            addLog("Removed: ${service.label}")
        }
    }

    private fun addLog(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        _log.add(0, "[$ts] $msg")
        if (_log.size > 100) _log.removeRange(100, _log.size)
    }

    // ── Compose UI ────────────────────────────────────────────────────

    enum class ShizukuState { NOT_INSTALLED, PERMISSION_NEEDED, READY }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun MainScreen() {
        var showAddDialog by remember { mutableStateOf(false) }
        var showLogSheet by remember { mutableStateOf(false) }

        val exportLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("application/json")
        ) { uri: Uri? ->
            uri?.let {
                try {
                    val json = A11yManager.exportToJson()
                    App.instance.contentResolver.openOutputStream(it)?.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                    }
                    addLog("Exported ${A11yManager.getAllServices().size} service(s)")
                    Toast.makeText(App.instance, "Exported", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    addLog("Export failed: ${e.message}")
                }
            }
        }

        val importLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            uri?.let {
                try {
                    val count = A11yManager.importFromUri(it)
                    loadServices()
                    addLog("Imported $count new service(s)")
                    Toast.makeText(App.instance, "Imported $count service(s)", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    addLog("Import failed: ${e.message}")
                }
            }
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Text("无障碍服务管理", fontWeight = FontWeight.Bold)
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    actions = {
                        IconButton(onClick = {
                            importLauncher.launch(arrayOf("application/json"))
                        }) {
                            Icon(Icons.Default.FileUpload, "Import")
                        }
                        IconButton(onClick = {
                            exportLauncher.launch("a11y-services.json")
                        }) {
                            Icon(Icons.Default.FileDownload, "Export")
                        }
                        IconButton(onClick = { showLogSheet = true }) {
                            Icon(Icons.Default.Terminal, "Log")
                        }
                    }
                )
            },
            floatingActionButton = {
                Column(horizontalAlignment = Alignment.End) {
                    SmallFloatingActionButton(
                        onClick = { showAddDialog = true },
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Icon(Icons.Default.Add, "Add service")
                    }
                    Spacer(Modifier.height(12.dp))
                    FloatingActionButton(
                        onClick = { enableAll() },
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Icon(Icons.Default.PlayArrow, "Enable all")
                    }
                }
            }
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 88.dp)
            ) {
                // Shizuku status card
                item {
                    ShizukuStatusCard()
                }

                // Watch mode card
                item {
                    WatchModeCard()
                }

                // Section header
                item {
                    Text(
                        "已注册的服务",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }

                // Service list
                items(_services, key = { it.id }) { service ->
                    ServiceCard(
                        service = service,
                        isEnabled = _serviceStatus[service.id] == true,
                        isOperating = _isOperating.value,
                        onToggle = { toggleService(service) },
                        onRemove = { removeService(service) }
                    )
                }
            }
        }

        if (showAddDialog) {
            AddServiceDialog(
                onDismiss = { showAddDialog = false },
                onConfirm = { label, pkg, cls ->
                    addCustomService(label, pkg, cls)
                    showAddDialog = false
                }
            )
        }

        if (showLogSheet) {
            LogBottomSheet(
                logs = _log.toList(),
                onDismiss = { showLogSheet = false }
            )
        }
    }

    @Composable
    fun ShizukuStatusCard() {
        val state by remember { _shizukuState }

        val (icon, color, title, subtitle) = when (state) {
            ShizukuState.NOT_INSTALLED -> listOf(
                Icons.Default.ErrorOutline,
                MaterialTheme.colorScheme.error,
                "Shizuku 未运行",
                "请安装 Shizuku 并通过无线调试启动"
            )
            ShizukuState.PERMISSION_NEEDED -> listOf(
                Icons.Default.Lock,
                Color(0xFFFFA726),
                "需要授权",
                "点击下方按钮授权 Shizuku 权限"
            )
            ShizukuState.READY -> listOf(
                Icons.Default.CheckCircle,
                Color(0xFF66BB6A),
                "Shizuku 就绪",
                "已获得权限，可以操作无障碍服务"
            )
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    icon as androidx.compose.ui.graphics.vector.ImageVector,
                    contentDescription = null,
                    tint = color as Color,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        title as String,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                    Text(
                        subtitle as String,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (state == ShizukuState.PERMISSION_NEEDED) {
                    Button(onClick = { ShizukuHelper.requestPermission() }) {
                        Text("授权")
                    }
                }
            }
        }
    }

    @Composable
    fun WatchModeCard() {
        val active by remember { _isWatchMode }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (active)
                    MaterialTheme.colorScheme.primaryContainer
                else
                    MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Visibility,
                    contentDescription = null,
                    tint = if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "监视模式",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                    Text(
                        if (active) "每 15 秒检查，自动恢复被关闭的服务" else "自动检测并恢复被关闭的无障碍服务",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = active,
                    onCheckedChange = {
                        if (it) startWatchMode() else stopWatchMode()
                    }
                )
            }
        }
    }

    @Composable
    fun ServiceCard(
        service: A11yManager.ServiceInfo,
        isEnabled: Boolean,
        isOperating: Boolean,
        onToggle: () -> Unit,
        onRemove: () -> Unit
    ) {
        val animatedColor by animateColorAsState(
            targetValue = if (isEnabled)
                MaterialTheme.colorScheme.primaryContainer
            else
                MaterialTheme.colorScheme.surfaceVariant,
            label = "cardColor"
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = animatedColor)
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Status indicator
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (isEnabled) Color(0xFF66BB6A) else MaterialTheme.colorScheme.outline)
                )
                Spacer(Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(service.label, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(
                        service.packageName,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        service.serviceClass.substringAfterLast('.'),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.outline
                    )
                }

                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.Delete,
                        "Remove",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(Modifier.width(4.dp))

                FilledTonalButton(
                    onClick = onToggle,
                    enabled = !isOperating && _shizukuState.value == ShizukuState.READY,
                    modifier = Modifier.height(36.dp)
                ) {
                    if (isOperating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Text(if (isEnabled) "关闭" else "开启", fontSize = 13.sp)
                    }
                }
            }
        }
    }

    @Composable
    fun AddServiceDialog(
        onDismiss: () -> Unit,
        onConfirm: (label: String, pkg: String, cls: String) -> Unit
    ) {
        var label by remember { mutableStateOf("") }
        var pkg by remember { mutableStateOf("") }
        var cls by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("添加服务") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text("显示名称") },
                        placeholder = { Text("例如：Tasker") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pkg,
                        onValueChange = { pkg = it },
                        label = { Text("包名") },
                        placeholder = { Text("例如：net.dinglisch.android.taskerm") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = cls,
                        onValueChange = { cls = it },
                        label = { Text("服务类名") },
                        placeholder = { Text("例如：...AccessibilityService") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "提示：在应用商店页面或通过 App Inspector 查看包名和无障碍服务类名",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { onConfirm(label.trim(), pkg.trim(), cls.trim()) },
                    enabled = label.isNotBlank() && pkg.isNotBlank() && cls.isNotBlank()
                ) {
                    Text("添加")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("取消")
                }
            }
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun LogBottomSheet(logs: List<String>, onDismiss: () -> Unit) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 32.dp)
            ) {
                Text(
                    "操作日志",
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    modifier = Modifier.padding(bottom = 12.dp)
                )
                if (logs.isEmpty()) {
                    Text(
                        "暂无日志",
                        color = MaterialTheme.colorScheme.outline,
                        fontSize = 14.sp
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 400.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(logs) { line ->
                            Text(
                                line,
                                fontSize = 13.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                color = when {
                                    line.contains("Failed") || line.contains("error") ->
                                        MaterialTheme.colorScheme.error
                                    line.contains("Enabled") || line.contains("success") || line.contains("就绪") ->
                                        Color(0xFF66BB6A)
                                    else ->
                                        MaterialTheme.colorScheme.onSurface
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
