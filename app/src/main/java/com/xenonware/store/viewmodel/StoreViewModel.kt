package com.xenonware.store.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.xenonware.store.data.InstallMethod
import com.xenonware.store.data.SharedPreferenceManager
import com.xenonware.store.util.Util.Companion.getCurrentLanguage
import com.xenonware.store.viewmodel.classes.AppEntryState
import com.xenonware.store.viewmodel.classes.GitHubRelease
import com.xenonware.store.viewmodel.classes.StoreItem
import com.xenonware.store.viewmodel.classes.StoreResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rikka.shizuku.Shizuku
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

class StoreViewModel(application: Application) : AndroidViewModel(application) {

    private val _cloudStoreItems = MutableStateFlow<List<StoreItem>>(emptyList())
    private val _customStoreItems = MutableStateFlow<List<StoreItem>>(emptyList())
    private val _storeItems = MutableStateFlow<List<StoreItem>>(emptyList())
    val storeItems: StateFlow<List<StoreItem>> = _storeItems.asStateFlow()

    private val _isOnline = MutableStateFlow(true)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _currentActionInfo = MutableStateFlow<String?>(null)
    val currentActionInfo: StateFlow<String?> = _currentActionInfo.asStateFlow()

    private val _xenonStoreUpdateInfo = MutableStateFlow<GithubReleaseInfo?>(null)
    val xenonStoreUpdateInfo: StateFlow<GithubReleaseInfo?> = _xenonStoreUpdateInfo.asStateFlow()

    private val _xenonStoreDownloadProgress = MutableStateFlow(0f)
    val xenonStoreDownloadProgress: StateFlow<Float> = _xenonStoreDownloadProgress.asStateFlow()

    private val _isXenonStoreDownloading = MutableStateFlow(false)
    val isXenonStoreDownloading: StateFlow<Boolean> = _isXenonStoreDownloading.asStateFlow()

    private val _isXenonStoreDownloaded = MutableStateFlow(false)
    val isXenonStoreDownloaded: StateFlow<Boolean> = _isXenonStoreDownloaded.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    private val _toastMessage = MutableStateFlow<String?>(null)

    private val client: OkHttpClient = OkHttpClient.Builder().build()
    private val sharedPreferenceManager = SharedPreferenceManager(application)
    private val packageInstallReceiver = PackageInstallReceiver()
    private val jsonSerializer = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    
    private var isPackageReceiverRegistered = false
    private var originalCloudItems: List<StoreItem> = emptyList()
    private val lastUpdateMap = mutableMapOf<String, Long>()

    private val activeDownloads = ConcurrentHashMap<String, Boolean>()
    private val activeInstallations = ConcurrentHashMap<String, Boolean>()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SharedPreferenceManager.KEY_ADD_BUTTON_STATE -> {
                viewModelScope.launch {
                    loadCustomStoreItems(fetchReleases = sharedPreferenceManager.addButtonEnabled)
                    filterItems()
                }
            }
            SharedPreferenceManager.KEY_CUSTOM_STORE_ITEMS -> {
                viewModelScope.launch {
                    _customStoreItems.value = sharedPreferenceManager.loadCustomStoreItems()
                    refreshItemsState(isCustom = true)
                    filterItems()
                }
            }
            SharedPreferenceManager.KEY_CHECK_FOR_PRE_RELEASES -> {
                viewModelScope.launch {
                    refreshItemsState(isCustom = false)
                    refreshItemsState(isCustom = true)
                }
            }
            SharedPreferenceManager.KEY_IS_GITHUB_LOGGED_IN,
            SharedPreferenceManager.KEY_GITHUB_TOKEN -> {
                viewModelScope.launch {
                    if (sharedPreferenceManager.isGitHubLoggedIn && sharedPreferenceManager.addButtonEnabled) {
                        fetchReleaseInfoForCustomApps()
                    }
                    refreshItemsState(isCustom = true)
                }
            }
            SharedPreferenceManager.KEY_DOWNLOADED_FILES_UPDATED -> {
                viewModelScope.launch {
                    refreshItemsState(isCustom = true)
                    refreshItemsState(isCustom = false)
                }
            }
        }
    }

    private companion object {
        const val TAG = "XenonStoreVM"
        const val XENON_STORE_PACKAGE = "com.xenonware.store"
        const val BASE_CLOUD_URL = "https://storage.googleapis.com/xenon-store-bucket"
        const val APPS_JSON_URL = "$BASE_CLOUD_URL/apps.json"
    }

    init {
        cleanupOldApks(application.applicationContext)
        sharedPreferenceManager.sharedPreferences.registerOnSharedPreferenceChangeListener(prefListener)
        loadCustomStoreItems()
        loadCachedCloudStoreItems()
        fetchAndRefreshAppList()
        checkForXenonStoreUpdate()
        registerPackageReceiver()
        observeDownloadService()
        monitorNetworkConnectivity()
    }

    private fun registerPackageReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        try {
            val context = getApplication<Application>().applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(packageInstallReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(packageInstallReceiver, filter)
            }
            isPackageReceiverRegistered = true
        } catch (_: Exception) {}
    }

    private fun loadCustomStoreItems(fetchReleases: Boolean = false) {
        viewModelScope.launch {
            _customStoreItems.value = sharedPreferenceManager.loadCustomStoreItems()
            refreshItemsState(isCustom = true)
            if (fetchReleases && sharedPreferenceManager.addButtonEnabled) {
                fetchReleaseInfoForCustomApps()
            }
        }
    }

    private fun loadCachedCloudStoreItems() {
        viewModelScope.launch {
            val cached = sharedPreferenceManager.loadCachedCloudStoreItems()
            if (cached.isNotEmpty()) {
                originalCloudItems = cached
                _cloudStoreItems.value = cached
                refreshItemsState(isCustom = false)
            }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val connectivityManager = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun monitorNetworkConnectivity() {
        val context = getApplication<Application>()
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        _isOnline.value = isNetworkAvailable()

        if (connectivityManager != null) {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            try {
                connectivityManager.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        viewModelScope.launch(Dispatchers.Main) {
                            _isOnline.value = true
                        }
                    }

                    override fun onLost(network: Network) {
                        viewModelScope.launch(Dispatchers.Main) {
                            _isOnline.value = isNetworkAvailable()
                        }
                    }
                })
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register network callback", e)
            }
        }
    }

    fun fetchAndRefreshAppList() {
        viewModelScope.launch {
            _currentActionInfo.value = "Fetching app list..."
            val slowConnectionJob = launch {
                delay(3000L.milliseconds)
                if (_currentActionInfo.value != null) {
                    _error.value = "slow internet connection"
                }
            }
            downloadToString(APPS_JSON_URL) { result ->
                slowConnectionJob.cancel()
                if (result != null) {
                    try {
                        // The Cloud Function has already prepared these apps.json in GCS
                        val response = jsonSerializer.decodeFromString<StoreResponse>(result)
                        val items = response.appList

                        originalCloudItems = items
                        sharedPreferenceManager.saveCachedCloudStoreItems(items)
                        _cloudStoreItems.value = items
                        refreshItemsState(isCustom = false)
                        _currentActionInfo.value = null
                        _isOnline.value = true
                    } catch (e: Exception) {
                        _error.value = "Metadata error. Syncing with Cloud..."
                        Log.e(TAG, "Parse error", e)
                    }
                } else {
                    _isOnline.value = isNetworkAvailable()
                    if (originalCloudItems.isEmpty()) {
                        val cached = sharedPreferenceManager.loadCachedCloudStoreItems()
                        if (cached.isNotEmpty()) {
                            originalCloudItems = cached
                            _cloudStoreItems.value = cached
                            refreshItemsState(isCustom = false)
                        }
                    }
                    _currentActionInfo.value = null
                    _error.value = "You are offline"
                }
            }
        }
    }

    private fun refreshItemsState(isCustom: Boolean) {
        val usePre = sharedPreferenceManager.checkForPreReleases
        val context = getApplication<Application>().applicationContext
        cleanupOldApks(context)
        viewModelScope.launch {
            // Use originalCloudItems as the source for cloud apps to ensure 
            // we always have the absolute latest version available to restore
            val sourceList = if (isCustom) {
                if (sharedPreferenceManager.addButtonEnabled) _customStoreItems.value else emptyList()
            } else {
                originalCloudItems
            }

            val updated = sourceList.map { item ->
                val newItem = item.copy()
                newItem.installedVersion = getInstalledVersion(newItem.packageName) ?: ""

                // Selection Logic for both Cloud and Custom Apps:
                val candidateVersion: String
                val candidateUrl: String

                if (usePre) {
                    // When pre-releases are enabled, take whichever is newer: the stable release or the pre-release!
                    val stableVer = newItem.stableVersion ?: ""
                    val preVer = newItem.preVersion ?: newItem.newVersion

                    if (stableVer.isNotEmpty() && preVer.isNotEmpty()) {
                        if (com.xenonware.store.util.Util.isNewerVersion(preVer, stableVer)) {
                            // Stable version is newer than pre-release!
                            candidateVersion = stableVer
                            candidateUrl = newItem.stableDownloadUrl ?: newItem.downloadUrl
                        } else {
                            // Pre-release is newer or equal
                            candidateVersion = preVer
                            candidateUrl = newItem.preDownloadUrl ?: newItem.downloadUrl
                        }
                    } else if (stableVer.isNotEmpty()) {
                        candidateVersion = stableVer
                        candidateUrl = newItem.stableDownloadUrl ?: newItem.downloadUrl
                    } else {
                        candidateVersion = preVer
                        candidateUrl = newItem.preDownloadUrl ?: newItem.downloadUrl
                    }
                } else {
                    // If stable only, force the version to the stable one.
                    candidateVersion = newItem.stableVersion ?: if (!newItem.isPrerelease) newItem.newVersion else ""
                    candidateUrl = newItem.stableDownloadUrl ?: if (!newItem.isPrerelease) newItem.downloadUrl else ""
                }

                if (candidateVersion.isNotEmpty()) {
                    newItem.newVersion = candidateVersion
                    newItem.downloadUrl = candidateUrl
                }

                // Check if APK is downloaded locally
                val downloadedApk = getDownloadedApkFile(context, newItem)
                newItem.isDownloaded = downloadedApk != null
                if (downloadedApk != null) {
                    newItem.bytesDownloaded = downloadedApk.length()
                    newItem.fileSize = downloadedApk.length()
                }

                val isDownloading = com.xenonware.store.service.DownloadService.isDownloading(newItem.packageName) || activeDownloads[newItem.packageName] == true
                if (isDownloading) {
                    newItem.state = AppEntryState.DOWNLOADING
                    activeDownloads[newItem.packageName] = true
                    val dlProgress = com.xenonware.store.service.DownloadService.getProgress(newItem.packageName)
                    if (dlProgress != null && dlProgress.status == com.xenonware.store.service.DownloadStatus.DOWNLOADING) {
                        newItem.bytesDownloaded = dlProgress.bytesDownloaded
                        newItem.fileSize = dlProgress.totalBytes
                    }
                } else if (activeInstallations[newItem.packageName] == true) {
                    newItem.state = AppEntryState.INSTALLING
                } else if (newItem.installedVersion.isNotEmpty()) {
                    newItem.state = if (newItem.isOutdated()) AppEntryState.INSTALLED_AND_OUTDATED else AppEntryState.INSTALLED
                } else {
                    newItem.state = AppEntryState.NOT_INSTALLED
                }
                newItem
            }

            if (isCustom) {
                _customStoreItems.value = updated
            } else {
                _cloudStoreItems.value = updated
                checkForXenonStoreUpdate()
            }
            filterItems()
        }
    }

    private fun cleanupOldApks(context: Context) {
        try {
            val installDir = File(context.filesDir, "apks")
            if (!installDir.exists() || !installDir.isDirectory) return

            val now = System.currentTimeMillis()
            val maxAgeMillis = 12 * 60 * 60 * 1000L // 12 hours
            val maxTmpAgeMillis = 5 * 60 * 1000L // 5 minutes for incomplete downloads

            installDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val isTmp = file.name.startsWith("download_") || file.name.endsWith(".tmp", ignoreCase = true)
                    val age = now - file.lastModified()
                    if ((isTmp && age >= maxTmpAgeMillis) || (!isTmp && file.extension.equals("apk", ignoreCase = true) && age >= maxAgeMillis)) {
                        try {
                            file.delete()
                            Log.d(TAG, "Deleted old/temp APK: ${file.name}")
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to delete APK: ${file.name}", e)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun getDownloadedApkFile(context: Context, item: StoreItem): File? {
        val installDir = File(context.filesDir, "apks")
        if (!installDir.exists() || !installDir.isDirectory) return null

        val cleanPkg = item.packageName
        if (cleanPkg.isBlank()) return null

        val cleanVer = item.newVersion.replace(Regex("[^a-zA-Z0-9._-]"), "_")

        // 1. Check exact versioned file matching item.newVersion
        if (cleanVer.isNotEmpty()) {
            val versionedFile = File(installDir, "${cleanPkg}_${cleanVer}.apk")
            if (versionedFile.exists() && versionedFile.length() > 0) {
                val pkgInfo = getArchiveInfo(context, versionedFile)
                if (pkgInfo != null) return versionedFile
            }
        }

        // 2. Check unversioned file
        val unversionedFile = File(installDir, "$cleanPkg.apk")
        if (unversionedFile.exists() && unversionedFile.length() > 0) {
            val pkgInfo = getArchiveInfo(context, unversionedFile)
            if (pkgInfo != null) {
                if (item.isOutdated()) {
                    val archiveVer = pkgInfo.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                    val targetVer = item.newVersion.removePrefix("v").removePrefix("V")
                    if (archiveVer.isNotEmpty() && (archiveVer == targetVer || com.xenonware.store.util.Util.isNewerVersion(archiveVer, item.installedVersion))) {
                        return unversionedFile
                    }
                } else if (item.installedVersion.isEmpty()) {
                    return unversionedFile
                }
            }
        }

        // 3. Scan all completed APK files in installDir for this package
        val files = installDir.listFiles() ?: return null
        val sortedFiles = files.filter { file ->
            file.isFile &&
            file.length() > 0 &&
            file.extension.equals("apk", ignoreCase = true) &&
            !file.name.startsWith("download_") &&
            !file.name.endsWith(".tmp", ignoreCase = true)
        }.sortedByDescending { it.lastModified() }

        for (file in sortedFiles) {
            if (file.name.startsWith("${cleanPkg}_") || file.name == "${cleanPkg}.apk") {
                val pkgInfo = getArchiveInfo(context, file)
                if (pkgInfo != null) {
                    val archivePkg = pkgInfo.packageName
                    if (archivePkg == cleanPkg || cleanPkg.startsWith("com.")) {
                        if (item.installedVersion.isEmpty()) {
                            return file
                        } else if (item.isOutdated()) {
                            val archiveVer = pkgInfo.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                            val targetVer = item.newVersion.removePrefix("v").removePrefix("V")
                            if (archiveVer == targetVer || com.xenonware.store.util.Util.isNewerVersion(archiveVer, item.installedVersion)) {
                                return file
                            }
                        }
                    }
                }
            }
        }

        // 4. Fallback: inspect any valid APK in installDir whose archive package matches cleanPkg
        for (file in sortedFiles) {
            val pkgInfo = getArchiveInfo(context, file)
            if (pkgInfo != null && pkgInfo.packageName == cleanPkg) {
                if (item.installedVersion.isEmpty()) {
                    return file
                } else if (item.isOutdated()) {
                    val archiveVer = pkgInfo.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                    val targetVer = item.newVersion.removePrefix("v").removePrefix("V")
                    if (archiveVer == targetVer || com.xenonware.store.util.Util.isNewerVersion(archiveVer, item.installedVersion)) {
                        return file
                    }
                }
            }
        }

        return null
    }

    private fun getArchiveInfo(context: Context, file: File): android.content.pm.PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    file.absolutePath,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getInstalledVersion(pkg: String): String? {
        return try {
            getApplication<Application>().packageManager.getPackageInfo(pkg, 0).versionName
        } catch (_: Exception) { null }
    }

    private fun observeDownloadService() {
        viewModelScope.launch {
            com.xenonware.store.service.DownloadService.downloadProgressFlow.collect { progressMap ->
                progressMap.values.forEach { progress ->
                    when (progress.status) {
                        com.xenonware.store.service.DownloadStatus.DOWNLOADING -> {
                            activeDownloads[progress.packageName] = true
                            updateItemInternalState(progress.packageName, AppEntryState.DOWNLOADING)
                            updateItemProgress(progress.packageName, progress.bytesDownloaded, progress.totalBytes)
                            if (progress.packageName == XENON_STORE_PACKAGE) {
                                _isXenonStoreDownloading.value = true
                                _isXenonStoreDownloaded.value = false
                                if (progress.totalBytes > 0) {
                                    _xenonStoreDownloadProgress.value = (progress.bytesDownloaded.toFloat() / progress.totalBytes).coerceIn(0f, 1f)
                                }
                            }
                        }
                        com.xenonware.store.service.DownloadStatus.SUCCESS -> {
                            activeDownloads.remove(progress.packageName)
                            if (progress.packageName == XENON_STORE_PACKAGE) {
                                _isXenonStoreDownloading.value = false
                                _isXenonStoreDownloaded.value = true
                                _xenonStoreDownloadProgress.value = 1f
                            }
                            val downloadedFile = progress.downloadedFile
                            if (downloadedFile != null && downloadedFile.exists()) {
                                handleDownloadedApkSuccess(
                                    pkgName = progress.packageName,
                                    tempApk = downloadedFile,
                                    isCustom = progress.isCustom
                                )
                            }
                        }
                        com.xenonware.store.service.DownloadStatus.FAILED -> {
                            activeDownloads.remove(progress.packageName)
                            _error.value = "Download failed: ${progress.errorMessage ?: "Unknown error"}"
                            _currentActionInfo.value = null
                            if (progress.packageName == XENON_STORE_PACKAGE) {
                                _isXenonStoreDownloading.value = false
                                _isXenonStoreDownloaded.value = false
                                _xenonStoreDownloadProgress.value = 0f
                            }
                            refreshItemsState(progress.isCustom)
                        }
                        com.xenonware.store.service.DownloadStatus.CANCELLED -> {
                            activeDownloads.remove(progress.packageName)
                            _currentActionInfo.value = null
                            if (progress.packageName == XENON_STORE_PACKAGE) {
                                _isXenonStoreDownloading.value = false
                                _isXenonStoreDownloaded.value = false
                                _xenonStoreDownloadProgress.value = 0f
                            }
                            refreshItemsState(progress.isCustom)
                        }
                    }
                }
            }
        }
    }

    private fun handleDownloadedApkSuccess(
        pkgName: String,
        tempApk: File,
        isCustom: Boolean
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>().applicationContext
            val installDir = File(context.filesDir, "apks")
            val pkgInfo = getArchiveInfo(context, tempApk)
            val actualPkg = pkgInfo?.packageName?.takeIf { it.isNotBlank() } ?: pkgName

            val storeItem = (_customStoreItems.value + _cloudStoreItems.value).firstOrNull {
                it.packageName == pkgName || it.packageName == actualPkg
            }
            val itemVersion = storeItem?.newVersion?.replace(Regex("[^a-zA-Z0-9._-]"), "_")?.ifBlank { null }
            val manifestVersion = (pkgInfo?.versionName ?: "").replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { null }
            val cleanVer = itemVersion ?: manifestVersion ?: "latest"

            if (isCustom && actualPkg != pkgName) {
                val currentApps = _customStoreItems.value.map { item ->
                    if (item.packageName == pkgName) {
                        item.copy(packageName = actualPkg)
                    } else item
                }
                sharedPreferenceManager.saveCustomStoreItems(currentApps)
                withContext(Dispatchers.Main) {
                    _customStoreItems.value = currentApps
                }
            }

            val dest = File(installDir, "${actualPkg}_${cleanVer}.apk")
            if (dest.exists()) dest.delete()
            if (!tempApk.renameTo(dest)) {
                try {
                    tempApk.copyTo(dest, overwrite = true)
                    tempApk.delete()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to move temp APK to destination: ${e.message}")
                }
            }

            if (actualPkg == XENON_STORE_PACKAGE) {
                withContext(Dispatchers.Main) {
                    _isXenonStoreDownloading.value = false
                    _isXenonStoreDownloaded.value = true
                    _xenonStoreDownloadProgress.value = 1f
                    _currentActionInfo.value = null
                }
                performInstallation(dest, XENON_STORE_PACKAGE, context)
                return@launch
            }

            val method = sharedPreferenceManager.installMethod
            if (method == InstallMethod.SHIZUKU || method == InstallMethod.ROOT) {
                withContext(Dispatchers.Main) {
                    _currentActionInfo.value = "Installing $actualPkg..."
                    activeInstallations[actualPkg] = true
                    updateItemInternalState(actualPkg, AppEntryState.INSTALLING)
                }
                performInstallation(dest, actualPkg, context)
                activeInstallations.remove(actualPkg)
                withContext(Dispatchers.Main) {
                    _currentActionInfo.value = null
                }
            } else {
                withContext(Dispatchers.Main) {
                    _currentActionInfo.value = null
                    refreshItemsState(isCustom)
                    refreshItemsState(!isCustom)
                }
            }
        }
    }

    fun cancelDownload(item: StoreItem, context: Context) {
        com.xenonware.store.service.DownloadService.cancelDownload(context, item.packageName)
        activeDownloads.remove(item.packageName)
        updateItemInternalState(
            item.packageName,
            if (item.installedVersion.isNotEmpty() && item.isOutdated()) AppEntryState.INSTALLED_AND_OUTDATED
            else if (item.installedVersion.isNotEmpty()) AppEntryState.INSTALLED
            else AppEntryState.NOT_INSTALLED
        )
        _currentActionInfo.value = null
        if (item.packageName == XENON_STORE_PACKAGE) {
            _isXenonStoreDownloading.value = false
            _isXenonStoreDownloaded.value = false
            _xenonStoreDownloadProgress.value = 0f
        }
        refreshItemsState(isCustom = true)
        refreshItemsState(isCustom = false)
    }

    fun installApp(item: StoreItem, context: Context) {
        if (item.isCustom && !sharedPreferenceManager.isGitHubLoggedIn) {
            Log.d(TAG, "Cannot install custom GitHub app without GitHub login.")
            return
        }
        if (com.xenonware.store.service.DownloadService.isDownloading(item.packageName) || activeDownloads[item.packageName] == true) {
            Log.d(TAG, "Download for ${item.packageName} is already running. Ignoring.")
            return
        }
        if (activeInstallations[item.packageName] == true) {
            Log.d(TAG, "Installation for ${item.packageName} is already running. Ignoring.")
            return
        }

        // A newly added custom app has no release info yet, so its download URL is blank.
        // Fetch it on demand instead of letting an empty URL reach OkHttp (which would crash).
        if (item.downloadUrl.isBlank()) {
            Log.d(TAG, "No download URL for ${item.packageName}. Fetching release info…")
            viewModelScope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    if (item.isCustom && item.githubUrl.isNotBlank() && item.owner.isNotBlank() && item.repo.isNotBlank()) {
                        fetchGitHubReleaseSync(item, item.owner, item.repo)
                    } else {
                        null
                    }
                }

                if (resolved != null && resolved.downloadUrl.isNotBlank()) {
                    val updated = _customStoreItems.value.map {
                        if (it.packageName == item.packageName) resolved else it
                    }
                    sharedPreferenceManager.saveCustomStoreItems(updated)
                    _customStoreItems.value = updated
                    filterItems()
                    // Retry now that we have a valid URL.
                    installApp(resolved, context)
                } else {
                    _error.value = "Couldn't find a downloadable release for ${item.getName(getCurrentLanguage(context.resources))}."
                }
            }
            return
        }

        val existingApk = getDownloadedApkFile(context, item)
        if (existingApk != null) {
            viewModelScope.launch {
                _currentActionInfo.value = "Installing ${item.getName(getCurrentLanguage(context.resources))}..."
                updateItemInternalState(item.packageName, AppEntryState.INSTALLING)
                activeInstallations[item.packageName] = true

                val extractedPkg = getArchiveInfo(context, existingApk)?.packageName ?: item.packageName
                performInstallation(existingApk, extractedPkg, context)

                activeInstallations.remove(item.packageName)
                _currentActionInfo.value = null
            }
            return
        }

        _currentActionInfo.value = "Downloading ${item.getName(getCurrentLanguage(context.resources))}..."
        activeDownloads[item.packageName] = true
        updateItemInternalState(item.packageName, AppEntryState.DOWNLOADING)

        val installDir = File(context.filesDir, "apks")
        if (!installDir.exists()) installDir.mkdirs()
        cleanupOldApks(context)

        val tempApk = File(installDir, "download_${System.currentTimeMillis()}.apk.tmp")

        com.xenonware.store.service.DownloadService.startDownload(
            context = context,
            item = item,
            downloadUrl = item.downloadUrl,
            destFile = tempApk
        )
    }

    private suspend fun performInstallation(apk: File, pkg: String, context: Context) {
        val method = sharedPreferenceManager.installMethod
        when (method) {
            InstallMethod.SHIZUKU -> executeShizukuInstall(apk, pkg)
            InstallMethod.ROOT -> {
                // To improve root reliability, we copy to /data/local/tmp first
                val tmpApk = File("/data/local/tmp/${pkg}.apk")
                val copyCmd = "cp ${apk.absolutePath} ${tmpApk.absolutePath} && chmod 666 ${tmpApk.absolutePath}"
                val installCmd = "pm install -r ${tmpApk.absolutePath}"
                val cleanupCmd = "rm ${tmpApk.absolutePath}"
                
                val rootResult = executeRootCommand("$copyCmd && $installCmd && $cleanupCmd")
                if (rootResult.success) {
                    handlePackageChanged(pkg)
                } else {
                    _error.value = "Root installation failed: ${rootResult.error.trim().take(100)}"
                    refreshItemsState(false)
                }
            }
            InstallMethod.DEFAULT -> {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", apk)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }

    data class RootResult(val success: Boolean, val error: String)

    private suspend fun executeRootCommand(cmd: String): RootResult = withContext(Dispatchers.IO) {
        try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val outText = process.inputStream.bufferedReader().readText()
            val errText = process.errorStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            RootResult(exitCode == 0, errText.ifEmpty { outText }.ifEmpty { "Exit code $exitCode" })
        } catch (e: Exception) {
            RootResult(false, e.message ?: "Root execution error")
        }
    }

    private fun executeShizukuInstall(apk: File, pkg: String) {
        if (!Shizuku.pingBinder()) {
            _error.value = "Shizuku not running."
            return
        }

        if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(0)
            _error.value = "Requesting Shizuku permission..."
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val shizukuClass = Class.forName("rikka.shizuku.Shizuku")
                val newProcessMethod = shizukuClass.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
                newProcessMethod.isAccessible = true
                
                val tmpPath = "/data/local/tmp/${pkg}_temp.apk"
                
                // 1. Copy APK to /data/local/tmp using sh and cat
                // We use this because shell (Shizuku) often can't access app-private or even external-cache dirs on modern Android
                val catProcess = newProcessMethod.invoke(null, arrayOf("sh", "-c", "cat > $tmpPath"), null, null) as Process
                catProcess.outputStream.use { out ->
                    apk.inputStream().use { inp ->
                        inp.copyTo(out)
                    }
                }
                catProcess.waitFor()
                
                // 2. Perform installation
                // -r: replace, -t: allow test APKs, -d: allow downgrade, -g: grant all permissions
                val installProcess = newProcessMethod.invoke(null, arrayOf("pm", "install", "-r", "-t", "-d", "-g", tmpPath), null, null) as Process
                
                // Read output streams before/during wait to prevent buffer blocking
                val outText = installProcess.inputStream.bufferedReader().readText()
                val errText = installProcess.errorStream.bufferedReader().readText()
                val exitCode = installProcess.waitFor()
                
                Log.d(TAG, "Shizuku install exit: $exitCode")
                Log.d(TAG, "Shizuku install stdout: $outText")
                Log.d(TAG, "Shizuku install stderr: $errText")
                
                // 3. Cleanup
                val rmProcess = newProcessMethod.invoke(null, arrayOf("rm", tmpPath), null, null) as Process
                rmProcess.waitFor()

                if (exitCode == 0) {
                    handlePackageChanged(pkg)
                } else {
                    val errorMsg = errText.ifEmpty { outText }.ifEmpty { "Exit code $exitCode" }
                    withContext(Dispatchers.Main) { 
                        _error.value = "Shizuku install failed: ${errorMsg.trim().take(100)}" 
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Shizuku install error", e)
                withContext(Dispatchers.Main) { _error.value = "Shizuku error: ${e.message}" }
            }
        }
    }

    private fun filterItems() {
        val query = _searchQuery.value.lowercase()
        val usePre = sharedPreferenceManager.checkForPreReleases
        val isCustomEnabled = sharedPreferenceManager.addButtonEnabled
        
        val customItems = if (isCustomEnabled) _customStoreItems.value else emptyList()
        val all = (_cloudStoreItems.value + customItems).distinctBy { it.packageName }
            .filter { item ->
                // Hide Xenon Store itself from the main app list
                if (item.packageName == XENON_STORE_PACKAGE) return@filter false

                // Visibility Logic:
                item.isCustom || 
                item.installedVersion.isNotEmpty() || 
                usePre || 
                item.stableVersion != null || 
                !item.isPrerelease
            }

        _storeItems.value = if (query.isEmpty()) all else all.filter { 
            it.packageName.lowercase().contains(query) || it.nameMap.values.any { n -> n.lowercase().contains(query) }
        }
    }

    private fun updateItemInternalState(pkg: String, state: AppEntryState) {
        val update = { list: List<StoreItem> -> list.map { if (it.packageName == pkg) it.copy(state = state) else it } }
        _cloudStoreItems.value = update(_cloudStoreItems.value)
        _customStoreItems.value = update(_customStoreItems.value)
        filterItems()
    }

    private fun updateItemProgress(pkg: String, bytes: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - (lastUpdateMap[pkg] ?: 0L) < 100 && bytes < total) return
        lastUpdateMap[pkg] = now

        viewModelScope.launch {
            val update = { list: List<StoreItem> ->
                list.map {
                    if (it.packageName == pkg) {
                        it.copy(bytesDownloaded = bytes, fileSize = total)
                    } else it
                }
            }
            _cloudStoreItems.value = update(_cloudStoreItems.value)
            _customStoreItems.value = update(_customStoreItems.value)
            filterItems()
        }
    }

    fun handlePackageChanged(pkg: String) {
        viewModelScope.launch {
            refreshItemsState(isCustom = true)
            refreshItemsState(isCustom = false)
            _currentActionInfo.value = null
            if (pkg == XENON_STORE_PACKAGE) checkForXenonStoreUpdate()
        }
    }

    private fun downloadToString(url: String, callback: (String?) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
            .header("Cache-Control", "no-cache")
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = callback(null)
            override fun onResponse(call: Call, response: Response) = callback(response.body.string())
        })
    }

    fun getXenonStoreDownloadedApk(context: Context): File? {
        val installDir = File(context.filesDir, "apks")
        if (!installDir.exists()) return null

        val info = _xenonStoreUpdateInfo.value ?: return null
        val cleanVer = info.version.replace(Regex("[^a-zA-Z0-9._-]"), "_")

        // 1. Check versioned file
        if (cleanVer.isNotEmpty()) {
            val versionedFile = File(installDir, "${XENON_STORE_PACKAGE}_${cleanVer}.apk")
            if (versionedFile.exists() && versionedFile.length() > 0) {
                val pkgInfo = getArchiveInfo(context, versionedFile)
                if (pkgInfo != null && pkgInfo.packageName == XENON_STORE_PACKAGE) {
                    return versionedFile
                } else {
                    versionedFile.delete()
                }
            }
        }

        // 2. Check default update file
        val defaultUpdateFile = File(installDir, "xenon_store_update.apk")
        if (defaultUpdateFile.exists() && defaultUpdateFile.length() > 0) {
            val pkgInfo = getArchiveInfo(context, defaultUpdateFile)
            if (pkgInfo != null && pkgInfo.packageName == XENON_STORE_PACKAGE) {
                val archiveVer = pkgInfo.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                val targetVer = info.version.removePrefix("v").removePrefix("V")
                if (archiveVer == targetVer) {
                    return defaultUpdateFile
                }
            } else {
                defaultUpdateFile.delete()
            }
        }

        // 3. Check unversioned file
        val unversionedFile = File(installDir, "$XENON_STORE_PACKAGE.apk")
        if (unversionedFile.exists() && unversionedFile.length() > 0) {
            val pkgInfo = getArchiveInfo(context, unversionedFile)
            if (pkgInfo != null && pkgInfo.packageName == XENON_STORE_PACKAGE) {
                val archiveVer = pkgInfo.versionName?.removePrefix("v")?.removePrefix("V") ?: ""
                val targetVer = info.version.removePrefix("v").removePrefix("V")
                if (archiveVer == targetVer) {
                    return unversionedFile
                }
            } else {
                unversionedFile.delete()
            }
        }

        return null
    }

    private fun checkForXenonStoreUpdate() {
        viewModelScope.launch {
            // Use the processed cloud items which already respect the pre-release setting
            val xenonStoreItem = _cloudStoreItems.value.find { it.packageName == XENON_STORE_PACKAGE } ?: return@launch
            if (xenonStoreItem.isOutdated()) {
                _xenonStoreUpdateInfo.value = GithubReleaseInfo(
                    version = xenonStoreItem.newVersion,
                    downloadUrl = xenonStoreItem.downloadUrl
                )
                val context = getApplication<Application>().applicationContext
                val isDownloading = com.xenonware.store.service.DownloadService.isDownloading(XENON_STORE_PACKAGE) || activeDownloads[XENON_STORE_PACKAGE] == true
                _isXenonStoreDownloading.value = isDownloading

                if (isDownloading) {
                    _isXenonStoreDownloaded.value = false
                    val prog = com.xenonware.store.service.DownloadService.getProgress(XENON_STORE_PACKAGE)
                    if (prog != null && prog.totalBytes > 0) {
                        _xenonStoreDownloadProgress.value = (prog.bytesDownloaded.toFloat() / prog.totalBytes).coerceIn(0f, 1f)
                    }
                } else {
                    val downloadedApk = getXenonStoreDownloadedApk(context)
                    val isDownloaded = downloadedApk != null
                    _isXenonStoreDownloaded.value = isDownloaded
                    _xenonStoreDownloadProgress.value = if (isDownloaded) 1f else 0f
                }
            } else {
                _xenonStoreUpdateInfo.value = null
                _isXenonStoreDownloading.value = false
                _isXenonStoreDownloaded.value = false
                _xenonStoreDownloadProgress.value = 0f
            }
        }
    }

    private inner class PackageInstallReceiver : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val pkg = intent?.data?.schemeSpecificPart ?: return
            handlePackageChanged(pkg)
        }
    }
    
    fun onCustomAppsUpdated() {
        loadCustomStoreItems(fetchReleases = true)
    }

    fun onSignedIn() {
        fetchAndRefreshAppList()
    }

    fun verifyAndRefreshPendingInstallations() {
        viewModelScope.launch {
            refreshItemsState(isCustom = true)
            refreshItemsState(isCustom = false)
        }
    }

    fun uninstallApp(item: StoreItem, context: Context) {
        viewModelScope.launch {
            val method = sharedPreferenceManager.installMethod
            when (method) {
                InstallMethod.SHIZUKU -> executeShizukuUninstall(item.packageName)
                InstallMethod.ROOT -> {
                    val rootResult = executeRootCommand("pm uninstall ${item.packageName}")
                    if (rootResult.success) {
                        handlePackageChanged(item.packageName)
                    } else {
                        _error.value = "Root uninstall failed: ${rootResult.error.trim().take(100)}"
                    }
                }
                InstallMethod.DEFAULT -> {
                    val intent = Intent(Intent.ACTION_DELETE).apply {
                        data = "package:${item.packageName}".toUri()
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
            }
        }
    }

    private fun executeShizukuUninstall(pkg: String) {
        if (!Shizuku.pingBinder()) {
            _error.value = "Shizuku not running."
            return
        }

        if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(0)
            _error.value = "Requesting Shizuku permission..."
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val shizukuClass = Class.forName("rikka.shizuku.Shizuku")
                val newProcessMethod = shizukuClass.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
                newProcessMethod.isAccessible = true
                
                val process = newProcessMethod.invoke(null, arrayOf("pm", "uninstall", pkg), null, null) as Process
                
                val outText = process.inputStream.bufferedReader().readText()
                val errText = process.errorStream.bufferedReader().readText()
                val exitCode = process.waitFor()
                
                Log.d(TAG, "Shizuku uninstall exit: $exitCode")

                if (exitCode == 0) {
                    handlePackageChanged(pkg)
                } else {
                    val errorMsg = errText.ifEmpty { outText }.ifEmpty { "Exit code $exitCode" }
                    withContext(Dispatchers.Main) { 
                        _error.value = "Shizuku uninstall failed: ${errorMsg.trim().take(100)}" 
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Shizuku uninstall error", e)
                withContext(Dispatchers.Main) { _error.value = "Shizuku error: ${e.message}" }
            }
        }
    }

    fun openApp(item: StoreItem, context: Context) {
        try {
            val intent = context.packageManager.getLaunchIntentForPackage(item.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } else {
                _error.value = "Cannot open app."
            }
        } catch (e: Exception) {
            _error.value = "Error opening app: ${e.message}"
        }
    }

    fun downloadAndInstallXenonStoreUpdate(context: Context) {
        val info = _xenonStoreUpdateInfo.value ?: return

        if (_isXenonStoreDownloading.value || com.xenonware.store.service.DownloadService.isDownloading(XENON_STORE_PACKAGE) || activeDownloads[XENON_STORE_PACKAGE] == true) {
            Log.d(TAG, "XenonStore update is already downloading. Ignoring.")
            return
        }

        val existingApk = getXenonStoreDownloadedApk(context)
        if (existingApk != null) {
            viewModelScope.launch {
                _currentActionInfo.value = "Installing Xenon Store update..."
                performInstallation(existingApk, XENON_STORE_PACKAGE, context)
                _currentActionInfo.value = null
            }
            return
        }

        viewModelScope.launch {
            _currentActionInfo.value = "Updating Xenon Store..."
            _isXenonStoreDownloading.value = true
            _isXenonStoreDownloaded.value = false
            _xenonStoreDownloadProgress.value = 0f

            val installDir = File(context.filesDir, "apks")
            if (!installDir.exists()) installDir.mkdirs()
            val dest = File(installDir, "xenon_store_update.apk")

            val xenonItem = StoreItem(
                name = "Xenon Store",
                packageName = XENON_STORE_PACKAGE,
                newVersion = info.version,
                githubUrl = "",
                iconPath = ""
            )

            activeDownloads[XENON_STORE_PACKAGE] = true
            com.xenonware.store.service.DownloadService.startDownload(
                context = context,
                item = xenonItem,
                downloadUrl = info.downloadUrl,
                destFile = dest
            )
        }
    }

    private fun parseReleasesResponseBody(body: String): List<GitHubRelease> {
        return try {
            jsonSerializer.decodeFromString<List<GitHubRelease>>(body)
        } catch (_: Exception) {
            try {
                val single = jsonSerializer.decodeFromString<GitHubRelease>(body)
                listOf(single)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private fun fetchReleaseInfoForCustomApps() {
        if (!sharedPreferenceManager.addButtonEnabled) return
        val currentCustom = _customStoreItems.value
        if (currentCustom.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            val deferredList = currentCustom.map { item ->
                async {
                    if (item.isCustom && item.githubUrl.isNotBlank()) {
                        val owner = item.owner
                        val repo = item.repo
                        if (owner.isNotBlank() && repo.isNotBlank()) {
                            val fetchedItem = fetchGitHubReleaseSync(item, owner, repo)
                            if (fetchedItem != null) {
                                return@async fetchedItem
                            }
                        }
                    }
                    item
                }
            }
            val updatedList = deferredList.awaitAll()
            if (updatedList != currentCustom) {
                sharedPreferenceManager.saveCustomStoreItems(updatedList)
                withContext(Dispatchers.Main) {
                    _customStoreItems.value = updatedList
                    refreshItemsState(isCustom = true)
                }
            }
        }
    }

    private fun fetchGitHubReleaseSync(item: StoreItem, owner: String, repo: String): StoreItem? {
        val url = "https://api.github.com/repos/$owner/$repo/releases"
        val reqBuilder = Request.Builder()
            .url(url)
            .addHeader("Accept", "vnd.github+json")

        val token = sharedPreferenceManager.githubToken
        if (token.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer $token")
        }

        return try {
            val response = client.newCall(reqBuilder.build()).execute()
            if (!response.isSuccessful) return null
            val body = response.body.string()
            val releases = parseReleasesResponseBody(body)
            if (releases.isEmpty()) return null

            val usePre = sharedPreferenceManager.checkForPreReleases

            val stableRelease = releases.firstOrNull { !it.prerelease && !it.draft && it.assets.any { a -> a.name.endsWith(".apk", ignoreCase = true) } }
            val preRelease = releases.firstOrNull { it.prerelease && !it.draft && it.assets.any { a -> a.name.endsWith(".apk", ignoreCase = true) } }
            val latestAnyRelease = releases.firstOrNull { !it.draft && it.assets.any { a -> a.name.endsWith(".apk", ignoreCase = true) } }

            val stableVer = stableRelease?.tagName?.ifBlank { stableRelease.name ?: "" }?.removePrefix("v")?.removePrefix("V") ?: ""
            val preVer = preRelease?.tagName?.ifBlank { preRelease.name ?: "" }?.removePrefix("v")?.removePrefix("V") ?: ""

            val selectedRelease = if (usePre) {
                // If pre-releases are enabled, select whichever is genuinely newer between stable and pre-release!
                if (stableRelease != null && preRelease != null) {
                    if (com.xenonware.store.util.Util.isNewerVersion(preVer, stableVer)) {
                        stableRelease
                    } else {
                        preRelease
                    }
                } else {
                    preRelease ?: stableRelease ?: latestAnyRelease
                }
            } else {
                stableRelease ?: latestAnyRelease
            } ?: return null

            val apkAsset = selectedRelease.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) } ?: return null
            val cleanVersion = selectedRelease.tagName.ifBlank { selectedRelease.name ?: "" }
                .removePrefix("v").removePrefix("V")

            val icon = item.iconPath.ifBlank { "https://github.com/$owner.png" }

            item.copy(
                newVersion = cleanVersion,
                downloadUrl = apkAsset.browserDownloadUrl,
                stableVersion = stableVer.ifBlank { null },
                stableDownloadUrl = stableRelease?.assets?.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }?.browserDownloadUrl,
                preVersion = preVer.ifBlank { null },
                preDownloadUrl = preRelease?.assets?.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }?.browserDownloadUrl,
                isPrerelease = selectedRelease.prerelease,
                iconPath = icon
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not fetch GitHub release for $owner/$repo: ${e.message}")
            null
        }
    }

    fun addGitHubRepoConfig(
        owner: String,
        repo: String,
        packageName: String,
    ) {
        viewModelScope.launch {
            val resolvedPkg = if (packageName.startsWith("com.${owner.lowercase().replace("-", "_")}") || packageName.isBlank()) {
                val real = com.xenonware.store.util.GitHubPackageResolver.resolvePackageName(owner, repo, sharedPreferenceManager.githubToken)
                real.ifBlank { packageName }
            } else {
                packageName
            }

            val currentApps = sharedPreferenceManager.loadCustomStoreItems().toMutableList()
            val newApp = StoreItem(
                nameMap = hashMapOf("en" to repo),
                iconPath = "https://github.com/$owner.png",
                githubUrl = "https://github.com/$owner/$repo",
                packageName = resolvedPkg,
                isCustom = true
            )
            val existingIndex = currentApps.indexOfFirst { it.packageName == resolvedPkg || (it.owner.equals(owner, ignoreCase = true) && it.repo.equals(repo, ignoreCase = true)) }
            if (existingIndex != -1) {
                currentApps[existingIndex] = newApp
            } else {
                currentApps.add(newApp)
            }
            sharedPreferenceManager.saveCustomStoreItems(currentApps)
            // Fetch the release info immediately so the new app has a download URL
            // (and version) available right away, without waiting for a full refresh.
            loadCustomStoreItems(fetchReleases = true)
        }
    }

    fun setSearchQuery(q: String) { _searchQuery.value = q; filterItems() }
    fun showToast(m: String) { _toastMessage.value = m }
    fun clearError() { _error.value = null }

    override fun onCleared() {
        sharedPreferenceManager.sharedPreferences.unregisterOnSharedPreferenceChangeListener(prefListener)
        if (isPackageReceiverRegistered) {
            try { getApplication<Application>().unregisterReceiver(packageInstallReceiver) } catch (_: Exception) {}
        }
    }

    data class GithubReleaseInfo(val version: String, val downloadUrl: String)
}
