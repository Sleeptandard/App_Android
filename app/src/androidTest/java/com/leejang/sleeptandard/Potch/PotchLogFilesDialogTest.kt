package com.leejang.sleeptandard.Potch

import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.leejang.sleeptandard.Screen.PotchScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

@SdkSuppress(minSdkVersion = 29)
class PotchLogFilesDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectsFilesBeyondTheFirstTwentyAndActsOnTheSelection() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "potch-list-${UUID.randomUUID()}"
        val fixture = File(base.cacheDir, prefix).apply { mkdirs() }
        val directory = File(fixture, PotchDataLogger.INTERNAL_LOG_DIR_NAME).apply { mkdirs() }
        val files = (1..30).map { index ->
            File(directory, "$prefix-$index.csv").apply {
                writeText("timestamp,score\n$index,0\n")
                check(setLastModified(1_800_000_000_000L + index * 60_000L))
            }
        }
        val selected = files.first()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = fixture
        }
        val application = object : Application() {
            override fun getApplicationContext(): Context = context
        }
        val viewModel = PotchBleViewModel(application)
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        fun downloadUri(): Uri? = base.contentResolver.query(
            downloads, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
            arrayOf(selected.name, "Download/PotchLogs/"), null
        )?.use { cursor ->
            if (cursor.moveToFirst()) ContentUris.withAppendedId(downloads, cursor.getLong(0)) else null
        }

        try {
            compose.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) { PotchScreen(viewModel) }
            }
            compose.onNodeWithText("로그파일 목록").performClick()
            compose.waitUntil(10_000) { viewModel.internalLogFiles.value.size == 30 && !viewModel.internalLogFilesBusy.value }
            compose.onNodeWithText("삭제").assertIsNotEnabled()
            compose.onNodeWithText("내려받기").assertIsNotEnabled()
            compose.onNodeWithText("전체 선택 (0/30)").performClick()
            compose.onNodeWithText("전체 선택 (30/30)").assertIsOn().performClick()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(29)
            compose.onNodeWithText(selected.name).performClick().assertIsOn()
            compose.onNodeWithText("내려받기").performClick()
            compose.waitUntil(15_000) { viewModel.lastExportMessage.value?.contains("1개 중 1개") == true }
            val downloaded = requireNotNull(downloadUri())
            val downloadedText = base.contentResolver.openInputStream(downloaded)?.bufferedReader()?.use { it.readText() }
            assertEquals(selected.readText(), downloadedText)

            compose.onNodeWithText("삭제").performClick()
            val confirmation = isDialog() and hasAnyDescendant(hasText("로그파일 삭제"))
            compose.onNode(hasText("삭제") and hasAnyAncestor(confirmation)).performClick()
            compose.waitUntil(10_000) { viewModel.internalLogFiles.value.size == 29 }
            assertEquals(files.drop(1).map { it.name }.toSet(), directory.list().orEmpty().toSet())
            assertTrue(downloadUri() != null)
        } finally {
            downloadUri()?.let { base.contentResolver.delete(it, null, null) }
            fixture.deleteRecursively()
        }
    }
}
