package ir.mycon.capture

import android.graphics.Color
import android.opengl.Matrix
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.ar.core.Camera
import com.google.ar.core.TrackingState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.pow

/** QR-local WBS annotation. A stale solve must never remain pinned to a screen pixel. */
class FieldOverlay(private val host: AppCompatActivity, private val directory: () -> File?) {
    private data class Task(val key: List<String>, val wbs: String, val title: String, val plan: Double)
    private data class Fix(val task: Task, val xyz: FloatArray, val time: Long, val count: Int)
    private val prefs = host.getSharedPreferences("field-v1", 0)
    private val sample = """[{"project":"P1","crs":"LOCAL","floor":"1","anchor":"WP01","wbs":"A01","title":"دیوار","plan":40}]"""
    private fun parse(s: String): Map<List<String>,Task> {
        val a = JSONArray(s)
        require(a.length() <= 500 && s.length < 100000)
        val out = mutableMapOf<List<String>,Task>()
        for (i in 0 until a.length()) {
            val r = a.getJSONObject(i)
            val k = listOf("project","crs","floor","anchor").map { r.getString(it).trim() }
            val t = Task(k,r.getString("wbs").trim(),r.getString("title").trim(),r.getDouble("plan"))
            require(k[0].isNotBlank() && k[1].isNotBlank() && k[3].isNotBlank() &&
                t.wbs.isNotBlank() && t.title.isNotBlank() && t.plan in 0.0..100.0 && !out.containsKey(k))
            out[k] = t
        }
        return out
    }
    @Volatile private var tasks = parse(prefs.getString("plan","[]") ?: "[]")
    @Volatile private var fix: Fix? = null
    private var displayed: Fix? = null
    private var lastDraw = 0L
    val tag = TextView(host).apply {
        visibility = View.GONE
        setTextColor(Color.WHITE)
        setBackgroundColor(0xe5114855.toInt())
        setPadding(22,14,22,14)
        textSize = 14f
        maxWidth = (host.resources.displayMetrics.widthPixels * .76f).toInt()
        setOnClickListener { displayed?.let { record(it) } }
    }
    private fun notifyUser(s: String) = Toast.makeText(host,s,Toast.LENGTH_LONG).show()
    fun configure() {
        if (directory() != null) { notifyUser("ابتدا ضبط را تمام کنید"); return }
        val edit = EditText(host).apply {
            hint = sample
            setText(prefs.getString("plan",""))
            maxLines = 8
        }
        AlertDialog.Builder(host).setTitle("برنامهٔ کارگاه و محل QR")
            .setMessage("فهرست JSON را وارد کنید. برای حذف همه، [] بگذارید.\n"+sample)
            .setView(edit).setNegativeButton("بستن",null).setPositiveButton("ذخیره") { _,_ ->
                val s = edit.text.toString()
                runCatching {
                    tasks = parse(s)
                    fix = null
                    prefs.edit().putString("plan",s).apply()
                }.onSuccess { notifyUser("تعداد محل‌های ثبت‌شده  ${tasks.size}") }
                    .onFailure { notifyUser("برنامه نامعتبر است یا محل تکراری دارد") }
            }.show()
    }
    fun reset() { fix = null }
    @Synchronized fun observe(p: AnchorPayload, e: QrPoseEstimate?) {
        val task = tasks[listOf(p.project,p.crs,p.floor,p.anchor)]
        if (task == null || e == null || e.reprojectionErrorPx !in 0.0..2.0) { reset(); return }
        val now = SystemClock.elapsedRealtime()
        val x = e.worldPose.translation
        if (!x.all { it.isFinite() }) { reset(); return }
        val prev = fix
        val stable = prev != null && prev.task == task && now-prev.time <= 1800 &&
            (0..2).sumOf { (x[it]-prev.xyz[it]).toDouble().pow(2) } <= 0.05*0.05
        fix = Fix(task,x,now,if (stable) (prev?.count ?: 0)+1 else 1)
    }
    fun draw(camera: Camera, w: Int, h: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now-lastDraw < 80) return
        lastDraw = now
        if (camera.trackingState != TrackingState.TRACKING) reset()
        val f = fix
        if (f == null || f.count < 3 || now-f.time > 1800) { hide(); return }
        val v = FloatArray(16)
        val p = FloatArray(16)
        val pv = FloatArray(16)
        val q = FloatArray(4)
        camera.getViewMatrix(v,0)
        camera.getProjectionMatrix(p,0,.05f,100f)
        Matrix.multiplyMM(pv,0,p,0,v,0)
        Matrix.multiplyMV(q,0,pv,0,f.xyz+1f,0)
        if (q[3] <= .05f || (0..2).any { q[it]/q[3] !in -1f..1f }) { hide(); return }
        tag.post {
            if (fix?.task != f.task) return@post
            displayed = f
            tag.text = "${f.task.key[3]} • ${f.task.wbs}  ${f.task.title}\nبرنامه ${f.task.plan}٪  ·  ثبت مشاهده"
            tag.visibility = View.VISIBLE
            tag.x = ((1+q[0]/q[3])*w/2-tag.width/2).coerceIn(0f,(w-tag.width).coerceAtLeast(0).toFloat())
            tag.y = ((1-q[1]/q[3])*h/2-tag.height).coerceIn(0f,(h-tag.height).coerceAtLeast(0).toFloat())
        }
    }
    private fun hide() { tag.post { tag.visibility = View.GONE; displayed = null } }
    private fun record(f: Fix) {
        val dest = directory()
        if (dest == null || SystemClock.elapsedRealtime()-f.time > 1800 || fix?.task != f.task) {
            notifyUser("هنگام ضبط، QR را در کادر نگه دارید"); return
        }
        val input = EditText(host).apply { hint = "درصد مشاهده‌شده از ۰ تا ۱۰۰" }
        AlertDialog.Builder(host).setTitle(f.task.title).setView(input)
            .setNegativeButton("انصراف",null).setPositiveButton("ثبت برای بازبینی") { _,_ ->
                val n = input.text.toString().trim().replace('٫','.').map { it.digitToIntOrNull()?.toString() ?: it.toString() }.joinToString("").toDoubleOrNull()
                if (directory() != dest || n == null || n !in 0.0..100.0) {
                    notifyUser("ضبط پایان یافته یا عدد نامعتبر است"); return@setPositiveButton
                }
                val t = f.task
                val row = JSONObject().put("project",t.key[0]).put("crs",t.key[1]).put("floor",t.key[2])
                    .put("anchor",t.key[3]).put("wbs",t.wbs).put("title",t.title).put("planned_pct",t.plan)
                    .put("observed_pct",n).put("variance_pp",n-t.plan).put("status","manual_review_only")
                    .put("fix_elapsed_ms",f.time).put("saved_utc_ms",System.currentTimeMillis())
                runCatching { File(dest,"field_review.jsonl").appendText(row.toString()+"\n") }
                    .onSuccess { notifyUser(String.format(java.util.Locale.US,"اختلاف با برنامه  %+.1f",n-t.plan)) }
                    .onFailure { notifyUser("خطای ذخیرهٔ مشاهده") }
            }.show()
    }
}
