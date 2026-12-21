package com.yukioooooo0.yige.data

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 蓝牙洗浴终端的 BLE 连接（系统 API，不依赖完美校园 JSAPI 桥）：
 * 广播名 BT<6位码> / BT-water(<6位码>)，Service FF12，写 FF01，通知 FF02。
 *
 * - 写帧：16 进制帧原样写入；超过 40 个 16 进制字符按接口文档分包
 *   （每包 32 字符 + 4 字节头，间隔 100ms），整帧写入用互斥锁串行化，
 *   保活帧不会插进分包中间。整帧写入不可被协程取消中途打断
 *   （NonCancellable）：半包帧留在终端重组缓冲里会污染下一条命令，
 *   且被遗弃的 GATT 写回调会让下一包写直接报 busy。
 * - 写类型按特征属性选：有 PROPERTY_WRITE 用有应答写（同 iOS/H5 桥
 *   默认 write），否则无应答写；属性与实际写类型都进诊断日志。
 * - 连接后请求 MTU 247（失败/超时不阻断）：分包包长固定 20 字节、
 *   默认 MTU 23 也够写，但协商大 MTU 后终端通知少分片、组包更稳。
 * - 读帧：通知字节流按「aa + 整帧长度字节」组包，完整帧以小写 16 进制
 *   字符串发到 [frames]，由控制器交云端 GetNotiResult 解析；半帧
 *   滞留超过 5 秒视为丢片，下一通知到达时先清缓冲重新对齐。
 * - 权限由界面层先申请；这里对 SecurityException 一律转中文引导文案。
 * - [close] 释放扫描与 GATT 并唤醒所有挂起等待，重复调用无副作用。
 * - 诊断事件经 [onEvent] 上报（只含长度/状态码/属性，不含帧内容）。
 */
@SuppressLint("MissingPermission")
class BleWaterConnection(context: Context) {
    private val appContext = context.applicationContext

    /** 组包完成的终端通知帧（小写 16 进制字符串）。 */
    val frames = Channel<String>(Channel.UNLIMITED)

    /** 最近一次收到任意通知字节的时间（5 秒无通知超时判定用）。 */
    @Volatile var lastNotificationAtMillis: Long = 0L
        private set

    /**
     * 非主动断开（设备关机/走远/蓝牙关闭/终端主动断）时回调，
     * 参数是 GATT status（19=终端主动断开、8=连接超时等），蓝牙线程触发。
     */
    @Volatile var onDisconnected: ((Int) -> Unit)? = null

    /** 诊断日志事件（扫描命中/MTU/特征属性/写包/组包异常/断开状态码）。 */
    @Volatile var onEvent: ((String) -> Unit)? = null

    @Volatile private var closed = false
    /** 终端/系统已断开（非本 App 主动 close）：之后写帧直接报断开。 */
    @Volatile private var disconnected = false
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var writeCharacteristic: BluetoothGattCharacteristic? = null

    private var scanCallback: ScanCallback? = null
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null

    private val writeMutex = Mutex()
    private val notifyBuffer = mutableListOf<Byte>()
    @Volatile private var partialFrameSinceMillis: Long = 0L

    @Volatile private var connectDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var mtuDeferred: CompletableDeferred<Int>? = null
    @Volatile private var discoverDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var descriptorDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var writeDeferred: CompletableDeferred<Unit>? = null

    val isClosed: Boolean get() = closed || disconnected

    private fun event(message: String) {
        try {
            onEvent?.invoke(message)
        } catch (e: Exception) {
            // 诊断日志失败绝不影响蓝牙流程。
        }
    }

    /**
     * 把 5 秒无通知看门狗的基线刷新到现在：进入使用中、每轮轮询
     * 发起 HTTP 取帧前调用，避免 HTTP 下单/取帧耗时被误判为终端无应答。
     */
    fun touchNotificationBaseline() {
        lastNotificationAtMillis = System.currentTimeMillis()
    }

    /**
     * 按 6 位终端码扫描（10 秒）并连接、请求 MTU、发现服务、订阅通知。
     * 任一步失败抛中文 [AppException] 并释放已占资源；协程取消同样清理。
     */
    suspend fun scanAndConnect(termCode: String) {
        try {
            val adapter = bluetoothAdapter()
            val device = scan(adapter, termCode)
            connect(device)
            requestMtuBestEffort()
            discoverAndSubscribe()
            lastNotificationAtMillis = System.currentTimeMillis()
            event("BLE 已连接并订阅通知 FF02")
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: Exception) {
            event("BLE 连接失败：${e.message ?: e.javaClass.simpleName}")
            close()
            throw e
        }
    }

    private fun bluetoothAdapter(): BluetoothAdapter {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE)
            as? BluetoothManager
        val adapter = manager?.adapter
            ?: throw AppException("这台手机不支持蓝牙，无法使用蓝牙洗浴")
        val enabled = try {
            adapter.isEnabled
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        }
        if (!enabled) throw AppException("蓝牙还没有打开，请打开蓝牙后重试")
        return adapter
    }

    private suspend fun scan(
        adapter: BluetoothAdapter,
        termCode: String,
    ): BluetoothDevice {
        val leScanner = try {
            adapter.bluetoothLeScanner
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        } ?: throw AppException("蓝牙还没有打开，请打开蓝牙后重试")
        scanner = leScanner
        val found = CompletableDeferred<BluetoothDevice>()
        val exactNames = setOf(
            "BT$termCode",
            "BT-water($termCode)",
            "BT-water$termCode",
        )
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                check(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { check(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!found.isCompleted) {
                    found.completeExceptionally(
                        AppException("蓝牙扫描失败，请确认蓝牙已打开后重试")
                    )
                }
            }

            private fun check(result: ScanResult) {
                if (found.isCompleted) return
                val name = result.scanRecord?.deviceName ?: try {
                    result.device.name
                } catch (e: SecurityException) {
                    null
                } ?: return
                val trimmed = name.trim()
                // 精确名优先；带后缀的广播名（BT<码>-xx / BT-water(<码>)xx）
                // 也接受，避免固件命名差异导致找不到设备。
                if (trimmed in exactNames ||
                    trimmed.startsWith("BT$termCode") ||
                    trimmed.contains("($termCode)")
                ) {
                    event("扫描命中广播名=$trimmed rssi=${result.rssi}")
                    found.complete(result.device)
                }
            }
        }
        scanCallback = callback
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            leScanner.startScan(null, settings, callback)
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        } catch (e: IllegalStateException) {
            throw AppException("蓝牙还没有打开，请打开蓝牙后重试")
        }
        try {
            return withTimeoutOrNull(SCAN_TIMEOUT_MS) { found.await() }
                ?: throw AppException(
                    "没有找到这台洗浴设备，请确认终端码、靠近设备后重试"
                )
        } finally {
            stopScan()
        }
    }

    private fun stopScan() {
        val callback = scanCallback ?: return
        scanCallback = null
        try {
            scanner?.stopScan(callback)
        } catch (e: Exception) {
            // 蓝牙已关/权限被收回时 stopScan 会抛，清理阶段忽略。
        }
        scanner = null
    }

    private suspend fun connect(device: BluetoothDevice) {
        val deferred = CompletableDeferred<Unit>()
        connectDeferred = deferred
        gatt = try {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        } ?: throw AppException("连接洗浴设备失败，请靠近设备后重试")
        try {
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { deferred.await() }
                ?: throw AppException("连接洗浴设备超时，请靠近设备后重试")
        } finally {
            if (connectDeferred === deferred) connectDeferred = null
        }
    }

    /**
     * 请求 MTU 247：协商成功终端通知可整帧到达；终端不支持/超时就
     * 沿用默认 MTU 23（分包包长 20 字节、组包逻辑都兼容），不阻断连接。
     */
    private suspend fun requestMtuBestEffort() {
        val currentGatt = gatt ?: return
        val deferred = CompletableDeferred<Int>()
        mtuDeferred = deferred
        val started = try {
            currentGatt.requestMtu(REQUESTED_MTU)
        } catch (e: Exception) {
            false
        }
        if (!started) {
            event("MTU 请求未发出，沿用默认 MTU")
            if (mtuDeferred === deferred) mtuDeferred = null
            return
        }
        try {
            val mtu = withTimeoutOrNull(MTU_TIMEOUT_MS) { deferred.await() }
            event(
                if (mtu != null) "MTU 协商结果=$mtu（请求 $REQUESTED_MTU）"
                else "MTU 协商超时，沿用默认 MTU"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            event("MTU 协商失败，沿用默认 MTU")
        } finally {
            if (mtuDeferred === deferred) mtuDeferred = null
        }
    }

    private suspend fun discoverAndSubscribe() {
        val currentGatt = gatt ?: throw AppException("连接洗浴设备失败，请重试")
        val discover = CompletableDeferred<Unit>()
        discoverDeferred = discover
        val started = try {
            currentGatt.discoverServices()
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        }
        if (!started) throw AppException("连接洗浴设备失败，请靠近设备后重试")
        try {
            withTimeoutOrNull(DISCOVER_TIMEOUT_MS) { discover.await() }
                ?: throw AppException("连接洗浴设备超时，请靠近设备后重试")
        } finally {
            if (discoverDeferred === discover) discoverDeferred = null
        }

        val service = currentGatt.getService(SERVICE_UUID)
            ?: throw AppException("这台设备不是洗浴终端，请确认终端码后重试")
        val writeChar = service.getCharacteristic(WRITE_UUID)
            ?: throw AppException("这台设备不是洗浴终端，请确认终端码后重试")
        writeCharacteristic = writeChar
        val notifyCharacteristic = service.getCharacteristic(NOTIFY_UUID)
            ?: throw AppException("这台设备不是洗浴终端，请确认终端码后重试")
        event(
            "特征属性 FF01写=0x${writeChar.properties.toString(16)}" +
                "(${writeTypeName(writeChar.properties)})" +
                " FF02通知=0x${notifyCharacteristic.properties.toString(16)}"
        )

        try {
            currentGatt.setCharacteristicNotification(notifyCharacteristic, true)
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        }
        val descriptor = notifyCharacteristic.getDescriptor(CCCD_UUID)
            ?: throw AppException("连接洗浴设备失败，请靠近设备后重试")
        // 通知特征若只有 indicate 属性，CCCD 必须写 indication 值，
        // 写 notification 值会被终端拒绝、永远收不到应答。
        val cccdValue =
            if (notifyCharacteristic.properties and
                BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            ) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
        val descriptorDone = CompletableDeferred<Unit>()
        descriptorDeferred = descriptorDone
        try {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                currentGatt.writeDescriptor(
                    descriptor, cccdValue,
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = cccdValue
                @Suppress("DEPRECATION")
                currentGatt.writeDescriptor(descriptor)
            }
            if (!ok) throw AppException("连接洗浴设备失败，请靠近设备后重试")
            withTimeoutOrNull(DISCOVER_TIMEOUT_MS) { descriptorDone.await() }
                ?: throw AppException("连接洗浴设备超时，请靠近设备后重试")
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        } finally {
            if (descriptorDeferred === descriptorDone) descriptorDeferred = null
        }
    }

    private fun writeTypeName(properties: Int): String = when {
        properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ->
            "有应答写"
        properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 ->
            "无应答写"
        else -> "不可写"
    }

    /**
     * 写入一整帧（16 进制字符串），长帧按文档分包；整帧串行，
     * 不与保活帧交错，且不被协程取消中途打断（见类注释）。
     * [label] 是命令名，只进诊断日志与超时文案。
     */
    suspend fun writeFrame(hexFrame: String, label: String = "") {
        if (isClosed) throw AppException("与洗浴设备的连接已断开，请重新连接")
        val chunks = chunkFrame(hexFrame)
        val frameBytes = hexFrame.trim().length / 2
        // 防刷屏：保活（每 4 秒）与使用中状态轮询（717ms 一轮）的写帧
        // 成功不逐条记全量日志（首帧/首轮成功与失败在控制器另记）；
        // 写包失败/超时事件不受影响，照记。
        val routine = label == "keepConnecting" || label == "查询状态"
        if (routine) {
            // 只写不记，落到下方统一写帧。
        } else if (chunks.size > 1) {
            // 包头（ff+标记+总包数/序号+本包长度）进日志核对分包公式，
            // 不记包数据本身。
            event(
                "写帧 $label 整帧${frameBytes}字节 分${chunks.size}包" +
                    " 包头=" + chunks.joinToString(",") { it.take(8) }
            )
        } else {
            event("写帧 $label 整帧${frameBytes}字节 单包")
        }
        withContext(NonCancellable) {
            writeMutex.withLock {
                chunks.forEachIndexed { index, chunk ->
                    if (index > 0) delay(CHUNK_INTERVAL_MS)
                    writeChunk(hexToBytes(chunk), label, index + 1, chunks.size)
                }
            }
        }
        if (!routine) event("写帧 $label 完成（${chunks.size}包）")
    }

    private suspend fun writeChunk(
        bytes: ByteArray,
        label: String,
        packetIndex: Int,
        packetTotal: Int,
    ) {
        val currentGatt = gatt
            ?: throw AppException("与洗浴设备的连接已断开，请重新连接")
        val characteristic = writeCharacteristic
            ?: throw AppException("与洗浴设备的连接已断开，请重新连接")
        val properties = characteristic.properties
        val writeType = when {
            properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ->
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 ->
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> throw AppException("这台设备不是洗浴终端，请确认终端码后重试")
        }
        val awaitCallback =
            writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val deferred = if (awaitCallback) CompletableDeferred<Unit>() else null
        if (deferred != null) writeDeferred = deferred
        try {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                currentGatt.writeCharacteristic(
                    characteristic, bytes, writeType,
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                currentGatt.writeCharacteristic(characteristic)
            }
            if (!ok) {
                event("写包失败 $label 第$packetIndex/${packetTotal}包 GATT busy/拒绝")
                throw AppException(
                    "向洗浴设备发送数据失败，请靠近设备后重试"
                )
            }
            if (deferred != null) {
                withTimeoutOrNull(WRITE_TIMEOUT_MS) { deferred.await() }
                    ?: run {
                        event(
                            "写包超时 $label 第$packetIndex/${packetTotal}包" +
                                "（有应答写 ${WRITE_TIMEOUT_MS}ms 无回调）"
                        )
                        throw AppException(
                            "向洗浴设备发送数据超时，请靠近设备后重试"
                        )
                    }
            } else {
                // 无应答写没有可靠回调，留一点间隔再写下一包。
                delay(NO_RESPONSE_INTERVAL_MS)
            }
        } catch (e: SecurityException) {
            throw AppException(PERMISSION_MESSAGE)
        } finally {
            if (deferred != null && writeDeferred === deferred) writeDeferred = null
        }
    }

    private fun handleNotification(value: ByteArray?) {
        if (value == null || value.isEmpty() || closed) return
        lastNotificationAtMillis = System.currentTimeMillis()
        val completedFrames = mutableListOf<String>()
        synchronized(notifyBuffer) {
            // 半帧滞留太久说明中间丢了片：不清掉的话后续整帧会被
            // 当作半帧的尾巴吞掉、永远组不出帧。清掉重新对齐。
            if (notifyBuffer.isNotEmpty() && partialFrameSinceMillis > 0 &&
                System.currentTimeMillis() - partialFrameSinceMillis >
                PARTIAL_FRAME_STALE_MS
            ) {
                event(
                    "通知组包丢弃滞留半帧 ${notifyBuffer.size}字节（疑似丢片）"
                )
                notifyBuffer.clear()
                partialFrameSinceMillis = 0L
            }
            if (notifyBuffer.isEmpty()) {
                partialFrameSinceMillis = System.currentTimeMillis()
            }
            notifyBuffer.addAll(value.toList())
            while (notifyBuffer.isNotEmpty()) {
                // 帧头固定 aa，丢弃帧头前的杂字节重新对齐。
                if ((notifyBuffer[0].toInt() and 0xFF) != 0xAA) {
                    notifyBuffer.removeAt(0)
                    continue
                }
                if (notifyBuffer.size < 2) break
                val frameLength = notifyBuffer[1].toInt() and 0xFF
                if (frameLength < 4) {
                    // aa+长度+至少 2 字节内容；更短的是杂字节对齐错误。
                    notifyBuffer.removeAt(0)
                    continue
                }
                if (notifyBuffer.size < frameLength) break
                val frame = notifyBuffer.subList(0, frameLength).toByteArray()
                repeat(frameLength) { notifyBuffer.removeAt(0) }
                completedFrames += frame.joinToString("") {
                    "%02x".format(it.toInt() and 0xFF)
                }
            }
            if (notifyBuffer.isEmpty()) partialFrameSinceMillis = 0L
        }
        completedFrames.forEach { frame ->
            event("收到通知整帧 ${frame.length / 2}字节")
            frames.trySend(frame)
        }
    }

    private fun failPending(error: Exception) {
        listOf(
            connectDeferred, discoverDeferred, descriptorDeferred, writeDeferred,
        ).forEach { deferred ->
            if (deferred != null && !deferred.isCompleted) {
                deferred.completeExceptionally(error)
            }
        }
        val mtu = mtuDeferred
        if (mtu != null && !mtu.isCompleted) mtu.completeExceptionally(error)
    }

    /** 断开并释放全部资源；挂起的连接/写入等待会被唤醒为中文错误。 */
    fun close() {
        if (closed) return
        closed = true
        stopScan()
        failPending(AppException("与洗浴设备的连接已断开，请重新连接"))
        val currentGatt = gatt
        gatt = null
        writeCharacteristic = null
        if (currentGatt != null) {
            try {
                currentGatt.disconnect()
            } catch (e: Exception) {
                // 清理阶段忽略，close 仍要执行。
            }
            try {
                currentGatt.close()
            } catch (e: Exception) {
                // 同上。
            }
        }
        synchronized(notifyBuffer) { notifyBuffer.clear() }
        frames.close()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int,
        ) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    val deferred = connectDeferred
                    if (deferred != null && !deferred.isCompleted) {
                        deferred.complete(Unit)
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (closed) return
                    disconnected = true
                    event("BLE 断开 GATT status=$status")
                    failPending(
                        AppException("与洗浴设备的连接已断开，请重新连接")
                    )
                    onDisconnected?.invoke(status)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val deferred = mtuDeferred ?: return
            if (deferred.isCompleted) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                deferred.complete(mtu)
            } else {
                deferred.completeExceptionally(
                    AppException("MTU 协商失败")
                )
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val deferred = discoverDeferred ?: return
            if (deferred.isCompleted) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                deferred.complete(Unit)
            } else {
                deferred.completeExceptionally(
                    AppException("连接洗浴设备失败，请靠近设备后重试")
                )
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            val deferred = descriptorDeferred ?: return
            if (deferred.isCompleted) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                deferred.complete(Unit)
            } else {
                deferred.completeExceptionally(
                    AppException("连接洗浴设备失败，请靠近设备后重试")
                )
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val deferred = writeDeferred ?: return
            if (deferred.isCompleted) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                deferred.complete(Unit)
            } else {
                event("写包回调失败 GATT status=$status")
                deferred.completeExceptionally(
                    AppException("向洗浴设备发送数据失败，请靠近设备后重试")
                )
            }
        }

        // Android 13+ 走带 value 的新回调（不调 super，避免与旧回调重复组包）；
        // 旧系统走已弃用的旧回调。两条路都只进 handleNotification 一次。
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == NOTIFY_UUID) handleNotification(value)
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (characteristic.uuid == NOTIFY_UUID) {
                @Suppress("DEPRECATION")
                handleNotification(characteristic.value)
            }
        }
    }

    companion object {
        private val SERVICE_UUID: UUID =
            UUID.fromString("0000FF12-0000-1000-8000-00805F9B34FB")
        private val WRITE_UUID: UUID =
            UUID.fromString("0000FF01-0000-1000-8000-00805F9B34FB")
        private val NOTIFY_UUID: UUID =
            UUID.fromString("0000FF02-0000-1000-8000-00805F9B34FB")
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        private const val SCAN_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCOVER_TIMEOUT_MS = 10_000L
        private const val MTU_TIMEOUT_MS = 2_000L
        private const val REQUESTED_MTU = 247
        private const val WRITE_TIMEOUT_MS = 5_000L
        private const val CHUNK_INTERVAL_MS = 100L
        private const val NO_RESPONSE_INTERVAL_MS = 50L
        private const val PARTIAL_FRAME_STALE_MS = 5_000L

        const val PERMISSION_MESSAGE =
            "没有蓝牙权限，无法连接洗浴设备。请在系统设置里允许工商通使用蓝牙" +
                "（旧版安卓还需允许定位）后重试。"

        /**
         * 长帧分包（接口文档第 2 节，逐字核对）：帧长 ≤40 个 16 进制
         * 字符一次写入；更长时每 32 字符（16 字节）一块，包头 4 字节 =
         * "ff" + 整帧[14:16]（第 8 字节）+ (总包数 16 进制 1 位 +
         * 当前包序号 16 进制 1 位，序号从 0 起) + 本包长度 16 进制 2 位
         * （本包数据字节数，满包 16 字节 = "10"）。
         * 总包数/序号各占 1 个 16 进制位，超过 15 包（整帧 >480 字符）
         * 协议表达不了，直接报错而不是写出畸形包头。
         * 序号起点（0/1）与长度口径（字节/字符）文档未明示，与 iOS
         * 现实现保持一致（0 起、字节数）；包头已进诊断日志，真机
         * 联调若终端不应答，可凭日志核对并只改这一处。
         */
        internal fun chunkFrame(hexFrame: String): List<String> {
            val frame = hexFrame.trim().lowercase().replace(" ", "")
            if (frame.isEmpty() || frame.length % 2 != 0 ||
                frame.any { it !in '0'..'9' && it !in 'a'..'f' }
            ) {
                throw AppException("服务器出现错误，请稍后重试")
            }
            if (frame.length <= 40) return listOf(frame)
            val chunks = frame.chunked(32)
            val total = chunks.size
            if (total > 15) {
                throw AppException("服务器返回的指令过长，请稍后重试")
            }
            return chunks.mapIndexed { index, chunk ->
                "ff" + frame.substring(14, 16) +
                    total.toString(16) + index.toString(16) +
                    (chunk.length / 2).toString(16).padStart(2, '0') + chunk
            }
        }

        internal fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}
