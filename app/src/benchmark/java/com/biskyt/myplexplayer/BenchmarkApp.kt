package com.biskyt.myplexplayer

/**
 * The app in the benchmark builds only (benchmarkRelease and nonMinifiedRelease, see the :baselineprofile module):
 * plex.tv and Plex's other online services are the benchmark's stand-in on the device itself (its PlexTvStandIn). So
 * the benchmarks sign in with no Plex account, and nothing goes to the real plex.tv. Release and debug builds do not
 * have this class.
 */
class BenchmarkApp : MyPlexApp() {
    override fun onCreate() {
        super.onCreate()
        container.plex.apply {
            plexTv = STAND_IN
            plexGuide = STAND_IN
            plexDiscover = STAND_IN
        }
    }

    private companion object {
        /** The address of the benchmark's PlexTvStandIn: the same fixed port. */
        const val STAND_IN = "http://127.0.0.1:8765"
    }
}
