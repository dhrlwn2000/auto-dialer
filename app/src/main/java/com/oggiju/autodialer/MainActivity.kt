package com.oggiju.autodialer

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 메인 화면: 번호 목록 입력, 발신 설정, 기본 전화 앱/권한 설정, 진행 상황.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQUEST_PERMISSIONS = 100
        private const val REQUEST_ROLE = 101
    }

    private lateinit var tvRole: TextView
    private lateinit var tvPermissions: TextView
    private lateinit var etInput: EditText
    private lateinit var etTimeout: EditText
    private lateinit var etWait: EditText
    private lateinit var swMute: SwitchCompat
    private lateinit var btnRole: Button
    private lateinit var btnPermissions: Button
    private lateinit var btnSaveList: Button
    private lateinit var btnLoadSheet: Button
    private lateinit var btnClearList: Button
    private lateinit var btnStart: Button
    private lateinit var btnPause: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvProgress: TextView
    private lateinit var containerResults: LinearLayout

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        AutoDialManager.init(this)
        Notifications.ensureChannels(this)

        tvRole = findViewById(R.id.tvRole)
        tvPermissions = findViewById(R.id.tvPermissions)
        etInput = findViewById(R.id.etInput)
        etTimeout = findViewById(R.id.etTimeout)
        etWait = findViewById(R.id.etWait)
        swMute = findViewById(R.id.swMute)
        btnRole = findViewById(R.id.btnRole)
        btnPermissions = findViewById(R.id.btnPermissions)
        btnSaveList = findViewById(R.id.btnSaveList)
        btnLoadSheet = findViewById(R.id.btnLoadSheet)
        btnClearList = findViewById(R.id.btnClearList)
        btnStart = findViewById(R.id.btnStart)
        btnPause = findViewById(R.id.btnPause)
        btnStop = findViewById(R.id.btnStop)
        tvStatus = findViewById(R.id.tvStatus)
        tvProgress = findViewById(R.id.tvProgress)
        containerResults = findViewById(R.id.containerResults)

        etInput.setText(AutoDialManager.inputText)
        etTimeout.setText(AutoDialManager.timeoutSeconds.toString())
        etWait.setText(AutoDialManager.waitSeconds.toString())
        swMute.isChecked = AutoDialManager.muteBeforeAnswer

        btnRole.setOnClickListener { requestDialerRole() }
        btnPermissions.setOnClickListener { requestMissingPermissions() }
        btnSaveList.setOnClickListener { saveListFromInput(showToast = true) }
        btnLoadSheet.setOnClickListener { showSheetDialog() }
        btnClearList.setOnClickListener {
            etInput.setText("")
            AutoDialManager.clearTargets()
            AutoDialManager.inputText = ""
            tvStatus.text = "목록을 비웠습니다"
        }
        btnStart.setOnClickListener { startAutoDial() }
        btnPause.setOnClickListener {
            if (AutoDialManager.paused) resumeQueue() else pauseQueue()
        }
        btnStop.setOnClickListener { stopQueue() }

        handleIntent(intent)
        refresh()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        AutoDialManager.addListener(stateListener)
        refresh()
    }

    override fun onStop() {
        AutoDialManager.removeListener(stateListener)
        AutoDialManager.inputText = etInput.text.toString()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        AutoDialManager.removeListener(stateListener)
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_ROLE) {
            refresh()
            if (hasDialerRole()) {
                toast("기본 전화 앱으로 설정되었습니다")
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) refresh()
    }

    // ---- 전화 걸기 화면에서 넘어온 번호 처리 ----
    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (!"tel".equals(data.scheme, ignoreCase = true)) return
        val raw = data.schemeSpecificPart?.substringBefore(';') ?: return
        val number = PhoneNumbers.normalize(raw) ?: return
        etInput.setText(number)
        tvStatus.text = "번호가 입력되었습니다. [자동 발신 시작]을 누르면 바로 겁니다."
    }

    // ---- 목록 ----
    private fun saveListFromInput(showToast: Boolean): List<CallTarget> {
        val text = etInput.text.toString()
        val parsed = PhoneNumbers.parseList(text)
        AutoDialManager.setTargets(parsed)
        AutoDialManager.inputText = text
        if (showToast) {
            if (parsed.isEmpty()) {
                toast("전화번호를 찾지 못했습니다. 한 줄에 '이름 전화번호' 또는 '전화번호'로 입력하세요.")
            } else {
                toast("${parsed.size}건을 목록에 저장했습니다")
            }
        }
        refresh()
        return parsed
    }

    private fun startAutoDial() {
        if (!hasDialerRole()) {
            AlertDialog.Builder(this)
                .setTitle("기본 전화 앱 설정이 필요합니다")
                .setMessage(
                    "자동 발신과 통화 화면을 제어하려면 이 앱을 기본 전화 앱으로 설정해야 합니다.\n\n" +
                        "지금 설정 화면으로 이동할까요?"
                )
                .setPositiveButton("설정하러 가기") { _, _ -> requestDialerRole() }
                .setNegativeButton("취소", null)
                .show()
            return
        }
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("권한을 허용해 주세요")
                .setMessage("전화 걸기와 통화 상태 확인, 알림 표시 권한이 필요합니다.")
                .setPositiveButton("권한 허용") { _, _ ->
                    ActivityCompat.requestPermissions(
                        this,
                        missing.toTypedArray(),
                        REQUEST_PERMISSIONS
                    )
                }
                .setNegativeButton("취소", null)
                .show()
            return
        }

        val text = etInput.text.toString()
        val parsed = if (text.isNotBlank()) PhoneNumbers.parseList(text) else AutoDialManager.targets.toList()
        if (parsed.isEmpty()) {
            toast("먼저 번호 목록을 입력하세요")
            return
        }
        AutoDialManager.saveSettings(
            etTimeout.text.toString().toIntOrNull() ?: AutoDialManager.DEFAULT_TIMEOUT_SECONDS,
            etWait.text.toString().toIntOrNull() ?: AutoDialManager.DEFAULT_WAIT_SECONDS,
            swMute.isChecked
        )
        AutoDialManager.setTargets(parsed)
        AutoDialManager.inputText = text

        val serviceIntent = Intent(this, DialerForegroundService::class.java)
            .setAction(DialerForegroundService.ACTION_START)
        startForegroundService(serviceIntent)

        tvStatus.text = "${parsed.size}건 자동 발신을 시작했습니다"
        refresh()
    }

    private fun pauseQueue() {
        if (!AutoDialManager.running) return
        AutoDialManager.paused = true
        AutoDialManager.notifyChanged()
        startService(
            Intent(this, DialerForegroundService::class.java)
                .setAction(DialerForegroundService.ACTION_PAUSE)
        )
        tvStatus.text = "일시정지했습니다"
        refresh()
    }

    private fun resumeQueue() {
        if (!AutoDialManager.running) return
        AutoDialManager.paused = false
        AutoDialManager.notifyChanged()
        startService(
            Intent(this, DialerForegroundService::class.java)
                .setAction(DialerForegroundService.ACTION_RESUME)
        )
        tvStatus.text = "다시 진행합니다"
        refresh()
    }

    private fun stopQueue() {
        if (!AutoDialManager.running) return
        AutoDialManager.running = false
        AutoDialManager.paused = false
        AutoDialManager.endAttempt()
        AutoDialerInCallService.currentCall?.let { call -> runCatching { call.disconnect() } }
        startService(
            Intent(this, DialerForegroundService::class.java)
                .setAction(DialerForegroundService.ACTION_STOP)
        )
        AutoDialManager.notifyChanged()
        tvStatus.text = "자동 발신을 중지했습니다"
        refresh()
    }

    // ---- 기본 전화 앱 / 권한 ----
    private fun hasDialerRole(): Boolean {
        val roleManager = getSystemService(RoleManager::class.java) ?: return false
        return roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
    }

    private fun requestDialerRole() {
        val roleManager = getSystemService(RoleManager::class.java)
        if (roleManager == null || !roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
            toast("이 기기에서는 기본 전화 앱 설정을 지원하지 않습니다")
            return
        }
        if (roleManager.isRoleHeld(RoleManager.ROLE_DIALER)) {
            toast("이미 기본 전화 앱으로 설정되어 있습니다")
            return
        }
        startActivityForResult(
            roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER),
            REQUEST_ROLE
        )
    }

    private fun missingPermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.CALL_PHONE)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        return missing
    }

    private fun requestMissingPermissions() {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            toast("필요한 권한이 모두 허용되어 있습니다")
            return
        }
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_PERMISSIONS)
    }

    // ---- 구글 시트(Apps Script) 연동 ----
    private fun showSheetDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val editText = EditText(this).apply {
            hint = "https://script.google.com/macros/s/…/exec"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(AutoDialManager.appsScriptUrl)
            setSingleLine(false)
            maxLines = 3
        }
        container.addView(editText)
        val help = TextView(this).apply {
            text = "비워 두면 시트 연동을 사용하지 않습니다. 주소는 이 기기에만 저장됩니다."
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            setPadding(0, 12, 0, 0)
        }
        container.addView(help)

        AlertDialog.Builder(this)
            .setTitle("구글 시트 연동 (선택)")
            .setView(container)
            .setPositiveButton("저장") { _, _ ->
                AutoDialManager.appsScriptUrl = editText.text.toString().trim()
                toast("저장했습니다")
            }
            .setNeutralButton("지금 불러오기") { _, _ ->
                val url = editText.text.toString().trim()
                AutoDialManager.appsScriptUrl = url
                loadFromSheet(url)
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun loadFromSheet(url: String) {
        if (url.isBlank()) {
            toast("먼저 웹앱 URL을 입력하세요")
            return
        }
        tvStatus.text = "시트에서 목록을 불러오는 중…"
        scope.launch {
            val result = SheetBridge.fetchTargets(url)
            if (result.error != null) {
                tvStatus.text = "불러오기 실패: ${result.error}"
            } else {
                val text = PhoneNumbers.toEditableText(result.targets)
                etInput.setText(text)
                AutoDialManager.setTargets(result.targets)
                AutoDialManager.inputText = text
                tvStatus.text = "시트에서 ${result.targets.size}건을 불러왔습니다"
                refresh()
            }
        }
    }

    // ---- 화면 갱신 ----
    private fun refresh() {
        val roleOk = hasDialerRole()
        tvRole.text = if (roleOk) {
            "기본 전화 앱: 설정됨 ✓"
        } else {
            "기본 전화 앱: 설정 필요 (자동 발신에 필수)"
        }
        tvRole.setTextColor(
            ContextCompat.getColor(
                this,
                if (roleOk) R.color.status_connected else R.color.status_missed
            )
        )

        val missing = missingPermissions()
        tvPermissions.text = if (missing.isEmpty()) {
            "권한: 모두 허용됨 ✓"
        } else {
            "권한: ${missing.size}개 필요"
        }
        tvPermissions.setTextColor(
            ContextCompat.getColor(
                this,
                if (missing.isEmpty()) R.color.status_connected else R.color.status_missed
            )
        )

        val running = AutoDialManager.running
        btnStart.isEnabled = !running
        btnPause.isEnabled = running
        btnStop.isEnabled = running
        btnPause.text = if (AutoDialManager.paused) "재개" else "일시정지"

        val total = AutoDialManager.targets.size
        if (total == 0) {
            tvProgress.text = "진행 상황 · 목록 없음"
        } else {
            val connected = AutoDialManager.countBy(CallStatus.CONNECTED)
            val missed = AutoDialManager.countBy(CallStatus.MISSED, CallStatus.FAILED)
            val done = connected + missed
            val stateText = when {
                AutoDialManager.paused -> "일시정지"
                running -> "진행 중"
                else -> "대기"
            }
            tvProgress.text = "진행 상황 · $stateText · $done/$total 처리 (연결 $connected / 부재 $missed)"
        }

        buildResultRows()
    }

    private fun buildResultRows() {
        containerResults.removeAllViews()
        val targets = AutoDialManager.targets
        if (targets.isEmpty()) return

        targets.forEachIndexed { index, target ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 10, 0, 10)
            }

            val nameView = TextView(this).apply {
                text = buildString {
                    append(index + 1)
                    append(". ")
                    append(target.displayName)
                    if (target.name.isNotBlank()) {
                        append("  ")
                        append(target.number)
                    }
                }
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val statusView = TextView(this).apply {
                text = statusLabel(target.status)
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, statusColor(target.status)))
                gravity = Gravity.END
            }

            row.addView(nameView)
            row.addView(statusView)
            containerResults.addView(row)
        }
    }

    private fun statusLabel(status: CallStatus): String = when (status) {
        CallStatus.WAITING -> "대기"
        CallStatus.DIALING -> "발신중"
        CallStatus.ACTIVE -> "연결중"
        CallStatus.CONNECTED -> "연결됨"
        CallStatus.MISSED -> "부재"
        CallStatus.FAILED -> "실패"
    }

    private fun statusColor(status: CallStatus): Int = when (status) {
        CallStatus.WAITING -> R.color.status_waiting
        CallStatus.DIALING -> R.color.status_dialing
        CallStatus.ACTIVE -> R.color.status_active
        CallStatus.CONNECTED -> R.color.status_connected
        CallStatus.MISSED -> R.color.status_missed
        CallStatus.FAILED -> R.color.status_failed
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
