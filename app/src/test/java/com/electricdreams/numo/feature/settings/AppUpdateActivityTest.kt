package com.electricdreams.numo.feature.settings

import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import com.electricdreams.numo.R
import com.electricdreams.numo.core.update.UpdatePhase
import com.electricdreams.numo.core.update.UpdateState
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdateActivityTest {

    @Test
    fun `downloading phase labels action button Downloading instead of Check for updates`() {
        ActivityScenario.launch(AppUpdateActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.render(
                    UpdateState(
                        phase = UpdatePhase.DOWNLOADING,
                        versionName = "1.11",
                        progress = 42,
                    ),
                )

                val status = activity.findViewById<TextView>(R.id.status)
                val progress = activity.findViewById<LinearProgressIndicator>(R.id.progress)
                val action = activity.findViewById<MaterialButton>(R.id.action)

                assertEquals(activity.getString(R.string.update_downloading, 42), status.text.toString())
                assertEquals(View.VISIBLE, progress.visibility)
                assertEquals(42, progress.progress)
                assertFalse(action.isEnabled)
                assertEquals(
                    activity.getString(R.string.update_downloading_action),
                    action.text.toString(),
                )
            }
        }
    }

    @Test
    fun `each update phase sets matching button label and enabled state`() {
        ActivityScenario.launch(AppUpdateActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val action = activity.findViewById<MaterialButton>(R.id.action)

                activity.render(UpdateState(phase = UpdatePhase.IDLE))
                assertTrue(action.isEnabled)
                assertEquals(activity.getString(R.string.update_check), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.CHECKING))
                assertFalse(action.isEnabled)
                assertEquals(activity.getString(R.string.update_checking), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.CURRENT))
                assertTrue(action.isEnabled)
                assertEquals(activity.getString(R.string.update_check), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.AVAILABLE, versionName = "1.12"))
                assertTrue(action.isEnabled)
                assertEquals(activity.getString(R.string.update_download), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.READY, versionName = "1.12"))
                assertTrue(action.isEnabled)
                assertEquals(activity.getString(R.string.update_install), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.INSTALLING, canCancelInstall = false))
                assertFalse(action.isEnabled)
                assertEquals(activity.getString(R.string.update_installing), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.INSTALLING, canCancelInstall = true))
                assertTrue(action.isEnabled)
                assertEquals(activity.getString(R.string.update_cancel_install), action.text.toString())

                activity.render(UpdateState(phase = UpdatePhase.ERROR))
                assertTrue(action.isEnabled)
                assertEquals(activity.getString(R.string.update_check), action.text.toString())
            }
        }
    }
}
