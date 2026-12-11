package com.bgblocker.app

import android.Manifest
import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var switchMaster: MaterialSwitch
    private lateinit var tvStatus: TextView
    private lateinit var btnUsagePerm: MaterialButton
    private lateinit var btnFastDns: MaterialButton
    private lateinit var cbShowSystem: CheckBox
    private lateinit var etSearch: EditText
    private lateinit var rvApps: RecyclerView

    private lateinit var adapter: AppAdapter
    private val loader = Executors.newSingleThreadExecutor()
    private var ignoreMasterCallback = false

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startFirewallService()
        } else {
            syncMasterUi(false)
            Toast.makeText(this, "VPN permission is required to block background data", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed regardless; notification keeps service visible on Android 13+
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncMasterUi(Prefs.isEnabled(this@MainActivity))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        switchMaster = findViewById(R.id.switchMaster)
        tvStatus = findViewById(R.id.tvStatus)
        btnUsagePerm = findViewById(R.id.btnUsagePerm)
        btnFastDns = findViewById(R.id.btnFastDns)
        cbShowSystem = findViewById(R.id.cbShowSystem)
        etSearch = findViewById(R.id.etSearch)
        rvApps = findViewById(R.id.rvApps)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        adapter = AppAdapter { item, allowed ->
            Prefs.setAllowedInBg(this, item.packageName, allowed)
            updateStatusText()
            if (Prefs.isEnabled(this)) {
                val refresh = Intent(this, FirewallVpnService::class.java).apply {
                    action = FirewallVpnService.ACTION_REFRESH
                }
                startService(refresh)
            }
        }

        rvApps.layoutManager = LinearLayoutManager(this)
        rvApps.adapter = adapter

        cbShowSystem.isChecked = Prefs.isIncludeSystem(this)
        cbShowSystem.setOnCheckedChangeListener { _, checked ->
            Prefs.setIncludeSystem(this, checked)
            loadInstalledApps()
            if (Prefs.isEnabled(this)) {
                startService(Intent(this, FirewallVpnService::class.java).setAction(FirewallVpnService.ACTION_REFRESH))
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.applyFilter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnUsagePerm.setOnClickListener {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }

        btnFastDns.setOnClickListener {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("Private DNS", "one.one.one.one"))
            Toast.makeText(this, "Copied one.one.one.one — paste in Private DNS", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        switchMaster.setOnCheckedChangeListener { _, isChecked ->
            if (ignoreMasterCallback) return@setOnCheckedChangeListener
            if (isChecked) {
                if (!hasUsageAccess()) {
                    syncMasterUi(false)
                    Toast.makeText(this, "Grant Usage Access first so your open app gets internet", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    return@setOnCheckedChangeListener
                }
                requestBatteryExemptionIfNeeded()
                val prep = VpnService.prepare(this)
                if (prep != null) {
                    vpnConsentLauncher.launch(prep)
                } else {
                    startFirewallService()
                }
            } else {
                val stopIntent = Intent(this, FirewallVpnService::class.java).apply {
                    action = FirewallVpnService.ACTION_STOP
                }
                startService(stopIntent)
                syncMasterUi(false)
            }
        }

        loadInstalledApps()
    }

    override fun onResume() {
        super.onResume()
        btnUsagePerm.visibility = if (hasUsageAccess()) View.GONE else View.VISIBLE
        syncMasterUi(Prefs.isEnabled(this))
        ContextCompat.registerReceiver(
            this,
            stateReceiver,
            IntentFilter(FirewallVpnService.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
    }

    private fun startFirewallService() {
        val intent = Intent(this, FirewallVpnService::class.java).apply {
            action = FirewallVpnService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        syncMasterUi(true)
    }

    private fun syncMasterUi(enabled: Boolean) {
        ignoreMasterCallback = true
        switchMaster.isChecked = enabled
        ignoreMasterCallback = false
        updateStatusText()
    }

    private fun updateStatusText() {
        val allowedCount = Prefs.getAllowedBgApps(this).size
        tvStatus.text = if (Prefs.isEnabled(this)) {
            Prefs.getLastStatus(this) ?: "ON • Only active app + $allowedCount allowed in BG"
        } else {
            "OFF • $allowedCount apps set to allow in BG"
        }
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun requestBatteryExemptionIfNeeded() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
            }
        }
    }

    private fun loadInstalledApps() {
        val includeSystem = Prefs.isIncludeSystem(this)
        val allowedSet = Prefs.getAllowedBgApps(this)

        loader.execute {
            val pm = packageManager
            val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            val list = ArrayList<AppItem>()

            for (info in installed) {
                val pkg = info.packageName
                if (pkg == packageName) continue

                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val isLaunchable = pm.getLaunchIntentForPackage(pkg) != null

                if (!includeSystem && isSystem && !isUpdatedSystem && !isLaunchable) {
                    continue
                }

                val label = pm.getApplicationLabel(info).toString()
                val icon = pm.getApplicationIcon(info)
                list.add(AppItem(label, pkg, icon, allowedSet.contains(pkg)))
            }

            // Show allowed-in-BG apps first, then alphabetical
            list.sortWith(compareByDescending<AppItem> { it.allowedInBg }.thenBy { it.name.lowercase() })

            runOnUiThread {
                adapter.submitList(list)
                updateStatusText()
            }
        }
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }
}
