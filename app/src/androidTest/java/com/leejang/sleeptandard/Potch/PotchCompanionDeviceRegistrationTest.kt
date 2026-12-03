package com.leejang.sleeptandard.Potch

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PotchCompanionDeviceRegistrationTest {
    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun theSystemAcceptsTheAssociationRequestFromAnActivity() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(PotchCompanionDevice.isSupported(app))

        val approvalReady = CountDownLatch(1)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var failedBeforeReturning = false
                PotchCompanionDevice.associate(
                    activity,
                    address = "02:00:00:00:64:31",
                    flow = "test-activity-association",
                    onConfirmation = { approvalReady.countDown() },
                    onComplete = { failedBeforeReturning = !it }
                )
                assertFalse("The request failed before Android could start discovery", failedBeforeReturning)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                assertTrue("Android did not return an approval launcher", approvalReady.await(20, TimeUnit.SECONDS))
            }
        }
    }
}
