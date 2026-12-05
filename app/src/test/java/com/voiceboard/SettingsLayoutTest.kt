package com.voiceboard

import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.textfield.TextInputEditText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The prompt boxes must grow with their content instead of scrolling internally.
 *
 * Robolectric does not wrap text in a real font (it measures every character as one pixel), so the
 * test checks the layout contract that makes the fields expand: wrap_content height, no maxLines
 * cap and no single-line mode. Android's TextView then gives the field the full wrapped height
 * inside the settings ScrollView.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xxhdpi")
class SettingsLayoutTest {

    @Test
    fun bothPromptFieldsGrowWithTheirWholeText() {
        val app = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(app, R.style.Theme_VoiceBoard)
        val root = LayoutInflater.from(context).inflate(R.layout.activity_settings, null)

        val fields = listOf(
            root.findViewById<TextInputEditText>(R.id.etPrompt),
            root.findViewById<TextInputEditText>(R.id.etMagicPrompt)
        )
        for (field in fields) {
            assertEquals(
                "the prompt field must use wrap_content height",
                ViewGroup.LayoutParams.WRAP_CONTENT,
                field.layoutParams.height
            )
            assertEquals(
                "a maxLines cap would hide the rest of the prompt",
                Int.MAX_VALUE,
                field.maxLines
            )
            assertTrue(
                "the prompt field must stay multiline",
                field.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
            )
            assertFalse("a single-line field cannot show a long prompt", field.isSingleLine)
        }

        assertNotNull(
            "the main prompt needs its reset-to-default button",
            root.findViewById<View>(R.id.btnResetPrompt)
        )
        assertNotNull(
            "the magic prompt needs its reset-to-default button",
            root.findViewById<View>(R.id.btnResetMagicPrompt)
        )
    }
}
