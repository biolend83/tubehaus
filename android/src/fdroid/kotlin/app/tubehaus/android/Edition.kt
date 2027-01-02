package app.tubehaus.android

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import java.util.concurrent.Executor

/** The F-Droid edition (-Pfdroid=true): new versions come from F-Droid, and everything is built from source, so no Cronet. */
internal object Edition {
    const val UPDATES = false
    const val QUIC = false

    fun install(app: Context, url: String, progress: (Float) -> Unit, done: (Boolean) -> Unit): Boolean = false

    @UnstableApi
    fun quic(ctx: Context, exec: Executor): (() -> DataSource)? = null
}
