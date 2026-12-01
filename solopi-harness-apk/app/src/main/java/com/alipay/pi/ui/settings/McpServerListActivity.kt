package com.alipay.pi.ui.settings

import android.os.Bundle
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.alipay.pi.R
import com.alipay.pi.ui.navigation.applyWorkspaceInsets
import com.alipay.pi.databinding.ActivityMcpServerListBinding
import com.alipay.pi.mcp.McpManager
import com.alipay.pi.mcp.McpServerConfig
import com.alipay.pi.mcp.McpTransport
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class McpServerListActivity : AppCompatActivity() {

    @Inject lateinit var mcpManager: McpManager
    private lateinit var binding: ActivityMcpServerListBinding
    private val mcpServers = mutableListOf<McpServerConfig>()

    companion object {
        private const val PREFS_MCP = "mcp_servers"
        private const val KEY_MCP_LIST = "mcp_server_list"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMcpServerListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyWorkspaceInsets()

        binding.toolbarMcpServer.setNavigationOnClickListener { finish() }

        setupMcpTransportSpinner()
        loadMcpServers()
        binding.btnAddMcp.setOnClickListener { addMcpServer() }
    }

    private fun setupMcpTransportSpinner() {
        val transportOptions = arrayOf(
            getString(R.string.mcp_transport_streamable_http),
            getString(R.string.mcp_transport_sse)
        )
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, transportOptions)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerMcpTransport.adapter = adapter
    }

    private fun addMcpServer() {
        val url = binding.editMcpUrl.text?.toString()?.trim() ?: ""
        val name = binding.editMcpName.text?.toString()?.trim() ?: ""

        if (url.isEmpty()) {
            Toast.makeText(this, R.string.mcp_server_url_required, Toast.LENGTH_SHORT).show()
            return
        }
        if (name.isEmpty()) {
            Toast.makeText(this, R.string.mcp_server_name_required, Toast.LENGTH_SHORT).show()
            return
        }

        val transport = when (binding.spinnerMcpTransport.selectedItemPosition) {
            0 -> McpTransport.STREAMABLE_HTTP
            else -> McpTransport.SSE
        }

        val config = McpServerConfig(
            id = "mcp_${System.currentTimeMillis()}",
            name = name,
            url = url,
            transport = transport
        )

        mcpServers.add(config)
        saveMcpServers()

        // Connect to the new server
        lifecycleScope.launch {
            try {
                mcpManager.addServer(config)
            } catch (_: Exception) {
                // Connection may fail, but config is saved
            }
        }

        refreshMcpList()

        binding.editMcpUrl.text?.clear()
        binding.editMcpName.text?.clear()
        binding.spinnerMcpTransport.setSelection(0)

        Toast.makeText(this, R.string.mcp_server_added, Toast.LENGTH_SHORT).show()
    }

    private fun removeMcpServer(config: McpServerConfig) {
        mcpServers.remove(config)
        saveMcpServers()
        mcpManager.removeServer(config.id)
        refreshMcpList()
        Toast.makeText(this, R.string.mcp_server_removed, Toast.LENGTH_SHORT).show()
    }

    private fun refreshMcpList() {
        val container = binding.mcpListContainer
        container.removeAllViews()

        if (mcpServers.isEmpty()) {
            val emptyText = TextView(this).apply {
                text = getString(R.string.mcp_empty_list)
                setPadding(0, 16, 0, 16)
            }
            container.addView(emptyText)
            return
        }

        for (server in mcpServers) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 12, 0, 12)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val textContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }

            val nameText = TextView(this).apply {
                text = server.name
                textSize = 15f
            }

            val urlText = TextView(this).apply {
                text = "${server.url} (${server.transport.name})"
                textSize = 12f
                setTextColor(getColor(android.R.color.darker_gray))
            }

            textContainer.addView(nameText)
            textContainer.addView(urlText)

            val deleteBtn = MaterialButton(this).apply {
                text = getString(R.string.mcp_delete)
                textSize = 12f
                setOnClickListener { removeMcpServer(server) }
            }

            row.addView(textContainer)
            row.addView(deleteBtn)
            container.addView(row)
        }
    }

    private fun saveMcpServers() {
        val prefs = getSharedPreferences(PREFS_MCP, MODE_PRIVATE)
        val serialized = mcpServers.joinToString("\n") { server ->
            "${server.id}|${server.name}|${server.url}|${server.transport.name}"
        }
        prefs.edit().putString(KEY_MCP_LIST, serialized).apply()
    }

    private fun loadMcpServers() {
        val prefs = getSharedPreferences(PREFS_MCP, MODE_PRIVATE)
        val serialized = prefs.getString(KEY_MCP_LIST, "") ?: ""
        mcpServers.clear()

        if (serialized.isNotBlank()) {
            serialized.split("\n").forEach { line ->
                val parts = line.split("|")
                if (parts.size >= 4) {
                    val transport = try {
                        McpTransport.valueOf(parts[3])
                    } catch (_: Exception) {
                        McpTransport.STREAMABLE_HTTP
                    }
                    mcpServers.add(
                        McpServerConfig(
                            id = parts[0],
                            name = parts[1],
                            url = parts[2],
                            transport = transport
                        )
                    )
                }
            }
        }

        refreshMcpList()
    }
}
