package com.zikai.qinghe.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.zikai.qinghe.R
import com.zikai.qinghe.core.Logs

class LogActivity : BaseActivity() {

    private lateinit var tvLog: TextView
    private lateinit var scroll: ScrollView
    private val listener: (String) -> Unit = { line ->
        runOnUiThread {
            tvLog.append(line + "\n")
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log)
        tvLog = findViewById(R.id.tvLog)
        scroll = findViewById(R.id.scroll)

        render()
        Logs.addListener(listener)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            Logs.clear()
            render()
        }
        findViewById<Button>(R.id.btnCopy).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("qinghe-log", tvLog.text))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        Logs.removeListener(listener)
        super.onDestroy()
    }

    private fun render() {
        val lines = Logs.snapshot()
        tvLog.text = if (lines.isEmpty()) "暂无日志" else lines.joinToString("\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
