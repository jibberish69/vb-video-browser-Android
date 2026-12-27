package app.videobrowser.tv

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import app.videobrowser.player.desk.DeskMath

/**
 * 🤝 Pairing with the phone (docs/DESK.md §5): type its address and Connect, compare both
 * fingerprints with the phone's screen, then type the code the phone shows and Pair.
 */
class PairActivity : SecureActivity() {
    private var seen: PhoneLink.Pairing.Seen? = null
    private var pairing: PhoneLink.Pairing? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pair)
        val host = findViewById<EditText>(R.id.host)
        val look = findViewById<Button>(R.id.look)
        val code = findViewById<EditText>(R.id.code)
        val pair = findViewById<Button>(R.id.pair)
        val prints = findViewById<TextView>(R.id.prints)
        val status = findViewById<TextView>(R.id.status)
        PairedPhone.load(this)?.let { host.setText(it.host) }
        host.requestFocus()

        look.setOnClickListener {
            val at = PhoneLink.splitAddress(host.text.toString())
            if (at == null) { status.text = "Type the phone's address as numbers, like 192.168.1.20"; return@setOnClickListener }
            status.text = "Connecting…"
            look.isEnabled = false
            Thread {
                val result = runCatching {
                    val id = TvIdentity.get(applicationContext)
                    val p = PhoneLink.Pairing(id, at.first, at.second)
                    Triple(p, p.look(), id)
                }
                runOnUiThread {
                    look.isEnabled = true
                    result.onSuccess { (p, s, id) ->
                        pairing = p
                        seen = s
                        prints.text = "Phone ${s.hello.phoneName}:\n${DeskMath.showFingerprint(s.phoneFp)}\n\n" +
                            "This TV (${id.name}):\n${DeskMath.showFingerprint(id.fingerprint)}\n\n" +
                            "Check these match what the phone shows."
                        status.text = ""
                        code.isEnabled = true
                        pair.isEnabled = true
                        code.requestFocus()
                    }.onFailure { status.text = problem(it) }
                }
            }.start()
        }

        pair.setOnClickListener {
            val p = pairing ?: return@setOnClickListener
            val s = seen ?: return@setOnClickListener
            val typed = code.text.toString()
            if (DeskMath.normalizeCode(typed) == null) { status.text = "The code is 10 letters and numbers, like 7Q2K9-M4XHT"; return@setOnClickListener }
            status.text = "Pairing…"
            pair.isEnabled = false
            Thread {
                val result = runCatching { p.pair(s, typed) }
                runOnUiThread {
                    pair.isEnabled = true
                    result.onSuccess { phone ->
                        PairedPhone.save(applicationContext, phone)
                        TvSession.use(PhoneLink(TvIdentity.get(applicationContext), phone))
                        startActivity(Intent(this, HomeActivity::class.java))
                        finish()
                    }.onFailure { status.text = problem(it) }
                }
            }.start()
        }
    }

    /** Plain words for what went wrong; never a name or a code. */
    private fun problem(e: Throwable): String = when {
        e is IllegalArgumentException -> e.message ?: "Check the address"
        e is TvTls.NotYourPhone || e.cause is TvTls.NotYourPhone -> "This may not be your phone. Pair again standing next to it."
        e is PhoneLink.PhoneError && e.code == "pair_failed" -> "Wrong code. The phone stops after 3 wrong tries."
        e is PhoneLink.PhoneError && e.code == "pair_closed" -> "The phone isn't showing a code. Tap Pair a PC (or New code) on the phone."
        e is PhoneLink.PhoneError && e.code == "rate_limited" -> "Too many tries. Wait a minute."
        e is PhoneLink.PhoneError -> "The phone said no (${e.status}). Is VB Player up to date?"
        else -> "Can't reach the phone. Is it on the same Wi-Fi, with Use on a PC turned on?"
    }
}
