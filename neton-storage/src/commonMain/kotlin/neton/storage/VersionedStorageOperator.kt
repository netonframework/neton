package neton.storage

/** An opaque provider identifier scoped to its original storage operator and object path. */
data class StorageObjectVersion(val id: String) {
    init {
        require(id.length in 1..1024 && !id.equals("null", ignoreCase = true) && id.all { it in '!'..'~' && it != ',' }) {
            "Invalid storage object version"
        }
    }
}

enum class StorageVersionAbsence { CONFIRMED_ABSENT, PRESENT, INCONCLUSIVE }

/** Optional capability for exact object versions. A version identifies bytes; it does not protect them from deletion. */
interface VersionedStorageOperator : StorageOperator {
    /**
     * Capture the version from this write's provider receipt, never from a later lookup.
     * If the receipt is missing or ambiguous, the write may have committed. Do not substitute the latest version.
     */
    suspend fun writeVersioned(path: String, data: ByteArray, options: WriteOptions = WriteOptions(overwrite = false)): StorageObjectVersion

    /**
     * Read only [version], verifying the response version before accepting a complete body up to [maxBytes].
     * [StorageNotFoundException] means the provider specifically reported a missing object or version.
     */
    suspend fun readVersion(path: String, version: StorageObjectVersion, maxBytes: Int): ByteArray

    /**
     * Make one bounded attempt to delete [version] only. Acknowledgement is not proof of absence;
     * if required, verify with [probeVersionAbsence] on the same operator and path.
     */
    suspend fun deleteVersion(path: String, version: StorageObjectVersion)

    /**
     * Read-only check of the pinned version. Only [StorageVersionAbsence.CONFIRMED_ABSENT] proves
     * provider-reported absence; lack of support, ambiguous responses and failures are inconclusive.
     */
    suspend fun probeVersionAbsence(path: String, version: StorageObjectVersion): StorageVersionAbsence =
        StorageVersionAbsence.INCONCLUSIVE
}
