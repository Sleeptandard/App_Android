package com.leejang.sleeptandard.Screen

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.leejang.sleeptandard.Potch.PotchBleViewModel
import com.leejang.sleeptandard.Potch.PotchSessionBundles
import com.leejang.sleeptandard.ui.theme.SkyBlue
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PotchLogFilesDialog(viewModel: PotchBleViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val files by viewModel.internalLogFiles.collectAsState()
    val message by viewModel.lastExportMessage.collectAsState()
    val busy by viewModel.internalLogFilesBusy.collectAsState()
    val dateFormat = remember(context) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var selectedNames by remember { mutableStateOf(emptySet<String>()) }
    var pendingDelete by remember { mutableStateOf(emptyList<String>()) }
    var pendingDownload by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val allNames = remember(files) { files.mapTo(mutableSetOf()) { it.name } }
    val selection = remember(allNames, selectedNames) { selectedNames intersect allNames }
    val allSelected = when {
        selection.isEmpty() -> ToggleableState.Off
        selection.size == files.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    val canSelect = !busy && pendingDownload == null
    val canAct = canSelect && selection.isNotEmpty()

    val downloadPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val names = pendingDownload
        pendingDownload = null
        permissionDenied = !granted
        if (granted && names != null) viewModel.exportSelectedInternalLogFiles(names)
    }
    LaunchedEffect(viewModel) { viewModel.refreshInternalLogFiles() }
    LaunchedEffect(allNames) { selectedNames = selectedNames intersect allNames }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("로그파일 목록", style = MaterialTheme.typography.titleLarge)
                    Row {
                        TextButton(onClick = { showSettings = true }) { Text("설정", color = SkyBlue) }
                        TextButton(onClick = onDismiss) { Text("닫기", color = SkyBlue) }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f)
                            .triStateToggleable(allSelected, canSelect && files.isNotEmpty(), Role.Checkbox) {
                                selectedNames = if (allSelected == ToggleableState.On) emptySet() else allNames
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TriStateCheckbox(allSelected, onClick = null, enabled = canSelect && files.isNotEmpty(),
                            modifier = Modifier.padding(14.dp))
                        Text("전체 선택 (${selection.size}/${files.size})")
                    }
                    TextButton(onClick = viewModel::refreshInternalLogFiles, enabled = canSelect) {
                        Text("새로고침", color = if (canSelect) SkyBlue else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
                    }
                }
                HorizontalDivider()
                if (files.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(if (busy) "로그파일을 불러오는 중입니다." else "저장된 로그파일이 없습니다.")
                    }
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(files, key = { it.name }) { file ->
                            Row(
                                modifier = Modifier.fillMaxWidth().toggleable(
                                    value = file.name in selection,
                                    enabled = canSelect,
                                    role = Role.Checkbox,
                                    onValueChange = { checked ->
                                        selectedNames = if (checked) selectedNames + file.name else selectedNames - file.name
                                    }
                                ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(file.name in selection, onCheckedChange = null, enabled = canSelect,
                                    modifier = Modifier.padding(14.dp))
                                Column(Modifier.weight(1f).padding(end = 8.dp, top = 10.dp, bottom = 10.dp)) {
                                    Text(file.name, style = MaterialTheme.typography.bodyMedium)
                                    val size = Formatter.formatFileSize(context, file.sizeBytes)
                                    val date = dateFormat.format(Date(file.lastModifiedMillis))
                                    Text("$size · $date", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                HorizontalDivider()
                val status = if (permissionDenied) "파일을 내려받으려면 저장소 접근을 허용해 주세요." else message
                status?.let {
                    Text(it, Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(onClick = { pendingDelete = selection.toList() }, enabled = canAct,
                        modifier = Modifier.weight(1f)) {
                        Text("삭제")
                    }
                    Button(
                        onClick = {
                            permissionDenied = false
                            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                pendingDownload = ArrayList(selection)
                                downloadPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            } else {
                                viewModel.exportSelectedInternalLogFiles(selection.toList())
                            }
                        },
                        enabled = canAct,
                        modifier = Modifier.weight(1f)
                    ) { Text("내려받기") }
                }
            }
        }
    }

    if (showSettings) PotchLoggingSettingsDialog(onDismiss = { showSettings = false })

    if (pendingDelete.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { pendingDelete = emptyList() },
            title = { Text("로그파일 삭제") },
            text = { Text("선택한 ${pendingDelete.size}개 파일을 앱 저장소에서 삭제하시겠습니까?") },
            dismissButton = { TextButton(onClick = { pendingDelete = emptyList() }) { Text("취소") } },
            confirmButton = {
                TextButton(onClick = {
                    permissionDenied = false
                    viewModel.deleteInternalLogFiles(pendingDelete)
                    pendingDelete = emptyList()
                }) { Text("삭제", color = MaterialTheme.colorScheme.error) }
            }
        )
    }
}

@Composable
private fun PotchLoggingSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { PotchSessionBundles.settings(context) }
    val subject = remember(context) { PotchSessionBundles.subjectId(context) }
    var research by rememberSaveable { mutableStateOf(prefs.getBoolean("research", false)) }
    var debug by rememberSaveable { mutableStateOf(prefs.getBoolean("debug", true)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("수면 로그 설정") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("파일명 닉네임 · $subject")
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Text("연구 상세 로깅 (1Hz)")
                    Switch(checked = research, onCheckedChange = { research = it })
                }
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Text("세션 진단 로그")
                    Switch(checked = debug, onCheckedChange = { debug = it })
                }
                Text("다음 수면 세션부터 적용됩니다.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                prefs.edit().putBoolean("research", research).putBoolean("debug", debug).apply()
                onDismiss()
            }) { Text("저장") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } }
    )
}
