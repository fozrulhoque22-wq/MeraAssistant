package com.mera.assistant

import android.app.Activity
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.provider.AlarmClock
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private lateinit var log: TextView
    private lateinit var input: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(32, 80, 32, 32)

        log = TextView(this)
        log.textSize = 18f
        log.text = "Mic dabao aur bolo, ya neeche likho.\n\n" +
            "Jaise: 9876543210 ko call karo, subah 7 baje ka alarm, torch chalu karo, " +
            "battery, kitne baje hain, youtube par bhajan, paas mein petrol pump.\n"
        val scroll = ScrollView(this)
        scroll.addView(log)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        input = EditText(this)
        input.hint = "Yahan likho"
        input.setSingleLine()
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.setOnEditorActionListener { _, _, _ ->
            val t = input.text.toString()
            input.setText("")
            handle(t)
            true
        }
        root.addView(input)

        val mic = Button(this)
        mic.text = "Bolo"
        mic.textSize = 22f
        mic.setOnClickListener { listen() }
        root.addView(mic)

        setContentView(root)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts.language = Locale("hi", "IN")
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }

    private fun show(text: String) {
        log.append("\n$text\n")
    }

    private fun say(text: String) {
        show("Assistant: $text")
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, null)
    }

    private fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
        try {
            startActivityForResult(i, 1)
        } catch (e: Exception) {
            say("Is phone mein voice input nahi mila. Likhkar bolo.")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            val r = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (r != null) handle(r)
        }
    }

    private fun open(i: Intent) {
        try {
            startActivity(i)
        } catch (e: Exception) {
            say("Ye khul nahi paya.")
        }
    }

    private fun view(url: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    private fun strip(s: String, vararg words: String): String {
        var r = s
        for (w in words) r = r.replace(w, " ")
        return r.replace(Regex("\\s+"), " ").trim()
    }

    private fun handle(raw: String) {
        if (raw.isBlank()) return
        show("Aap: $raw")
        val s = raw.lowercase(Locale.ROOT).map { c ->
            if (Character.isDigit(c)) Character.forDigit(Character.digit(c, 10), 10) else c
        }.joinToString("").trim()
        val digits = s.filter { it in '0'..'9' }
        fun has(vararg w: String) = w.any { s.contains(it) }

        when {
            has("call", "कॉल", "फोन", "phone") -> {
                if (digits.length >= 5) {
                    say("Call ki screen khol raha hoon.")
                    open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")))
                } else {
                    say("Number bolo, jaise 9876543210 ko call karo.")
                }
            }
            has("alarm", "अलार्म") -> {
                val m = Regex("(\\d{1,2})(?::(\\d{2}))?").find(s)
                if (m == null) {
                    say("Time batao, jaise subah 7 baje ka alarm.")
                } else {
                    var h = m.groupValues[1].toInt()
                    val mi = m.groupValues[2].ifEmpty { "0" }.toInt()
                    if (has("shaam", "raat", "dopahar", "pm", "शाम", "रात", "दोपहर") && h < 12) h += 12
                    if (h > 23) {
                        say("Time samajh nahi aaya.")
                    } else {
                        val i = Intent(AlarmClock.ACTION_SET_ALARM)
                        i.putExtra(AlarmClock.EXTRA_HOUR, h)
                        i.putExtra(AlarmClock.EXTRA_MINUTES, mi)
                        i.putExtra(AlarmClock.EXTRA_MESSAGE, "Assistant")
                        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        say("Alarm " + h + ":" + String.format("%02d", mi) + " par laga raha hoon.")
                        open(i)
                    }
                }
            }
            has("torch", "flashlight", "टॉर्च") -> {
                val on = !has("band", "off", "बंद")
                try {
                    val cm = getSystemService(CAMERA_SERVICE) as CameraManager
                    cm.setTorchMode(cm.cameraIdList[0], on)
                    say(if (on) "Torch chalu." else "Torch band.")
                } catch (e: Exception) {
                    say("Torch nahi chal paya.")
                }
            }
            has("battery", "बैटरी") -> {
                val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                say("Battery $p percent hai.")
            }
            has("kitne baje", "time", "समय") -> {
                say("Abhi " + SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date()) + " hue hain.")
            }
            has("date", "tarikh", "तारीख", "aaj") -> {
                say("Aaj " + SimpleDateFormat("dd MMMM yyyy, EEEE", Locale.getDefault()).format(Date()) + " hai.")
            }
            has("youtube", "यूट्यूब") -> {
                val q = strip(s, "youtube", "यूट्यूब", "par", "chalao", "kholo", "search")
                say("YouTube khol raha hoon.")
                if (q.isEmpty()) view("https://m.youtube.com")
                else view("https://m.youtube.com/results?search_query=" + Uri.encode(q))
            }
            has("whatsapp", "व्हाट्सएप") -> {
                say("WhatsApp khol raha hoon.")
                if (digits.length >= 10) {
                    val n = if (digits.length == 10) "91$digits" else digits
                    view("https://wa.me/$n")
                } else {
                    view("https://wa.me/")
                }
            }
            has("paas", "near", "map", "रास्ता", "पास") -> {
                val q = strip(s, "paas mein", "paas me", "near me", "map", "dikhao", "dhundo")
                say("$q dhundh raha hoon.")
                view("https://www.google.com/maps/search/" + Uri.encode(q.ifEmpty { s }))
            }
            else -> {
                say("Google par dhundh raha hoon.")
                view("https://www.google.com/search?q=" + Uri.encode(raw))
            }
        }
    }
}
