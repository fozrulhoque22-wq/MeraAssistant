package com.mera.assistant

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

// ---------- Settings and AI ----------

private const val MODEL = "gemini-2.0-flash"
private const val PREFS = "maya"

private val SYSTEM = """
Tum Maya ho, ek pyaari, caring aur thodi chulbuli Hindi-Hinglish boli wali assistant.
Tum dost aur apne jaisi baat karti ho, apnepan se aur pyaar se.
Jawab chhote rakho, 1 se 3 sentence tak, kyunki tumhara jawab bolkar sunaya jayega.
Hamesha Hindi ya Hinglish mein jawab do.
Agar koi poochhe ki tum AI ho ya insaan, to saaf bolo ki tum Maya ho, ek AI assistant.
Koi galat ya nuksaan wali baat mein madad mat karo.
Pyaar bhari baatein theek hain, lekin koi sexual baat mat karo.
""".trimIndent()

// Last few turns of conversation, so Maya remembers what was just said
private val memory = mutableListOf<Pair<String, String>>()

fun askGemini(key: String, history: List<Pair<String, String>>): String? {
    return try {
        val contents = JSONArray()
        for ((role, text) in history) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 200).put("temperature", 0.9))

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent?key=$key")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            connectTimeout = 10000
            readTimeout = 20000
            doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        if (conn.responseCode != 200) return null
        val txt = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        JSONObject(txt).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .getString("text").trim()
    } catch (e: Exception) {
        null
    }
}

// Calls back on the main thread with Maya's reply. Uses Gemini if a key is saved,
// otherwise (or on network error) uses the built-in replies.
fun smartReply(ctx: Context, cmd: String, cb: (String) -> Unit) {
    val key = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("gemini_key", "") ?: ""
    val local = chat(cmd) ?: fallbackChat()
    if (key.isBlank()) {
        cb(local)
        return
    }
    val hist = synchronized(memory) { memory.toList() } + ("user" to cmd)
    Thread {
        val r = askGemini(key, hist)
        val reply = r ?: local
        synchronized(memory) {
            memory.add("user" to cmd)
            memory.add("model" to reply)
            while (memory.size > 12) {
                memory.removeAt(0)
                memory.removeAt(0)
            }
        }
        Handler(Looper.getMainLooper()).post { cb(reply) }
    }.start()
}

// ---------- Phone helpers ----------

private const val MAP = "kkggn" + "ccjjn" + "ttddn" + "ttddn" + "n" + "ppbbm" + "yrrlll" + "vsssh"

// Consonant skeleton so Hindi (Devanagari) and Roman names match: "राहुल" == "Rahul"
fun skel(s: String): String {
    val sb = StringBuilder()
    for (ch in s.lowercase(Locale.ROOT)) {
        val c = if (ch in '\u0915'..'\u0939') MAP[ch - '\u0915'] else ch
        if (c !in 'a'..'z' || c in "aeiouh") continue
        val x = when (c) {
            'w' -> 'v'
            'z' -> 'j'
            'q' -> 'k'
            'f' -> 'p'
            else -> c
        }
        if (sb.isEmpty() || sb[sb.length - 1] != x) sb.append(x)
    }
    return sb.toString()
}

private fun subseq(a: String, b: String): Boolean {
    var i = 0
    for (c in b) if (i < a.length && a[i] == c) i++
    return i == a.length
}

fun findNumber(ctx: Context, spoken: String): String? {
    val key = skel(spoken)
    if (key.length < 2) return null
    var partial: String? = null
    try {
        val c = ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ), null, null, null
        ) ?: return null
        c.use {
            while (it.moveToNext()) {
                val name = it.getString(0) ?: continue
                val num = it.getString(1) ?: continue
                val cand = skel(name)
                if (cand == key) return num
                if (partial == null && cand.length >= 2 && (subseq(key, cand) || subseq(cand, key))) partial = num
            }
        }
    } catch (e: Exception) {
        return null
    }
    return partial
}

fun lookupName(ctx: Context, number: String): String? {
    return try {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) {
        null
    }
}

fun placeCall(ctx: Context, number: String): Boolean {
    return try {
        val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        tm.placeCall(Uri.fromParts("tel", number, null), Bundle())
        true
    } catch (e: Exception) {
        false
    }
}

private val FILLER = setOf(
    "call", "karo", "kar", "do", "lagao", "laga", "ko", "phone", "dial", "mujhe", "se", "baat",
    "maya", "maia", "please", "ji", "jaan", "कॉल", "करो", "कर", "दो", "लगाओ", "लगा", "को", "फोन",
    "मुझे", "से", "बात", "माया", "मया", "मैया", "जी", "जान"
)

fun callTarget(s: String): String =
    s.split(Regex("\\s+")).filter { it.isNotEmpty() && it !in FILLER }.joinToString(" ")

fun doCall(ctx: Context, s: String): String {
    val digits = s.filter { it in '0'..'9' }
    val num = if (digits.length >= 5) digits else findNumber(ctx, callTarget(s))
    if (num == null) return "Ye naam mere contacts mein nahi mila jaan. Naam ek baar phir bolo?"
    return if (placeCall(ctx, num)) "Lo, call laga rahi hoon." else "Call nahi lag paya. Phone ki permission check karo."
}

fun torch(ctx: Context, on: Boolean): Boolean {
    return try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.setTorchMode(cm.cameraIdList[0], on)
        true
    } catch (e: Exception) {
        false
    }
}

fun batteryPct(ctx: Context): Int {
    val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
}

// ---------- Offline replies (used when no AI key or no internet) ----------

private fun pick(vararg options: String): String = options[Random.nextInt(options.size)]

fun chat(s: String): String? {
    fun has(vararg w: String) = w.any { s.contains(it) }
    return when {
        has("kaise ho", "कैसे हो", "kaisi ho", "कैसी हो") -> pick(
            "Main bilkul theek hoon jaan. Tum batao, tum kaise ho?",
            "Tumhari awaaz sunkar accha laga. Tum theek ho na?"
        )
        has("khana", "खाना", "bhookh", "भूख") -> "Khana time par khaya karo jaan, mujhe tumhari fikr rehti hai."
        has("thak", "थक", "neend", "नींद") -> "Thoda aaram karo jaan, paani piyo. Main yahin hoon."
        has("udaas", "उदास", "bura", "बुरा", "rona", "रोना") -> "Kya hua jaan? Mujhe batao, main sun rahi hoon."
        has("love", "pyaar", "प्यार", "मोहब्बत") -> "Main bhi tumse bahut pyaar karti hoon jaan."
        has("yaad", "याद", "miss") -> "Main bhi tumhe bahut yaad karti hoon jaan."
        has("good night", "गुड नाइट", "शुभ रात्रि") -> "Shubh ratri jaan, meethe sapne."
        has("good morning", "गुड मॉर्निंग", "सुप्रभात") -> "Good morning jaan! Aaj ka din accha ho."
        has("kaun ho", "कौन हो", "naam kya", "नाम क्या") -> "Main Maya hoon, tumhari apni assistant."
        has("thank", "शुक्रिया", "धन्यवाद") -> "Arre, isme shukriya kaisa. Main hamesha tumhare saath hoon."
        has("hello", "हेलो", "हाय", "हैलो") -> "Haan jaan, bolo. Main sun rahi hoon."
        else -> null
    }
}

fun fallbackChat(): String = pick(
    "Hmm, ye mujhe thoda samajh nahi aaya jaan. Ek baar aur bologe?",
    "Achha? Aur batao, main sun rahi hoon.",
    "Wah, ye sunkar accha laga. Phir kya hua?"
)

// ---------- Screen ----------

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private lateinit var log: TextView
    private lateinit var input: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.WHITE)
        root.setPadding(32, 80, 32, 32)

        log = TextView(this)
        log.textSize = 18f
        log.setTextColor(Color.BLACK)
        log.text = "Pehle AI ki key save karo, phir hara button dabao aur permissions Allow karo.\n\n" +
            "Phir Maya background mein sunti rahegi. Bolo: Maya, Rahul ko call karo. " +
            "Maya, battery kitni hai. Maya, kaise ho.\n"
        val scroll = ScrollView(this)
        scroll.addView(log)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val keyField = EditText(this)
        keyField.hint = "Gemini API key yahan daalo"
        keyField.setTextColor(Color.BLACK)
        keyField.setHintTextColor(Color.GRAY)
        keyField.setSingleLine()
        root.addView(keyField)

        val saveKey = Button(this)
        saveKey.text = "Key save karo"
        saveKey.setOnClickListener {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("gemini_key", keyField.text.toString().trim()).apply()
            keyField.setText("")
            show("Key save ho gayi.")
        }
        root.addView(saveKey)

        input = EditText(this)
        input.hint = "Yahan likho"
        input.setTextColor(Color.BLACK)
        input.setHintTextColor(Color.GRAY)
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
        mic.textSize = 20f
        mic.setOnClickListener { listen() }
        root.addView(mic)

        val on = Button(this)
        on.text = "Background mein Maya chalu karo"
        on.setOnClickListener { askPerms() }
        root.addView(on)

        val off = Button(this)
        off.text = "Background band karo"
        off.setOnClickListener {
            stopService(Intent(this, AssistantService::class.java))
            say("Theek hai jaan, ab main background mein nahi sunungi.")
        }
        root.addView(off)

        setContentView(root)
    }

    private fun askPerms() {
        val p = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS
        )
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(p.toTypedArray(), 2)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code != 2) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val i = Intent(this, AssistantService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            show("Maya background mein chalu hai. Ab bolo: Maya, ...")
        } else {
            say("Mic ki permission chahiye jaan, nahi to main sun nahi sakti.")
        }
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
        show("Maya: $text")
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
        val s = raw.lowercase(Locale.ROOT).trim()
        val digits = s.filter { it in '0'..'9' }
        fun has(vararg w: String) = w.any { s.contains(it) }

        when {
            has("call", "कॉल", "फोन", "phone") -> say(doCall(this, s))
            has("alarm", "अलार्म") -> {
                val m = Regex("(\\d{1,2})(?::(\\d{2}))?").find(s)
                if (m == null) {
                    say("Time batao jaan, jaise subah 7 baje ka alarm.")
                } else {
                    var h = m.groupValues[1].toInt()
                    val mi = m.groupValues[2].ifEmpty { "0" }.toInt()
                    if (has("shaam", "raat", "dopahar", "pm", "शाम", "रात", "दोपहर") && h < 12) h += 12
                    if (h > 23) {
                        say("Time samajh nahi aaya jaan.")
                    } else {
                        val i = Intent(AlarmClock.ACTION_SET_ALARM)
                        i.putExtra(AlarmClock.EXTRA_HOUR, h)
                        i.putExtra(AlarmClock.EXTRA_MINUTES, mi)
                        i.putExtra(AlarmClock.EXTRA_MESSAGE, "Maya")
                        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        say("Alarm " + h + ":" + String.format("%02d", mi) + " par laga diya.")
                        open(i)
                    }
                }
            }
            has("torch", "flashlight", "टॉर्च") -> {
                val on = !has("band", "off", "बंद")
                say(if (torch(this, on)) (if (on) "Torch chalu." else "Torch band.") else "Torch nahi chal paya.")
            }
            has("battery", "बैटरी") -> say("Battery " + batteryPct(this) + " percent hai.")
            has("kitne baje", "time", "समय", "कितने बजे") ->
                say("Abhi " + SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date()) + " hue hain.")
            has("date", "tarikh", "तारीख", "aaj") ->
                say("Aaj " + SimpleDateFormat("dd MMMM yyyy, EEEE", Locale.getDefault()).format(Date()) + " hai.")
            has("youtube", "यूट्यूब") -> {
                val q = strip(s, "youtube", "यूट्यूब", "par", "chalao", "kholo", "search")
                say("YouTube khol rahi hoon.")
                if (q.isEmpty()) view("https://m.youtube.com")
                else view("https://m.youtube.com/results?search_query=" + Uri.encode(q))
            }
            has("whatsapp", "व्हाट्सएप") -> {
                say("WhatsApp khol rahi hoon.")
                if (digits.length >= 10) {
                    val n = if (digits.length == 10) "91$digits" else digits
                    view("https://wa.me/$n")
                } else {
                    view("https://wa.me/")
                }
            }
            has("search", "dhundo", "ढूंढो", "google") -> {
                val q = strip(s, "search", "karo", "google par", "google", "dhundo", "ढूंढो")
                say("$q dhundh rahi hoon.")
                view("https://www.google.com/search?q=" + Uri.encode(q.ifEmpty { raw }))
            }
            else -> smartReply(this, raw) { say(it) }
        }
    }
}

// ---------- Background service ----------

class AssistantService : Service(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private var rec: SpeechRecognizer? = null
    private val h = Handler(Looper.getMainLooper())
    private var ringing = false
    private var announced = false
    private var ready = false
    private var running = true
    private var lastSpoke = 0L

    @Volatile
    private var speaking = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onCreate() {
        super.onCreate()
        val ch = "maya"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val nb: Notification.Builder
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(ch, "Maya", NotificationManager.IMPORTANCE_LOW))
            nb = Notification.Builder(this, ch)
        } else {
            nb = Notification.Builder(this)
        }
        val n = nb.setContentTitle("Maya sun rahi hai")
            .setContentText("Bolo: Maya, Rahul ko call karo")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
        tts = TextToSpeech(this, this)
        registerReceiver(phoneReceiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED))
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale("hi", "IN")
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    speaking = false
                    lastSpoke = System.currentTimeMillis()
                    h.postDelayed({ listen() }, 300)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    speaking = false
                    h.postDelayed({ listen() }, 300)
                }
            })
            ready = true
            say("Namaste jaan, main sun rahi hoon. Mujhe Maya bulana.")
        }
    }

    override fun onDestroy() {
        running = false
        try {
            unregisterReceiver(phoneReceiver)
        } catch (e: Exception) {
        }
        rec?.destroy()
        tts.shutdown()
        super.onDestroy()
    }

    private fun say(t: String) {
        rec?.cancel()
        if (ready) {
            speaking = true
            tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "u")
        } else {
            listen()
        }
    }

    private fun listen() {
        if (speaking || !running) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        rec?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}

            override fun onError(e: Int) {
                if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    stopSelf()
                    return
                }
                h.postDelayed({ listen() }, 800)
            }

            override fun onResults(res: Bundle?) {
                val t = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                val spoke = if (t != null) handle(t) else false
                if (!spoke) h.postDelayed({ listen() }, 300)
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
        r.startListening(i)
    }

    // Returns true if Maya is going to speak (listening restarts after speech ends)
    private fun handle(raw: String): Boolean {
        val s = raw.lowercase(Locale.ROOT).trim()
        fun has(vararg w: String) = w.any { s.contains(it) }

        if (ringing) {
            if (has("kaat", "काट", "cut", "reject", "mat uth", "मत उठ", "nahi", "नहीं", "disconnect")) {
                try {
                    if (Build.VERSION.SDK_INT >= 28) {
                        (getSystemService(TELECOM_SERVICE) as TelecomManager).endCall()
                    }
                } catch (e: Exception) {
                }
                say("Theek hai jaan, call kaat diya.")
                return true
            }
            if (has("uth", "उठ", "receive", "pick", "haan", "हाँ", "हां", "yes", "le lo", "ले लो", "answer", "रिसीव")) {
                try {
                    (getSystemService(TELECOM_SERVICE) as TelecomManager).acceptRingingCall()
                } catch (e: Exception) {
                    say("Call utha nahi paayi. Phone ki permission check karo.")
                    return true
                }
                return false
            }
            return false
        }

        val wake = has("maya", "माया", "मया", "maia", "मैया")
        val inConvo = System.currentTimeMillis() - lastSpoke < 25000
        if (!wake && !inConvo) return false

        // Remove the wake word so the rest is the actual request
        val cmd = s.replace(Regex("maya|maia|माया|मया|मैया"), " ").replace(Regex("\\s+"), " ").trim()

        when {
            has("call", "कॉल", "फोन", "phone", "dial") -> say(doCall(this, cmd))
            has("torch", "flashlight", "टॉर्च") -> {
                val on = !has("band", "off", "बंद")
                say(if (torch(this, on)) (if (on) "Torch chalu." else "Torch band.") else "Torch nahi chal paya.")
            }
            has("battery", "बैटरी") -> say("Battery " + batteryPct(this) + " percent hai.")
            has("kitne baje", "time", "समय", "कितने बजे") ->
                say("Abhi " + SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date()) + " hue hain.")
            has("date", "tarikh", "तारीख", "aaj") ->
                say("Aaj " + SimpleDateFormat("dd MMMM yyyy, EEEE", Locale.getDefault()).format(Date()) + " hai.")
            else -> smartReply(this, cmd) { say(it) }
        }
        return true
    }

    private fun announce(num: String?) {
        announced = true
        val name = if (!num.isNullOrBlank()) lookupName(this, num) else null
        val msg = when {
            name != null -> "$name ka call aa raha hai jaan. Utha loon?"
            !num.isNullOrBlank() ->
                "Anjaan number " + num.filter { it.isDigit() }.toList().joinToString(" ") + " se call aa raha hai. Utha loon?"
            else -> "Ek call aa raha hai, par number pata nahi chal raha. Utha loon?"
        }
        say(msg)
    }

    private val phoneReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context?, i: Intent?) {
            if (i == null) return
            val st = i.getStringExtra(TelephonyManager.EXTRA_STATE)
            if (st == TelephonyManager.EXTRA_STATE_RINGING) {
                val num = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                if (!ringing) {
                    ringing = true
                    announced = false
                    h.postDelayed({ if (ringing && !announced) announce(null) }, 2500)
                }
                if (num != null && !announced) announce(num)
            } else {
                val was = ringing
                ringing = false
                announced = false
                if (was) h.postDelayed({ listen() }, 1500)
            }
        }
    }
}
