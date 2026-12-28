package com.netvio.ui.player.engine

import android.content.Context

// Creates exactly one engine: the idle engine is never
// instantiated, so its native libraries never load. The
// MPV library itself loads lazily inside MpvEngine on
// first surface attach / load, not before.
object EngineFactory {

    fun create(kind: EngineKind, context: Context): PlayerEngine =
        when (kind) {
            EngineKind.MPV -> MpvEngine(context.applicationContext)
            EngineKind.EXO -> ExoEngine(context.applicationContext)
        }

    // Settings-string form: "exo" picks Exo, anything else
    // (including null) is MPV, the default engine.
    fun create(engineName: String?, context: Context): PlayerEngine =
        create(
            if (engineName?.trim()?.lowercase() == "exo") {
                EngineKind.EXO
            } else {
                EngineKind.MPV
            },
            context,
        )
}
