package com.tablemaster25.app

import android.app.Application
import com.tablemaster25.app.audio.SoundEffectsManager
import com.tablemaster25.app.audio.TtsSpeaker
import com.tablemaster25.app.data.local.AppDatabase
import com.tablemaster25.app.data.remote.SupabaseClient
import com.tablemaster25.app.data.repository.GameRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TableMasterApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var database: AppDatabase
        private set
    lateinit var supabaseClient: SupabaseClient
        private set
    lateinit var repository: GameRepository
        private set
    lateinit var soundManager: SoundEffectsManager
        private set
    lateinit var ttsSpeaker: TtsSpeaker
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        supabaseClient = SupabaseClient(this)
        repository = GameRepository(database, supabaseClient)
        soundManager = SoundEffectsManager(this)
        ttsSpeaker = TtsSpeaker(this)

        appScope.launch {
            repository.ensureInitialized()
        }
    }

    override fun onTerminate() {
        ttsSpeaker.shutdown()
        super.onTerminate()
    }
}
