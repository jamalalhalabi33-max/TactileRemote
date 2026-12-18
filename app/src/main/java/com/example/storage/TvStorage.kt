package com.example.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.TvBrand
import com.example.model.TvDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "tactile_settings")

class TvStorage(private val context: Context) {
    private val keyLastUsedId = stringPreferencesKey("last_used_device_id")
    private val keySavedDevices = stringPreferencesKey("saved_devices_json")
    private val keyLgClientKeys = stringPreferencesKey("lg_client_keys_json")
    private val keyLgPorts = stringPreferencesKey("lg_ports_json")
    private val keyAtvCert = stringPreferencesKey("atv_client_cert_der")
    private val keyAtvKey = stringPreferencesKey("atv_client_key_der")
    private val keyIsDarkTheme = booleanPreferencesKey("manual_is_dark_theme")

    private val writeMutex = Mutex()
    private val backupPrefs: SharedPreferences by lazy {
        context.applicationContext.getSharedPreferences(BACKUP_PREFS_NAME, Context.MODE_PRIVATE)
    }

    val isDarkThemeFlow: Flow<Boolean> = context.dataStore.data
        .map { preferences -> preferences[keyIsDarkTheme] ?: true }
        .distinctUntilChanged()

    suspend fun setDarkTheme(isDark: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[keyIsDarkTheme] = isDark
        }
    }

    val savedDevicesFlow: Flow<List<TvDevice>> = context.dataStore.data
        .map { preferences ->
            val jsonStr = preferences[keySavedDevices]
                ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                ?: "[]"
            val keyMap = parseStringMap(
                preferences[keyLgClientKeys] ?: backupPrefs.getString(BACKUP_CLIENT_KEYS, null)
            )
            val portMap = parseIntMap(
                preferences[keyLgPorts] ?: backupPrefs.getString(BACKUP_PORTS, null)
            )
            parseDevices(jsonStr).map { dev ->
                enrichFromMaps(dev, keyMap, portMap)
            }
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    val lastUsedDeviceIdFlow: Flow<String?> = context.dataStore.data
        .map { preferences -> preferences[keyLastUsedId] ?: backupPrefs.getString(BACKUP_LAST_USED_ID, null) }
        .distinctUntilChanged()

    suspend fun getLastUsedDevice(): TvDevice? {
        val devices = savedDevicesFlow.first().filterNot { com.example.discovery.NetworkUtils.isSelfIp(it.ip) }
        val lastId = lastUsedDeviceIdFlow.first()
        return devices.firstOrNull { it.id == lastId } ?: devices.firstOrNull()
    }

    suspend fun resolveDevice(device: TvDevice): TvDevice = writeMutex.withLock {
        val prefs = context.dataStore.data.first()
        val existingJson = prefs[keySavedDevices]
            ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
            ?: "[]"
        val keysJson = prefs[keyLgClientKeys]
            ?: backupPrefs.getString(BACKUP_CLIENT_KEYS, null)
        val portsJson = prefs[keyLgPorts]
            ?: backupPrefs.getString(BACKUP_PORTS, null)

        val existing = parseDevices(existingJson)
        val keyMap = parseStringMap(keysJson)
        val portMap = parseIntMap(portsJson)

        val matched = findMatchingDevice(existing, device)
        if (matched != null) {
            val mergedKey = device.clientKey?.takeIf { it.isNotBlank() }
                ?: matched.clientKey?.takeIf { it.isNotBlank() }
                ?: lookupKey(keyMap, device, matched)
            val mergedPort = lookupPort(portMap, device, matched)
                ?: if (matched.port == 3000 || matched.port == 3001) matched.port else device.port
            val mergedCustom = device.customName ?: matched.customName
            val mergedName = mergedCustom
                ?: if (matched.customName != null) matched.name
                else if (isGenericTvName(device.name) && !isGenericTvName(matched.name)) matched.name
                else device.name.ifBlank { matched.name }
            val mergedUuid = device.uuid ?: matched.uuid
            val mergedIp = if (device.ip.isNotBlank()) device.ip else matched.ip
            val mergedHardwareName = matched.hardwareName
                ?: device.hardwareName
                ?: device.name.takeIf { it.isNotBlank() && it != mergedCustom }
                ?: matched.name.takeIf { it.isNotBlank() && it != matched.customName }
            device.copy(
                id = matched.id,
                name = mergedName,
                ip = mergedIp,
                port = mergedPort,
                clientKey = mergedKey,
                customName = mergedCustom,
                uuid = mergedUuid,
                hardwareName = mergedHardwareName
            )
        } else {
            val storedKey = device.clientKey?.takeIf { it.isNotBlank() } ?: lookupKey(keyMap, device, null)
            val storedPort = lookupPort(portMap, device, null) ?: device.port
            device.copy(
                clientKey = storedKey,
                port = storedPort,
                hardwareName = device.hardwareName ?: device.name.takeIf { it.isNotBlank() && it != device.customName }
            )
        }
    }

    suspend fun saveDevice(device: TvDevice) {
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) return
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                val existingJson = preferences[keySavedDevices]
                    ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                    ?: "[]"
                val keysJson = preferences[keyLgClientKeys]
                    ?: backupPrefs.getString(BACKUP_CLIENT_KEYS, null)
                val portsJson = preferences[keyLgPorts]
                    ?: backupPrefs.getString(BACKUP_PORTS, null)

                val existing = parseDevices(existingJson).toMutableList()
                val keyMap = parseStringMap(keysJson).toMutableMap()
                val portMap = parseIntMap(portsJson).toMutableMap()

                val index = findMatchingIndex(existing, device)
                val finalDevice: TvDevice
                if (index >= 0) {
                    val old = existing[index]
                    val mergedKey = device.clientKey?.takeIf { it.isNotBlank() }
                        ?: old.clientKey?.takeIf { it.isNotBlank() }
                        ?: lookupKey(keyMap, device, old)
                    val mergedCustom = device.customName ?: old.customName
                    val mergedName = mergedCustom
                        ?: if (old.customName != null) old.name
                        else if (isGenericTvName(device.name) && !isGenericTvName(old.name)) old.name
                        else device.name.ifBlank { old.name }
                    val mergedUuid = device.uuid ?: old.uuid
                    val mergedPort = lookupPort(portMap, device, old)
                        ?: if (device.port != 3001 && device.port != 6466) device.port else old.port
                    val stableId = old.id.ifBlank { device.id }
                    val updatedIp = if (device.ip.isNotBlank()) device.ip else old.ip
                    val mergedHardwareName = old.hardwareName
                        ?: device.hardwareName
                        ?: device.name.takeIf { it.isNotBlank() && it != mergedCustom }
                        ?: old.name.takeIf { it.isNotBlank() && it != old.customName }
                    finalDevice = device.copy(
                        id = stableId,
                        name = mergedName,
                        ip = updatedIp,
                        port = mergedPort,
                        clientKey = mergedKey,
                        customName = mergedCustom,
                        uuid = mergedUuid,
                        hardwareName = mergedHardwareName
                    )
                    existing[index] = finalDevice
                } else {
                    val storedKey = device.clientKey?.takeIf { it.isNotBlank() } ?: lookupKey(keyMap, device, null)
                    val storedPort = lookupPort(portMap, device, null) ?: device.port
                    val hwName = device.hardwareName
                        ?: device.name.takeIf { it.isNotBlank() && it != device.customName }
                    finalDevice = device.copy(
                        clientKey = storedKey,
                        port = storedPort,
                        hardwareName = hwName
                    )
                    existing.add(finalDevice)
                }

                if (!finalDevice.clientKey.isNullOrBlank()) {
                    storeKeysForDevice(keyMap, finalDevice, finalDevice.clientKey)
                    storeKeysForDevice(keyMap, device, finalDevice.clientKey)
                }
                val serializedDevices = serializeDevices(existing)
                val serializedKeys = serializeStringMap(keyMap)
                preferences[keyLgClientKeys] = serializedKeys
                preferences[keySavedDevices] = serializedDevices
                preferences[keyLastUsedId] = finalDevice.id

                mirrorToBackupPrefs(
                    devicesJson = serializedDevices,
                    keysJson = serializedKeys,
                    lastUsedId = finalDevice.id
                )
            }
        }
    }

    suspend fun renameDevice(deviceId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                val existingJson = preferences[keySavedDevices]
                    ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                    ?: "[]"
                val existing = parseDevices(existingJson).toMutableList()
                val index = existing.indexOfFirst { it.id == deviceId || it.ip == deviceId }
                if (index >= 0) {
                    val old = existing[index]
                    val hwName = old.hardwareName
                        ?: old.name.takeIf { it.isNotBlank() && it != old.customName }
                    existing[index] = old.copy(
                        name = trimmed,
                        customName = trimmed,
                        hardwareName = hwName
                    )
                    val serializedDevices = serializeDevices(existing)
                    preferences[keySavedDevices] = serializedDevices
                    mirrorToBackupPrefs(devicesJson = serializedDevices)
                }
            }
        }
    }

    suspend fun saveClientKey(device: TvDevice, clientKey: String?) {
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) return
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                val existingJson = preferences[keySavedDevices]
                    ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                    ?: "[]"
                val keysJson = preferences[keyLgClientKeys]
                    ?: backupPrefs.getString(BACKUP_CLIENT_KEYS, null)

                val existing = parseDevices(existingJson).toMutableList()
                val keyMap = parseStringMap(keysJson).toMutableMap()
                val keyToStore = clientKey?.takeIf { it.isNotBlank() }

                val index = findMatchingIndex(existing, device)
                if (index >= 0) {
                    val updated = existing[index].copy(
                        ip = if (device.ip.isNotBlank()) device.ip else existing[index].ip,
                        clientKey = keyToStore,
                        uuid = existing[index].uuid ?: device.uuid
                    )
                    existing[index] = updated
                    if (keyToStore != null) {
                        storeKeysForDevice(keyMap, updated, keyToStore)
                        storeKeysForDevice(keyMap, device, keyToStore)
                    } else {
                        removeKeysForDevice(keyMap, updated)
                        removeKeysForDevice(keyMap, device)
                    }
                } else if (keyToStore != null) {
                    val inserted = device.copy(clientKey = keyToStore)
                    existing.add(inserted)
                    storeKeysForDevice(keyMap, inserted, keyToStore)
                } else {
                    removeKeysForDevice(keyMap, device)
                }

                val serializedDevices = serializeDevices(existing)
                val serializedKeys = serializeStringMap(keyMap)
                preferences[keyLgClientKeys] = serializedKeys
                preferences[keySavedDevices] = serializedDevices
                mirrorToBackupPrefs(devicesJson = serializedDevices, keysJson = serializedKeys)
            }
        }
    }

    suspend fun updateClientKey(deviceId: String, clientKey: String?) {
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                val existingJson = preferences[keySavedDevices]
                    ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                    ?: "[]"
                val keysJson = preferences[keyLgClientKeys]
                    ?: backupPrefs.getString(BACKUP_CLIENT_KEYS, null)

                val existing = parseDevices(existingJson).toMutableList()
                val keyMap = parseStringMap(keysJson).toMutableMap()
                val index = existing.indexOfFirst { it.id == deviceId || it.ip == deviceId || it.uuid == deviceId }
                val keyToStore = if (clientKey.isNullOrEmpty()) null else clientKey
                if (index >= 0) {
                    val updated = existing[index].copy(clientKey = keyToStore)
                    existing[index] = updated
                    if (keyToStore != null) {
                        storeKeysForDevice(keyMap, updated, keyToStore)
                    } else {
                        removeKeysForDevice(keyMap, updated)
                    }
                    val serializedDevices = serializeDevices(existing)
                    val serializedKeys = serializeStringMap(keyMap)
                    preferences[keyLgClientKeys] = serializedKeys
                    preferences[keySavedDevices] = serializedDevices
                    mirrorToBackupPrefs(devicesJson = serializedDevices, keysJson = serializedKeys)
                }
            }
        }
    }

    suspend fun saveResolvedPort(device: TvDevice, port: Int) {
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) return
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                val existingJson = preferences[keySavedDevices]
                    ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                    ?: "[]"
                val portsJson = preferences[keyLgPorts]
                    ?: backupPrefs.getString(BACKUP_PORTS, null)

                val existing = parseDevices(existingJson).toMutableList()
                val portMap = parseIntMap(portsJson).toMutableMap()
                val index = findMatchingIndex(existing, device)
                if (index >= 0) {
                    val updated = existing[index].copy(port = port)
                    existing[index] = updated
                    storePortsForDevice(portMap, updated, port)
                    storePortsForDevice(portMap, device, port)
                    val serializedDevices = serializeDevices(existing)
                    preferences[keySavedDevices] = serializedDevices
                    mirrorToBackupPrefs(devicesJson = serializedDevices)
                } else {
                    storePortsForDevice(portMap, device, port)
                }
                val serializedPorts = serializeIntMap(portMap)
                preferences[keyLgPorts] = serializedPorts
                mirrorToBackupPrefs(portsJson = serializedPorts)
            }
        }
    }

    suspend fun setLastUsedId(id: String) {
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                preferences[keyLastUsedId] = id
                mirrorToBackupPrefs(lastUsedId = id)
            }
        }
    }

    suspend fun removeDevice(id: String) {
        writeMutex.withLock {
            context.dataStore.edit { preferences ->
                val existingJson = preferences[keySavedDevices]
                    ?: backupPrefs.getString(BACKUP_SAVED_DEVICES, null)
                    ?: "[]"
                val keysJson = preferences[keyLgClientKeys]
                    ?: backupPrefs.getString(BACKUP_CLIENT_KEYS, null)
                val portsJson = preferences[keyLgPorts]
                    ?: backupPrefs.getString(BACKUP_PORTS, null)

                val existing = parseDevices(existingJson).toMutableList()
                val toRemove = existing.filter { it.id == id || it.ip == id || it.uuid == id }
                existing.removeAll { it.id == id || it.ip == id || it.uuid == id }

                val keyMap = parseStringMap(keysJson).toMutableMap()
                val portMap = parseIntMap(portsJson).toMutableMap()
                for (dev in toRemove) {
                    removeKeysForDevice(keyMap, dev)
                    removePortsForDevice(portMap, dev)
                }
                keyMap.remove(id)
                keyMap.remove("id:$id")
                portMap.remove(id)
                portMap.remove("id:$id")

                val serializedDevices = serializeDevices(existing)
                val serializedKeys = serializeStringMap(keyMap)
                val serializedPorts = serializeIntMap(portMap)
                val nextLastUsed = if (preferences[keyLastUsedId] == id) {
                    existing.firstOrNull()?.id ?: ""
                } else {
                    preferences[keyLastUsedId] ?: ""
                }

                preferences[keyLgClientKeys] = serializedKeys
                preferences[keyLgPorts] = serializedPorts
                preferences[keySavedDevices] = serializedDevices
                if (preferences[keyLastUsedId] == id) {
                    preferences[keyLastUsedId] = nextLastUsed
                }
                mirrorToBackupPrefs(
                    devicesJson = serializedDevices,
                    keysJson = serializedKeys,
                    portsJson = serializedPorts,
                    lastUsedId = nextLastUsed
                )
            }
        }
    }

    suspend fun getAtvCredentials(): Pair<String?, String?> = writeMutex.withLock {
        val prefs = context.dataStore.data.first()
        val dsCert = prefs[keyAtvCert]?.takeIf { it.isNotBlank() }
        val dsKey = prefs[keyAtvKey]?.takeIf { it.isNotBlank() }
        if (dsCert != null && dsKey != null) {
            // Ensure redundant backup mirror is populated for older installs upgrading to this version
            if (backupPrefs.getString(BACKUP_ATV_CERT, null).isNullOrBlank()) {
                backupPrefs.edit()
                    .putString(BACKUP_ATV_CERT, dsCert)
                    .putString(BACKUP_ATV_KEY, dsKey)
                    .apply()
            }
            return@withLock Pair(dsCert, dsKey)
        }

        val spCert = backupPrefs.getString(BACKUP_ATV_CERT, null)?.takeIf { it.isNotBlank() }
        val spKey = backupPrefs.getString(BACKUP_ATV_KEY, null)?.takeIf { it.isNotBlank() }
        if (spCert != null && spKey != null) {
            context.dataStore.edit { p ->
                p[keyAtvCert] = spCert
                p[keyAtvKey] = spKey
            }
            return@withLock Pair(spCert, spKey)
        }
        Pair(null, null)
    }

    suspend fun saveAtvCredentials(certDerB64: String, keyDerB64: String) {
        writeMutex.withLock {
            backupPrefs.edit()
                .putString(BACKUP_ATV_CERT, certDerB64)
                .putString(BACKUP_ATV_KEY, keyDerB64)
                .commit()
            context.dataStore.edit { preferences ->
                preferences[keyAtvCert] = certDerB64
                preferences[keyAtvKey] = keyDerB64
            }
        }
    }

    private fun mirrorToBackupPrefs(
        devicesJson: String? = null,
        keysJson: String? = null,
        portsJson: String? = null,
        lastUsedId: String? = null
    ) {
        backupPrefs.edit().apply {
            devicesJson?.let { putString(BACKUP_SAVED_DEVICES, it) }
            keysJson?.let { putString(BACKUP_CLIENT_KEYS, it) }
            portsJson?.let { putString(BACKUP_PORTS, it) }
            lastUsedId?.let { putString(BACKUP_LAST_USED_ID, it) }
            apply()
        }
    }

    internal fun findMatchingIndex(list: List<TvDevice>, target: TvDevice): Int {
        if (!target.uuid.isNullOrBlank()) {
            val byUuid = list.indexOfFirst { !it.uuid.isNullOrBlank() && it.uuid.equals(target.uuid, ignoreCase = true) }
            if (byUuid >= 0) return byUuid
        }
        val byId = list.indexOfFirst { it.id == target.id }
        if (byId >= 0) return byId
        val byIp = list.indexOfFirst { it.brand == target.brand && it.ip.equals(target.ip, ignoreCase = true) }
        if (byIp >= 0) return byIp

        // DHCP IP change fallback: match unique non-generic TV name or hardwareName on same brand
        val targetNorms = listOfNotNull(target.hardwareName, target.name)
            .map { normalizeName(it) }
            .filter { it.isNotEmpty() && !isGenericNormalizedName(it) }
            .distinct()
        if (targetNorms.isNotEmpty()) {
            val byName = list.indexOfFirst { existing ->
                if (existing.brand != target.brand) return@indexOfFirst false
                val existingNorms = listOfNotNull(existing.hardwareName, existing.name)
                    .map { normalizeName(it) }
                    .filter { it.isNotEmpty() && !isGenericNormalizedName(it) }
                existingNorms.any { it in targetNorms }
            }
            if (byName >= 0) return byName
        }
        return -1
    }

    private fun findMatchingDevice(list: List<TvDevice>, target: TvDevice): TvDevice? {
        val idx = findMatchingIndex(list, target)
        return if (idx >= 0) list[idx] else null
    }

    private fun normalizeName(name: String): String =
        name.lowercase()
            .replace("_androidtvremote2", "")
            .replace("._tcp", "")
            .replace(".local", "")
            .replace(Regex("[^a-z0-9]"), "")
            .trim()

    private fun isGenericNormalizedName(norm: String): Boolean =
        norm == "androidtv" || norm == "googletv" || norm == "chromecast" ||
            norm == "lgwebostv" || norm == "lgtv" || norm == "lgsmarttv"

    private fun isGenericTvName(name: String): Boolean =
        isGenericNormalizedName(normalizeName(name))

    private fun deviceKeys(device: TvDevice): List<String> {
        val keys = mutableListOf<String>()
        if (!device.uuid.isNullOrBlank()) {
            keys.add("uuid:${device.uuid.lowercase()}")
        }
        if (device.id.isNotBlank()) {
            keys.add("id:${device.id}")
            keys.add(device.id)
        }
        if (device.ip.isNotBlank()) {
            keys.add("ip:${device.brand.name}:${device.ip}")
            keys.add("${device.brand.name}_${device.ip}")
        }
        listOfNotNull(device.hardwareName, device.name)
            .map { normalizeName(it) }
            .filter { it.isNotEmpty() && !isGenericNormalizedName(it) }
            .distinct()
            .forEach { normName ->
                keys.add("name:${device.brand.name}:$normName")
            }
        return keys
    }

    private fun storeKeysForDevice(map: MutableMap<String, String>, device: TvDevice, clientKey: String) {
        for (k in deviceKeys(device)) {
            map[k] = clientKey
        }
    }

    private fun removeKeysForDevice(map: MutableMap<String, String>, device: TvDevice) {
        for (k in deviceKeys(device)) {
            map.remove(k)
        }
    }

    private fun storePortsForDevice(map: MutableMap<String, Int>, device: TvDevice, port: Int) {
        for (k in deviceKeys(device)) {
            map[k] = port
        }
    }

    private fun removePortsForDevice(map: MutableMap<String, Int>, device: TvDevice) {
        for (k in deviceKeys(device)) {
            map.remove(k)
        }
    }

    private fun lookupKey(map: Map<String, String>, primary: TvDevice, secondary: TvDevice?): String? {
        for (k in deviceKeys(primary)) {
            map[k]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (secondary != null) {
            for (k in deviceKeys(secondary)) {
                map[k]?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return null
    }

    private fun lookupPort(map: Map<String, Int>, primary: TvDevice, secondary: TvDevice?): Int? {
        for (k in deviceKeys(primary)) {
            map[k]?.let { return it }
        }
        if (secondary != null) {
            for (k in deviceKeys(secondary)) {
                map[k]?.let { return it }
            }
        }
        return null
    }

    private fun enrichFromMaps(
        device: TvDevice,
        keyMap: Map<String, String>,
        portMap: Map<String, Int>
    ): TvDevice {
        val key = device.clientKey?.takeIf { it.isNotBlank() } ?: lookupKey(keyMap, device, null)
        val port = lookupPort(portMap, device, null) ?: device.port
        return if (key != device.clientKey || port != device.port) {
            device.copy(clientKey = key, port = port)
        } else {
            device
        }
    }

    private fun parseStringMap(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (v.isNotBlank()) map[k] = v
            }
        } catch (_: Exception) {}
        return map
    }

    private fun serializeStringMap(map: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun parseIntMap(json: String?): Map<String, Int> {
        if (json.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, Int>()
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optInt(k, -1)
                if (v > 0) map[k] = v
            }
        } catch (_: Exception) {}
        return map
    }

    private fun serializeIntMap(map: Map<String, Int>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun parseDevices(json: String): List<TvDevice> {
        val list = mutableListOf<TvDevice>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val brand = try {
                    TvBrand.valueOf(obj.getString("brand"))
                } catch (_: Exception) {
                    TvBrand.LG_WEBOS
                }
                val customName = if (obj.has("customName") && !obj.isNull("customName")) {
                    obj.getString("customName").takeIf { it.isNotBlank() }
                } else null
                val rawName = obj.getString("name")
                val hardwareName = if (obj.has("hardwareName") && !obj.isNull("hardwareName")) {
                    obj.getString("hardwareName").takeIf { it.isNotBlank() }
                } else {
                    rawName.takeIf { it.isNotBlank() && (customName == null || it != customName) }
                }
                val finalName = customName ?: com.example.discovery.TvDiscoveryManager.decodeDeviceName(rawName)
                val uuid = if (obj.has("uuid") && !obj.isNull("uuid")) {
                    obj.getString("uuid").takeIf { it.isNotBlank() }
                } else null
                list.add(
                    TvDevice(
                        id = obj.getString("id"),
                        name = finalName,
                        ip = obj.getString("ip"),
                        brand = brand,
                        port = obj.optInt("port", if (brand == TvBrand.LG_WEBOS) 3001 else 6466),
                        clientKey = if (obj.has("clientKey") && !obj.isNull("clientKey")) obj.getString("clientKey") else null,
                        customName = customName,
                        uuid = uuid,
                        hardwareName = hardwareName
                    )
                )
            }
        } catch (_: Exception) {
            // Ignore corrupted JSON
        }
        return list.filterNot { com.example.discovery.NetworkUtils.isSelfIp(it.ip) }
    }

    private fun serializeDevices(devices: List<TvDevice>): String {
        val array = JSONArray()
        for (device in devices) {
            val obj = JSONObject()
            obj.put("id", device.id)
            obj.put("name", device.name)
            obj.put("ip", device.ip)
            obj.put("brand", device.brand.name)
            obj.put("port", device.port)
            if (device.clientKey != null) {
                obj.put("clientKey", device.clientKey)
            }
            if (!device.customName.isNullOrEmpty()) {
                obj.put("customName", device.customName)
            }
            if (!device.uuid.isNullOrEmpty()) {
                obj.put("uuid", device.uuid)
            }
            if (!device.hardwareName.isNullOrEmpty()) {
                obj.put("hardwareName", device.hardwareName)
            }
            array.put(obj)
        }
        return array.toString()
    }

    companion object {
        private const val BACKUP_PREFS_NAME = "tactile_pairings_backup"
        private const val BACKUP_SAVED_DEVICES = "saved_devices_json"
        private const val BACKUP_CLIENT_KEYS = "lg_client_keys_json"
        private const val BACKUP_PORTS = "lg_ports_json"
        private const val BACKUP_LAST_USED_ID = "last_used_device_id"
        private const val BACKUP_ATV_CERT = "atv_client_cert_der"
        private const val BACKUP_ATV_KEY = "atv_client_key_der"
    }
}
