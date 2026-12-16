package de.schutz.app

import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.*
import android.content.pm.*
import android.media.AudioManager
import android.os.*
import android.provider.Settings
import android.widget.*
import com.google.android.gms.safetynet.SafetyNet

class Admin : DeviceAdminReceiver()

class Boot : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Schutz(c).owner) c.startForegroundService(Intent(c, Waechter::class.java))
    }
}

class Schutz(private val c: Context) {
    private val dpm = c.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(c, Admin::class.java)
    private val p = c.getSharedPreferences("s", 0)
    val owner get() = dpm.isDeviceOwnerApp(c.packageName)
    var mikro: Boolean get() = p.getBoolean("m", false); set(v) = p.edit().putBoolean("m", v).apply()
    var kamera: Boolean get() = p.getBoolean("k", false); set(v) = p.edit().putBoolean("k", v).apply()
    var alarm: Boolean get() = p.getBoolean("a", false); set(v) = p.edit().putBoolean("a", v).apply()

    fun anwenden(mikroFrei: Boolean) {
        if (mikro && !mikroFrei) dpm.addUserRestriction(admin, UserManager.DISALLOW_UNMUTE_MICROPHONE)
        else dpm.clearUserRestriction(admin, UserManager.DISALLOW_UNMUTE_MICROPHONE)
        dpm.setCameraDisabled(admin, kamera)
    }

    private fun rechte(stand: Int) {
        val pm = c.packageManager
        pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            .filter { a -> a.packageName != c.packageName &&
                a.applicationInfo?.let { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 } == true }
            .forEach { a -> a.requestedPermissions?.forEach { r -> runCatching {
                if (pm.getPermissionInfo(r, 0).protection == PermissionInfo.PROTECTION_DANGEROUS)
                    dpm.setPermissionGrantState(admin, a.packageName, r, stand)
            } } }
    }

    fun alarmAusloesen() {
        alarm = true; mikro = true; kamera = true
        anwenden(false)
        rechte(DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)
    }

    fun entsperren() {
        alarm = false; mikro = false; kamera = false
        rechte(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT)
        anwenden(true)
    }

    fun entfernen() {
        entsperren()
        c.stopService(Intent(c, Waechter::class.java))
        dpm.clearDeviceOwnerApp(c.packageName)
    }

    fun scannen(info: (String) -> Unit) {
        if (!owner) return info("Kein Device Owner")
        SafetyNet.getClient(c).listHarmfulApps()
            .addOnSuccessListener { r ->
                val funde = r.harmfulAppsList.orEmpty().map { it.apkPackageName }
                if (funde.isEmpty()) info("Scan: keine Funde")
                else {
                    alarmAusloesen()
                    dpm.setPackagesSuspended(admin, funde.toTypedArray(), true)
                    info("ALARM: ${funde.joinToString()}")
                }
            }
            .addOnFailureListener { info("Scan fehlgeschlagen: ${it.message}") }
    }
}

class Waechter : Service() {
    private val h = Handler(Looper.getMainLooper())
    private var vorne = ""
    private var zuletzt = System.currentTimeMillis() - 60_000
    private var naechsterScan = 0L
    private val tick = object : Runnable {
        override fun run() { pruefen(); h.postDelayed(this, 500) }
    }

    private fun pruefen() {
        val s = Schutz(this)
        if (!s.owner) return
        val jetzt = System.currentTimeMillis()
        val ev = getSystemService(UsageStatsManager::class.java).queryEvents(zuletzt, jetzt)
        val e = UsageEvents.Event()
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) vorne = e.packageName
        }
        zuletzt = jetzt - 1000
        val modus = getSystemService(AudioManager::class.java).mode
        // Telefonate bleiben immer frei (Notruf!)
        val telefon = modus == AudioManager.MODE_IN_CALL || modus == AudioManager.MODE_RINGTONE
        val whatsapp = vorne.startsWith("com.whatsapp") &&
            getSystemService(PowerManager::class.java).isInteractive
        s.anwenden(telefon || (!s.alarm && (modus == AudioManager.MODE_IN_COMMUNICATION || whatsapp)))
        if (SystemClock.elapsedRealtime() >= naechsterScan) {
            naechsterScan = SystemClock.elapsedRealtime() + 15 * 60_000
            s.scannen { text -> if (text.startsWith("ALARM")) melden(text) }
        }
    }

    private fun hinweis(text: String) = Notification.Builder(this, "s")
        .setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle(text).build()

    private fun melden(text: String) =
        getSystemService(NotificationManager::class.java).notify(1, hinweis(text))

    override fun onCreate() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("s", "Schutz", NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(1, hinweis("Schutz aktiv"))
        h.post(tick)
    }
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY
    override fun onDestroy() = h.removeCallbacks(tick)
    override fun onBind(i: Intent?) = null
}

class Main : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val s = Schutz(this)
        val status = TextView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 180, 48, 48)
            addView(status)
        }
        fun zeigen(extra: String = "") {
            status.text = if (!s.owner) "Noch kein Device Owner (siehe Einrichtung)"
            else "Mikro gesperrt: ${s.mikro}\nKamera gesperrt: ${s.kamera}\nAlarm: ${s.alarm}\n$extra"
        }
        fun knopf(t: String, braucht: Boolean = true, f: () -> Unit) = box.addView(Button(this).apply {
            text = t
            setOnClickListener { if (!braucht || s.owner) { f(); zeigen() } }
        })
        knopf("Nutzungszugriff erlauben", false) { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        knopf("Mikrofon an/aus") { s.mikro = !s.mikro; s.anwenden(false) }
        knopf("Kamera an/aus") { s.kamera = !s.kamera; s.anwenden(false) }
        knopf("Jetzt scannen") { s.scannen { zeigen(it) } }
        knopf("Alarm testen") { s.alarmAusloesen() }
        knopf("Entsperren") { s.entsperren() }
        knopf("Device Owner entfernen") { s.entfernen() }
        setContentView(ScrollView(this).apply { addView(box) })
        zeigen()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        SafetyNet.getClient(this).enableVerifyApps()
        if (s.owner) startForegroundService(Intent(this, Waechter::class.java))
    }
}
