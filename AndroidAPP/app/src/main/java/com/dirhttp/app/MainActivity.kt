package com.dirhttp.app

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.dirhttp.app.data.RootStore
import com.dirhttp.app.data.SharedRoot
import com.dirhttp.app.databinding.ActivityMainBinding
import com.dirhttp.app.files.DirectoryCounter
import com.dirhttp.app.server.ServerService
import com.dirhttp.app.server.ServerState
import com.dirhttp.app.server.ServerStateHolder
import com.dirhttp.app.util.NetworkUtils
import com.dirhttp.app.widget.DirWidgetProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var rootStore: RootStore
    private lateinit var adapter: RootAdapter
    private val scanExecutor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var roots: List<SharedRoot> = emptyList()
    private var scanGeneration = 0
    private val countStates = HashMap<String, CountState>()
    private var receiverRegistered = false

    private data class CountState(
        val loading: Boolean = false,
        val count: Int = 0,
        val error: String? = null
    )

    private val addDirectoryLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) addDirectory(uri)
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // The server can run even if the user declines; the notification is simply hidden.
        }

    private val serverStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ServerService.ACTION_STATE_CHANGED) {
                updateServerUi()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        rootStore = RootStore(this)

        setupList()
        setupActions()
        refreshRoots(scanAll = true)
        updateServerUi()

        if (savedInstanceState == null) {
            startServer()
            requestNotificationPermissionIfNeeded()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                serverStateReceiver,
                IntentFilter(ServerService.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        updateServerUi()
    }

    override fun onStop() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(serverStateReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun setupList() {
        adapter = RootAdapter(
            onCopy = ::copyRootApi,
            onRemove = ::confirmRemoveRoot
        )
        binding.rootsList.layoutManager = LinearLayoutManager(this)
        binding.rootsList.adapter = adapter
        binding.rootsList.isNestedScrollingEnabled = false
        binding.rootsList.itemAnimator = null
        adapter.setApiBaseUrl(resolveApiBaseUrl(ServerStateHolder.current))
    }

    private fun setupActions() {
        binding.addDirectoryButton.setOnClickListener { openDirectoryPicker() }
        binding.emptyAddButton.setOnClickListener { openDirectoryPicker() }
        binding.refreshDirectoriesButton.setOnClickListener {
            refreshRoots(scanAll = true)
            Snackbar.make(
                binding.root,
                R.string.refreshing_directories,
                Snackbar.LENGTH_SHORT
            ).show()
        }
        binding.startStopButton.setOnClickListener {
            when (ServerStateHolder.current.status) {
                ServerState.Status.RUNNING, ServerState.Status.STARTING -> {
                    ServerService.stop(this)
                }
                else -> startServer()
            }
        }
        binding.copyServerUrlButton.setOnClickListener { copyServerUrl() }
        binding.addWidgetButton.setOnClickListener { requestAddWidget() }
        binding.baseUrlText.setOnClickListener { copyServerUrl() }
    }

    private fun openDirectoryPicker() {
        addDirectoryLauncher.launch(null)
    }

    private fun addDirectory(uri: Uri) {
        val added = rootStore.add(uri)
        if (added == null) {
            Snackbar.make(
                binding.root,
                R.string.directory_already_added,
                Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        refreshRoots(scanAll = false)
        Snackbar.make(
            binding.root,
            getString(R.string.directory_added, added.displayName),
            Snackbar.LENGTH_SHORT
        ).show()
    }

    private fun confirmRemoveRoot(root: SharedRoot) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.remove_directory_title, root.displayName))
            .setMessage(R.string.remove_directory_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remove_action) { _, _ ->
                rootStore.remove(root.id)
                countStates.remove(root.id)
                refreshRoots(scanAll = false)
                Snackbar.make(
                    binding.root,
                    getString(R.string.directory_removed, root.displayName),
                    Snackbar.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    private fun refreshRoots(scanAll: Boolean) {
        roots = rootStore.getAll()
        val ids = roots.mapTo(HashSet()) { it.id }
        countStates.keys.retainAll(ids)
        adapter.submitRoots(roots)
        updateEmptyState()

        val generation = ++scanGeneration
        roots.forEach { root ->
            val existing = countStates[root.id]
            if (scanAll || existing == null) {
                countStates[root.id] = CountState(loading = true)
                adapter.setCount(root.id, getString(R.string.counting_files), false)
                scanRoot(root, generation)
            } else {
                adapter.setCount(root.id, countLabel(existing), existing.error != null)
            }
        }
        updateSummary()
    }

    private fun scanRoot(root: SharedRoot, generation: Int) {
        val appContext = applicationContext
        try {
            scanExecutor.execute {
                val result = DirectoryCounter.count(appContext, root)
                mainHandler.post {
                    if (isDestroyed || generation != scanGeneration) return@post
                    if (roots.none { it.id == root.id }) return@post
                    val state = CountState(
                        loading = false,
                        count = result.count,
                        error = result.error
                    )
                    countStates[root.id] = state
                    adapter.setCount(root.id, countLabel(state), state.error != null)
                    updateSummary()
                }
            }
        } catch (_: RejectedExecutionException) {
            // The activity is being destroyed.
        }
    }

    private fun countLabel(state: CountState): String {
        if (state.loading) return getString(R.string.counting_files)
        return if (state.error != null) {
            getString(R.string.file_count_incomplete, state.count)
        } else {
            getString(R.string.file_count_format, state.count)
        }
    }

    private fun updateEmptyState() {
        val isEmpty = roots.isEmpty()
        binding.emptyState.isVisible = isEmpty
        binding.rootsList.isVisible = !isEmpty
    }

    private fun updateSummary() {
        if (roots.isEmpty()) {
            binding.rootsSummary.isVisible = false
            return
        }
        binding.rootsSummary.isVisible = true
        val allKnown = roots.all { countStates[it.id]?.loading == false }
        if (!allKnown) {
            binding.rootsSummary.text = getString(R.string.counting_files)
            return
        }
        val total = roots.sumOf { countStates[it.id]?.count ?: 0 }
        val incomplete = roots.count { countStates[it.id]?.error != null }
        var summary = getString(R.string.roots_summary_format, roots.size, total)
        if (incomplete > 0) {
            summary += " · " + getString(R.string.incomplete_directories, incomplete)
        }
        binding.rootsSummary.text = summary
    }

    private fun startServer() {
        if (!ServerService.start(this)) {
            Snackbar.make(
                binding.root,
                R.string.server_start_failed,
                Snackbar.LENGTH_LONG
            ).show()
        }
        updateServerUi()
    }

    private fun updateServerUi() {
        if (!::binding.isInitialized) return
        val state = ServerStateHolder.current
        when (state.status) {
            ServerState.Status.RUNNING -> {
                binding.statusDot.setBackgroundResource(R.drawable.bg_status_dot_running)
                binding.statusTitle.setText(R.string.status_running)
                binding.statusPort.text = getString(R.string.port_format, state.port)
                binding.statusPort.isVisible = true
                binding.statusProgress.isVisible = false
                binding.baseUrlText.text = state.baseUrl.orEmpty()
                binding.baseUrlText.setTextColor(
                    ContextCompat.getColor(this, R.color.md_primary)
                )
                binding.localUrlText.isVisible = true
                binding.localUrlText.text = getString(
                    R.string.local_access_url,
                    NetworkUtils.localBaseUrl(state.port)
                )
                binding.startStopButton.setText(R.string.stop_service)
                binding.startStopButton.isEnabled = true
                binding.copyServerUrlButton.isEnabled = state.baseUrl != null
                binding.baseUrlText.isClickable = true
            }

            ServerState.Status.STARTING -> {
                binding.statusDot.setBackgroundResource(R.drawable.bg_status_dot_starting)
                binding.statusTitle.setText(R.string.status_starting)
                binding.statusPort.isVisible = false
                binding.statusProgress.isVisible = true
                binding.baseUrlText.setText(R.string.status_starting_hint)
                binding.baseUrlText.setTextColor(
                    ContextCompat.getColor(this, R.color.md_on_surface_variant)
                )
                binding.localUrlText.isVisible = false
                binding.startStopButton.setText(R.string.starting_service)
                binding.startStopButton.isEnabled = false
                binding.copyServerUrlButton.isEnabled = false
                binding.baseUrlText.isClickable = false
            }

            ServerState.Status.ERROR -> {
                binding.statusDot.setBackgroundResource(R.drawable.bg_status_dot_error)
                binding.statusTitle.setText(R.string.status_error)
                binding.statusPort.isVisible = false
                binding.statusProgress.isVisible = false
                binding.baseUrlText.text = state.error ?: getString(R.string.server_start_failed)
                binding.baseUrlText.setTextColor(
                    ContextCompat.getColor(this, R.color.md_error)
                )
                binding.localUrlText.isVisible = false
                binding.startStopButton.setText(R.string.start_service)
                binding.startStopButton.isEnabled = true
                binding.copyServerUrlButton.isEnabled = false
                binding.baseUrlText.isClickable = false
            }

            ServerState.Status.STOPPED -> {
                binding.statusDot.setBackgroundResource(R.drawable.bg_status_dot_stopped)
                binding.statusTitle.setText(R.string.status_stopped)
                binding.statusPort.isVisible = false
                binding.statusProgress.isVisible = false
                binding.baseUrlText.setText(R.string.status_stopped_hint)
                binding.baseUrlText.setTextColor(
                    ContextCompat.getColor(this, R.color.md_on_surface_variant)
                )
                binding.localUrlText.isVisible = false
                binding.startStopButton.setText(R.string.start_service)
                binding.startStopButton.isEnabled = true
                binding.copyServerUrlButton.isEnabled = false
                binding.baseUrlText.isClickable = false
            }
        }
        adapter.setApiBaseUrl(resolveApiBaseUrl(state))
        updateWidgetExampleUrl(state)
    }

    private fun resolveApiBaseUrl(state: ServerState): String {
        val base = if (state.status == ServerState.Status.RUNNING &&
            !state.baseUrl.isNullOrBlank()
        ) {
            state.baseUrl
        } else {
            ServerService.lastBaseUrl(this)
        }
        return base.trimEnd('/')
    }

    private fun updateWidgetExampleUrl(state: ServerState) {
        val base = resolveApiBaseUrl(state)
        binding.widgetExampleUrl.text = getString(
            R.string.widget_api_example,
            "$base/api/roots"
        )
    }

    private fun copyServerUrl() {
        val state = ServerStateHolder.current
        val url = state.baseUrl
        if (state.status != ServerState.Status.RUNNING || url.isNullOrBlank()) {
            Snackbar.make(
                binding.root,
                R.string.start_server_to_copy,
                Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        copyToClipboard(url)
    }

    private fun copyRootApi(root: SharedRoot) {
        val base = resolveApiBaseUrl(ServerStateHolder.current)
        copyToClipboard("$base/api/roots/${root.id}")
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.clipboard_label), text)
        )
        Snackbar.make(
            binding.root,
            getString(R.string.copied_to_clipboard, text),
            Snackbar.LENGTH_SHORT
        ).show()
    }

    private fun requestAddWidget() {
        try {
            val manager = AppWidgetManager.getInstance(this)
            if (manager.isRequestPinAppWidgetSupported) {
                val requested = manager.requestPinAppWidget(
                    DirWidgetProvider.providerComponent(this),
                    null,
                    null
                )
                if (requested) {
                    Snackbar.make(
                        binding.root,
                        R.string.widget_pin_requested,
                        Snackbar.LENGTH_LONG
                    ).show()
                    return
                }
            }
        } catch (_: Exception) {
        }
        Toast.makeText(this, R.string.widget_add_manually, Toast.LENGTH_LONG).show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
