package dev.dshstudio.jetbrains.platform

/**
 * Version policy: the 0.2 line only, with the install command pinned to the engine version.
 *
 * The node floor follows `import.meta.main` in `lib/bin.js`, available from 22.18.0 / 24.2.0;
 * older versions exit silently. The engine declares >=24.9 but starts on 22.18.
 */
object VersionPolicy {
    const val ENGINE_RANGE = ">=0.2.0 <0.3.0"
    const val ENGINE_VERSION = "0.2.2-rc.5"
    const val MIN_NODE_VERSION = "22.18.0"

    /** Compares the first three segments only; a `v` prefix and a prerelease suffix are ignored. Unparsable input returns 0. */
    fun compareVersions(left: String, right: String): Int {
        val a = parse(left) ?: return 0
        val b = parse(right) ?: return 0
        for (index in 0..2) {
            val difference = a[index] - b[index]
            if (difference != 0) return difference
        }
        return 0
    }

    /** Unparsable versions count as unsupported, never as compatible. */
    fun inEngineRange(version: String): Boolean {
        if (parse(version) == null) return false
        return compareVersions(version, "0.2.0") >= 0 && compareVersions(version, "0.3.0") < 0
    }

    fun meetsMinimumNode(version: String): Boolean =
        parse(version) != null && compareVersions(version, MIN_NODE_VERSION) >= 0

    private fun parse(version: String): IntArray? {
        val match = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)").find(version.trim()) ?: return null
        return intArrayOf(
            match.groupValues[1].toIntOrNull() ?: return null,
            match.groupValues[2].toIntOrNull() ?: return null,
            match.groupValues[3].toIntOrNull() ?: return null,
        )
    }
}
