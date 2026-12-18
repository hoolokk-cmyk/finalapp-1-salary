package hk.salarysafe.counter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.CalendarContract
import android.util.Xml
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingExportBytes: ByteArray? = null
    private var pendingExportLabel: String = "備份檔"
    private var pendingImportGroup: String = "salary"
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val createFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        val bytes = pendingExportBytes
        if (uri != null && bytes != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                }
                Toast.makeText(this, "已儲存 $pendingExportLabel", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "儲存失敗: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        pendingExportBytes = null
    }

    private val requestCalendarPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            fetchLeaveEventsAsync()
        } else {
            runOnUiThread {
                Toast.makeText(this, "需要日曆讀取權限先可以同步 AL / CL", Toast.LENGTH_SHORT).show()
                webView.evaluateJavascript(
                    "window.onNativeLeaveCalendarLoaded && window.onNativeLeaveCalendarLoaded('denied', '[]');",
                    null
                )
            }
        }
    }

    private fun fetchLeaveEventsAsync() {
        ioExecutor.execute {
            try {
                val results = JSONArray()
                val tokenRegex = Regex("(?<![A-Za-z])(AL|CL)(?![A-Za-z])", RegexOption.IGNORE_CASE)
                val halfDayRegex = Regex("(?<![A-Za-z])(AM|PM)(?![A-Za-z])|0\\.5|半日", RegexOption.IGNORE_CASE)

                val utcFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val localFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

                val projection = arrayOf(
                    CalendarContract.Events._ID,
                    CalendarContract.Events.TITLE,
                    CalendarContract.Events.DTSTART,
                    CalendarContract.Events.DTEND,
                    CalendarContract.Events.ALL_DAY
                )
                val selection = "${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events.DTSTART} IS NOT NULL"
                val sortOrder = "${CalendarContract.Events.DTSTART} DESC"

                val seenKeys = mutableSetOf<String>()

                contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    projection,
                    selection,
                    null,
                    sortOrder
                )?.use { cursor ->
                    val idxId = cursor.getColumnIndex(CalendarContract.Events._ID)
                    val idxTitle = cursor.getColumnIndex(CalendarContract.Events.TITLE)
                    val idxStart = cursor.getColumnIndex(CalendarContract.Events.DTSTART)
                    val idxEnd = cursor.getColumnIndex(CalendarContract.Events.DTEND)
                    val idxAllDay = cursor.getColumnIndex(CalendarContract.Events.ALL_DAY)

                    while (cursor.moveToNext()) {
                        val title = (if (idxTitle >= 0) cursor.getString(idxTitle) else null)?.trim() ?: continue
                        val match = tokenRegex.find(title) ?: continue
                        val leaveType = match.groupValues[1].uppercase(Locale.US)

                        val dtStart = if (idxStart >= 0 && !cursor.isNull(idxStart)) cursor.getLong(idxStart) else continue
                        val dtEndRaw = if (idxEnd >= 0 && !cursor.isNull(idxEnd)) cursor.getLong(idxEnd) else dtStart
                        val allDay = (if (idxAllDay >= 0 && !cursor.isNull(idxAllDay)) cursor.getInt(idxAllDay) else 0) == 1
                        val evId = if (idxId >= 0 && !cursor.isNull(idxId)) cursor.getLong(idxId).toString() else ""

                        val startDateStr: String
                        val endDateStr: String
                        val dayCount: Double

                        if (allDay) {
                            val calStart = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                                timeInMillis = dtStart
                                set(Calendar.HOUR_OF_DAY, 0)
                                set(Calendar.MINUTE, 0)
                                set(Calendar.SECOND, 0)
                                set(Calendar.MILLISECOND, 0)
                            }
                            // All-day DTEND is exclusive midnight UTC
                            val calEnd = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                                timeInMillis = if (dtEndRaw > dtStart) dtEndRaw - 1L else dtStart
                                set(Calendar.HOUR_OF_DAY, 0)
                                set(Calendar.MINUTE, 0)
                                set(Calendar.SECOND, 0)
                                set(Calendar.MILLISECOND, 0)
                            }
                            if (calEnd.before(calStart)) calEnd.timeInMillis = calStart.timeInMillis
                            startDateStr = utcFmt.format(calStart.time)
                            endDateStr = utcFmt.format(calEnd.time)
                            val diffDays = Math.round((calEnd.timeInMillis - calStart.timeInMillis) / 86400000.0).toInt() + 1
                            dayCount = if (diffDays == 1 && halfDayRegex.containsMatchIn(title)) 0.5 else diffDays.coerceAtLeast(1).toDouble()
                        } else {
                            val calStart = Calendar.getInstance().apply {
                                timeInMillis = dtStart
                                set(Calendar.HOUR_OF_DAY, 0)
                                set(Calendar.MINUTE, 0)
                                set(Calendar.SECOND, 0)
                                set(Calendar.MILLISECOND, 0)
                            }
                            val endEffective = if (dtEndRaw > dtStart) dtEndRaw - 1L else dtStart
                            val calEnd = Calendar.getInstance().apply {
                                timeInMillis = endEffective
                                set(Calendar.HOUR_OF_DAY, 0)
                                set(Calendar.MINUTE, 0)
                                set(Calendar.SECOND, 0)
                                set(Calendar.MILLISECOND, 0)
                            }
                            if (calEnd.before(calStart)) calEnd.timeInMillis = calStart.timeInMillis
                            startDateStr = localFmt.format(calStart.time)
                            endDateStr = localFmt.format(calEnd.time)
                            val diffDays = Math.round((calEnd.timeInMillis - calStart.timeInMillis) / 86400000.0).toInt() + 1
                            dayCount = if (diffDays == 1 && halfDayRegex.containsMatchIn(title)) 0.5 else diffDays.coerceAtLeast(1).toDouble()
                        }

                        val dedupKey = "$startDateStr|$endDateStr|$leaveType|$title"
                        if (!seenKeys.add(dedupKey)) continue

                        results.put(JSONObject().apply {
                            put("id", "lv_${evId}_$startDateStr")
                            put("startDate", startDateStr)
                            put("endDate", endDateStr)
                            put("days", dayCount)
                            put("type", leaveType)
                            put("title", title)
                        })
                    }
                }

                val escaped = JSONObject.quote(results.toString())
                webView.post {
                    webView.evaluateJavascript(
                        "window.onNativeLeaveCalendarLoaded && window.onNativeLeaveCalendarLoaded('ok', $escaped);",
                        null
                    )
                }
            } catch (e: Exception) {
                val msg = JSONObject.quote(e.message ?: "讀取失敗")
                webView.post {
                    Toast.makeText(this, "讀取日曆失敗: ${e.message}", Toast.LENGTH_LONG).show()
                    webView.evaluateJavascript(
                        "window.onNativeLeaveCalendarLoaded && window.onNativeLeaveCalendarLoaded('error', $msg);",
                        null
                    )
                }
            }
        }
    }

    private val openFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                if (rawBytes.isEmpty()) return@registerForActivityResult

                val group = pendingImportGroup
                val isZipXlsx = rawBytes.size >= 4 &&
                    rawBytes[0] == 0x50.toByte() && rawBytes[1] == 0x4B.toByte()

                val payload: String = if (isZipXlsx) {
                    val sheetsJson = parseXlsxToSheetsJson(rawBytes)
                    JSONObject().apply {
                        put("format", "xlsx")
                        put("sheets", sheetsJson)
                    }.toString()
                } else {
                    var text = rawBytes.toString(Charsets.UTF_8)
                    if (text.startsWith("\uFEFF")) text = text.substring(1)
                    JSONObject().apply {
                        put("format", "text")
                        put("content", text)
                    }.toString()
                }

                val escapedGroup = JSONObject.quote(group)
                val escapedPayload = JSONObject.quote(payload)
                webView.post {
                    webView.evaluateJavascript(
                        "window.onNativeGroupFileImported && window.onNativeGroupFileImported($escapedGroup, $escapedPayload);",
                        null
                    )
                }
            } catch (e: Exception) {
                Toast.makeText(this, "讀取失敗: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#080C14")
        window.navigationBarColor = Color.parseColor("#080C14")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#080C14"))
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                textZoom = 100
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
            }

            addJavascriptInterface(AndroidBridge(this@MainActivity), "AndroidBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    return assetLoader.shouldInterceptRequest(url)
                }
            }
            webChromeClient = WebChromeClient()
        }

        setContentView(webView)
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(window.handleAndroidBack ? window.handleAndroidBack() : 'exit')"
                ) { result ->
                    if (result == null || result.contains("exit")) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    /* =========================================================================
       ZERO-DEPENDENCY OOXML (.xlsx) GENERATOR & PARSER FOR ANDROID
       ========================================================================= */
    private fun xmlEscape(s: String): String {
        return s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun colLetter(idxZeroBased: Int): String {
        var n = idxZeroBased + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.insert(0, ('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.toString()
    }

    private fun buildSheetXml(rowsJson: JSONArray): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        for (r in 0 until rowsJson.length()) {
            val rowArr = rowsJson.optJSONArray(r) ?: continue
            val rowNum = r + 1
            sb.append("""<row r="$rowNum">""")
            for (c in 0 until rowArr.length()) {
                val cellRef = "${colLetter(c)}$rowNum"
                val rawVal = rowArr.opt(c)
                if (rawVal == null || rawVal == JSONObject.NULL) continue
                val strVal = rawVal.toString()
                val numVal = if (r > 0 && strVal.matches(Regex("^-?\\d+(\\.\\d+)?$"))) strVal.toDoubleOrNull() else null
                if (numVal != null) {
                    sb.append("""<c r="$cellRef" t="n"><v>$strVal</v></c>""")
                } else {
                    sb.append("""<c r="$cellRef" t="inlineStr"><is><t>${xmlEscape(strVal)}</t></is></c>""")
                }
            }
            sb.append("</row>")
        }
        sb.append("</sheetData></worksheet>")
        return sb.toString()
    }

    private fun buildXlsxBytes(salaryRows: JSONArray, otRows: JSONArray, cardRows: JSONArray, bankRows: JSONArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun putEntry(name: String, xml: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            putEntry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/worksheets/sheet3.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/worksheets/sheet4.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>""")

            putEntry("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>""")

            putEntry("xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="Salary_糧單" sheetId="1" r:id="rId1"/>
    <sheet name="OT_紀錄" sheetId="2" r:id="rId2"/>
    <sheet name="Card_卡數" sheetId="3" r:id="rId3"/>
    <sheet name="Bank_銀行" sheetId="4" r:id="rId4"/>
  </sheets>
</workbook>""")

            putEntry("xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>
  <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet3.xml"/>
  <Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet4.xml"/>
</Relationships>""")

            putEntry("xl/worksheets/sheet1.xml", buildSheetXml(salaryRows))
            putEntry("xl/worksheets/sheet2.xml", buildSheetXml(otRows))
            putEntry("xl/worksheets/sheet3.xml", buildSheetXml(cardRows))
            putEntry("xl/worksheets/sheet4.xml", buildSheetXml(bankRows))
        }
        return baos.toByteArray()
    }

    private fun parseXlsxToSheetsJson(xlsxBytes: ByteArray): JSONObject {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(xlsxBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries[entry.name] = zis.readBytes()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val sharedStrings = mutableListOf<String>()
        entries["xl/sharedStrings.xml"]?.let { ssBytes ->
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(ssBytes), "UTF-8")
            var event = parser.eventType
            var inSi = false
            val currentSi = StringBuilder()
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    if (parser.name == "si") {
                        inSi = true
                        currentSi.setLength(0)
                    } else if (inSi && parser.name == "t") {
                        currentSi.append(parser.nextText())
                    }
                } else if (event == XmlPullParser.END_TAG && parser.name == "si") {
                    sharedStrings.add(currentSi.toString())
                    inSi = false
                }
                event = parser.next()
            }
        }

        val relMap = mutableMapOf<String, String>()
        entries["xl/_rels/workbook.xml.rels"]?.let { relBytes ->
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(relBytes), "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                    val id = parser.getAttributeValue(null, "Id") ?: ""
                    val target = parser.getAttributeValue(null, "Target") ?: ""
                    relMap[id] = if (target.startsWith("xl/")) target else "xl/$target"
                }
                event = parser.next()
            }
        }

        val sheetTargets = mutableListOf<Pair<String, String>>()
        entries["xl/workbook.xml"]?.let { wbBytes ->
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(wbBytes), "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                    val name = parser.getAttributeValue(null, "name") ?: "Sheet"
                    val rId = parser.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                        ?: parser.getAttributeValue(null, "r:id") ?: ""
                    val target = relMap[rId] ?: ""
                    if (target.isNotEmpty()) sheetTargets.add(name to target)
                }
                event = parser.next()
            }
        }

        fun colIndexFromRef(ref: String): Int {
            var col = 0
            for (ch in ref) {
                if (ch in 'A'..'Z') col = col * 26 + (ch - 'A' + 1)
                else if (ch in 'a'..'z') col = col * 26 + (ch - 'a' + 1)
                else break
            }
            return if (col > 0) col - 1 else 0
        }

        fun parseWorksheetXml(wsBytes: ByteArray): JSONArray {
            val resultRows = JSONArray()
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(wsBytes), "UTF-8")
            var event = parser.eventType
            var currentRowMap = mutableMapOf<Int, String>()
            var maxCol = -1
            var cellCol = 0
            var cellType = ""
            var inCell = false

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "row" -> {
                                currentRowMap = mutableMapOf()
                                maxCol = -1
                            }
                            "c" -> {
                                inCell = true
                                val ref = parser.getAttributeValue(null, "r") ?: ""
                                cellCol = if (ref.isNotEmpty()) colIndexFromRef(ref) else (maxCol + 1)
                                cellType = parser.getAttributeValue(null, "t") ?: ""
                            }
                            "v" -> if (inCell) {
                                val raw = parser.nextText()
                                val resolved = if (cellType == "s") {
                                    val idx = raw.toIntOrNull() ?: -1
                                    if (idx in sharedStrings.indices) sharedStrings[idx] else raw
                                } else raw
                                currentRowMap[cellCol] = resolved
                                if (cellCol > maxCol) maxCol = cellCol
                            }
                            "t" -> if (inCell && cellType == "inlineStr") {
                                val resolved = parser.nextText()
                                currentRowMap[cellCol] = (currentRowMap[cellCol] ?: "") + resolved
                                if (cellCol > maxCol) maxCol = cellCol
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (parser.name) {
                            "c" -> inCell = false
                            "row" -> {
                                if (maxCol >= 0) {
                                    val rowArr = JSONArray()
                                    for (i in 0..maxCol) rowArr.put(currentRowMap[i] ?: "")
                                    resultRows.put(rowArr)
                                }
                            }
                        }
                    }
                }
                event = parser.next()
            }
            return resultRows
        }

        val outObj = JSONObject()
        for ((name, path) in sheetTargets) {
            entries[path]?.let { bytes ->
                outObj.put(name, parseWorksheetXml(bytes))
            }
        }
        return outObj
    }

    inner class AndroidBridge(private val context: Context) {

        private val stateFile: File
            get() = File(context.filesDir, "salary_safe_state_v1.json")

        @JavascriptInterface
        fun saveState(json: String) {
            try {
                val tmp = File(context.filesDir, "salary_safe_state_v1.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(stateFile)) {
                    stateFile.writeText(json, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun loadState(): String {
            return try {
                if (stateFile.exists()) stateFile.readText(Charsets.UTF_8) else ""
            } catch (_: Exception) {
                ""
            }
        }

        /**
         * Native Android Clipboard Copy & Read:
         * Bypasses Samsung Keyboard's 4,000-character clipboard tray truncation completely!
         */
        @JavascriptInterface
        fun copyToClipboard(text: String): Boolean {
            return try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("SalarySafeBackup", text)
                cm.setPrimaryClip(clip)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun readFromClipboard(): String {
            return try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(context)?.toString() ?: ""
                } else {
                    ""
                }
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun vibrate(mode: String) {
            try {
                val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                if (!vibrator.hasVibrator()) return
                if (mode == "reject") {
                    vibrator.vibrate(
                        VibrationEffect.createWaveform(longArrayOf(0, 95, 65, 175), -1)
                    )
                } else {
                    vibrator.vibrate(
                        VibrationEffect.createOneShot(22, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun exportTextFile(textContent: String, suggestedName: String) {
            pendingExportBytes = textContent.toByteArray(Charsets.UTF_8)
            pendingExportLabel = suggestedName
            runOnUiThread {
                createFileLauncher.launch(suggestedName.ifBlank { "backup.json" })
            }
        }

        @JavascriptInterface
        fun exportCsvGroup(csvTextWithBom: String, suggestedName: String) {
            pendingExportBytes = csvTextWithBom.toByteArray(Charsets.UTF_8)
            pendingExportLabel = suggestedName
            runOnUiThread {
                createFileLauncher.launch(suggestedName.ifBlank { "export.csv" })
            }
        }

        @JavascriptInterface
        fun exportExcelXlsx(sheetsPayloadJson: String, suggestedName: String) {
            try {
                val obj = JSONObject(sheetsPayloadJson)
                val sal = obj.optJSONArray("salary") ?: JSONArray()
                val ot = obj.optJSONArray("ot") ?: JSONArray()
                val card = obj.optJSONArray("card") ?: JSONArray()
                val bank = obj.optJSONArray("bank") ?: JSONArray()
                pendingExportBytes = buildXlsxBytes(sal, ot, card, bank)
                pendingExportLabel = suggestedName
                runOnUiThread {
                    createFileLauncher.launch(suggestedName.ifBlank { "SalarySafe.xlsx" })
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(context, "匯出失敗: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun requestImportGroup(groupKey: String) {
            pendingImportGroup = groupKey
            runOnUiThread {
                openFileLauncher.launch(arrayOf("*/*"))
            }
        }

        @JavascriptInterface
        fun readLeaveCalendar() {
            runOnUiThread {
                val granted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.READ_CALENDAR
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    fetchLeaveEventsAsync()
                } else {
                    requestCalendarPermLauncher.launch(Manifest.permission.READ_CALENDAR)
                }
            }
        }

        @JavascriptInterface
        fun fetchHkHolidays() {
            ioExecutor.execute {
                try {
                    val conn = (URL("https://www.1823.gov.hk/common/ical/tc.json").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 7000
                        readTimeout = 7000
                        requestMethod = "GET"
                    }
                    if (conn.responseCode == 200) {
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val escaped = JSONObject.quote(body)
                        webView.post {
                            webView.evaluateJavascript("window.onNativeHkHolidays && window.onNativeHkHolidays($escaped);", null)
                        }
                    }
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }
}