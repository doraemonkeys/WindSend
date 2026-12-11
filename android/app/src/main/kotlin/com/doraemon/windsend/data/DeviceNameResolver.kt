package com.doraemon.windsend.data

/**
 * Pure-JVM device display-name conflict resolver ensuring Quick Pair never produces duplicate
 * device cards while preserving human-readable suffixes (`Desktop (2)`, `Desktop (3)`).
 */
object DeviceNameResolver {
    const val DEFAULT_DEVICE_NAME: String = "Desktop"

    fun nextAvailableName(requestedName: String, existingNames: Collection<String>): String {
        val base = requestedName.trim().ifEmpty { DEFAULT_DEVICE_NAME }
        val taken = existingNames.mapTo(HashSet(existingNames.size)) { it.trim() }
        if (base !in taken) {
            return base
        }
        var suffix = 2
        while (true) {
            val candidate = "$base ($suffix)"
            if (candidate !in taken) {
                return candidate
            }
            suffix++
        }
    }
}
