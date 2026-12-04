package com.example.motonav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Standalone local bridge replacing the ESP32 Bluetooth link.
 * Preserves the BleLink public surface so NaviBridge, MapFeeder, Weather,
 * MusicBridge, and Brightness route directly to LocalHudBus with zero BLE overhead.
 */
object BleLink {
    @Volatile var status = "单机码表就绪"
    @Volatile var verified = true
    @Volatile var pairHint = ""
    @Volatile var screenBattery = ""
    @Volatile var screenBatteryPct = -1
    @Volatile var screenName = "本机屏幕"
    @Volatile var needUnbond = false
    @Volatile var mtu = 517
    @Volatile var phyText = "LOCAL"
    @Volatile var lastRateKBs = 0.0
    @Volatile var bestRateKBs = 0.0
    @Volatile var lastBurstKB = 0
    @Volatile var bulkSentKB = 0
    @Volatile var buildingsSupported = true
    @Volatile var screenStats = ""
    @Volatile var screenProf = ""
    @Volatile var screenFps = ""
    @Volatile var screenMhz = -1
    @Volatile var screenFast = -1
    @Volatile var sentCount = 0
    @Volatile var lastSentMsg = ""
    @Volatile var lastSentAt = 0L
    @Volatile var imgSentCount = 0

    @Volatile private var ready = false
    private val handler = Handler(Looper.getMainLooper())

    val isConnected: Boolean get() = ready

    fun startAuto(context: Context) {
        if (ready) return
        ready = true
        verified = true
        buildingsSupported = true
        status = "单机码表就绪"
        MapFeeder.onLinkReady()
    }

    fun stopAuto() {
        ready = false
        status = "已停止"
    }

    fun connect(context: Context) {
        startAuto(context)
    }

    fun switchScreen(c: Context) {
        startAuto(c)
    }

    fun forgetOthers() {
        pairHint = ""
    }

    fun send(msg: String) {
        if (!ready) ready = true
        if (msg != "P") {
            sentCount++
            lastSentMsg = msg
            lastSentAt = SystemClock.elapsedRealtime()
        }
        LocalHudBus.onCommand(msg, isEvent = false)
    }

    fun sendEvent(msg: String) {
        if (!ready) ready = true
        LocalHudBus.onCommand(msg, isEvent = true)
    }

    fun clearWeather() {
        LocalHudBus.onCommand("#WXRESET", isEvent = true)
    }

    fun sendImage(slot: Int, w: Int, h: Int, data: ByteArray) {
        imgSentCount++
    }

    fun sendBulk(type: Int, id: Int, data: ByteArray) {
        if (!ready) ready = true
        bulkSentKB += data.size / 1024
        LocalHudBus.onBulk(type, id, data)
        handler.post { MapFeeder.onAck(type, id) }
    }

    fun cancelBulk(vararg types: Int) {}

    fun bulkPending(): Boolean = false

    fun statsText(): String {
        if (sentCount == 0) return "单机模式：等待导航数据"
        val ago = (SystemClock.elapsedRealtime() - lastSentAt) / 1000.0
        return "单机本地直驱：已处理 $sentCount 条指令，累计地图/路线 ${bulkSentKB} KB\n" +
            "最近指令：$lastSentMsg（${"%.1f".format(ago)} 秒前）"
    }

    fun speedText(): String = "本地直驱渲染（无 BLE 瓶颈）"
}
