package com.leejang.sleeptandard.Screen

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leejang.sleeptandard.Potch.aic.AicLogEntry
import com.leejang.sleeptandard.Potch.aic.AicLogFiles
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val PREVIEW_COUNT = 3
private val actionColor = Color(0xFF90C9FF)
private val deleteColor = Color(0xFFFFABAB)
private val secondaryColor = Color(0xFFA9B5C7)

@Composable
internal fun AicLogSection() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val time = remember { SimpleDateFormat("yy.MM.dd HH:mm", Locale.getDefault()) }
    fun stamp(ms: Long) = if (ms > 0) time.format(Date(ms)) else "시각 미상"

    var files by remember { mutableStateOf(emptyList<AicLogEntry>()) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<AicLogEntry?>(null) }
    var exportKey by rememberSaveable { mutableStateOf<String?>(null) }
    val enabled = !busy && exportKey == null && pendingDelete == null

    fun refresh(action: (suspend () -> String)? = null) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                if (action != null) {
                    message = try {
                        action()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        "로그 처리에 실패했습니다. 다시 시도해 주세요."
                    }
                }
                files = AicLogFiles.list(context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                files = emptyList()
                message = listOfNotNull(message, "목록을 불러오지 못했습니다. 새로고침해 주세요.").joinToString(" ")
            } finally {
                busy = false
            }
        }
    }

    val destination = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val key = exportKey
        exportKey = null
        if (uri == null) {
            refresh()
        } else {
            // The activity may have been recreated while the document picker was open.
            refresh {
                val file = AicLogFiles.list(context).firstOrNull { it.key == key }
                when {
                    file == null -> "선택한 로그를 찾을 수 없습니다."
                    AicLogFiles.export(context, file, uri) -> "CSV 파일을 저장했습니다."
                    else -> "CSV 저장에 실패했습니다. 저장 위치를 확인해 주세요."
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        if (exportKey == null) refresh()
    }

    Text("알람 예약마다 CSV 파일 1개가 기록됩니다. 최근 수정 순으로 표시합니다.",
        color = secondaryColor, fontSize = 12.sp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (busy) "처리 중…" else "총 ${files.size}개", Modifier.weight(1f),
            color = Color.White, fontSize = 13.sp)
        if (files.size > PREVIEW_COUNT) {
            TextButton(onClick = { expanded = !expanded }, enabled = enabled) {
                Text(if (expanded) "접기" else "전체 보기", color = actionColor)
            }
        }
        TextButton(onClick = { refresh() }, enabled = enabled) {
            Text("새로고침", color = actionColor)
        }
    }
    message?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = Color.White, fontSize = 13.sp)
    }
    if (files.isEmpty() && message == null && enabled) {
        Text("저장된 androidAIC 로그가 없습니다.", color = secondaryColor, fontSize = 13.sp)
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
        items(if (expanded) files else files.take(PREVIEW_COUNT), key = { it.key }) { file ->
            HorizontalDivider(color = Color(0xFF35445B))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("정시 ${stamp(file.targetMs)}", color = Color.White, fontSize = 13.sp)
                    Text("수정 ${stamp(file.modifiedMs)}", color = secondaryColor, fontSize = 12.sp)
                    val status = if (file.active) "활성 예약" else "종료"
                    Text("$status · ${Formatter.formatShortFileSize(context, file.size)}",
                        color = if (file.active) Color(0xFF71D8A2) else secondaryColor, fontSize = 12.sp)
                }
                TextButton(enabled = enabled, onClick = {
                    exportKey = file.key
                    try {
                        destination.launch("androidAIC_v1_log.csv")
                    } catch (_: Exception) {
                        exportKey = null
                        message = "저장 위치 선택 화면을 열 수 없습니다."
                    }
                }) { Text("저장", color = actionColor) }
                TextButton(enabled = enabled && !file.active, onClick = { pendingDelete = file }) {
                    Text("삭제", color = if (file.active) secondaryColor else deleteColor)
                }
            }
        }
    }

    pendingDelete?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("androidAIC 로그 삭제") },
            text = {
                Text("정시 ${stamp(file.targetMs)} 예약의 내부 로그를 삭제할까요?\n" +
                    "수정 ${stamp(file.modifiedMs)} · ${Formatter.formatShortFileSize(context, file.size)}\n" +
                    "삭제한 파일은 복구할 수 없습니다.")
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("취소") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    refresh {
                        if (!file.active && AicLogFiles.delete(context, file)) "로그를 삭제했습니다."
                        else "로그를 삭제할 수 없습니다. 기록 중인지 확인해 주세요."
                    }
                }) { Text("삭제") }
            }
        )
    }
}
