package com.kreativekoala.echonote.feedback

import com.kreativekoala.usersignal.Answer
import com.kreativekoala.usersignal.FieldMode
import com.kreativekoala.usersignal.FormFamily
import com.kreativekoala.usersignal.Origin
import com.kreativekoala.usersignal.Payload
import com.kreativekoala.usersignal.PromptContext
import com.kreativekoala.usersignal.PromptResult
import com.kreativekoala.usersignal.SignalStores
import com.kreativekoala.usersignal.Transport
import com.kreativekoala.usersignal.TransportResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitFeedbackTest {
    private class Capture : Transport {
        val sent = ArrayList<Map<String, Any?>>()
        override val enabled = true
        override fun send(payload: Payload): TransportResult { sent.add(payload.toWire()); return TransportResult.Success }
    }

    @Test fun configIsValidAndSendsNoIds() {
        val c = ExitFeedback.config()
        assertEquals(emptyList<String>(), c.errors)
        assertEquals("clearvoice", c.app)
        assertFalse(c.sendSigId)
        assertTrue(c.ctxKeys.isEmpty())
    }

    @Test fun onlyTheSettingsExitFormNoSecondReturnForm() {
        // The welcome-back question is the app's own (lifecycle RiskPrompts); no account and no Play subscription link here.
        val forms = ExitFeedback.config().forms
        assertEquals(listOf("exit_settings"), forms.map { it.id })
        val f = forms.single()
        assertEquals(FormFamily.EXIT, f.family)
        assertEquals(setOf(ExitFeedback.TRIGGER_SETTINGS), f.triggers)
        assertEquals(FieldMode.OPTIONAL, f.note)
        assertTrue(forms.none { it.family == FormFamily.RETURN })
        assertTrue(forms.none { "delete_account" in it.triggers || "cancel_subscription" in it.triggers })
    }

    @Test fun everyReasonHasItsOwnLabel() {
        val ids = ExitFeedback.NOT_WORKING_REASONS.map { it.first }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ExitFeedback.config().forms.single().questions.single().options.map { it.id }, ids)
        // Only "other" may use the fallback label.
        val labels = ids.map { reasonLabel(it) }
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test fun settingsAnswerIsSentWithNoteAndNoId() {
        val t = Capture()
        val s = ExitFeedback.create(SignalStores.inMemory(), t)
        s.onSessionStart()
        val r = s.requestPrompt(ExitFeedback.TRIGGER_SETTINGS, Origin.USER_REQUESTED, FormFamily.EXIT, PromptContext())
        assertTrue(r is PromptResult.Granted)
        assertEquals("exit_settings", (r as PromptResult.Granted).handle.form.id)
        r.handle.answer(Answer(chips = listOf("transcription"), note = "names come out wrong"))
        s.flush()
        val answer = t.sent.single { it["type"] == "answer" }
        assertEquals("clearvoice", answer["app"])
        assertEquals("exit", answer["form"])
        assertEquals(ExitFeedback.TRIGGER_SETTINGS, answer["trigger"])
        assertNull(answer["sig_id"])
    }

    @Test fun settingsRowOpensEvenAfterDontAskAgainOrDismiss() {
        val s = ExitFeedback.create(SignalStores.inMemory(), Capture())
        s.onSessionStart()
        val first = s.requestPrompt(ExitFeedback.TRIGGER_SETTINGS, Origin.USER_REQUESTED, FormFamily.EXIT, PromptContext())
        (first as PromptResult.Granted).handle.dontAskAgain()
        val second = s.requestPrompt(ExitFeedback.TRIGGER_SETTINGS, Origin.USER_REQUESTED, FormFamily.EXIT, PromptContext())
        (second as PromptResult.Granted).handle.dismiss()
        repeat(4) {
            val r = s.requestPrompt(ExitFeedback.TRIGGER_SETTINGS, Origin.USER_REQUESTED, FormFamily.EXIT, PromptContext())
            assertTrue(r is PromptResult.Granted)
            (r as PromptResult.Granted).handle.dismiss()
        }
    }

    @Test fun versionLabel() {
        assertEquals("1.0", ExitFeedback.versionLabel("1.0", false))
        assertEquals("1.0+debug", ExitFeedback.versionLabel("1.0", true))
    }
}
