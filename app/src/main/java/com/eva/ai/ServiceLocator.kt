package com.eva.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.room.Room
import com.eva.ai.data.EvaDb
import com.eva.ai.data.SecureKeyStore
import com.eva.ai.data.SettingsStore
import com.eva.ai.net.GeminiClient
import com.eva.ai.net.LiveData
import com.eva.ai.net.LocalLlmClient
import com.eva.ai.mediapipe.GestureControlEngine
import com.eva.ai.mediapipe.OfflineGemmaManager
import com.eva.ai.mediapipe.SmartMemoryEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Tiny manual DI container (keeps the project dependency-light and easy to read). */
class ServiceLocator(val app: Context) {
    val db: EvaDb = Room.databaseBuilder(app, EvaDb::class.java, "eva.db")
        .addMigrations(EvaDb.MIGRATION_1_2)
        .fallbackToDestructiveMigration()
        .build()
    val keys = SecureKeyStore(app)
    val settings = SettingsStore(app)
    val gemini = GeminiClient()
    val localLlm = LocalLlmClient()
    val live = LiveData()
    val smartMemory by lazy { SmartMemoryEngine(app) }
    val gestures by lazy { GestureControlEngine(app) }
    val offlineGemma by lazy { OfflineGemmaManager(app) }

    private val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val _online = MutableStateFlow(isOnlineNow())
    /** Updates automatically when connectivity changes, so the UI can show offline status and reconnect. */
    val online: StateFlow<Boolean> = _online

    fun isOnlineNow(): Boolean {
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    init {
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { _online.value = isOnlineNow() }
                override fun onLost(network: Network) { _online.value = isOnlineNow() }
                override fun onCapabilitiesChanged(network: Network, nc: NetworkCapabilities) { _online.value = isOnlineNow() }
            }
        )
        // First-launch seed from local.properties (personal prototype). Never overwrites a key the user saved.
        if (BuildConfig.SEED_API_KEY.isNotBlank() && !keys.hasKey()) keys.save(BuildConfig.SEED_API_KEY)
    }
}
