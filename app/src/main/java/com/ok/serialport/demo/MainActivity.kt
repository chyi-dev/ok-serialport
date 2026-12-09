package com.ok.serialport.demo

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.blankj.utilcode.util.TimeUtils
import com.chad.library.adapter4.BaseQuickAdapter
import com.chad.library.adapter4.viewholder.QuickViewHolder
import com.elvishew.xlog.XLog
import com.ok.serialport.SerialClient
import com.ok.serialport.SerialRequest
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.connection.ConnectionListener
import com.ok.serialport.demo.databinding.ActivityMainBinding
import com.ok.serialport.error.SerialException
import com.ok.serialport.frame.ControlTokenDecoder
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.frame.RawChunkDecoder
import com.ok.serialport.jni.SerialPortFinder
import com.ok.serialport.listener.ResponseListener
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.match.MatchRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 *
 * @author Leyi
 * @date 2025/1/9 14:50
 */
class MainActivity : AppCompatActivity() {

    private var job: Job? = null
    private lateinit var adapter: BaseQuickAdapter<LogBean, QuickViewHolder>
    private lateinit var binding: ActivityMainBinding
    private val serialPortFinder by lazy {
        SerialPortFinder()
    }
    private var devicePath: String? = "/dev/ttyS7"
    private var baudRate: Int? = 9600
    private var serialClient: SerialClient? = null

    // shortcut: debug fixture knobs for P0-02 / P1-01 / P1-04 / P1-10 / MCP batch
    private var debugSendIntervalMs: Long = 10
    private var debugMaxPending: Int = 100
    private var debugFrameDecoder: FrameDecoder = ControlTokenDecoder(RawChunkDecoder())
    private var debugMatchMode: McpBatchFixtures.MatchMode = McpBatchFixtures.MatchMode.DEFAULT_1E
    private var debugEnabled: Boolean = false
    private lateinit var mcpFixtures: McpBatchFixtures
    private lateinit var soakFixtures: SoakFixtures

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        initView()
    }

    private fun initView() {
        initLog()
        initDevice()
        initBaudRate()

        binding.btnOpen.setOnClickListener {
            if (devicePath == null || baudRate == null) {
                Toast.makeText(this, "请选择串口和波特率", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            openSerialPort()
        }

        binding.btnSend.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(SerialRequest.Builder(byteArr).expectedResponses(0).build())
            }
        }

        binding.btnTimingSend.setOnClickListener {
            if (job != null) {
                job?.cancel()
                job = null
                binding.btnTimingSend.text = "循环发送"
                return@setOnClickListener
            }
            Toast.makeText(
                this@MainActivity,
                "当前为非阻塞式",
                Toast.LENGTH_LONG
            ).show()
            val byteArr = getData()
            if (byteArr != null) {
                job = lifecycleScope.launch {
                    while (isActive) {
                        delay(50)
                        withContext(Dispatchers.Main) {
                            serialClient?.send(
                                SerialRequest.Builder(byteArr).expectedResponses(0).build()
                            )
                        }
                    }
                }
                binding.btnTimingSend.text = "执行中 - 点击停止"
            }
        }

        binding.btnClear.setOnClickListener {
            adapter.submitList(emptyList())
        }

        binding.btnTimeout.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(waitingRequest(byteArr).build())
            }
        }

        binding.btnTimeoutRetry.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(waitingRequest(byteArr).retry(3).build())
            }
        }

        binding.btnResponseCount.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(
                    waitingRequest(byteArr)
                        .expectedResponses(2)
                        .matchRule(object : MatchRule {
                            override fun matches(
                                request: SerialRequest,
                                frame: ByteArray
                            ): Boolean {
                                return request.payload[3].toInt() == 0x1E && frame[3].toInt() == 0x1E
                            }
                        })
                        .listener(object : ResponseListener {
                            override fun onResponse(response: com.ok.serialport.SerialResponse) {
                                Log.i(
                                    "Ok-Serial",
                                    "response onResponse:${ByteUtils.byteArrToHexStr(response.data)}"
                                )
                            }

                            override fun onFailure(requestId: String, error: SerialException) {
                                Log.i("Ok-Serial", "response onFailure:${error.message}")
                                ui { addLog("响应", "失败：${error.message}") }
                            }
                        })
                        .build()
                )
            }
        }

        binding.btnBlocking.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(
                    waitingRequest(byteArr)
                        .exclusive()
                        .timeoutMs(1500)
                        .retry(2)
                        .listener(object : ResponseListener {
                            override fun onResponse(response: com.ok.serialport.SerialResponse) {
                                ui { addLog("发送", ByteUtils.byteArrToHexStr(response.data)) }
                                Log.i(
                                    "Ok-Serial",
                                    "Blocking onResponse:${ByteUtils.byteArrToHexStr(response.data)}"
                                )
                            }

                            override fun onFailure(requestId: String, error: SerialException) {
                                Log.i("Ok-Serial", "Blocking onFailure:${error.message}")
                                ui { addLog("响应", "失败：${error.message}") }
                            }
                        })
                        .build()
                )
            }
        }

        binding.btnAckNakWithData?.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(
                    SerialRequest.Builder(byteArr)
                        .tag("ACK-NAK-WithData")
                        .ackNak(ackConfig(waitForData = true, retries = 3))
                        .idleTimeoutMs(3000)
                        .matchRule { _, frame ->
                            frame.size >= 5 && frame[0] != 0x06.toByte() && frame[0] != 0x15.toByte()
                        }
                        .listener(ackListener("ACK/NAK"))
                        .build()
                )
            }
        }

        binding.btnAckNakNoData?.setOnClickListener {
            val byteArr = getData()
            if (byteArr != null) {
                serialClient?.send(
                    SerialRequest.Builder(byteArr)
                        .tag("ACK-NAK-NoData")
                        .ackNak(ackConfig(waitForData = false, retries = 2))
                        .matchRule { _, _ -> false }
                        .listener(ackListener("ACK/NAK"))
                        .build()
                )
            }
        }

        binding.btnDisconnect?.setOnClickListener {
            val client = serialClient
            if (client == null) {
                Toast.makeText(this, "无客户端", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                client.disconnect()
                XLog.i("Ok-Serial", "disconnect() called")
                addLog("连接", "disconnect()")
            } catch (error: Exception) {
                XLog.i("Ok-Serial", "disconnect failed: ${error.message}")
                Toast.makeText(this, "disconnect: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnInterval200?.setOnClickListener {
            debugSendIntervalMs = 200
            Toast.makeText(this, "下次打开使用 sendIntervalMs=200", Toast.LENGTH_SHORT).show()
            XLog.i("Ok-Serial", "debug sendIntervalMs=200")
        }

        binding.btnFakePath?.setOnClickListener {
            devicePath = "/dev/ttyS4-not-exist"
            baudRate = baudRate ?: 9600
            serialClient?.close()
            serialClient = null
            binding.tvOpenState.text = "开启"
            binding.viewOpenState.setBackgroundColor(Color.RED)
            Toast.makeText(this, "路径=$devicePath，正在 connect", Toast.LENGTH_SHORT).show()
            openSerialPort()
        }

        binding.btnQueue2Send?.setOnClickListener {
            if (serialClient == null || serialClient?.isConnected != true) {
                debugMaxPending = 2
                val data = binding.etCommand.text.toString().ifBlank { "AA 55 02 1E 1F" }
                val bytes = ByteUtils.strToByte(data) ?: return@setOnClickListener
                // rebuild closed/unopened client with maxPending=2 then send without connect
                serialClient?.close()
                serialClient = SerialClient.builder()
                    .device(devicePath ?: "/dev/ttyS4", baudRate ?: 9600)
                    .frameDecoder(ControlTokenDecoder(RawChunkDecoder()))
                    .sendIntervalMs(debugSendIntervalMs)
                    .maxPendingRequests(2)
                    .stats(true)
                    .build()
                serialClient?.connect()
                serialClient?.send(
                    SerialRequest.Builder(bytes)
                        .expectedResponses(0)
                        .listener(object : ResponseListener {
                            override fun onFailure(requestId: String, error: SerialException) {
                                ui {
                                    addLog("响应", "未连发失败：${error.message}")
                                    XLog.i("Ok-Serial", "queue2/unconnected fail:${error.message}")
                                }
                            }
                        })
                        .build()
                )
                Toast.makeText(this, "已对未连接客户端 send（maxPending=2）", Toast.LENGTH_SHORT)
                    .show()
                return@setOnClickListener
            }
            debugMaxPending = 2
            Toast.makeText(this, "已连接时请先关闭再点：下次打开 maxPending=2", Toast.LENGTH_SHORT)
                .show()
        }

        mcpFixtures = McpBatchFixtures(
            activity = this,
            requireClient = { serialClient },
            rebuildAndOpen = { decoder, matchMode, debug ->
                debugFrameDecoder = decoder
                debugMatchMode = matchMode
                debugEnabled = debug
                serialClient?.close()
                serialClient = null
                binding.tvOpenState.text = "开启"
                binding.viewOpenState.setBackgroundColor(Color.RED)
                openSerialPort()
            },
            addUiLog = { name, data -> addLog(name, data) }
        )
        mcpFixtures.bind(binding)

        soakFixtures = SoakFixtures(
            activity = this,
            scope = lifecycleScope,
            requireClient = { serialClient },
            prepareSoakClient = {
                debugSendIntervalMs = 0
                debugMaxPending = 4
                debugFrameDecoder = ControlTokenDecoder(RawChunkDecoder())
                debugMatchMode = McpBatchFixtures.MatchMode.DEFAULT_1E
                debugEnabled = false
                // prefer script-selected path; fall back to ttyS4
                if (devicePath.isNullOrBlank() || devicePath == "/dev/ttyS7") {
                    devicePath = "/dev/ttyS4"
                }
                if (baudRate == null) baudRate = 9600
                serialClient?.close()
                serialClient = null
                binding.tvOpenState.text = "开启"
                binding.viewOpenState.setBackgroundColor(Color.RED)
                XLog.i("Ok-Serial", "SOAK: prepare path=$devicePath baud=$baudRate")
                openSerialPort()
            },
            closeClient = {
                serialClient?.close()
                serialClient = null
                binding.tvOpenState.text = "开启"
                binding.viewOpenState.setBackgroundColor(Color.RED)
            },
            addUiLog = { name, data -> addLog(name, data) }
        )
        soakFixtures.bind(binding)

        binding.etCommand.setText("AA 55 02 1E 1F")

        binding.btnPerformanceStats.setOnClickListener {
            val stats = serialClient?.stats()
            stats?.let {
                binding.tvPerformanceStats.text = SoakFixtures.formatStats(it) +
                    " 开始:${TimeUtils.millis2String(it.startedAtMillis)}" +
                    " 更新:${TimeUtils.millis2String(it.snapshotAtMillis)}"
                XLog.i(binding.tvPerformanceStats.text.toString())
                XLog.i("Ok-Serial", "SOAK: phase=stats_ui ${SoakFixtures.formatStats(it)}")
            }
        }
    }

    private fun getData(): ByteArray? {
        val isConnect = serialClient?.isConnected ?: false
        if (!isConnect) {
            Toast.makeText(this, "请开启串口", Toast.LENGTH_LONG).show()
            return null
        }
        val data = binding.etCommand.text.toString()
        if (TextUtils.isEmpty(data)) {
            Toast.makeText(this, "请输入命令", Toast.LENGTH_LONG).show()
            return null
        }
        val byteArr = ByteUtils.strToByte(data)
        if (byteArr == null) {
            Toast.makeText(this, "请输入合理命令", Toast.LENGTH_LONG).show()
            return null
        }
        return byteArr
    }

    private fun openSerialPort() {
        if (serialClient?.isConnected == true) {
            serialClient?.close()
            serialClient = null
            binding.tvOpenState.text = "开启"
            binding.viewOpenState.setBackgroundColor(Color.RED)
            return
        }
        serialClient?.close()
        val builder = SerialClient.builder()
            .device(devicePath!!, baudRate!!)
            .frameDecoder(debugFrameDecoder)
            .sendIntervalMs(debugSendIntervalMs)
            .maxPendingRequests(debugMaxPending)
            .stats(true)
            .debug(debugEnabled)
        when (debugMatchMode) {
            McpBatchFixtures.MatchMode.DEFAULT_1E -> builder.defaultMatchRule(object : MatchRule {
                override fun matches(request: SerialRequest, frame: ByteArray): Boolean {
                    return frame.size > 3 && frame[3].toInt() == 0x1E
                }
            })
            McpBatchFixtures.MatchMode.MATCH_ALL -> builder.defaultMatchRule { _, _ -> true }
            McpBatchFixtures.MatchMode.NONE -> builder.clearDefaultMatchRule()
        }
        serialClient = builder.build()
        XLog.i(
            "Ok-Serial",
            "open interval=$debugSendIntervalMs maxPending=$debugMaxPending path=$devicePath mode=$debugMatchMode"
        )
        serialClient?.addConnectionListener(object : ConnectionListener {
            override fun onConnected(devicePath: String) {
                ui {
                    binding.tvOpenState.text = "关闭"
                    binding.viewOpenState.setBackgroundColor(Color.GREEN)
                }
                XLog.i("Ok-Serial", "${devicePath}连接成功")
            }

            override fun onDisconnected(reason: String, error: Throwable?) {
                ui {
                    binding.tvOpenState.text = "开启"
                    binding.viewOpenState.setBackgroundColor(Color.RED)
                }
                XLog.i("Ok-Serial", "${devicePath}连接失败：$reason $error")
            }
        })
        serialClient?.addTrafficListener(object : TrafficListener {
            override fun onSend(requestId: String?, data: ByteArray, timestampNanos: Long) {
                val text = ByteUtils.byteArrToHexStr(data)
                XLog.i("onSend:$text")
                ui { addLog("发送", text) }
            }

            override fun onReceive(data: ByteArray, timestampNanos: Long) {
                val text = ByteUtils.byteArrToHexStr(data)
                XLog.i("onReceive:$text")
                ui { addLog("响应", text) }
            }
        })
        serialClient?.connect()
    }

    override fun onDestroy() {
        if (::soakFixtures.isInitialized) {
            soakFixtures.stopSoak(userRequested = true)
        }
        serialClient?.close()
        serialClient = null
        super.onDestroy()
    }

    private fun waitingRequest(payload: ByteArray): SerialRequest.Builder {
        return SerialRequest.Builder(payload)
            .matchRule { _, frame -> frame.size >= 9 && frame[3] == 0x1E.toByte() }
            .listener(object : ResponseListener {
                override fun onFailure(requestId: String, error: SerialException) {
                    ui {
                        addLog("响应", "失败：${error.message}")
                        Toast.makeText(
                            this@MainActivity,
                            "失败：${error.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            })
    }

    private fun ackConfig(waitForData: Boolean, retries: Int): AckNakConfig {
        return AckNakConfig(
            ackTokens = listOf(byteArrayOf(0x06)),
            nakTokens = listOf(byteArrayOf(0x15)),
            ackTimeoutMs = 1000,
            ackRetryCount = retries,
            waitDataAfterAck = waitForData
        )
    }

    private fun ackListener(label: String): ResponseListener {
        return object : ResponseListener {
            override fun onResponse(response: com.ok.serialport.SerialResponse) {
                val text = ByteUtils.byteArrToHexStr(response.data)
                XLog.i("Ok-Serial", "$label: ${text}")
                ui { addLog(label, text) }
            }

            override fun onFailure(requestId: String, error: SerialException) {
                XLog.i("Ok-Serial", "$label: 失败: ${error.message}")
                ui {
                    addLog(label, "失败: ${error.message}")
                    Toast.makeText(
                        this@MainActivity,
                        "$label 失败: ${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun ui(block: () -> Unit) {
        runOnUiThread(block)
    }

    fun addLog(name: String, data: String) {
        adapter.add(
            LogBean(
                TimeUtils.getNowString(),
                devicePath!!,
                name,
                data
            )
        )
        binding.rvLog.smoothScrollToPosition(adapter.itemCount - 1)
        if (adapter.itemCount > 100) {
            adapter.submitList(emptyList())
        }
    }

    private fun initLog() {
        adapter = object : BaseQuickAdapter<LogBean, QuickViewHolder>() {

            override fun onCreateViewHolder(
                context: Context,
                parent: ViewGroup,
                viewType: Int
            ): QuickViewHolder {
                return QuickViewHolder(R.layout.item_log, parent)
            }

            override fun onBindViewHolder(
                holder: QuickViewHolder,
                position: Int,
                item: LogBean?
            ) {
                if ("发送".equals(item?.name)) {
                    holder.setTextColor(R.id.tv_name, Color.parseColor("#F27E02"))
                } else {
                    holder.setTextColor(R.id.tv_name, Color.parseColor("#A82BE2"))
                }
                holder.setText(R.id.tv_path, item?.path)
                    .setText(R.id.tv_name, item?.name)
                    .setText(R.id.tv_time, item?.time)
                    .setText(R.id.tv_data, item?.data)
            }
        }
        adapter.animationEnable = true
        adapter.isStateViewEnable = false
        binding.rvLog.layoutManager = LinearLayoutManager(this)
        binding.rvLog.adapter = adapter
    }

    private fun initDevice() {
        val devices = serialPortFinder.getDevices()
        val deviceNameList = mutableListOf<String>()
        devices.forEach {
            deviceNameList.add(it.file.path)
        }
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_spinner_item)
        adapter.addAll(deviceNameList)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spDevice.adapter = adapter

        binding.spDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                devicePath = adapter.getItem(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                devicePath = null
            }
        }
    }

    private fun initBaudRate() {
        val devices = serialPortFinder.getDevices()
        val deviceNameList = mutableListOf<String>()
        devices.forEach {
            deviceNameList.add(it.name)
        }
        val adapter = ArrayAdapter.createFromResource(
            this,
            R.array.baudrates,
            android.R.layout.simple_spinner_item
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spBaudRate.adapter = adapter

        binding.spBaudRate.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                baudRate = adapter.getItem(position).toString().toInt()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                baudRate = null
            }
        }
        binding.spBaudRate.setSelection(6)
    }
}