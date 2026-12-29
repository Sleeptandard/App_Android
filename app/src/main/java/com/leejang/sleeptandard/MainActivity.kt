package com.leejang.sleeptandard

import android.content.Intent
import android.os.Bundle
import android.util.Log
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import android.view.animation.AccelerateDecelerateInterpolator

import com.leejang.sleeptandard.ClassFile.AlarmScheduler
import com.leejang.sleeptandard.ClassFile.PotchPostAlarmStopReceiver
import com.leejang.sleeptandard.Component.AppNav
import com.leejang.sleeptandard.Component.Screen
import com.leejang.sleeptandard.ui.theme.Sleeptandard_MVP_DemoTheme
import com.leejang.sleeptandard.Permission.checkFullScreenIntentPermission
import com.leejang.sleeptandard.Permission.checkNotificationPermission
import com.leejang.sleeptandard.Permission.checkSetExactAlarms
import com.leejang.sleeptandard.Potch.PotchDebugLog
import com.leejang.sleeptandard.Potch.PotchLogExporter
import com.leejang.sleeptandard.Potch.PotchSessionEvents
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import com.leejang.sleeptandard.backend.SupabaseClientProvider
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.handleDeeplinks
import kotlinx.coroutines.runBlocking
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.leejang.sleeptandard.ViewModel.ProfileInsert
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.leejang.sleeptandard.Prefs.UserInfoPreferences

// 마이크 테스트
class MainActivity : ComponentActivity() {

    private var openScreenFromNotification by mutableStateOf<String?>(null)
    private var reviewSessionId by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        Log.i(
            WTF_TAG,
            "MainActivity.onNewIntent: activity=${System.identityHashCode(this)}, taskId=$taskId, " +
                "flags=${intent.flags}, startDestination=${intent.getStringExtra("startDestination")}, " +
                "open_screen=${intent.getStringExtra("open_screen")}, " +
                "hasAlarm=${AlarmPreferences(this).isAlarmSet()}"
        )

        setIntent(intent)
        reviewSessionId = intent.getStringExtra(PotchPostAlarmStopReceiver.EXTRA_LOG_SESSION_ID)

        if (redirectToAlarmRingIfNeeded()) {
            openScreenFromNotification = null
            Log.i(WTF_TAG, "알람 울림 중이므로 AlarmRingActivity를 최우선 실행")
            return
        }

        openScreenFromNotification = requestedScreen(intent)
        Log.i(
            WTF_TAG,
            "MainActivity.onNewIntent 처리 완료: openScreenFromNotification=$openScreenFromNotification, " +
                "requestedScreen을 AppNav에 전달"
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()

        super.onCreate(savedInstanceState)
        PotchSessionEvents(this).apply {
            observeActivityLifecycle(application)
            monitor()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            PotchDebugLog(applicationContext).recoverPreviousExit()
            PotchLogExporter.retryPending(applicationContext)
        }

        Log.i(
            WTF_TAG,
            "MainActivity.onCreate: activity=${System.identityHashCode(this)}, " +
                "savedInstanceState=${savedInstanceState != null}, taskId=$taskId, pid=${android.os.Process.myPid()}, " +
                "flags=${intent.flags}, startDestination=${intent.getStringExtra("startDestination")}, " +
                "open_screen=${intent.getStringExtra("open_screen")}"
        )

        openScreenFromNotification = requestedScreen(intent)
        reviewSessionId = intent.getStringExtra(PotchPostAlarmStopReceiver.EXTRA_LOG_SESSION_ID)

        // 권한 설정 여부 확인. 안되어 있으면 설정 창으로
        val scheduler = AlarmScheduler(applicationContext)
        checkSetExactAlarms(scheduler, this)
        checkFullScreenIntentPermission(this)
        checkNotificationPermission(this)

        val alarmPrefs = AlarmPreferences(this)
        Log.i(WTF_TAG, "MainActivity.onCreate 저장상태: hasAlarm=${alarmPrefs.isAlarmSet()}")

        enableEdgeToEdge()

        // 스플래시 화면에서 빠져나오는 전환 애니메이션
        splash.setOnExitAnimationListener { splashScreenView ->

            // 예쁜 "창 전환" 느낌: 살짝 축소 + 페이드아웃
            splashScreenView.view.animate()
                .alpha(0f)
                .scaleX(0.98f)
                .scaleY(0.98f)
                .setDuration(750L)
                .setInterpolator(AccelerateDecelerateInterpolator())
                .withEndAction {
                    // ✅ 반드시 제거해줘야 함
                    splashScreenView.remove()
                }
                .start()
        }

        val isResetPassword = intent.data?.path?.startsWith("/reset-password") == true ||
                              intent.data?.host == "reset-password"

        if (isResetPassword) {
            try {
                // SupabaseClient의 확장 함수를 호출합니다.
                SupabaseClientProvider.client.handleDeeplinks(intent)
            } catch (e: Exception) {
                // handleDeeplinks 호출 실패 시 무시 오류 방지
                android.util.Log.e("MainActivity", "handleDeeplinks error", e)
            }
        }

        //val startDestination = getStartDestination(alarmPrefs, isResetPassword)
        val startDestination = Screen.Home.route
        Log.i(
            WTF_TAG,
            "MainActivity startDestination 결정: selected=$startDestination, " +
                "intentExtra=${intent.getStringExtra("startDestination")}, hasAlarm=${alarmPrefs.isAlarmSet()}"
        )
        val hasSupabaseConfig =
            BuildConfig.SUPABASE_URL.startsWith("https://") &&
                BuildConfig.SUPABASE_URL != "null" &&
                BuildConfig.SUPABASE_ANON_KEY.isNotBlank() &&
                BuildConfig.SUPABASE_ANON_KEY != "null"

        // 이전 Supabase 설정이 남아 있는 빌드에서만 기존 환영 메시지를 조회한다.
        if (startDestination == Screen.Home.route && hasSupabaseConfig) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val uid = SupabaseClientProvider.client.auth.currentUserOrNull()?.id ?: ""
                    if (uid.isNotEmpty()) {
                        val profile = SupabaseClientProvider.client.postgrest["profiles"]
                            .select { filter { eq("id", uid) } }
                            .decodeSingle<ProfileInsert>()
                        
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@MainActivity, "${profile.nickname}님 환영합니다!", Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "환영합니다!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val userPrefs = UserInfoPreferences(this)
        val loadedUser = userPrefs.loadUserInfo()

        setContent {
            Sleeptandard_MVP_DemoTheme {

                AppNav(
                    scheduler = AlarmScheduler(this),
                    startDestination = startDestination,
                    initialAlarm = alarmPrefs.loadAlarm(),
                    userInfo = loadedUser,
                    isPasswordReset = isResetPassword,
                    openScreen = openScreenFromNotification,
                    reviewSessionId = reviewSessionId,
                    onOpenScreenConsumed = {
                        openScreenFromNotification = null
                    }
                )
            }
        }
        Log.i(
            WTF_TAG,
            "MainActivity.setContent 설정 완료: AppNav startDestination=$startDestination, " +
                "initialAlarm=${alarmPrefs.loadAlarm().hour}:${alarmPrefs.loadAlarm().minute}"
        )

        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                alarmPrefs.observeRinging().collect { ringing ->
                    if (ringing && redirectToAlarmRingIfNeeded()) openScreenFromNotification = null
                }
            }
        }

        // [안전망] 앱 실행 시 미전송 CSV 파일 자동 재업로드
        // WorkManager가 대용량 파일 전송 중 시스템에 의해 종료된 경우를 대비
        enqueueUnsentCsvFiles()
    }

    override fun onResume() {
        super.onResume()
        Log.i(
            WTF_TAG,
            "MainActivity.onResume: activity=${System.identityHashCode(this)}, taskId=$taskId, " +
                "startDestinationExtra=${intent.getStringExtra("startDestination")}, " +
                "hasAlarm=${AlarmPreferences(this).isAlarmSet()}"
        )
    }

    /**
     * filesDir에 남아 있는 received_*.csv 파일을 스캔하여 WorkManager에 업로드 등록
     * 이미 업로드된 파일은 .uploaded 마커 파일로 구분하여 중복 업로드 방지
     */
    private fun enqueueUnsentCsvFiles() {
        lifecycleScope.launch(Dispatchers.IO) {
            val csvFiles = filesDir.listFiles { file ->
                file.name.startsWith("received_") && file.name.endsWith(".csv")
            } ?: return@launch

            val unsentFiles = csvFiles.filter { file ->
                // .uploaded 마커 파일이 없는 것만 업로드 대상
                !File(file.parent, "${file.name}.uploaded").exists()
            }

            if (unsentFiles.isEmpty()) {
                android.util.Log.i("MainActivity", "✅ No unsent CSV files found")
                return@launch
            }

            android.util.Log.i("MainActivity", "📋 Found ${unsentFiles.size} unsent CSV files - re-enqueueing...")

            unsentFiles.forEach { file ->
                com.leejang.sleeptandard.backend.CsvUploadManager.enqueueUpload(applicationContext, file)
                android.util.Log.i("MainActivity", "  → Re-enqueued: ${file.name} (${file.length() / 1024}KB)")
            }
        }
    }

    // 시작 화면 정하는 함수
    private fun getStartDestination(
        alarmPrefs: AlarmPreferences,
        isResetPassword: Boolean = false
    ): String {
        val startDestinationFromIntent = intent.getStringExtra("startDestination")

        // Supabase 세션이 디바이스 저장소에서 비동기로 로드될 때까지 대기
        val isLoggedIn = runBlocking {
            try {
                SupabaseClientProvider.client.auth.awaitInitialization()
            } catch (e: Exception) {
                e.printStackTrace()
            }
            SupabaseClientProvider.client.auth.currentSessionOrNull() != null
        }

        return when {
            alarmPrefs.isFirstRun() -> Screen.Tutorial.route // 1순위: 앱을 처음 실행한 경우
            isResetPassword -> Screen.LoginDemo.route        // 2순위: 비밀번호 재설정 딥링크
            !isLoggedIn -> Screen.LoginDemo.route            // 3순위: Supabase 로그인이 안 된 경우 로그인 데모 화면으로
            alarmPrefs.isAlarmSet() -> Screen.SettedAlarm.route       // 4순위: 알람이 설정되어 있는 경우
            startDestinationFromIntent != null -> startDestinationFromIntent // 5순위: 알람을 끄고 온 경우 (피드백 화면)
            else -> Screen.Home.route                                 // 6순위: 일반적인 경우
        }
    }

    private fun requestedScreen(intent: Intent): String? {
        val requested = intent.getStringExtra("open_screen") ?: intent.getStringExtra("startDestination")
        if (intent.action == ACTION_OPEN_POTCH_NOTIFICATION || requested == Screen.Experiment.route) {
            return if (AlarmPreferences(this).isAlarmSet()) Screen.SettedAlarm.route else Screen.Home.route
        }
        return requested
    }

    /**
     * Potch 알림 등 다른 진입점을 눌러도 알람이 울리는 동안은
     * 반드시 AlarmRingActivity가 우선하도록 한다.
     */
    private fun redirectToAlarmRingIfNeeded(): Boolean {
        val alarmPreferences = AlarmPreferences(this)
        if (!alarmPreferences.isAlarmRinging()) return false

        val alarm = alarmPreferences.loadAlarm()
        startActivity(
            Intent(this, AlarmRingActivity::class.java).apply {
                putExtra("alarmId", alarm.id)
                putExtra(com.leejang.sleeptandard.ClassFile.AlarmScheduler.EXTRA_RESERVATION, alarmPreferences.token())
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
        return true
    }

    companion object {
        internal const val ACTION_OPEN_POTCH_NOTIFICATION = "com.leejang.sleeptandard.action.OPEN_POTCH_NOTIFICATION"
        private const val WTF_TAG = "WTF"
    }

}
