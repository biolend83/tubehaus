package androidx.compose.runtime

import app.tubehaus.engine.Sys

// The one piece of Compose the shared data code uses (a map the screens watch): without screens, a plain map.
fun <K : Any, V : Any> mutableStateMapOf(): MutableMap<K, V> = Sys.concurrentMap()
