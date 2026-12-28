package com.electricdreams.numo.ui.seed

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.gridlayout.widget.GridLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.feature.settings.RestoreWalletActivity
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SeedWordEditTextTest {

    @get:Rule
    val mnemonicValidation = CdkMnemonicRule()

    private val validPhrase = List(11) { "abandon" }.plus("about").joinToString(" ")

    @Before
    fun allowValidMnemonic() {
        mnemonicValidation.accept(validPhrase)
    }

    @Test
    fun `typing unambiguous word advances focus to next field`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()

                typeText(inputs[0], "abandon")

                assertEquals("abandon", inputs[0].text.toString())
                assertTrue("Focus should move to the second field", inputs[1].hasFocus())
            }
        }
    }

    @Test
    fun `typing ambiguous word waits for space then strips space and advances`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()

                typeText(inputs[0], "act")
                assertTrue("Ambiguous word should keep focus", inputs[0].hasFocus())

                typeText(inputs[0], " ")
                assertEquals("act", inputs[0].text.toString())
                assertTrue("Trailing space should confirm word and advance", inputs[1].hasFocus())
            }
        }
    }

    @Test
    fun `backspacing into valid word does not advance focus`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()
                inputs[0].setText("actions")
                inputs[0].setSelection(inputs[0].length())

                inputs[0].editableText.delete(6, 7)
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals("action", inputs[0].text.toString())
                assertTrue("Deleting back into a valid word should keep focus", inputs[0].hasFocus())
            }
        }
    }

    @Test
    fun `programmatic setText on focused field does not advance focus`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()

                inputs[0].setText("abandon")
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue("Programmatic setText must not jump focus", inputs[0].hasFocus())
                assertFalse(inputs[1].hasFocus())
            }
        }
    }

    @Test
    fun `context menu multi-word paste does not jump focus from focused field`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                setClipboard(activity, validPhrase)
                inputs[0].requestFocus()

                val handled = inputs[0].onTextContextMenuItem(android.R.id.paste)
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue(handled)
                assertEquals("abandon", inputs[0].text.toString())
                assertEquals("about", inputs[11].text.toString())
                assertTrue("Focus should stay on pasted field", inputs[0].hasFocus())
                assertFalse(inputs[1].hasFocus())
            }
        }
    }

    @Test
    fun `paste button does not jump focus from focused field`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                setClipboard(activity, validPhrase)
                inputs[0].requestFocus()

                activity.findViewById<View>(R.id.paste_button).performClick()
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals("abandon", inputs[0].text.toString())
                assertEquals("about", inputs[11].text.toString())
                assertTrue("Paste button must not jump focus", inputs[0].hasFocus())
                assertFalse(inputs[1].hasFocus())
            }
        }
    }

    @Test
    fun `habitual space after auto-advance does not leave leading space in next field`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()

                typeText(inputs[0], "abandon")
                assertTrue(inputs[1].hasFocus())

                // User hits space out of habit right after focus moved to field 2.
                typeText(inputs[1], " ")
                assertEquals("", inputs[1].text.toString())
                assertTrue(inputs[1].hasFocus())

                typeText(inputs[1], "ability")
                assertEquals("ability", inputs[1].text.toString())
                assertTrue(inputs[2].hasFocus())
            }
        }
    }

    @Test
    fun `leading space on already-filled field is stripped without advancing`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[1].setText("ability")
                inputs[0].requestFocus()

                typeText(inputs[0], "abandon")
                assertTrue(inputs[1].hasFocus())

                inputs[1].editableText.insert(0, " ")
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals("ability", inputs[1].text.toString())
                assertTrue("Stray leading space must not skip filled field", inputs[1].hasFocus())
                assertFalse(inputs[2].hasFocus())
            }
        }
    }

    @Test
    fun `uppercase unambiguous and space-confirmed words normalize consistently to lowercase`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()

                typeText(inputs[0], "Abandon")
                assertEquals("abandon", inputs[0].text.toString())
                assertTrue(inputs[1].hasFocus())

                typeText(inputs[1], "ACT ")
                assertEquals("act", inputs[1].text.toString())
                assertTrue(inputs[2].hasFocus())
            }
        }
    }

    @Test
    fun `moving focus before posted advance cancels stale focus jump`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                inputs[0].requestFocus()

                inputs[0].editableText.append("abandon")
                // User manually taps field 5 before the posted callback runs.
                inputs[4].requestFocus()
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue("Stale callback must not steal focus", inputs[4].hasFocus())
                assertFalse(inputs[1].hasFocus())
            }
        }
    }

    @Test
    fun `completing twelfth word keeps focus and enables continue button`() {
        ActivityScenario.launch(RestoreWalletActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inputs = findAllSeedInputs(activity)
                for (i in 0 until 11) {
                    inputs[i].setText("abandon")
                }
                inputs[11].requestFocus()

                typeText(inputs[11], "about")

                assertEquals("about", inputs[11].text.toString())
                assertTrue(inputs[11].hasFocus())
                assertTrue(activity.findViewById<MaterialButton>(R.id.continue_button).isEnabled)
            }
        }
    }

    private fun typeText(input: SeedWordEditText, text: String) {
        for (ch in text) {
            input.editableText.append(ch)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun setClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("seed", text))
    }

    private fun findAllSeedInputs(activity: Activity): List<SeedWordEditText> {
        val grid = activity.findViewById<GridLayout>(R.id.seed_input_grid)
        val inputs = mutableListOf<SeedWordEditText>()
        for (i in 0 until grid.childCount) {
            val container = grid.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until container.childCount) {
                val child = container.getChildAt(j)
                if (child is SeedWordEditText) {
                    inputs.add(child)
                }
            }
        }
        return inputs
    }
}
