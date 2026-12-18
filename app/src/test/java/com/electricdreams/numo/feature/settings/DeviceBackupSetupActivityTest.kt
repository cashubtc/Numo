package com.electricdreams.numo.feature.settings

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import com.electricdreams.numo.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class DeviceBackupSetupActivityTest {

    @Test
    fun `confirm password field stays visible and uncovered when keyboard opens`() {
        ActivityScenario.launch(DeviceBackupSetupActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                    .let { (it as android.view.ViewGroup).getChildAt(0) }
                val scrollView = activity.findViewById<ScrollView>(R.id.setup_scroll)
                val confirmLayout = activity.findViewById<TextInputLayout>(R.id.confirmation_layout)
                val confirmInput = activity.findViewById<TextInputEditText>(R.id.confirmation_input)
                val enableButton = activity.findViewById<MaterialButton>(R.id.enable_backup_button)

                // Initial layout with keyboard closed (1080x2400 @ 480dpi)
                measureAndLayout(root, 1080, 2400)

                val closedConfirmRect = rectInScrollContent(scrollView, confirmLayout)
                val closedButtonRect = rectInScrollContent(scrollView, enableButton)
                assertTrue(
                    "Enable backup button should sit below the confirm password field",
                    closedButtonRect.top >= closedConfirmRect.bottom,
                )
                assertTrue(
                    "Enable backup button should be visible when keyboard is closed",
                    closedButtonRect.bottom <= scrollView.scrollY + scrollView.height,
                )

                // Focus confirm field and open the IME (960px tall keyboard)
                confirmInput.requestFocus()
                dispatchInsets(root, topBar = 96, bottomBar = 72, imeBottom = 960)
                measureAndLayout(root, 1080, 2400)
                shadowOf(Looper.getMainLooper()).idle()

                val openConfirmRect = rectInScrollContent(scrollView, confirmLayout)
                val openButtonRect = rectInScrollContent(scrollView, enableButton)

                // Button remains below the confirm field inside the scroll container, never covering it
                assertTrue(
                    "Enable backup button must not overlap confirm password field when keyboard opens",
                    openButtonRect.top >= openConfirmRect.bottom,
                )
                assertTrue(
                    "Confirm password top (${openConfirmRect.top}) should be within visible viewport (scrollY=${scrollView.scrollY})",
                    openConfirmRect.top >= scrollView.scrollY,
                )
                assertTrue(
                    "Confirm password bottom (${openConfirmRect.bottom}) should fit above keyboard (viewport bottom=${scrollView.scrollY + scrollView.height})",
                    openConfirmRect.bottom <= scrollView.scrollY + scrollView.height,
                )
            }
        }
    }

    @Test
    fun `confirm password field scrolls into view on short viewport with tall keyboard`() {
        ActivityScenario.launch(DeviceBackupSetupActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                    .let { (it as android.view.ViewGroup).getChildAt(0) }
                val scrollView = activity.findViewById<ScrollView>(R.id.setup_scroll)
                val confirmLayout = activity.findViewById<TextInputLayout>(R.id.confirmation_layout)
                val confirmInput = activity.findViewById<TextInputEditText>(R.id.confirmation_input)

                // Lay out initially without keyboard, then shrink sharply when IME appears
                measureAndLayout(root, 1080, 1920)
                confirmInput.requestFocus()
                dispatchInsets(root, topBar = 96, bottomBar = 72, imeBottom = 1050)
                measureAndLayout(root, 1080, 1920)
                shadowOf(Looper.getMainLooper()).idle()

                val confirmRect = rectInScrollContent(scrollView, confirmLayout)
                assertTrue(
                    "ScrollView should scroll down to keep confirm password visible on short viewport",
                    scrollView.scrollY > 0,
                )
                assertTrue(
                    "Confirm password top (${confirmRect.top}) should be visible (scrollY=${scrollView.scrollY})",
                    confirmRect.top >= scrollView.scrollY,
                )
                assertTrue(
                    "Confirm password bottom (${confirmRect.bottom}) should be visible (viewport bottom=${scrollView.scrollY + scrollView.height})",
                    confirmRect.bottom <= scrollView.scrollY + scrollView.height,
                )
            }
        }
    }

    private fun measureAndLayout(root: View, widthPx: Int, heightPx: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, widthPx, heightPx)
    }

    private fun dispatchInsets(root: View, topBar: Int, bottomBar: Int, imeBottom: Int) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, topBar, 0, bottomBar))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
            .setVisible(WindowInsetsCompat.Type.ime(), imeBottom > 0)
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, insets)
    }

    private fun rectInScrollContent(scrollView: ScrollView, view: View): Rect {
        val rect = Rect()
        view.getDrawingRect(rect)
        scrollView.offsetDescendantRectToMyCoords(view, rect)
        return rect
    }
}
