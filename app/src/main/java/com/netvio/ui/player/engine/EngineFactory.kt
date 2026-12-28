package com.netvio.ui.player.engine

import android.content.Context

// Creates the one player engine (Exo).
object EngineFactory {

    fun create(kind: EngineKind, context: Context): PlayerEngine =
        ExoEngine(context.applicationContext)

    fun create(engineName: String?, context: Context): PlayerEngine =
        create(EngineKind.EXO, context)
}
