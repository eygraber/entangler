package com.toasttab.entangler

import java.nio.file.Path

/** An installation at [root] whose worker keeps what it writes in directories of its own under `state` beside it. */
internal fun homeAt(root: Path): Home {
    val state = root.resolveSibling("${root.fileName}-state")
    return Home(root, 47912, Directories(state.resolve("logs"), state.resolve("cache"), state.resolve("run"), state.resolve("config")))
}
