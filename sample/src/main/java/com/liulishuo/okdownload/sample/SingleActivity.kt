package com.liulishuo.okdownload.sample

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.liulishuo.okdownload.DownloadTask
import com.liulishuo.okdownload.SpeedCalculator
import com.liulishuo.okdownload.StatusUtil
import com.liulishuo.okdownload.core.Util
import com.liulishuo.okdownload.core.cause.EndCause
import com.liulishuo.okdownload.kotlin.enqueue4WithSpeed
import com.liulishuo.okdownload.kotlin.spChannel
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

class SingleActivity : AppCompatActivity() {

    private var task: DownloadTask? = null
    private var targetApkFile: File? = null

    private lateinit var statusTv: TextView
    private lateinit var percentTv: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var actionView: View
    private lateinit var actionTv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_single)

        // 绑定全新 AndroidX 视图组件
        statusTv = findViewById(R.id.statusTv)
        percentTv = findViewById(R.id.percentTv)
        progressBar = findViewById(R.id.progressBar)
        actionView = findViewById(R.id.actionView)
        actionTv = findViewById(R.id.actionTv)
        initSingleDownload()
    }

    private fun initSingleDownload() {
        initTask()
        initStatus()
        initAction()
    }

    private fun initTask() {
        val filename = "update_release.apk"
        // 目标更新包 URL
        val url = "https://cdn.llscdn.com/yy/files/xs8qmxn8-lls-LLS-5.8-800-20171207-111607.apk"

        // 升级包建议存放在沙盒内部 Download 目录中，防止 Android 10+ 存储分区权限崩溃
        val parentFile = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!
        targetApkFile = File(parentFile, filename)

        task = DownloadTask.Builder(url, parentFile)
            .setFilename(filename)
            .setMinIntervalMillisCallbackProcess(60) // 提升流刷新频率契合动画
            .setConnectionCount(3)                   // 核心：强制划分成 3 个线程分片并行下载
            .setPassIfAlreadyCompleted(true)         // 若本地已有完整包则直接跳过下载
            .build()
    }

    private fun initStatus() = task?.let {
        val status = StatusUtil.getStatus(it)
        if (status == StatusUtil.Status.COMPLETED) {
            progressBar.progress = 100
            percentTv.text = "100%"
            statusTv.text = "更新包已备妥"
            actionTv.text = "立即安装"
        } else {
            StatusUtil.getCurrentInfo(it)?.let { info ->
                val progress = if (info.totalLength > 0) (info.totalOffset * 100 / info.totalLength).toInt() else 0
                progressBar.progress = progress
                percentTv.text = "$progress%"
                statusTv.text = "断点续传就绪"
                actionTv.text = "继续下载"
            }
        }
    }

    private fun initAction() {
        actionView.setOnClickListener {
            task?.let {
                if (it.tag != null) {
                    // 正在运行状态 -> 触发暂停挂起
                    it.cancel()
                } else {
                    val status = StatusUtil.getStatus(it)
                    if (status == StatusUtil.Status.COMPLETED) {
                        // 完工直接推入安装器
                        checkAndInstallApk(this, targetApkFile)
                    } else {
                        // 【修改】为了给通知栏展示进度提供保障，在启动/继续下载前先校验通知权限
                        checkAndRequestNotificationPermission()
                    }
                }
            }
        }
    }

    // 【新增】权限校验通过后，抽离出来的真正执行启动下载的业务逻辑
    private fun proceedToStartTask() {
        actionTv.text = "暂停"
        startTask()
        task?.tag = "mark-task-started"
    }

    // 【新增】适配 Android 8 到 Android 16 的通知权限核心检查与请求拦截器
    private fun checkAndRequestNotificationPermission() {
        // 1. 针对 Android 13 (API 33) 到未来的 Android 16+ 运行时动态通知权限拦截
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when {
                // 已有权限，直接执行
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED -> {
                    proceedToStartTask()
                }
                // 用户曾经拒绝过一次，展示 Rational 解释后再次弹窗
                ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS) -> {
                    Toast.makeText(this, "需要通知权限来展示下载进度，请在接下来的弹窗中允许", Toast.LENGTH_LONG).show()
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        NOTIFICATION_PERMISSION_CODE
                    )
                }
                // 首次申请、或者用户彻底勾选拒绝，直接引导进入系统设置页面
                else -> {
                    Toast.makeText(this, "请在设置中开启通知权限以查看进度", Toast.LENGTH_SHORT).show()
                    navigateToNotificationSettings()
                }
            }
        } else {
            // 2. 针对 Android 8.0 到 Android 12 的老版本检测（虽然是安装时授权，但用户可能手动在设置中关闭了全局通知）
            if (!androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()) {
                Toast.makeText(this, "检测到应用通知已被关闭，请在设置中开启", Toast.LENGTH_SHORT).show()
                navigateToNotificationSettings()
            } else {
                proceedToStartTask()
            }
        }
    }

    // 【新增】全版本兼容：一键直达当前应用最深层通知设置开关的路由跳转方法
    private fun navigateToNotificationSettings() {
        try {
            val intent = Intent()
            when {
                // Android 8.0 及以上系统的专属精准通知详情跳转
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                    intent.action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                    intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
                // Android 5.0 - 7.1 系统的旧版通知设置跳转
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP -> {
                    intent.action = "android.settings.APP_NOTIFICATION_SETTINGS"
                    intent.putExtra("app_package", packageName)
                    intent.putExtra("app_uid", applicationInfo.uid)
                }
                // 低于 5.0 系统的应用详情页兜底
                else -> {
                    intent.action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                    intent.data = Uri.fromParts("package", packageName, null)
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            // 定制 ROM 兼容性崩溃安全兜底：直接跳转到应用基础详情页
            val backupIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(backupIntent)
        }
    }

    // 【新增】处理 Android 13+ 原生弹窗的用户点击授权结果
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_PERMISSION_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // 用户点击了“允许”
                proceedToStartTask()
            } else {
                // 用户点击了“拒绝”，引导跳转设置页
                Toast.makeText(this, "未获得通知权限，无法在状态栏为您展示进度，请手动开启", Toast.LENGTH_SHORT).show()
                navigateToNotificationSettings()
            }
        }
    }

    private fun startTask() {
        var totalLength: Long = 0
        var readableTotalLength: String? = null

        task?.enqueue4WithSpeed(
            onTaskStart = { statusTv.text = "准备连接升级服务器..." },
            onInfoReadyWithSpeed = { _, info, fromBreakpoint, _ ->
                totalLength = info.totalLength
                readableTotalLength = Util.humanReadableBytes(totalLength, true)
                statusTv.text = if (fromBreakpoint) "检测到历史记录，正在断点续传..." else "开始构建全新分片下载..."
            },
            onConnectStart = { _, blockIndex, _ ->
                statusTv.text = "分片管道子线程 [$blockIndex] 已连接"
            }
        ) { task, cause, realCause, taskSpeed ->
            task.tag = null

            when (cause) {
                EndCause.COMPLETED -> {
                    progressBar.progress = 100
                    percentTv.text = "100%"
                    statusTv.text = "升级包下载成功"
                    actionTv.text = "立即安装"

                    // 核心逻辑：文件就绪，无缝自拉起安装
                    checkAndInstallApk(this@SingleActivity, task.file)
                }
                EndCause.CANCELED -> {
                    statusTv.text = "已暂停下载，保留本地断点"
                    actionTv.text = "继续升级"
                }
                else -> {
                    statusTv.text = "升级遇到故障: ${realCause?.message ?: "网络异常"}"
                    actionTv.text = "恢复重试"
                }
            }
        }

        // 使用底层 spChannel 协程机制高频推动进度条与百分比文本更新
        val speedCalculator = SpeedCalculator()
        CoroutineScope(Dispatchers.Main).launch {
            var lastOffset = 0L
            task?.spChannel()?.consumeEach { dp ->
                val increase = if (lastOffset == 0L) 0L else dp.currentOffset - lastOffset
                lastOffset = dp.currentOffset
                speedCalculator.downloading(increase)

                if (totalLength > 0) {
                    val progress = (dp.currentOffset * 100 / totalLength).toInt()

                    // 与图片一致的横向 UI 动态驱动
                    progressBar.progress = progress
                    percentTv.text = "$progress%"

                    val readableOffset = Util.humanReadableBytes(dp.currentOffset, true)
                    val speed = speedCalculator.speed()
                    statusTv.text = "高速升级中: $readableOffset / $readableTotalLength ($speed)"
                }
            }
        }
    }

    /**
     * 各个 Android 全系统版本适配安装解决方案
     */
    private fun checkAndInstallApk(context: Context, apkFile: File?) {
        if (apkFile == null || !apkFile.exists()) {
            Toast.makeText(context, "更新包丢失，请重新下载", Toast.LENGTH_SHORT).show()
            return
        }

        // 1. 【适配 Android 8.0+】 未知来源安装权限拦截校验
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val hasPermission = context.packageManager.canRequestPackageInstalls()
            if (!hasPermission) {
                Toast.makeText(context, "请先开启允许安装未知来源应用权限", Toast.LENGTH_LONG).show()
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            }
        }

        // 2. 调度系统安装器 Intent 封装
        val intent = Intent(Intent.ACTION_VIEW).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // 3. 【适配 Android 7.0+】 沙盒临时授权 FileProvider 路由重构
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val authority = "${context.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(context, authority, apkFile)
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive")
        } else {
            // Android 6.0 及其过往旧版机器系统
            intent.setDataAndType(Uri.fromFile(apkFile), "application/vnd.android.package-archive")
        }

        // 4. 【适配 Android 14+】 兜底捕获 targetSdkVersion 的系统强行拦截
        try {
            context.startActivity(intent)
        } catch (e: SecurityException) {
            Log.e(TAG, "Android 14+ 最低 TargetSDK 拦截安全阻断", e)
            Toast.makeText(context, "安装失败：新版包的 targetSdkVersion 级别过低", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.e(TAG, "未知异常拦截", e)
            Toast.makeText(context, "无法唤起系统安装器", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        // 优雅回传闭环：当用户从 8.0+ 授权页面手动返回应用时，若权限已通且已下载完，自启动安装
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (packageManager.canRequestPackageInstalls() &&
                task?.let { StatusUtil.getStatus(it) } == StatusUtil.Status.COMPLETED) {
                checkAndInstallApk(this, targetApkFile)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        task?.cancel()
    }

    companion object {
        private const val TAG = "SingleActivity"
        // 【新增】动态通知请求 RequestCode 标识
        private const val NOTIFICATION_PERMISSION_CODE = 101
    }
}