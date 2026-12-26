package com.example

import android.app.Application
import com.example.data.BoltFetchDatabase
import com.example.data.SettingsRepository
import com.example.engine.ChunkedDownloadEngine
import com.example.engine.DualNetworkManager
import com.example.engine.LinkInspector
import com.example.engine.TorrentEngine
import com.example.engine.YoutubeDLEngine

class BoltFetchApp : Application() {

    lateinit var database: BoltFetchDatabase
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var networkManager: DualNetworkManager
        private set
    lateinit var youtubeDLEngine: YoutubeDLEngine
        private set
    lateinit var torrentEngine: TorrentEngine
        private set
    lateinit var linkInspector: LinkInspector
        private set
    lateinit var downloadEngine: ChunkedDownloadEngine
        private set

    override fun onCreate() {
        super.onCreate()
        database = BoltFetchDatabase.getInstance(this)
        settingsRepository = SettingsRepository(this)
        networkManager = DualNetworkManager(this).apply { startMonitoring() }
        youtubeDLEngine = YoutubeDLEngine(this)
        torrentEngine = TorrentEngine(this)
        linkInspector = LinkInspector(networkManager, youtubeDLEngine)
        downloadEngine = ChunkedDownloadEngine(
            context = this,
            dao = database.downloadDao(),
            networkManager = networkManager,
            linkInspector = linkInspector,
            youtubeDLEngine = youtubeDLEngine,
            torrentEngine = torrentEngine,
            settingsRepository = settingsRepository,
        )
    }

    override fun onTerminate() {
        networkManager.stopMonitoring()
        super.onTerminate()
    }
}
